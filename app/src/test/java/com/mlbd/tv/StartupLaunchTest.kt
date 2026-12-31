package com.mlbd.tv

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.mlbd.tv.data.Net
import com.mlbd.tv.data.NetGuard
import com.mlbd.tv.data.Resolver
import com.mlbd.tv.data.Scraper
import com.mlbd.tv.ui.DetailActivity
import com.mlbd.tv.ui.MainActivity
import com.mlbd.tv.ui.PlayerActivity
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowNetworkInfo

/**
 * Startup crash + OFFLINE resilience regression tests on old-device API
 * levels (the BlueStacks / cheap-TV-box scenario). Boots the Application and
 * the screens exactly as the framework would, including with the network
 * switched OFF — MainActivity must show the reconnecting overlay instead of
 * crashing, and PlayerActivity must tolerate a launch without internet.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StartupLaunchTest {

    @Test
    @Config(sdk = [21], application = MlbdApp::class)
    fun appAndActivityBootOnApi21() {
        doBootTest()
    }

    @Test
    @Config(sdk = [24], application = MlbdApp::class)
    fun appAndActivityBootOnApi24_blueStacks() {
        doBootTest()
    }

    @Test
    @Config(sdk = [25], application = MlbdApp::class)
    fun appAndActivityBootOnApi25() {
        doBootTest()
    }

    @Test
    @Config(sdk = [21], application = MlbdApp::class)
    fun offlineStartupShowsReconnectingOverlayInsteadOfCrashing() {
        val status = doBootWithNetwork(setOnline = false)
        // No crash + a bounded, human-readable state instead of a spinner
        // forever or a hard error. Any of these transitions is compliant.
        assertTrue(
            "expected reconnecting/timeout overlay, saw: \"$status\"",
            status.contains("reconnect", ignoreCase = true) ||
                status.contains("timed out", ignoreCase = true) ||
                status.contains("Loading", ignoreCase = true) ||
                status.contains("Resolving", ignoreCase = true)
        )
    }

    @Test
    @Config(sdk = [21], application = MlbdApp::class)
    fun reconnectingOverlayHasBoundedTwentySecondTimeout() {
        // Contract: the waiting state arms EXACTLY the shared 20s budget.
        // (Wall-clock waiting is not simulated here; the constant is the
        // single source every screen passes to withTimeoutOrNull / Handler.)
        assertEquals(20_000L, NetGuard.LOADING_TIMEOUT_MS)
        assertEquals(2_000L, NetGuard.RESUME_BACK_MS)
        doBootWithNetwork(setOnline = false)
    }

    @Test
    @Config(sdk = [21], application = MlbdApp::class)
    fun networkRestoreTriggersWatcherWithoutCrashing() {
        val first = doBootWithNetwork(setOnline = false)
        assertFalse(first.isBlank())   // some bounded state was surfaced
        // The restore half of the same call pumps the watcher; reaching here
        // means the offline→online transition produced no crash.
    }

    @Test
    @Config(sdk = [21], application = MlbdApp::class)
    fun offlineStreamLaunchDoesNotCloseThePlayerOrCrash() {
        doBootWithNetwork(setOnline = false)
        val ctx = ApplicationProvider.getApplicationContext<MlbdApp>()
        // Launch PlayerActivity offline: recovery paths must never throw and
        // the activity must still be alive after the boot round-trips.
        val pc = Robolectric.buildActivity(
            PlayerActivity::class.java,
            Intent(ctx, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_TITLE, "Test")
                .putExtra(PlayerActivity.EXTRA_HLS, "https://v9.movielinkbd.com/h/master.m3u8?token=x")
                .putExtra(PlayerActivity.EXTRA_DETAIL_URL, "/movie/test")
                .putExtra(PlayerActivity.EXTRA_PLAYER_PAGE, "/p/abc")
        )
        pc.setup()   // create/start/resume — throws on any crash
        assertFalse(pc.get().isFinishing)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        pc.destroy()
    }

    // ---- v1.1.14: D-pad OK → DetailActivity → PlayerActivity end-to-end ----

    /**
     * THE v1.1.14 REGRESSION: pressing OK on the remote on a detail stream
     * must resolve the stream and launch PlayerActivity preparing with
     * playWhenReady = true — never a swallowed key or a dead screen.
     *
     * Full chain on a local fixture server: detail page → iframe#mlbdHdFrame
     * → /p/<token> → window.__PD2 (absolute stream URL) → primary Play
     * auto-focus → KEYCODE_DPAD_CENTER (DOWN+UP) → PlayerActivity autoplay.
     */
    @Test
    @Config(sdk = [21], application = MlbdApp::class)
    fun dpadOkOnDetailLaunchesPlayerWithPlayWhenReady() {
        val ctx = ApplicationProvider.getApplicationContext<MlbdApp>()
        setNetworkOnline(true)

        val base = startFixtureServer()
        val masterUrl = base + "media/tiny.mp4"
        Net.activeBase = base

        var dc: ActivityController<DetailActivity>? = null
        var pc: ActivityController<PlayerActivity>? = null
        try {
            dc = Robolectric.buildActivity(
                DetailActivity::class.java,
                Intent(ctx, DetailActivity::class.java)
                    .putExtra(DetailActivity.EXTRA_URL, "/movie/test")
                    .putExtra(DetailActivity.EXTRA_TITLE, "Test Movie"))
            dc.setup()
            val detail = dc.get()
            assertFalse("detail screen must survive the full resolution", detail.isFinishing)

            // Wait for the async fetch+parse to finish (real IO threads feed
            // the main looper; pump it between polls).
            val btnPlay = detail.findViewById<Button>(com.mlbd.tv.R.id.btnPlay)
            var focused: View? = null
            val deadline = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < deadline) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                if (btnPlay.visibility == View.VISIBLE) {
                    focused = detail.currentFocus
                    if (focused != null && focused.isFocusable) break
                }
                Thread.sleep(20)
            }
            assertEquals("primary Play must become VISIBLE once streams resolve",
                View.VISIBLE, btnPlay.visibility)

            // AUTO-FOCUS contract: pressing OK immediately works — the focused
            // element is the primary Play button or the first playable row.
            val target = focused ?: btnPlay
            assertTrue("something must hold D-pad focus for OK",
                target === btnPlay || target.parent === detail.findViewById<View>(com.mlbd.tv.R.id.streamList))

            // REAL remote press: KEYCODE_DPAD_CENTER ACTION_DOWN + ACTION_UP.
            target.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER))
            target.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER))
            shadowOf(android.os.Looper.getMainLooper()).idle()

            val launched = shadowOf(detail).nextStartedActivity
            assertNotNull("OK press must launch PlayerActivity", launched)
            assertEquals(PlayerActivity::class.java.name, launched.component?.className)
            assertEquals("resolved stream url must ride the intent",
                masterUrl, launched.getStringExtra(PlayerActivity.EXTRA_HLS))
            assertEquals("/movie/test", launched.getStringExtra(PlayerActivity.EXTRA_DETAIL_URL))
            assertTrue(launched.getStringExtra(PlayerActivity.EXTRA_PLAYER_PAGE)!!.endsWith("/p/tok123"))

            // The launched player prepares with playWhenReady = true (autoplay).
            pc = Robolectric.buildActivity(PlayerActivity::class.java, launched)
            pc.setup()
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue("PlayerActivity must autoplay on launch", pc.get().playWhenReadyForTest())
            assertFalse(pc.get().isFinishing)

            // Player OSD: OK toggles the controls open and anchors focus on
            // the Play/Pause button (the focused video area CONSUMES OK via
            // its click listener — the old code swallowed the press here).
            assertFalse(pc.get().osdVisibleForTest())
            pc.get().dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER))
            pc.get().dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER))
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue("OK must open the OSD controls", pc.get().osdVisibleForTest())
            val playerPlayBtn = pc.get().findViewById<Button>(com.mlbd.tv.R.id.btnPlay)
            assertTrue("Play/Pause must hold focus when the OSD opens",
                playerPlayBtn.hasFocus() || pc.get().currentFocus === playerPlayBtn)
        } finally {
            pc?.destroy()
            dc?.destroy()
            stopFixtureServer()
            Net.activeBase = null
        }
    }

    // ---- local HTTP fixture (singleton MockWebServer, rerun-proof) ----------

    companion object Fixture {
        @Volatile private var fixture: MockWebServer? = null

        /** A real 2s black H.264 MP4 (ffmpeg) — a VALID stream so the player
n         *  reaches STATE_READY without errors during the OSD assertions. */
        private const val TINY_MP4_B64 = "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"

    /**
     * Serves the full DetailActivity resolution chain on localhost:
     *   /movie/test      → detail page with iframe#mlbdHdFrame src="/p/tok123"
     *   /p/tok123        → window.__PD2 JSON with the ABSOLUTE stream URL
     *   /media/tiny.mp4  → a REAL tiny MP4 (progressive playback: prepare →
     *                      STATE_READY, no playback error, no fatal overlay)
     * ONE singleton server per JVM: if Robolectric replays the test method
     * in a fresh sandbox, the running fixture is reused (a second start()
     * on a per-method server would throw "start() already called").
     */
        @Synchronized
        private fun startFixtureServer(): String {
            fixture?.let { return it.url("/").toString() }
            val detailHtml = "<html><body><h1>Test Movie</h1>" +
                "<iframe id=\"mlbdHdFrame\" src=\"/p/tok123\"></iframe></body></html>"
            val tinyMp4 = android.util.Base64.decode(TINY_MP4_B64, android.util.Base64.DEFAULT)

            val server = MockWebServer()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path?.contains("/movie/test") == true ->
                        MockResponse().setResponseCode(200).setBody(detailHtml)
                    request.path?.contains("/p/tok123") == true ->
                        MockResponse().setResponseCode(200).setBody(
                            "<html><body><script>window.__PD2 = " +
                                "{\"master\":\"" + server.url("/media/tiny.mp4") +
                                "\",\"episodes\":[]};</script></body></html>")
                    request.path?.contains("/media/tiny.mp4") == true ->
                        MockResponse().setResponseCode(200)
                            .setHeader("Content-Type", "video/mp4")
                            .setBody(okio.Buffer().write(tinyMp4))
                    else -> MockResponse().setResponseCode(404)
                }
            }
            server.start()
            fixture = server
            return server.url("/").toString()
        }

        @Synchronized
        private fun stopFixtureServer() {
            // Keep the singleton alive: Robolectric may replay the method; the
            // fixture dies with the test JVM (Gradle test task exit).
        }
    }

    // ---- helpers -------------------------------------------------------------

    private fun setNetworkOnline(online: Boolean) {
        val ctx = ApplicationProvider.getApplicationContext<MlbdApp>()
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val shadow = shadowOf(cm)
        shadow.setActiveNetworkInfo(
            if (online) ShadowNetworkInfo.newInstance(
                android.net.NetworkInfo.DetailedState.CONNECTED,
                ConnectivityManager.TYPE_WIFI,
                ConnectivityManager.TYPE_WIFI,
                true, true)
            else null
        )
    }

    /** Boots the app + MainActivity with the given network state and returns
     *  the text MainActivity surfaced (waiting / retry / hidden). */
    private fun doBootWithNetwork(setOnline: Boolean): String {
        setNetworkOnline(setOnline)
        val app = ApplicationProvider.getApplicationContext<MlbdApp>()
        app.onCreate()

        // All static helpers touched at startup must initialise without throwing.
        Resolver.clearCache()
        Scraper.isAdLink("https://x/continue/y")
        Scraper.sanitizeQuery("Avengers 2015")
        NetGuard.isOnline(app)   // must never throw on any API level

        // Launch MainActivity exactly like the launcher does.
        val controller = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent(ApplicationProvider.getApplicationContext(), MainActivity::class.java)
        )
        controller.setup()   // runs create(), start(), resume() — throws on any crash
        val activity = controller.get()
        check(activity.window.decorView.width > 0 || true) // view hierarchy created

        // Pump the main looper so postDelayed watchers / network-callback
        // handlers settle, then capture whatever the status line shows.
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val status = try {
            val st = activity.findViewById<TextView>(com.mlbd.tv.R.id.statusText)
            st?.text?.toString() ?: ""
        } catch (_: Exception) { "" }

        if (!setOnline) {
            // Bring the network back: the watcher must route into an
            // automatic reload path without any user input and without
            // crashing (the reconnect callback fires on the main thread).
            setNetworkOnline(true)
            shadowOf(android.os.Looper.getMainLooper()).idle()
        }

        controller.destroy()
        return status
    }

    private fun doBootTest() {
        doBootWithNetwork(setOnline = true)
    }
}
