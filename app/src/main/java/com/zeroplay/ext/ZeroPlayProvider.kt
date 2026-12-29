package com.zeroplay.ext

/** Media type used across the ZeroPlay extension API. */
enum class ZeroPlayMediaType { MOVIE, SERIES, UNKNOWN }

/** A searchable/browsable catalog row shown on the Home screen. */
data class ZeroPlayCatalog(
    val id: String,
    val name: String,
    val type: ZeroPlayMediaType,
    /** Optional literal type string (e.g. "tv", "anime") passed through for
     *  providers that need their own type segment. */
    val rawType: String = "",
)

/** A title in a list (search results, catalogs, home rows). */
data class ZeroPlayMedia(
    val id: String,
    val title: String,
    val type: ZeroPlayMediaType,
    val posterUrl: String? = null,
    val year: Int? = null,
    val overview: String? = null,
    val genres: List<String> = emptyList(),
    val backdropUrl: String? = null,
    val rawType: String = "",
)

data class ZeroPlayEpisode(
    val number: Int,
    val id: String,
    val name: String? = null,
    val image: String? = null,
    val season: Int = 1,
)

data class ZeroPlaySubtitle(val lang: String, val url: String)

data class ZeroPlayStream(
    val name: String,
    val url: String = "",
    val headers: Map<String, String> = emptyMap(),
    val subtitles: List<ZeroPlaySubtitle> = emptyList(),
    val isM3u8: Boolean = false,
    val isMpd: Boolean = false,
    val isTorrent: Boolean = false,
    val infoHash: String? = null,
    val fileIdx: Int? = null,
    val trackers: List<String> = emptyList(),
    val ytId: String? = null,
    val externalUrl: Boolean = false,
)

interface ZeroPlayProvider {
    /** Stable unique slug, e.g. "yts". */
    val id: String
    val name: String
    val mainUrl: String
    val description: String get() = ""
    val version: Int get() = 1
    val iconUrl: String? get() = null
    /** Which media types this provider serves. */
    val tvTypes: Set<ZeroPlayMediaType>
        get() = setOf(ZeroPlayMediaType.MOVIE, ZeroPlayMediaType.SERIES)

    fun catalogs(): List<ZeroPlayCatalog> = emptyList()
    suspend fun getCatalog(catalog: ZeroPlayCatalog, page: Int): List<ZeroPlayMedia> = emptyList()
    suspend fun search(query: String, page: Int): List<ZeroPlayMedia> = emptyList()
    suspend fun getMeta(media: ZeroPlayMedia): ZeroPlayMedia = media
    suspend fun getEpisodes(media: ZeroPlayMedia): List<ZeroPlayEpisode>? = null
    suspend fun getStreams(media: ZeroPlayMedia, episode: ZeroPlayEpisode?): List<ZeroPlayStream>
}
