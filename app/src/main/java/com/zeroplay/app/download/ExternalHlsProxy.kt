package com.zeroplay.app.download

import com.zeroplay.app.data.Logs
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.UUID

/**
 * Single-shot, self-destructing loopback `.m3u8` socket for **disguised HLS
 * playlists** (e.g. `.../720p/playlist.jpg`, `index.png`, `.txt`, or
 * extensionless `/hls/` manifests) when handing off to 1DM+.
 *
 * Zero `NanoHTTPD`, zero thread pools, and zero persistent background timers:
 * - Binds explicitly to IPv4 `127.0.0.1` (never `InetAddress.getLoopbackAddress()`,
 *   which resolves to IPv6 `::1` on Android ART and refuses IPv4 `127.0.0.1`
 *   connections from 1DM+).
 * - Rewrites all relative segment, key, init-map, and rendition URIs inside the
 *   `#EXTM3U` manifest to direct absolute `https://...` URLs so 1DM+ downloads
 *   every video segment straight from the remote CDN at full speed.
 * - Serves `HEAD`/`GET` (with `Range` support) with
 *   `Content-Type: application/vnd.apple.mpegurl`, then closes itself:
 *   - 20 s after the last `HEAD`/`GET` (plenty of time to tap START in 1DM+),
 *   - 25 s if never fetched (user cancelled),
 *   - 60 s absolute hard ceiling.
 *
 * Normal `.m3u8` and direct `.mp4`/`.mkv` URLs never touch this class.
 */
object ExternalHlsProxy {

    private const val HLS_MIME = "application/vnd.apple.mpegurl"
    private const val INITIAL_TIMEOUT_MS = 25_000L
    private const val POST_REQUEST_IDLE_MS = 20_000L
    private const val HARD_MAX_LIFETIME_MS = 60_000L
    private const val CLIENT_SO_TIMEOUT_MS = 5_000

    private val RE_ATTR_URI = Regex("""(?i)(URI=")([^"]+)(")""")

    private val DISGUISED_EXTS = listOf(
        ".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp", ".ico",
        ".txt", ".js", ".css", ".html", ".htm", ".xml", ".json",
        ".woff", ".woff2", ".bin", ".php", ".svg", ".dat",
    )

    private val lock = Any()
    private var activeServer: ServerSocket? = null

    /** True when [url]'s path already ends in `.m3u8` or `.m3u` so 1DM+ handles
     *  it natively without any local wrapper. */
    fun hasDirectM3u8Extension(url: String): Boolean {
        val clean = url.substringBefore('?').substringBefore('#').lowercase()
        return clean.endsWith(".m3u8") || clean.endsWith(".m3u")
    }

    /** Heuristic for URLs not flagged `isM3u8` that may still be disguised HLS
     *  manifests (e.g. `.../hls/.../playlist.jpg` or `/hls/.../playlist.mp4`).
     *  Returns false for ordinary `.mp4`/`.mkv`/`.webm` files so they skip
     *  probing completely. */
    fun looksLikeDisguisedHlsUrl(url: String): Boolean {
        val clean = url.substringBefore('?').substringBefore('#').lowercase()
        if (clean.endsWith(".m3u8") || clean.endsWith(".m3u")) return false
        if (clean.contains("/hls/") || clean.contains("/playlist") ||
            clean.contains("playlist.") || clean.contains("master.")
        ) {
            return true
        }
        if (clean.endsWith(".mp4") || clean.endsWith(".mkv") ||
            clean.endsWith(".webm") || clean.endsWith(".mov") ||
            clean.endsWith(".avi") || clean.endsWith(".m4v")
        ) {
            return false
        }
        return DISGUISED_EXTS.any { clean.endsWith(it) }
    }

    /** Rewrites all relative segment, variant, key, map, and media URIs inside
     *  [rawText] to absolute URLs resolved against [baseUrl]. Returns null if
     *  [rawText] is not a valid `#EXTM3U` playlist. */
    fun rewriteManifest(rawText: String, baseUrl: String): String? {
        val cleaned = rawText.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (!cleaned.startsWith("#EXTM3U", ignoreCase = true)) return null

        val sb = StringBuilder(cleaned.length + 1024)
        for (rawLine in cleaned.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                if (line.contains("URI=\"", ignoreCase = true)) {
                    val rewritten = RE_ATTR_URI.replace(line) { m ->
                        val resolved = resolveUrl(baseUrl, m.groupValues[2])
                        "${m.groupValues[1]}$resolved${m.groupValues[3]}"
                    }
                    sb.append(rewritten).append('\n')
                } else {
                    sb.append(line).append('\n')
                }
            } else {
                sb.append(resolveUrl(baseUrl, line)).append('\n')
            }
        }
        return sb.toString()
    }

    /** Rewrites [rawText] and spawns a single-shot IPv4 `127.0.0.1` `.m3u8`
     *  socket for 1DM+. Call from a background thread (e.g. `Dispatchers.IO`).
     *  Returns null if [rawText] is not `#EXTM3U` or the socket cannot bind. */
    fun hostManifest(rawText: String, baseUrl: String, suggestedName: String = ""): String? {
        val rewritten = rewriteManifest(rawText, baseUrl) ?: return null
        val bytes = rewritten.toByteArray(Charsets.UTF_8)
        val token = UUID.randomUUID().toString().replace("-", "").take(16)
        val slug = MediaFilenameResolver.safePathSlug(suggestedName, maxLen = 64)
        val expectedPath = if (slug.isNotBlank()) "/$token/$slug.m3u8" else "/$token.m3u8"
        val dispName = if (slug.isNotBlank()) "$slug.m3u8" else ""

        // Explicit IPv4 127.0.0.1: InetAddress.getLoopbackAddress() returns IPv6 ::1
        // on Android ART, which rejects IPv4 127.0.0.1 connections with ECONNREFUSED.
        val ipv4Loopback = InetAddress.getByAddress("127.0.0.1", byteArrayOf(127, 0, 0, 1))
        val server = runCatching {
            ServerSocket(0, 8, ipv4Loopback)
        }.getOrNull() ?: return null

        val prev: ServerSocket?
        synchronized(lock) {
            prev = activeServer
            activeServer = server
        }
        if (prev != null) runCatching { prev.close() }

        val port = server.localPort
        val localUrl = "http://127.0.0.1:$port$expectedPath"

        Thread({
            serveUntilDone(server, expectedPath, bytes, dispName)
        }, "zeroplay-hls-oneshot").apply {
            isDaemon = true
            start()
        }

        Logs.log(
            "ExternalHls",
            "one-shot .m3u8 ready (${bytes.size} bytes, bound=${server.inetAddress.hostAddress}:$port) -> $localUrl (src=${baseUrl.take(120)})",
        )
        return localUrl
    }

    private fun serveUntilDone(server: ServerSocket, expectedPath: String, bytes: ByteArray, dispName: String) {
        val startedAt = System.currentTimeMillis()
        val hardDeadline = startedAt + HARD_MAX_LIFETIME_MS
        var deadline = startedAt + INITIAL_TIMEOUT_MS
        var reqCount = 0

        try {
            while (!server.isClosed) {
                val now = System.currentTimeMillis()
                val remaining = minOf(deadline - now, hardDeadline - now)
                if (remaining <= 0L) break

                server.soTimeout = remaining.coerceIn(100L, Int.MAX_VALUE.toLong()).toInt()
                val client = try {
                    server.accept()
                } catch (_: SocketTimeoutException) {
                    break
                } catch (_: Throwable) {
                    break
                }

                if (handleClient(client, expectedPath, bytes, dispName)) {
                    reqCount++
                    deadline = System.currentTimeMillis() + POST_REQUEST_IDLE_MS
                }
            }
        } finally {
            runCatching { server.close() }
            synchronized(lock) {
                if (activeServer === server) activeServer = null
            }
            Logs.log(
                "ExternalHls",
                "one-shot .m3u8 closed (reqs=$reqCount, lived=${System.currentTimeMillis() - startedAt}ms)",
            )
        }
    }

    /** Serves one HTTP/1.1 request on [client] and closes it. Returns true if
     *  a valid `HEAD` or `GET` request for [expectedPath] was served. */
    private fun handleClient(client: Socket, expectedPath: String, bytes: ByteArray, dispName: String): Boolean {
        return runCatching {
            client.use { sock ->
                sock.soTimeout = CLIENT_SO_TIMEOUT_MS
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
                val requestLine = reader.readLine() ?: return@use false
                val parts = requestLine.split(' ')
                if (parts.size < 2) return@use false

                val method = parts[0].uppercase()
                val reqPath = parts[1].substringBefore('?').substringBefore('#')

                var rangeHeader: String? = null
                var lineCount = 0
                while (lineCount < 64) {
                    val hdr = reader.readLine() ?: break
                    if (hdr.isEmpty()) break
                    if (hdr.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = hdr.substring(6).trim()
                    }
                    lineCount++
                }

                val out = sock.getOutputStream()
                if (!reqPath.equals(expectedPath, ignoreCase = true)) {
                    out.write(
                        ("HTTP/1.1 404 Not Found\r\n" +
                            "Content-Length: 0\r\n" +
                            "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
                    )
                    out.flush()
                    return@use false
                }

                val totalLen = bytes.size.toLong()
                var start = 0L
                var end = totalLen - 1L
                var isPartial = false

                if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=", ignoreCase = true)) {
                    val spec = rangeHeader.substring(6).substringBefore(',').trim()
                    val dash = spec.indexOf('-')
                    if (dash >= 0) {
                        val sPart = spec.substring(0, dash).trim()
                        val ePart = spec.substring(dash + 1).trim()
                        if (sPart.isEmpty() && ePart.isNotEmpty()) {
                            val suffix = ePart.toLongOrNull() ?: 0L
                            start = (totalLen - suffix).coerceAtLeast(0L)
                            end = totalLen - 1L
                            isPartial = true
                        } else if (sPart.isNotEmpty()) {
                            start = sPart.toLongOrNull() ?: 0L
                            end = ePart.toLongOrNull()?.coerceAtMost(totalLen - 1L) ?: (totalLen - 1L)
                            isPartial = true
                        }
                    }
                }

                if (totalLen > 0L && (start < 0L || start >= totalLen || end < start)) {
                    out.write(
                        ("HTTP/1.1 416 Range Not Satisfiable\r\n" +
                            "Content-Range: bytes */$totalLen\r\n" +
                            "Content-Length: 0\r\n" +
                            "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
                    )
                    out.flush()
                    return@use false
                }

                val contentLen = if (totalLen == 0L) 0L else (end - start + 1L)
                val statusLine = if (isPartial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
                val headerText = buildString {
                    append(statusLine).append("\r\n")
                    append("Content-Type: ").append(HLS_MIME).append("\r\n")
                    if (dispName.isNotBlank()) {
                        append("Content-Disposition: inline; filename=\"").append(dispName).append("\"\r\n")
                    }
                    append("Content-Length: ").append(contentLen).append("\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    append("Cache-Control: no-cache\r\n")
                    if (isPartial) {
                        append("Content-Range: bytes ").append(start).append('-').append(end)
                            .append('/').append(totalLen).append("\r\n")
                    }
                    append("Connection: close\r\n\r\n")
                }

                out.write(headerText.toByteArray(Charsets.ISO_8859_1))
                if (method != "HEAD" && contentLen > 0L) {
                    out.write(bytes, start.toInt(), contentLen.toInt())
                }
                out.flush()
                method == "GET" || method == "HEAD"
            }
        }.getOrDefault(false)
    }

    private fun resolveUrl(baseUrl: String, ref: String): String {
        val trimmed = ref.trim()
        if (trimmed.isEmpty()) return trimmed
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("data:", ignoreCase = true)
        ) {
            return trimmed
        }
        return baseUrl.toHttpUrlOrNull()?.resolve(trimmed)?.toString()
            ?: runCatching { URI(baseUrl).resolve(trimmed).toString() }.getOrDefault(trimmed)
    }
}
