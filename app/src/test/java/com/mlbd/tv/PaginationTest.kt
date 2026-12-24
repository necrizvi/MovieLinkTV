package com.mlbd.tv

import com.mlbd.tv.data.Scraper
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Exact-number pagination tests (v1.1.8): parse `nav.mlbd-pagination` using
 * BOTH visible integer text and `page=` hrefs, detect the active page, take
 * totalPages as the highest number across all links (windowed navs include
 * the last page after the "…" separator), and build URLs for every style:
 * /page/N grids, ?page=N (catframe/search).
 */
class PaginationTest {

    // Windowed markup exactly as the live site renders it (li.page-item.active
    // holds a span.page-link; "…" separator; last page 653; Next = ›).
    private val windowed = """
        <nav class="mlbd-pagination"><ul class="pagination">
          <li class="page-item disabled"><span class="page-link">‹</span></li>
          <li class="page-item active" aria-current="page"><span class="page-link">1</span></li>
          <li class="page-item"><a class="page-link" href="/page/2">2</a></li>
          <li class="page-item"><a class="page-link" href="/page/3">3</a></li>
          <li class="page-item disabled"><span class="page-link">…</span></li>
          <li class="page-item"><a class="page-link" href="/page/653">653</a></li>
          <li class="page-item"><a class="page-link" href="/page/2" aria-label="Next">›</a></li>
        </ul></nav>"""

    @Test
    fun `windowed nav resolves current, total, available and next`() {
        val doc = Jsoup.parse(windowed, "https://ksabhz.movielinkbd.cx/new")
        val pi = Scraper.parsePagination(doc, "https://ksabhz.movielinkbd.cx/new")
        assertEquals(1, pi.currentPage)
        assertEquals(653, pi.totalPages)
        assertEquals(listOf(1, 2, 3, 653), pi.availablePages)
        assertEquals("/page/653", pi.pageHrefs[653])
        assertEquals("/page/2", pi.nextHref)
    }

    @Test
    fun `active page marker wins over url and separator is ignored`() {
        val html = """
            <nav class="mlbd-pagination"><ul class="pagination">
              <li class="page-item"><a class="page-link" href="/page/9">9</a></li>
              <li class="page-item active" aria-current="page"><span class="page-link">7</span></li>
              <li class="page-item disabled"><span class="page-link">…</span></li>
              <li class="page-item"><a class="page-link" href="/catframe?cat=action&amp;page=145">145</a></li>
            </ul></nav>"""
        val doc = Jsoup.parse(html, "https://ksabhz.movielinkbd.cx/")
        val pi = Scraper.parsePagination(doc, "https://ksabhz.movielinkbd.cx/catframe?cat=action&page=2")
        assertEquals(7, pi.currentPage)          // active span text, NOT url's page=2
        assertEquals(145, pi.totalPages)         // from ?page= param in href
        assertEquals(listOf(7, 9, 145), pi.availablePages)
    }

    @Test
    fun `current page falls back to the url when no active marker`() {
        val html = """
            <nav class="mlbd-pagination"><ul class="pagination">
              <li class="page-item"><a class="page-link" href="/page/41">41</a></li>
              <li class="page-item"><a class="page-link" href="/page/42">42</a></li>
            </ul></nav>"""
        val doc = Jsoup.parse(html, "https://ksabhz.movielinkbd.cx/")
        val pi = Scraper.parsePagination(doc, "https://ksabhz.movielinkbd.cx/page/42")
        assertEquals(42, pi.currentPage)
        assertEquals(42, pi.totalPages)
        assertNull(pi.nextHref)                  // no Next anchor
    }

    @Test
    fun `page without pagination bar is a single page`() {
        val doc = Jsoup.parse("<div class='movie-card'></div>", "https://x/")
        val pi = Scraper.parsePagination(doc, "https://x/search?q=abc")
        assertEquals(1, pi.currentPage)
        assertEquals(1, pi.totalPages)
        assertEquals(emptyList<Int>(), pi.availablePages)
        assertNull(pi.nextHref)
    }

    // ---- URL construction for every catalog style ---------------------------

    @Test
    fun `pageUrl handles slash-style, query-style and search paths`() {
        assertEquals("/new/page/5", Scraper.pageUrl("/new", 5))
        assertEquals("/page/9", Scraper.pageUrl("", 9))
        assertEquals("/page/9", Scraper.pageUrl("/page/2", 9))
        assertEquals("/catframe?cat=action&page=9", Scraper.pageUrl("/catframe?cat=action", 9))
        assertEquals("/catframe?cat=action&page=9", Scraper.pageUrl("/catframe?cat=action&page=4", 9))
        assertEquals("/search?q=fast&page=12", Scraper.pageUrl("/search?q=fast", 12))
        assertEquals("/search?q=fast&page=12", Scraper.pageUrl("/search?q=fast&page=3", 12))
        // page 1 always resolves to the plain path
        assertEquals("/new", Scraper.pageUrl("/new/page/4", 1))
    }
}
