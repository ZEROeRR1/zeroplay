package com.zeroplay.app.web

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.zeroplay.app.download.DownloadKind
import com.zeroplay.app.i18n.I18n
import com.zeroplay.app.net.Http
import org.json.JSONArray
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Isolated 7-layer audio extraction engine that activates ONLY on dedicated music
 * platforms (Monochrome, YouTube Music, JioSaavn, SoundCloud, Bandcamp, Audiomack,
 * Mixcloud, Gaana, Spotify, Amazon Music, Apple Music, Tidal, Deezer, Qobuz).
 *
 * Video sites never instantiate this class and keep their exact original WebView
 * grabber workload with zero extra JS, probing, or thread overhead.
 *
 * Extraction layers:
 *  1. MSE MediaSource / SourceBuffer.appendBuffer capture (defeats YouTube Music
 *     SABR/UMP, PO Tokens, n-param throttling, and JS-decrypted MSE streams)
 *  2. Native JioSaavn `encrypted_media_url` DES-ECB decryptor -> instant 320 kbps M4A
 *  3. Deep API & Manifest decoder (Monochrome BTS/DASH + YouTube player JSON + SoundCloud v2)
 *  4. Built-in Kotlin DASH SegmentTemplate/SegmentTimeline assembler -> single FLAC/M4A
 *  5. Web Audio API (`AudioContext.decodeAudioData`) buffer interceptor
 *  6. Chunked `Blob` download rescue + Pure-Kotlin RFC 9639 FLAC Vorbis/CoverArt tagger
 *  7. Widevine EME / CENC detection + 1-tap Cross-Platform Lossless Lookup
 */
internal class MusicWebGrabber(
    private val activity: WebViewActivity,
    private val host: Host,
) {
    interface Host {
        fun currentPageUrl(): String?
        fun currentPageTitle(): String
        fun effectiveUserAgent(): String
        fun loadUrlInWebView(url: String)
        fun evaluateJs(script: String, callback: ((String?) -> Unit)? = null)
        fun enqueueBuiltInDownload(
            url: String,
            title: String,
            kind: DownloadKind,
            extHint: String,
            headers: Map<String, String>,
        )
        fun openInIdm(
            url: String,
            title: String,
            extHint: String,
            headers: Map<String, String>,
        )
        fun playAudioInPlayer(
            url: String,
            title: String,
            qualityLabel: String,
            headers: Map<String, String>,
            isM3u8: Boolean,
            isMpd: Boolean,
        )
        fun onChipStateChanged(label: String, bgColor: Int)
        fun dp(v: Int): Int
    }

    enum class MusicPlatform(val displayName: String) {
        MONOCHROME("Monochrome"),
        YOUTUBE_MUSIC("YouTube Music"),
        JIOSAAVN("JioSaavn"),
        SPOTIFY("Spotify"),
        AMAZON_MUSIC("Amazon Music"),
        SOUNDCLOUD("SoundCloud"),
        BANDCAMP("Bandcamp"),
        AUDIOMACK("Audiomack"),
        MIXCLOUD("Mixcloud"),
        GAANA("Gaana"),
        APPLE_MUSIC("Apple Music"),
        TIDAL("Tidal"),
        DEEZER("Deezer"),
        QOBUZ("Qobuz"),
    }

    private data class CapturedAudio(
        val dedupKey: String,
        val url: String,
        val headers: Map<String, String>,
        val ext: String,
        val qualityLabel: String,
        val sizeBytes: Long,
        val bitrateKbps: Int,
        val isLossless: Boolean,
        val isM3u8: Boolean,
        val isMpd: Boolean,
        val isDrm: Boolean,
        val titleHint: String,
        val artistHint: String,
        val albumHint: String,
        val artworkUrl: String,
        val dashSegments: List<String>,
        val sourcePlatform: MusicPlatform,
        val capturedAtMs: Long,
        val contentDispositionName: String = "",
    )

    private data class AudioProbe(
        val ext: String,
        val qualityLabel: String,
        val sizeBytes: Long,
        val bitrateKbps: Int,
        val isLossless: Boolean,
        val isM3u8: Boolean,
        val isMpd: Boolean,
        val isDrm: Boolean,
        val resolvedHeaders: Map<String, String>,
        val embeddedTitle: String = "",
        val embeddedArtist: String = "",
        val embeddedAlbum: String = "",
        val contentDispositionName: String = "",
    )

    private class ActiveBlobTransfer(
        val fileName: String,
        val mime: String,
        val mediaStoreUri: Uri?,
        val legacyFile: File?,
        val out: OutputStream,
        var bytesWritten: Long = 0L,
    )

    private class MseCaptureSession(
        val bufId: String,
        val mimeType: String,
        val ext: String,
        val tempFile: File,
        var out: FileOutputStream?,
        var bytesWritten: Long = 0L,
        var chunkCount: Int = 0,
        var titleHint: String = "",
        var artistHint: String = "",
        var albumHint: String = "",
        var artworkUrl: String = "",
        var isDrm: Boolean = false,
        var updatedAtMs: Long = System.currentTimeMillis(),
    )

    private val lock = Any()
    private val captured = LinkedHashMap<String, CapturedAudio>()
    private val mseSessions = LinkedHashMap<String, MseCaptureSession>()
    private val probedKeys = ConcurrentHashMap.newKeySet<String>()
    private val blobTransfers = ConcurrentHashMap<String, ActiveBlobTransfer>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor: ExecutorService = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "zeroplay-music-grab").apply { isDaemon = true }
    }

    @Volatile var activePlatform: MusicPlatform? = null
        private set
    @Volatile private var armed: Boolean = false
    @Volatile private var armedLockedKey: String? = null
    @Volatile private var armedUntilMs: Long = 0L
    private var armedDisarmTask: Runnable? = null

    @Volatile private var liveTitle: String = ""
    @Volatile private var liveArtist: String = ""
    @Volatile private var liveAlbum: String = ""
    @Volatile private var liveArtworkUrl: String = ""
    @Volatile private var activeAudioSrc: String = ""
    @Volatile private var lastPlayAtMs: Long = 0L
    @Volatile private var drmDetected: Boolean = false
    @Volatile private var pendingMonochromeSearch: String? = null

    private fun mseCacheDir(): File = File(activity.cacheDir, "music_mse").apply { mkdirs() }

    fun setPlatform(platform: MusicPlatform?) {
        val changed = activePlatform != platform
        activePlatform = platform
        if (changed) {
            clear(keepArmed = false)
        } else {
            refreshChip()
        }
    }

    fun onPageFinished(url: String?) {
        val q = pendingMonochromeSearch
        if (!q.isNullOrBlank() && activePlatform == MusicPlatform.MONOCHROME) {
            pendingMonochromeSearch = null
            mainHandler.postDelayed({
                if (!activity.isFinishing && !activity.isDestroyed && activePlatform == MusicPlatform.MONOCHROME) {
                    injectMonochromeSearchAutofill(q)
                }
            }, 900L)
        }
        refreshChip()
    }

    fun isArmed(): Boolean = armed

    fun arm() {
        clear(keepArmed = false)
        armed = true
        armedLockedKey = null
        armedUntilMs = 0L
        refreshChip()
        Toast.makeText(
            activity,
            I18n.t("Music grabber armed — tap Play on any song"),
            Toast.LENGTH_SHORT,
        ).show()
    }

    fun disarm(showToast: Boolean) {
        armedDisarmTask?.let { mainHandler.removeCallbacks(it) }
        armedDisarmTask = null
        armed = false
        armedLockedKey = null
        armedUntilMs = 0L
        refreshChip()
        if (showToast) {
            Toast.makeText(activity, I18n.t("Music grabber cancelled"), Toast.LENGTH_SHORT).show()
        }
    }

    fun clear(keepArmed: Boolean = false) {
        synchronized(lock) {
            captured.clear()
            mseSessions.values.forEach { s ->
                runCatching { s.out?.close() }
                s.out = null
                runCatching { s.tempFile.delete() }
            }
            mseSessions.clear()
        }
        probedKeys.clear()
        liveTitle = ""
        liveArtist = ""
        liveAlbum = ""
        liveArtworkUrl = ""
        activeAudioSrc = ""
        lastPlayAtMs = 0L
        drmDetected = false
        if (!keepArmed) {
            armedDisarmTask?.let { mainHandler.removeCallbacks(it) }
            armedDisarmTask = null
            armed = false
            armedLockedKey = null
            armedUntilMs = 0L
        }
        refreshChip()
    }

    fun destroy() {
        armedDisarmTask?.let { mainHandler.removeCallbacks(it) }
        armedDisarmTask = null
        mainHandler.removeCallbacksAndMessages(null)
        synchronized(lock) {
            mseSessions.values.forEach { s ->
                runCatching { s.out?.close() }
                s.out = null
                runCatching { s.tempFile.delete() }
            }
            mseSessions.clear()
        }
        runCatching {
            File(activity.cacheDir, "music_mse").listFiles()?.forEach { runCatching { it.delete() } }
        }
        blobTransfers.values.forEach { tr ->
            runCatching { tr.out.close() }
            cleanupFailedBlob(tr)
        }
        blobTransfers.clear()
        runCatching { executor.shutdownNow() }
    }

    // ---- Native Network Request Sniffer (Music Sites Only) ----

    fun onInterceptRequest(request: WebResourceRequest) {
        if (request.isForMainFrame) return
        val platform = activePlatform ?: return
        val rawUrl = request.url.toString()
        if (!rawUrl.startsWith("http", ignoreCase = true)) return
        if (isIgnoredMusicAsset(rawUrl)) return

        val reqHeaders = request.requestHeaders
        val low = rawUrl.lowercase()

        // 1. YouTube Music: googlevideo.com/videoplayback (progressive/chunk fallback alongside MSE)
        if (platform == MusicPlatform.YOUTUBE_MUSIC || low.contains("googlevideo.com/videoplayback")) {
            val yt = parseYouTubeAudioRequest(rawUrl)
            if (yt != null) {
                recordCaptured(
                    dedupKey = yt.dedupKey,
                    url = yt.cleanUrl,
                    headers = sanitizeCapturedHeaders(reqHeaders),
                    ext = yt.ext,
                    qualityLabel = yt.qualityLabel,
                    sizeBytes = yt.sizeBytes,
                    bitrateKbps = yt.bitrateKbps,
                    isLossless = false,
                    isM3u8 = false,
                    isMpd = false,
                    isDrm = false,
                    platform = platform,
                )
                return
            }
        }

        // 2. JioSaavn CDN streams
        if (platform == MusicPlatform.JIOSAAVN && isJioSaavnMediaUrl(rawUrl)) {
            handleJioSaavnCandidate(rawUrl, reqHeaders)
            return
        }

        // 3. Direct audio URLs, Accept: audio/*, or Range-fetched audio streams
        val accept = reqHeaders?.entries?.firstOrNull { it.key.equals("Accept", true) }?.value
            ?.lowercase().orEmpty()
        val hasRange = reqHeaders?.keys?.any { it.equals("Range", true) } == true
        val looksAudio = isDirectAudioUrl(rawUrl) ||
            accept.contains("audio/") ||
            (platform == MusicPlatform.MONOCHROME && (
                low.contains("/track") || low.contains("/stream") ||
                    low.contains("tidal") || low.contains("flac") ||
                    (hasRange && !low.contains(".js") && !low.contains(".css"))
                )) ||
            (platform == MusicPlatform.SOUNDCLOUD && (low.contains("sndcdn.com") || low.contains(".m3u8"))) ||
            (platform == MusicPlatform.BANDCAMP && low.contains("bcbits.com")) ||
            (hasRange && (low.contains("/audio") || low.contains("/media/") || low.contains("/stream")))

        if (looksAudio) {
            scheduleProbe(rawUrl, reqHeaders, platform)
        }
    }

    fun onDownloadRequested(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        contentLength: Long,
    ): Boolean {
        val platform = activePlatform ?: return false
        val mimeLow = mimeType?.lowercase().orEmpty()
        val low = url.lowercase()
        val isAudio = mimeLow.startsWith("audio/") || isDirectAudioUrl(url) ||
            (platform == MusicPlatform.JIOSAAVN && isJioSaavnMediaUrl(url))
        if (!isAudio) return false

        val hdrs = buildMap {
            host.currentPageUrl()?.takeIf { it.isNotBlank() }?.let { put("Referer", it) }
            userAgent?.takeIf { it.isNotBlank() }?.let { put("User-Agent", it) }
        }
        val ext = audioExtFromMimeOrUrl(mimeLow, url).ifBlank { "m4a" }
        val qLabel = inferAudioLabel(ext, mimeLow)
        val dedup = "url:$url"
        recordCaptured(
            dedupKey = dedup,
            url = url,
            headers = hdrs,
            ext = ext,
            qualityLabel = qLabel,
            sizeBytes = contentLength,
            bitrateKbps = 0,
            isLossless = ext in LOSSLESS_EXTS,
            isM3u8 = mimeLow.contains("mpegurl") || low.substringBefore('?').endsWith(".m3u8"),
            isMpd = mimeLow.contains("dash+xml") || low.substringBefore('?').endsWith(".mpd"),
            isDrm = false,
            platform = platform,
        )
        val bestTitle = currentTrackTitle().ifBlank {
            runCatching { android.webkit.URLUtil.guessFileName(url, contentDisposition, mimeType) }
                .getOrDefault("").substringBeforeLast('.').trim()
        }.ifBlank { host.currentPageTitle() }
        val entry = synchronized(lock) { captured[dedup] }
        if (entry != null) {
            showSingleAudioActionDialog(entry.copy(titleHint = bestTitle))
        }
        return true
    }

    // ---- JS Bridge Callbacks ----

    fun onJsMediaMeta(title: String, artist: String, album: String, artworkUrl: String = "") {
        val t = title.trim().take(120)
        val a = artist.trim().take(120)
        val al = album.trim().take(120)
        val art = artworkUrl.trim().takeIf { it.startsWith("http", true) }.orEmpty()
        if (t.isBlank() && a.isBlank()) return
        val changed = t != liveTitle || a != liveArtist
        liveTitle = t
        liveArtist = a
        liveAlbum = al
        if (art.isNotBlank()) liveArtworkUrl = art
        val combined = currentTrackTitle()
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (combined.isNotBlank()) {
                for ((k, v) in captured.entries) {
                    val isCurrent = v.url == activeAudioSrc ||
                        (now - v.capturedAtMs <= 12_000L && v.titleHint.isBlank())
                    if (isCurrent) {
                        captured[k] = v.copy(
                            titleHint = combined,
                            artistHint = a.ifBlank { v.artistHint },
                            albumHint = al.ifBlank { v.albumHint },
                            artworkUrl = art.ifBlank { v.artworkUrl },
                        )
                    }
                }
                mseSessions.values.lastOrNull()?.let { mse ->
                    if (now - mse.updatedAtMs <= 15_000L && mse.titleHint.isBlank()) {
                        mse.titleHint = combined
                        mse.artistHint = a
                        mse.albumHint = al
                        if (art.isNotBlank()) mse.artworkUrl = art
                    }
                }
            }
        }
        if (changed) refreshChip()
    }

    fun onJsAudioPlayback(src: String, durationSec: Double, playing: Boolean) {
        val platform = activePlatform ?: return
        val clean = src.trim()
        if (clean.isNotBlank()) activeAudioSrc = clean
        if (playing) lastPlayAtMs = System.currentTimeMillis()
        if (clean.startsWith("http", ignoreCase = true) && (durationSec == 0.0 || durationSec >= 10.0)) {
            if (platform == MusicPlatform.JIOSAAVN && isJioSaavnMediaUrl(clean)) {
                handleJioSaavnCandidate(clean, null)
            } else {
                scheduleProbe(clean, null, platform)
            }
        }
        refreshChip()
    }

    fun onJsFoundAudio(
        url: String,
        referer: String,
        mimeType: String,
        qualityHint: String,
        bitDepth: Int,
        sampleRate: Int,
        isM3u8: Boolean,
        isMpd: Boolean,
        isDrm: Boolean,
    ) {
        val platform = activePlatform ?: return
        val clean = url.trim()
        if (!clean.startsWith("http", ignoreCase = true) || isIgnoredMusicAsset(clean)) return

        if (platform == MusicPlatform.YOUTUBE_MUSIC || clean.contains("googlevideo.com/videoplayback", true)) {
            val yt = parseYouTubeAudioRequest(clean)
            if (yt != null) {
                val hdrs = if (referer.isNotBlank()) mapOf("Referer" to referer) else emptyMap()
                recordCaptured(
                    dedupKey = yt.dedupKey,
                    url = yt.cleanUrl,
                    headers = hdrs,
                    ext = yt.ext,
                    qualityLabel = yt.qualityLabel,
                    sizeBytes = yt.sizeBytes,
                    bitrateKbps = yt.bitrateKbps,
                    isLossless = false,
                    isM3u8 = false,
                    isMpd = false,
                    isDrm = isDrm,
                    platform = platform,
                )
                return
            }
        }

        if (platform == MusicPlatform.JIOSAAVN && isJioSaavnMediaUrl(clean)) {
            val hdrs = if (referer.isNotBlank()) mapOf("Referer" to referer) else null
            handleJioSaavnCandidate(clean, hdrs)
            return
        }

        val mimeLow = mimeType.lowercase()
        val ext = when {
            isM3u8 -> "m3u8"
            isMpd -> "mpd"
            else -> audioExtFromMimeOrUrl(mimeLow, clean)
        }
        val flacDetail = if (bitDepth > 0 && sampleRate > 0) {
            val khz = if (sampleRate % 1000 == 0) "${sampleRate / 1000}"
            else String.format(Locale.US, "%.1f", sampleRate / 1000.0)
            val fmt = if (ext.equals("flac", true) || mimeLow.contains("flac")) "FLAC" else ext.uppercase().ifBlank { "Hi-Res" }
            "$bitDepth-bit/${khz}kHz \u00B7 $fmt"
        } else ""
        val qLabel = when {
            flacDetail.isNotBlank() -> flacDetail
            qualityHint.isNotBlank() -> qualityHint
            isM3u8 -> "HLS \u00B7 Audio"
            isMpd -> "DASH \u00B7 Audio"
            else -> inferAudioLabel(ext, mimeLow)
        }
        val hdrs = buildMap {
            if (referer.isNotBlank()) {
                put("Referer", referer)
                originOf(referer)?.let { put("Origin", it) }
            }
        }
        val dedup = "url:$clean"
        recordCaptured(
            dedupKey = dedup,
            url = clean,
            headers = hdrs,
            ext = ext,
            qualityLabel = qLabel,
            sizeBytes = -1L,
            bitrateKbps = 0,
            isLossless = ext in LOSSLESS_EXTS || mimeLow.contains("flac") || bitDepth >= 16,
            isM3u8 = isM3u8,
            isMpd = isMpd,
            isDrm = isDrm,
            platform = platform,
        )
        if (!isM3u8 && !isMpd && !isDrm) {
            scheduleProbe(clean, hdrs, platform, allowSizeUpdate = true)
        }
    }

    /** Layer 2: Native JioSaavn `encrypted_media_url` DES-ECB decryptor (key: 38346591). */
    fun onJsSaavnEncrypted(
        encryptedUrl: String,
        title: String,
        artist: String,
        album: String,
        artworkUrl: String,
        has320: Boolean,
    ) {
        if (activePlatform != MusicPlatform.JIOSAAVN) return
        val decrypted = decryptJioSaavnUrl(encryptedUrl) ?: return
        val cleanTitle = buildTrackTitle(title, artist)
        if (title.isNotBlank() || artist.isNotBlank()) {
            onJsMediaMeta(title, artist, album, artworkUrl)
        }
        val url320 = decrypted.replace("_96.", "_320.").replace("_160.", "_320.")
        val url160 = decrypted.replace("_96.", "_160.")
        val hdrs = buildMap {
            host.currentPageUrl()?.takeIf { it.isNotBlank() }?.let { put("Referer", it) }
        }
        if (has320) {
            recordCaptured(
                dedupKey = "saavn-dec:$url320",
                url = url320,
                headers = hdrs,
                ext = "m4a",
                qualityLabel = "320kbps \u00B7 M4A (Decrypted)",
                sizeBytes = -1L,
                bitrateKbps = 320,
                isLossless = false,
                isM3u8 = false,
                isMpd = false,
                isDrm = false,
                platform = MusicPlatform.JIOSAAVN,
                titleOverride = cleanTitle,
                artistOverride = artist,
                albumOverride = album,
                artworkOverride = artworkUrl,
            )
            scheduleProbe(
                url = url320,
                reqHeaders = hdrs,
                platform = MusicPlatform.JIOSAAVN,
                allowSizeUpdate = true,
                dedupOverride = "saavn-dec:$url320",
                labelOverride = "320kbps \u00B7 M4A (Decrypted)",
                bitrateOverride = 320,
            )
        } else {
            recordCaptured(
                dedupKey = "saavn-dec:$url160",
                url = url160,
                headers = hdrs,
                ext = "m4a",
                qualityLabel = "160kbps \u00B7 M4A (Decrypted)",
                sizeBytes = -1L,
                bitrateKbps = 160,
                isLossless = false,
                isM3u8 = false,
                isMpd = false,
                isDrm = false,
                platform = MusicPlatform.JIOSAAVN,
                titleOverride = cleanTitle,
                artistOverride = artist,
                albumOverride = album,
                artworkOverride = artworkUrl,
            )
            scheduleProbe(
                url = url160,
                reqHeaders = hdrs,
                platform = MusicPlatform.JIOSAAVN,
                allowSizeUpdate = true,
                dedupOverride = "saavn-dec:$url160",
                labelOverride = "160kbps \u00B7 M4A (Decrypted)",
                bitrateOverride = 160,
            )
        }
    }

    /** Layer 3/4: DASH MPD XML decoder (supports both single <BaseURL> and <SegmentTemplate>). */
    fun onJsDashManifest(
        mpdXml: String,
        baseUrl: String,
        qualityHint: String,
        bitDepth: Int,
        sampleRate: Int,
    ) {
        val platform = activePlatform ?: return
        if (mpdXml.isBlank()) return
        val isDrm = DRM_MARKER_RE.containsMatchIn(mpdXml)
        val mimeMatch = Regex("mimeType=\"([^\"]+)\"", RegexOption.IGNORE_CASE).find(mpdXml)
        val mimeLow = mimeMatch?.groupValues?.getOrNull(1)?.lowercase().orEmpty()
        val codecMatch = Regex("codecs=\"([^\"]+)\"", RegexOption.IGNORE_CASE).find(mpdXml)
        val codecsLow = codecMatch?.groupValues?.getOrNull(1)?.lowercase().orEmpty()
        val isFlac = mimeLow.contains("flac") || codecsLow.contains("flac")
        val ext = when {
            isFlac -> "flac"
            mimeLow.contains("webm") || codecsLow.contains("opus") -> "webm"
            else -> "m4a"
        }
        val label = if (bitDepth > 0 && sampleRate > 0) {
            val khz = if (sampleRate % 1000 == 0) "${sampleRate / 1000}"
            else String.format(Locale.US, "%.1f", sampleRate / 1000.0)
            "$bitDepth-bit/${khz}kHz \u00B7 ${ext.uppercase()}"
        } else {
            qualityHint.ifBlank { inferAudioLabel(ext, mimeLow) }
        }
        val hdrs = buildMap {
            val ref = baseUrl.ifBlank { host.currentPageUrl().orEmpty() }
            if (ref.isNotBlank()) {
                put("Referer", ref)
                originOf(ref)?.let { put("Origin", it) }
            }
        }

        // Case A: Single-file <BaseURL> inside MPD
        val baseMatch = Regex("""<BaseURL[^>]*>(https?://[^<]+)</BaseURL>""", RegexOption.IGNORE_CASE).find(mpdXml)
        val segList = expandDashSegments(mpdXml, baseUrl)

        if (segList.size >= 2) {
            val key = "dash:${segList.first().hashCode().toUInt().toString(16)}:${segList.size}"
            recordCaptured(
                dedupKey = key,
                url = segList.first(),
                headers = hdrs,
                ext = ext,
                qualityLabel = "$label (DASH \u00B7 ${segList.size} segs)",
                sizeBytes = -1L,
                bitrateKbps = if (isFlac) 1411 else 256,
                isLossless = isFlac,
                isM3u8 = false,
                isMpd = true,
                isDrm = isDrm,
                platform = platform,
                dashSegments = segList,
            )
        } else if (baseMatch != null) {
            val direct = baseMatch.groupValues[1].replace("&amp;", "&").trim()
            recordCaptured(
                dedupKey = "url:$direct",
                url = direct,
                headers = hdrs,
                ext = ext,
                qualityLabel = label,
                sizeBytes = -1L,
                bitrateKbps = if (isFlac) 1411 else 256,
                isLossless = isFlac,
                isM3u8 = false,
                isMpd = false,
                isDrm = isDrm,
                platform = platform,
            )
            if (!isDrm) scheduleProbe(direct, hdrs, platform, allowSizeUpdate = true)
        }
    }

    /** Layer 1: MSE SourceBuffer.appendBuffer real-time stream capture (defeats YouTube SABR/UMP). */
    fun onJsMseStart(bufId: String, mimeType: String) {
        if (activePlatform == null || bufId.isBlank()) return
        val low = mimeType.lowercase()
        val ext = when {
            low.contains("flac") -> "flac"
            low.contains("webm") || low.contains("opus") -> "webm"
            low.contains("ogg") -> "ogg"
            low.contains("mpeg") || low.contains("mp3") -> "mp3"
            else -> "m4a"
        }
        val safeId = bufId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(32)
        val file = File(mseCacheDir(), "mse_${safeId}_${System.currentTimeMillis()}.$ext")
        runCatching {
            val fos = FileOutputStream(file)
            synchronized(lock) {
                mseSessions[bufId]?.let { old ->
                    runCatching { old.out?.close() }
                    runCatching { old.tempFile.delete() }
                }
                mseSessions[bufId] = MseCaptureSession(
                    bufId = bufId,
                    mimeType = mimeType,
                    ext = ext,
                    tempFile = file,
                    out = fos,
                    titleHint = currentTrackTitle(),
                    artistHint = liveArtist,
                    albumHint = liveAlbum,
                    artworkUrl = liveArtworkUrl,
                )
                while (mseSessions.size > MAX_MSE_SESSIONS) {
                    val oldestKey = mseSessions.keys.firstOrNull() ?: break
                    mseSessions.remove(oldestKey)?.let { old ->
                        runCatching { old.out?.close() }
                        runCatching { old.tempFile.delete() }
                    }
                }
            }
        }
    }

    fun onJsMseChunk(bufId: String, base64Chunk: String, isInit: Boolean) {
        if (activePlatform == null || bufId.isBlank() || base64Chunk.isEmpty()) return
        val bytes = runCatching { Base64.decode(base64Chunk, Base64.DEFAULT) }.getOrNull() ?: return
        if (bytes.isEmpty()) return

        val cencEncrypted = isInit && looksLikeCencEncryptedInit(bytes)
        if (cencEncrypted) {
            drmDetected = true
            synchronized(lock) {
                mseSessions[bufId]?.let { s ->
                    s.isDrm = true
                    runCatching { s.out?.close() }
                    s.out = null
                    runCatching { s.tempFile.delete() }
                }
            }
            refreshChip()
            return
        }

        var shouldRefresh = false
        synchronized(lock) {
            val sess = mseSessions[bufId] ?: return
            if (sess.isDrm) return
            // Cap single MSE temp capture at 120 MB to protect flash storage
            if (sess.bytesWritten + bytes.size > MAX_MSE_BYTES) return
            // If a brand new init segment arrives after substantial audio was already written,
            // it's a new song reusing the same SourceBuffer -> rotate cleanly to a fresh file.
            if (isInit && sess.bytesWritten > 256_000L) {
                runCatching { sess.out?.close() }
                runCatching { sess.tempFile.delete() }
                sess.out = runCatching { FileOutputStream(sess.tempFile) }.getOrNull()
                sess.bytesWritten = 0L
                sess.chunkCount = 0
                sess.titleHint = currentTrackTitle()
                sess.artistHint = liveArtist
                sess.albumHint = liveAlbum
                sess.artworkUrl = liveArtworkUrl
                shouldRefresh = true
            }
            val out = sess.out ?: return
            runCatching {
                out.write(bytes)
                val prevBucket = sess.bytesWritten / 512_000L
                sess.bytesWritten += bytes.size
                sess.chunkCount++
                sess.updatedAtMs = System.currentTimeMillis()
                if (sess.titleHint.isBlank()) {
                    sess.titleHint = currentTrackTitle()
                    sess.artistHint = liveArtist
                    sess.albumHint = liveAlbum
                    sess.artworkUrl = liveArtworkUrl
                }
                if (sess.chunkCount == 2 || (sess.bytesWritten / 512_000L) != prevBucket) {
                    shouldRefresh = true
                }
            }
        }
        if (shouldRefresh) refreshChip()
    }

    fun onJsDrmDetected(keySystem: String) {
        if (activePlatform == null) return
        drmDetected = true
        refreshChip()
    }

    // ---- Chunked Blob Saver (Monochrome Tagged FLAC + WebAudio decodeAudioData) ----

    fun onBlobStart(transferId: String, fileName: String, mime: String) {
        if (transferId.isBlank()) return
        val rawExt = fileName.substringAfterLast('.', "").takeIf { it.length in 2..5 }
            ?: audioExtFromMimeOrUrl(mime.lowercase(), "").ifBlank { "flac" }
        val resolvedBlob = com.zeroplay.app.download.MediaFilenameResolver.resolveAudioName(
            trackTitle = liveTitle.takeIf { it.isNotBlank() },
            artist = liveArtist.takeIf { it.isNotBlank() },
            album = liveAlbum.takeIf { it.isNotBlank() },
            contentDispositionFilename = fileName.takeIf { it.isNotBlank() },
            pageTitle = host.currentPageTitle(),
            platformName = activePlatform?.displayName,
            pageUrl = host.currentPageUrl(),
        )
        val cleanName = sanitizeFileName("${resolvedBlob.fileBaseName}.$rawExt")
        val safeMime = mime.ifBlank { mimeForExt(cleanName.substringAfterLast('.', "flac")) }
        runCatching {
            val transfer = openPublicMusicOutput(cleanName, safeMime)
            if (transfer != null) {
                blobTransfers[transferId] = transfer
                mainHandler.post {
                    Toast.makeText(activity, I18n.t("Saving $cleanName…"), Toast.LENGTH_SHORT).show()
                }
            }
        }.onFailure {
            mainHandler.post {
                Toast.makeText(activity, I18n.t("Could not save audio file"), Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun onBlobChunk(transferId: String, base64Chunk: String) {
        val tr = blobTransfers[transferId] ?: return
        if (base64Chunk.isEmpty()) return
        runCatching {
            val bytes = Base64.decode(base64Chunk, Base64.DEFAULT)
            tr.out.write(bytes)
            tr.bytesWritten += bytes.size
        }.onFailure {
            blobTransfers.remove(transferId)
            runCatching { tr.out.close() }
            cleanupFailedBlob(tr)
        }
    }

    fun onBlobEnd(transferId: String, ok: Boolean) {
        val tr = blobTransfers.remove(transferId) ?: return
        runCatching {
            tr.out.flush()
            tr.out.close()
        }
        if (!ok || tr.bytesWritten <= 0L) {
            cleanupFailedBlob(tr)
            mainHandler.post {
                Toast.makeText(activity, I18n.t("Audio save cancelled"), Toast.LENGTH_SHORT).show()
            }
            return
        }
        finalizePublicMusicOutput(tr)
        mainHandler.post {
            Toast.makeText(
                activity,
                I18n.t("Saved ${tr.fileName}${formatSize(tr.bytesWritten)} to Downloads/ZeroPlayMusic"),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun openPublicMusicOutput(fileName: String, mime: String): ActiveBlobTransfer? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ZeroPlayMusic")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = activity.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: return null
            val out = resolver.openOutputStream(uri) ?: run {
                runCatching { resolver.delete(uri, null, null) }
                return null
            }
            return ActiveBlobTransfer(fileName, mime, uri, null, out)
        }
        @Suppress("DEPRECATION")
        val baseDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val dir = File(baseDir, "ZeroPlayMusic").apply { mkdirs() }
        val file = File(dir, fileName)
        return ActiveBlobTransfer(fileName, mime, null, file, FileOutputStream(file))
    }

    private fun finalizePublicMusicOutput(tr: ActiveBlobTransfer) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && tr.mediaStoreUri != null) {
            runCatching {
                val cv = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                activity.contentResolver.update(tr.mediaStoreUri, cv, null, null)
            }
        }
        tr.legacyFile?.let { f ->
            runCatching {
                MediaScannerConnection.scanFile(activity, arrayOf(f.absolutePath), arrayOf(tr.mime), null)
            }
        }
    }

    private fun cleanupFailedBlob(tr: ActiveBlobTransfer) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && tr.mediaStoreUri != null) {
            runCatching { activity.contentResolver.delete(tr.mediaStoreUri, null, null) }
        }
        tr.legacyFile?.let { runCatching { it.delete() } }
    }

    // ---- Local Export Helpers (MSE Capture, DASH Stitcher, FLAC Direct + Tagging) ----

    private fun exportMseSession(bufId: String) {
        val snap = synchronized(lock) {
            val s = mseSessions[bufId] ?: return
            if (s.isDrm || s.bytesWritten < 64_000L) return
            runCatching { s.out?.flush() }
            val resMse = com.zeroplay.app.download.MediaFilenameResolver.resolveAudioName(
                trackTitle = s.titleHint.ifBlank { liveTitle },
                artist = s.artistHint.ifBlank { liveArtist },
                album = s.albumHint.ifBlank { liveAlbum },
                pageTitle = host.currentPageTitle(),
                platformName = activePlatform?.displayName,
                pageUrl = host.currentPageUrl(),
            )
            val title = resMse.fileBaseName
            val art = s.artworkUrl.ifBlank { liveArtworkUrl }
            val copyTmp = File(mseCacheDir(), "export_${System.currentTimeMillis()}.${s.ext}")
            runCatching { s.tempFile.copyTo(copyTmp, overwrite = true) }.getOrNull() ?: return
            MseExportPlan(copyTmp, sanitizeFileName(title).take(90), s.artistHint.ifBlank { liveArtist }, s.albumHint.ifBlank { liveAlbum }, art, s.ext)
        }
        Toast.makeText(activity, I18n.t("Saving MSE audio capture…"), Toast.LENGTH_SHORT).show()
        executor.execute {
            try {
                val finalFile = if (snap.ext == "flac") {
                    maybeTagFlacFile(snap.tempFile, snap.title, snap.artist, snap.album, snap.artworkUrl)
                } else {
                    snap.tempFile
                }
                val fileName = "${snap.title}.${snap.ext}"
                val mime = mimeForExt(snap.ext)
                val saved = writeFileToPublicMusic(finalFile, fileName, mime)
                if (finalFile !== snap.tempFile) runCatching { finalFile.delete() }
                runCatching { snap.tempFile.delete() }
                mainHandler.post {
                    if (saved > 0L) {
                        Toast.makeText(
                            activity,
                            I18n.t("Saved $fileName${formatSize(saved)} to Downloads/ZeroPlayMusic"),
                            Toast.LENGTH_LONG,
                        ).show()
                    } else {
                        Toast.makeText(activity, I18n.t("Failed to save MSE capture"), Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (_: Throwable) {
                runCatching { snap.tempFile.delete() }
                mainHandler.post {
                    Toast.makeText(activity, I18n.t("Failed to save MSE capture"), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private data class MseExportPlan(
        val tempFile: File,
        val title: String,
        val artist: String,
        val album: String,
        val artworkUrl: String,
        val ext: String,
    )

    private fun downloadAndTagDirectFlac(item: CapturedAudio) {
        val title = bestTitleFor(item)
        val fileName = "${sanitizeFileName(title).take(90)}.flac"
        Toast.makeText(activity, I18n.t("Downloading & tagging $fileName…"), Toast.LENGTH_SHORT).show()
        executor.execute {
            val rawTmp = File(mseCacheDir(), "dl_${System.currentTimeMillis()}.flac")
            try {
                val reqH = buildDownloadHeaders(item.url, item.headers)
                val resp = Http.get(item.url, reqH)
                resp.use { r ->
                    if (!r.isSuccessful) throw IllegalStateException("HTTP ${r.code}")
                    val input = r.body?.byteStream() ?: throw IllegalStateException("Empty body")
                    FileOutputStream(rawTmp).use { out -> input.copyTo(out, 65_536) }
                }
                val tagged = maybeTagFlacFile(
                    rawTmp,
                    titleOnlyFrom(title, item.artistHint.ifBlank { liveArtist }),
                    item.artistHint.ifBlank { liveArtist },
                    item.albumHint.ifBlank { liveAlbum },
                    item.artworkUrl.ifBlank { liveArtworkUrl },
                )
                val saved = writeFileToPublicMusic(tagged, fileName, "audio/flac")
                if (tagged !== rawTmp) runCatching { tagged.delete() }
                runCatching { rawTmp.delete() }
                mainHandler.post {
                    if (saved > 0L) {
                        Toast.makeText(
                            activity,
                            I18n.t("Saved tagged $fileName${formatSize(saved)} to Downloads/ZeroPlayMusic"),
                            Toast.LENGTH_LONG,
                        ).show()
                    } else {
                        Toast.makeText(activity, I18n.t("Download failed"), Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (t: Throwable) {
                runCatching { rawTmp.delete() }
                mainHandler.post {
                    Toast.makeText(
                        activity,
                        I18n.t("FLAC download failed: ${t.message ?: "error"}"),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    /** Layer 4: Stitches DASH SegmentTemplate/SegmentTimeline segments into a single playable audio file. */
    private fun downloadDashSegments(item: CapturedAudio) {
        val segs = item.dashSegments
        if (segs.isEmpty()) return
        val title = bestTitleFor(item)
        val ext = item.ext.ifBlank { "m4a" }
        val fileName = "${sanitizeFileName(title).take(90)}.$ext"
        Toast.makeText(
            activity,
            I18n.t("Assembling ${segs.size} DASH audio segments…"),
            Toast.LENGTH_SHORT,
        ).show()
        executor.execute {
            val tmpFile = File(mseCacheDir(), "dash_${System.currentTimeMillis()}.$ext")
            try {
                FileOutputStream(tmpFile).use { out ->
                    for (segUrl in segs) {
                        val reqH = buildDownloadHeaders(segUrl, item.headers)
                        Http.get(segUrl, reqH).use { r ->
                            if (!r.isSuccessful) throw IllegalStateException("Segment HTTP ${r.code}")
                            val body = r.body?.byteStream() ?: throw IllegalStateException("Empty segment")
                            body.copyTo(out, 32_768)
                        }
                    }
                    out.flush()
                }
                val finalFile = if (ext == "flac") {
                    maybeTagFlacFile(
                        tmpFile,
                        titleOnlyFrom(title, item.artistHint.ifBlank { liveArtist }),
                        item.artistHint.ifBlank { liveArtist },
                        item.albumHint.ifBlank { liveAlbum },
                        item.artworkUrl.ifBlank { liveArtworkUrl },
                    )
                } else {
                    tmpFile
                }
                val saved = writeFileToPublicMusic(finalFile, fileName, mimeForExt(ext))
                if (finalFile !== tmpFile) runCatching { finalFile.delete() }
                runCatching { tmpFile.delete() }
                mainHandler.post {
                    if (saved > 0L) {
                        Toast.makeText(
                            activity,
                            I18n.t("Saved $fileName${formatSize(saved)} to Downloads/ZeroPlayMusic"),
                            Toast.LENGTH_LONG,
                        ).show()
                    } else {
                        Toast.makeText(activity, I18n.t("DASH assembly failed"), Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (t: Throwable) {
                runCatching { tmpFile.delete() }
                mainHandler.post {
                    Toast.makeText(
                        activity,
                        I18n.t("DASH download failed: ${t.message ?: "error"}"),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    private fun writeFileToPublicMusic(src: File, fileName: String, mime: String): Long {
        if (!src.exists() || src.length() <= 0L) return -1L
        val tr = openPublicMusicOutput(fileName, mime) ?: return -1L
        return try {
            FileInputStream(src).use { input ->
                val buf = ByteArray(65_536)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    tr.out.write(buf, 0, n)
                    tr.bytesWritten += n
                }
            }
            tr.out.flush()
            tr.out.close()
            finalizePublicMusicOutput(tr)
            tr.bytesWritten
        } catch (_: Throwable) {
            runCatching { tr.out.close() }
            cleanupFailedBlob(tr)
            -1L
        }
    }

    /** Pure-Kotlin RFC 9639 FLAC VORBIS_COMMENT + PICTURE cover-art injector (Archive Tune ready). */
    private fun maybeTagFlacFile(
        src: File,
        title: String,
        artist: String,
        album: String,
        artworkUrl: String,
    ): File {
        if (title.isBlank() && artist.isBlank() && album.isBlank() && artworkUrl.isBlank()) return src
        return runCatching {
            val bis = BufferedInputStream(FileInputStream(src), 65_536)
            bis.use { input ->
                val magic = ByteArray(4)
                if (input.read(magic) != 4 ||
                    magic[0] != 0x66.toByte() || magic[1] != 0x4C.toByte() ||
                    magic[2] != 0x61.toByte() || magic[3] != 0x43.toByte()
                ) {
                    return@runCatching src
                }
                var streamInfo: ByteArray? = null
                val preserved = ArrayList<Pair<Int, ByteArray>>()
                var hasVorbis = false
                var hasPicture = false
                val hdr = ByteArray(4)
                while (true) {
                    if (readFully(input, hdr) != 4) return@runCatching src
                    val isLast = (hdr[0].toInt() and 0x80) != 0
                    val btype = hdr[0].toInt() and 0x7F
                    val blen = ((hdr[1].toInt() and 0xFF) shl 16) or
                        ((hdr[2].toInt() and 0xFF) shl 8) or
                        (hdr[3].toInt() and 0xFF)
                    if (blen < 0 || blen > 8 * 1024 * 1024) return@runCatching src
                    val payload = ByteArray(blen)
                    if (blen > 0 && readFully(input, payload) != blen) return@runCatching src
                    when (btype) {
                        0 -> if (streamInfo == null) streamInfo = payload
                        1 -> {} // Drop padding
                        4 -> { hasVorbis = true; preserved.add(btype to payload) }
                        6 -> { hasPicture = true; preserved.add(btype to payload) }
                        else -> preserved.add(btype to payload)
                    }
                    if (isLast) break
                }
                val si = streamInfo ?: return@runCatching src
                if (hasVorbis && (hasPicture || artworkUrl.isBlank())) return@runCatching src

                val blocks = ArrayList<Pair<Int, ByteArray>>()
                blocks.add(0 to si)
                blocks.addAll(preserved)

                if (!hasVorbis) {
                    val tags = ArrayList<String>(3)
                    if (title.isNotBlank()) tags.add("TITLE=$title")
                    if (artist.isNotBlank()) tags.add("ARTIST=$artist")
                    if (album.isNotBlank()) tags.add("ALBUM=$album")
                    if (tags.isNotEmpty()) {
                        blocks.add(4 to buildVorbisCommentBlock(tags))
                    }
                }
                if (!hasPicture && artworkUrl.startsWith("http", ignoreCase = true)) {
                    fetchCoverArt(artworkUrl)?.let { (artBytes, artMime) ->
                        blocks.add(6 to buildFlacPictureBlock(artBytes, artMime))
                    }
                }

                val taggedFile = File(mseCacheDir(), "tagged_${System.currentTimeMillis()}.flac")
                FileOutputStream(taggedFile).use { out ->
                    out.write(magic)
                    for ((idx, pair) in blocks.withIndex()) {
                        val (btype, payload) = pair
                        val lastFlag = if (idx == blocks.lastIndex) 0x80 else 0x00
                        val len = payload.size
                        out.write(lastFlag or (btype and 0x7F))
                        out.write((len ushr 16) and 0xFF)
                        out.write((len ushr 8) and 0xFF)
                        out.write(len and 0xFF)
                        out.write(payload)
                    }
                    input.copyTo(out, 65_536)
                    out.flush()
                }
                taggedFile
            }
        }.getOrDefault(src)
    }

    private fun readFully(input: BufferedInputStream, dst: ByteArray): Int {
        var total = 0
        while (total < dst.size) {
            val n = input.read(dst, total, dst.size - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun buildVorbisCommentBlock(tags: List<String>): ByteArray {
        val baos = ByteArrayOutputStream()
        fun writeLe32(v: Int) {
            baos.write(v and 0xFF)
            baos.write((v ushr 8) and 0xFF)
            baos.write((v ushr 16) and 0xFF)
            baos.write((v ushr 24) and 0xFF)
        }
        val vendor = "ZeroPlay".toByteArray(Charsets.UTF_8)
        writeLe32(vendor.size)
        baos.write(vendor)
        writeLe32(tags.size)
        for (t in tags) {
            val b = t.toByteArray(Charsets.UTF_8)
            writeLe32(b.size)
            baos.write(b)
        }
        return baos.toByteArray()
    }

    private fun buildFlacPictureBlock(artBytes: ByteArray, mime: String): ByteArray {
        val baos = ByteArrayOutputStream(artBytes.size + 64)
        fun writeBe32(v: Int) {
            baos.write((v ushr 24) and 0xFF)
            baos.write((v ushr 16) and 0xFF)
            baos.write((v ushr 8) and 0xFF)
            baos.write(v and 0xFF)
        }
        val mimeB = mime.toByteArray(Charsets.US_ASCII)
        writeBe32(3) // Front Cover
        writeBe32(mimeB.size)
        baos.write(mimeB)
        writeBe32(0) // description
        writeBe32(0); writeBe32(0); writeBe32(0); writeBe32(0) // width, height, depth, colors
        writeBe32(artBytes.size)
        baos.write(artBytes)
        return baos.toByteArray()
    }

    private fun fetchCoverArt(url: String): Pair<ByteArray, String>? {
        return runCatching {
            Http.get(url, mapOf("User-Agent" to host.effectiveUserAgent())).use { r ->
                if (!r.isSuccessful) return@use null
                val bytes = readUpTo(r, 2 * 1024 * 1024) ?: return@use null
                if (bytes.size < 256) return@use null
                val ct = r.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase().orEmpty()
                val mime = when {
                    ct == "image/png" || (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte()) -> "image/png"
                    else -> "image/jpeg"
                }
                bytes to mime
            }
        }.getOrNull()
    }

    private fun buildDownloadHeaders(url: String, existing: Map<String, String>): Map<String, String> {
        return LinkedHashMap<String, String>().apply {
            existing.forEach { (k, v) ->
                if (k.isNotBlank() && v.isNotBlank() && !k.equals("Range", true)) put(k, v)
            }
            if (keys.none { it.equals("Referer", true) }) {
                host.currentPageUrl()?.takeIf { it.isNotBlank() }?.let { put("Referer", it) }
            }
            if (keys.none { it.equals("User-Agent", true) }) {
                put("User-Agent", host.effectiveUserAgent())
            }
            if (keys.none { it.equals("Cookie", true) }) {
                runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
                    ?.takeIf { it.isNotBlank() }?.let { put("Cookie", it) }
            }
        }
    }

    // ---- Floating Chip & Grab Sheet UI ----

    fun refreshChip() {
        val list = rankedEntries()
        val top = list.firstOrNull { !it.isDrm }
        val activeMse = bestMseSession()
        val platform = activePlatform
        val totalCount = list.count { !it.isDrm } + if (activeMse != null) 1 else 0
        val label: String
        val color: Int
        when {
            armed && totalCount > 0 -> {
                val tag = (top?.ext ?: activeMse?.ext).orEmpty().uppercase().ifBlank { "Audio" }
                label = "\uD83C\uDFB5 $tag ($totalCount) \u2713"
                color = 0xE62E7D32.toInt()
            }
            armed -> {
                label = "\uD83C\uDFAF Play a song\u2026"
                color = 0xE6EF6C00.toInt()
            }
            top != null -> {
                val tag = top.ext.uppercase().ifBlank { "Audio" }
                label = "\uD83C\uDFB5 $tag ($totalCount)"
                color = 0xE600796B.toInt()
            }
            activeMse != null -> {
                val mb = formatSize(activeMse.bytesWritten).replace(" \u00B7 ", "")
                label = "\u26A1 MSE ${activeMse.ext.uppercase()} ($mb)"
                color = 0xE600695C.toInt()
            }
            drmDetected -> {
                label = "\uD83D\uDD12 DRM \u00B7 Find FLAC"
                color = 0xE66A1B9A.toInt()
            }
            platform != null -> {
                label = "\uD83C\uDFB5 Audio"
                color = 0xCC004D40.toInt()
            }
            else -> return
        }
        host.onChipStateChanged(label, color)
    }

    private fun bestMseSession(): MseCaptureSession? = synchronized(lock) {
        mseSessions.values
            .filter { !it.isDrm && it.bytesWritten >= 64_000L }
            .maxByOrNull { it.updatedAtMs }
    }

    fun openGrabSheet() {
        val platform = activePlatform ?: return
        host.evaluateJs(METADATA_PING_JS) {
            mainHandler.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                val cleanTracks = rankedEntries().filterNot { it.isDrm }
                val mseList = synchronized(lock) {
                    mseSessions.values
                        .filter { !it.isDrm && it.bytesWritten >= 64_000L }
                        .sortedByDescending { it.updatedAtMs }
                }
                if (cleanTracks.isEmpty() && mseList.isEmpty() && drmDetected) {
                    showDrmHandoffDialog(platform)
                    return@post
                }
                if (cleanTracks.isEmpty() && mseList.isEmpty()) {
                    host.evaluateJs(AUDIO_DOM_SCAN_JS) { raw ->
                        val urls = parseJsonStringArray(raw)
                        if (urls.isNotEmpty()) {
                            urls.forEach { u ->
                                if (platform == MusicPlatform.JIOSAAVN && isJioSaavnMediaUrl(u)) {
                                    handleJioSaavnCandidate(u, null)
                                } else {
                                    scheduleProbe(u, null, platform)
                                }
                            }
                            mainHandler.postDelayed({
                                val after = rankedEntries().filterNot { it.isDrm }
                                val afterMse = synchronized(lock) {
                                    mseSessions.values.filter { !it.isDrm && it.bytesWritten >= 64_000L }
                                }
                                if (after.isNotEmpty() || afterMse.isNotEmpty()) {
                                    showMusicSheet(after, afterMse, platform)
                                } else {
                                    showEmptyMusicDialog(platform)
                                }
                            }, 650L)
                        } else {
                            showEmptyMusicDialog(platform)
                        }
                    }
                    return@post
                }
                showMusicSheet(cleanTracks, mseList, platform)
            }
        }
    }

    private fun showEmptyMusicDialog(platform: MusicPlatform) {
        val track = currentTrackTitle()
        val msg = buildString {
            if (track.isNotBlank()) append("Detected: ").append(track).append("\n\n")
            append(I18n.t("Tap Play on a song in ${platform.displayName}, or arm the grabber to capture the next track."))
        }
        val dlg = AlertDialog.Builder(activity)
            .setTitle("\uD83C\uDFB5 ${platform.displayName}")
            .setMessage(msg)
            .create()
        val opts = ArrayList<Pair<String, () -> Unit>>().apply {
            add(I18n.t("\uD83C\uDFAF Arm grabber for next song") to { arm() })
            if (track.isNotBlank() && platform != MusicPlatform.MONOCHROME) {
                add(I18n.t("\uD83C\uDFB5 Find Lossless FLAC on Monochrome") to { openOnMonochrome(track) })
            }
            add(I18n.t("Cancel") to {})
        }
        dlg.setView(buildChoiceBox(opts) { dlg.dismiss() })
        dlg.show()
    }

    private fun showDrmHandoffDialog(platform: MusicPlatform) {
        val track = currentTrackTitle()
        val title = if (track.isNotBlank()) "\uD83D\uDD12 $track" else "\uD83D\uDD12 ${platform.displayName} (Widevine DRM)"
        val msg = buildString {
            append("${platform.displayName} encrypts web playback with Widevine DRM, so raw audio bytes cannot be decrypted outside the CDM.\n")
            if (track.isNotBlank()) {
                append("\nGrab the clean, unencrypted version in 1 tap:")
            } else {
                append("\nStart playing a song so ZeroPlay can read its title for 1-tap lossless lookup.")
            }
        }
        val dlg = AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(msg)
            .create()
        val opts = ArrayList<Pair<String, () -> Unit>>().apply {
            if (track.isNotBlank()) {
                add(I18n.t("\uD83C\uDFB5 Find Lossless FLAC on Monochrome") to { openOnMonochrome(track) })
                add(I18n.t("\u25B6 Search on YouTube Music") to { openSearchUrl("https://music.youtube.com/search?q=", track) })
                add(I18n.t("\uD83D\uDD0D Search on JioSaavn (320k)") to { openSearchUrl("https://www.jiosaavn.com/search/song/", track) })
                add(I18n.t("\uD83D\uDCCB Copy song name") to { copyText(track, "Song name copied") })
            }
            add(I18n.t("Cancel") to {})
        }
        dlg.setView(buildChoiceBox(opts) { dlg.dismiss() })
        dlg.show()
    }

    private fun showMusicSheet(
        tracks: List<CapturedAudio>,
        mseList: List<MseCaptureSession>,
        platform: MusicPlatform,
    ) {
        val top = tracks.firstOrNull()
        val topMse = mseList.firstOrNull()
        val headerTitle = when {
            top != null -> "\uD83C\uDFB5 ${bestTitleFor(top)}"
            topMse != null -> "\u26A1 ${topMse.titleHint.ifBlank { currentTrackTitle() }.ifBlank { platform.displayName }}"
            else -> "\uD83C\uDFB5 ${platform.displayName}"
        }
        val dlg = AlertDialog.Builder(activity).setTitle(headerTitle).create()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = host.dp(14)
            setPadding(pad, host.dp(8), pad, pad)
        }

        // Section A: Primary Direct / Decrypted / DASH Track
        if (top != null) {
            val topTitle = bestTitleFor(top)
            val infoLine = "${top.qualityLabel}${formatSize(top.sizeBytes)} \u00B7 ${urlHost(top.url)}"
            root.addView(TextView(activity).apply {
                text = infoLine
                textSize = 12f
                setTextColor(0xFFB0BEC5.toInt())
                setPadding(host.dp(4), 0, host.dp(4), host.dp(8))
            })

            if (top.dashSegments.size >= 2) {
                root.addView(makeActionButton(I18n.t("\u2B07 Assemble & Save ${top.ext.uppercase()} (${top.dashSegments.size} segments)")) {
                    dlg.dismiss()
                    if (armed) disarm(showToast = false)
                    downloadDashSegments(top)
                })
            } else {
                if (top.ext == "flac") {
                    root.addView(makeActionButton(I18n.t("\u2B07 Save Tagged FLAC (Downloads/ZeroPlayMusic)")) {
                        dlg.dismiss()
                        if (armed) disarm(showToast = false)
                        downloadAndTagDirectFlac(top)
                    })
                }
                root.addView(makeActionButton(I18n.t("\u2B07 Download (Phone storage)")) {
                    dlg.dismiss()
                    if (armed) disarm(showToast = false)
                    host.enqueueBuiltInDownload(top.url, topTitle, DownloadKind.EXPORT, top.ext, top.headers)
                })
                root.addView(makeActionButton(I18n.t("\u2B07 Download (In ZeroPlay)")) {
                    dlg.dismiss()
                    if (armed) disarm(showToast = false)
                    host.enqueueBuiltInDownload(top.url, topTitle, DownloadKind.OFFLINE, top.ext, top.headers)
                })
                root.addView(makeActionButton(I18n.t("\u2B07 Download in 1DM+")) {
                    dlg.dismiss()
                    if (armed) disarm(showToast = false)
                    host.openInIdm(top.url, topTitle, top.ext, top.headers)
                })
                root.addView(makeActionButton(I18n.t("\u25B6 Play in ZeroPlay")) {
                    dlg.dismiss()
                    if (armed) disarm(showToast = false)
                    host.playAudioInPlayer(top.url, topTitle, top.qualityLabel, top.headers, top.isM3u8, top.isMpd)
                })
            }
        }

        // Section B: Live MSE SourceBuffer Captures (bypasses SABR/UMP/PO Token)
        if (mseList.isNotEmpty()) {
            root.addView(TextView(activity).apply {
                text = I18n.t("Live MSE Stream Capture (SABR/UMP bypass — let song buffer to 100% for full file):")
                textSize = 11.5f
                setTextColor(0xFF80CBC4.toInt())
                setPadding(host.dp(4), host.dp(8), host.dp(4), host.dp(4))
            })
            mseList.forEach { s ->
                val mseTitle = s.titleHint.ifBlank { currentTrackTitle() }.ifBlank { "Buffered track" }
                root.addView(makeActionButton(
                    "\u26A1 Save MSE ${s.ext.uppercase()}${formatSize(s.bytesWritten)} \u00B7 $mseTitle"
                ) {
                    dlg.dismiss()
                    if (armed) disarm(showToast = false)
                    exportMseSession(s.bufId)
                })
            }
        }

        // Section C: Other Captured Qualities / Tracks
        if (tracks.size > 1) {
            root.addView(TextView(activity).apply {
                text = I18n.t("Other captured tracks / qualities (${tracks.size - 1}):")
                textSize = 12f
                setTextColor(0xFFB0BEC5.toInt())
                setPadding(host.dp(4), host.dp(10), host.dp(4), host.dp(4))
            })
            tracks.drop(1).forEach { item ->
                val itemTitle = bestTitleFor(item)
                root.addView(Button(activity).apply {
                    text = "\uD83C\uDFB5 $itemTitle\n${item.qualityLabel}${formatSize(item.sizeBytes)} \u00B7 ${urlHost(item.url)}"
                    textSize = 12f
                    isAllCaps = false
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setOnClickListener {
                        dlg.dismiss()
                        showSingleAudioActionDialog(item)
                    }
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }

        // Cross-platform lossless upgrade shortcut
        val lookupTitle = top?.let(::bestTitleFor) ?: currentTrackTitle()
        if (platform != MusicPlatform.MONOCHROME && (top == null || !top.isLossless) && lookupTitle.isNotBlank()) {
            root.addView(makeActionButton(I18n.t("\uD83C\uDFB5 Find Lossless FLAC on Monochrome")) {
                dlg.dismiss()
                openOnMonochrome(lookupTitle)
            })
        }

        // Arm & Clear controls
        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, host.dp(6), 0, 0)
        }
        footer.addView(Button(activity).apply {
            text = if (armed) I18n.t("Stop arm") else I18n.t("\uD83C\uDFAF Arm next song")
            isAllCaps = false
            setOnClickListener {
                dlg.dismiss()
                if (armed) disarm(showToast = true) else arm()
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        footer.addView(Button(activity).apply {
            text = I18n.t("Clear")
            isAllCaps = false
            setOnClickListener {
                dlg.dismiss()
                clear(keepArmed = false)
                Toast.makeText(activity, I18n.t("Cleared captured audio"), Toast.LENGTH_SHORT).show()
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(footer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val scroll = ScrollView(activity).apply { addView(root) }
        dlg.setView(scroll)
        dlg.show()
    }

    private fun showSingleAudioActionDialog(item: CapturedAudio) {
        val title = bestTitleFor(item)
        val info = "${item.qualityLabel}${formatSize(item.sizeBytes)} \u00B7 ${urlHost(item.url)}"
        mainHandler.post {
            if (activity.isFinishing || activity.isDestroyed) return@post
            val dlg = AlertDialog.Builder(activity)
                .setTitle("\uD83C\uDFB5 $title")
                .setMessage(info)
                .create()
            val opts = ArrayList<Pair<String, () -> Unit>>()
            if (item.dashSegments.size >= 2) {
                opts.add(I18n.t("\u2B07 Assemble & Save ${item.ext.uppercase()} (${item.dashSegments.size} segments)") to {
                    if (armed) disarm(showToast = false)
                    downloadDashSegments(item)
                })
            } else {
                if (item.ext == "flac") {
                    opts.add(I18n.t("\u2B07 Save Tagged FLAC (Downloads/ZeroPlayMusic)") to {
                        if (armed) disarm(showToast = false)
                        downloadAndTagDirectFlac(item)
                    })
                }
                opts.add(I18n.t("\u2B07 Download (Phone storage)") to {
                    if (armed) disarm(showToast = false)
                    host.enqueueBuiltInDownload(item.url, title, DownloadKind.EXPORT, item.ext, item.headers)
                })
                opts.add(I18n.t("\u2B07 Download (In ZeroPlay)") to {
                    if (armed) disarm(showToast = false)
                    host.enqueueBuiltInDownload(item.url, title, DownloadKind.OFFLINE, item.ext, item.headers)
                })
                opts.add(I18n.t("\u2B07 Download in 1DM+") to {
                    if (armed) disarm(showToast = false)
                    host.openInIdm(item.url, title, item.ext, item.headers)
                })
                opts.add(I18n.t("\u25B6 Play in ZeroPlay") to {
                    if (armed) disarm(showToast = false)
                    host.playAudioInPlayer(item.url, title, item.qualityLabel, item.headers, item.isM3u8, item.isMpd)
                })
            }
            opts.add(I18n.t("Cancel") to {})
            dlg.setView(buildChoiceBox(opts) { dlg.dismiss() })
            dlg.show()
        }
    }

    private fun makeActionButton(label: String, onClick: () -> Unit): Button =
        Button(activity).apply {
            text = label
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener { onClick() }
        }

    private fun buildChoiceBox(
        options: List<Pair<String, () -> Unit>>,
        onPick: () -> Unit,
    ): LinearLayout {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = host.dp(16)
            setPadding(pad, host.dp(4), pad, pad)
        }
        for ((label, action) in options) {
            box.addView(Button(activity).apply {
                text = label
                isAllCaps = false
                setOnClickListener { onPick(); action() }
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        return box
    }

    private fun openOnMonochrome(query: String) {
        val clean = query.trim()
        if (clean.isBlank()) return
        copyText(clean, null)
        pendingMonochromeSearch = clean
        Toast.makeText(activity, I18n.t("Opening Monochrome for \"$clean\"…"), Toast.LENGTH_SHORT).show()
        host.loadUrlInWebView("https://monochrome.st/")
    }

    private fun injectMonochromeSearchAutofill(query: String) {
        val escaped = query.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")
        val js = """
            (function(){
              var q="$escaped";
              function tryFill(){
                var inp=document.querySelector('input[type="search"],input[placeholder*="Search" i],input[aria-label*="Search" i],input[name*="search" i]');
                if(!inp)return false;
                inp.focus();
                var setter=Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype,'value');
                if(setter&&setter.set)setter.set.call(inp,q);else inp.value=q;
                inp.dispatchEvent(new Event('input',{bubbles:true}));
                inp.dispatchEvent(new Event('change',{bubbles:true}));
                inp.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',code:'Enter',keyCode:13,which:13,bubbles:true}));
                return true;
              }
              if(!tryFill())setTimeout(tryFill,1200);
            })();
        """.trimIndent()
        host.evaluateJs(js, null)
    }

    private fun openSearchUrl(prefix: String, query: String) {
        val encoded = runCatching { URLEncoder.encode(query.trim(), "UTF-8") }.getOrDefault(query.trim())
        host.loadUrlInWebView(prefix + encoded)
    }

    private fun copyText(text: String, toastMsg: String?) {
        runCatching {
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Track", text))
            if (!toastMsg.isNullOrBlank()) {
                Toast.makeText(activity, I18n.t(toastMsg), Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ---- Capture Storage, Ranking & Platform-Specific Parsers ----

    private fun recordCaptured(
        dedupKey: String,
        url: String,
        headers: Map<String, String>,
        ext: String,
        qualityLabel: String,
        sizeBytes: Long,
        bitrateKbps: Int,
        isLossless: Boolean,
        isM3u8: Boolean,
        isMpd: Boolean,
        isDrm: Boolean,
        platform: MusicPlatform,
        titleOverride: String = "",
        artistOverride: String = "",
        albumOverride: String = "",
        artworkOverride: String = "",
        dashSegments: List<String> = emptyList(),
        contentDispositionOverride: String = "",
    ) {
        val now = System.currentTimeMillis()
        if (armed) {
            val locked = armedLockedKey
            if (locked == null) {
                armedLockedKey = dedupKey
                armedUntilMs = now + ARMED_GRACE_MS
                armedDisarmTask?.let { mainHandler.removeCallbacks(it) }
                val task = Runnable {
                    armedDisarmTask = null
                    armed = false
                    armedUntilMs = 0L
                    refreshChip()
                }
                armedDisarmTask = task
                mainHandler.postDelayed(task, ARMED_GRACE_MS)
            } else if (dedupKey != locked && now > armedUntilMs) {
                return
            }
        }

        val entry = CapturedAudio(
            dedupKey = dedupKey,
            url = url,
            headers = headers,
            ext = ext,
            qualityLabel = qualityLabel,
            sizeBytes = sizeBytes,
            bitrateKbps = bitrateKbps,
            isLossless = isLossless,
            isM3u8 = isM3u8,
            isMpd = isMpd,
            isDrm = isDrm,
            titleHint = titleOverride.ifBlank { currentTrackTitle() },
            artistHint = artistOverride.ifBlank { liveArtist },
            albumHint = albumOverride.ifBlank { liveAlbum },
            artworkUrl = artworkOverride.ifBlank { liveArtworkUrl },
            dashSegments = dashSegments,
            sourcePlatform = platform,
            capturedAtMs = now,
            contentDispositionName = contentDispositionOverride,
        )
        var changed = false
        synchronized(lock) {
            val prev = captured[dedupKey]
            if (prev == null) {
                captured[dedupKey] = entry
                changed = true
                while (captured.size > MAX_TRACKS) {
                    val oldest = captured.entries.minByOrNull { it.value.capturedAtMs }?.key ?: break
                    captured.remove(oldest)
                }
            } else {
                val merged = prev.copy(
                    url = entry.url,
                    headers = if (entry.headers.isNotEmpty()) entry.headers else prev.headers,
                    ext = entry.ext.ifBlank { prev.ext },
                    qualityLabel = if (entry.qualityLabel.contains("bit/") || prev.qualityLabel == "Audio" || prev.qualityLabel.isBlank()) {
                        entry.qualityLabel
                    } else {
                        prev.qualityLabel
                    },
                    sizeBytes = maxOf(prev.sizeBytes, entry.sizeBytes),
                    bitrateKbps = maxOf(prev.bitrateKbps, entry.bitrateKbps),
                    isLossless = prev.isLossless || entry.isLossless,
                    isM3u8 = prev.isM3u8 || entry.isM3u8,
                    isMpd = prev.isMpd || entry.isMpd,
                    isDrm = prev.isDrm || entry.isDrm,
                    titleHint = entry.titleHint.ifBlank { prev.titleHint },
                    artistHint = entry.artistHint.ifBlank { prev.artistHint },
                    albumHint = entry.albumHint.ifBlank { prev.albumHint },
                    artworkUrl = entry.artworkUrl.ifBlank { prev.artworkUrl },
                    dashSegments = if (entry.dashSegments.isNotEmpty()) entry.dashSegments else prev.dashSegments,
                    capturedAtMs = now,
                    contentDispositionName = entry.contentDispositionName.ifBlank { prev.contentDispositionName },
                )
                captured[dedupKey] = merged
                if (merged != prev) changed = true
            }
        }
        if (changed) refreshChip()
    }

    private fun rankedEntries(): List<CapturedAudio> {
        val items = synchronized(lock) { captured.values.toList() }
        if (items.isEmpty()) return emptyList()
        val activeSrc = activeAudioSrc
        val lockedKey = armedLockedKey
        return items.sortedWith(
            compareBy<CapturedAudio> { if (it.isDrm) 1 else 0 }
                .thenByDescending { if (lockedKey != null && it.dedupKey == lockedKey) 1 else 0 }
                .thenByDescending { if (activeSrc.isNotBlank() && it.url == activeSrc) 1 else 0 }
                .thenByDescending { it.capturedAtMs / 8_000L }
                .thenByDescending { if (it.isLossless) 1 else 0 }
                .thenByDescending { it.bitrateKbps }
                .thenByDescending { it.sizeBytes }
                .thenByDescending { it.capturedAtMs }
        )
    }

    private data class YouTubeAudioParsed(
        val dedupKey: String,
        val cleanUrl: String,
        val ext: String,
        val qualityLabel: String,
        val bitrateKbps: Int,
        val sizeBytes: Long,
    )

    private fun parseYouTubeAudioRequest(rawUrl: String): YouTubeAudioParsed? {
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return null
        val hostStr = uri.host?.lowercase().orEmpty()
        if (!hostStr.contains("googlevideo.com") || !uri.path.orEmpty().contains("videoplayback")) {
            return null
        }
        // Skip SABR POST/UMP-only endpoints (MSE capture handles SABR/UMP cleanly instead)
        if (uri.getQueryParameter("sabr") == "1") return null
        val mime = uri.getQueryParameter("mime")?.lowercase().orEmpty()
        val itag = uri.getQueryParameter("itag")?.toIntOrNull() ?: -1
        if (!mime.startsWith("audio/") && itag !in YT_AUDIO_ITAGS) return null

        val cleanUriBuilder = uri.buildUpon().clearQuery()
        for (name in uri.queryParameterNames) {
            if (name.lowercase() in YT_CHUNK_PARAMS) continue
            for (v in uri.getQueryParameters(name)) {
                cleanUriBuilder.appendQueryParameter(name, v)
            }
        }
        val cleanUrl = cleanUriBuilder.build().toString()
        val streamId = uri.getQueryParameter("id")?.takeIf { it.isNotBlank() }
            ?: uri.getQueryParameter("ei")?.takeIf { it.isNotBlank() }
            ?: cleanUrl.hashCode().toUInt().toString(16)
        val clen = uri.getQueryParameter("clen")?.toLongOrNull() ?: -1L
        val ext = when {
            mime.contains("webm") || itag in setOf(249, 250, 251, 774, 600) -> "webm"
            else -> "m4a"
        }
        val (kbps, label) = when (itag) {
            141 -> 256 to "AAC 256kbps \u00B7 M4A"
            774 -> 256 to "Opus 256kbps \u00B7 WebM"
            251 -> 160 to "Opus 160kbps \u00B7 WebM"
            140 -> 128 to "AAC 128kbps \u00B7 M4A"
            250 -> 70 to "Opus 70kbps \u00B7 WebM"
            249 -> 50 to "Opus 50kbps \u00B7 WebM"
            599 -> 30 to "HE-AAC 30kbps \u00B7 M4A"
            600 -> 35 to "Opus 35kbps \u00B7 WebM"
            else -> if (ext == "webm") 160 to "Opus \u00B7 WebM" else 128 to "AAC \u00B7 M4A"
        }
        return YouTubeAudioParsed("yt:$streamId:$itag", cleanUrl, ext, label, kbps, clen)
    }

    private fun decryptJioSaavnUrl(encryptedB64: String): String? {
        val clean = encryptedB64.trim()
        if (clean.length < 16) return null
        return runCatching {
            val raw = Base64.decode(clean, Base64.DEFAULT)
            val keySpec = SecretKeySpec("38346591".toByteArray(Charsets.US_ASCII), "DES")
            val cipher = Cipher.getInstance("DES/ECB/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, keySpec)
            val decoded = String(cipher.doFinal(raw), Charsets.UTF_8).trim()
            if (decoded.startsWith("http://", true) || decoded.startsWith("https://", true)) {
                decoded.replaceFirst("http://", "https://")
            } else {
                null
            }
        }.getOrNull()
    }

    private fun isJioSaavnMediaUrl(rawUrl: String): Boolean {
        val low = rawUrl.lowercase()
        val hostStr = runCatching { URI(rawUrl).host?.lowercase().orEmpty() }.getOrDefault("")
        val isSaavnHost = hostStr.contains("saavncdn.com") || hostStr.contains("saavn.com") ||
            hostStr.contains("jio.com")
        if (!isSaavnHost) return false
        val path = low.substringBefore('?').substringBefore('#')
        return path.endsWith(".mp4") || path.endsWith(".m4a") || path.endsWith(".aac") ||
            path.endsWith(".m3u8") || path.endsWith(".mp3")
    }

    private fun handleJioSaavnCandidate(rawUrl: String, reqHeaders: Map<String, String>?) {
        val path = rawUrl.substringBefore('?').substringBefore('#').lowercase()
        val isHls = path.endsWith(".m3u8")
        val kbps = when {
            path.contains("_320.") -> 320
            path.contains("_160.") -> 160
            path.contains("_96.") -> 96
            path.contains("_48.") -> 48
            else -> 160
        }
        val ext = if (isHls) "m3u8" else "m4a"
        val label = if (isHls) "HLS ${kbps}kbps \u00B7 JioSaavn" else "${kbps}kbps \u00B7 M4A"
        val hdrs = sanitizeCapturedHeaders(reqHeaders)
        recordCaptured(
            dedupKey = "saavn:$rawUrl",
            url = rawUrl,
            headers = hdrs,
            ext = ext,
            qualityLabel = label,
            sizeBytes = -1L,
            bitrateKbps = kbps,
            isLossless = false,
            isM3u8 = isHls,
            isMpd = false,
            isDrm = false,
            platform = MusicPlatform.JIOSAAVN,
        )
        if (!isHls) {
            scheduleProbe(rawUrl, hdrs, MusicPlatform.JIOSAAVN, allowSizeUpdate = true, dedupOverride = "saavn:$rawUrl")
            if (kbps < 320 && SAAVN_BITRATE_RE.containsMatchIn(rawUrl)) {
                val upgraded = SAAVN_BITRATE_RE.replace(rawUrl, "_320.")
                if (upgraded != rawUrl) {
                    scheduleProbe(
                        url = upgraded,
                        reqHeaders = hdrs,
                        platform = MusicPlatform.JIOSAAVN,
                        dedupOverride = "saavn:$upgraded",
                        labelOverride = "320kbps \u00B7 M4A (Upgraded)",
                        bitrateOverride = 320,
                    )
                }
            }
        }
    }

    private fun expandDashSegments(mpdXml: String, baseUrl: String): List<String> {
        val initTpl = Regex("initialization=\"([^\"]+)\"").find(mpdXml)
            ?.groupValues?.getOrNull(1)?.replace("&amp;", "&").orEmpty()
        val mediaTpl = Regex("media=\"([^\"]+)\"").find(mpdXml)
            ?.groupValues?.getOrNull(1)?.replace("&amp;", "&") ?: return emptyList()
        val startNum = Regex("startNumber=\"(\\d+)\"").find(mpdXml)
            ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
        val repId = Regex("<Representation[^>]*id=\"([^\"]+)\"").find(mpdXml)
            ?.groupValues?.getOrNull(1).orEmpty()
        val mpdBase = Regex("""<BaseURL[^>]*>(https?://[^<]+)</BaseURL>""", RegexOption.IGNORE_CASE)
            .find(mpdXml)?.groupValues?.getOrNull(1)?.replace("&amp;", "&")?.trim()
            ?: baseUrl

        fun resolveSeg(raw: String): String {
            val s = raw.trim()
            if (s.startsWith("http://", true) || s.startsWith("https://", true)) return s
            if (mpdBase.startsWith("http", true)) {
                return runCatching { URI(mpdBase).resolve(s).toString() }.getOrDefault(s)
            }
            return s
        }

        val out = ArrayList<String>()
        if (initTpl.isNotBlank()) {
            val resolvedInit = resolveSeg(initTpl.replace("\$RepresentationID\$", repId))
            if (resolvedInit.startsWith("http", true)) out.add(resolvedInit)
        }

        val sMatches = Regex("""<S\s+([^/>]+)/?>""").findAll(mpdXml).toList()
        if (mediaTpl.contains("\$Time\$") && sMatches.isNotEmpty()) {
            var curTime = 0L
            for (m in sMatches) {
                val attrs = m.groupValues[1]
                Regex("t=\"(\\d+)\"").find(attrs)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { curTime = it }
                val d = Regex("d=\"(\\d+)\"").find(attrs)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                val r = Regex("r=\"(-?\\d+)\"").find(attrs)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                if (d <= 0L || r < 0) break
                val reps = (r + 1).coerceAtMost(MAX_DASH_SEGMENTS - out.size)
                for (i in 0 until reps) {
                    val u = resolveSeg(
                        mediaTpl.replace("\$RepresentationID\$", repId).replace("\$Time\$", curTime.toString())
                    )
                    if (u.startsWith("http", true)) out.add(u)
                    curTime += d
                    if (out.size >= MAX_DASH_SEGMENTS) return out
                }
            }
        } else if (mediaTpl.contains("\$Number\$") && sMatches.isNotEmpty()) {
            var totalSegs = 0
            for (m in sMatches) {
                val r = Regex("r=\"(-?\\d+)\"").find(m.groupValues[1])?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                totalSegs += (if (r < 0) 1 else r + 1)
                if (totalSegs >= MAX_DASH_SEGMENTS) {
                    totalSegs = MAX_DASH_SEGMENTS
                    break
                }
            }
            for (i in 0 until totalSegs) {
                val u = resolveSeg(
                    mediaTpl.replace("\$RepresentationID\$", repId).replace("\$Number\$", (startNum + i).toString())
                )
                if (u.startsWith("http", true)) out.add(u)
            }
        }
        return out
    }

    private fun scheduleProbe(
        url: String,
        reqHeaders: Map<String, String>?,
        platform: MusicPlatform,
        allowSizeUpdate: Boolean = false,
        dedupOverride: String? = null,
        labelOverride: String = "",
        bitrateOverride: Int = 0,
    ) {
        if (!url.startsWith("http", ignoreCase = true) || isIgnoredMusicAsset(url)) return
        val key = dedupOverride ?: "url:$url"
        synchronized(lock) {
            val prev = captured[key]
            if (prev != null && (!allowSizeUpdate || prev.sizeBytes > 0L)) return
        }
        if (probedKeys.size > MAX_PROBED) probedKeys.clear()
        if (!probedKeys.add(url)) return

        val snapHeaders = sanitizeCapturedHeaders(reqHeaders)
        runCatching {
            executor.execute {
                val res = probeAudioStream(url, snapHeaders) ?: return@execute
                val probeCombined = buildTrackTitle(res.embeddedTitle, res.embeddedArtist)
                recordCaptured(
                    dedupKey = key,
                    url = url,
                    headers = res.resolvedHeaders.ifEmpty { snapHeaders },
                    ext = res.ext,
                    qualityLabel = labelOverride.ifBlank { res.qualityLabel },
                    sizeBytes = res.sizeBytes,
                    bitrateKbps = maxOf(bitrateOverride, res.bitrateKbps),
                    isLossless = res.isLossless,
                    isM3u8 = res.isM3u8,
                    isMpd = res.isMpd,
                    isDrm = res.isDrm,
                    platform = platform,
                    titleOverride = probeCombined,
                    artistOverride = res.embeddedArtist,
                    albumOverride = res.embeddedAlbum,
                    contentDispositionOverride = res.contentDispositionName,
                )
            }
        }
    }

    private fun probeAudioStream(url: String, reqHeaders: Map<String, String>): AudioProbe? {
        val cookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
        val ref = reqHeaders.entries.firstOrNull { it.key.equals("Referer", true) }?.value
            ?.takeIf { it.isNotBlank() } ?: host.currentPageUrl() ?: url
        val explicitOrigin = reqHeaders.entries.firstOrNull { it.key.equals("Origin", true) }?.value
            ?.takeIf { it.isNotBlank() }
        val ua = reqHeaders.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value
            ?.takeIf { it.isNotBlank() } ?: host.effectiveUserAgent()

        val baseH = LinkedHashMap<String, String>().apply {
            put("Range", "bytes=0-2047")
            put("Referer", ref)
            if (explicitOrigin != null) put("Origin", explicitOrigin)
            put("User-Agent", ua)
            if (!cookie.isNullOrBlank()) put("Cookie", cookie)
        }
        val r1 = runCatching { Http.get(url, baseH) }.getOrNull() ?: return null
        val activeH: Map<String, String>
        val r: okhttp3.Response
        if (explicitOrigin == null && (r1.code == 401 || r1.code == 403)) {
            val synthOrigin = originOf(ref)
            if (synthOrigin != null) {
                r1.close()
                val retryH = LinkedHashMap<String, String>(baseH).apply { put("Origin", synthOrigin) }
                r = runCatching { Http.get(url, retryH) }.getOrNull() ?: return null
                activeH = retryH
            } else {
                r = r1
                activeH = baseH
            }
        } else {
            r = r1
            activeH = baseH
        }

        r.use { resp ->
            if (!resp.isSuccessful) return null
            val ct = resp.header("Content-Type")?.lowercase().orEmpty()
            val cr = resp.header("Content-Range").orEmpty()
            val totalSize = cr.substringAfter('/', "").trim().toLongOrNull()
                ?: resp.header("Content-Length")?.trim()?.toLongOrNull()
                ?: -1L
            val cdFilename = com.zeroplay.app.download.MediaFilenameResolver.parseContentDispositionFilename(
                resp.header("Content-Disposition")
            ).orEmpty()
            val body = readUpTo(resp, 8192) ?: return null
            val head = String(body, 0, minOf(body.size, 2048), Charsets.ISO_8859_1).trimStart()
            val headLow = head.lowercase()
            val lowUrl = url.lowercase()
            val savedHeaders = activeH.filterKeys { !it.equals("Range", ignoreCase = true) }

            val isHls = head.startsWith("#EXTM3U") || ct.contains("mpegurl") ||
                lowUrl.substringBefore('?').endsWith(".m3u8")
            val isDash = !isHls && (ct.contains("application/dash+xml") ||
                headLow.contains("<mpd") || lowUrl.substringBefore('?').endsWith(".mpd"))

            if (isHls || isDash) {
                val isDrm = DRM_MARKER_RE.containsMatchIn(headLow)
                return AudioProbe(
                    ext = if (isHls) "m3u8" else "mpd",
                    qualityLabel = if (isHls) "HLS \u00B7 Audio" else "DASH \u00B7 Audio",
                    sizeBytes = totalSize,
                    bitrateKbps = 0,
                    isLossless = headLow.contains("flac"),
                    isM3u8 = isHls,
                    isMpd = isDash,
                    isDrm = isDrm,
                    resolvedHeaders = savedHeaders,
                )
            }

            if (totalSize in 1L until MIN_AUDIO_BYTES) return null

            val flacInfo = detectFlacLabel(body)
            val oggExt = detectOggExt(body)
            val isAudioMime = ct.startsWith("audio/")
            val isVideoMp4Audio = ct.startsWith("video/mp4") && isJioSaavnMediaUrl(url)
            val magicExt = when {
                flacInfo != null -> "flac"
                oggExt != null -> oggExt
                looksLikeWav(body) -> "wav"
                looksLikeM4aOrMp4(body) && (isAudioMime || isVideoMp4Audio || isDirectAudioUrl(url)) -> "m4a"
                looksLikeMp3(body) -> "mp3"
                looksLikeAdtsAac(body) -> "aac"
                (isAudioMime || isDirectAudioUrl(url)) && looksLikeEbml(body) -> if (ct.contains("webm")) "webm" else "mka"
                else -> null
            }
            if (!isAudioMime && !isVideoMp4Audio && magicExt == null) return null

            val ext = magicExt ?: audioExtFromMimeOrUrl(ct, url).ifBlank { "m4a" }
            val label = flacInfo ?: inferAudioLabel(ext, ct)
            val embedded = com.zeroplay.app.download.MediaFilenameResolver.extractEmbeddedAudioTags(body)
            return AudioProbe(
                ext = ext,
                qualityLabel = label,
                sizeBytes = totalSize,
                bitrateKbps = 0,
                isLossless = flacInfo != null || ext in LOSSLESS_EXTS,
                isM3u8 = false,
                isMpd = false,
                isDrm = false,
                resolvedHeaders = savedHeaders,
                embeddedTitle = embedded.title,
                embeddedArtist = embedded.artist,
                embeddedAlbum = embedded.album,
                contentDispositionName = cdFilename,
            )
        }
    }

    private fun readUpTo(resp: okhttp3.Response, maxBytes: Int): ByteArray? {
        val stream = resp.body?.byteStream() ?: return null
        val buf = ByteArray(maxBytes)
        var total = 0
        while (total < maxBytes) {
            val n = runCatching { stream.read(buf, total, maxBytes - total) }.getOrDefault(-1)
            if (n <= 0) break
            total += n
        }
        return if (total > 0) buf.copyOf(total) else null
    }

    private fun sanitizeCapturedHeaders(raw: Map<String, String>?): Map<String, String> {
        if (raw.isNullOrEmpty()) return emptyMap()
        return LinkedHashMap<String, String>().apply {
            raw.forEach { (k, v) ->
                if (k.isNotBlank() && v.isNotBlank() &&
                    !k.equals("Range", true) &&
                    !k.equals("Host", true) &&
                    !k.equals("Content-Length", true)
                ) {
                    put(k, v)
                }
            }
        }
    }

    private fun buildTrackTitle(title: String, artist: String): String {
        val t = title.trim()
        val a = artist.trim()
        val raw = when {
            a.isNotBlank() && t.isNotBlank() && !t.contains(a, ignoreCase = true) -> "$a - $t"
            t.isNotBlank() -> t
            a.isNotBlank() -> a
            else -> ""
        }
        return sanitizeFileName(raw).take(90)
    }

    private fun titleOnlyFrom(combined: String, artist: String): String {
        val a = artist.trim()
        if (a.isNotBlank() && combined.startsWith("$a - ", ignoreCase = true)) {
            return combined.substring(a.length + 3).trim()
        }
        return combined
    }

    private fun currentTrackTitle(): String = buildTrackTitle(liveTitle, liveArtist)

    private fun bestTitleFor(item: CapturedAudio): String {
        val useLiveFirst = item.url == activeAudioSrc || item.titleHint.isBlank()
        val res = com.zeroplay.app.download.MediaFilenameResolver.resolveAudioName(
            trackTitle = if (useLiveFirst) liveTitle.ifBlank { item.titleHint } else item.titleHint.ifBlank { liveTitle },
            artist = if (useLiveFirst) liveArtist.ifBlank { item.artistHint } else item.artistHint.ifBlank { liveArtist },
            album = item.albumHint.ifBlank { liveAlbum },
            contentDispositionFilename = item.contentDispositionName,
            pageTitle = host.currentPageTitle(),
            platformName = item.sourcePlatform.displayName,
            pageUrl = host.currentPageUrl(),
            streamUrl = item.url,
        )
        return res.displayTitle
    }

    private fun sanitizeFileName(raw: String): String =
        raw.replace(FILENAME_UNSAFE_RE, " ").replace(MULTI_SPACE_RE, " ").trim()

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> " \u00B7 " + String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> " \u00B7 ${bytes / 1024L} KB"
        else -> ""
    }

    private fun urlHost(u: String): String =
        runCatching { URI(u).host ?: u.take(40) }.getOrDefault(u.take(40))

    private fun originOf(u: String): String? = runCatching {
        val uri = URI(u)
        if (!uri.scheme.isNullOrBlank() && !uri.host.isNullOrBlank()) "${uri.scheme}://${uri.host}" else null
    }.getOrNull()

    private fun parseJsonStringArray(raw: String?): List<String> {
        val t = raw?.trim().orEmpty()
        val s = t.indexOf('[')
        val e = t.lastIndexOf(']')
        if (s < 0 || e <= s) return emptyList()
        return runCatching {
            val arr = JSONArray(t.substring(s, e + 1))
            (0 until arr.length()).mapNotNull { arr.optString(it).trim().takeIf { u -> u.startsWith("http", true) } }
        }.getOrDefault(emptyList())
    }

    companion object {
        private const val MAX_TRACKS = 36
        private const val MAX_PROBED = 160
        private const val MAX_MSE_SESSIONS = 3
        private const val MAX_MSE_BYTES = 120L * 1024L * 1024L
        private const val MAX_DASH_SEGMENTS = 600
        private const val MIN_AUDIO_BYTES = 150_000L
        private const val ARMED_GRACE_MS = 5_000L

        private val LOSSLESS_EXTS = setOf("flac", "alac", "wav", "ape", "wv")
        private val YT_AUDIO_ITAGS = setOf(140, 141, 249, 250, 251, 599, 600, 774)
        private val YT_CHUNK_PARAMS = setOf("range", "rn", "rbuf", "ump", "srfvp", "alr")

        private val FILENAME_UNSAFE_RE = Regex("""[\\/:*?"<>|\r\n\t]+""")
        private val MULTI_SPACE_RE = Regex("""\s{2,}""")
        private val SAAVN_BITRATE_RE = Regex("""_(?:48|96|160)\.(?=mp4|m4a|aac)""", RegexOption.IGNORE_CASE)
        private val DIRECT_AUDIO_RE = Regex(
            """\.(flac|m4a|m4b|mp3|ogg|opus|wav|weba|mka|alac|ape|wv)(\?[^\s"']*)?$""",
            RegexOption.IGNORE_CASE,
        )
        private val AAC_CHUNK_RE = Regex("""(?:seg|segment|chunk|frag|part)[_-]?\d+\.aac$|/\d+\.aac$""", RegexOption.IGNORE_CASE)
        private val IGNORED_ASSET_RE = Regex(
            """\.(js|mjs|css|png|jpg|jpeg|webp|gif|svg|woff|woff2|ttf|otf|ico|webmanifest|map|vtt|srt|lrc)$""",
            RegexOption.IGNORE_CASE,
        )
        private val DRM_MARKER_RE = Regex(
            """(?i)(?:com\.widevine|playready|contentprotection|cenc:pssh|edef8ba9-79d6-4ace-a3c8-27dcd51d21ed|#ext-x-key:.*(?:sample-aes|widevine|fairplay))""",
        )

        /** Matches ONLY dedicated music streaming platforms so video/movie sites pay zero overhead. */
        fun matchPlatform(rawUrl: String?): MusicPlatform? {
            if (rawUrl.isNullOrBlank()) return null
            val host = runCatching { URI(rawUrl.trim()).host?.lowercase()?.trimEnd('.') }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: return null
            return when {
                host.contains("monochrome") || host.contains("indiachrome") -> MusicPlatform.MONOCHROME
                host == "music.youtube.com" || host.endsWith(".music.youtube.com") -> MusicPlatform.YOUTUBE_MUSIC
                host == "jiosaavn.com" || host.endsWith(".jiosaavn.com") ||
                    host == "saavn.com" || host.endsWith(".saavn.com") -> MusicPlatform.JIOSAAVN
                host == "spotify.com" || host.endsWith(".spotify.com") -> MusicPlatform.SPOTIFY
                host.startsWith("music.amazon.") || host.contains(".music.amazon.") -> MusicPlatform.AMAZON_MUSIC
                host == "soundcloud.com" || host.endsWith(".soundcloud.com") -> MusicPlatform.SOUNDCLOUD
                host == "bandcamp.com" || host.endsWith(".bandcamp.com") -> MusicPlatform.BANDCAMP
                host == "audiomack.com" || host.endsWith(".audiomack.com") -> MusicPlatform.AUDIOMACK
                host == "mixcloud.com" || host.endsWith(".mixcloud.com") -> MusicPlatform.MIXCLOUD
                host == "gaana.com" || host.endsWith(".gaana.com") -> MusicPlatform.GAANA
                host == "music.apple.com" || host.endsWith(".music.apple.com") -> MusicPlatform.APPLE_MUSIC
                host == "tidal.com" || host.endsWith(".tidal.com") -> MusicPlatform.TIDAL
                host == "deezer.com" || host.endsWith(".deezer.com") -> MusicPlatform.DEEZER
                host == "qobuz.com" || host.endsWith(".qobuz.com") -> MusicPlatform.QOBUZ
                else -> null
            }
        }

        fun isMusicSite(rawUrl: String?): Boolean = matchPlatform(rawUrl) != null

        fun isDirectAudioUrl(rawUrl: String): Boolean {
            val clean = rawUrl.substringBefore('?').substringBefore('#').lowercase()
            if (DIRECT_AUDIO_RE.containsMatchIn(rawUrl)) return true
            if (clean.endsWith(".aac") && !AAC_CHUNK_RE.containsMatchIn(clean)) return true
            return false
        }

        fun isMusicMediaRequest(request: WebResourceRequest): Boolean {
            val u = request.url.toString()
            val low = u.lowercase()
            if (isDirectAudioUrl(u)) return true
            if (low.contains("googlevideo.com/videoplayback")) return true
            if (low.contains("saavncdn.com") || low.contains("monochrome") ||
                low.contains("sndcdn.com") || low.contains("bcbits.com")
            ) return true
            val accept = request.requestHeaders?.entries
                ?.firstOrNull { it.key.equals("Accept", true) }?.value?.lowercase().orEmpty()
            return accept.contains("audio/") || accept.contains("mpegurl") || accept.contains("dash+xml")
        }

        private fun isIgnoredMusicAsset(url: String): Boolean {
            val path = url.substringBefore('?').substringBefore('#').lowercase()
            if (IGNORED_ASSET_RE.containsMatchIn(path)) return true
            if (path.endsWith(".aac") && AAC_CHUNK_RE.containsMatchIn(path)) return true
            return false
        }

        private fun looksLikeCencEncryptedInit(b: ByteArray): Boolean {
            val len = minOf(b.size, 4096)
            if (len < 16) return false
            val ascii = String(b, 0, len, Charsets.ISO_8859_1)
            return ascii.contains("enca") || ascii.contains("sinf") ||
                ascii.contains("pssh") || ascii.contains("tenc")
        }

        private fun audioExtFromMimeOrUrl(mimeLow: String, url: String): String {
            val path = url.substringBefore('?').substringBefore('#').lowercase()
            return when {
                mimeLow.contains("flac") || path.endsWith(".flac") -> "flac"
                mimeLow.contains("opus") || path.endsWith(".opus") -> "opus"
                mimeLow.contains("ogg") || mimeLow.contains("vorbis") || path.endsWith(".ogg") -> "ogg"
                mimeLow.contains("mpeg") || mimeLow.contains("mp3") || path.endsWith(".mp3") -> "mp3"
                mimeLow.contains("wav") || mimeLow.contains("wave") || path.endsWith(".wav") -> "wav"
                mimeLow.contains("webm") || path.endsWith(".weba") || path.endsWith(".webm") -> "webm"
                mimeLow.contains("matroska") || path.endsWith(".mka") -> "mka"
                mimeLow.contains("mp4") || mimeLow.contains("m4a") || path.endsWith(".m4a") || path.endsWith(".m4b") -> "m4a"
                mimeLow.contains("aac") || path.endsWith(".aac") -> "aac"
                mimeLow.contains("alac") || path.endsWith(".alac") -> "alac"
                path.endsWith(".ape") -> "ape"
                path.endsWith(".wv") -> "wv"
                else -> ""
            }
        }

        private fun mimeForExt(ext: String): String = when (ext.lowercase()) {
            "flac" -> "audio/flac"
            "mp3" -> "audio/mpeg"
            "m4a", "m4b", "alac" -> "audio/mp4"
            "aac" -> "audio/aac"
            "opus" -> "audio/opus"
            "ogg" -> "audio/ogg"
            "wav" -> "audio/wav"
            "webm", "weba" -> "audio/webm"
            else -> "audio/*"
        }

        private fun inferAudioLabel(ext: String, mimeLow: String): String {
            val e = ext.ifBlank { audioExtFromMimeOrUrl(mimeLow, "") }.lowercase()
            return when (e) {
                "flac" -> "FLAC \u00B7 Lossless"
                "alac" -> "ALAC \u00B7 Lossless"
                "wav" -> "WAV \u00B7 Lossless"
                "ape" -> "APE \u00B7 Lossless"
                "wv" -> "WavPack \u00B7 Lossless"
                "opus" -> "Opus \u00B7 Audio"
                "webm", "weba" -> "WebM \u00B7 Audio"
                "ogg" -> "OGG \u00B7 Audio"
                "m4a" -> "M4A / AAC \u00B7 Audio"
                "aac" -> "AAC \u00B7 Audio"
                "mp3" -> "MP3 \u00B7 Audio"
                "mka" -> "MKA \u00B7 Audio"
                else -> "Audio"
            }
        }

        private fun detectFlacLabel(b: ByteArray): String? {
            if (b.size < 4 ||
                b[0] != 0x66.toByte() || b[1] != 0x4C.toByte() ||
                b[2] != 0x61.toByte() || b[3] != 0x43.toByte()
            ) return null
            if (b.size >= 22 && (b[4].toInt() and 0x7F) == 0) {
                val b18 = b[18].toInt() and 0xFF
                val b19 = b[19].toInt() and 0xFF
                val b20 = b[20].toInt() and 0xFF
                val b21 = b[21].toInt() and 0xFF
                val sr = (b18 shl 12) or (b19 shl 4) or (b20 ushr 4)
                val bps = (((b20 and 0x01) shl 4) or (b21 ushr 4)) + 1
                if (sr in 8_000..768_000 && bps in 8..32) {
                    val khz = if (sr % 1000 == 0) "${sr / 1000}"
                    else String.format(Locale.US, "%.1f", sr / 1000.0)
                    return "$bps-bit/${khz}kHz \u00B7 FLAC"
                }
            }
            return "FLAC \u00B7 Lossless"
        }

        private fun detectOggExt(b: ByteArray): String? {
            if (b.size < 4 ||
                b[0] != 0x4F.toByte() || b[1] != 0x67.toByte() ||
                b[2] != 0x67.toByte() || b[3] != 0x53.toByte()
            ) return null
            val ascii = String(b, 0, minOf(b.size, 64), Charsets.ISO_8859_1)
            return if (ascii.contains("OpusHead")) "opus" else "ogg"
        }

        private fun looksLikeWav(b: ByteArray): Boolean =
            b.size >= 12 &&
                b[0] == 0x52.toByte() && b[1] == 0x49.toByte() &&
                b[2] == 0x46.toByte() && b[3] == 0x46.toByte() &&
                b[8] == 0x57.toByte() && b[9] == 0x41.toByte() &&
                b[10] == 0x56.toByte() && b[11] == 0x45.toByte()

        private fun looksLikeMp3(b: ByteArray): Boolean {
            if (b.size < 3) return false
            if (b[0] == 0x49.toByte() && b[1] == 0x44.toByte() && b[2] == 0x33.toByte()) return true
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            return b0 == 0xFF && (b1 and 0xE0) == 0xE0 && (b1 and 0x06) == 0x02
        }

        private fun looksLikeAdtsAac(b: ByteArray): Boolean {
            if (b.size < 4) return false
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            return b0 == 0xFF && (b1 and 0xF6) == 0xF0
        }

        private fun looksLikeM4aOrMp4(b: ByteArray): Boolean =
            b.size >= 12 &&
                ((b[4] == 'f'.code.toByte() && b[5] == 't'.code.toByte() && b[6] == 'y'.code.toByte() && b[7] == 'p'.code.toByte()) ||
                    (b[4] == 'm'.code.toByte() && b[5] == 'o'.code.toByte() && b[6] == 'o'.code.toByte() && b[7] == 'v'.code.toByte()) ||
                    (b[4] == 'm'.code.toByte() && b[5] == 'd'.code.toByte() && b[6] == 'a'.code.toByte() && b[7] == 't'.code.toByte()))

        private fun looksLikeEbml(b: ByteArray): Boolean =
            b.size >= 4 &&
                b[0] == 0x1A.toByte() && b[1] == 0x45.toByte() &&
                b[2] == 0xDF.toByte() && b[3] == 0xA3.toByte()

        /** 7-layer music-only JS extractor (injected ONLY on dedicated music sites). */
        val MUSIC_GRABBER_JS = """
            (function(){
              if(window.__zeroplayMusicGrabber)return;
              var B=window.ZeroPlayBridge;
              if(!B||!B.isMusicSiteActive||!B.isMusicSiteActive())return;
              window.__zeroplayMusicGrabber=true;

              var AUD_EXT_RE=/\.(flac|m4a|m4b|mp3|ogg|opus|wav|weba|mka|alac|ape|wv|aac)(\?|#|$)/i;
              var AAC_SEG_RE=/(?:seg|segment|chunk|frag|part)[_-]?\d+\.aac(\?|#|$)|\/\d+\.aac(\?|#|$)/i;
              var blobRegistry=new Map();
              var mseSeq=0;

              function active(){
                try{return !!(window.ZeroPlayBridge&&window.ZeroPlayBridge.isMusicSiteActive&&window.ZeroPlayBridge.isMusicSiteActive());}
                catch(_){return false;}
              }

              // Stack-safe Uint8Array -> Base64 encoder (16 KB slices prevent call-stack overflow)
              function u8ToB64(u8){
                var parts=[];
                var STEP=16384;
                for(var i=0;i<u8.length;i+=STEP){
                  var sub=u8.subarray(i,Math.min(i+STEP,u8.length));
                  parts.push(String.fromCharCode.apply(null,sub));
                }
                return btoa(parts.join(''));
              }

              function fastChunkSig(u8){
                var h=2166136261>>>0;
                var n=u8.length;
                var head=Math.min(64,n);
                for(var i=0;i<head;i++){h^=u8[i];h=Math.imul(h,16777619)>>>0;}
                if(n>64){
                  var tailStart=Math.max(head,n-64);
                  for(var j=tailStart;j<n;j++){h^=u8[j];h=Math.imul(h,16777619)>>>0;}
                }
                return n+':'+h;
              }

              function isInitSegment(u8){
                if(u8.length<8)return false;
                // fMP4 'ftyp' at offset 4, or WebM EBML 0x1A 0x45 0xDF 0xA3, or FLAC 'fLaC'
                if(u8[4]===0x66&&u8[5]===0x74&&u8[6]===0x79&&u8[7]===0x70)return true;
                if(u8[0]===0x1A&&u8[1]===0x45&&u8[2]===0xDF&&u8[3]===0xA3)return true;
                if(u8[0]===0x66&&u8[1]===0x4C&&u8[2]===0x61&&u8[3]===0x43)return true;
                return false;
              }

              function readDomMeta(){
                var h=(location.hostname||'').toLowerCase();
                var t='',a='',al='',art='';
                try{
                  var ms=navigator&&navigator.mediaSession&&navigator.mediaSession.metadata;
                  if(ms){
                    t=ms.title||'';a=ms.artist||'';al=ms.album||'';
                    if(Array.isArray(ms.artwork)&&ms.artwork.length){
                      art=ms.artwork[ms.artwork.length-1].src||ms.artwork[0].src||'';
                    }
                  }
                }catch(_){}
                try{
                  if(!t){
                    if(h.indexOf('music.youtube.com')>=0){
                      var ytT=document.querySelector('ytmusic-player-bar .title');
                      var ytA=document.querySelector('ytmusic-player-bar .byline');
                      if(ytT)t=(ytT.textContent||'').trim();
                      if(ytA)a=(ytA.textContent||'').split('\u2022')[0].trim();
                    }else if(h.indexOf('spotify.com')>=0){
                      var spT=document.querySelector('[data-testid="context-item-info-title"]');
                      var spA=document.querySelector('[data-testid="context-item-info-subtitles"]');
                      if(spT)t=(spT.textContent||'').trim();
                      if(spA)a=(spA.textContent||'').trim();
                    }else if(h.indexOf('saavn.com')>=0){
                      var jsT=document.querySelector('.c-player .o-snippet__title,[class*="player"] [class*="title"] a');
                      var jsA=document.querySelector('.c-player .o-snippet__subtitle,[class*="player"] [class*="subtitle"]');
                      if(jsT)t=(jsT.textContent||'').trim();
                      if(jsA)a=(jsA.textContent||'').trim();
                    }else if(h.indexOf('music.amazon.')>=0){
                      var amT=document.querySelector('#transport music-horizontal-item,[class*="trackTitle"],[data-testid="track-title"]');
                      if(amT)t=(amT.getAttribute('primary-text')||amT.textContent||'').trim();
                      var amA=document.querySelector('#transport music-horizontal-item,[class*="artistName"],[data-testid="artist-name"]');
                      if(amA)a=(amA.getAttribute('secondary-text')||amA.textContent||'').trim();
                    }else if(h.indexOf('soundcloud.com')>=0){
                      var scT=document.querySelector('.playbackSoundBadge__titleLink');
                      var scA=document.querySelector('.playbackSoundBadge__lightLink');
                      if(scT)t=(scT.getAttribute('title')||scT.textContent||'').trim();
                      if(scA)a=(scA.getAttribute('title')||scA.textContent||'').trim();
                    }else if(h.indexOf('monochrome')>=0||h.indexOf('indiachrome')>=0){
                      var mcT=document.querySelector('#now-playing-title,.now-playing-title,.player-track-title,[class*="now-playing"] [class*="title"],[class*="player-bar"] [class*="title"],footer [class*="title"]');
                      var mcA=document.querySelector('#now-playing-artist,.now-playing-artist,.player-track-artist,[class*="now-playing"] [class*="artist"],[class*="player-bar"] [class*="artist"],footer [class*="artist"]');
                      var mcI=document.querySelector('#now-playing-cover,.now-playing-cover,[class*="player-bar"] img,footer img');
                      if(mcT)t=(mcT.textContent||'').trim();
                      if(mcA)a=(mcA.textContent||'').trim();
                      if(mcI&&mcI.src&&!art)art=mcI.src;
                    }else if(h.indexOf('bandcamp.com')>=0){
                      var bcT=document.querySelector('.title_link .title,h2.trackTitle');
                      var bcA=document.querySelector('#name-section h3 a,[itemprop="byArtist"]');
                      if(bcT)t=(bcT.textContent||'').trim();
                      if(bcA)a=(bcA.textContent||'').trim();
                    }
                    if(!t&&document.title){
                      var dt=document.title.replace(/\s*(?:[|\-\u2013\u2014\u00B7]\s*)?(?:YouTube Music|Monochrome(?:\s+Music)?|JioSaavn|Spotify|Amazon Music|SoundCloud|Bandcamp)$/i,'').trim();
                      if(dt&&dt.length>=2&&!/^(?:monochrome|youtube music|jiosaavn|spotify|amazon music|soundcloud|bandcamp)$/i.test(dt))t=dt;
                    }
                  }
                }catch(_){}
                if((t||a)&&window.ZeroPlayBridge&&window.ZeroPlayBridge.musicReportMeta){
                  try{window.ZeroPlayBridge.musicReportMeta(t,a,al,art);}catch(_){}
                }
              }
              window.__zeroplayMusicPingMeta=readDomMeta;

              // Hook navigator.mediaSession.metadata setter for 0ms lag SPA track switches
              try{
                if(window.MediaSession&&MediaSession.prototype){
                  var msDesc=Object.getOwnPropertyDescriptor(MediaSession.prototype,'metadata');
                  if(msDesc&&msDesc.set&&msDesc.configurable){
                    Object.defineProperty(MediaSession.prototype,'metadata',{
                      configurable:true,
                      get:msDesc.get,
                      set:function(md){
                        try{
                          if(active()&&md&&window.ZeroPlayBridge&&window.ZeroPlayBridge.musicReportMeta){
                            var mt=md.title||'';
                            var ma=md.artist||'';
                            var mal=md.album||'';
                            var mart=(Array.isArray(md.artwork)&&md.artwork.length)?(md.artwork[md.artwork.length-1].src||md.artwork[0].src||''):'';
                            if(mt||ma)window.ZeroPlayBridge.musicReportMeta(mt,ma,mal,mart);
                          }
                        }catch(_){}
                        return msDesc.set.call(this,md);
                      }
                    });
                  }
                }
              }catch(_){}

              function reportAudio(url,mime,qHint,bd,sr,isM3u8,isMpd,isDrm){
                if(!active()||!url||typeof url!=='string'||url.indexOf('http')!==0)return;
                if(AAC_SEG_RE.test(url))return;
                try{
                  window.ZeroPlayBridge.musicFoundAudio(
                    url, location.href||'', mime||'', qHint||'', bd|0, sr|0, !!isM3u8, !!isMpd, !!isDrm
                  );
                }catch(_){}
              }

              // Deep JSON inspector: Monochrome BTS/DASH, JioSaavn encrypted_media_url, YouTube player, SoundCloud v2
              function inspectApiJson(txt,reqUrl){
                if(!txt||txt.length>800000)return;
                var hasInteresting=txt.indexOf('manifest')>=0||txt.indexOf('encrypted_media_url')>=0||
                  txt.indexOf('adaptiveFormats')>=0||txt.indexOf('transcodings')>=0||
                  txt.indexOf('saavncdn')>=0||txt.indexOf('.flac')>=0;
                if(!hasInteresting)return;
                var obj;
                try{obj=JSON.parse(txt);}catch(_){return;}

                // YouTube Music youtubei/v1/player response
                try{
                  if(obj&&obj.videoDetails&&obj.videoDetails.title){
                    var vd=obj.videoDetails;
                    var thumbs=vd.thumbnail&&vd.thumbnail.thumbnails;
                    var art=(Array.isArray(thumbs)&&thumbs.length)?(thumbs[thumbs.length-1].url||''):'';
                    if(window.ZeroPlayBridge&&window.ZeroPlayBridge.musicReportMeta){
                      window.ZeroPlayBridge.musicReportMeta(vd.title||'',vd.author||'','',art);
                    }
                  }
                  var fmts=obj&&obj.streamingData&&obj.streamingData.adaptiveFormats;
                  if(Array.isArray(fmts)){
                    for(var f=0;f<fmts.length;f++){
                      var it=fmts[f];
                      if(it&&it.url&&it.mimeType&&it.mimeType.indexOf('audio/')===0){
                        reportAudio(it.url,it.mimeType,'',0,0,false,false,false);
                      }
                    }
                  }
                }catch(_){}

                var stack=[obj];
                var guard=0;
                while(stack.length&&guard++<45){
                  var cur=stack.pop();
                  if(!cur||typeof cur!=='object')continue;
                  if(Array.isArray(cur)){
                    for(var i=0;i<cur.length&&i<18;i++)stack.push(cur[i]);
                    continue;
                  }
                  // JioSaavn encrypted_media_url -> native Kotlin DES-ECB decryptor
                  if(typeof cur.encrypted_media_url==='string'&&cur.encrypted_media_url.length>16){
                    try{
                      var sTitle=cur.song||cur.title||'';
                      var sArtist=cur.primary_artists||cur.singers||cur.music||'';
                      var sAlbum=cur.album||'';
                      var sImg=(cur.image||'').replace('150x150','500x500').replace('50x50','500x500');
                      var has320=cur['320kbps']==='true'||cur['320kbps']===true;
                      if(window.ZeroPlayBridge&&window.ZeroPlayBridge.musicSaavnEncrypted){
                        window.ZeroPlayBridge.musicSaavnEncrypted(cur.encrypted_media_url,sTitle,sArtist,sAlbum,sImg,!!has320);
                      }
                    }catch(_){}
                  }
                  // Monochrome / Tidal / SoundCloud track metadata objects
                  if(typeof cur.title==='string'&&cur.title.length>=2&&(cur.artist||cur.artists||cur.user)&&window.ZeroPlayBridge&&window.ZeroPlayBridge.musicReportMeta){
                    try{
                      var jArtist='';
                      if(cur.artist&&typeof cur.artist.name==='string')jArtist=cur.artist.name;
                      else if(Array.isArray(cur.artists)&&cur.artists.length&&cur.artists[0]&&cur.artists[0].name)jArtist=cur.artists.map(function(x){return x&&x.name||'';}).filter(Boolean).join(', ');
                      else if(cur.user&&typeof cur.user.username==='string')jArtist=cur.user.username;
                      var jAlbum=(cur.album&&typeof cur.album.title==='string')?cur.album.title:'';
                      var jArt='';
                      if(typeof cur.artwork_url==='string')jArt=cur.artwork_url.replace('-large','-t500x500');
                      if(jArtist)window.ZeroPlayBridge.musicReportMeta(cur.title,jArtist,jAlbum,jArt);
                    }catch(_){}
                  }
                  // Monochrome / Tidal base64 BTS JSON or DASH MPD XML
                  if(typeof cur.manifest==='string'&&cur.manifest.length>20){
                    var mm=(cur.manifestMimeType||'').toLowerCase();
                    var bd=parseInt(cur.bitDepth,10)||0;
                    var sr=parseInt(cur.sampleRate,10)||0;
                    var aq=cur.audioQuality||'';
                    try{
                      var decoded=atob(cur.manifest.replace(/\s+/g,''));
                      if(mm.indexOf('bts')>=0||decoded.trim().charAt(0)==='{'){
                        var bts=JSON.parse(decoded);
                        var urls=Array.isArray(bts.urls)?bts.urls:[];
                        var mime=bts.mimeType||'';
                        for(var u=0;u<urls.length;u++){
                          reportAudio(urls[u],mime,aq,bd,sr,false,false,false);
                        }
                      }else if(mm.indexOf('dash')>=0||decoded.indexOf('<MPD')>=0||decoded.indexOf('<mpd')>=0){
                        if(window.ZeroPlayBridge&&window.ZeroPlayBridge.musicDashManifest){
                          window.ZeroPlayBridge.musicDashManifest(decoded,reqUrl||location.href||'',aq,bd,sr);
                        }
                      }
                    }catch(_){}
                  }
                  // SoundCloud v2 resolved transcoding url: {"url":"https://cf-media.sndcdn.com/..."}
                  if(typeof cur.url==='string'&&cur.url.indexOf('http')===0&&(cur.url.indexOf('sndcdn.com')>=0||cur.url.indexOf('saavncdn.com')>=0||AUD_EXT_RE.test(cur.url))){
                    reportAudio(cur.url,'','',0,0,cur.url.indexOf('.m3u8')>=0,false,false);
                  }
                  var keys=Object.keys(cur);
                  for(var k=0;k<keys.length&&k<28;k++){
                    var val=cur[keys[k]];
                    if(val&&typeof val==='object')stack.push(val);
                  }
                }
              }

              // LAYER 1: MSE MediaSource + SourceBuffer.appendBuffer Live Audio Capture
              function hookMediaSourceClass(MS){
                if(!MS||!MS.prototype||!MS.prototype.addSourceBuffer||MS.prototype.__zeroplayMseHooked)return;
                MS.prototype.__zeroplayMseHooked=true;
                var origAdd=MS.prototype.addSourceBuffer;
                MS.prototype.addSourceBuffer=function(mimeType){
                  var sb=origAdd.apply(this,arguments);
                  try{
                    if(active()&&sb&&typeof mimeType==='string'&&mimeType.toLowerCase().indexOf('audio/')===0){
                      var id='mse'+(++mseSeq);
                      sb.__zeroplayMseId=id;
                      sb.__zeroplayMseSeen=new Set();
                      if(window.ZeroPlayBridge&&window.ZeroPlayBridge.musicMseStart){
                        window.ZeroPlayBridge.musicMseStart(id,mimeType);
                      }
                    }
                  }catch(_){}
                  return sb;
                };
              }
              try{hookMediaSourceClass(window.MediaSource);}catch(_){}
              try{hookMediaSourceClass(window.ManagedMediaSource);}catch(_){}

              try{
                if(window.SourceBuffer&&SourceBuffer.prototype.appendBuffer&&!SourceBuffer.prototype.__zeroplayAppendHooked){
                  SourceBuffer.prototype.__zeroplayAppendHooked=true;
                  var origAppend=SourceBuffer.prototype.appendBuffer;
                  SourceBuffer.prototype.appendBuffer=function(data){
                    try{
                      if(active()&&this.__zeroplayMseId&&data){
                        var rawU8=null;
                        if(data instanceof ArrayBuffer){
                          rawU8=new Uint8Array(data);
                        }else if(ArrayBuffer.isView(data)){
                          rawU8=new Uint8Array(data.buffer,data.byteOffset,data.byteLength);
                        }
                        if(rawU8&&rawU8.length>0){
                          var initFlag=isInitSegment(rawU8);
                          var sig=fastChunkSig(rawU8);
                          if(!this.__zeroplayMseSeen)this.__zeroplayMseSeen=new Set();
                          if(initFlag||!this.__zeroplayMseSeen.has(sig)){
                            if(initFlag)this.__zeroplayMseSeen.clear();
                            this.__zeroplayMseSeen.add(sig);
                            if(this.__zeroplayMseSeen.size>2000)this.__zeroplayMseSeen.clear();
                            var copy=rawU8.slice();
                            var bufId=this.__zeroplayMseId;
                            setTimeout(function(){
                              try{
                                if(!active()||!window.ZeroPlayBridge||!window.ZeroPlayBridge.musicMseChunk)return;
                                var SLICE=256*1024;
                                for(var off=0;off<copy.length;off+=SLICE){
                                  var part=copy.subarray(off,Math.min(off+SLICE,copy.length));
                                  window.ZeroPlayBridge.musicMseChunk(bufId,u8ToB64(part),initFlag&&off===0);
                                }
                              }catch(_){}
                            },0);
                          }
                        }
                      }
                    }catch(_){}
                    return origAppend.apply(this,arguments);
                  };
                }
              }catch(_){}

              // LAYER 2 & 3: Hook fetch() & XHR for streams, YouTube player, Monochrome/JioSaavn/SoundCloud APIs
              if(window.fetch){
                var origFetch=window.fetch;
                window.fetch=function(input,init){
                  var reqUrl=typeof input==='string'?input:(input&&input.url?input.url:'');
                  return origFetch.apply(this,arguments).then(function(resp){
                    if(!active())return resp;
                    try{
                      var u=resp.url||reqUrl;
                      if(!u||u.indexOf('http')!==0)return resp;
                      var ct=(resp.headers&&resp.headers.get('content-type')||'').toLowerCase();
                      if(u.indexOf('googlevideo.com/videoplayback')>=0&&(u.indexOf('mime=audio')>=0||/[?&]itag=(140|141|249|250|251|599|600|774)(?:&|$)/.test(u))){
                        reportAudio(u,ct,'',0,0,false,false,false);
                        readDomMeta();
                        return resp;
                      }
                      if(ct.indexOf('audio/')===0||AUD_EXT_RE.test(u)){
                        reportAudio(u,ct,'',0,0,false,false,false);
                        readDomMeta();
                        return resp;
                      }
                      if(ct.indexOf('mpegurl')>=0||/\.m3u8(\?|#|$)/i.test(u)){
                        reportAudio(u,ct,'',0,0,true,false,false);
                        return resp;
                      }
                      if(ct.indexOf('dash+xml')>=0||/\.mpd(\?|#|$)/i.test(u)){
                        resp.clone().text().then(function(xml){
                          if(xml&&window.ZeroPlayBridge&&window.ZeroPlayBridge.musicDashManifest){
                            window.ZeroPlayBridge.musicDashManifest(xml,u,'',0,0);
                          }
                        }).catch(function(){});
                        return resp;
                      }
                      if(ct.indexOf('json')>=0||u.indexOf('/track')>=0||u.indexOf('api.php')>=0||u.indexOf('youtubei/v1/player')>=0||u.indexOf('api-v2.soundcloud.com')>=0){
                        resp.clone().text().then(function(txt){inspectApiJson(txt,u);}).catch(function(){});
                      }
                    }catch(_){}
                    return resp;
                  });
                };
              }

              if(window.XMLHttpRequest){
                var origOpen=XMLHttpRequest.prototype.open;
                var origSend=XMLHttpRequest.prototype.send;
                XMLHttpRequest.prototype.open=function(m,u){
                  this.__zeroplayMusUrl=typeof u==='string'?u:'';
                  return origOpen.apply(this,arguments);
                };
                XMLHttpRequest.prototype.send=function(){
                  var xhr=this;
                  xhr.addEventListener('load',function(){
                    if(!active())return;
                    try{
                      var u=xhr.responseURL||xhr.__zeroplayMusUrl||'';
                      if(!u||u.indexOf('http')!==0)return;
                      var ct=(xhr.getResponseHeader('content-type')||'').toLowerCase();
                      if(u.indexOf('googlevideo.com/videoplayback')>=0&&(u.indexOf('mime=audio')>=0||/[?&]itag=(140|141|249|250|251|599|600|774)(?:&|$)/.test(u))){
                        reportAudio(u,ct,'',0,0,false,false,false);
                        readDomMeta();
                        return;
                      }
                      if(ct.indexOf('audio/')===0||AUD_EXT_RE.test(u)){
                        reportAudio(u,ct,'',0,0,false,false,false);
                        readDomMeta();
                        return;
                      }
                      if((!xhr.responseType||xhr.responseType==='text')&&(ct.indexOf('json')>=0||u.indexOf('/track')>=0||u.indexOf('api.php')>=0||u.indexOf('youtubei/v1/player')>=0||u.indexOf('api-v2.soundcloud.com')>=0)){
                        inspectApiJson(xhr.responseText||'',u);
                      }
                    }catch(_){}
                  });
                  return origSend.apply(this,arguments);
                };
              }

              // LAYER 4: Web Audio API (AudioContext.decodeAudioData) Interceptor
              function hookAudioCtx(AC){
                if(!AC||!AC.prototype||!AC.prototype.decodeAudioData||AC.prototype.__zeroplayDecHooked)return;
                AC.prototype.__zeroplayDecHooked=true;
                var origDec=AC.prototype.decodeAudioData;
                AC.prototype.decodeAudioData=function(audioData){
                  try{
                    if(active()&&audioData&&audioData.byteLength>=150000&&audioData.byteLength<=80*1024*1024){
                      var peek=new Uint8Array(audioData,0,Math.min(16,audioData.byteLength));
                      var mime=null;
                      if(peek[0]===0x66&&peek[1]===0x4C&&peek[2]===0x61&&peek[3]===0x43)mime='audio/flac';
                      else if((peek[0]===0x49&&peek[1]===0x44&&peek[2]===0x33)||(peek[0]===0xFF&&(peek[1]&0xE0)===0xE0))mime='audio/mpeg';
                      else if(peek[0]===0x4F&&peek[1]===0x67&&peek[2]===0x67&&peek[3]===0x53)mime='audio/ogg';
                      else if(peek[0]===0x52&&peek[1]===0x49&&peek[2]===0x46&&peek[3]===0x46)mime='audio/wav';
                      else if(peek[4]===0x66&&peek[5]===0x74&&peek[6]===0x79&&peek[7]===0x70)mime='audio/mp4';
                      if(mime&&window.ZeroPlayBridge&&window.ZeroPlayBridge.musicMseStart&&window.ZeroPlayBridge.musicMseChunk){
                        var copy=new Uint8Array(audioData.slice(0));
                        var wId='wa'+(++mseSeq);
                        window.ZeroPlayBridge.musicMseStart(wId,mime);
                        setTimeout(function(){
                          try{
                            var SLICE=256*1024;
                            for(var off=0;off<copy.length;off+=SLICE){
                              var part=copy.subarray(off,Math.min(off+SLICE,copy.length));
                              window.ZeroPlayBridge.musicMseChunk(wId,u8ToB64(part),off===0);
                            }
                          }catch(_){}
                        },0);
                      }
                    }
                  }catch(_){}
                  return origDec.apply(this,arguments);
                };
              }
              try{hookAudioCtx(window.AudioContext);}catch(_){}
              try{hookAudioCtx(window.webkitAudioContext);}catch(_){}

              // Track <audio> / <video> playback + MediaSession metadata
              ['play','playing','loadedmetadata','durationchange'].forEach(function(ev){
                document.addEventListener(ev,function(e){
                  if(!active())return;
                  var tg=e&&e.target;
                  if(!tg||(tg.tagName!=='AUDIO'&&tg.tagName!=='VIDEO'))return;
                  try{
                    var src=tg.currentSrc||tg.src||(tg.querySelector('source')&&tg.querySelector('source').src)||'';
                    var dur=(typeof tg.duration==='number'&&isFinite(tg.duration))?tg.duration:0;
                    var isPlaying=(ev==='play'||ev==='playing')||(!tg.paused&&!tg.ended);
                    readDomMeta();
                    if(isPlaying)setTimeout(readDomMeta,400);
                    if(window.ZeroPlayBridge&&window.ZeroPlayBridge.musicReportPlayback){
                      window.ZeroPlayBridge.musicReportPlayback(src,dur,!!isPlaying);
                    }
                  }catch(_){}
                },true);
              });

              // LAYER 7: Widevine / EME DRM Detector
              try{
                if(navigator&&navigator.requestMediaKeySystemAccess){
                  var origEme=navigator.requestMediaKeySystemAccess.bind(navigator);
                  navigator.requestMediaKeySystemAccess=function(ks,cfg){
                    if(active()&&window.ZeroPlayBridge&&window.ZeroPlayBridge.musicReportDrm){
                      try{window.ZeroPlayBridge.musicReportDrm(String(ks||'widevine'));}catch(_){}
                      readDomMeta();
                    }
                    return origEme(ks,cfg);
                  };
                }
              }catch(_){}
              try{
                if(window.HTMLMediaElement&&HTMLMediaElement.prototype.setMediaKeys){
                  var origSetKeys=HTMLMediaElement.prototype.setMediaKeys;
                  HTMLMediaElement.prototype.setMediaKeys=function(keys){
                    if(active()&&keys&&window.ZeroPlayBridge&&window.ZeroPlayBridge.musicReportDrm){
                      try{window.ZeroPlayBridge.musicReportDrm('eme');}catch(_){}
                      readDomMeta();
                    }
                    return origSetKeys.apply(this,arguments);
                  };
                }
              }catch(_){}

              // LAYER 5: Blob Download Rescue (Monochrome's tagged FLAC Download button)
              try{
                if(window.URL&&URL.createObjectURL){
                  var origCreate=URL.createObjectURL.bind(URL);
                  URL.createObjectURL=function(obj){
                    var u=origCreate(obj);
                    try{
                      if(active()&&obj&&typeof Blob!=='undefined'&&obj instanceof Blob){
                        var tp=(obj.type||'').toLowerCase();
                        if(tp.indexOf('audio/')===0||tp==='application/octet-stream'||obj.size>150000){
                          blobRegistry.set(u,obj);
                          if(blobRegistry.size>8){
                            var firstKey=blobRegistry.keys().next().value;
                            if(firstKey)blobRegistry.delete(firstKey);
                          }
                        }
                      }
                    }catch(_){}
                    return u;
                  };
                }
              }catch(_){}

              function transferBlobToAndroid(blobUrl,fileName){
                var blob=blobRegistry.get(blobUrl);
                if(!blob||!window.ZeroPlayBridge||!window.ZeroPlayBridge.musicBlobStart)return false;
                var id='b'+Date.now()+'_'+Math.floor(Math.random()*9999);
                var mime=blob.type||'audio/flac';
                try{window.ZeroPlayBridge.musicBlobStart(id,fileName||'',mime);}catch(_){return false;}
                var CHUNK=512*1024;
                var offset=0;
                function nextChunk(){
                  if(offset>=blob.size){
                    try{window.ZeroPlayBridge.musicBlobEnd(id,true);}catch(_){}
                    return;
                  }
                  var slice=blob.slice(offset,Math.min(offset+CHUNK,blob.size));
                  var fr=new FileReader();
                  fr.onload=function(){
                    try{
                      var res=String(fr.result||'');
                      var comma=res.indexOf(',');
                      var b64=comma>=0?res.slice(comma+1):res;
                      window.ZeroPlayBridge.musicBlobChunk(id,b64);
                      offset+=CHUNK;
                      setTimeout(nextChunk,0);
                    }catch(_){
                      try{window.ZeroPlayBridge.musicBlobEnd(id,false);}catch(__){}
                    }
                  };
                  fr.onerror=function(){
                    try{window.ZeroPlayBridge.musicBlobEnd(id,false);}catch(_){}
                  };
                  fr.readAsDataURL(slice);
                }
                nextChunk();
                return true;
              }

              try{
                var origAnchorClick=HTMLAnchorElement.prototype.click;
                HTMLAnchorElement.prototype.click=function(){
                  try{
                    if(active()){
                      var href=this.getAttribute('href')||'';
                      var dl=this.getAttribute('download');
                      if(href.indexOf('blob:')===0&&(dl!==null||blobRegistry.has(href))){
                        if(transferBlobToAndroid(href,dl||''))return;
                      }
                    }
                  }catch(_){}
                  return origAnchorClick.apply(this,arguments);
                };
              }catch(_){}
            })();
        """.trimIndent()

        private val METADATA_PING_JS =
            "(function(){try{if(window.__zeroplayMusicPingMeta)window.__zeroplayMusicPingMeta();}catch(_){}})();"

        private val AUDIO_DOM_SCAN_JS = """
            (function(){
              var out=[];
              try{
                document.querySelectorAll('audio,video').forEach(function(m){
                  var s=m.currentSrc||m.src||(m.querySelector('source')&&m.querySelector('source').src)||'';
                  if(s&&s.indexOf('http')===0&&out.indexOf(s)<0)out.push(s);
                });
              }catch(_){}
              return JSON.stringify(out);
            })();
        """.trimIndent()
    }
}
