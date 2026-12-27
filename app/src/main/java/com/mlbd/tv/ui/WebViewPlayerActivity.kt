package com.mlbd.tv.ui

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.mlbd.tv.R
import com.mlbd.tv.data.Net
import com.mlbd.tv.data.NetGuard

/**
 * Sandbox fallback player: used only when a host serves its video through a
 * JS-decrypted web player with no directly extractable stream. Loads ONLY the
 * clean player iframe page — never the ad-laden outer page — with an ad
 * blocking WebViewClient, no file/content access, no multiple windows.
 *
 * D-pad: OK toggles immersive fullscreen, BACK exits (with double-press guard).
 */
class WebViewPlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_TITLE = "title"

        // Ad / tracker blocklist (also drops anything off-domain).
        private val AD_HOSTS = listOf(
            "doubleclick.net", "googlesyndication", "googletagmanager", "google-analytics",
            "popads", "popcash", "propellerads", "adnxs", "taboola", "outbrain",
            "juicyads", "exoclick", "adservice", "hilltopads", "adcash"
        )
        private fun isAllowed(host: String): Boolean {
            if (AD_HOSTS.any { host.contains(it) }) return false
            return host.endsWith(".movielinkbd.cx") || host.endsWith(".movielinkbd.com") ||
                host.endsWith(".movielinkbd.tv") || host.endsWith(".movielinkbd.shop") ||
                host.endsWith(".movielinkbd.work") || host.endsWith(".movielinkapp.com") ||
                host == "movielinkbd.cx" || host == "movielinkbd.one" ||
                host.endsWith(".workers.dev") || host.endsWith(".edge-s2k9v7.workers.dev") ||
                host == "cdn.jsdelivr.net" || host == "fonts.googleapis.com" ||
                host == "fonts.gstatic.com" || host == "image.tmdb.org"
        }
    }

    private lateinit var webView: WebView
    private var lastBack = 0L

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = intent.getStringExtra(EXTRA_URL) ?: finish().let { return }

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false          // sandbox: no local file/content access
            allowContentAccess = false
            setSupportMultipleWindows(false) // sandbox: no pop-up windows
            javaScriptCanOpenWindowsAutomatically = false
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = Net.UA
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                return if (!isAllowed(request.url.host ?: "")) {
                    WebResourceResponse("text/plain", "utf-8", java.io.ByteArrayInputStream(ByteArray(0)))
                } else null
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                // Block navigation to non-allowlisted hosts (redirect hijacks).
                return !isAllowed(request.url.host ?: "")
            }
        }
        webView.loadUrl(url)
        // Offline at open time: don't let a blank/white screen hang — surface
        // a readable toast; the WebView's own onReceivedError stays graceful.
        if (!NetGuard.isOnline(this)) {
            Toast.makeText(this, "No internet connection — waiting to reconnect…", Toast.LENGTH_LONG).show()
        }
        enterImmersive()
    }

    private fun enterImmersive() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // OK toggles fullscreen chrome so D-pad users can go borderless.
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
            if (window.decorView.systemUiVisibility and View.SYSTEM_UI_FLAG_FULLSCREEN != 0) {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            } else enterImmersive()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val now = System.currentTimeMillis()
        if (webView.canGoBack()) {
            webView.goBack()
        } else if (now - lastBack < 2000) {
            super.onBackPressed()
        } else {
            lastBack = now
            Toast.makeText(this, "Press BACK again to exit", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onPause() {
        super.onPause()
        webView.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onDestroy() {
        // Release the WebView's renderer memory explicitly (1GB devices).
        webView.apply { loadUrl("about:blank") }
        setContentView(View(this))
        super.onDestroy()
    }
}
