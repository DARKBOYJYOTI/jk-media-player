package com.jk.mediaplayer.util

import android.net.Uri
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight localhost HTTP proxy for online extension audio streams so LibVLC streams through
 * OkHttp with zero-overhead IPv4-first system DNS instead of native C sockets. Fixes Airtel 5G
 * IPv6-vs-IPv4 HTTP 403 mismatches while preserving Android's native DNS cache, local ISP GGC
 * routing, Range seeking, clean cancellation on track skip, and bypassing HLS/LAN/local URLs.
 */
object OnlineStreamProxy {

    private val ipv4FirstDns = object : okhttp3.Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            return okhttp3.Dns.SYSTEM.lookup(hostname).sortedBy { addr ->
                if (addr is java.net.Inet4Address) 0 else 1
            }
        }
    }

    private data class UpstreamEntry(
        val url: String,
        val headers: Map<String, String>
    )

    private const val MAX_ENTRIES = 24
    private val tokenSeq = AtomicLong(1L)
    private val entries = object : LinkedHashMap<String, UpstreamEntry>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, UpstreamEntry>?): Boolean {
            return size > MAX_ENTRIES
        }
    }

    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "jk-stream-proxy").apply { isDaemon = true }
    }

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(ipv4FirstDns)
            .connectionPool(ConnectionPool(5, 30, TimeUnit.SECONDS))
            .pingInterval(20, TimeUnit.SECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var boundPort: Int = -1

    /**
     * Wraps an eligible public HTTP/HTTPS progressive audio URL with a localhost proxy URL.
     * Local files, LAN addresses, and HLS (.m3u8) playlists are returned unchanged.
     */
    fun wrapIfEligible(upstreamUrl: String, headers: Map<String, String> = emptyMap()): String {
        val trimmed = upstreamUrl.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true) &&
            !trimmed.startsWith("http://", ignoreCase = true)
        ) {
            return upstreamUrl
        }
        val lower = trimmed.lowercase()
        // Never proxy HLS playlists (LibVLC resolves relative segments directly).
        if (lower.contains(".m3u8") || lower.contains("manifest.googlevideo.com")) {
            return upstreamUrl
        }
        val host = try {
            Uri.parse(trimmed).host?.lowercase().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        if (host.isBlank() ||
            host == "localhost" ||
            host == "127.0.0.1" ||
            host == "::1" ||
            host.startsWith("192.168.") ||
            host.startsWith("10.") ||
            host.endsWith(".local")
        ) {
            return upstreamUrl
        }

        val port = ensureStarted()
        if (port <= 0) return upstreamUrl

        val token = "${tokenSeq.getAndIncrement()}_${System.nanoTime().and(0xFFFFF)}"
        synchronized(entries) {
            entries[token] = UpstreamEntry(trimmed, headers.toMap())
        }
        return "http://127.0.0.1:$port/stream/$token"
    }

    private fun ensureStarted(): Int {
        val current = boundPort
        if (current > 0 && serverSocket?.isClosed == false) return current
        synchronized(this) {
            val again = boundPort
            if (again > 0 && serverSocket?.isClosed == false) return again
            return try {
                val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
                serverSocket = ss
                boundPort = ss.localPort
                executor.execute { acceptLoop(ss) }
                boundPort
            } catch (_: Throwable) {
                -1
            }
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!ss.isClosed) {
            val client = try {
                ss.accept()
            } catch (_: Throwable) {
                break
            }
            executor.execute { handleClient(client) }
        }
    }

    private fun handleClient(socket: Socket) {
        var activeCall: okhttp3.Call? = null
        try {
            socket.soTimeout = 20_000
            socket.tcpNoDelay = true
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore('?')

            var rangeHeader: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim()
                    if (key.equals("Range", ignoreCase = true)) {
                        rangeHeader = line.substring(colon + 1).trim()
                    }
                }
            }

            val token = path.removePrefix("/stream/").trim()
            val entry = synchronized(entries) { entries[token] }
            val out = socket.getOutputStream()
            if (entry == null) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }

            val reqBuilder = Request.Builder().url(entry.url)
            if (method == "HEAD") {
                reqBuilder.head()
            } else {
                reqBuilder.get()
            }
            for ((k, v) in entry.headers) {
                if (k.isNotBlank() && v.isNotBlank()) {
                    reqBuilder.header(k, v)
                }
            }
            if (!rangeHeader.isNullOrBlank()) {
                reqBuilder.header("Range", rangeHeader)
            }

            val req = reqBuilder.build()
            var resp: okhttp3.Response? = null
            var lastError: Throwable? = null
            for (attempt in 0..1) {
                val call = okHttpClient.newCall(req)
                activeCall = call
                try {
                    val candidate = call.execute()
                    if (attempt == 0 && candidate.code in 500..599) {
                        candidate.close()
                        okHttpClient.connectionPool.evictAll()
                        continue
                    }
                    resp = candidate
                    break
                } catch (t: Throwable) {
                    lastError = t
                    if (attempt == 0 && !socket.isClosed) {
                        okHttpClient.connectionPool.evictAll()
                        continue
                    }
                }
            }
            if (resp == null) {
                throw lastError ?: java.io.IOException("Upstream connection failed")
            }
            resp.use { response ->
                val statusMsg = response.message.ifBlank { if (response.code == 206) "Partial Content" else "OK" }
                val sb = StringBuilder(256)
                sb.append("HTTP/1.1 ").append(response.code).append(' ').append(statusMsg).append("\r\n")
                response.header("Content-Type")?.let { sb.append("Content-Type: ").append(it).append("\r\n") }
                response.header("Content-Length")?.let { sb.append("Content-Length: ").append(it).append("\r\n") }
                response.header("Content-Range")?.let { sb.append("Content-Range: ").append(it).append("\r\n") }
                sb.append("Accept-Ranges: ").append(response.header("Accept-Ranges") ?: "bytes").append("\r\n")
                sb.append("Connection: close\r\n\r\n")
                out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
                out.flush()

                if (method != "HEAD") {
                    val bodyStream = response.body?.byteStream()
                    if (bodyStream != null) {
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val read = bodyStream.read(buf)
                            if (read <= 0) break
                            out.write(buf, 0, read)
                        }
                        out.flush()
                    }
                }
            }
        } catch (_: Throwable) {
            try {
                activeCall?.cancel()
            } catch (_: Throwable) {
            }
        } finally {
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }
    }
}
