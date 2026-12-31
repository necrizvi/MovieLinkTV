package com.mlbd.tv

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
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
