package com.mlbd.tv.data

/** Parsed poster card from catalog / rail / search grids. */
data class MediaCard(
    val href: String,          // RELATIVE detail path (/movie/x) for site links —
                               // resolved against the active mirror at request time
                               // so cached lists survive domain rotation
    val title: String,
    val poster: String?,       // absolute poster URL, null-safe everywhere
    val quality: String?,      // e.g. WEB-DL / 4K / HEVC
    val language: String?,     // e.g. Bangla / Dual Audio
    val type: String?,         // Movie / Series / Drama / Anime
    val rating: String?,       // e.g. 7.3
    val epInfo: String?,       // e.g. S04 | Ep 1-11 Added
    val views: String?,        // e.g. 7.31K
    val uploadTime: String?    // e.g. 1 hour ago
)

/**
 * Exact pagination state parsed from a catalog page's pagination bar.
 * [totalPages] is the highest page number found across ALL pagination links
 * (windowed navs render the last page after the "..." separator, so this is
 * the true total); [availablePages]/[pageHrefs] drive the numbered pills and
 * the direct page-jump dialog.
 */
data class PageInfo(
    val currentPage: Int,
    val totalPages: Int,
    val availablePages: List<Int>,
    val pageHrefs: Map<Int, String> = emptyMap(),  // page number -> relative href
    val nextHref: String? = null                   // explicit Next anchor when present
)

/** Catalog page response: the cards of ONE page + its exact pagination state. */
data class CatalogPage(val cards: List<MediaCard>, val pageInfo: PageInfo)

/** Home-page horizontal rail (e.g. "NEW & POPULAR"). */
data class Rail(val title: String, val showAllHref: String?, val cards: List<MediaCard>)

/** Category pill for the top navigation row. */
data class Category(val label: String, val href: String)

/** One playable stream option (episode or movie) extracted from the player page. */
data class StreamOption(
    val label: String,   // "Movie", "Ep 1", "Master (auto quality)"…
    val hlsUrl: String?, // HLS master playlist (Media3 plays natively)
    val mp4Url: String?, // progressive MP4 fallback
    val downloadUrl: String? = null  // decoded download-source URL needing hop
                                     // resolution before playback (v1.1.15)
)

/** Result of parsing a detail page. */
data class DetailInfo(
    val url: String,
    val title: String,
    val poster: String?,
    val description: String?,
    val meta: List<String>,
    val streams: List<StreamOption>,
    val iframeUrl: String?,   // if set and streams empty, embed fallback needed
    val note: String?         // user-facing note (e.g. "not ready yet")
)

/** Resolved server state shown in the Server/Domain dialog. */
data class ServerState(
    val activeBase: String,
    val mainUrl: String?,
    val proxyUrl: String?,
    val source: String       // "hub", "apex-dynamic", "mirror", "cache", "manual"
)
