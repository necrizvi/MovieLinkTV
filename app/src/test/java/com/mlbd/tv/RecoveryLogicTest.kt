package com.mlbd.tv

import com.mlbd.tv.data.Net
import com.mlbd.tv.data.Scraper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-logic tests for the link-expiry recovery helpers (no Android deps):
 * relative-path storage, host re-mapping and mirror-host detection.
 */
class RecoveryLogicTest {

    @Test
    fun `internal links relativize to paths`() {
        assertEquals("/movie/example-2026", Scraper.relativize("https://v6.movielinkbd.cx/movie/example-2026"))
        assertEquals("/series/x?ep=2", Scraper.relativize("https://movielinkbd.cx/series/x?ep=2"))
        assertEquals("/p/abc123", Scraper.relativize("https://v3.movielinkbd.com/p/abc123"))
    }

    @Test
    fun `external links pass through relativize untouched`() {
        val cdn = "https://cdn.example.net/hls/master.m3u8?token=abc"
        assertEquals(cdn, Scraper.relativize(cdn))
        val poster = "https://image.tmdb.org/p/w300/x.jpg"
        assertEquals(poster, Scraper.relativize(poster))
    }

    @Test
    fun `blank and non-http input is untouched`() {
        assertEquals("/movie/x", Scraper.relativize("/movie/x"))
        assertEquals("", Scraper.relativize(""))
    }

    @Test
    fun `mirror host detection covers all rotating domains`() {
        assertTrue(Net.isMlbdHost("v6.movielinkbd.cx"))
        assertTrue(Net.isMlbdHost("movielinkbd.cx"))
        assertTrue(Net.isMlbdHost("movielinkbd.tv"))
        assertTrue(Net.isMlbdHost("movielinkbd.com"))
        assertTrue(Net.isMlbdHost("movielinkbd.shop"))
        assertTrue(Net.isMlbdHost("movielinkbd.work"))
        assertTrue(Net.isMlbdHost("movielinkbd.one"))
        assertFalse(Net.isMlbdHost("evil.example.com"))
        assertFalse(Net.isMlbdHost("notmovielinkbd.cx"))
    }

    @Test
    fun `remapHost swaps only scheme and host`() {
        val old = "https://v6.movielinkbd.cx/movie/x?ep=2"
        assertEquals("https://v9.movielinkbd.com/movie/x?ep=2",
            Net.remapHost(old, "https://v9.movielinkbd.com/"))
    }

    @Test
    fun `remapHost keeps explicit port`() {
        assertEquals("https://v9.movielinkbd.com:8443/a/b",
            Net.remapHost("https://v6.movielinkbd.cx:8443/a/b", "https://v9.movielinkbd.com/"))
    }

    @Test
    fun `absolutizeActive prefixes relative paths with active base`() {
        Net.activeBase = "https://v9.movielinkbd.com/"
        assertEquals("https://v9.movielinkbd.com/search?q=test",
            Net.absolutizeActive("/search?q=test"))
        assertEquals("https://v9.movielinkbd.com/home",
            Net.absolutizeActive("home"))
    }

    @Test
    fun `absolutizeActive re-roots expired absolute site URLs`() {
        Net.activeBase = "https://v9.movielinkbd.com/"
        assertEquals("https://v9.movielinkbd.com/movie/x",
            Net.absolutizeActive("https://v6.movielinkbd.cx/movie/x"))
    }

    @Test
    fun `absolutizeActive leaves CDN URLs alone`() {
        Net.activeBase = "https://v9.movielinkbd.com/"
        val cdn = "https://cdn.example.net/hls/master.m3u8?token=abc"
        assertEquals(cdn, Net.absolutizeActive(cdn))
        Net.activeBase = null
    }
}
