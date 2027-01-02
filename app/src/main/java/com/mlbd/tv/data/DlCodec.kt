package com.mlbd.tv.data

import android.util.Base64
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * MovieLinkBD download-link cipher + parser (v1.1.15 Direct Download-Link
 * Stream Fallback).
 *
 * The site hides every download URL behind three attributes on its anchor
 * tags (Episode cards, Season ZIP cards and movie .dlm-box buttons):
 *
 *     <a data-dl="<base64 cipher>" data-ds="<hex seed>" data-dr="<rounds>">
 *
 * The page's own decoder (`function dec(b,s,r)`) is an LCG stream cipher:
 *
 *     x = parseInt(data-ds, 16) >>> 0            // unsigned 32-bit seed
 *     repeat data-dr times: x = (x*1103515245 + 12345) >>> 0   // warmup
 *     raw = atob(data-dl)                        // binary string
 *     for each byte:  x = (x*1103515245 + 12345) >>> 0        // advance FIRST
 *                     out += byte XOR ((x >>> 16) & 255)
 *
 * [decode] is a byte-exact Kotlin port (Math.imul == UInt wrap multiply).
 */
object DlCodec {

    private const val LCG_A = 1103515245u
    private const val LCG_C = 12345u

    /** JS parseInt(_, 16) >>> 0: parse hex, wrap to unsigned 32-bit. */
    private fun parseSeed(hex: String): UInt? =
        hex.trim().toULongOrNull(16)?.let { (it and 0xFFFFFFFFuL).toUInt() }
            ?: hex.trim().takeIf { it.isNotEmpty() }?.let {
                try { Integer.parseUnsignedInt(it, 16).toUInt() } catch (_: Exception) { null }
            }

    /** Site-internal relative path (`/file/<token>`, `/go/<token>`, `/continue/<id>`). */
    private val RELATIVE_PATH_RE = Regex("""^/[A-Za-z0-9_~.:/-]{4,600}$""")

    /**
     * Decode `data-dl` with the `data-ds` seed after `data-dr` warmup rounds.
     * Returns the plaintext URL, or null on any malformed input (never throws).
     *
     * v1.2.0: the live site now encrypts RELATIVE paths (`/file/<token>`)
     * just as often as absolute URLs — both are accepted. A relative result
     * is absolutized against the active mirror at resolve time
     * (Net.absolutizeActive), never handed to ExoPlayer directly.
     */
    fun decode(dataDl: String?, dataDs: String?, dataDr: Int): String? {
        if (dataDl.isNullOrBlank()) return null
        val seed = parseSeed(dataDs ?: "") ?: return null
        val cipher = try {
            Base64.decode(dataDl, Base64.DEFAULT)
        } catch (_: Exception) {
            return null
        }
        if (cipher.isEmpty()) return null
        var x = seed
        repeat(dataDr.coerceIn(0, 100_000)) { x = x * LCG_A + LCG_C }
        val out = ByteArray(cipher.size)
        for (i in cipher.indices) {
            x = x * LCG_A + LCG_C                 // advance once per byte, BEFORE the XOR
            out[i] = (((cipher[i].toInt() and 0xFF) xor ((x shr 16) and 255u).toInt()) and 0xFF).toByte()
        }
        val s = String(out)
        return s.takeIf {
            it.startsWith("http://") || it.startsWith("https://") ||
                RELATIVE_PATH_RE.matches(it)
        }
    }

    /** Decode every attribute triple of an anchor; null when not a real link. */
    fun decodeAnchor(a: Element): String? =
        decode(a.attr("data-dl"), a.attr("data-ds"),
            a.attr("data-dr").trim().toIntOrNull() ?: 0)

    // ---- resolution / size / episode metadata ------------------------------

    private val RES_RE = Regex("""(4k|2160p|1080p|720p|480p|360p)""", RegexOption.IGNORE_CASE)
    private val SIZE_RE = Regex("""(\d+(?:\.\d+)?)\s*(GB|MB)""", RegexOption.IGNORE_CASE)
    private val EP_TITLE_RE = Regex("""ep(isode)?\.?\s*(\d{1,4})""", RegexOption.IGNORE_CASE)

    fun resolutionOf(text: String): String? =
        RES_RE.find(text)?.value?.uppercase()?.let { if (it == "2160P") "4K" else it }

    fun sizeOf(text: String): String? {
        val m = SIZE_RE.find(text) ?: return null
        val v = m.groupValues[1].toDoubleOrNull() ?: return null
        val unit = m.groupValues[2].uppercase()
        return when {
            unit == "MB" && v >= 1000 -> "%.1f GB".format(v / 1000)
            v % 1.0 == 0.0 -> "%d %s".format(v.toInt(), unit)
            else -> "%.1f %s".format(v, unit)
        }
    }

    fun episodeNumberOf(text: String): Int? = EP_TITLE_RE.find(text)?.groupValues?.get(2)?.toIntOrNull()

    /** ZIP / RAR season archives are bulk downloads, never a playable stream. */
    fun isArchiveUrl(url: String): Boolean = Regex("""\.(zip|rar|7z)([?#].*)?$""", RegexOption.IGNORE_CASE)
        .containsMatchIn(url)

    // ---- page parsing -------------------------------------------------------

    /**
     * Extract every downloadable link of a detail page:
     *  - `#mlbdEpisodeDownloads .ep-card`  (episode-wise grid, per-card title,
     *    data-episode-number, 720p/1080p buttons with sizes)
     *  - `#mlbdSeasonZipDownloads`         (season ZIP bundles — kept out of
     *    the playable list but surfaced in [all] for completeness)
     *  - `.dlm-box a[data-dl]` + any bare `a[data-dl]` (movie pages)
     *
     * Returns playable links (archives dropped, ad-marker URLs dropped),
     * de-duplicated by (episode, resolution).
     */
    fun parseDownloadLinks(html: String): List<DownloadLink> = parseDownloadLinks(Jsoup.parse(html))

    fun parseDownloadLinks(doc: Document): List<DownloadLink> {
        val out = ArrayList<DownloadLink>()
        val seen = HashSet<String>()

        fun add(a: Element, cardText: String, epFromCard: Int?, container: String) {
            val url = decodeAnchor(a) ?: return
            if (isArchiveUrl(url)) return
            if (Scraper.isAdLink(url) && !url.contains("/continue/")) return   // /continue/ hops are FOLLOWED later
            val text = a.text().trim()
            val ep = epFromCard ?: episodeNumberOf(cardText) ?: episodeNumberOf(text)
            // v1.2.0 FIX: the BUTTON's own label wins ("Download [1080p x264 •
            // 1.0 GB]"); the card text is only a fallback. The old
            // resolutionOf("$cardText $text") mislabeled every 1080p button
            // that followed a 720p sibling on the same card, because the card
            // text matches 720p FIRST.
            val res = resolutionOf(text) ?: resolutionOf(cardText) ?: "Download"
            val size = sizeOf(text) ?: sizeOf(cardText)
            val label = buildString {
                if (ep != null) append("Ep $ep") else append(if (container == "zip") "Season Pack" else "Download")
                append(" · $res")
                size?.let { append(" ($it)") }
                append(" [DL]")
            }
            if (seen.add("$ep|$res|$url")) out.add(DownloadLink(label, ep, res, size, url))
        }

        // 1. Episode cards (series pages)
        for (card in doc.select("#mlbdEpisodeDownloads .ep-card, .ep-card")) {
            val ep = card.attr("data-episode-number").trim().toIntOrNull()
                ?: episodeNumberOf(card.attr("data-ep"))
                ?: episodeNumberOf(card.selectFirst(".mlbd-episode-title, h5")?.text() ?: "")
            val cardText = card.text()
            for (a in card.select("a[data-dl]")) add(a, cardText, ep, "ep")
        }

        // 2. Movie / single-item boxes + any other anchor (movie pages)
        for (box in doc.select(".dlm-box")) {
            val boxText = box.text()
            for (a in box.select("a[data-dl], a[href]")) {
                if (a.hasAttr("data-dl")) add(a, boxText, null, "dlm")
                // Plain hrefs are usually ad hops — only direct video files qualify.
                else {
                    val href = a.attr("href")
                    if (isDirectVideoUrl(href) && !Scraper.isAdLink(href)) {
                        val res = resolutionOf(boxText) ?: "Direct"
                        if (seen.add("null|$res|$href")) out.add(
                            DownloadLink("Download · $res [DL]", null, res, sizeOf(boxText), href))
                    }
                }
            }
        }

        // 3. Bare data-dl anchors not covered above (season zip grids etc.)
        for (a in doc.select("a[data-dl]")) {
            if (a.closest("#mlbdEpisodeDownloads, .ep-card, .dlm-box") != null) continue
            add(a, a.ownerDocument()?.selectFirst("#mlbdSeasonZipDownloads")?.text()
                ?: a.text(), null, "zip")
        }
        if (out.size > 400) out.subList(400, out.size).clear()  // bounded for 1GB devices
        return out
    }

    /**
     * Season ZIP grid (`#mlbdSeasonZipDownloads .mlbd-zip-card`): COMBINED
     * bundles that cover whole episode ranges the per-episode grid misses
     * (live page: "Episode 1-2", "Episode 32-33", "Episode 68-69"). Every
     * episode inside the range becomes one DownloadLink so the unified list
     * can offer those otherwise-missing episodes ("DL STREAM · combined ZIP").
     * Ranges are bounded; malformed titles are skipped. Never throws.
     */
    fun parseZipCards(html: String): List<DownloadLink> {
        val out = ArrayList<DownloadLink>()
        return try {
            val doc = Jsoup.parse(html)
            for (card in doc.select("#mlbdSeasonZipDownloads .mlbd-zip-card, .mlbd-zip-card")) {
                val title = card.selectFirst(".mlbd-episode-title, h5")?.text() ?: continue
                val m = RANGE_TITLE_RE.find(title) ?: continue
                val start = m.groupValues[1].toIntOrNull() ?: continue
                val end = (m.groupValues[2].toIntOrNull() ?: start).coerceAtMost(start + 300)
                val cardText = card.text()
                for (a in card.select("a[data-dl]")) {
                    val url = decodeAnchor(a) ?: continue
                    val res = resolutionOf(cardText) ?: "720p"
                    val size = sizeOf(cardText)
                    for (ep in start..end) {
                        out.add(DownloadLink(
                            "Ep $ep · $res" + (size?.let { " ($it)" } ?: "") +
                                " (combined ZIP $start-$end) [DL]",
                            ep, res, size, url))
                    }
                }
            }
            if (out.size > 400) out.subList(400, out.size).clear()
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Combined-bundle titles: "Episode 68-69", "Episodes 1-2", "Episode 1 to 2". */
    private val RANGE_TITLE_RE =
        Regex("""episode[s]?\s*(\d{1,4})\s*(?:-|–|—|to|\s)\s*(\d{1,4})""", RegexOption.IGNORE_CASE)

    // ---- pure hop / media-URL helpers (unit-tested) --------------------------

    /** True when [url] itself is a playable media file / known direct CDN. */
    fun isDirectVideoUrl(url: String): Boolean {
        if (!url.startsWith("http")) return false
        val u = url.lowercase()
        if (Regex("""\.(m3u8|mp4|mkv|webm)(\?|#|$)""").containsMatchIn(u)) return true
        // workers.dev proxies, Google Drive direct endpoints and the site CDN
        return u.contains("workers.dev") || u.contains("drive.google.com/uc?") ||
            u.contains("fastcloud") || u.contains(".movielinkapp.com/")
    }

    /** `drive.google.com/file/d/<id>/view` → direct `uc?export=download` URL. */
    fun driveDirectUrl(url: String): String? {
        val m = Regex("""drive\.google\.com/file/d/([A-Za-z0-9_-]+)""").find(url) ?: return null
        return "https://drive.google.com/uc?export=download&id=${m.groupValues[1]}"
    }

    /**
     * The site's online-streaming disabled / restoring notices (Bengali).
     * v1.2.0: the /p/<token> player page now answers with a NEW variant —
     * "এই মুহূর্তে অনলাইনে দেখা যাচ্ছে না … স্ট্রিম সার্ভারটি সাময়িকভাবে
     * বন্ধ … Restore হচ্ছে … এখনই ডাউনলোড করে দেখে নিন" — matched here so
     * the unified list falls back to DL STREAM rows immediately instead of
     * waiting for a timeout.
     */
    fun isMaintenanceNotice(html: String): Boolean =
        html.contains("অনলাইন স্ট্রিমিং সাময়িকভাবে বন্ধ") ||
            html.contains("স্ট্রিমিং সাময়িকভাবে বন্ধ") ||
            html.contains("সাময়িকভাবে বন্ধ") ||           // common tail of every variant
            html.contains("অনলাইনে দেখা যাচ্ছে না") ||      // "can't watch online right now"
            html.contains("Restore হচ্ছে")                 // "being restored" banner

    /**
     * Gateway pages hide their real targets in `a[data-g]` anchors: the page
     * script carries a repeating XOR key (`var K="<hex>"`) and decodes each
     * anchor to an internal `/go/<token>` path. Extract [pairs] of (key,
     * targets) here so the hop pipeline can follow the same flow as the
     * browser. Never throws; empty list when the page has no such scheme.
     */
    fun decodeDataGTargets(html: String): List<String> {
        if (!html.contains("data-g")) return emptyList()
        val key = Regex("""var\s+K\s*=\s*"([0-9a-fA-F]{12,64})"""").find(html)?.groupValues?.get(1)
            ?: return emptyList()
        val targets = ArrayList<String>()
        return try {
            for (m in Regex("""data-g="([A-Za-z0-9_+/-=]+)"""").findAll(html)) {
                val plain = try {
                    val b = m.groupValues[1].replace('-', '+').replace('_', '/')
                    val padded = b + "====".slice(0 until (4 - b.length % 4) % 4)
                    val bytes = Base64.decode(padded, Base64.DEFAULT)
                    val kb = key.toByteArray()
                    String(ByteArray(bytes.size) { i ->
                        (bytes[i].toInt() xor kb[i % kb.size].toInt()).toByte()
                    })
                } catch (_: Exception) { null }
                if (plain != null && (plain.startsWith("/") || plain.startsWith("http"))) {
                    targets.add(plain)
                }
            }
            targets
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Pick the best playable stream from a resolved download-target page:
     * a direct video URL beats any scanned media URL. Never throws.
     *
     * v1.2.1: the page body is first mined by the DEEP gateway extractor
     * (`<video>/<source>` elements, direct-host anchors, script `file:` /
     * `downloadUrl` variables, `atob` Base64 URLs) before the plain
     * extension-regex fallback — intermediate download pages frequently
     * embed the real file link without a media extension on the anchor.
     */
    fun pickStream(url: String, html: String?): String? {
        driveDirectUrl(url)?.let { return it }
        if (isDirectVideoUrl(url)) return url
        if (html != null) {
            for (u in Scraper.extractDirectMediaUrls(html)) {
                if (!Scraper.isAdLink(u)) return u
            }
            for (s in Scraper.fallbackStreamsPublic(html)) {
                val u = s.mp4Url ?: s.hlsUrl ?: continue
                if (!Scraper.isAdLink(u)) return u
            }
        }
        return null
    }
}

/** One decoded, playable download-source link from a detail page. */
data class DownloadLink(
    val label: String,       // "Ep 12 · 720p (436 MB) [DL]"
    val episode: Int?,       // null for movies
    val resolution: String?, // 720p / 1080p / 4K
    val size: String?,       // "436 MB" / "1.6 GB"
    val url: String          // DECODED download/gateway URL (may be a hop)
)
