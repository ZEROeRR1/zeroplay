package com.zeroplay.app.download

import android.net.Uri
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/**
 * Shared, zero-dependency filename & episode metadata resolver for BOTH Video
 * (movies, TV/anime episodes, torrents, HLS/MP4) and Audio (FLAC, M4A, WebM,
 * MP3, Opus, WAV) across PlayerActivity, WebViewActivity, MusicWebGrabber, and
 * ExternalHlsProxy.
 *
 * Guarantees that streaming server/source/provider names, CDN hostnames,
 * generic tokens ("index", "master", "videoplayback", "Server 1", "Sources"),
 * and SEO page wrappers ("Watch ... Online Free - SiteName") are NEVER chosen
 * as the download filename or episode name.
 */
object MediaFilenameResolver {

    data class ReleaseInfo(
        val title: String,
        val year: String = "",
        val season: Int = 0,
        val episode: Int = 0,
        val episodeTitle: String = "",
    )

    data class ResolvedVideoName(
        val baseTitle: String,
        val season: Int,
        val episode: Int,
        val episodeTitle: String,
        val episodeLabel: String,
        val fileBaseName: String,
    )

    data class ResolvedAudioName(
        val displayTitle: String,
        val fileBaseName: String,
        val trackTitle: String,
        val artist: String,
        val album: String,
    )

    data class EmbeddedAudioTags(
        val title: String = "",
        val artist: String = "",
        val album: String = "",
    ) {
        fun isEmpty(): Boolean = title.isBlank() && artist.isBlank()
    }

    // ---- Precompiled regexes (zero per-call compilation cost) ----

    private val UNSAFE_FILE_RE = Regex("""[\\/:*?"<>|\r\n\t\u0000-\u001F]+""")
    private val MULTI_SPACE_RE = Regex("""\s{2,}""")
    private val URL_PREFIX_RE = Regex("""^(?:https?|magnet|ftp|blob|data):""", RegexOption.IGNORE_CASE)
    private val BARE_DOMAIN_RE = Regex(
        """^(?:www\.)?[a-z0-9-]+(?:\.[a-z0-9-]+)+\.(?:com|net|org|io|st|to|tv|cc|me|xyz|in|co|uk|gg|app|dev|site|live|watch|stream|cloud|pro|club|fun|top|vip|sx|sh|tf|su|ru|de|fr|jp|kr|pw|ws|info|biz|mobi|online|store|tech|cdn)(?:/.*)?$""",
        RegexOption.IGNORE_CASE,
    )
    private val OPAQUE_ID_RE = Regex(
        """^(?:[0-9a-f]{8,}|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|[a-zA-Z0-9_-]{22,}|\d{4,})$""",
        RegexOption.IGNORE_CASE,
    )
    private val QUALITY_OR_SERVER_ONLY_RE = Regex(
        """^(?:(?:server|mirror|source|src|stream|link|cdn|host|player|backup|alt|vip|fast|main|direct|cloud|auto|hls|dash|mp4|mkv|webm|flac|aac|mp3|opus|m4a|sub|dub|raw|hindi|english|eng|tamil|telugu|dual|multi|audio|hd|fhd|uhd|sd|cam|hdcam|webrip|web-dl|bluray|brrip|hdtv|4k|2k|2160p|1440p|1080p|720p|540p|480p|360p|240p|master|index|playlist|manifest|chunklist|videoplayback|torrent|magnet|video|movie|movies|tv|series|show|film|watch|play|download|downloads|loading|untitled|home|search|unknown|default|none|null)\b[\s._\-·•|:()\[\]#0-9]*)+$""",
        RegexOption.IGNORE_CASE,
    )
    private val KNOWN_SOURCE_BRANDS = setOf(
        "cinesrc", "vidsrc", "vidlink", "vidbinge", "vidcloud", "upcloud", "megacloud",
        "rabbitstream", "dokicloud", "streamtape", "doodstream", "dood", "filemoon",
        "streamwish", "wishfast", "mixdrop", "voe", "mp4upload", "lulustream", "luluvdo",
        "hydrax", "abyss", "kwik", "pahe", "animepahe", "hianime", "aniwatch", "zoro",
        "gogoanime", "anitaku", "9anime", "aniwave", "kisskh", "dramacool", "asianload",
        "hdhub4u", "vegamovies", "moviesmod", "filmyzilla", "mkvcinemas", "bollyflix",
        "torrentio", "mediafusion", "comet", "knightcrawler", "annatar", "jackettio",
        "torrentsdb", "sktorrent", "limetorrent", "torrent9", "rutracker", "1lou",
        "stremio", "yts", "1337x", "nyaa", "rarbg", "eztv", "tgx", "torrentgalaxy",
        "piratebay", "thepiratebay", "realdebrid", "alldebrid", "torbox", "premiumize",
        "monochrome", "indiachrome", "youtube", "youtube music", "jiosaavn", "saavn",
        "spotify", "amazon music", "apple music", "soundcloud", "bandcamp", "audiomack",
        "mixcloud", "gaana", "tidal", "deezer", "qobuz", "googlevideo", "saavncdn",
        "hakunaymatata", "cineby", "fmovies", "123movies", "soap2day", "flixhq",
        "sflix", "hdtoday", "lookmovie", "braflix", "binged", "rivestream", "embedsu",
        "superembed", "multiembed", "2embed", "autoembed", "smashystream", "vidplay",
        "mycloud", "filelions", "vidhide", "rpmvid", "vidx", "netmirror", "castle",
    )

    private val LEAD_WATCH_RE = Regex(
        """^(?:(?:watch|stream|download|play|listen(?:\s+to)?|free|hd|full|online)\s+)+""",
        RegexOption.IGNORE_CASE,
    )
    private val TRAIL_SEO_RE = Regex(
        """(?:\s*(?:[|\-–—•·:]\s*)?(?:watch\s+online(?:\s+free)?|online\s+free|free\s+streaming|full\s+(?:movie|episode|hd|song)|hd\s+free|english\s+sub(?:bed)?|sub\s+indo|mp3\s+download|songs?\s+download|listen\s+free|free\s+download|official\s+(?:music\s+)?video|official\s+audio|lyrics?\s+video|4k\s+uhd|1080p\s+hd))+$""",
        RegexOption.IGNORE_CASE,
    )
    private val BRACKET_TAG_RE = Regex(
        """[\[(]\s*(?:(?:1080p|720p|480p|360p|2160p|4k|uhd|hd|fhd|sd|cam|web-?dl|webrip|bluray|hdtv|x264|x265|hevc|av1|aac|flac|mp3|320kbps|sub|dub|eng|hindi|dual\s*audio|multi|official\s*audio|official\s*video|lyrics?|hq|lossless|hi-?res)[\s._\-/]*)+[\])]""",
        RegexOption.IGNORE_CASE,
    )
    private val RELEASE_CUT_RE = Regex(
        """(?:^|[\s._\-\[(])(?:2160p|1440p|1080p|720p|540p|480p|360p|4k|uhd|web-?dl|webrip|web\.?rip|blu-?ray|bdrip|brrip|hdrip|dvdrip|hdtv|hdcam|camrip|ts|telesync|remux|proper|repack|extended|unrated|directors?\.?cut|x264|x265|h\.?264|h\.?265|hevc|av1|xvid|divx|10bit|8bit|hdr10?|dv|dolby\.?vision|atmos|ddp?5\.?1|dd5\.?1|ac3|eac3|dts(?:-?hd)?|truehd|aac\d*(?:\.\d)?|flac|mp3|dual[\s._-]?audio|multi[\s._-]?audio|hindi[\s._-]?dub(?:bed)?|esub|msub|hc)(?:[\s._\-\])]|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val SXXEXX_RE = Regex(
        """(?i)(?:^|[\s._\-\[(·•|])S(\d{1,2})\s*[._\- ]?\s*E(?:P)?(\d{1,4})(?:[\s._\-\])·•|]|$)""",
    )
    private val ALT_SE_RE = Regex(
        """(?i)(?:^|[\s._\-\[(·•|])(\d{1,2})x(\d{1,4})(?:[\s._\-\])·•|]|$)""",
    )
    private val SEASON_EP_WORDS_RE = Regex(
        """(?i)(?:season|s)\s*(\d{1,2})\s*[,.\-·• ]*\s*(?:episode|ep\.?)\s*(\d{1,4})\b""",
    )
    private val EP_ONLY_RE = Regex(
        """(?i)(?:^|[\s._\-\[(·•|])(?:episode|ep\.?|e)\s*0*(\d{1,4})(?:[\s._\-\])·•|]|$)""",
    )
    private val GENERIC_EP_ONLY_RE = Regex(
        """^(?:s\d{1,2}\s*e(?:p)?\s*\d{1,4}|\d{1,2}x\d{1,4}|(?:season\s*\d{1,2}\s*)?(?:episode|ep\.?|e|part|ch\.?|chapter)\s*#?\d{1,4}|#?\d{1,4}|第\s*\d+\s*[集话話])$""",
        RegexOption.IGNORE_CASE,
    )
    private val YEAR_RE = Regex("""(?:^|[\s._\-(])((?:19|20)\d{2})(?:[\s._\-)]|$)""")
    private val KNOWN_EXT_SUFFIX_RE = Regex(
        """\.(?:mp4|mkv|webm|mov|avi|ts|m4v|m3u8|mpd|torrent|flac|alac|wav|m4a|m4b|aac|mp3|opus|ogg|weba|mka|ape|wv)$""",
        RegexOption.IGNORE_CASE,
    )
    private val LEAD_EP_PREFIX_RE = Regex(
        """^(?:s\d{1,2}\s*[._\- ]?e(?:p)?\d{1,4}|season\s*\d{1,2}\s*[,.\- ]*episode\s*\d{1,4}|episode\s*\d{1,4}|ep\.?\s*\d{1,4}|\d{1,2}x\d{1,4})\s*[:\-–—·•|]*\s*""",
        RegexOption.IGNORE_CASE,
    )
    private val SEP_SPLIT_RE = Regex("""\s+(?:\||—|–|::|·|•|-)\s+""")
    private val MUSIC_SITE_SUFFIX_RE = Regex(
        """\s*(?:[|\-–—•·]\s*)?(?:youtube\s+music|monochrome(?:\s+music)?|jiosaavn|saavn|spotify|amazon\s+music|apple\s+music|soundcloud|bandcamp|audiomack|mixcloud|gaana|tidal|deezer|qobuz|song\s+by\s+.+|listen\s+on\s+.+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val CD_FILENAME_STAR_RE = Regex("""filename\*\s*=\s*([^;\s]+)""", RegexOption.IGNORE_CASE)
    private val CD_FILENAME_QUOTED_RE = Regex("filename\\s*=\\s*\"([^\"]+)\"", RegexOption.IGNORE_CASE)
    private val CD_FILENAME_BARE_RE = Regex("""filename\s*=\s*([^;\s]+)""", RegexOption.IGNORE_CASE)

    private val URL_SLUG_SKIP_SEGMENTS = setOf(
        "watch", "movie", "movies", "tv", "series", "show", "shows", "anime", "episode",
        "episodes", "video", "videos", "stream", "embed", "player", "play", "v", "e", "w",
        "title", "film", "films", "media", "hls", "dash", "cdn", "files", "file", "download",
        "downloads", "dl", "get", "track", "tracks", "song", "songs", "album", "albums",
        "artist", "playlist", "audio", "music", "api", "proxy", "m3u8", "master", "index",
    )

    // ---- Core Validators & Sanitizers ----

    fun sanitizeFileName(raw: String, maxLen: Int = 96): String {
        val cleaned = raw
            .replace(UNSAFE_FILE_RE, " ")
            .replace(MULTI_SPACE_RE, " ")
            .trim(' ', '.', '-', '_', '·', '•', '|')
        return if (cleaned.length > maxLen) cleaned.take(maxLen).trimEnd(' ', '.', '-', '_') else cleaned
    }

    /** Produces a URL-safe ASCII path slug for local 1DM+ HLS proxy URLs (e.g. `Breaking_Bad_-_S01E02`). */
    fun safePathSlug(raw: String, maxLen: Int = 64): String {
        val base = sanitizeFileName(raw, maxLen)
        if (base.isBlank()) return ""
        return base
            .replace(Regex("""[^A-Za-z0-9._\-]+"""), "_")
            .replace(Regex("""_{2,}"""), "_")
            .trim('_', '.', '-')
            .take(maxLen)
    }

    fun hostStem(urlOrHost: String?): String {
        val raw = urlOrHost?.trim().orEmpty()
        if (raw.isBlank()) return ""
        val host = if (raw.contains("://")) {
            runCatching { URI(raw).host?.lowercase().orEmpty() }.getOrDefault("")
        } else {
            raw.lowercase().substringBefore('/').substringBefore(':')
        }.trimEnd('.')
        if (host.isBlank()) return ""
        val parts = host.split('.').filter {
            it.isNotBlank() && it != "www" && it != "m" && it != "open" &&
                it != "play" && it != "music" && it != "cdn" && it != "tracks" && it != "api"
        }
        return when {
            parts.size >= 2 -> parts[parts.size - 2]
            parts.size == 1 -> parts[0]
            else -> ""
        }
    }

    /**
     * Returns true when [raw] is NOT a real media title — e.g. it's blank, a URL,
     * a bare domain, a CDN hostname, a known provider/source/server name, a quality
     * badge, or a random hex/UUID token.
     */
    fun isJunkOrSourceName(
        raw: String?,
        knownSourceNames: Collection<String> = emptyList(),
        pageUrl: String? = null,
        streamUrl: String? = null,
    ): Boolean {
        val s = raw?.trim().orEmpty()
        if (s.length < 2) return true
        if (URL_PREFIX_RE.containsMatchIn(s)) return true
        if (BARE_DOMAIN_RE.matches(s)) return true
        if (OPAQUE_ID_RE.matches(s)) return true
        if (QUALITY_OR_SERVER_ONLY_RE.matches(s)) return true

        val low = s.lowercase()
        val norm = normalizeForCompare(s)
        if (norm.length < 2) return true
        if (norm in KNOWN_SOURCE_BRANDS || low in KNOWN_SOURCE_BRANDS) return true

        val pageStem = hostStem(pageUrl)
        val streamStem = hostStem(streamUrl)
        if (pageStem.length >= 3 && (norm == pageStem || low == pageStem)) return true
        if (streamStem.length >= 3 && (norm == streamStem || low == streamStem)) return true

        for (src in knownSourceNames) {
            val sn = normalizeForCompare(src)
            if (sn.length >= 3 && norm == sn) return true
            val srcStem = hostStem(src)
            if (srcStem.length >= 3 && norm == srcStem) return true
        }

        // Pattern like "TorrentsDB | 1080P | WEB-DL | Seeder: 224 | Provider: sktorrent"
        if (low.contains("seeder:") || low.contains("provider:") || low.contains("torrentsdb")) {
            return true
        }

        // Pattern like "1080p · HLS · vidsrc.to" or "Master · HLS · example.com"
        if ((low.contains(" · ") || low.contains(" | ")) && BARE_DOMAIN_RE.containsMatchIn(low)) {
            val nonDomainParts = low.split(Regex("""\s*[·|•]\s*"""))
                .filter { p -> p.isNotBlank() && !BARE_DOMAIN_RE.matches(p) && !QUALITY_OR_SERVER_ONLY_RE.matches(p) }
            if (nonDomainParts.isEmpty()) return true
        }
        return false
    }

    private fun normalizeForCompare(s: String): String =
        s.lowercase()
            .replace(KNOWN_EXT_SUFFIX_RE, "")
            .replace(Regex("""[^a-z0-9]+"""), "")
            .trim()

    // ---- Web Page Title & Release Filename Parsers ----

    /** Strips site branding ("| CineSrc", "- Monochrome"), "Watch ... Online Free", and quality tags. */
    fun cleanWebTitle(
        raw: String?,
        siteUrl: String? = null,
        siteName: String? = null,
        extraBannedBrands: Collection<String> = emptyList(),
    ): String {
        var s = raw?.trim().orEmpty()
        if (s.isBlank() || URL_PREFIX_RE.containsMatchIn(s)) return ""
        s = s.replace('\u00A0', ' ').replace(MULTI_SPACE_RE, " ").trim()

        val bannedStems = LinkedHashSet<String>().apply {
            hostStem(siteUrl).takeIf { it.length >= 3 }?.let { add(it) }
            siteName?.let { normalizeForCompare(it) }?.takeIf { it.length >= 3 }?.let { add(it) }
            extraBannedBrands.forEach { b ->
                normalizeForCompare(b).takeIf { it.length >= 3 }?.let { add(it) }
                hostStem(b).takeIf { it.length >= 3 }?.let { add(it) }
            }
        }

        val segs = SEP_SPLIT_RE.split(s).map { it.trim() }.filter { it.isNotBlank() }.toMutableList()
        while (segs.size > 1) {
            val last = segs.last()
            val lastNorm = normalizeForCompare(last)
            val isTrailingJunk = lastNorm in KNOWN_SOURCE_BRANDS ||
                lastNorm in bannedStems ||
                BARE_DOMAIN_RE.matches(last) ||
                QUALITY_OR_SERVER_ONLY_RE.matches(last) ||
                TRAIL_SEO_RE.matches(last) ||
                bannedStems.any { b -> b.length >= 4 && lastNorm.contains(b) && last.length <= b.length + 14 }
            if (isTrailingJunk) segs.removeAt(segs.lastIndex) else break
        }
        while (segs.size > 1) {
            val first = segs.first()
            val firstNorm = normalizeForCompare(first)
            val isLeadingJunk = firstNorm in KNOWN_SOURCE_BRANDS ||
                firstNorm in bannedStems ||
                BARE_DOMAIN_RE.matches(first) ||
                QUALITY_OR_SERVER_ONLY_RE.matches(first)
            if (isLeadingJunk) segs.removeAt(0) else break
        }

        var out = segs.joinToString(" - ")
        out = LEAD_WATCH_RE.replace(out, "")
        out = TRAIL_SEO_RE.replace(out, "")
        out = BRACKET_TAG_RE.replace(out, " ")
        out = sanitizeFileName(out)

        val known = buildList {
            if (!siteName.isNullOrBlank()) add(siteName)
            addAll(extraBannedBrands)
        }
        return if (isJunkOrSourceName(out, known, pageUrl = siteUrl)) "" else out
    }

    /**
     * Parses a torrent/release/media filename or URL path slug such as:
     *  - `Breaking.Bad.S01E02.Cats.in.the.Bag.1080p.BluRay.x264-GROUP.mkv`
     *  - `Inception.2010.2160p.UHD.BluRay.REMUX.mkv`
     *  - `Attack_on_Titan_Episode_12_1080p.mp4`
     */
    fun parseReleaseInfo(raw: String?): ReleaseInfo? {
        var s = raw?.trim().orEmpty()
        if (s.isBlank()) return null
        if (s.contains('/') && !s.startsWith("http", true)) {
            s = s.substringAfterLast('/')
        }
        s = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
        s = KNOWN_EXT_SUFFIX_RE.replace(s, "").trim()
        if (s.length < 3 || OPAQUE_ID_RE.matches(s) || BARE_DOMAIN_RE.matches(s)) return null

        val dotCount = s.count { it == '.' }
        val spaceCount = s.count { it == ' ' }
        var norm = if (dotCount >= 2 && dotCount > spaceCount) {
            s.replace('.', ' ').replace('_', ' ')
        } else {
            s.replace('_', ' ')
        }
        norm = norm.replace(MULTI_SPACE_RE, " ").trim()

        var season = 0
        var episode = 0
        var epMatchStart = -1
        var epMatchEnd = -1

        SXXEXX_RE.find(norm)?.let { m ->
            season = m.groupValues[1].toIntOrNull() ?: 0
            episode = m.groupValues[2].toIntOrNull() ?: 0
            epMatchStart = m.range.first
            epMatchEnd = m.range.last + 1
        }
        if (episode == 0) {
            ALT_SE_RE.find(norm)?.let { m ->
                season = m.groupValues[1].toIntOrNull() ?: 0
                episode = m.groupValues[2].toIntOrNull() ?: 0
                epMatchStart = m.range.first
                epMatchEnd = m.range.last + 1
            }
        }
        if (episode == 0) {
            SEASON_EP_WORDS_RE.find(norm)?.let { m ->
                season = m.groupValues[1].toIntOrNull() ?: 0
                episode = m.groupValues[2].toIntOrNull() ?: 0
                epMatchStart = m.range.first
                epMatchEnd = m.range.last + 1
            }
        }
        if (episode == 0) {
            EP_ONLY_RE.find(norm)?.let { m ->
                episode = m.groupValues[1].toIntOrNull() ?: 0
                epMatchStart = m.range.first
                epMatchEnd = m.range.last + 1
            }
        }

        val cutIdx = RELEASE_CUT_RE.find(norm)?.range?.first ?: norm.length
        val titleCut = if (epMatchStart > 0) minOf(epMatchStart, cutIdx) else cutIdx
        var titlePart = norm.substring(0, titleCut).trim()
        var epTitle = ""

        if (epMatchEnd > 0 && epMatchEnd < cutIdx) {
            val rawBetween = norm.substring(epMatchEnd, cutIdx).trim(' ', '-', '–', '—', '·', '•', ':')
            if (rawBetween.length in 2..64 && !isJunkOrSourceName(rawBetween)) {
                epTitle = sanitizeFileName(rawBetween, 64)
            }
        }

        var year = ""
        YEAR_RE.find(titlePart)?.let { ym ->
            val y = ym.groupValues[1]
            val idx = ym.range.first
            if (idx >= 2) {
                year = y
                titlePart = titlePart.substring(0, idx).trim()
            }
        }

        titlePart = BRACKET_TAG_RE.replace(titlePart, " ")
        titlePart = LEAD_WATCH_RE.replace(titlePart, "")
        titlePart = sanitizeFileName(titlePart, 80)

        if (titlePart.isBlank() || isJunkOrSourceName(titlePart)) {
            if (season == 0 && episode == 0) return null
            titlePart = ""
        }

        return ReleaseInfo(
            title = titlePart,
            year = if (episode == 0) year else "",
            season = season,
            episode = episode,
            episodeTitle = epTitle,
        )
    }

    /** Extracts a human-readable candidate from a meaningful URL path slug (rejects CDN/hash/index URLs). */
    fun extractTitleFromUrl(rawUrl: String?): ReleaseInfo? {
        val u = rawUrl?.trim().orEmpty()
        if (u.isBlank()) return null

        if (u.startsWith("magnet:", ignoreCase = true)) {
            val dn = runCatching { Uri.parse(u).getQueryParameter("dn") }.getOrNull()?.trim()
            if (!dn.isNullOrBlank()) return parseReleaseInfo(dn)
            return null
        }

        if (!u.startsWith("http://", true) && !u.startsWith("https://", true)) return null
        val uri = runCatching { Uri.parse(u) }.getOrNull() ?: return null

        for (qKey in listOf("filename", "file", "title", "name")) {
            val qVal = uri.getQueryParameter(qKey)?.trim()
            if (!qVal.isNullOrBlank()) {
                parseReleaseInfo(qVal)?.takeIf { it.title.isNotBlank() }?.let { return it }
            }
        }

        val segments = uri.pathSegments.orEmpty().map { it.trim() }.filter { it.isNotBlank() }
        if (segments.isEmpty()) return null

        for (i in segments.lastIndex downTo 0) {
            val seg = runCatching { URLDecoder.decode(segments[i], "UTF-8") }.getOrDefault(segments[i])
            val noExt = KNOWN_EXT_SUFFIX_RE.replace(seg, "").trim()
            val low = noExt.lowercase()
            if (noExt.length < 3 || low in URL_SLUG_SKIP_SEGMENTS) continue
            if (OPAQUE_ID_RE.matches(noExt) || BARE_DOMAIN_RE.matches(noExt)) continue
            if (!noExt.any { it.isLetter() }) continue
            val spaced = if (noExt.contains('-') && !noExt.contains(' ')) {
                noExt.replace('-', ' ')
            } else {
                noExt
            }
            val parsed = parseReleaseInfo(spaced)
            if (parsed != null && (parsed.title.isNotBlank() || parsed.episode > 0)) {
                return parsed
            }
        }
        return null
    }

    // ---- Episode Name Sanitizer ----

    /**
     * Cleans an episode name/subtitle so source names, server labels, quality tags,
     * generic "Episode 5" repeats, and duplicated show titles are cleanly stripped.
     */
    fun cleanEpisodeName(
        rawEpisodeName: String?,
        showTitle: String = "",
        knownSourceNames: Collection<String> = emptyList(),
        pageUrl: String? = null,
        streamUrl: String? = null,
    ): String {
        var ep = rawEpisodeName?.trim().orEmpty()
        if (ep.isBlank()) return ""
        ep = ep.replace('\u00A0', ' ').replace(MULTI_SPACE_RE, " ").trim()
        ep = LEAD_EP_PREFIX_RE.replace(ep, "").trim()
        if (showTitle.isNotBlank() && ep.startsWith(showTitle, ignoreCase = true)) {
            val rest = ep.substring(showTitle.length).trim(' ', '-', '–', '—', '·', '•', ':')
            ep = LEAD_EP_PREFIX_RE.replace(rest, "").trim()
        }
        ep = BRACKET_TAG_RE.replace(ep, " ").trim()
        ep = sanitizeFileName(ep, 64)
        if (ep.isBlank()) return ""
        if (GENERIC_EP_ONLY_RE.matches(ep)) return ""
        if (showTitle.isNotBlank() && normalizeForCompare(ep) == normalizeForCompare(showTitle)) return ""
        if (isJunkOrSourceName(ep, knownSourceNames, pageUrl = pageUrl, streamUrl = streamUrl)) return ""
        return ep
    }

    fun formatEpisodeCode(season: Int, episode: Int): String = when {
        season > 0 && episode > 0 ->
            "S" + season.toString().padStart(2, '0') + "E" + episode.toString().padStart(2, '0')
        episode > 0 ->
            "E" + episode.toString().padStart(2, '0')
        else -> ""
    }

    fun formatEpisodeDisplayLabel(
        season: Int,
        episode: Int,
        cleanEpisodeTitle: String,
    ): String {
        val code = when {
            season > 0 && episode > 0 -> formatEpisodeCode(season, episode)
            episode > 0 -> "Episode $episode"
            else -> ""
        }
        return when {
            code.isNotBlank() && cleanEpisodeTitle.isNotBlank() -> "$code \u00B7 $cleanEpisodeTitle"
            code.isNotBlank() -> code
            cleanEpisodeTitle.isNotBlank() -> cleanEpisodeTitle
            else -> ""
        }
    }

    // ---- Master Video & Audio Filename Resolvers ----

    fun resolveVideoName(
        explicitTitle: String? = null,
        pageTitle: String? = null,
        siteName: String? = null,
        pageUrl: String? = null,
        seasonHint: Int = 0,
        episodeHint: Int = 0,
        episodeNameHint: String? = null,
        torrentFileHint: String? = null,
        sourceName: String? = null,
        providerName: String? = null,
        streamUrl: String? = null,
        contentDispositionFilename: String? = null,
    ): ResolvedVideoName {
        val knownSources = buildList {
            if (!siteName.isNullOrBlank()) add(siteName)
            if (!providerName.isNullOrBlank()) add(providerName)
            if (!sourceName.isNullOrBlank()) add(sourceName)
        }

        val fromTorrent = parseReleaseInfo(torrentFileHint)
        val fromCd = parseReleaseInfo(contentDispositionFilename)
        val fromStreamUrl = extractTitleFromUrl(streamUrl)
        val fromPageUrl = extractTitleFromUrl(pageUrl)

        val cleanedExplicit = cleanWebTitle(explicitTitle, pageUrl, siteName, knownSources)
        val cleanedPage = cleanWebTitle(pageTitle, pageUrl, siteName, knownSources)
        val parsedExplicit = parseReleaseInfo(cleanedExplicit)
        val parsedPage = parseReleaseInfo(cleanedPage)

        var season = seasonHint.coerceAtLeast(0)
        var episode = episodeHint.coerceAtLeast(0)
        val epParsedFromLabel = parseReleaseInfo(episodeNameHint)
        for (p in listOfNotNull(epParsedFromLabel, parsedExplicit, parsedPage, fromTorrent, fromCd, fromPageUrl, fromStreamUrl)) {
            if (season == 0 && p.season > 0) season = p.season
            if (episode == 0 && p.episode > 0) episode = p.episode
        }

        fun stripEmbeddedEp(t: String): String {
            if (t.isBlank()) return ""
            var out = SXXEXX_RE.replace(t, " ")
            out = SEASON_EP_WORDS_RE.replace(out, " ")
            out = ALT_SE_RE.replace(out, " ")
            if (episode > 0) out = EP_ONLY_RE.replace(out, " ")
            out = BRACKET_TAG_RE.replace(out, " ")
            return sanitizeFileName(out, 80)
        }

        val candidates = listOf(
            stripEmbeddedEp(cleanedExplicit),
            stripEmbeddedEp(cleanedPage),
            fromTorrent?.let { if (it.year.isNotBlank()) "${it.title} (${it.year})" else it.title }.orEmpty(),
            fromCd?.title.orEmpty(),
            fromPageUrl?.let { if (it.year.isNotBlank()) "${it.title} (${it.year})" else it.title }.orEmpty(),
            fromStreamUrl?.title.orEmpty(),
        )
        var baseTitle = candidates.firstOrNull { cand ->
            cand.isNotBlank() && !isJunkOrSourceName(cand, knownSources, pageUrl = pageUrl, streamUrl = streamUrl)
        }.orEmpty()

        // Only parse sourceName as last resort if it holds an actual scene release title, never a server/provider name
        if (baseTitle.isBlank() && !sourceName.isNullOrBlank() &&
            !isJunkOrSourceName(sourceName, listOfNotNull(siteName, providerName), pageUrl = pageUrl, streamUrl = streamUrl)
        ) {
            val fromSrc = parseReleaseInfo(sourceName)
            val srcCand = fromSrc?.title.orEmpty()
            if (srcCand.length >= 3 && !isJunkOrSourceName(srcCand, listOfNotNull(siteName, providerName), pageUrl = pageUrl, streamUrl = streamUrl)) {
                baseTitle = if (fromSrc?.year?.isNotBlank() == true) "$srcCand (${fromSrc.year})" else srcCand
                if (season == 0 && fromSrc != null && fromSrc.season > 0) season = fromSrc.season
                if (episode == 0 && fromSrc != null && fromSrc.episode > 0) episode = fromSrc.episode
            }
        }
        if (baseTitle.isBlank()) baseTitle = "Video"

        val cleanEpTitle = listOf(
            episodeNameHint,
            fromTorrent?.episodeTitle,
            fromCd?.episodeTitle,
            parsedExplicit?.episodeTitle,
            parsedPage?.episodeTitle,
        ).firstNotNullOfOrNull { raw ->
            cleanEpisodeName(raw, baseTitle, knownSources, pageUrl = pageUrl, streamUrl = streamUrl)
                .takeIf { it.isNotBlank() }
        }.orEmpty()

        val epLabel = formatEpisodeDisplayLabel(season, episode, cleanEpTitle)
        val epCode = formatEpisodeCode(season, episode)

        val fileBaseName = sanitizeFileName(
            buildString {
                append(baseTitle)
                if (epCode.isNotBlank() && !baseTitle.contains(epCode, ignoreCase = true)) {
                    append(" - ").append(epCode)
                }
                if (cleanEpTitle.isNotBlank() && !baseTitle.contains(cleanEpTitle, ignoreCase = true)) {
                    append(" - ").append(cleanEpTitle)
                }
            },
            maxLen = 96,
        ).ifBlank { "Video" }

        return ResolvedVideoName(
            baseTitle = baseTitle,
            season = season,
            episode = episode,
            episodeTitle = cleanEpTitle,
            episodeLabel = epLabel,
            fileBaseName = fileBaseName,
        )
    }

    fun resolveAudioName(
        trackTitle: String? = null,
        artist: String? = null,
        album: String? = null,
        embeddedTitle: String? = null,
        embeddedArtist: String? = null,
        embeddedAlbum: String? = null,
        contentDispositionFilename: String? = null,
        pageTitle: String? = null,
        platformName: String? = null,
        pageUrl: String? = null,
        streamUrl: String? = null,
    ): ResolvedAudioName {
        val knownSources = buildList {
            if (!platformName.isNullOrBlank()) add(platformName)
            hostStem(pageUrl).takeIf { it.isNotBlank() }?.let { add(it) }
            hostStem(streamUrl).takeIf { it.isNotBlank() }?.let { add(it) }
        }

        fun cleanAudioPart(raw: String?): String {
            var s = raw?.trim().orEmpty()
            if (s.isBlank()) return ""
            s = MUSIC_SITE_SUFFIX_RE.replace(s, "")
            s = BRACKET_TAG_RE.replace(s, " ")
            s = sanitizeFileName(s, 72)
            return if (isJunkOrSourceName(s, knownSources, pageUrl = pageUrl, streamUrl = streamUrl)) "" else s
        }

        var bestTrack = cleanAudioPart(trackTitle).ifBlank { cleanAudioPart(embeddedTitle) }
        var bestArtist = cleanAudioPart(artist).ifBlank { cleanAudioPart(embeddedArtist) }
        val bestAlbum = cleanAudioPart(album).ifBlank { cleanAudioPart(embeddedAlbum) }

        if (bestTrack.isBlank() && !contentDispositionFilename.isNullOrBlank()) {
            val cdClean = cleanAudioPart(KNOWN_EXT_SUFFIX_RE.replace(contentDispositionFilename, ""))
            if (cdClean.isNotBlank()) bestTrack = cdClean
        }

        if (bestTrack.isBlank() && !pageTitle.isNullOrBlank()) {
            val ptClean = cleanAudioPart(cleanWebTitle(pageTitle, pageUrl, platformName, knownSources))
            if (ptClean.isNotBlank()) bestTrack = ptClean
        }

        if (bestTrack.isBlank() && !streamUrl.isNullOrBlank()) {
            val fromUrl = extractTitleFromUrl(streamUrl)?.title.orEmpty()
            val urlClean = cleanAudioPart(fromUrl)
            if (urlClean.isNotBlank()) bestTrack = urlClean
        }

        if (bestArtist.isBlank() && bestTrack.contains(" - ")) {
            val parts = bestTrack.split(" - ", limit = 2)
            val left = cleanAudioPart(parts[0])
            val right = cleanAudioPart(parts[1])
            if (left.isNotBlank() && right.isNotBlank()) {
                bestArtist = left
                bestTrack = right
            }
        }

        val combined = when {
            bestArtist.isNotBlank() && bestTrack.isNotBlank() && !bestTrack.contains(bestArtist, ignoreCase = true) ->
                "$bestArtist - $bestTrack"
            bestTrack.isNotBlank() -> bestTrack
            bestArtist.isNotBlank() -> bestArtist
            else -> "Audio"
        }
        val safe = sanitizeFileName(combined, 96).ifBlank { "Audio" }
        return ResolvedAudioName(
            displayTitle = safe,
            fileBaseName = safe,
            trackTitle = bestTrack,
            artist = bestArtist,
            album = bestAlbum,
        )
    }

    // ---- HTTP Content-Disposition & Binary Audio Tag Sniffers ----

    fun parseContentDispositionFilename(header: String?): String? {
        val h = header?.trim().orEmpty()
        if (h.isBlank()) return null
        CD_FILENAME_STAR_RE.find(h)?.let { m ->
            val raw = m.groupValues[1].trim().trim('"', '\'')
            val encoded = raw.substringAfter("''", raw)
            val decoded = runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrDefault(encoded).trim()
            if (decoded.isNotBlank()) return decoded.substringAfterLast('/').substringAfterLast('\\')
        }
        CD_FILENAME_QUOTED_RE.find(h)?.let { m ->
            val v = m.groupValues[1].trim()
            if (v.isNotBlank()) return v.substringAfterLast('/').substringAfterLast('\\')
        }
        CD_FILENAME_BARE_RE.find(h)?.let { m ->
            val v = m.groupValues[1].trim().trim('"', '\'')
            if (v.isNotBlank()) return v.substringAfterLast('/').substringAfterLast('\\')
        }
        return null
    }

    fun extractEmbeddedAudioTags(bytes: ByteArray): EmbeddedAudioTags {
        if (bytes.size < 16) return EmbeddedAudioTags()
        if (bytes[0] == 0x66.toByte() && bytes[1] == 0x4C.toByte() &&
            bytes[2] == 0x61.toByte() && bytes[3] == 0x43.toByte()
        ) {
            return parseFlacVorbisTags(bytes)
        }
        if (bytes[0] == 0x49.toByte() && bytes[1] == 0x44.toByte() && bytes[2] == 0x33.toByte()) {
            return parseId3v2Tags(bytes)
        }
        return EmbeddedAudioTags()
    }

    private fun parseFlacVorbisTags(b: ByteArray): EmbeddedAudioTags {
        var pos = 4
        while (pos + 4 <= b.size) {
            val h0 = b[pos].toInt() and 0xFF
            val isLast = (h0 and 0x80) != 0
            val btype = h0 and 0x7F
            val blen = ((b[pos + 1].toInt() and 0xFF) shl 16) or
                ((b[pos + 2].toInt() and 0xFF) shl 8) or
                (b[pos + 3].toInt() and 0xFF)
            pos += 4
            if (blen < 0 || pos + blen > b.size) break
            if (btype == 4) {
                return parseVorbisCommentPayload(b, pos, pos + blen)
            }
            pos += blen
            if (isLast) break
        }
        return EmbeddedAudioTags()
    }

    private fun parseVorbisCommentPayload(b: ByteArray, start: Int, end: Int): EmbeddedAudioTags {
        fun readLe32(off: Int): Int {
            if (off + 4 > end) return -1
            return (b[off].toInt() and 0xFF) or
                ((b[off + 1].toInt() and 0xFF) shl 8) or
                ((b[off + 2].toInt() and 0xFF) shl 16) or
                ((b[off + 3].toInt() and 0xFF) shl 24)
        }
        var p = start
        val vendorLen = readLe32(p)
        if (vendorLen < 0 || p + 4 + vendorLen > end) return EmbeddedAudioTags()
        p += 4 + vendorLen
        val count = readLe32(p)
        if (count <= 0 || count > 200) return EmbeddedAudioTags()
        p += 4
        var title = ""
        var artist = ""
        var album = ""
        for (i in 0 until count) {
            val len = readLe32(p)
            if (len < 0 || p + 4 + len > end) break
            p += 4
            val kv = String(b, p, len, Charsets.UTF_8)
            p += len
            val eq = kv.indexOf('=')
            if (eq > 0) {
                val key = kv.substring(0, eq).trim().uppercase(Locale.US)
                val value = kv.substring(eq + 1).trim()
                if (value.isNotBlank()) {
                    when (key) {
                        "TITLE" -> if (title.isBlank()) title = value
                        "ARTIST", "ALBUMARTIST" -> if (artist.isBlank()) artist = value
                        "ALBUM" -> if (album.isBlank()) album = value
                    }
                }
            }
        }
        return EmbeddedAudioTags(title, artist, album)
    }

    private fun parseId3v2Tags(b: ByteArray): EmbeddedAudioTags {
        if (b.size < 10) return EmbeddedAudioTags()
        val major = b[3].toInt() and 0xFF
        if (major != 3 && major != 4) return EmbeddedAudioTags()
        val tagSize = ((b[6].toInt() and 0x7F) shl 21) or
            ((b[7].toInt() and 0x7F) shl 14) or
            ((b[8].toInt() and 0x7F) shl 7) or
            (b[9].toInt() and 0x7F)
        val limit = minOf(b.size, 10 + tagSize)
        var pos = 10
        if ((b[5].toInt() and 0x40) != 0 && pos + 4 <= limit) {
            val extSize = if (major == 4) {
                ((b[pos].toInt() and 0x7F) shl 21) or ((b[pos + 1].toInt() and 0x7F) shl 14) or
                    ((b[pos + 2].toInt() and 0x7F) shl 7) or (b[pos + 3].toInt() and 0x7F)
            } else {
                ((b[pos].toInt() and 0xFF) shl 24) or ((b[pos + 1].toInt() and 0xFF) shl 16) or
                    ((b[pos + 2].toInt() and 0xFF) shl 8) or (b[pos + 3].toInt() and 0xFF)
            }
            pos += extSize.coerceAtLeast(0)
        }
        var title = ""
        var artist = ""
        var album = ""
        while (pos + 10 <= limit) {
            if (b[pos] == 0.toByte()) break
            val frameId = String(b, pos, 4, Charsets.ISO_8859_1)
            val fSize = if (major == 4) {
                ((b[pos + 4].toInt() and 0x7F) shl 21) or ((b[pos + 5].toInt() and 0x7F) shl 14) or
                    ((b[pos + 6].toInt() and 0x7F) shl 7) or (b[pos + 7].toInt() and 0x7F)
            } else {
                ((b[pos + 4].toInt() and 0xFF) shl 24) or ((b[pos + 5].toInt() and 0xFF) shl 16) or
                    ((b[pos + 6].toInt() and 0xFF) shl 8) or (b[pos + 7].toInt() and 0xFF)
            }
            pos += 10
            if (fSize <= 0 || pos + fSize > limit) break
            if (frameId == "TIT2" || frameId == "TPE1" || frameId == "TALB") {
                val decoded = decodeId3Text(b, pos, fSize)
                if (decoded.isNotBlank()) {
                    when (frameId) {
                        "TIT2" -> if (title.isBlank()) title = decoded
                        "TPE1" -> if (artist.isBlank()) artist = decoded
                        "TALB" -> if (album.isBlank()) album = decoded
                    }
                }
            }
            pos += fSize
            if (title.isNotBlank() && artist.isNotBlank() && album.isNotBlank()) break
        }
        return EmbeddedAudioTags(title, artist, album)
    }

    private fun decodeId3Text(b: ByteArray, offset: Int, len: Int): String {
        if (len <= 1) return ""
        val enc = b[offset].toInt() and 0xFF
        val dataOff = offset + 1
        val dataLen = len - 1
        val raw = runCatching {
            when (enc) {
                0 -> String(b, dataOff, dataLen, Charsets.ISO_8859_1)
                1 -> String(b, dataOff, dataLen, Charsets.UTF_16)
                2 -> String(b, dataOff, dataLen, Charsets.UTF_16BE)
                3 -> String(b, dataOff, dataLen, Charsets.UTF_8)
                else -> String(b, dataOff, dataLen, Charsets.UTF_8)
            }
        }.getOrDefault("")
        return raw.trim('\u0000', ' ', '\uFEFF')
    }

    fun inferMediaExtension(
        url: String,
        mimeType: String? = null,
        extHint: String? = null,
        isM3u8: Boolean = false,
        isMpd: Boolean = false,
    ): String {
        val hint = extHint?.trim()?.removePrefix(".")?.lowercase().orEmpty()
        if (hint.isNotBlank() && hint != "m3u8" && hint != "mpd") return hint
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        val mime = mimeType?.lowercase().orEmpty()
        return when {
            mime.contains("flac") || path.endsWith(".flac") -> "flac"
            mime.contains("alac") || path.endsWith(".alac") -> "alac"
            mime.contains("wav") || path.endsWith(".wav") -> "wav"
            mime.contains("opus") || path.endsWith(".opus") -> "opus"
            mime.contains("ogg") || path.endsWith(".ogg") -> "ogg"
            mime.contains("mpeg") && mime.startsWith("audio/") || path.endsWith(".mp3") -> "mp3"
            mime.contains("audio/mp4") || path.endsWith(".m4a") || path.endsWith(".m4b") -> "m4a"
            mime.contains("audio/aac") || path.endsWith(".aac") -> "aac"
            mime.contains("audio/webm") || path.endsWith(".weba") -> "weba"
            path.endsWith(".mka") -> "mka"
            path.endsWith(".mkv") -> "mkv"
            path.endsWith(".webm") -> "webm"
            path.endsWith(".mov") -> "mov"
            path.endsWith(".avi") -> "avi"
            path.endsWith(".ts") && !isM3u8 -> "ts"
            isM3u8 || isMpd || path.endsWith(".m3u8") || path.endsWith(".mpd") -> "mp4"
            else -> "mp4"
        }
    }
}
