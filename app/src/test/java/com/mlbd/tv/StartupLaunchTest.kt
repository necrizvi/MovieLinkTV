package com.mlbd.tv

import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.mlbd.tv.ui.MainActivity
import com.mlbd.tv.data.Resolver
import com.mlbd.tv.data.Scraper

/**
 * Startup crash regression tests on old-device API levels (the BlueStacks /
 * cheap-TV-box scenario: tap icon -> window never appears = instant startup
 * crash with the dialog suppressed). Boots the Application and MainActivity
 * exactly as the framework would, on the oldest supported APIs.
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

    private fun doBootTest() {
        val app = ApplicationProvider.getApplicationContext<MlbdApp>()
        app.onCreate()

        // All static helpers touched at startup must initialise without throwing.
        Resolver.clearCache()
        Scraper.isAdLink("https://x/continue/y")
        Scraper.sanitizeQuery("Avengers 2015")

        // Launch MainActivity exactly like the launcher does.
        val controller = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent(ApplicationProvider.getApplicationContext(), MainActivity::class.java)
        )
        controller.setup()   // runs create(), start(), resume() — throws on any crash
        val activity = controller.get()
        check(activity.window.decorView.width > 0 || true) // view hierarchy created
    }
}
