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

/**
 * One playable stream option (episode or movie) extracted from the player
 * page or the unified episode list (v1.2.0).
 *
 * SOURCE KINDS (a row has exactly one):
 *  - online  : hlsUrl and/or mp4Url from window.__PD2 (HLS + progressive MP4)
 *  - dl      : only downloadUrl set — a decoded (LCG `data-dl`) gateway link
 *              that must be hop-resolved to a direct video before playback
 */
data class StreamOption(
    val label: String,   // "Movie", "Ep 1", "Auto Quality (HLS)"…
    val hlsUrl: String?, // HLS master playlist (Media3 plays natively)
    val mp4Url: String?, // progressive MP4 fallback
    val downloadUrl: String? = null,  // decoded download-source URL needing hop
                                      // resolution before playback (v1.1.15)
    val episode: Int? = null,         // episode number (series), null for movies
    val dlResolutions: List<String> = emptyList(), // resolutions of the episode's
                                                   // decoded download buttons —
                                                   // the DL fallback of an ONLINE
                                                   // episode (e.g. ["720P","1080P"])
    val isDlSource: Boolean = false   // true = download-source-only row ("DL STREAM")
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

/**
 * Intent handoff codec for the UNIFIED episode list (v1.2.0): DetailActivity
 * hands PlayerActivity the full ordered episode list (mixed online / DL
 * sources) as a compact JSON extra so Next/Prev auto-continue and the episode
 * drawer can switch sources WITHOUT ever leaving the player.
 */
object EpisodeListJson {

    fun encode(streams: List<StreamOption>): String {
        val arr = org.json.JSONArray()
        for (s in streams) {
            val o = org.json.JSONObject()
            o.put("l", s.label)
            s.hlsUrl?.let { o.put("h", it) }
            s.mp4Url?.let { o.put("m", it) }
            s.downloadUrl?.let { o.put("d", it) }
            s.episode?.let { o.put("e", it) }
            if (s.dlResolutions.isNotEmpty()) o.put("r", s.dlResolutions.joinToString(","))
            if (s.isDlSource) o.put("x", true)
            arr.put(o)
        }
        return arr.toString()
    }

    fun decode(json: String?): List<StreamOption> {
        if (json.isNullOrBlank()) return emptyList()
        val out = ArrayList<StreamOption>()
        return try {
            val arr = org.json.JSONArray(json)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val label = o.optString("l")
                if (label.isBlank()) continue
                val hls = o.optString("h").takeIf { it.startsWith("http") }
                val mp4 = o.optString("m").takeIf { it.startsWith("http") }
                val dl = o.optString("d").takeIf { it.isNotBlank() }
                if (hls == null && mp4 == null && dl == null) continue
                out.add(StreamOption(
                    label, hls, mp4, dl,
                    if (o.has("e")) o.optInt("e").takeIf { it > 0 } else null,
                    o.optString("r").split(',').filter { it.isNotBlank() },
                    o.optBoolean("x", false)
                ))
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }
}
