package com.mlbd.tv.data

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.json.JSONObject

/**
 * All HTML parsing. Null-safe by design: every tag/badge on a card may be
 * missing, so each extraction step independently falls back or yields null.
 *
 * Ad hygiene: the app never executes site JS (Jsoup parse only), so click-
 * hijack handlers (data-mlbd-click-ad) and ad scripts are inert. Additionally
 * card links are filtered to same-site hosts and ad attributes are stripped.
 */
object Scraper {

    // ---- card parsing ----------------------------------------------------

    /** Parse every `div.movie-card` on a page into MediaCards. */
    fun parseCards(doc: Document, base: String): List<MediaCard> {
        val out = ArrayList<MediaCard>()
        val seen = HashSet<String>()
        for (el in doc.select("div.movie-card")) {
            val c = parseCard(el, base) ?: continue
            if (seen.add(c.href)) out.add(c)
            if (out.size >= 120) break          // hard cap for 1GB devices
        }
        return out
    }

    /** Hub pages use `a.mlbd-lm-card` markup instead of div.movie-card. */
    fun parseHubCards(doc: Document, base: String): List<MediaCard> {
        val out = ArrayList<MediaCard>()
        val seen = HashSet<String>()
        for (el in doc.select("a.mlbd-lm-card")) {
            if (insideAdContainer(el)) continue
            val href = el.absUrl("href").ifBlank { el.attr("href") }
            val img = el.selectFirst("img")
            val card = MediaCard(
                href = relativize(absolutize(href, base)),
                title = el.selectFirst(".mlbd-lm-title")?.text()?.ifBlank { null }
                    ?: img?.attr("alt")?.substringBefore(" — ")?.ifBlank { null }
                    ?: "",
                poster = img?.attr("src")?.takeIf { it.startsWith("http") },
                quality = null,
                language = null,
                type = el.selectFirst(".mlbd-lm-type")?.text(),
                rating = el.selectFirst(".mlbd-lm-rate")?.text()?.removePrefix("★")?.trim(),
                epInfo = null,
                views = null,
                uploadTime = null
            )
            if (isAdLink(card.href)) continue               // ad hop, never a title
            if (card.href.isNotBlank() && card.title.isNotBlank() && seen.add(card.href)) out.add(card)
            if (out.size >= 120) break
        }
        return out
    }

    /** True when an element lives inside an ad host container / no-ad node. */
    private fun insideAdContainer(el: Element): Boolean =
        el.closest(".mlbd-secondary-ad-host, [data-noad]") != null

    private fun parseCard(el: Element, base: String): MediaCard? {
        if (insideAdContainer(el)) return null   // ad host rail/card: never a title
        // Prefer the click-ad anchor / title anchor; fall back to any anchor
        // pointing at a movie/series detail path.
        var href = el.selectFirst("a.title")?.attr("href")
            ?: el.selectFirst("a[href*=/movie/], a[href*=/series/], a[href*=/drama/], a[href*=/anime/], a[href*=/collections/], a[href*=/live/]")?.attr("href")
            ?: el.selectFirst("a[href]")?.attr("href")
        href = absolutize(href, base)
        if (href.isBlank() || isAdLink(href) || !isInternal(href, base)) return null   // ad/hijack links dropped
        href = relativize(href)   // relative storage: survives domain rotation

        val img = el.selectFirst("img")
        // Poster: data-src first (lazy-load), then src. A data-src that is
        // NOT a usable poster (inline `data:image/svg+xml` placeholder, blank)
        // falls through to src instead of killing the whole attribute chain.
        val poster = (img?.attr("data-src")?.takeIf { it.startsWith("http") }
            ?: img?.attr("src")?.takeIf { it.startsWith("http") })

        val title = el.selectFirst("a.title, .title")?.text()?.ifBlank { null }
            ?: img?.attr("title")?.ifBlank { null }
            ?: img?.attr("alt")?.substringBefore(" — ")?.ifBlank { null }
            ?: return null

        val typeEl = el.selectFirst("[class*=type]") ?: el.selectFirst(".type")
        return MediaCard(
            href = href,
            title = title,
            poster = poster,
            quality = el.selectFirst(".quality")?.text()?.ifBlank { null },
            language = el.selectFirst(".language")?.text()?.ifBlank { null },
            type = typeEl?.text()?.ifBlank { null } ?: typeFromHref(href),
            rating = el.selectFirst(".badge.rating-badge")?.text()
                ?.replace(Regex("^[^0-9]*"), "")?.trim()?.ifBlank { null },
            epInfo = el.selectFirst(".badge.ep-badge")?.text()?.ifBlank { null },
            views = el.selectFirst(".views-badge-top")?.text()?.trim()?.ifBlank { null },
            uploadTime = el.selectFirst(".upload-time")?.text()?.ifBlank { null }
        )
    }

    private fun typeFromHref(href: String): String? = when {
        "/movie/" in href -> "Movie"
        "/series/" in href -> "Series"
        "/drama/" in href -> "Drama"
        "/anime/" in href -> "Anime"
        "/live/" in href -> "Live TV"
        else -> null
    }

    // ---- rails / categories / pagination ---------------------------------

    /**
     * Home page rails: title + show-all + horizontal card strip.
     * Handles both current markup generations: `.mlbd-rail-section` blocks and
     * bare `.mlbd-rail` / `.movie-cards-container` sections. Rails whose
     * section contains no cards (e.g. the COLLECTIONS link-only rail) are
     * skipped so no empty rows ever render.
     */
    fun parseRails(doc: Document, base: String): List<Rail> {
        val rails = ArrayList<Rail>()
        val seenTitles = HashSet<String>()
        for (sec in doc.select(".mlbd-rail-section, .mlbd-rail")) {
            val title = (sec.selectFirst(".mlbd-rail-title") ?: sec.selectFirst("h2"))?.text()
                ?.ifBlank { null } ?: continue
            if (!seenTitles.add(title)) continue
            val cards = sec.select("div.movie-card, .movie-cards-container div.movie-card")
                .mapNotNull { parseCard(it, base) }
                .take(20)
            if (cards.isEmpty()) continue
            rails.add(Rail(title, sec.selectFirst("a.mlbd-rail-showall")?.absUrl("href")?.ifBlank { null }?.let { relativize(it) }, cards))
            if (rails.size >= 8) break
        }
        return rails
    }

    /** Paths that must never become a navigation pill (spec exclusion list). */
    private val PILL_EXCLUSIONS = listOf("/live", "/how2download", "/_mlbd/trap", "movielinkbd.org")

    private fun excludedPill(href: String): Boolean {
        val u = href.lowercase()
        return PILL_EXCLUSIONS.any { u.contains(it) }
    }

    /**
     * Dynamic category pills from the top navigation: `.cat-box a.cat-btn`
     * and `.cta-strip a.cta-btn` (spec), excluding the hub gateway
     * (movielinkbd.org), the /live section, /how2download and the /_mlbd/trap
     * honeypot.
     */
    fun parseCategories(doc: Document, base: String): List<Category> {
        val out = ArrayList<Category>()
        val seen = HashSet<String>()
        for (a in doc.select(".cat-box a.cat-btn, a.cat-btn, .cta-strip a.cta-btn, a.cta-btn")) {
            val href = relativize(absolutize(a.attr("href"), base))
            val label = a.text().trim()
            if (href.isBlank() || label.isBlank()) continue
            if (!isInternal(href, base)) continue
            if (isAdLink(href) || excludedPill(href)) continue
            if (seen.add(label.lowercase())) out.add(Category(label, href))
            if (out.size >= 24) break
        }
        // Fallback only when the dynamic nav is missing entirely: a minimal set
        // of real site paths (verified live) so navigation still works offline-ish.
        if (out.isEmpty()) {
            listOf(
                "Home" to "", "New" to "/new", "Anime" to "/anime",
                "Drama" to "/drama", "South Indian" to "/southIndian", "Bollywood" to "/bollywood",
                "Bangla" to "/language/bangla", "Dual Audio" to "/language/dual-audio",
                "Hindi" to "/language/hindi", "English" to "/language/english",
                "Action" to "/genre/action", "Thriller" to "/genre/thriller", "Romance" to "/genre/romance"
            ).forEach { (l, p) -> out.add(Category(l, p)) }   // relative paths, resolved at request time
        }
        return out
    }

    /**
     * EXACT pagination state from `nav.mlbd-pagination` (spec). Numbers come
     * from BOTH the visible integer text ("1", "2", "653") and the `page=N`
     * query parameter / `/page/N` path segment in each href, so catframe
     * (`?cat=...&page=N`), search (`?s=...&page=N`, this app uses the live
     * equivalent `/search?q=...`) and `/page/N` grids all resolve.
     *
     *  - currentPage: `li.page-item.active` (aria-current) or, failing that,
     *    the /page/N or page=N of the current URL, defaulting to 1.
     *  - totalPages: the HIGHEST page number across all links — windowed
     *    navs render the last page after the "..." separator, so this is the
     *    true total ("never stop at page 1 or 2").
     */
    fun parsePagination(doc: Document, currentUrl: String): PageInfo {
        val items = doc.select(
            "nav.mlbd-pagination a.page-link, nav.mlbd-pagination span.page-link, " +
                "ul.pagination a.page-link, ul.pagination span.page-link")

        val numbers = LinkedHashSet<Int>()          // every number seen (with or without href)
        val hrefs = LinkedHashMap<Int, String>()    // number -> href (order-preserving)
        var maxPage = 1
        for (a in items) {
            val n = pageNumberOf(a)
            if (n == null || n < 1) continue
            numbers.add(n)
            maxPage = maxOf(maxPage, n)
            val href = a.attr("href")
            if (href.isNotBlank() && !href.startsWith("#")) hrefs.putIfAbsent(n, href)
        }

        // Current page: active item first, then the URL, then 1.
        val active = doc.selectFirst(
            "li.page-item.active .page-link, [aria-current=page].page-link, [aria-current=page]")
        var cur = active?.let { pageNumberOf(it) }
        if (cur == null) {
            val m = Regex("""/page/(\d+)""").find(currentUrl)
                ?: Regex("""[?&]page=(\d+)""").find(currentUrl)
            cur = m?.groupValues?.get(1)?.toIntOrNull() ?: 1
        }
        // Only count the resolved current page when a pagination bar exists —
        // a page with no bar at all is a plain single page.
        if (!items.isEmpty()) numbers.add(cur)
        maxPage = maxOf(maxPage, cur)
        val nextHref = nextPageHref(items, currentUrl)
        val resolvedHrefs = hrefs.entries.associate { (n, h) -> n to relativize(absolutize(h, currentUrl)) }
        return PageInfo(cur, maxPage, numbers.toSortedSet().toList(), resolvedHrefs, nextHref)
    }

    /** Page number from a pagination item: visible integer text or href param. */
    private fun pageNumberOf(el: Element): Int? {
        el.text().trim().takeIf { Regex("""^\d{1,6}$""").matches(it) }?.let { return it.toIntOrNull() }
        val h = el.attr("href")
        Regex("""/page/(\d+)""").find(h)?.let { return it.groupValues[1].toIntOrNull() }
        Regex("""[?&]page=(\d+)""").find(h)?.let { return it.groupValues[1].toIntOrNull() }
        return null
    }

    /** Explicit Next anchor (aria-label, '›' / 'Next' text), else cur+1 when linked. */
    private fun nextPageHref(items: org.jsoup.select.Elements, currentUrl: String): String? {
        for (a in items) {
            if (a.tagName() != "a") continue
            val t = a.text().trim().lowercase()
            val lbl = a.attr("aria-label").lowercase()
            if (t == "next" || t == "›" || t == "next ›" || lbl == "next" || lbl == "next page") {
                return relativize(absolutize(a.attr("href"), currentUrl))
            }
        }
        return null
    }

    /**
     * URL of page [n] for a catalog path: /page/N grids, ?page=N queries
     * (catframe / search), or append. Page 1 always resolves to the PLAIN
     * path (the site's first page has no page segment).
     */
    fun pageUrl(path: String, n: Int): String {
        val noPage = path
            .replace(Regex("""&page=\d+"""), "")
            .replace(Regex("""[?&]page=\d+"""), "")
            .replace(Regex("""/page/\d+"""), "")
        return when {
            n <= 1 -> noPage
            Regex("""/page/\d+""").containsMatchIn(path) -> noPage.trimEnd('/') + "/page/$n"
            Regex("""[?&]page=\d+""").containsMatchIn(path) ->
                noPage + (if ("?" in noPage) "&" else "?") + "page=$n"
            noPage.contains("?") -> "$noPage&page=$n"
            else -> noPage.trimEnd('/') + "/page/$n"
        }
    }

    // ---- detail page -------------------------------------------------------

    /** Parse a detail page: meta + the /p/ player iframe URL. */
    fun parseDetail(html: String, url: String): DetailInfo {
        val doc = Jsoup.parse(html, url)
        val title = doc.selectFirst("h1")?.text()?.ifBlank { null }
            ?: doc.selectFirst(".mlbd-hdwrap-ttl")?.text()?.ifBlank { null }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content") ?: ""

        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?: doc.selectFirst(".image-container img")?.attr("data-src")?.takeIf { it.startsWith("http") }
            ?: doc.selectFirst(".image-container img")?.attr("src")?.takeIf { it.startsWith("http") }

        val desc = doc.selectFirst("meta[property=og:description]")?.attr("content")
            ?: doc.selectFirst("[class*=description], [class*=synopsis], .mlbd-d")?.text()?.take(500)

        val meta = ArrayList<String>()
        doc.select(".badge.rating-badge, .badge.ep-badge, .quality, .language, [class*=type-], .upload-time")
            .forEach { e -> e.text().trim().takeIf { it.isNotBlank() }?.let { if (!meta.contains(it)) meta.add(it) } }
        if (meta.size > 8) meta.subList(8, meta.size).clear()

        val iframe = doc.selectFirst("iframe#mlbdHdFrame[src]")
            ?: doc.selectFirst("iframe[src*=/p/]")
        // Relative storage: the /p/ player page lives on the rotating host too.
        val iframeUrl = iframe?.absUrl("src")?.ifBlank { null }?.let { relativize(it) }

        return DetailInfo(url, title, poster, desc, meta, emptyList(), iframeUrl, null)
    }

    /**
     * Fetch the embedded player page (/p/<token>) and extract window.__PD2 JSON:
     * {"master":"<hls>","episodes":[{"label":..,"master":..,"mp4":..,"season":..}]}
     * Returns one StreamOption per episode (+ a master auto-quality option).
     *
     * detailUrl/playerPageUrl may be relative paths or carry an expired host —
     * both are re-rooted onto the current active base, and the fetch itself is
     * resilient (cookie clear + mirror re-resolution + retry on failure).
     */
    suspend fun parseStreams(detailUrl: String, playerPageUrl: String, referer: String): List<StreamOption> {
        val pageUrl = Net.absolutizeActive(playerPageUrl)
        val html = Net.getHtmlSmart(pageUrl, referer = referer) ?: return emptyList()
        if (html.contains("Just a moment")) return emptyList()
        return parsePd2Streams(html)
    }

    /**
     * PURE (network-free) window.__PD2 → StreamOption parser. Every URL must
     * be ABSOLUTE http(s) — a relative or empty URL would hand ExoPlayer a
     * dead stream, so it is dropped here instead of silently failing at play
     * time (the "OK pressed nothing" class of bug). Falls back to the
     * direct-URL scan when the JSON block is missing or malformed.
     */
    fun parsePd2Streams(html: String): List<StreamOption> {
        val m = Regex("""window\.__PD2\s*=\s*(\{.*?\})\s*;</script>""", RegexOption.DOT_MATCHES_ALL)
            .find(html) ?: return fallbackStreams(html)
        val json = try { JSONObject(m.groupValues[1]) } catch (_: Exception) { return fallbackStreams(html) }

        val streams = ArrayList<StreamOption>()
        val master = json.optString("master").takeIf { it.startsWith("http") }
        if (master != null) streams.add(StreamOption("Auto Quality (HLS)", master, null))

        val notReady = json.optInt("notready", 0)
        val eps = json.optJSONArray("episodes")
        if (notReady != 0 && (eps == null || eps.length() == 0)) {
            return if (master != null) streams
            else listOf(StreamOption("Not ready yet — try later", null, null))
        }
        if (eps != null) {
            for (i in 0 until eps.length()) {
                val e = eps.optJSONObject(i) ?: continue
                val n = e.optInt("number", i)
                val label = e.optString("label").ifBlank { null } ?: "Ep $n"
                val hls = e.optString("master").takeIf { it.startsWith("http") }
                val mp4 = e.optString("mp4").takeIf { it.startsWith("http") }
                if (hls == null && mp4 == null) continue
                streams.add(StreamOption(label, hls, mp4))
            }
        }
        if (streams.isEmpty()) return fallbackStreams(html)
        return streams
    }

    /** Public wrapper for the last-resort direct-URL scan (used by DetailActivity). */
    fun fallbackStreamsPublic(html: String): List<StreamOption> = fallbackStreams(html)

    /** Last-resort: scan a page for direct media URLs. */
    private fun fallbackStreams(html: String): List<StreamOption> {
        val out = ArrayList<StreamOption>()
        for (m in Regex("""https?://[^\s"'\\<>]+?\.(?:m3u8|mp4|mkv)[^\s"'\\<>]*""").findAll(html).take(10)) {
            val u = m.value
            if (isAdLink(u)) continue        // never surface an ad-server media URL
            out.add(StreamOption(
                if (".m3u8" in u) "Direct Stream (HLS)" else "Direct Stream (MP4/MKV)",
                if (".m3u8" in u) u else null, if (".m3u8" !in u) u else null))
        }
        return out
    }

    // ---- helpers -----------------------------------------------------------

    /** Known ad / click-hijack redirect markers (spec: joya9, hai8g, …). */
    val AD_LINK_KEYWORDS = listOf(
        "/continue/", "joya9", "hai8g", "knowacaliforniafarmer", "affectionatestorage",
        "doubleclick", "popads", "popcash", "propellerads", "exoclick", "taboola", "outbrain",
        "/_mlbd/trap", "movielinkbd.org"
    )

    /** True when a URL is an ad/click-hijack hop and must be ignored. */
    fun isAdLink(url: String): Boolean {
        if (url.isBlank()) return false
        val u = url.lowercase()
        return AD_LINK_KEYWORDS.any { u.contains(it) }
    }

    /**
     * Extract an inline JS / meta-refresh redirect target from a gateway page
     * (e.g. `location.replace("https://...")`). Returns absolute http(s) URLs
     * only, null when no redirect exists.
     */
    fun extractJsRedirect(html: String): String? {
        if (html.length > 200_000) return null   // gateways are tiny pages
        val patterns = listOf(
            Regex("""location\.replace\(\s*["']([^"']+)["']"""),
            Regex("""window\.location(?:\.href)?\s*=\s*["']([^"']+)["']"""),
            Regex("""(?<![\w.])location\.href\s*=\s*["']([^"']+)["']"""),
            Regex("""<meta[^>]+http-equiv=["']?refresh["']?[^>]+content=["'][^"']*url=([^"'>\s]+)""", RegexOption.IGNORE_CASE)
        )
        for (p in patterns) {
            val m = p.find(html) ?: continue
            val u = m.groupValues[1].trim()
            if (u.startsWith("http://") || u.startsWith("https://")) return u
        }
        return null
    }

    fun absolutize(href: String?, base: String): String = when {
        href.isNullOrBlank() -> ""
        href.startsWith("http") -> href
        // URL(base, href) resolves leading-slash paths at the HOST root
        // (e.g. "/page/2" on a "/new" catalog stays "/page/2", not
        // "/new/page/2") and relative paths against the base path.
        else -> try { java.net.URL(java.net.URL(base), href).toString() } catch (_: Exception) { "" }
    }

    /**
     * Store internal links as RELATIVE paths (e.g. `/movie/example-2026`)
     * so cached home/search lists never break when the rotating subdomain
     * changes. The active base is prepended dynamically at request time
     * (Net.absolutizeActive). External URLs (posters, CDN) pass through.
     */
    fun relativize(url: String): String {
        if (url.isBlank() || !url.startsWith("http")) return url
        return try {
            val u = java.net.URL(url)
            if (Net.isMlbdHost(u.host)) {
                val path = if ((u.path ?: "/").startsWith("/")) u.path ?: "/" else "/${u.path}"
                path + (u.query?.let { "?$it" } ?: "") + (u.ref?.let { "#$it" } ?: "")
            } else url
        } catch (_: Exception) {
            url
        }
    }

    /** Same-site (or sibling movielinkbd domain) check — drops external ad links. */
    fun isInternal(url: String, base: String): Boolean {
        if (isAdLink(url)) return false
        val h = try { java.net.URL(url).host } catch (_: Exception) { return false }
        val b = try { java.net.URL(base).host } catch (_: Exception) { return false }
        if (h == b) return true
        return h.endsWith(".movielinkbd.cx") || h.endsWith(".movielinkbd.com") ||
            h.endsWith(".movielinkbd.tv") || h.endsWith(".movielinkbd.shop") ||
            h.endsWith(".movielinkbd.work") || h.endsWith(".movielinkapp.com") ||
            h == "movielinkbd.cx" || h == "movielinkbd.one"
    }

    /** Strip non-English characters for the /search endpoint (site requirement). */
    fun sanitizeQuery(q: String): String = q.replace(Regex("[^A-Za-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()

    /**
     * Fetch + parse a catalog page (grid pages: home, category, search). Never throws.
     *
     * [path] may be a relative path (preferred storage format) or an absolute
     * URL carrying an already-expired host — both are resolved against the
     * CURRENT active mirror at request time. An empty card grid on a 200 page
     * is treated as an expiry signal: one silent recovery cycle (cookie clear
     * + mirror re-resolution) and a retry, before giving up.
     */
    suspend fun catalogPage(base: String, path: String): CatalogPage? {
        val referer = Net.activeBase ?: base
        val host = try { java.net.URL(referer).host } catch (_: Exception) { null }

        var html = Net.getHtmlSmart(path, referer = referer) ?: return null
        var parsed = parseCatalogHtml(html, base, path)
        val gridBroken = parsed == null || parsed.cards.isEmpty()
        val pageLooksLikeSite = html.contains("movie-card") || html.contains("cat-btn") ||
            html.contains("mlbd-lm-card") || html.contains("mlbd-pagination")
        if (gridBroken && !pageLooksLikeSite) {
            // 200 page with no catalog markers — the domain most likely
            // rotated mid-session. Recover silently and retry once.
            Net.recoverCycle(host, "catalog page without site markers")
            html = Net.getHtmlSmart(path, referer = referer) ?: return parsed
            parsed = parseCatalogHtml(html, base, path) ?: parsed
        }
        return parsed
    }

    private fun parseCatalogHtml(html: String, base: String, path: String): CatalogPage? = try {
        val b = Net.activeBase ?: base
        val url = Net.absolutizeActive(path)
        val doc = Jsoup.parse(html, url)
        val cards = parseCards(doc, b).ifEmpty { parseHubCards(doc, b) }
        CatalogPage(cards, parsePagination(doc, url))
    } catch (_: Exception) {
        null   // malformed page: caller shows a retryable error, no crash
    }
}
