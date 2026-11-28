package com.midotheeng.rays

import android.content.Context
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Tiny HTTP server on the tablet.
 *  /          -> player page for a PC browser
 *  /mpegts.js -> the player library (bundled at build time)
 *  /live.ts   -> the live stream (browser)
 *  /tv.mpg    -> the same live stream, labelled the way TVs like it
 */
class StreamServer(private val context: Context, private val onViewerJoined: () -> Unit) {

    companion object {
        const val DLNA_FEATURES = "DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
    }

    private class Client(val socket: Socket) {
        val queue = LinkedBlockingQueue<ByteArray>(120) // ~1.5 s; more than that is dropped, not delayed
        @Volatile var waitingForKey = true
        @Volatile var alive = true
    }

    private var server: ServerSocket? = null
    private val clients = CopyOnWriteArrayList<Client>()
    @Volatile private var running = false

    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(Net.PORT))
        server = ss
        running = true
        thread(name = "rays-accept", isDaemon = true) {
            while (running) {
                val s = try { ss.accept() } catch (e: Exception) { break }
                thread(name = "rays-client", isDaemon = true) { handle(s) }
            }
        }
    }

    fun stop() {
        running = false
        try { server?.close() } catch (_: Exception) {}
        for (c in clients) {
            c.alive = false
            c.queue.clear()
            c.queue.offer(ByteArray(0))
            try { c.socket.close() } catch (_: Exception) {}
        }
        clients.clear()
        RaysState.viewers.value = 0
    }

    /** Send a chunk of stream to every viewer. New viewers start at the next keyframe. */
    fun publish(chunk: ByteArray, key: Boolean) {
        for (c in clients) {
            if (c.waitingForKey) {
                if (!key) continue
                c.waitingForKey = false
            }
            if (!c.queue.offer(chunk)) {
                // Viewer fell far behind: drop the backlog and restart it at a fresh keyframe.
                c.queue.clear()
                c.waitingForKey = true
                onViewerJoined()
            }
        }
    }

    private fun handle(s: Socket) {
        try {
            s.tcpNoDelay = true
            s.soTimeout = 15000
            val input = BufferedInputStream(s.getInputStream())
            val requestLine = readLine(input) ?: return
            while (true) {
                val l = readLine(input) ?: break
                if (l.isEmpty()) break
            }
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0)?.uppercase() ?: "GET"
            val path = parts.getOrNull(1)?.substringBefore('?') ?: "/"
            val out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
            when (path) {
                "/", "/index.html" -> sendAsset(out, method, "player.html", "text/html; charset=utf-8")
                "/mpegts.js" -> sendAsset(out, method, "mpegts.js", "application/javascript")
                "/live.ts", "/tv.ts" -> stream(s, out, method, "video/mp2t")
                "/tv.mpg" -> stream(s, out, method, "video/mpeg")
                else -> sendBytes(out, method, 404, "text/plain", "Not found".toByteArray())
            }
        } catch (_: Exception) {
        } finally {
            try { s.close() } catch (_: Exception) {}
        }
    }

    private fun stream(s: Socket, out: OutputStream, method: String, type: String) {
        val headers = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: $type\r\n" +
            "Cache-Control: no-cache, no-store\r\n" +
            "Pragma: no-cache\r\n" +
            "Connection: close\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "transferMode.dlna.org: Streaming\r\n" +
            "contentFeatures.dlna.org: $DLNA_FEATURES\r\n\r\n"
        out.write(headers.toByteArray())
        out.flush()
        if (method == "HEAD") return
        s.soTimeout = 0
        // Small socket buffer: if Wi-Fi slows down we drop old frames instead of piling up delay.
        try { s.sendBufferSize = 192 * 1024 } catch (_: Exception) {}
        val c = Client(s)
        clients.add(c)
        RaysState.viewers.value = clients.size
        onViewerJoined()
        try {
            while (c.alive && running) {
                val chunk = c.queue.poll(2, TimeUnit.SECONDS) ?: continue
                if (chunk.isEmpty()) break
                out.write(chunk)
                if (c.queue.isEmpty()) out.flush()
            }
        } finally {
            clients.remove(c)
            RaysState.viewers.value = clients.size
        }
    }

    private fun sendAsset(out: OutputStream, method: String, name: String, type: String) {
        val bytes = try {
            context.assets.open(name).use { it.readBytes() }
        } catch (e: Exception) {
            null
        }
        if (bytes == null) sendBytes(out, method, 404, "text/plain", "Missing $name".toByteArray())
        else sendBytes(out, method, 200, type, bytes)
    }

    private fun sendBytes(out: OutputStream, method: String, code: Int, type: String, body: ByteArray) {
        val reason = if (code == 200) "OK" else "Not Found"
        val head = "HTTP/1.1 $code $reason\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: no-cache\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray())
        if (method != "HEAD") out.write(body)
        out.flush()
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < 8192) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
        }
        return sb.toString()
    }
}
