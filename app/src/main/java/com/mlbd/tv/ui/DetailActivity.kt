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
import com.mlbd.tv.data.Resolver
import com.mlbd.tv.data.Scraper
import kotlinx.coroutines.launch

/**
 * Detail screen: meta + "Watch Online" stream list parsed from the embedded
 * /p/<token> player page (window.__PD2 JSON → per-episode HLS/MP4 options).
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
    }

    private fun loadDetail() {
        statusText.visibility = View.VISIBLE
        statusText.isFocusable = false
        statusText.text = "Fetching streams…"
        lifecycleScope.launch {
            try {
                // detailUrl is stored RELATIVE (survives domain rotation); it is
                // re-rooted onto the current active mirror at request time, and
                // getHtmlSmart silently recovers expired sessions/hosts.
                val url = Net.absolutizeActive(detailUrl)
                val html = Net.getHtmlSmart(url, referer = Net.activeBase)
                if (html == null) {
                    statusText.text = getString(R.string.error_generic)
                    statusText.isFocusable = true
                    statusText.setOnClickListener { loadDetail() }
                    return@launch
                }
                renderDetail(html, url)
            } catch (e: Exception) {
                // A bad page / timeout must never crash the detail screen.
                statusText.text = getString(R.string.error_generic) + " (${e.message ?: e.javaClass.simpleName})"
                statusText.isFocusable = true
                statusText.setOnClickListener { loadDetail() }
            }
        }
    }

    private suspend fun renderDetail(html: String, pageUrl: String) {
        val info = Scraper.parseDetail(html, pageUrl)

            var streams = emptyList<com.mlbd.tv.data.StreamOption>()
            var note: String? = null
            val playerUrl = info.iframeUrl
            if (playerUrl != null) {
                streams = Scraper.parseStreams(pageUrl, playerUrl, referer = pageUrl)
            }
            if (streams.isEmpty()) {
                streams = Scraper.fallbackStreamsPublic(html)
                if (streams.isEmpty()) note = getString(R.string.error_no_streams) +
                    (if (playerUrl == null) " (no player found on this page)" else "")
            }

            findViewById<TextView>(R.id.detailMeta).text =
                (info.meta.joinToString(" · ").ifBlank { "" } + "\n" + info.description.orEmpty()).trim()

            statusText.visibility = View.GONE
            when {
                streams.isNotEmpty() -> {
                    // Fresh tokenized URLs are resolved right now, at click
                    // time — but the player ALSO gets the relative detail +
                    // player-page paths and the chosen index so it can
                    // silently re-resolve everything if tokens expire
                    // mid-playback.
                    streamList.adapter = StreamsAdapter(streams) { s ->
                        val idx = streams.indexOf(s)
                        startActivity(Intent(this@DetailActivity, PlayerActivity::class.java)
                            .putExtra(PlayerActivity.EXTRA_TITLE, info.title)
                            .putExtra(PlayerActivity.EXTRA_HLS, s.hlsUrl)
                            .putExtra(PlayerActivity.EXTRA_MP4, s.mp4Url)
                            .putExtra(PlayerActivity.EXTRA_DETAIL_URL, detailUrl)
                            .putExtra(PlayerActivity.EXTRA_PLAYER_PAGE, playerUrl ?: "")
                            .putExtra(PlayerActivity.EXTRA_STREAM_INDEX, idx)
                            .putExtra(PlayerActivity.EXTRA_STREAM_LABEL, s.label))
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
}
