/* Copyright (C) 2026 nueex & Manunu-ai. SPDX-License-Identifier: GPL-3.0-or-later */
package com.nueex.psmtp

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal data class NetworkCandidate(val interfaceName: String, val ip: String, val isHotspotLikely: Boolean)

internal object HotspotIp {
    fun candidates(): List<NetworkCandidate> {
        val found = mutableListOf<NetworkCandidate>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (iface.isLoopback || !iface.isUp) continue
                val name = iface.name.orEmpty().lowercase()
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr !is Inet4Address || addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                    val ip = addr.hostAddress ?: continue
                    val hotspot = name.startsWith("ap") || name.startsWith("swlan") ||
                        name.startsWith("softap") || name.startsWith("tether") ||
                        name == "wlan1" || name == "wlan2" || name.startsWith("rndis") ||
                        ip.startsWith("192.168.43.") || ip.startsWith("192.168.49.")
                    found += NetworkCandidate(iface.name.orEmpty(), ip, hotspot)
                }
            }
        }
        return found.sortedWith(
            compareByDescending<NetworkCandidate> { it.isHotspotLikely }
                .thenByDescending { it.interfaceName.lowercase().startsWith("wlan") }
                .thenByDescending { it.ip.startsWith("192.168.") }
                .thenBy { it.interfaceName }
        ).distinctBy { it.ip }
    }

    fun bestIp(): String = candidates().firstOrNull()?.ip ?: "127.0.0.1"
}

internal data class LocalPkgMetrics(
    val bytesServed: Long = 0,
    val totalRequests: Int = 0,
    val activeConnections: Int = 0,
    val lastClientIp: String = "",
    val lastRange: String = "",
    val lastError: String = "",
    val lastActivityMs: Long = 0
)

/**
 * Thread-safe HTTP/1.1 Range (206 Partial Content) server backed by a
 * ParcelFileDescriptor + positional FileChannel reads (64-bit safe > 4 GiB).
 */
internal class LocalPkgServer(
    private val pfd: ParcelFileDescriptor,
    val displayName: String,
    val pkgSize: Long,
    preferredPort: Int = 8080,
    private val onEvent: () -> Unit = {}
) : Closeable {
    companion object {
        const val SHORT_PATH = "/p.pkg"
        private const val CHUNK_BYTES = 64 * 1024
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val SOCKET_TIMEOUT_MS = 30_000
        private const val SEND_BUFFER_BYTES = 512 * 1024
        private const val WORKER_THREADS = 6
        private val PKG_MAGIC = byteArrayOf(0x7f, 'C'.code.toByte(), 'N'.code.toByte(), 'T'.code.toByte())

        fun validatePkg(channel: FileChannel): Long {
            val size = channel.size()
            if (size < 0x440L) throw IOException("El archivo es demasiado pequeño para ser un PKG de PS4 ($size bytes).")
            val magic = ByteBuffer.allocate(4)
            var total = 0
            while (total < 4) {
                val read = channel.read(magic, total.toLong())
                if (read <= 0) throw IOException("No se pudo leer la cabecera del PKG.")
                total += read
            }
            val bytes = magic.array()
            if (!bytes.contentEquals(PKG_MAGIC)) {
                throw IOException("El archivo seleccionado no tiene cabecera válida de PKG PS4.")
            }
            return size
        }
    }

    private val stream = ParcelFileDescriptor.AutoCloseInputStream(pfd)
    private val channel: FileChannel = stream.channel
    private val serverSocket: ServerSocket = openSocket(preferredPort)
    val port: Int = serverSocket.localPort
    private val closed = AtomicBoolean(false)
    private val bytesServed = AtomicLong(0)
    private val totalRequests = AtomicInteger(0)
    private val activeConnections = AtomicInteger(0)
    @Volatile private var lastClientIp = ""
    @Volatile private var lastRange = ""
    @Volatile private var lastError = ""
    @Volatile private var lastActivityMs = 0L

    private val workers = Executors.newFixedThreadPool(WORKER_THREADS) { runnable ->
        Thread(runnable, "LocalPkg-HTTP").apply { isDaemon = true }
    }
    private val acceptThread = Thread(::acceptLoop, "LocalPkg-Accept").apply { isDaemon = true }

    private fun openSocket(preferred: Int): ServerSocket {
        for (candidate in preferred..(preferred + 10)) {
            val s = ServerSocket()
            try {
                s.reuseAddress = true
                s.receiveBufferSize = 64 * 1024
                s.bind(InetSocketAddress("0.0.0.0", candidate), 16)
                return s
            } catch (_: IOException) {
                runCatching { s.close() }
            }
        }
        val fallback = ServerSocket()
        fallback.reuseAddress = true
        fallback.bind(InetSocketAddress("0.0.0.0", 0), 16)
        return fallback
    }

    fun start() {
        acceptThread.start()
    }

    fun metrics() = LocalPkgMetrics(
        bytesServed = bytesServed.get(),
        totalRequests = totalRequests.get(),
        activeConnections = activeConnections.get(),
        lastClientIp = lastClientIp,
        lastRange = lastRange,
        lastError = lastError,
        lastActivityMs = lastActivityMs
    )

    private fun acceptLoop() {
        while (!closed.get()) {
            val client = try {
                serverSocket.accept()
            } catch (_: IOException) {
                if (!closed.get()) {
                    lastError = "Error aceptando conexión entrante."
                    onEvent()
                }
                break
            }
            if (closed.get()) {
                runCatching { client.close() }
                break
            }
            try {
                workers.execute { handleClient(client) }
            } catch (_: Exception) {
                runCatching { client.close() }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        activeConnections.incrementAndGet()
        lastClientIp = socket.inetAddress?.hostAddress.orEmpty()
        onEvent()
        try {
            socket.soTimeout = SOCKET_TIMEOUT_MS
            socket.tcpNoDelay = true
            runCatching { socket.sendBufferSize = SEND_BUFFER_BYTES }
            val input = BufferedInputStream(socket.getInputStream(), 8192)
            val output = BufferedOutputStream(socket.getOutputStream(), CHUNK_BYTES)
            val headerBlock = readHeaders(input) ?: return
            val lines = headerBlock.split("\r\n")
            val requestLine = lines.firstOrNull()?.trim().orEmpty()
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                sendSimple(output, 400, "Bad Request", "Bad request\n")
                return
            }
            val method = parts[0].uppercase()
            val rawPath = parts[1].substringBefore('?').substringBefore('#')
            if (method != "GET" && method != "HEAD") {
                sendSimple(output, 405, "Method Not Allowed", "Only GET and HEAD supported.\n")
                return
            }
            if (rawPath == "/" || rawPath == "/index.html") {
                val html = buildString {
                    append("<!doctype html><html><head><meta charset='utf-8'><title>JetBird Next</title></head>")
                    append("<body style='font-family:sans-serif;padding:24px'>")
                    append("<h2>JetBird Next — Servidor PKG</h2>")
                    append("<p><b>Archivo:</b> ").append(escapeHtml(displayName)).append("</p>")
                    append("<p><b>Tamaño:</b> ").append(formatBytes(pkgSize)).append(" (").append(pkgSize).append(" bytes)</p>")
                    append("<p><a href='").append(SHORT_PATH).append("'>").append(SHORT_PATH).append("</a></p>")
                    append("</body></html>")
                }
                sendSimple(output, 200, "OK", html, contentType = "text/html; charset=utf-8", headOnly = method == "HEAD")
                return
            }
            if (rawPath != SHORT_PATH && rawPath != "/pkg" && !rawPath.lowercase().endsWith(".pkg")) {
                sendSimple(output, 404, "Not Found", "Use $SHORT_PATH\n")
                return
            }
            val rangeHeader = lines.drop(1)
                .firstOrNull { it.startsWith("Range:", ignoreCase = true) }
                ?.substringAfter(':')?.trim()
            totalRequests.incrementAndGet()
            lastActivityMs = SystemClock.elapsedRealtime()
            val range = parseRange(rangeHeader, pkgSize)
            if (rangeHeader != null && range == null) {
                lastRange = "416 ($rangeHeader)"
                val resp = buildString {
                    append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                    append("Content-Range: bytes */").append(pkgSize).append("\r\n")
                    append("Content-Length: 0\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    append("Connection: close\r\n\r\n")
                }
                output.write(resp.toByteArray(Charsets.US_ASCII))
                output.flush()
                return
            }
            val start = range?.first ?: 0L
            val end = range?.second ?: (pkgSize - 1L)
            val length = end - start + 1L
            lastRange = if (range != null) "$start-$end" else "0-${pkgSize - 1L} (FULL)"
            val statusLine = if (range != null) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n"
            val headers = buildString {
                append(statusLine)
                append("Content-Type: application/octet-stream\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("Content-Encoding: identity\r\n")
                append("Cache-Control: no-store\r\n")
                if (range != null) {
                    append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(pkgSize).append("\r\n")
                }
                append("Content-Length: ").append(length).append("\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(headers.toByteArray(Charsets.US_ASCII))
            output.flush()
            if (method == "HEAD") return
            streamRange(output, start, length)
            output.flush()
        } catch (_: SocketTimeoutException) {
            lastError = "Timeout enviando datos a la PS4."
        } catch (err: IOException) {
            // Client abort during Range probe is normal for PS4 BGFT.
            if (!closed.get()) lastError = ""
            @Suppress("UNUSED_EXPRESSION")
            err
        } catch (err: Exception) {
            if (!closed.get()) lastError = err.message ?: err.javaClass.simpleName
        } finally {
            activeConnections.decrementAndGet()
            runCatching { socket.close() }
            onEvent()
        }
    }

    private fun streamRange(output: BufferedOutputStream, start: Long, length: Long) {
        val raw = ByteArray(CHUNK_BYTES)
        val buffer = ByteBuffer.wrap(raw)
        var position = start
        var remaining = length
        while (remaining > 0 && !closed.get()) {
            val want = minOf(remaining, CHUNK_BYTES.toLong()).toInt()
            buffer.clear()
            buffer.limit(want)
            val got = channel.read(buffer, position)
            if (got <= 0) throw IOException("Fin inesperado leyendo el PKG en offset $position.")
            output.write(raw, 0, got)
            position += got.toLong()
            remaining -= got.toLong()
            bytesServed.addAndGet(got.toLong())
            lastActivityMs = SystemClock.elapsedRealtime()
        }
    }

    private fun readHeaders(input: InputStream): String? {
        val buf = ByteArray(MAX_HEADER_BYTES)
        var len = 0
        while (len < buf.size) {
            val b = input.read()
            if (b == -1) return if (len == 0) null else String(buf, 0, len, Charsets.ISO_8859_1)
            buf[len++] = b.toByte()
            if (len >= 4 &&
                buf[len - 4] == '\r'.code.toByte() &&
                buf[len - 3] == '\n'.code.toByte() &&
                buf[len - 2] == '\r'.code.toByte() &&
                buf[len - 1] == '\n'.code.toByte()
            ) {
                return String(buf, 0, len - 4, Charsets.ISO_8859_1)
            }
        }
        return null
    }

    private fun parseRange(header: String?, total: Long): Pair<Long, Long>? {
        if (header == null || !header.startsWith("bytes=", ignoreCase = true)) return null
        val spec = header.substring(6).trim()
        if (spec.contains(',')) return null
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val startStr = spec.substring(0, dash).trim()
        val endStr = spec.substring(dash + 1).trim()
        return try {
            if (startStr.isEmpty()) {
                val suffix = endStr.toLong()
                if (suffix <= 0 || total <= 0) return null
                val start = (total - suffix).coerceAtLeast(0L)
                Pair(start, total - 1L)
            } else {
                val start = startStr.toLong()
                if (start < 0 || start >= total) return null
                val end = if (endStr.isEmpty()) total - 1L else endStr.toLong().coerceAtMost(total - 1L)
                if (end < start) return null
                Pair(start, end)
            }
        } catch (_: NumberFormatException) {
            null
        }
    }

    private fun sendSimple(
        output: BufferedOutputStream,
        code: Int,
        reason: String,
        body: String,
        contentType: String = "text/plain; charset=utf-8",
        headOnly: Boolean = false
    ) {
        val data = body.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(data.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(Charsets.US_ASCII))
        if (!headOnly) output.write(data)
        output.flush()
    }

    private fun escapeHtml(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun formatBytes(value: Long): String {
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var v = value.toDouble()
        var idx = 0
        while (v >= 1024.0 && idx < units.lastIndex) {
            v /= 1024.0
            idx++
        }
        return if (idx == 0) "$value B" else String.format("%.2f %s", v, units[idx])
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { serverSocket.close() }
        workers.shutdownNow()
        runCatching { channel.close() }
        runCatching { stream.close() }
        runCatching { pfd.close() }
    }
}
