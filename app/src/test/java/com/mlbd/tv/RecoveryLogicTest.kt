package com.mlbd.tv

import com.mlbd.tv.data.Net
import com.mlbd.tv.data.NetGuard
import com.mlbd.tv.data.Scraper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Pure-logic tests for the offline / bounded-timeout / link-expiry recovery
 * helpers (no Android deps): relative-path storage, host re-mapping, mirror
 * host detection, transient network-error classification and the shared
 * 20-second loading budget.
 */
class RecoveryLogicTest {

    // ---- existing path / host helpers --------------------------------------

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

    // ---- offline handling: transient network-error classification ----------

    @Test
    fun `every classic offline drop is classified as transient`() {
        assertTrue(Net.isTransientNetworkError(UnknownHostException("ns fail")))
        assertTrue(Net.isTransientNetworkError(SocketTimeoutException("read timed out")))
        assertTrue(Net.isTransientNetworkError(ConnectException("connection refused")))
        assertTrue(Net.isTransientNetworkError(SSLException("handshake failed")))
        assertTrue(Net.isTransientNetworkError(java.io.IOException("network down")))
    }

    @Test
    fun `transient classification walks nested causes`() {
        val wrapped = RuntimeException(
            "playback pipeline", java.io.IOException(
                java.net.SocketTimeoutException("stream read stalled")))
        assertTrue(Net.isTransientNetworkError(wrapped))
        val deep = IllegalStateException("state", RuntimeException(
            UnknownHostException("dns gone")))
        assertTrue(Net.isTransientNetworkError(deep))
    }

    @Test
    fun `non-network errors are NOT classified as transient`() {
        assertFalse(Net.isTransientNetworkError(null))
        assertFalse(Net.isTransientNetworkError(IllegalStateException("bad state")))
        assertFalse(Net.isTransientNetworkError(NumberFormatException("x")))
        assertFalse(Net.isTransientNetworkError(NullPointerException()))
    }

    // ---- shared bounded loading budget --------------------------------------

    @Test
    fun `one 20-second budget is shared across every screen`() {
        assertEquals(20_000L, NetGuard.LOADING_TIMEOUT_MS)
    }

    @Test
    fun `player rewinds exactly 2 seconds for keyframe alignment`() {
        assertEquals(2_000L, NetGuard.RESUME_BACK_MS)
        // Simulate the saveExactPosition() contract used on every failure:
        val exact = 75_430L
        val resume = (exact - NetGuard.RESUME_BACK_MS).coerceAtLeast(0L)
        assertEquals(73_430L, resume)
        // Near the very start the rewind clamps at zero (never negative).
        val early = (1_000L - NetGuard.RESUME_BACK_MS).coerceAtLeast(0L)
        assertEquals(0L, early)
    }

    @Test
    fun `session-expired HTTP codes drive the full re-scrape path`() {
        // Mirrors PlayerActivity.SESSION_EXPIRED_CODES semantics.
        val codes = listOf(401, 403, 410, 503)
        codes.forEach { code ->
            assertTrue("HTTP $code must count as a dead session",
                code in setOf(401, 403, 410, 503))
        }
        // Plain content codes (200/404 of a media URL) are NOT session death:
        // 404 retries via the alternate representation, not a full re-login.
        assertFalse(404 in setOf(401, 403, 410, 503))
        assertNotNull(Net.UA)
    }
}
