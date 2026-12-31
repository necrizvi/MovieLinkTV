package com.mlbd.tv.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.mlbd.tv.R
import com.mlbd.tv.data.Net
import com.mlbd.tv.data.NetGuard
import com.mlbd.tv.data.Playlist
import com.mlbd.tv.data.PlaylistData
import com.mlbd.tv.data.Resolver
import com.mlbd.tv.data.Scraper
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Detail screen: meta + "Watch Online" stream list parsed from the embedded
 * /p/<token> player page (window.__PD2 JSON → per-episode HLS/MP4 options).
 *
 * v1.1.12: the COMPLETE ordered episode playlist (EP 1 … EP 118+ / NEW, with
 * quality variants, audio-language tags and subtitle tracks) is extracted
 * here and handed to PlayerActivity WHOLE via EXTRA_PLAYLIST_JSON, so episode
 * switching happens inside the player and never bounces back to this screen.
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
    }

    private lateinit var streamList: RecyclerView
    private lateinit var statusText: TextView

    private var detailUrl: String = ""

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

    private suspend fun renderDetail(html: String, pageUrl: String) {
        val info = Scraper.parseDetail(html, pageUrl)
        val playerUrl = info.iframeUrl

        // v1.1.12: the COMPLETE ordered episode list comes from the /p/<token>
        // page's window.__PD2 (EP 1 … EP 118+, quality variants, audio tags,
        // subtitle tracks). It is handed to PlayerActivity whole so users can
        // switch episodes without ever leaving the player.
        var playlist: PlaylistData = if (playerUrl != null) {
            withTimeoutOrNull(NetGuard.LOADING_TIMEOUT_MS) {
                Playlist.fetch(pageUrl, playerUrl, referer = pageUrl)
            } ?: PlaylistData(emptyList())
        } else {
            PlaylistData(emptyList())
        }

        var streams = emptyList<com.mlbd.tv.data.StreamOption>()
        var note: String? = null

        if (playlist.episodes.isEmpty() && playlist.masterUrl == null) {
            // __PD2 missing/empty: legacy per-episode scrape + direct-URL fallback.
            if (playerUrl != null) {
                streams = withTimeoutOrNull(NetGuard.LOADING_TIMEOUT_MS) {
                    Scraper.parseStreams(pageUrl, playerUrl, referer = pageUrl)
                } ?: emptyList()
            }
            if (streams.isEmpty()) streams = Scraper.fallbackStreamsPublic(html)
            if (streams.isEmpty()) {
                note = getString(R.string.error_no_streams) +
                    (if (playerUrl == null) " (no player found on this page)" else "")
            } else {
                playlist = Playlist.fromStreams(streams)
            }
        } else {
            streams = playlist.toStreamOptions()
        }

        findViewById<TextView>(R.id.detailMeta).text =
            (info.meta.joinToString(" · ").ifBlank { "" } + "\n" + info.description.orEmpty()).trim()

        statusText.visibility = View.GONE
        when {
            streams.isNotEmpty() -> {
                // Fresh tokenized URLs are resolved right now, at click time —
                // but the player ALSO gets the full playlist JSON + the active
                // index (+ the relative detail/player-page paths) so it can
                // switch episodes in-place and silently re-resolve everything
                // if tokens expire mid-playback.
                streamList.adapter = StreamsAdapter(streams) { s ->
                    val idx = streams.indexOf(s)
                    val (epIdx, preferMaster) = Playlist.activeIndexFor(idx, playlist)
                    startActivity(Intent(this@DetailActivity, PlayerActivity::class.java)
                        .putExtra(PlayerActivity.EXTRA_TITLE, info.title)
                        .putExtra(PlayerActivity.EXTRA_HLS, s.hlsUrl)
                        .putExtra(PlayerActivity.EXTRA_MP4, s.mp4Url)
                        .putExtra(PlayerActivity.EXTRA_DETAIL_URL, detailUrl)
                        .putExtra(PlayerActivity.EXTRA_PLAYER_PAGE, playerUrl ?: "")
                        .putExtra(PlayerActivity.EXTRA_STREAM_INDEX, idx)
                        .putExtra(PlayerActivity.EXTRA_STREAM_LABEL, s.label)
                        .putExtra(PlayerActivity.EXTRA_PLAYLIST_JSON, Playlist.toJson(playlist, epIdx))
                        .putExtra(PlayerActivity.EXTRA_PLAYLIST_INDEX, epIdx)
                        .putExtra(PlayerActivity.EXTRA_PREFER_MASTER, preferMaster))
                }
                streamList.post { streamList.requestFocus() }
            }
            // Host serves video via JS-decrypted web player: sandboxed WebView.
            playerUrl != null -> {
                streamList.adapter = StreamsAdapter(
                    listOf(com.mlbd.tv.data.StreamOption("Open Embedded Web Player", null, null)),
                    allowDisabledClick = true
                ) { _ ->
                    startActivity(Intent(this@DetailActivity, WebViewPlayerActivity::class.java)
                        .putExtra(WebViewPlayerActivity.EXTRA_URL, Net.absolutizeActive(playerUrl))
                        .putExtra(WebViewPlayerActivity.EXTRA_TITLE, info.title))
                }
                streamList.post { streamList.requestFocus() }
            }
            else -> statusText.text = note ?: getString(R.string.error_no_streams)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        watcher?.stop()
        watcher = null
        uiHandler.removeCallbacksAndMessages(null)
    }
}
