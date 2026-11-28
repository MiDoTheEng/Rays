package com.midotheeng.rays

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Captures the screen (and sound), encodes it to H.264 + AAC, wraps it as MPEG-TS
 * and serves it over Wi-Fi to TVs and browsers.
 */
class MirrorService : Service() {

    companion object {
        const val ACTION_START = "com.midotheeng.rays.START"
        const val ACTION_STOP = "com.midotheeng.rays.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_HD = "hd"
        private const val CHANNEL = "rays_mirroring"
        private const val NOTIF_ID = 7
        private const val SAMPLE_RATE = 48000
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var server: StreamServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val muxer = TsMuxer()
    private val muxLock = Any()
    @Volatile private var running = false
    @Volatile private var stopping = false
    @Volatile private var spsPps: ByteArray? = null
    private var baseUs = 0L
    private var videoShiftUs = Long.MIN_VALUE
    @Volatile private var lastKeyRequest = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopAll()
            ACTION_START -> {
                if (running) return START_NOT_STICKY
                stopping = false
                startForegroundNow()
                val code = intent.getIntExtra(EXTRA_CODE, 0)
                val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION") intent.getParcelableExtra<Intent>(EXTRA_DATA)
                }
                if (data == null) {
                    stopAll()
                } else {
                    try {
                        begin(code, data, intent.getBooleanExtra(EXTRA_HD, true))
                    } catch (e: Exception) {
                        RaysState.error.value = "Couldn't start mirroring: ${e.message ?: e.javaClass.simpleName}"
                        stopAll()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopAll()
        super.onDestroy()
    }

    // ---------- start ----------

    private fun startForegroundNow() {
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        ServiceCompat.startForeground(this, NOTIF_ID, notification(), type)
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)!!
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Mirroring", NotificationManager.IMPORTANCE_LOW))
        }
        val stop = PendingIntent.getService(
            this, 1, Intent(this, MirrorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val where = Net.baseUrl() ?: "Wi-Fi"
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("Rays is sharing your screen")
            .setContentText("Live at $where")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun begin(code: Int, data: Intent, hd: Boolean) {
        val mpm = getSystemService(MediaProjectionManager::class.java)!!
        val proj = mpm.getMediaProjection(code, data) ?: throw IllegalStateException("screen capture not allowed")
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopAll()
            }
        }, Handler(Looper.getMainLooper()))

        baseUs = System.nanoTime() / 1000
        videoShiftUs = Long.MIN_VALUE
        spsPps = null

        // A 16:9 canvas: a sideways tablet fills the TV; upright gets side bars.
        val sizes = if (hd) listOf(1920 to 1080, 1280 to 720) else listOf(1280 to 720)
        var codec: MediaCodec? = null
        var size = sizes.last()
        for (s in sizes) {
            val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                c.configure(videoFormat(s.first, s.second, hd && s.first >= 1920), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec = c
                size = s
                break
            } catch (e: Exception) {
                c.release()
            }
        }
        if (codec == null) throw IllegalStateException("video encoder unavailable")
        val surface = codec.createInputSurface()
        codec.start()
        videoCodec = codec

        virtualDisplay = proj.createVirtualDisplay(
            "Rays", size.first, size.second, 240,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null
        )

        val srv = StreamServer(this) { requestKeyFrame() }
        try {
            srv.start()
        } catch (e: Exception) {
            throw IllegalStateException("port ${Net.PORT} is busy – close other mirroring apps")
        }
        server = srv

        acquireLocks()
        running = true
        thread(name = "rays-video") { videoLoop(codec) }
        startAudio(proj)

        RaysState.mirroring.value = true
        Caster.onMirroringStarted()
    }

    private fun videoFormat(w: Int, h: Int, high: Boolean): MediaFormat =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, if (high) 6_000_000 else 3_500_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
        }

    private fun acquireLocks() {
        try {
            wakeLock = getSystemService(PowerManager::class.java)!!
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rays:mirror")
                .apply { setReferenceCounted(false); acquire(8 * 60 * 60 * 1000L) }
        } catch (_: Exception) {}
        try {
            @Suppress("DEPRECATION")
            wifiLock = applicationContext.getSystemService(WifiManager::class.java)!!
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "rays:wifi")
                .apply { setReferenceCounted(false); acquire() }
        } catch (_: Exception) {}
    }

    private fun requestKeyFrame() {
        val now = System.currentTimeMillis()
        if (now - lastKeyRequest < 300) return
        lastKeyRequest = now
        try {
            videoCodec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (_: Exception) {}
    }

    // ---------- video ----------

    private fun videoLoop(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val idx = try {
                codec.dequeueOutputBuffer(info, 20_000)
            } catch (e: Exception) {
                break
            }
            if (idx < 0) continue
            try {
                val buf = codec.getOutputBuffer(idx)
                if (buf != null && info.size > 0) {
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val bytes = ByteArray(info.size)
                    buf.get(bytes)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        spsPps = bytes
                    } else {
                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        val cfg = spsPps
                        val frame = if (key && cfg != null) TsMuxer.AUD + cfg + bytes else TsMuxer.AUD + bytes
                        val nowUs = System.nanoTime() / 1000
                        if (videoShiftUs == Long.MIN_VALUE) {
                            // Frame times normally use the same clock as ours; correct it if not.
                            videoShiftUs = if (abs(info.presentationTimeUs - nowUs) > 1_000_000) nowUs - info.presentationTimeUs else 0
                        }
                        val rel = info.presentationTimeUs + videoShiftUs - baseUs
                        val chunk = synchronized(muxLock) { muxer.video(frame, rel, key) }
                        server?.publish(chunk, key)
                    }
                }
                codec.releaseOutputBuffer(idx, false)
            } catch (e: Exception) {
                if (!running) break
            }
        }
    }

    // ---------- audio ----------

    private fun startAudio(proj: MediaProjection) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        try {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuf * 2, 32768))
                .setAudioPlaybackCaptureConfig(cfg)
                .build()
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                return
            }
            val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            enc.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            rec.startRecording()
            audioRecord = rec
            audioCodec = enc
            thread(name = "rays-audio") { audioLoop(rec, enc) }
        } catch (e: Exception) {
            // No sound capture on this device – picture still works.
        }
    }

    private fun audioLoop(rec: AudioRecord, enc: MediaCodec) {
        val pcm = ByteArray(4096) // 1024 stereo 16-bit frames = one AAC frame
        val info = MediaCodec.BufferInfo()
        var anchorUs = -1L
        var samples = 0L
        while (running) {
            val n = try { rec.read(pcm, 0, pcm.size) } catch (e: Exception) { -1 }
            if (n < 0) break
            if (n == 0) continue
            val frames = n / 4
            val nowUs = System.nanoTime() / 1000
            val expected = nowUs - frames * 1_000_000L / SAMPLE_RATE
            if (anchorUs < 0) {
                anchorUs = expected
                samples = 0
            }
            var pts = anchorUs + samples * 1_000_000L / SAMPLE_RATE
            if (abs(pts - expected) > 200_000) {
                anchorUs = expected
                samples = 0
                pts = expected
            }
            samples += frames
            try {
                val inIdx = enc.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val ib = enc.getInputBuffer(inIdx)
                    if (ib != null) {
                        ib.clear()
                        ib.put(pcm, 0, n)
                        enc.queueInputBuffer(inIdx, 0, n, pts, 0)
                    } else {
                        enc.queueInputBuffer(inIdx, 0, 0, pts, 0)
                    }
                }
                while (true) {
                    val o = enc.dequeueOutputBuffer(info, 0)
                    if (o < 0) break
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                        val b = enc.getOutputBuffer(o)
                        if (b != null) {
                            b.position(info.offset)
                            b.limit(info.offset + info.size)
                            val aac = ByteArray(info.size)
                            b.get(aac)
                            val chunk = synchronized(muxLock) { muxer.audio(aac, info.presentationTimeUs - baseUs) }
                            server?.publish(chunk, false)
                        }
                    }
                    enc.releaseOutputBuffer(o, false)
                }
            } catch (e: Exception) {
                if (!running) break
            }
        }
    }

    // ---------- stop ----------

    @Synchronized
    private fun stopAll() {
        if (stopping) return
        stopping = true
        running = false
        Caster.stopAll()
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        try { audioCodec?.stop() } catch (_: Exception) {}
        try { audioCodec?.release() } catch (_: Exception) {}
        audioCodec = null
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { videoCodec?.stop() } catch (_: Exception) {}
        try { videoCodec?.release() } catch (_: Exception) {}
        videoCodec = null
        val p = projection
        projection = null
        try { p?.stop() } catch (_: Exception) {}
        server?.stop()
        server = null
        try { wakeLock?.release() } catch (_: Exception) {}
        try { wifiLock?.release() } catch (_: Exception) {}
        wakeLock = null
        wifiLock = null
        RaysState.mirroring.value = false
        RaysState.viewers.value = 0
        try { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }
}
