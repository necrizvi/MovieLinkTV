package com.mlbd.tv.data

import android.content.Context
import org.jsoup.Jsoup

/**
 * Dynamic entry resolution + failover.
 *
 * Order of attempts (bounded, no infinite loops, 8s timeout each):
 *  1. Cached last-known-good base URL (fast startup, offline resilience).
 *  2. Hub https://movielinkbd.one/ -> extract
 *        <a class="mlbd-cta mlbd-cta--main" href="...">  (rotating catalog subdomain)
 *        <a class="mlbd-cta mlbd-cta--proxy" href="..."> (proxy mirror)
 *  3. Dynamic apex https://movielinkbd.cx/ — the apex redirect always lands on
 *     the CURRENT rotating subdomain, so it works even when the hub is
 *     Cloudflare-challenged and even if the subdomain itself rotates.
 *  4. Secondary mirrors: .tv / .com / .shop / .work (some may be
 *     challenge-protected; they are probed and skipped when so).
 *
 * A candidate is accepted only after a real catalog fetch validates it
 * (HTTP 200 + page marker), which cleanly rejects challenge/ISP-block pages.
 */
object Resolver {
    const val HUB_URL = "https://movielinkbd.one/"
    const val APEX_DYNAMIC = "https://movielinkbd.cx/"  // redirects to active rotating subdomain
    val MIRRORS = listOf(
        "https://movielinkbd.tv/",
        "https://movielinkbd.com/",
        "https://movielinkbd.shop/",
        "https://movielinkbd.work/"
    )

    private const val PREFS = "mlbd_server"
    private const val KEY_ACTIVE = "active_base"
    private const val KEY_MAIN = "main_url"
    private const val KEY_PROXY = "proxy_url"
    private const val KEY_MANUAL = "manual_override"
    private const val KEY_AT = "resolved_at"

    /** After a failed chain, wait this long before silently retrying it. */
    private const val RETRY_THROTTLE_MS = 2 * 60_000L

    @Volatile private var cached: ServerState? = null

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Extract main + proxy CTAs from the hub HTML (null-safe, hub may be blocked). */
    fun extractCtas(html: String): Pair<String?, String?> {
        if (html.contains("Just a moment") || html.contains("cf-browser-verification")) return null to null
        val doc = Jsoup.parse(html, HUB_URL)
        val main = doc.selectFirst("a.mlbd-cta.mlbd-cta--main")?.attr("href")?.trim()
            ?: doc.selectFirst("a.mlbd-cta--main")?.attr("href")?.trim()
        val proxy = doc.selectFirst("a.mlbd-cta.mlbd-cta--proxy")?.attr("href")?.trim()
            ?: doc.selectFirst("a.mlbd-cta--proxy")?.attr("href")?.trim()
        return sanitizeBase(main) to sanitizeBase(proxy)
    }

    /** Normalize a base URL: keep scheme+host only, ensure trailing slash, https. */
    fun sanitizeBase(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        var u = raw.trim()
        if (!u.startsWith("http")) u = "https://$u"
        return try {
            val url = java.net.URL(u)
            if (url.host.isNullOrBlank() || !url.host.contains('.')) null
            else "${url.protocol}://${url.host}/"
        } catch (_: Exception) {
            null
        }
    }

    private fun isChallengePage(html: String): Boolean =
        html.contains("Just a moment") || html.contains("Attention Required") ||
            html.contains("cf-browser-verification")

    private fun looksLikeCatalog(html: String): Boolean =
        html.contains("movie-card") || html.contains("cat-btn") ||
            html.contains("mlbd-lm-card") || html.contains("mlbdHdFrame")

    /**
     * Validate a candidate base. If the page is a JS / meta-refresh redirect
     * gateway (e.g. `location.replace("https://....")`), the target is
     * extracted and followed — at most [hops] hops, never looping.
     * Returns the final validated base URL, or null.
     */
    suspend fun validateWithRedirect(base: String, hops: Int = 2): String? {
        var current = base
        repeat(hops + 1) {
            if (Scraper.isAdLink(current)) return null   // never resolve into an ad hop
            val html = Net.getHtml(current, timeoutMs = Net.CONNECT_TIMEOUT_MS + 4_000L)
                ?: return null
            if (isChallengePage(html)) return null
            if (looksLikeCatalog(html)) return current
            // Inline JS / meta redirect gateway: extract and follow.
            val target = Scraper.extractJsRedirect(html) ?: return null
            val sanitized = sanitizeBase(target) ?: return null
            if (sanitized == current) return null        // self-redirect guard
            current = sanitized
        }
        return null
    }

    /** Boolean convenience used by the Server dialog. */
    suspend fun validate(base: String): Boolean = validateWithRedirect(base) != null

    /**
     * Resolve the active catalog base. [force] re-runs the full chain even if
     * a cached state exists. The cached base carries a [Net.MIRROR_TTL_MS]
     * (15 min) TTL: within TTL it is returned instantly; once expired the
     * full chain re-runs silently and the stale base is the fallback, so a
     * hub outage never leaves the app without a base. Never throws.
     */
    suspend fun resolve(ctx: Context, force: Boolean = false): ServerState {
        val sp = prefs(ctx)
        val cachedBase = sp.getString(KEY_ACTIVE, null)
        val manual = sp.getString(KEY_MANUAL, null)?.let { sanitizeBase(it) }

        // Manual override always wins (no TTL — the user pinned this domain).
        if (manual != null) {
            val st = ServerState(manual, cachedBase?.let { sp.getString(KEY_MAIN, null) },
                sp.getString(KEY_PROXY, null), "manual")
            Net.activeBase = st.activeBase
            return st
        }

        // TTL gate: fresh cached base is returned as-is; expired (or force)
        // falls through to a silent re-resolution; failures fall back to stale.
        val lastAt = sp.getLong(KEY_AT, 0L)
        val age = System.currentTimeMillis() - lastAt
        if (!force && cachedBase != null && lastAt > 0 && age < Net.MIRROR_TTL_MS) {
            val st = ServerState(cachedBase, sp.getString(KEY_MAIN, null),
                sp.getString(KEY_PROXY, null), "cache")
            Net.activeBase = st.activeBase
            return st
        }
        if (force || cachedBase != null) {
            // Expired cache: this pass IS the refresh attempt; throttle the
            // next automatic retry if everything is unreachable.
            sp.edit().putLong(KEY_AT, System.currentTimeMillis() - Net.MIRROR_TTL_MS + RETRY_THROTTLE_MS).apply()
        }

        var main: String? = sp.getString(KEY_MAIN, null)
        var proxy: String? = sp.getString(KEY_PROXY, null)
        val tried = LinkedHashSet<String>()   // bounded + de-duplicated attempt log
        val candidates = ArrayList<Pair<String, String>>() // base to source

        // 1. Hub: may be CF-challenged (403); tolerate failure.
        val hubHtml = Net.getHtml(HUB_URL)
        if (hubHtml != null) {
            val (m, p) = extractCtas(hubHtml)
            if (m != null) { main = m; candidates.add(m to "hub") }
            if (p != null) { proxy = p; candidates.add(p to "hub-proxy") }
        }

        // 2. Dynamic apex redirect — always points at the live rotating subdomain.
        val apexFinal = Net.getHtmlFinal(APEX_DYNAMIC)
        if (apexFinal != null) {
            val b = sanitizeBase(apexFinal.first)
            if (b != null) candidates.add(b to "apex-dynamic")
        }

        // 3. Extracted proxy + secondary mirrors.
        proxy?.let { candidates.add(it to "proxy") }
        MIRRORS.forEach { candidates.add(it to "mirror") }

        // 4. Stale cache as a last resort (may still work if only the hub is down).
        cachedBase?.let { candidates.add(it to "cache") }

        for ((base, source) in candidates) {
            val b = sanitizeBase(base) ?: continue
            if (!tried.add(b)) continue          // skip duplicates; bounded loop
            val valid = validateWithRedirect(b)  // follows JS gateways, bounded hops
            if (valid != null) {
                if (valid != b) tried.add(valid) // remember the followed hop
                val st = ServerState(valid, main, proxy, source)
                sp.edit()
                    .putString(KEY_ACTIVE, valid)
                    .putString(KEY_MAIN, main)
                    .putString(KEY_PROXY, proxy)
                    .putLong(KEY_AT, System.currentTimeMillis())
                    .apply()
                cached = st
                Net.activeBase = st.activeBase
                return st
            }
        }

        // Everything failed: keep the stale base as fallback (the TTL throttle
        // written above bounds how often the chain re-runs automatically).
        val stale = ServerState(cachedBase ?: HUB_URL, main, proxy, "cache-stale")
        cached = null   // so an explicit resolve(force) retries the full chain
        Net.activeBase = stale.activeBase
        return stale
    }

    /** Manual override from the Server dialog. Pass null to clear. */
    fun setManualOverride(ctx: Context, base: String?) {
        prefs(ctx).edit().putString(KEY_MANUAL, base?.let { sanitizeBase(it) }).apply()
        cached = null
    }

    /** Forget the cached base + TTL so the next resolve() re-runs the chain. */
    fun clearCache() {
        cached = null
    }

    /** Drop the TTL stamp so the next automatic resolve() re-runs the chain. */
    fun expireTtl(ctx: Context) {
        prefs(ctx).edit().putLong(KEY_AT, 0L).apply()
        cached = null
    }

    // ---- Direct Download-Link Stream Fallback (v1.1.15) ----------------------

    /**
     * Max gateway hops followed for one download link (click-bridge
     * `/continue/...` chains, countdown pages). Bounded — no loops.
     */
    const val DL_MAX_HOPS = 6

    /**
     * Follow a decoded download URL to its final DIRECT playable video URL
     * and return it as a StreamOption (progressive/HLS).
     *
     * Pipeline (each hop bounded, everything runs on Dispatchers.IO inside
     * Net.getHtml*):
     *   1. Google Drive file links are rewritten to `uc?export=download`.
     *   2. URLs that are already direct media (.mp4/.mkv/.m3u8, workers.dev,
     *      fastcloud/movielinkapp CDN) finish immediately.
     *   3. Otherwise the page is fetched WITH the site CookieJar + Referer;
     *      JS / meta-refresh gateways (location.replace, countdown pages)
     *      are followed hop by hop; [Scraper.fallbackStreamsPublic] scans
     *      each intermediate page for embedded media URLs.
     *   4. Pure ad domains (joya9, hai8g, knowacaliforniafarmer,
     *      affectionatestorage, …) are only ever INTERMEDIATE hops — a final
     *      answer is never taken from their body, only from a redirect
     *      target that escapes them.
     *
     * Returns null when nothing playable was found (caller keeps its
     * current source). Never throws.
     */
    suspend fun resolveDownloadStream(dl: DownloadLink, referer: String): StreamOption? =
        resolveDownloadUrl(dl.url, referer)?.let { u ->
            StreamOption(
                dl.label,
                if (u.endsWith(".m3u8") || ".m3u8" in u) u else null,
                if (!u.endsWith(".m3u8")) u else null,
                episode = dl.episode,
                isDlSource = true
            )
        }

    /** Core hop follower — returns the final direct media URL or null. */
    suspend fun resolveDownloadUrl(rawUrl: String, referer: String): String? {
        var current = DlCodec.driveDirectUrl(rawUrl) ?: rawUrl
        // v1.2.0: the live site now encrypts RELATIVE paths (`/file/<token>`)
        // in data-dl — they only work against the CURRENT active mirror.
        current = Net.absolutizeActive(current)
        if (current.isBlank() || !current.startsWith("http")) return null

        repeat(DL_MAX_HOPS) {
            // v1.2.1 ROOT-CAUSE FIX for ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED:
            // EVERY candidate — including `.mp4`/`.mkv`-extension URLs — is
            // probed (Range: bytes=0-1023) BEFORE it may be handed to
            // ExoPlayer. An intermediate download/mirror page often keeps the
            // file extension in its path while serving `text/html`; the probe
            // + magic-byte classification (ftyp / EBML / TS sync) rejects it.
            if (DlCodec.isDirectVideoUrl(current) || Scraper.looksLikeDirectMediaUrl(current) ||
                looksLikeCdnHost(current)) {
                val probe = Net.probeMedia(current, referer)
                if (Net.classifyMediaProbe(probe)) return current
                if (probe == null) return null   // host unreachable — nothing deeper to parse
                // text/html (or unclassifiable) → treat as ANOTHER intermediate
                // page: fall through and parse its body for the real link.
            }

            val html = Net.getHtml(current, referer = referer) ?: return null
            if (Net.isChallengeBody(html)) return null

            // 1) JS / meta-refresh gateway → follow the target.
            val target = Scraper.extractJsRedirect(html)
            if (target != null && target.startsWith("http") &&
                sanitizeBase(target) != null && !Scraper.isAdLink(target)) {
                current = target
                return@repeat            // next hop
            }

            // 1b) `a[data-g]` XOR-encoded /go/ bridges (second gateway cipher,
            //     key embedded in the page script).
            val gNext = DlCodec.decodeDataGTargets(html)
                .map { Net.absolutizeActive(it) }
                .firstOrNull { t -> !Scraper.isAdLink(t) && t.startsWith("http") }
            if (gNext != null) {
                current = gNext
                return@repeat            // next hop
            }

            // 1c) v1.2.1 DEEP EXTRACTION: mine the page body for the real
            //     underlying file link (`<video src>`, `<source src>`,
            //     direct-host anchors, script `file:`/`downloadUrl` vars,
            //     `atob(...)` Base64 URLs). Candidates are verified by the
            //     probe at the TOP of the next hop iteration.
            val deep = Scraper.extractDirectMediaUrls(html)
                .firstOrNull { u -> !Scraper.isAdLink(u) && u != current }
            if (deep != null) {
                current = deep
                return@repeat            // next hop (probe verifies it)
            }

            // 2) Countdown / click-bridge page: media is usually embedded — scan it.
            DlCodec.pickStream(current, html)?.let { picked ->
                if (picked == current) return picked   // already proven direct above
                current = picked
                return@repeat            // next hop (probe verifies it)
            }

            // 3) "Download Now"-style anchor to another gateway/media file.
            val next = org.jsoup.Jsoup.parse(html, current).let { doc ->
                doc.select("a[href]").firstOrNull { el ->
                    val h = el.absUrl("href").ifBlank { el.attr("href") }
                    val t = el.text().lowercase()
                    // /continue/ click-bridges are followed as INTERMEDIATE
                    // hops; pure ad hosts (joya9, hai8g, …) are never the
                    // final target but a redirect that escapes them is OK.
                    (DlCodec.isDirectVideoUrl(h) || t.contains("download") || t.contains("দেখুন") ||
                        h.contains("/continue/")) &&
                        (h.contains("/continue/") || !Scraper.isAdLink(h))
                }?.let { it.absUrl("href").ifBlank { it.attr("href") } }
            } ?: return null
            val stepped = DlCodec.driveDirectUrl(next) ?: next
            if (stepped == current) return null          // self-loop guard
            current = Net.absolutizeActive(stepped)
        }
        // Out of hops: accept only a URL that IS direct media.
        return finalValidate(current, referer)
    }

    /**
     * FINAL URL VALIDATION (v1.2.1): a hop answer must be a DIRECTLY
     * streamable resource — the Range probe must prove a real binary
     * container (video-slash content type, or MP4 `ftyp` / Matroska EBML /
     * MPEG-TS magic bytes). An HTML gateway page is NEVER accepted, so
     * ExoPlayer can no longer receive `text/html` as a media source.
     * Nothing is ever written to disk.
     */
    private suspend fun finalValidate(url: String, referer: String?): String? {
        if (!DlCodec.isDirectVideoUrl(url) && !looksLikeCdnHost(url) &&
            !Scraper.looksLikeDirectMediaUrl(url)) return null
        val probe = Net.probeMedia(url, referer)
        return if (Net.classifyMediaProbe(probe)) url else null
    }

    /** Mirror/worker/CDN hosts whose URLs frequently lack a media extension. */
    private fun looksLikeCdnHost(url: String): Boolean {
        val u = url.lowercase()
        return u.contains("workers.dev") || u.contains("fastcloud") ||
            u.contains(".movielinkapp.com/") || u.contains("movielinkbd.app") ||
            u.contains("dramalinkbd.tv")
    }

    private fun hostOf(url: String): String =
        try { java.net.URL(url).host } catch (_: Exception) { "" }
}
