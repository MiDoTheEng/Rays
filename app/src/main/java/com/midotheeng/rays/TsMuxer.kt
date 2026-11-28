package com.midotheeng.rays

import java.io.ByteArrayOutputStream

/**
 * Minimal MPEG-TS muxer: H.264 video + AAC (ADTS) audio.
 * This is the format smart TVs accept for live DLNA streams, and mpegts.js plays it in a PC browser.
 * Not thread-safe: callers serialise access.
 */
class TsMuxer {
    companion object {
        const val PID_PMT = 0x1000
        const val PID_VIDEO = 0x100
        const val PID_AUDIO = 0x101

        /** Room between the clock (PCR) and when a frame should show (PTS): 0.2 s at 90 kHz. TVs wait this long. */
        private const val PTS_DELAY = 18000L
        private const val MASK33 = 0x1FFFFFFFFL

        private val CRC_TABLE = IntArray(256).also { t ->
            for (i in 0 until 256) {
                var c = i shl 24
                repeat(8) { c = if (c < 0) (c shl 1) xor 0x04C11DB7 else c shl 1 }
                t[i] = c
            }
        }

        fun crc32(data: ByteArray, off: Int, len: Int): Int {
            var crc = -1
            for (i in off until off + len) {
                crc = (crc shl 8) xor CRC_TABLE[((crc ushr 24) xor (data[i].toInt() and 0xFF)) and 0xFF]
            }
            return crc
        }

        val AUD = byteArrayOf(0, 0, 0, 1, 9, 0xF0.toByte())
    }

    private val cc = HashMap<Int, Int>()

    /** Only list a sound track when sound is really being sent – players wait for every listed track. */
    @Volatile var hasAudio = true

    private fun nextCc(pid: Int): Int {
        val v = cc[pid] ?: 0
        cc[pid] = (v + 1) and 0x0F
        return v
    }

    /** One video access unit (Annex-B). Keyframes are preceded by PAT/PMT so viewers can join there. */
    fun video(annexB: ByteArray, relUs: Long, key: Boolean): ByteArray {
        val out = ByteArrayOutputStream(annexB.size + annexB.size / 150 + 600)
        if (key) {
            out.write(psiPacket(0, pat()))
            out.write(psiPacket(PID_PMT, pmt()))
        }
        val t90 = maxOf(0L, relUs) * 9 / 100
        val pes = pes(0xE0, annexB, t90 + PTS_DELAY, bounded = false)
        packetize(out, PID_VIDEO, pes, pcr = t90, rai = key)
        return out.toByteArray()
    }

    /** One raw AAC-LC frame (48 kHz stereo). */
    fun audio(aac: ByteArray, relUs: Long): ByteArray {
        val out = ByteArrayOutputStream(aac.size + 400)
        val t90 = maxOf(0L, relUs) * 9 / 100
        packetize(out, PID_AUDIO, pes(0xC0, adts(aac), t90 + PTS_DELAY, bounded = true), pcr = null, rai = false)
        return out.toByteArray()
    }

    // ---------- PSI ----------

    private fun withCrc(body: ByteArray): ByteArray {
        val crc = crc32(body, 0, body.size)
        return body + byteArrayOf((crc ushr 24).toByte(), (crc ushr 16).toByte(), (crc ushr 8).toByte(), crc.toByte())
    }

    private fun pat(): ByteArray = withCrc(
        byteArrayOf(
            0x00, 0xB0.toByte(), 0x0D,
            0x00, 0x01, 0xC1.toByte(), 0x00, 0x00,
            0x00, 0x01, (0xE0 or (PID_PMT shr 8)).toByte(), (PID_PMT and 0xFF).toByte()
        )
    )

    private fun pmt(): ByteArray {
        val video = byteArrayOf(0x1B, (0xE0 or (PID_VIDEO shr 8)).toByte(), (PID_VIDEO and 0xFF).toByte(), 0xF0.toByte(), 0x00)
        val audio = if (hasAudio) byteArrayOf(0x0F, (0xE0 or (PID_AUDIO shr 8)).toByte(), (PID_AUDIO and 0xFF).toByte(), 0xF0.toByte(), 0x00) else ByteArray(0)
        val sectionLength = 9 + video.size + audio.size + 4
        val head = byteArrayOf(
            0x02, (0xB0 or (sectionLength shr 8)).toByte(), (sectionLength and 0xFF).toByte(),
            0x00, 0x01, 0xC1.toByte(), 0x00, 0x00,
            (0xE0 or (PID_VIDEO shr 8)).toByte(), (PID_VIDEO and 0xFF).toByte(), 0xF0.toByte(), 0x00
        )
        return withCrc(head + video + audio)
    }

    private fun psiPacket(pid: Int, section: ByteArray): ByteArray {
        val p = ByteArray(188) { 0xFF.toByte() }
        p[0] = 0x47
        p[1] = (0x40 or ((pid shr 8) and 0x1F)).toByte()
        p[2] = (pid and 0xFF).toByte()
        p[3] = (0x10 or nextCc(pid)).toByte()
        p[4] = 0 // pointer field
        System.arraycopy(section, 0, p, 5, section.size)
        return p
    }

    // ---------- PES ----------

    private fun pes(streamId: Int, payload: ByteArray, pts: Long, bounded: Boolean): ByteArray {
        val h = ByteArray(14)
        h[0] = 0; h[1] = 0; h[2] = 1
        h[3] = streamId.toByte()
        val len = if (bounded && payload.size + 8 <= 0xFFFF) payload.size + 8 else 0
        h[4] = (len shr 8).toByte()
        h[5] = len.toByte()
        h[6] = 0x84.toByte() // '10' marker + data alignment
        h[7] = 0x80.toByte() // PTS only
        h[8] = 5
        val p = pts and MASK33
        h[9] = (0x21 or (((p shr 30) and 0x07).toInt() shl 1)).toByte()
        h[10] = ((p shr 22) and 0xFF).toInt().toByte()
        h[11] = ((((p shr 15) and 0x7F).toInt() shl 1) or 1).toByte()
        h[12] = ((p shr 7) and 0xFF).toInt().toByte()
        h[13] = (((p and 0x7F).toInt() shl 1) or 1).toByte()
        return h + payload
    }

    private fun adts(aac: ByteArray): ByteArray {
        val len = aac.size + 7
        val h = byteArrayOf(
            0xFF.toByte(), 0xF1.toByte(),
            ((1 shl 6) or (3 shl 2)).toByte(),          // AAC-LC, 48 kHz
            ((2 shl 6) or (len shr 11)).toByte(),       // stereo
            ((len shr 3) and 0xFF).toByte(),
            (((len and 7) shl 5) or 0x1F).toByte(),
            0xFC.toByte()
        )
        return h + aac
    }

    // ---------- TS packets ----------

    private fun packetize(out: ByteArrayOutputStream, pid: Int, pes: ByteArray, pcr: Long?, rai: Boolean) {
        var pos = 0
        var first = true
        while (pos < pes.size) {
            val pkt = ByteArray(188) { 0xFF.toByte() }
            val withPcr = first && pcr != null
            val remaining = pes.size - pos
            var af = if (withPcr) 8 else 0 // adaptation field incl. its length byte
            var payload = 184 - af
            if (remaining < payload) {
                af += payload - remaining
                payload = remaining
            }
            pkt[0] = 0x47
            pkt[1] = ((if (first) 0x40 else 0) or ((pid shr 8) and 0x1F)).toByte()
            pkt[2] = (pid and 0xFF).toByte()
            pkt[3] = ((if (af > 0) 0x30 else 0x10) or nextCc(pid)).toByte()
            if (af > 0) {
                pkt[4] = (af - 1).toByte()
                if (af > 1) {
                    pkt[5] = ((if (withPcr) 0x10 else 0) or (if (withPcr && rai) 0x40 else 0)).toByte()
                    if (withPcr) {
                        val b = pcr!! and MASK33
                        pkt[6] = ((b shr 25) and 0xFF).toInt().toByte()
                        pkt[7] = ((b shr 17) and 0xFF).toInt().toByte()
                        pkt[8] = ((b shr 9) and 0xFF).toInt().toByte()
                        pkt[9] = ((b shr 1) and 0xFF).toInt().toByte()
                        pkt[10] = (((b and 1L).toInt() shl 7) or 0x7E).toByte()
                        pkt[11] = 0
                    }
                }
            }
            System.arraycopy(pes, pos, pkt, 4 + af, payload)
            pos += payload
            first = false
            out.write(pkt)
        }
    }
}
