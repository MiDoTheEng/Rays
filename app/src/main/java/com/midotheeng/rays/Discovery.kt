package com.midotheeng.rays

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Xml
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URL

/** A screen that can play a stream (a DLNA / UPnP "media renderer", which most smart TVs are). */
data class Renderer(
    val name: String,
    val host: String,
    val controlUrl: String,
    val model: String
)

object Discovery {

    private const val SSDP_ADDR = "239.255.255.250"
    private val SEARCH_TARGETS = listOf(
        "urn:schemas-upnp-org:device:MediaRenderer:1",
        "urn:schemas-upnp-org:service:AVTransport:1"
    )

    /**
     * Finds TVs on the Wi-Fi. If [targetHost] is given (e.g. from a QR code),
     * it also asks that address directly and only returns screens at that address.
     */
    suspend fun search(context: Context, timeoutMs: Long = 3500, targetHost: String? = null): List<Renderer> =
        withContext(Dispatchers.IO) {
            val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
            val lock = try {
                wifi?.createMulticastLock("rays")?.apply { setReferenceCounted(false); acquire() }
            } catch (e: Exception) {
                null
            }
            val target = targetHost?.let { runCatching { InetAddress.getByName(it) }.getOrNull() }
            val locations = LinkedHashSet<String>()
            try {
                DatagramSocket(null).use { sock ->
                    sock.reuseAddress = true
                    val local = Net.localIp()
                    sock.bind(if (local != null) InetSocketAddress(InetAddress.getByName(local), 0) else InetSocketAddress(0))
                    sock.soTimeout = 400
                    val dests = listOfNotNull(InetAddress.getByName(SSDP_ADDR), target)
                    repeat(2) {
                        for (st in SEARCH_TARGETS) {
                            val msg = ("M-SEARCH * HTTP/1.1\r\nHOST: $SSDP_ADDR:1900\r\n" +
                                "MAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $st\r\n" +
                                "USER-AGENT: Android UPnP/1.1 Rays/1.0\r\n\r\n").toByteArray()
                            for (d in dests) {
                                try { sock.send(DatagramPacket(msg, msg.size, d, 1900)) } catch (_: Exception) {}
                            }
                        }
                    }
                    val end = System.currentTimeMillis() + timeoutMs
                    val buf = ByteArray(4096)
                    while (System.currentTimeMillis() < end) {
                        val p = DatagramPacket(buf, buf.size)
                        try {
                            sock.receive(p)
                        } catch (e: SocketTimeoutException) {
                            continue
                        }
                        if (target != null && p.address != target) continue
                        val text = String(p.data, 0, p.length)
                        text.lineSequence()
                            .firstOrNull { it.startsWith("location:", ignoreCase = true) }
                            ?.substringAfter(':')?.trim()
                            ?.let { locations.add(it) }
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { lock?.release() } catch (_: Exception) {}
            }
            locations.mapNotNull { describe(it) }.distinctBy { it.controlUrl }
        }

    /** Reads a device description XML and returns it if it can play streams. */
    fun describe(location: String): Renderer? = try {
        val conn = URL(location).openConnection() as HttpURLConnection
        conn.connectTimeout = 2500
        conn.readTimeout = 2500
        val xml = conn.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
        conn.disconnect()
        parse(xml, location)
    } catch (e: Exception) {
        null
    }

    private fun parse(xml: String, location: String): Renderer? {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(StringReader(xml))
        var name: String? = null
        var manufacturer = ""
        var model = ""
        var urlBase: String? = null
        var inService = false
        var serviceType = ""
        var control = ""
        var avControl: String? = null
        var tag = ""
        var ev = parser.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            when (ev) {
                XmlPullParser.START_TAG -> {
                    tag = parser.name.substringAfter(':')
                    if (tag == "service") {
                        inService = true
                        serviceType = ""
                        control = ""
                    }
                }
                XmlPullParser.TEXT -> {
                    val t = parser.text?.trim().orEmpty()
                    if (t.isNotEmpty()) when (tag) {
                        "friendlyName" -> if (name == null) name = t
                        "manufacturer" -> if (manufacturer.isEmpty()) manufacturer = t
                        "modelName" -> if (model.isEmpty()) model = t
                        "URLBase" -> urlBase = t
                        "serviceType" -> if (inService) serviceType = t
                        "controlURL" -> if (inService) control = t
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name.substringAfter(':') == "service") {
                        if (serviceType.contains("AVTransport") && avControl == null && control.isNotEmpty()) {
                            avControl = control
                        }
                        inService = false
                    }
                    tag = ""
                }
            }
            ev = parser.next()
        }
        val ctrl = avControl ?: return null
        val base = URL(urlBase ?: location)
        val full = URL(base, ctrl).toString()
        val host = URL(location).host
        val info = listOf(manufacturer, model).filter { it.isNotBlank() }.distinct().joinToString(" ")
        return Renderer(name ?: host, host, full, info)
    }
}

/** Tells TVs to start / stop playing the tablet's stream. */
object Dlna {

    private const val AVT = "urn:schemas-upnp-org:service:AVTransport:1"

    /** Returns null on success, or a short reason. */
    fun play(r: Renderer, url: String): String? {
        try { soap(r, "Stop", "<InstanceID>0</InstanceID>") } catch (_: Exception) {}
        val meta = didl(url)
        val first = try {
            soap(r, "SetAVTransportURI",
                "<InstanceID>0</InstanceID><CurrentURI>${esc(url)}</CurrentURI><CurrentURIMetaData>${esc(meta)}</CurrentURIMetaData>")
            null
        } catch (e: Exception) {
            e
        }
        if (first != null) {
            // Some TVs reject the description; try again without it.
            try {
                soap(r, "SetAVTransportURI",
                    "<InstanceID>0</InstanceID><CurrentURI>${esc(url)}</CurrentURI><CurrentURIMetaData></CurrentURIMetaData>")
            } catch (e: Exception) {
                return "The TV refused the stream (${e.message})"
            }
        }
        return try {
            soap(r, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>")
            null
        } catch (e: Exception) {
            "The TV didn't start playing (${e.message})"
        }
    }

    fun stop(r: Renderer) {
        try { soap(r, "Stop", "<InstanceID>0</InstanceID>") } catch (_: Exception) {}
    }

    private fun soap(r: Renderer, action: String, args: String) {
        val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body><u:$action xmlns:u=\"$AVT\">$args</u:$action></s:Body></s:Envelope>"
        val bytes = body.toByteArray(Charsets.UTF_8)
        val conn = URL(r.controlUrl).openConnection() as HttpURLConnection
        conn.connectTimeout = 4000
        conn.readTimeout = 8000
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
        conn.setRequestProperty("SOAPACTION", "\"$AVT#$action\"")
        conn.setFixedLengthStreamingMode(bytes.size)
        conn.outputStream.use { it.write(bytes) }
        val code = conn.responseCode
        try { (if (code < 400) conn.inputStream else conn.errorStream)?.use { it.readBytes() } } catch (_: Exception) {}
        conn.disconnect()
        if (code >= 400) throw IllegalStateException("error $code")
    }

    private fun didl(url: String): String =
        "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">" +
            "<item id=\"rays\" parentID=\"0\" restricted=\"1\"><dc:title>Rays – tablet screen</dc:title>" +
            "<upnp:class>object.item.videoItem</upnp:class>" +
            "<res protocolInfo=\"http-get:*:video/mpeg:${StreamServer.DLNA_FEATURES}\">${esc(url)}</res>" +
            "</item></DIDL-Lite>"

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}

/** Keeps track of which TVs are showing the stream. */
object Caster {
    @Volatile var pending: Renderer? = null
    val active = MutableStateFlow<List<Renderer>>(emptyList())
    val status = MutableStateFlow<Map<String, String>>(emptyMap())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun setStatus(r: Renderer, s: String?) {
        status.value = if (s == null) status.value - r.controlUrl else status.value + (r.controlUrl to s)
    }

    fun onMirroringStarted() {
        val p = pending ?: return
        pending = null
        cast(p)
    }

    fun cast(r: Renderer) {
        if (active.value.none { it.controlUrl == r.controlUrl }) active.value = active.value + r
        setStatus(r, "Connecting…")
        scope.launch {
            val base = Net.baseUrl()
            if (base == null) {
                setStatus(r, "Tablet isn't on Wi-Fi")
                active.value = active.value.filterNot { it.controlUrl == r.controlUrl }
                return@launch
            }
            val err = Dlna.play(r, "$base/tv.mpg")
            if (err == null) {
                setStatus(r, "On screen")
            } else {
                setStatus(r, err)
                active.value = active.value.filterNot { it.controlUrl == r.controlUrl }
            }
        }
    }

    fun uncast(r: Renderer) {
        active.value = active.value.filterNot { it.controlUrl == r.controlUrl }
        setStatus(r, null)
        scope.launch { Dlna.stop(r) }
    }

    fun stopAll() {
        val list = active.value
        active.value = emptyList()
        status.value = emptyMap()
        pending = null
        scope.launch { list.forEach { Dlna.stop(it) } }
    }
}
