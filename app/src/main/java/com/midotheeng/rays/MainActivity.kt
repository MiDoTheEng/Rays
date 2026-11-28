package com.midotheeng.rays

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetAddress

// ---------- Look ----------

private val Night = Color(0xFF0E1726)
private val Panel = Color(0xFF17233B)
private val PanelHi = Color(0xFF203152)
private val Ray = Color(0xFFFFB547)
private val RayHot = Color(0xFFFF7A45)
private val Ink = Color(0xFFEAF0FA)
private val Muted = Color(0xFF8C9BB5)
private val LiveGreen = Color(0xFF4ADE80)

private data class QrInfo(val text: String, val link: Boolean)

class MainActivity : ComponentActivity() {

    private val devices = mutableStateListOf<Renderer>()
    private var searching by mutableStateOf(false)
    private var hd by mutableStateOf(true)
    private var qrInfo by mutableStateOf<QrInfo?>(null)
    private var ip by mutableStateOf<String?>(null)

    private lateinit var projectionLauncher: ActivityResultLauncher<Intent>
    private lateinit var permLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var scanLauncher: ActivityResultLauncher<ScanOptions>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        hd = getSharedPreferences("rays", MODE_PRIVATE).getBoolean("hd", true)

        projectionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val data = res.data
            if (res.resultCode == RESULT_OK && data != null) {
                val i = Intent(this, MirrorService::class.java)
                    .setAction(MirrorService.ACTION_START)
                    .putExtra(MirrorService.EXTRA_CODE, res.resultCode)
                    .putExtra(MirrorService.EXTRA_DATA, data)
                    .putExtra(MirrorService.EXTRA_HD, hd)
                ContextCompat.startForegroundService(this, i)
            } else {
                Caster.pending = null
                toast("Screen sharing wasn't allowed")
            }
        }
        permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            askProjection()
        }
        scanLauncher = registerForActivityResult(ScanContract()) { r ->
            r.contents?.let { handleQr(it) }
        }

        setContent { App() }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    // ---------- actions ----------

    private fun refresh() {
        ip = Net.localIp()
        if (searching) return
        searching = true
        lifecycleScope.launch {
            val found = Discovery.search(this@MainActivity)
            val keep = devices.filter { d ->
                found.none { it.controlUrl == d.controlUrl } &&
                    Caster.active.value.any { it.controlUrl == d.controlUrl }
            }
            devices.clear()
            devices.addAll(found + keep)
            searching = false
        }
    }

    /** target = a TV, or null for "PC / browser". */
    private fun startTo(target: Renderer?) {
        if (Net.localIp() == null) {
            toast("Connect the tablet to Wi-Fi first")
            return
        }
        if (RaysState.mirroring.value) {
            if (target != null) Caster.cast(target)
            return
        }
        Caster.pending = target
        val need = mutableListOf<String>()
        if (!granted(Manifest.permission.RECORD_AUDIO)) need += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            need += Manifest.permission.POST_NOTIFICATIONS
        }
        if (need.isEmpty()) askProjection() else permLauncher.launch(need.toTypedArray())
    }

    private fun askProjection() {
        val mpm = getSystemService(MediaProjectionManager::class.java)!!
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun stopMirroring() {
        startService(Intent(this, MirrorService::class.java).setAction(MirrorService.ACTION_STOP))
    }

    private fun scanQr() {
        val opts = ScanOptions()
            .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt("Point at the QR code on the screen or device")
            .setBeepEnabled(false)
            .setOrientationLocked(false)
        scanLauncher.launch(opts)
    }

    private fun openSystemProjection() {
        val tries = listOf(
            Intent("android.settings.CAST_SETTINGS"),
            Intent("android.settings.WIFI_DISPLAY_SETTINGS")
        )
        for (i in tries) {
            try {
                startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (_: Exception) {}
        }
        toast("Swipe down from the top-right and tap Wireless Projection")
    }

    private fun handleQr(raw: String) {
        val t = raw.trim()
        if (t.startsWith("WIFI:", ignoreCase = true)) {
            joinWifi(t)
            return
        }
        val isLink = t.startsWith("http://", true) || t.startsWith("https://", true)
        val host = if (isLink) Uri.parse(t).host
        else Regex("""\b(\d{1,3}(?:\.\d{1,3}){3})\b""").find(t)?.groupValues?.get(1)
        if (host == null) {
            qrInfo = QrInfo(t, false)
            return
        }
        searching = true
        lifecycleScope.launch {
            val local = withContext(Dispatchers.IO) {
                runCatching { InetAddress.getByName(host).isSiteLocalAddress }.getOrDefault(false)
            }
            val found = when {
                !local -> emptyList()
                isLink && t.substringBefore('?').endsWith(".xml", true) ->
                    withContext(Dispatchers.IO) { listOfNotNull(Discovery.describe(t)) }
                else -> Discovery.search(this@MainActivity, 2500, host)
            }
            searching = false
            if (found.isNotEmpty()) {
                found.forEach { f -> if (devices.none { it.controlUrl == f.controlUrl }) devices.add(f) }
                toast("Found ${found.first().name}")
                startTo(found.first())
            } else {
                qrInfo = QrInfo(t, isLink)
            }
        }
    }

    private fun joinWifi(t: String) {
        val f = parseWifiQr(t)
        val ssid = f["S"]
        if (ssid.isNullOrEmpty()) {
            qrInfo = QrInfo(t, false)
            return
        }
        val pass = f["P"].orEmpty()
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val b = WifiNetworkSuggestion.Builder().setSsid(ssid)
                val type = f["T"]?.uppercase().orEmpty()
                if (pass.isNotEmpty() && type != "NOPASS") {
                    if (type == "SAE") b.setWpa3Passphrase(pass) else b.setWpa2Passphrase(pass)
                }
                if (f["H"].equals("true", true)) b.setIsHiddenSsid(true)
                val intent = Intent(Settings.ACTION_WIFI_ADD_NETWORKS)
                    .putParcelableArrayListExtra(Settings.EXTRA_WIFI_NETWORK_LIST, arrayListOf(b.build()))
                startActivity(intent)
                return
            } catch (_: Exception) {}
        }
        if (pass.isNotEmpty()) copy(pass)
        toast("Wi-Fi \"$ssid\"" + if (pass.isNotEmpty()) " – password copied" else "")
        try { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) } catch (_: Exception) {}
    }

    private fun parseWifiQr(t: String): Map<String, String> {
        val body = t.substring(5)
        val out = HashMap<String, String>()
        val cur = StringBuilder()
        var esc = false
        fun flush() {
            val s = cur.toString()
            val i = s.indexOf(':')
            if (i > 0) out[s.substring(0, i).uppercase()] = s.substring(i + 1)
            cur.clear()
        }
        for (c in body) {
            when {
                esc -> { cur.append(c); esc = false }
                c == '\\' -> esc = true
                c == ';' -> flush()
                else -> cur.append(c)
            }
        }
        flush()
        return out
    }

    private fun saveHd(v: Boolean) {
        hd = v
        getSharedPreferences("rays", MODE_PRIVATE).edit().putBoolean("hd", v).apply()
    }

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun copy(s: String) {
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Rays", s))
    }

    // ---------- screen ----------

    @Composable
    private fun App() {
        val mirroring by RaysState.mirroring.collectAsState()
        val viewers by RaysState.viewers.collectAsState()
        val active by Caster.active.collectAsState()
        val status by Caster.status.collectAsState()
        val error by RaysState.error.collectAsState()
        val url = ip?.let { "http://$it:${Net.PORT}" }

        MaterialTheme(colorScheme = darkColorScheme(primary = Ray, background = Night, surface = Panel)) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Brush.verticalGradient(listOf(Color(0xFF16233F), Night))),
                contentAlignment = Alignment.TopCenter
            ) {
                Column(
                    Modifier
                        .widthIn(max = 640.dp)
                        .fillMaxSize()
                        .systemBarsPadding()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 16.dp)
                ) {
                    Header(mirroring, viewers, active.size)
                    Spacer(Modifier.height(18.dp))

                    if (ip == null) {
                        Notice("Not on Wi-Fi", "Connect the tablet to the same Wi-Fi as your TV or PC, then tap Refresh.")
                        Spacer(Modifier.height(14.dp))
                    }

                    if (mirroring && url != null) {
                        LiveCard(url, viewers)
                        Spacer(Modifier.height(18.dp))
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Screens nearby", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        if (searching) {
                            CircularProgressIndicator(Modifier.size(18.dp), color = Ray, strokeWidth = 2.dp)
                            Spacer(Modifier.width(10.dp))
                            Text("Searching…", color = Muted, fontSize = 13.sp)
                        } else {
                            TextButton(onClick = { refresh() }) { Text("Refresh", color = Ray) }
                        }
                    }
                    Spacer(Modifier.height(6.dp))

                    for (d in devices) {
                        val on = active.any { it.controlUrl == d.controlUrl }
                        val st = status[d.controlUrl]
                        DeviceRow(
                            icon = "📺",
                            title = d.name,
                            subtitle = st ?: d.model.ifBlank { d.host },
                            highlight = on,
                            trailing = if (on) null else "Mirror",
                            onClick = { if (!on) startTo(d) },
                            onStop = if (on) ({ Caster.uncast(d) }) else null
                        )
                    }
                    if (devices.isEmpty() && !searching) {
                        Text(
                            "No TVs found yet. Make sure the TV is on and on the same Wi-Fi. " +
                                "If it still doesn't show, scan a QR code from it or use Miracast screens below.",
                            color = Muted, fontSize = 13.sp, modifier = Modifier.padding(vertical = 6.dp)
                        )
                    }

                    DeviceRow(
                        icon = "💻",
                        title = "PC or any browser",
                        subtitle = if (mirroring && url != null) "Open $url on the PC" else "Watch on a PC, laptop or phone – nothing to install",
                        highlight = mirroring,
                        trailing = if (mirroring) "Ready" else "Start",
                        onClick = { startTo(null) },
                        onStop = null
                    )

                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        BigButton("Scan QR", "Wi-Fi, TV or device code", Modifier.weight(1f)) { scanQr() }
                        BigButton("Miracast screens", "Huawei Wireless Projection", Modifier.weight(1f)) { openSystemProjection() }
                    }

                    Spacer(Modifier.height(20.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Picture", color = Ink, fontSize = 15.sp, modifier = Modifier.weight(1f))
                        Chip("Smooth 720p", !hd, enabled = !mirroring) { saveHd(false) }
                        Spacer(Modifier.width(8.dp))
                        Chip("Sharp 1080p", hd, enabled = !mirroring) { saveHd(true) }
                    }

                    Spacer(Modifier.height(22.dp))
                    Text(
                        "Rays sends your screen and sound over Wi-Fi with about 1–2 seconds of delay – great for videos, " +
                            "slides and drawings. Turn the tablet sideways to fill the TV. For zero-delay mirroring to a " +
                            "Miracast screen, use Miracast screens.",
                        color = Muted, fontSize = 12.sp, lineHeight = 17.sp
                    )
                    Spacer(Modifier.height(24.dp))
                }
            }

            error?.let { msg ->
                AlertDialog(
                    onDismissRequest = { RaysState.error.value = null },
                    confirmButton = { TextButton(onClick = { RaysState.error.value = null }) { Text("OK") } },
                    title = { Text("Rays") },
                    text = { Text(msg) }
                )
            }

            qrInfo?.let { q ->
                AlertDialog(
                    onDismissRequest = { qrInfo = null },
                    title = { Text("QR code") },
                    text = {
                        Text(
                            (if (q.link) "No screen answered at this code. It's a link:\n\n" else "This code isn't a screen Rays can reach. It says:\n\n") + q.text
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            if (q.link) {
                                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(q.text))) } catch (_: Exception) {}
                            } else {
                                copy(q.text)
                                toast("Copied")
                            }
                            qrInfo = null
                        }) { Text(if (q.link) "Open link" else "Copy") }
                    },
                    dismissButton = { TextButton(onClick = { qrInfo = null }) { Text("Close") } }
                )
            }
        }
    }

    @Composable
    private fun Header(mirroring: Boolean, viewers: Int, tvs: Int) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RaysMark(mirroring)
            Spacer(Modifier.width(14.dp))
            Column {
                Text("Rays", color = Ink, fontSize = 30.sp, fontWeight = FontWeight.Bold)
                val sub = when {
                    !mirroring -> "Pick a screen to share to"
                    viewers == 0 && tvs == 0 -> "Live – waiting for a screen to join"
                    else -> "Live on ${maxOf(viewers, tvs)} screen" + if (maxOf(viewers, tvs) == 1) "" else "s"
                }
                Text(sub, color = if (mirroring) LiveGreen else Muted, fontSize = 14.sp)
            }
        }
    }

    @Composable
    private fun RaysMark(live: Boolean) {
        val t = rememberInfiniteTransition(label = "pulse")
        val a by t.animateFloat(
            initialValue = 0.45f, targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "a"
        )
        Box(
            Modifier
                .size(56.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Panel),
            contentAlignment = Alignment.Center
        ) {
            Canvas(Modifier.size(34.dp)) {
                val w = size.width
                val h = size.height
                val sw = w * 0.11f
                val rayAlpha = if (live) a else 1f
                drawCircle(Ray.copy(alpha = rayAlpha), radius = sw * 0.75f, center = Offset(sw, h - sw))
                for ((i, c) in listOf(Ray, RayHot, Ray).withIndex()) {
                    val r = w * (0.32f + 0.3f * i)
                    drawArc(
                        color = c.copy(alpha = rayAlpha * (1f - i * 0.18f)),
                        startAngle = -90f, sweepAngle = 90f, useCenter = false,
                        topLeft = Offset(sw - r, h - sw - r), size = Size(2 * r, 2 * r),
                        style = Stroke(width = sw, cap = StrokeCap.Round)
                    )
                }
            }
        }
    }

    @Composable
    private fun LiveCard(url: String, viewers: Int) {
        val qr: ImageBitmap? = remember(url) {
            try {
                BarcodeEncoder().encodeBitmap(url, BarcodeFormat.QR_CODE, 420, 420).asImageBitmap()
            } catch (e: Exception) {
                null
            }
        }
        val t = rememberInfiniteTransition(label = "dot")
        val a by t.animateFloat(0.3f, 1f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "d")
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(Brush.linearGradient(listOf(PanelHi, Panel)))
                .border(1.dp, Ray.copy(alpha = 0.5f), RoundedCornerShape(22.dp))
                .padding(18.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).alpha(a).clip(CircleShape).background(LiveGreen))
                Spacer(Modifier.width(8.dp))
                Text("LIVE", color = LiveGreen, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Spacer(Modifier.width(8.dp))
                Text(
                    if (viewers == 0) "no one watching yet" else "$viewers watching",
                    color = Muted, fontSize = 13.sp
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("On a PC, open this in the browser:", color = Muted, fontSize = 13.sp)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        url.removePrefix("http://"), color = Ray, fontSize = 22.sp,
                        fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace
                    )
                    TextButton(onClick = { copy(url); toast("Link copied") }, contentPadding = PaddingValues(0.dp)) {
                        Text("Copy link", color = Ink, fontSize = 13.sp)
                    }
                }
                if (qr != null) {
                    Image(
                        qr, contentDescription = "QR code of the link",
                        modifier = Modifier
                            .size(96.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color.White)
                            .padding(4.dp)
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = { stopMirroring() },
                colors = ButtonDefaults.buttonColors(containerColor = RayHot, contentColor = Night),
                modifier = Modifier.fillMaxWidth()
            ) { Text("Stop sharing", fontWeight = FontWeight.Bold) }
        }
    }

    @Composable
    private fun DeviceRow(
        icon: String,
        title: String,
        subtitle: String,
        highlight: Boolean,
        trailing: String?,
        onClick: () -> Unit,
        onStop: (() -> Unit)?
    ) {
        val shape = RoundedCornerShape(18.dp)
        Row(
            Modifier
                .padding(vertical = 5.dp)
                .fillMaxWidth()
                .clip(shape)
                .background(if (highlight) PanelHi else Panel)
                .border(1.dp, if (highlight) Ray.copy(alpha = 0.6f) else Color.Transparent, shape)
                .clickable(onClick = onClick)
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(46.dp).clip(CircleShape).background(Night),
                contentAlignment = Alignment.Center
            ) { Text(icon, fontSize = 22.sp) }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, color = Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, color = Muted, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (onStop != null) {
                TextButton(onClick = onStop) { Text("Stop", color = RayHot, fontWeight = FontWeight.SemiBold) }
            } else if (trailing != null) {
                Text(trailing, color = Ray, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }

    @Composable
    private fun BigButton(title: String, sub: String, modifier: Modifier, onClick: () -> Unit) {
        Column(
            modifier
                .clip(RoundedCornerShape(18.dp))
                .background(Panel)
                .clickable(onClick = onClick)
                .padding(14.dp)
        ) {
            Text(title, color = Ray, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(sub, color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }

    @Composable
    private fun Chip(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
        Box(
            Modifier
                .clip(RoundedCornerShape(50))
                .background(if (selected) Ray else Panel)
                .clickable(enabled = enabled, onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 8.dp)
                .alpha(if (enabled || selected) 1f else 0.5f)
        ) {
            Text(label, color = if (selected) Night else Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
    }

    @Composable
    private fun Notice(title: String, body: String) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(RayHot.copy(alpha = 0.15f))
                .padding(14.dp)
        ) {
            Text(title, color = RayHot, fontWeight = FontWeight.SemiBold)
            Text(body, color = Ink, fontSize = 13.sp)
        }
    }
}
