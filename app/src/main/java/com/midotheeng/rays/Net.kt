package com.midotheeng.rays

import kotlinx.coroutines.flow.MutableStateFlow
import java.net.Inet4Address
import java.net.NetworkInterface

object Net {
    const val PORT = 7070

    /** The tablet's address on Wi-Fi (or its own hotspot). Null when not on a local network. */
    fun localIp(): String? {
        val ifaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
        val candidates = ifaces
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .filterNot { it.name.startsWith("rmnet") || it.name.startsWith("ccmni") || it.name.startsWith("tun") || it.name.startsWith("dummy") }
            .flatMap { ni -> ni.inetAddresses.toList().filterIsInstance<Inet4Address>().map { ni.name to it } }
            .filter { it.second.isSiteLocalAddress }
        val pick = candidates.firstOrNull { it.first.startsWith("wlan") }
            ?: candidates.firstOrNull { it.first.startsWith("ap") || it.first.startsWith("swlan") }
            ?: candidates.firstOrNull { it.first.startsWith("eth") }
            ?: candidates.firstOrNull()
        return pick?.second?.hostAddress
    }

    fun baseUrl(): String? = localIp()?.let { "http://$it:$PORT" }
}

/** Shared state between the mirroring service and the screen. */
object RaysState {
    val mirroring = MutableStateFlow(false)
    val viewers = MutableStateFlow(0)
    val error = MutableStateFlow<String?>(null)
}
