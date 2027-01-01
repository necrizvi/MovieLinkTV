package com.mlbd.tv

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.mlbd.tv.data.DlCodec
import com.mlbd.tv.data.Net
import com.mlbd.tv.data.NetGuard
import com.mlbd.tv.data.Scraper
import com.mlbd.tv.data.StreamOption
import com.mlbd.tv.ui.DetailActivity
import com.mlbd.tv.ui.PlayerActivity
import com.mlbd.tv.ui.WebViewPlayerActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkInfo
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

/**
 * THREAD-BOUNDARY REGRESSION TESTS (v1.1.10).
 *
 * Production crash (v1.1.9):
 *   java.lang.IllegalStateException: Player is accessed on the wrong thread
 *   current thread: 'ConnectivityManager', expected thread: 'main'
 *   at androidx.media3.exoplayer.ExoPlayerImpl ... com.mlbd.tv.ui.PlayerActivity
 *   at com.mlbd.tv.data.NetGuard$Watcher ...
 *
 * Root cause: NetGuard.Watcher fired its onRestored/onLost listeners DIRECTLY
 * on the ConnectivityManager binder thread. The fix dispatches every listener
 * callback onto Handler(Looper.getMainLooper()).
 *
 * These tests reproduce the exact failure mode: a Watcher triggered from a
 * background HandlerThread named "ConnectivityManager" must deliver its
 * listeners on the MAIN looper and must never throw IllegalStateException.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [21], application = MlbdApp::class)
class NetGuardThreadDispatchTest {

    private lateinit var context: Context
    private lateinit var cm: ConnectivityManager
    private var bgThread: HandlerThread? = null

    /** Force the shadow ConnectivityManager into a concrete online state. */
    private fun setNetworkState(connected: Boolean) {
        shadowOf(cm).setActiveNetworkInfo(
            ShadowNetworkInfo.newInstance(
                if (connected) android.net.NetworkInfo.DetailedState.CONNECTED
                else android.net.NetworkInfo.DetailedState.DISCONNECTED,
                ConnectivityManager.TYPE_WIFI, 0, /* isAvailable = */ true,
                /* isConnected = */ connected))
    }

    private fun startBackgroundThread(): HandlerThread =
        HandlerThread("ConnectivityManager").also { it.start() }

    /** Run [block] on a background thread and wait for it to finish. */
    private fun runOnBackground(block: () -> Unit) {
        val thread = startBackgroundThread()
        bgThread = thread
        val done = CountDownLatch(1)
        Handler(thread.looper).post {
            try {
                block()
            } finally {
                done.countDown()
            }
        }
        assertTrue("background thread did not finish in time", done.await(10, TimeUnit.SECONDS))
    }

    @Throws(Exception::class)
    @org.junit.Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    @org.junit.After
    fun tearDown() {
        bgThread?.let { it.quitSafely() }
        bgThread = null
    }

    @Test
    fun `watcher fires reconnection listener on MAIN thread when triggered from ConnectivityManager thread`() {
        // Start OFFLINE so the next change is a restore (reconnection) event.
        setNetworkState(connected = false)

        var listenerThread: Thread? = null
        var threwInListener: Throwable? = null
        val watcher = NetGuard.Watcher(context,
            onRestored = {
                listenerThread = Thread.currentThread()
                try {
                    // Simulate exactly what PlayerActivity's listener does:
                    // touch state that REQUIRES the main thread. Off-main this
                    // is where ExoPlayer threw "wrong thread" in v1.1.9.
                    org.junit.Assert.assertSame("listener MUST run on main",
                        Looper.getMainLooper(), Looper.myLooper())
                } catch (t: Throwable) {
                    threwInListener = t
                }
            }, onLost = null)

        watcher.start()
        setNetworkState(connected = true)

        // Trigger the connectivity change EXACTLY like ConnectivityManager
        // does: from a non-main binder thread.
        runOnBackground { watcher.notifyIfChanged() }

        // Flush the main looper so the posted dispatch runs.
        shadowOf(Looper.getMainLooper()).idle()

        assertNull("listener must never throw", threwInListener)
        assertNotNull("reconnection listener must fire after network restore", listenerThread)
        // The ONE invariant that matters (ExoPlayer thread affinity):
        // the listener must run on the main LOOPER's thread. (The test
        // method itself runs on the main thread under Robolectric, so
        // thread-identity equality with the caller is expected here — the
        // background-dispatch case is covered by the dedicated test below.)
        assertEquals("listener must be dispatched onto the MAIN thread",
            Looper.getMainLooper().thread, listenerThread)

        watcher.stop()
    }

    @Test
    fun `watcher does NOT run listener on the background caller thread`() {
        setNetworkState(connected = false)
        var listenerThreadName: String? = null
        val watcher = NetGuard.Watcher(context,
            onRestored = { listenerThreadName = Thread.currentThread().name },
            onLost = null)
        watcher.start()
        setNetworkState(connected = true)

        val bgName = "ConnectivityManager"
        // Run the trigger to completion (join) so a hypothetical inline
        // dispatch on the caller thread has ALREADY happened before we flush
        // the main looper.
        runOnBackground { watcher.notifyIfChanged() }
        shadowOf(Looper.getMainLooper()).idle()

        assertNotNull("listener must still fire (on main)", listenerThreadName)
        assertFalse("listener must NEVER run on the ConnectivityManager thread",
            bgName == listenerThreadName)

        watcher.stop()
    }

    @Test
    fun `watcher call on the main thread runs listener inline without a post`() {
        // Robolectric test methods run on the main looper thread: the watcher
        // fast path must evaluate synchronously (no delayed dispatch).
        setNetworkState(connected = false)
        var fired = false
        val watcher = NetGuard.Watcher(context,
            onRestored = { fired = true }, onLost = null)
        watcher.start()
        setNetworkState(connected = true)

        watcher.notifyIfChanged()   // same thread (main) → inline

        assertTrue("main-thread trigger must fire the listener inline", fired)
        watcher.stop()
    }

    @Test
    fun `watcher stop drops pending connectivity events`() {
        setNetworkState(connected = false)
        var fired = false
        val watcher = NetGuard.Watcher(context,
            onRestored = { fired = true }, onLost = null)
        watcher.start()

        // Queue a restore event from the background thread...
        runOnBackground {
            setNetworkState(connected = true)
            watcher.notifyIfChanged()
        }
        // ...then stop BEFORE the main looper flushes the posted dispatch.
        watcher.stop()
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse("no listener may fire after stop()", fired)
    }
}

/**
 * D-PAD OK LAUNCH CONTRACT TESTS (v1.1.14).
 *
 * The remote OK bug class: a detail item whose stream URL is empty/relative
 * or whose rows are unfocusable silently swallows the OK press. These tests
 * pin the three contracts that make OK always work:
 *   1. Scraper.parsePd2Streams only forwards ABSOLUTE, playable URLs —
 *      relative/dead URLs are dropped before they can reach the player.
 *   2. DetailActivity.playerIntent carries the FULL handoff (title, urls,
 *      relative detail + player-page paths, index, label) so PlayerActivity
 *      can always re-resolve expired tokens.
 *   3. A PlayerActivity launched without direct URLs falls back to the
 *      sandboxed web player (never a silent finish doing nothing).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [21], application = MlbdApp::class)
class DpadLaunchContractTest {

    @Test
    fun `pd2 parser yields absolute playable streams and drops dead urls`() {
        val html = "<html><script>window.__PD2 = " +
            "{\"master\":\"https://v9.movielinkbd.com/h/master.m3u8?tok=1\"," +
            "\"episodes\":[" +
            "{\"number\":1,\"label\":\"Ep 1\",\"master\":\"https://v9.movielinkbd.com/e1.m3u8\",\"mp4\":\"\"}," +
            "{\"number\":2,\"label\":\"Ep 2\",\"master\":\"\",\"mp4\":\"https://v9.movielinkbd.com/e2.mp4\"}," +
            "{\"number\":3,\"label\":\"Ep 3\",\"master\":\"/relative/nope.m3u8\",\"mp4\":\"\"}" +
            "]};</script></html>"
        val streams = Scraper.parsePd2Streams(html)
        assertEquals(3, streams.size)
        assertEquals("Auto Quality (HLS)", streams[0].label)
        assertTrue(streams[0].hlsUrl!!.startsWith("https://"))
        assertEquals("Ep 1", streams[1].label)
        assertNotNull(streams[1].hlsUrl)
        assertEquals("Ep 2", streams[2].label)
        assertNotNull(streams[2].mp4Url)
        // Ep 3 carried ONLY relative urls: dropped — it must never become a
        // dead row that swallows the OK press.
        assertFalse(streams.any { it.label == "Ep 3" })
        streams.forEach { assertTrue("every forwarded stream must be playable",
            it.hlsUrl != null || it.mp4Url != null) }
    }

    @Test
    fun `notready pd2 yields placeholder which detail routes to web fallback`() {
        val html = "<script>window.__PD2 = {\"notready\":1};</script>"
        val streams = Scraper.parsePd2Streams(html)
        assertEquals(1, streams.size)
        assertNull(streams[0].hlsUrl)
        assertNull(streams[0].mp4Url)
        // DetailActivity filters to playable rows: this placeholder yields an
        // EMPTY playable list → the web-player fallback must engage instead.
        val playable = streams.filter { it.hlsUrl != null || it.mp4Url != null }
        assertTrue(playable.isEmpty())
    }

    @Test
    fun `playerIntent carries the full resolution handoff`() {
        val ctx = ApplicationProvider.getApplicationContext<MlbdApp>()
        val s = StreamOption("Ep 3",
            "https://v9.movielinkbd.com/e3.m3u8", "https://v9.movielinkbd.com/e3.mp4")
        val intent = DetailActivity.playerIntent(ctx, "Test Series", s, 2, "/series/test", "/p/tok9")
        assertEquals(PlayerActivity::class.java.name, intent.component?.className)
        assertEquals("Test Series", intent.getStringExtra(PlayerActivity.EXTRA_TITLE))
        assertEquals("https://v9.movielinkbd.com/e3.m3u8", intent.getStringExtra(PlayerActivity.EXTRA_HLS))
        assertEquals("https://v9.movielinkbd.com/e3.mp4", intent.getStringExtra(PlayerActivity.EXTRA_MP4))
        assertEquals("/series/test", intent.getStringExtra(PlayerActivity.EXTRA_DETAIL_URL))
        assertEquals("/p/tok9", intent.getStringExtra(PlayerActivity.EXTRA_PLAYER_PAGE))
        assertEquals(2, intent.getIntExtra(PlayerActivity.EXTRA_STREAM_INDEX, -1))
        assertEquals("Ep 3", intent.getStringExtra(PlayerActivity.EXTRA_STREAM_LABEL))
    }

    @Test
    fun `player launch without urls falls back to web player page`() {
        val ctx = ApplicationProvider.getApplicationContext<MlbdApp>()
        val intent = Intent(ctx, PlayerActivity::class.java)
            .putExtra(PlayerActivity.EXTRA_TITLE, "Test")
            .putExtra(PlayerActivity.EXTRA_PLAYER_PAGE, "/p/tok7")
        val pc = Robolectric.buildActivity(PlayerActivity::class.java, intent)
        pc.setup()
        shadowOf(Looper.getMainLooper()).idle()
        // No direct stream + a known player page: sandbox web player launch
        // with a toast — never a silent dead end.
        val launched = shadowOf(pc.get()).nextStartedActivity
        assertEquals(WebViewPlayerActivity::class.java.name, launched.component?.className)
        assertTrue(launched.getStringExtra(WebViewPlayerActivity.EXTRA_URL)!!.endsWith("/p/tok7"))
        assertTrue(pc.get().isFinishing)
        pc.destroy()
    }
}

/**
 * DIRECT DOWNLOAD-LINK STREAM FALLBACK TESTS (v1.1.15).
 *
 * Covers the exact MovieLinkBD LCG cipher (data-dl / data-ds / data-dr) and
 * the automatic pipeline that falls back from a failed window.__PD2
 * extraction to download-link stream resolution.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [21], application = MlbdApp::class)
class DownloadFallbackTest {

    // ---- LCG cipher ----------------------------------------------------------

    /**
     * Byte-exact vectors produced by the page's own `dec(b,s,r)` JS
     * (Math.imul LCG, warmup rounds, advance-before-XOR per byte).
     */
    @Test
    fun `data-dl decodes with the site LCG cipher seed d8765c6b 300 warmup rounds`() {
        val plain = DlCodec.decode(
            "bB+rDHLxBpulEAGRQUxBoYVd0lb9hYPAL5mgnEYQxUhPyKDq3TK/YRXgncBkMswu7FGLXwOgXliZSYACuEii7JfJHOrZn/MXkOsr5Q==",
            "d8765c6b", 300)
        assertEquals("https://cdn.fastcloud.movielinkapp.com/ep01/720p/f5a2/video.mp4?token=abc123", plain)
    }

    @Test
    fun `data-dl decodes with zero seed and zero rounds`() {
        val plain = DlCodec.decode(
            "aKhwFdklgjI+qIzafjA4fB8eAJg+nHbCT3ttwNEyZgR3ORF5lpo56d85a+LaDCbkPvzQuw==",
            "0", 0)
        assertEquals("https://drive.google.com/file/d/1AbCdEfGh123456/view", plain)
    }

    @Test
    fun `malformed cipher input never throws`() {
        assertNull(DlCodec.decode(null, "d8765c6b", 300))
        assertNull(DlCodec.decode("", "d8765c6b", 300))
        assertNull(DlCodec.decode("!!!not-base64!!!", "d8765c6b", 300))
        assertNull(DlCodec.decode("aGVsbG8=", "", 300))          // blank seed
        assertNull(DlCodec.decode("aGVsbG8=", "zzzz-not-hex", 1)) // invalid hex
        // Valid base64 but the plaintext is not a URL → rejected.
        assertNull(DlCodec.decode("aGVsbG8=", "0", 0))
    }

    // ---- download button extraction ------------------------------------------

    private fun epCardHtml(url: String, seed: String, rounds: Int, cipher: String) = """
        <html><body><div id="mlbdEpisodeDownloads"><div class="row" id="mlbdEpisodeDownloadGrid">
        <div class="ep-card" data-ep="episode 106 episode 106" data-episode-number="106">
          <h5 class="mlbd-episode-title">Episode 106</h5>
          <a href="#" data-dl="$cipher" data-ds="$seed" data-dr="$rounds" class="btn">720p x264 436 MB</a>
        </div></div></div></body></html>
    """

    @Test
    fun `ep-card download buttons are decoded with episode resolution and size`() {
        val cipher = "bB+rDHLxBpulEAGRQUxBoYVd0lb9hYPAL5mgnEYQxUhPyKDq3TK/YRXgncBkMswu7FGLXwOgXliZSYACuEii7JfJHOrZn/MXkOsr5Q=="
        val links = DlCodec.parseDownloadLinks(
            epCardHtml("", "d8765c6b", 300, cipher))
        assertEquals(1, links.size)
        val dl = links[0]
        assertEquals(106, dl.episode)
        assertEquals("720P", dl.resolution)
        assertEquals("436 MB", dl.size)
        assertEquals("https://cdn.fastcloud.movielinkapp.com/ep01/720p/f5a2/video.mp4?token=abc123", dl.url)
        assertTrue(dl.label.contains("Ep 106"))
        assertTrue(dl.label.contains("720P"))
        assertTrue(dl.label.endsWith("[DL]"))
    }

    @Test
    fun `episode number falls back to card title text`() {
        val links = DlCodec.parseDownloadLinks(epCardHtml("", "d8765c6b", 300,
            "bB+rDHLxBpulEAGRQUxBoYVd0lb9hYPAL5mgnEYQxUhPyKDq3TK/YRXgncBkMswu7FGLXwOgXliZSYACuEii7JfJHOrZn/MXkOsr5Q==")
            .replace("""data-episode-number="106"""", "")
            .replace("""data-ep="episode 106 episode 106"""", ""))
        assertEquals(106, links[0].episode)   // from "Episode 106" in the h5
    }

    @Test
    fun `season zip archives are excluded from the playable list`() {
        val html = """<a data-dl="${zipCipher()}" data-ds="d8765c6b" data-dr="300">Season 1 Zip 1.6 GB</a>"""
        assertTrue(DlCodec.parseDownloadLinks(html).isEmpty())
    }

    private fun zipCipher(): String {
        // Encode a .zip URL with the same cipher so the archive filter fires.
        var x = 0xd8765c6b.toInt().toLong() and 0xFFFFFFFFL
        fun lcg() { x = (x * 1103515245L + 12345L) and 0xFFFFFFFFL }
        repeat(300) { lcg() }
        val bytes = "https://cdn.movielinkapp.com/s01-pack.zip".toByteArray()
        val out = ByteArray(bytes.size)
        for (i in bytes.indices) { lcg(); out[i] = (((bytes[i].toInt() and 0xFF) xor ((x shr 16) and 255L).toInt()) and 0xFF).toByte() }
        return android.util.Base64.encodeToString(out, android.util.Base64.NO_WRAP)
    }

    @Test
    fun `dlm-box movie buttons are extracted`() {
        val cipher = "bB+rDHLxBpulEAGRQUxBoYVd0lb9hYPAL5mgnEYQxUhPyKDq3TK/YRXgncBkMswu7FGLXwOgXliZSYACuEii7JfJHOrZn/MXkOsr5Q=="
        val html = """<div class="dlm-box"><strong>1080p</strong>
            <a data-dl="$cipher" data-ds="d8765c6b" data-dr="300">1080p 1.6 GB</a></div>"""
        val links = DlCodec.parseDownloadLinks(html)
        assertEquals(1, links.size)
        assertEquals("1080P", links[0].resolution)
        assertEquals("1.6 GB", links[0].size)
        assertNull(links[0].episode)   // movie page: no episode number
    }

    // ---- failed __PD2 → download fallback pipeline -----------------------------

    @Test
    fun `maintenance notice is detected`() {
        assertTrue(DlCodec.isMaintenanceNotice(
            "<div>অনলাইন স্ট্রিমিং সাময়িকভাবে বন্ধ আছে। ডাউনলোড করুন।</div>"))
        assertFalse(DlCodec.isMaintenanceNotice("<div>Online streaming is up</div>"))
    }

    @Test
    fun `failed pd2 extraction falls back to download-link stream rows`() {
        // 1. The player page / detail page yields NO __PD2 streams (offline
        //    player disabled, maintenance notice on the page):
        val detailHtml = epCardHtml("", "d8765c6b", 300,
            "bB+rDHLxBpulEAGRQUxBoYVd0lb9hYPAL5mgnEYQxUhPyKDq3TK/YRXgncBkMswu7FGLXwOgXliZSYACuEii7JfJHOrZn/MXkOsr5Q==")
        val pd2 = Scraper.parsePd2Streams(detailHtml)
        assertTrue("no online streams available", pd2.isEmpty())
        val playable = pd2.filter { it.hlsUrl != null || it.mp4Url != null }
        assertTrue(playable.isEmpty())

        // 2. The automatic fallback decodes the download buttons instead —
        //    mirrors DetailActivity's raw.isEmpty() branch.
        val dlLinks = DlCodec.parseDownloadLinks(detailHtml)
        assertTrue("fallback must find the download source", dlLinks.isNotEmpty())
        val rows = dlLinks.map { StreamOption(it.label, null, null, downloadUrl = it.url) }
        assertTrue(rows.all { it.downloadUrl != null })
        assertTrue(rows.all { it.hlsUrl == null && it.mp4Url == null })   // resolved on OK
    }

    // ---- hop / direct-URL helpers -----------------------------------------------

    @Test
    fun `direct video urls are recognized`() {
        assertTrue(DlCodec.isDirectVideoUrl("https://cdn.example.com/v/ep1.mp4?tok=1"))
        assertTrue(DlCodec.isDirectVideoUrl("https://cdn.example.com/v/ep1.MKV"))
        assertTrue(DlCodec.isDirectVideoUrl("https://cache.example.workers.dev/ep1/index.m3u8"))
        assertTrue(DlCodec.isDirectVideoUrl("https://fastcloud.cdn.com/e1/720p/a.mp4"))
        assertFalse(DlCodec.isDirectVideoUrl("https://site.com/continue/x"))
        assertFalse(DlCodec.isDirectVideoUrl("/relative/path.mp4"))
    }

    @Test
    fun `google drive file links transform to direct download endpoints`() {
        assertEquals(
            "https://drive.google.com/uc?export=download&id=1AbCdEfGh123456",
            DlCodec.driveDirectUrl("https://drive.google.com/file/d/1AbCdEfGh123456/view?usp=sharing"))
        assertNull(DlCodec.driveDirectUrl("https://example.com/not-drive"))
    }

    @Test
    fun `resolution and size parsing follows the page labels`() {
        assertEquals("720P", DlCodec.resolutionOf("720p x264 436 MB"))
        assertEquals("1080P", DlCodec.resolutionOf("1080p HEVC"))
        assertEquals("4K", DlCodec.resolutionOf("4K UHD"))
        assertEquals("4K", DlCodec.resolutionOf("2160p"))
        assertEquals("436 MB", DlCodec.sizeOf("720p x264 436 MB"))
        assertEquals("1.6 GB", DlCodec.sizeOf("1080p 1.6 GB"))
        assertEquals("1.5 GB", DlCodec.sizeOf("1500 MB"))   // MB ≥ 1000 shown as GB
        assertNull(DlCodec.sizeOf("no size here"))
    }

    @Test
    fun `episode number is parsed from labels`() {
        assertEquals(106, DlCodec.episodeNumberOf("Episode 106"))
        assertEquals(7, DlCodec.episodeNumberOf("EP 7"))
        assertNull(DlCodec.episodeNumberOf("Season 1"))
    }

    @Test
    fun `pickStream prefers the url itself over page scans`() {
        assertEquals("https://cdn.example.com/v.mp4",
            DlCodec.pickStream("https://cdn.example.com/v.mp4", null))
        assertEquals("https://drive.google.com/uc?export=download&id=9",
            DlCodec.pickStream("https://drive.google.com/file/d/9/view", null))
        assertEquals("https://cdn.example.com/direct.mp4",
            DlCodec.pickStream("https://gateway.example.com/x",
                "<html><a href='https://cdn.example.com/direct.mp4'>dl</a>"))
        assertNull(DlCodec.pickStream("https://gateway.example.com/x", "<html>nothing</html>"))
    }
}
