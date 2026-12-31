package com.mlbd.tv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.mlbd.tv.R
import com.mlbd.tv.data.DlCodec
import com.mlbd.tv.data.Net
import com.mlbd.tv.data.NetGuard
import com.mlbd.tv.data.Resolver
import com.mlbd.tv.data.Scraper
import com.mlbd.tv.data.StreamOption
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Detail screen: meta + primary Play button + "Watch Online" stream list
 * parsed from the embedded /p/<token> player page (window.__PD2 JSON →
 * per-episode HLS/MP4 options).
 *
 * D-PAD / OK CONTRACT (v1.1.14 — "OK never does nothing"):
 *  - On load, the PRIMARY [btnPlay] auto-focuses: one OK press plays at once.
 *  - The first playable stream row also receives focus (OK plays it too).
 *  - Every stream row handles BOTH setOnClickListener and
 *    KEYCODE_DPAD_CENTER / KEYCODE_ENTER (ACTION_UP) — see [dpadOkClick].
 *  - If no direct stream resolves, OK falls back to the sandboxed
 *    WebViewPlayerActivity with a brief toast — never a dead screen.
 *  - If nothing at all is playable, the status line becomes a focusable
 *    Retry so the D-pad always has a target.
 *
 * Offline resilience: the whole detail fetch + player-page scrape is bounded
 * by the shared 20s budget; failures route to a reconnecting status line with
 * a D-pad focusable Retry, and the NetGuard watcher auto-reloads this screen
 * the moment connectivity returns. Never crashes, never spins forever.
 */
class DetailActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_TITLE = "title"
        const val EXTRA_POSTER = "poster"

        /**
         * SINGLE SOURCE OF TRUTH for the Detail → Player handoff (covered by
         * unit tests): title + chosen stream URLs + the full re-resolution
         * context (relative detail path, relative /p/<token> player page,
         * chosen index + label) so PlayerActivity can silently re-resolve
         * expired tokens mid-playback.
         */
        fun playerIntent(
            ctx: Context,
            title: String,
            stream: StreamOption,
            index: Int,
            detailUrl: String,
            playerPagePath: String?
        ): Intent = Intent(ctx, PlayerActivity::class.java)
            .putExtra(PlayerActivity.EXTRA_TITLE, title)
            .putExtra(PlayerActivity.EXTRA_HLS, stream.hlsUrl)
            .putExtra(PlayerActivity.EXTRA_MP4, stream.mp4Url)
            .putExtra(PlayerActivity.EXTRA_DETAIL_URL, detailUrl)
            .putExtra(PlayerActivity.EXTRA_PLAYER_PAGE, playerPagePath ?: "")
            .putExtra(PlayerActivity.EXTRA_STREAM_INDEX, index)
            .putExtra(PlayerActivity.EXTRA_STREAM_LABEL, stream.label)
    }

    private lateinit var streamList: RecyclerView
    private lateinit var statusText: TextView
    private lateinit var btnPlay: Button

    private var detailUrl: String = ""

    // Resolved handoff state (drives btnPlay + the stream rows)
    private var streams: List<StreamOption> = emptyList()   // playable rows only
    private var playerPagePath: String? = null               // relative /p/<token>
    private var resolvedTitle: String = ""

    // ---- offline / bounded-timeout layer ------------------------------------
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var watcher: NetGuard.Watcher? = null
    private val timeoutUpgrade = Runnable {
        // 20s budget gone: D-pad focusable Retry instead of an endless spinner.
        showStatusError("Connection timed out — Press OK to Retry")
    }

    private fun showWaiting(text: String) {
        statusText.text = text
        statusText.visibility = View.VISIBLE
        statusText.isFocusable = false
        statusText.isClickable = false
        statusText.setOnClickListener(null)
        uiHandler.removeCallbacks(timeoutUpgrade)
        uiHandler.postDelayed(timeoutUpgrade, NetGuard.LOADING_TIMEOUT_MS)
    }

    /** Terminal state: focusable Retry; reconnect auto-runs [loadDetail]. */
    private fun showStatusError(text: String) {
        uiHandler.removeCallbacks(timeoutUpgrade)
        statusText.text = text
        statusText.visibility = View.VISIBLE
        statusText.isFocusable = true
        statusText.isClickable = true
        statusText.setOnClickListener { loadDetail() }
        statusText.requestFocus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_detail)

        detailUrl = intent.getStringExtra(EXTRA_URL) ?: finish().let { return }
        val title = intent.getStringExtra(EXTRA_TITLE) ?: ""
        val poster = intent.getStringExtra(EXTRA_POSTER)

        findViewById<TextView>(R.id.detailTitle).text = title
        findViewById<ImageView>(R.id.detailPoster).load(poster) {
            crossfade(true)
            size(400, 600)   // bounded decode
        }
        streamList = findViewById(R.id.streamList)
        statusText = findViewById(R.id.statusText)
        btnPlay = findViewById(R.id.btnPlay)
        streamList.layoutManager = LinearLayoutManager(this)
        streamList.itemAnimator = null

        loadDetail()

        // Watcher: auto-reload the detail screen the moment connectivity
        // returns (whether we are mid-load or parked on the Retry state).
        watcher = NetGuard.Watcher(this, onRestored = {
            if (statusText.visibility == View.VISIBLE) loadDetail()
        }).also { it.start() }
    }

    private fun loadDetail() {
        showWaiting("Fetching streams…")
        lifecycleScope.launch {
            try {
                // detailUrl is stored RELATIVE (survives domain rotation); it is
                // re-rooted onto the current active mirror at request time, and
                // getHtmlSmart silently recovers expired sessions/hosts. The
                // whole fetch+parse is bounded by the shared 20s timeout.
                val url = Net.absolutizeActive(detailUrl)
                val html = withTimeoutOrNull(NetGuard.LOADING_TIMEOUT_MS) {
                    Net.getHtmlSmart(url, referer = Net.activeBase)
                }
                if (html == null) {
                    if (!NetGuard.isOnline(applicationContext)) {
                        showWaiting("No internet connection — waiting to reconnect…")
                    } else {
                        showStatusError("Connection timed out — Press OK to Retry")
                    }
                    return@launch
                }
                uiHandler.removeCallbacks(timeoutUpgrade)
                renderDetail(html, url)
            } catch (e: Exception) {
                // A bad page / timeout must never crash the detail screen.
                if (Net.isTransientNetworkError(e) || !NetGuard.isOnline(applicationContext)) {
                    showWaiting("No internet connection — waiting to reconnect…")
                } else {
                    showStatusError("Connection timed out — Press OK to Retry (${e.message ?: e.javaClass.simpleName})")
                }
            }
        }
    }

    // ---- D-pad launch handlers ----------------------------------------------

    /** Launch PlayerActivity for a resolved stream row (or the primary Play). */
    private fun launchStream(s: StreamOption) {
        val idx = streams.indexOf(s).coerceAtLeast(0)
        startActivity(playerIntent(this, resolvedTitle, s, idx, detailUrl, playerPagePath))
    }

    /**
     * v1.1.15 Direct Download-Link fallback: a row whose only URL is a
     * decoded download/gateway link is resolved to a DIRECT video URL here
     * (bounded by the shared 20s budget, with a spinner on the status line),
     * then handed to PlayerActivity like any other stream. On failure the
     * web player remains the last resort — the OK press never dies silently.
     */
    private fun launchDownloadSource(s: StreamOption) {
        val dlUrl = s.downloadUrl ?: return launchStream(s)
        showWaiting("Resolving download source…")
        lifecycleScope.launch {
            val referer = Net.absolutizeActive(detailUrl)
            val resolved = withTimeoutOrNull(NetGuard.LOADING_TIMEOUT_MS) {
                Resolver.resolveDownloadStream(
                    com.mlbd.tv.data.DownloadLink(s.label, null, null, null, dlUrl), referer)
            }
            if (resolved != null) {
                statusText.visibility = View.GONE
                val idx = streams.indexOf(s).coerceAtLeast(0)
                startActivity(playerIntent(this@DetailActivity, resolvedTitle, resolved,
                    idx, detailUrl, playerPagePath))
            } else {
                showStatusError("Download source unavailable — Press OK to Retry")
            }
        }
    }

    private fun onStreamClicked(s: StreamOption) {
        if (s.downloadUrl != null && s.hlsUrl == null && s.mp4Url == null) launchDownloadSource(s)
        else launchStream(s)
    }

    /** Sandbox WebView fallback when no direct stream could be extracted. */
    private fun openWebPlayer() {
        val path = playerPagePath ?: return
        Toast.makeText(this, getString(R.string.no_direct_stream), Toast.LENGTH_SHORT).show()
        startActivity(Intent(this, WebViewPlayerActivity::class.java)
            .putExtra(WebViewPlayerActivity.EXTRA_URL, Net.absolutizeActive(path))
            .putExtra(WebViewPlayerActivity.EXTRA_TITLE, resolvedTitle))
    }

    /**
     * Explicit first-row focus. RecyclerView.requestFocus() alone can park
     * focus on the CONTAINER (which has no click handling — the first OK
     * press would die silently), so walk the laid-out children and focus the
     * first enabled row; the container is only the last resort.
     */
    private fun focusFirstPlayableRow() {
        streamList.post {
            if (isFinishing || isDestroyed) return@post
            for (i in 0 until streamList.childCount) {
                val child = streamList.getChildAt(i)
                if (child != null && child.visibility == View.VISIBLE &&
                    child.isFocusable && child.isEnabled) {
                    child.requestFocus()
                    return@post
                }
            }
            val vh = streamList.findViewHolderForAdapterPosition(0)
            if (vh?.itemView?.isFocusable == true && vh.itemView.isEnabled) {
                vh.itemView.requestFocus()
            } else {
                streamList.requestFocus()
            }
        }
    }

    private suspend fun renderDetail(html: String, pageUrl: String) {
        val info = Scraper.parseDetail(html, pageUrl)

        var raw = emptyList<StreamOption>()
        var note: String? = null
        val playerUrl = info.iframeUrl
        if (playerUrl != null) {
            // /p/<token> fetch is a network call too: keep it inside the
            // same 20s budget (null → empty, no crash, no endless wait).
            raw = withTimeoutOrNull(NetGuard.LOADING_TIMEOUT_MS) {
                Scraper.parseStreams(pageUrl, playerUrl, referer = pageUrl)
            } ?: emptyList()
        }
        if (raw.isEmpty()) raw = Scraper.fallbackStreamsPublic(html)

        // v1.1.15 AUTOMATIC DOWNLOAD-LINK FALLBACK: when the online player is
        // unavailable (no iframe#mlbdHdFrame), disabled ("অনলাইন স্ট্রিমিং
        // সাময়িকভাবে বন্ধ" maintenance notice), or extraction failed, the
        // decoded episode/movie download buttons become playable rows. The
        // user can also ALWAYS reach them for manual 720p/1080p selection.
        val dlLinks = DlCodec.parseDownloadLinks(html)
        if (raw.isEmpty() && dlLinks.isNotEmpty()) {
            // Automatic fallback: player unavailable/disabled/failed.
            raw = dlLinks.map { StreamOption(it.label, null, null, downloadUrl = it.url) }
        } else if (raw.isNotEmpty() && dlLinks.isNotEmpty()) {
            // Manual source picker: offer up to 12 download rows after the
            // normal stream rows (720p/1080p selection from DetailActivity).
            raw = raw + dlLinks.take(12).map { StreamOption(it.label, null, null, downloadUrl = it.url) }
        }

        // Only rows carrying a REAL url may render — the "Not ready yet" /
        // "Open web player" placeholders (null urls) must never become dead,
        // unfocusable list rows that swallow the OK press.
        streams = raw.filter { it.hlsUrl != null || it.mp4Url != null || it.downloadUrl != null }
        if (streams.isEmpty() && playerUrl == null) {
            note = getString(R.string.error_no_streams) + " (no player found on this page)"
        }

        findViewById<TextView>(R.id.detailMeta).text =
            (info.meta.joinToString(" · ").ifBlank { "" } + "\n" + info.description.orEmpty()).trim()

        statusText.visibility = View.GONE
        resolvedTitle = info.title
        playerPagePath = playerUrl

        when {
            streams.isNotEmpty() -> {
                // Primary Play button plays the first (Auto Quality / Ep 1)
                // stream immediately; rows handle their own D-pad OK.
                btnPlay.visibility = View.VISIBLE
                btnPlay.text = "▶  Play"
                btnPlay.setOnClickListener { onStreamClicked(streams[0]) }
                streamList.adapter = StreamsAdapter(streams) { s -> onStreamClicked(s) }
                // D-pad contract: the primary button owns focus first (one OK
                // press plays), the first playable row is focused as backup.
                btnPlay.requestFocus()
                focusFirstPlayableRow()
            }
            // Direct extraction failed but the page HAS a player: OK opens
            // the sandboxed web player instead of doing nothing.
            playerUrl != null -> {
                btnPlay.visibility = View.VISIBLE
                btnPlay.text = "▶  Open Web Player"
                btnPlay.setOnClickListener { openWebPlayer() }
                streamList.adapter = StreamsAdapter(
                    listOf(StreamOption("Open Embedded Web Player", null, null)),
                    allowDisabledClick = true
                ) { _ -> openWebPlayer() }
                Toast.makeText(this, getString(R.string.no_direct_stream), Toast.LENGTH_SHORT).show()
                btnPlay.requestFocus()
                focusFirstPlayableRow()
            }
            // NOTHING playable and no player: focusable Retry, never a dead
            // screen (the old code hid the status and left focus nowhere).
            else -> showStatusError(note ?: getString(R.string.error_no_streams) +
                " — Press OK to Retry")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        watcher?.stop()
        watcher = null
        uiHandler.removeCallbacksAndMessages(null)
    }
}
