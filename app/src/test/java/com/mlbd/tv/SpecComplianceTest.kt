package com.mlbd.tv

import com.mlbd.tv.data.Net
import com.mlbd.tv.data.Resolver
import com.mlbd.tv.data.Scraper
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Spec compliance tests for the v1.1.7 scraping/network fixes:
 *  - poster data-src -> src fallback past inline SVG placeholders
 *  - category pills from .cat-box a.cat-btn + .cta-strip a.cta-btn with the
 *    spec exclusion list (movielinkbd.org, /live, /how2download, /_mlbd/trap)
 *  - ad containers (.mlbd-secondary-ad-host, [data-noad]) never yield cards
 *  - /_mlbd/trap + movielinkbd.org are ad links
 *  - direct-media scan covers .mkv and skips ad-domain media URLs
 *  - hub CTA extraction (.mlbd-cta--main / .mlbd-cta--proxy)
 */
class SpecComplianceTest {

    @Before
    fun pinActiveBase() {
        Net.activeBase = "https://ksabhz.movielinkbd.cx/"
    }

    private fun doc(html: String, base: String = "https://ksabhz.movielinkbd.cx/") =
        Jsoup.parse(html, base)

    // ---- poster fallback ----------------------------------------------------

    @Test
    fun `svg data-src placeholder falls back to real src poster`() {
        val d = doc("""
            <div class="movie-card">
              <a class="title" href="/movie/test-2026">Test 2026</a>
              <img data-src="data:image/svg+xml;base64,QUJD" src="https://img.movielinkapp.com/poster.jpg" alt="Test 2026">
            </div>""")
        val cards = Scraper.parseCards(d, "https://ksabhz.movielinkbd.cx/")
        assertEquals(1, cards.size)
        assertEquals("https://img.movielinkapp.com/poster.jpg", cards[0].poster)
    }

    @Test
    fun `lazy data-src poster wins when it is a real URL`() {
        val d = doc("""
            <div class="movie-card">
              <a class="title" href="/movie/test-2026">Test</a>
              <img data-src="https://img.movielinkapp.com/lazy.jpg" src="https://img.movielinkapp.com/thumb.jpg" alt="Test">
            </div>""")
        assertEquals("https://img.movielinkapp.com/lazy.jpg",
            Scraper.parseCards(d, "https://ksabhz.movielinkbd.cx/")[0].poster)
    }

    // ---- category pills -----------------------------------------------------

    @Test
    fun `pills come from cat-btn and cta-btn with exclusions`() {
        val d = doc("""
            <nav><div class="cat-box">
              <a class="cat-btn" href="/new">New</a>
              <a class="cat-btn" href="/live">Live TV</a>
              <a class="cat-btn" href="/anime">Anime</a>
              <a class="cat-btn" href="/how2download">How to download</a>
            </div></nav>
            <div class="cta-strip">
              <a class="cta-btn" href="/southIndian">South Indian</a>
              <a class="cta-btn" href="/_mlbd/trap/honey">Free VIP!!</a>
              <a class="cta-btn" href="https://movielinkbd.org/">Hub</a>
            </div>""")
        val pills = Scraper.parseCategories(d, "https://ksabhz.movielinkbd.cx/")
        val hrefs = pills.map { it.href }
        assertTrue(hrefs.contains("/new"))
        assertTrue(hrefs.contains("/anime"))
        assertTrue(hrefs.contains("/southIndian"))
        // spec exclusions
        assertFalse(hrefs.contains("/live"))
        assertFalse(hrefs.any { it.contains("/how2download") })
        assertFalse(hrefs.any { it.contains("/_mlbd/trap") })
        assertFalse(hrefs.any { it.contains("movielinkbd.org") })
    }

    // ---- ad containers ------------------------------------------------------

    @Test
    fun `cards inside ad containers are dropped`() {
        val d = doc("""
            <div class="mlbd-secondary-ad-host">
              <div class="movie-card"><a class="title" href="/movie/ad-one">Ad One</a>
                <img src="https://img.movielinkapp.com/a.jpg" alt="Ad One"></div>
            </div>
            <div data-noad="false">
              <div class="movie-card"><a class="title" href="/movie/ad-two">Ad Two</a>
                <img src="https://img.movielinkapp.com/b.jpg" alt="Ad Two"></div>
            </div>
            <div class="mlbd-rail-section">
              <h2 class="mlbd-rail-title">Real rail</h2>
              <div class="movie-card"><a class="title" href="/movie/real">Real</a>
                <img src="https://img.movielinkapp.com/c.jpg" alt="Real"></div>
            </div>""")
        val cards = Scraper.parseCards(d, "https://ksabhz.movielinkbd.cx/")
        assertEquals(listOf("/movie/real"), cards.map { it.href })
    }

    // ---- ad / trap links ----------------------------------------------------

    @Test
    fun `trap honeypot and hub gateway are ad links`() {
        assertTrue(Scraper.isAdLink("https://ksabhz.movielinkbd.cx/_mlbd/trap/honey"))
        assertTrue(Scraper.isAdLink("https://movielinkbd.org/anything"))
        assertTrue(Scraper.isAdLink("https://affectionatestorage.com/continue/x"))
        assertTrue(Scraper.isAdLink("https://ksabhz.movielinkbd.cx/continue/xyz"))
        assertFalse(Scraper.isAdLink("https://ksabhz.movielinkbd.cx/movie/normal-title"))
    }

    // ---- direct media scan --------------------------------------------------

    @Test
    fun `fallback scan finds mkv and skips ad-domain media`() {
        val html = """
            <a href="https://cdn.example.com/video.mkv">download</a>
            <script>var s = "https://ads.joya9bdt.com/stream.mp4";</script>
            <source src="https://cdn.example.com/movie.m3u8">
        """.trimIndent()
        val opts = Scraper.fallbackStreamsPublic(html)
        assertEquals(2, opts.size)
        val labels = opts.map { it.label }
        assertTrue(labels.contains("Direct Stream (MP4/MKV)"))
        assertTrue(labels.contains("Direct Stream (HLS)"))
        assertTrue(opts.none { (it.hlsUrl ?: it.mp4Url ?: "").contains("joya9bdt") })
    }

    // ---- gateway CTAs -------------------------------------------------------

    @Test
    fun `hub CTAs extract main and proxy mirrors`() {
        val html = """
            <a class="mlbd-cta mlbd-cta--main" href="https://movielinkbd.cx">Enter</a>
            <a class="mlbd-cta mlbd-cta--proxy" href="https://movielinkbd.tv">Proxy</a>
        """.trimIndent()
        val (main, proxy) = Resolver.extractCtas(html)
        assertEquals("https://movielinkbd.cx/", main)
        assertEquals("https://movielinkbd.tv/", proxy)
    }

    @Test
    fun `js gateway redirect target is extracted`() {
        val t = Scraper.extractJsRedirect(
            """<script>location.replace("https://ksabhz.movielinkbd.cx/home");</script>""")
        assertEquals("https://ksabhz.movielinkbd.cx/home", t)
        assertNull(Scraper.extractJsRedirect("<html><body>plain</body></html>"))
    }
}
