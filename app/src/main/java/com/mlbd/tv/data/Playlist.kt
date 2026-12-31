package com.mlbd.tv.data

import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Ordered multi-episode playlist extracted from the embedded /p/<token>
 * player page (window.__PD2), plus the JSON wire format used to hand the
 * COMPLETE episode list from DetailActivity to PlayerActivity, so users can
 * switch episodes (EP 1 … EP 118+ / NEW) inside the player without ever
 * leaving it.
 *
 * Parsing is defensive by design: every field on an episode is optional on
 * the wire (the site always emits label/master/mp4/season; richer pages add
 * quality variants like 720p/1080p, audio-language tags like "Bangla
 * Dubbed" and subtitle tracks). Anything missing degrades gracefully
 * instead of throwing: qualities fall back to Auto, the audio tag to null,
 * subtitles to an empty list.
 */

/** One playable variant of an episode (adaptive HLS, quality-specific or dubbed alternate). */
data class EpisodeVariant(
    val hlsUrl: String?,   // HLS master / variant playlist (Media3 plays natively)
    val mp4Url: String?,   // progressive MP4 fallback
    val quality: String?,  // "Auto", "720p", "1080p"…
    val audio: String?     // "Bangla Dubbed", "Hindi", "Original"…
)

/** Subtitle / caption track attached to an episode. */
data class SubtitleTrack(val url: String, val label: String, val language: String?)

/** One episode of a series playlist (or the single "episode" of a movie). */
data class EpisodeInfo(
    val label: String,
    val number: Int,
    val season: Int,
    val title: String?,
    val variants: List<EpisodeVariant>,
    val subtitles: List<SubtitleTrack>
) {
    val hlsUrl: String? get() = variants.firstOrNull { it.hlsUrl != null }?.hlsUrl
    val mp4Url: String? get() = variants.firstOrNull { it.mp4Url != null }?.mp4Url
    val audioTag: String? get() = variants.mapNotNull { it.audio }.firstOrNull { it.isNotBlank() }
    val qualityTags: List<String>
        get() = variants.mapNotNull { v -> v.quality?.takeIf { it.isNotBlank() } }.distinct()
    val playable: Boolean get() = variants.any { it.hlsUrl != null || it.mp4Url != null }

    fun displayLabel(): String =
        if (label.isNotBlank()) label else if (number > 0) "EP $number" else "EP 1"
}

/** Full episode list of one title + the page-level auto HLS master (when present). */
data class PlaylistData(
    val episodes: List<EpisodeInfo>,
    val masterUrl: String? = null
) {
    /** Detail-screen stream rows: master entry first, then one row per episode. */
    fun toStreamOptions(): List<StreamOption> {
        val out = ArrayList<StreamOption>()
        masterUrl?.let { out.add(StreamOption("Auto Quality (HLS)", it, null)) }
        episodes.forEach { ep -> out.add(StreamOption(ep.displayLabel(), ep.hlsUrl, ep.mp4Url)) }
        return out
    }
}

object Playlist {

    private val PD2_REGEX =
        Regex("""window\.__PD2\s*=\s*(\{.*?\})\s*;</script>""", RegexOption.DOT_MATCHES_ALL)
    private val EP_NUM_REGEX = Regex("""(\d{1,4})""")
    private val QUALITY_KEY_REGEX = Regex("""(\d{3,4})\s*p?""", RegexOption.IGNORE_CASE)
    private val AUDIO_KEYS = listOf("audio", "audioLang", "audio_lang", "language", "lang", "dub")
    private val SUB_KEY_CANDIDATES = listOf("subs", "subtitles", "tracks", "captions", "cc")

    // ---- parsing -----------------------------------------------------------

    /**
     * Parse window.__PD2 out of a /p/<token> page. Never throws: malformed
     * or missing JSON yields an empty playlist (the caller falls back to
     * Scraper.parseStreams / direct-URL scanning).
     */
    fun parse(playerPageHtml: String): PlaylistData {
        if (playerPageHtml.contains("Just a moment")) return PlaylistData(emptyList())
        val m = PD2_REGEX.find(playerPageHtml) ?: return PlaylistData(emptyList())
        val json = try {
            JSONObject(m.groupValues[1])
        } catch (_: Exception) {
            return PlaylistData(emptyList())
        }
        return fromPd2(json)
    }

    /** Fetch the player page through the current mirror and parse it (bounded). */
    suspend fun fetch(
        detailUrl: String,
        playerPageUrl: String,
        referer: String,
        timeoutMs: Long = NetGuard.LOADING_TIMEOUT_MS
    ): PlaylistData = withTimeoutOrNull(timeoutMs) {
        val pageUrl = Net.absolutizeActive(playerPageUrl)
        val html = Net.getHtmlSmart(pageUrl, referer = referer)
            ?: return@withTimeoutOrNull PlaylistData(emptyList())
        parse(html)
    } ?: PlaylistData(emptyList())

    /** __PD2 JSON → PlaylistData (tolerant of every missing optional field). */
    fun fromPd2(json: JSONObject): PlaylistData {
        val master = json.optString("master").takeIf { it.startsWith("http") }

        val notReady = json.optInt("notready", 0)
        val epsArr = json.optJSONArray("episodes")
        if (notReady != 0 && (epsArr == null || epsArr.length() == 0)) {
            return PlaylistData(emptyList(), master)
        }

        val eps = ArrayList<EpisodeInfo>()
        if (epsArr != null) {
            for (i in 0 until epsArr.length()) {
                val e = epsArr.optJSONObject(i) ?: continue
                val ep = episodeFromJson(e, fallbackNumber = i + 1)
                if (ep.playable) eps.add(ep)
            }
        }
        return PlaylistData(eps, master)
    }

    /** One __PD2 episode object → EpisodeInfo, harvesting every optional extra. */
    private fun episodeFromJson(e: JSONObject, fallbackNumber: Int): EpisodeInfo {
        val rawLabel = e.optString("label").takeIf { it.isNotBlank() }
        val number = e.optInt("number", episodeNumberOf(rawLabel) ?: fallbackNumber)
        val season = e.optInt("season", 1)

        // Primary pair (site schema): master = HLS, mp4 = direct.
        val hls = e.optString("master").takeIf { it.startsWith("http") }
        val mp4 = e.optString("mp4").takeIf { it.startsWith("http") }
        val audio = AUDIO_KEYS.firstNotNullOfOrNull { k ->
            e.optString(k).takeIf { it.isNotBlank() && !it.startsWith("http") }
        }

        val variants = ArrayList<EpisodeVariant>()
        if (hls != null || mp4 != null) {
            variants.add(EpisodeVariant(hls, mp4, "Auto", audio))
        }

        // Quality variants: any OTHER http key carrying a numbered quality
        // (e.g. mp4_1080 / hls720 / url_720p) becomes its own variant, so
        // the Quality pill can flip 720p ↔ 1080p without leaving the player.
        for (k in e.keys()) {
            val v = e.optString(k)
            if (!v.startsWith("http")) continue
            if (k == "master" || k == "mp4" || k in AUDIO_KEYS) continue
            val q = QUALITY_KEY_REGEX.find(k)?.groupValues?.get(1)?.let { "${it}p" }
                ?: (if (v.contains(".m3u8")) "Auto" else null)
            val isHls = v.contains(".m3u8")
            if (!isHls && !v.contains(".mp4") && !v.contains(".mkv")) continue
            if (variants.any { it.hlsUrl == v || it.mp4Url == v }) continue
            variants.add(EpisodeVariant(if (isHls) v else null, if (!isHls) v else null, q, audio))
        }

        return EpisodeInfo(
            label = rawLabel ?: "EP $number",
            number = number,
            season = season,
            title = e.optString("title").takeIf { it.isNotBlank() },
            variants = variants,
            subtitles = parseSubtitles(e)
        )
    }

    /** Defensive subtitle extraction: subs/subtitles/tracks/captions/cc. */
    private fun parseSubtitles(e: JSONObject): List<SubtitleTrack> {
        val out = ArrayList<SubtitleTrack>()
        for (key in SUB_KEY_CANDIDATES) {
            val arr = e.optJSONArray(key) ?: continue
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i)
                if (o != null) {
                    val url = listOf("url", "file", "src", "link")
                        .firstNotNullOfOrNull { o.optString(it).takeIf { s -> s.startsWith("http") } } ?: ""
                    if (url.isBlank()) continue
                    val label = listOf("label", "title", "name")
                        .firstNotNullOfOrNull { o.optString(it).takeIf { s -> s.isNotBlank() } } ?: "Subtitles"
                    val lang = listOf("lang", "language")
                        .firstNotNullOfOrNull { o.optString(it).takeIf { s -> s.isNotBlank() } }
                    out.add(SubtitleTrack(url, label, lang))
                } else {
                    val s = arr.optString(i)
                    if (s.startsWith("http")) out.add(SubtitleTrack(s, "Subtitles ${out.size + 1}", null))
                }
            }
        }
        return out.distinctBy { it.url }
    }

    // ---- fallback builders ---------------------------------------------------

    /** Single-episode playlist (movies, or any missing-playlist fallback). */
    fun single(label: String?, hls: String?, mp4: String?, audio: String? = null): PlaylistData {
        val variants = ArrayList<EpisodeVariant>()
        if (hls != null || mp4 != null) variants.add(EpisodeVariant(hls, mp4, "Auto", audio))
        return PlaylistData(listOf(EpisodeInfo(label ?: "Play", 1, 1, null, variants, emptyList())))
    }

    /** Legacy 1:1 mapping of detail-screen StreamOptions onto playlist episodes. */
    fun fromStreams(streams: List<StreamOption>): PlaylistData {
        val eps = streams.mapIndexed { i, s ->
            EpisodeInfo(
                s.label.ifBlank { "EP ${i + 1}" },
                episodeNumberOf(s.label) ?: (i + 1),
                1,
                null,
                listOf(EpisodeVariant(s.hlsUrl, s.mp4Url, if (s.hlsUrl != null) "Auto" else "Direct", null)),
                emptyList()
            )
        }
        return PlaylistData(eps)
    }

    // ---- index mapping -------------------------------------------------------

    /**
     * Map a clicked detail-screen stream row onto (playlist episode index,
     * preferPageMaster). Row 0 is the page master HLS (when present); every
     * following row is exactly one playlist episode in order.
     */
    fun activeIndexFor(chosenStreamIdx: Int, pl: PlaylistData): Pair<Int, Boolean> {
        if (pl.episodes.isEmpty()) return 0 to false
        return if (pl.masterUrl != null) {
            if (chosenStreamIdx <= 0) 0 to true
            else (chosenStreamIdx - 1).coerceIn(0, pl.episodes.size - 1) to false
        } else {
            chosenStreamIdx.coerceIn(0, pl.episodes.size - 1) to false
        }
    }

    /** Next-episode index for auto-play (−1 when there is none). */
    fun nextIndex(count: Int, current: Int): Int = if (current + 1 < count) current + 1 else -1

    // ---- wire format ---------------------------------------------------------

    /**
     * JSON handed to PlayerActivity:
     * {"activeIndex":2,"master":"…","episodes":[{"label":"EP 45","number":45,
     *  "season":1,"title":null,"variants":[{"hls":"…","mp4":"…",
     *  "quality":"Auto","audio":"Bangla Dubbed"}],
     *  "subs":[{"url":"…","label":"English","lang":"en"}]}]}
     */
    fun toJson(pl: PlaylistData, activeIndex: Int): String {
        val root = JSONObject()
        root.put("activeIndex", activeIndex)
        pl.masterUrl?.let { root.put("master", it) }
        val arr = JSONArray()
        for (ep in pl.episodes) {
            val o = JSONObject()
            o.put("label", ep.label)
            o.put("number", ep.number)
            o.put("season", ep.season)
            ep.title?.let { o.put("title", it) }
            val vs = JSONArray()
            for (v in ep.variants) {
                val vo = JSONObject()
                v.hlsUrl?.let { vo.put("hls", it) }
                v.mp4Url?.let { vo.put("mp4", it) }
                v.quality?.let { vo.put("quality", it) }
                v.audio?.let { vo.put("audio", it) }
                vs.put(vo)
            }
            o.put("variants", vs)
            if (ep.subtitles.isNotEmpty()) {
                val ss = JSONArray()
                for (s in ep.subtitles) {
                    val so = JSONObject()
                    so.put("url", s.url)
                    so.put("label", s.label)
                    s.language?.let { so.put("lang", it) }
                    ss.put(so)
                }
                o.put("subs", ss)
            }
            arr.put(o)
        }
        root.put("episodes", arr)
        return root.toString()
    }

    /** Tolerant reverse of [toJson]; returns (PlaylistData, activeIndex). */
    fun fromJson(json: String?): Pair<PlaylistData, Int> {
        if (json.isNullOrBlank()) return PlaylistData(emptyList()) to 0
        return try {
            val root = JSONObject(json)
            val arr = root.optJSONArray("episodes") ?: return PlaylistData(emptyList()) to 0
            val eps = ArrayList<EpisodeInfo>()
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                val vs = ArrayList<EpisodeVariant>()
                val vArr = e.optJSONArray("variants")
                if (vArr != null) {
                    for (j in 0 until vArr.length()) {
                        val v = vArr.optJSONObject(j) ?: continue
                        val h = v.optString("hls").takeIf { it.startsWith("http") }
                        val m = v.optString("mp4").takeIf { it.startsWith("http") }
                        if (h == null && m == null) continue
                        vs.add(EpisodeVariant(h, m,
                            v.optString("quality").takeIf { it.isNotBlank() },
                            v.optString("audio").takeIf { it.isNotBlank() }))
                    }
                }
                if (vs.isEmpty()) continue
                val subs = ArrayList<SubtitleTrack>()
                val sArr = e.optJSONArray("subs")
                if (sArr != null) {
                    for (j in 0 until sArr.length()) {
                        val s = sArr.optJSONObject(j) ?: continue
                        val u = s.optString("url")
                        if (!u.startsWith("http")) continue
                        subs.add(SubtitleTrack(u, s.optString("label").takeIf { it.isNotBlank() } ?: "Subtitles",
                            s.optString("lang").takeIf { it.isNotBlank() }))
                    }
                }
                eps.add(EpisodeInfo(
                    e.optString("label").takeIf { it.isNotBlank() } ?: "EP ${i + 1}",
                    e.optInt("number", i + 1),
                    e.optInt("season", 1),
                    e.optString("title").takeIf { it.isNotBlank() },
                    vs, subs))
            }
            val master = root.optString("master").takeIf { it.startsWith("http") }
            PlaylistData(eps, master) to root.optInt("activeIndex", 0)
        } catch (_: Exception) {
            PlaylistData(emptyList()) to 0
        }
    }

    // ---- label helpers -------------------------------------------------------

    /** "Ep 45" → "EP 45"; "EP 1-2" / "NEW" pass through (display-first). */
    fun normalizeLabel(raw: String?): String {
        val t = raw?.trim().orEmpty()
        if (t.isBlank()) return "EP 1"
        return t.replace(Regex("""^ep\b""", RegexOption.IGNORE_CASE), "EP")
    }

    /** First episode number found in a label ("EP 1-2" → 1, "NEW" → null). */
    fun episodeNumberOf(raw: String?): Int? =
        raw?.let { EP_NUM_REGEX.find(it)?.groupValues?.get(1)?.toIntOrNull() }
}
