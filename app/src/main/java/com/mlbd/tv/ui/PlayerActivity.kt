package com.mlbd.tv.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.PlayerView
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import com.mlbd.tv.R
import com.mlbd.tv.data.DlCodec
import com.mlbd.tv.data.DownloadLink
import com.mlbd.tv.data.Net
import com.mlbd.tv.data.NetGuard
import com.mlbd.tv.data.Resolver
import com.mlbd.tv.data.Scraper
import com.mlbd.tv.data.StreamOption
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Built-in hardware-accelerated player (Media3/ExoPlayer, HLS + progressive).
 *
 * D-pad mapping:
 *   OK/ENTER  — toggle OSD controls (first press) / focused button (after)
 *   LEFT/RIGHT — silent seek ±10s when OSD hidden (arrow focus when OSD shown)
 *   REWIND/FAST-FORWARD — silent seek ±10s (always)
 *   UP/DOWN   — show OSD when hidden (focus when shown)
 *   BACK      — hide OSD, second press exits
 *   Aspect toggle cycles FIT/FILL/ZOOM; Audio/Subs button opens track chooser.
 *
 * Touch / air-mouse (on the video area):
 *   single tap — toggle OSD footer
 *   double tap — silent seek ±10s (right half forward, left half back);
 *   rapid taps accumulate (+10s → +20s → +30s). Seeks NEVER show the footer.
 *
 * Stream-expiry & offline recovery (NEVER closes the activity):
 *  - On playback errors (401/403/410/503 tokens, HttpDataSourceException,
 *    BehindLiveWindowException, buffering stalls > 12s, network drop):
 *      1. save exactPositionMs, pause, show ONLY the centered cyan circular
 *         spinner (#37D9EE — no "Buffering" text);
 *      2. run a bounded 20s recovery: clear stale cookies in Net, re-verify
 *         the active mirror, re-scrape detail → iframe#mlbdHdFrame →
 *         window.__PD2 for a fresh HLS/MP4 URL + fresh cookies;
 *      3. re-prepare with the fresh URL + Referer/Origin headers, seek to
 *         (exactPositionMs − 2s) and resume automatically.
 *  - If the 20s budget expires or the network is still down: a D-pad friendly
 *    overlay ("Stream timed out" / "No internet") with Retry Now / Exit
 *    Player buttons; the connectivity watcher AUTO-RECOVERS the moment
 *    internet returns. The activity itself is never force-closed.
 *
 * 1GB-RAM safety: small load control buffers (limited in-memory media),
 * bounded HTTP data source, player released on destroy.
 */
class PlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TITLE = "title"
        const val EXTRA_HLS = "hls"
        const val EXTRA_MP4 = "mp4"
        // Re-resolution context (relative paths) so expired stream URLs can be
        // silently re-fetched mid-playback.
        const val EXTRA_DETAIL_URL = "detail_url"
        const val EXTRA_PLAYER_PAGE = "player_page"
        const val EXTRA_STREAM_INDEX = "stream_index"
        const val EXTRA_STREAM_LABEL = "stream_label"
        private const val SEEK_MS = 10_000L
        private const val OSD_AUTOHIDE_MS = 8_000L
        private const val BADGE_HOLD_MS = 800L   // silent-seek badge auto-fade
        private const val MAX_RECOVERY_ATTEMPTS = 3   // bounded ladder per session
        private const val STALL_TIMEOUT_MS = 12_000L  // buffering watchdog
        private const val RESUME_BACK_MS = NetGuard.RESUME_BACK_MS  // keyframe alignment (2s)
        /** Fatal tokens: cookie/session visibly dead → full re-scrape path. */
        private val SESSION_EXPIRED_CODES = setOf(401, 403, 410, 503)
    }

    private lateinit var player: ExoPlayer
    private lateinit var playerView: PlayerView
    private lateinit var osd: View
    private lateinit var seekBar: android.widget.SeekBar
    private lateinit var timeNow: TextView
    private lateinit var timeTotal: TextView
    private lateinit var btnPlay: Button
    private lateinit var btnAspect: Button
    private lateinit var btnTracks: Button
    private lateinit var osdHint: TextView
    private lateinit var seekBadge: TextView
    private lateinit var bufferSpinner: android.widget.ProgressBar
    // Fatal / offline overlay (D-pad friendly: Retry Now / Exit Player)
    private lateinit var fatalOverlay: View
    private lateinit var fatalStatus: TextView
    private lateinit var btnRetryNow: Button
    private lateinit var btnExitPlayer: Button
    private lateinit var gestureDetector: GestureDetector
    private lateinit var httpFactory: DefaultHttpDataSource.Factory

    private var hlsUrl: String? = null
    private var mp4Url: String? = null
    private var playingHls = true
    private var aspectMode = 0            // FIT, FILL, ZOOM
    private var inDoubleTap = false       // multi-tap gesture in progress

    // Stream-expiry recovery state
    private var detailUrl: String = ""    // relative detail path from DetailActivity
    private var playerPage: String = ""   // relative /p/<token> player page
    private var streamIndex: Int = 0
    private var streamLabel: String = ""
    private var exactPositionMs: Long = 0L  // exact position at failure time
    private var resumeMs: Long = 0L         // exactPositionMs − 2s, for re-prepare
    private var recoverAttempt: Int = 0     // bounded ladder counter
    private var recoverInFlight = false     // recovery coroutine running
    private var recovering = false          // a recovery-built item is playing out

    private val watcher: NetGuard.Watcher by lazy {
        NetGuard.Watcher(this,
            onRestored = {
                // NetGuard already dispatches onto the main thread; this
                // runOnUiThread wrapper is the defensive second guard so the
                // recovery path can NEVER touch ExoPlayer off the main thread
                // (see "Player is accessed on the wrong thread" v1.1.9 crash).
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) runRecovery("network restored")
                }
            },
            onLost = {
                runOnUiThread {
                    if (isFinishing || isDestroyed || recoverInFlight ||
                        !this@PlayerActivity::player.isInitialized) return@runOnUiThread
                    if (player.playbackState == Player.STATE_READY) {
                        saveExactPosition()
                        player.pause()
                        showSpinner()
                    }
                }
            })
    }

    private val handler = Handler(Looper.getMainLooper())
    private val autoHide = Runnable { if (!osdHasFocus()) hideOsd() }
    private val fadeBadge = Runnable {
        seekBadge.animate().setDuration(250).alpha(0f)
            .withEndAction { if (seekBadge.alpha < 0.05f) seekBadge.visibility = View.GONE }
            .start()
    }
    private val stallWatchdog = Runnable {
        // Buffering for > STALL_TIMEOUT_MS usually means the tokenized URL
        // expired mid-session. Treat it exactly like a playback error.
        // onPlayerThread = defensive main-thread guard (watchdog is posted on
        // the main handler already, but never trust it blindly).
        onPlayerThread {
            if (!recoverInFlight && player.playbackState == Player.STATE_BUFFERING) {
                runRecovery("buffering stalled >${STALL_TIMEOUT_MS / 1000}s")
            }
        }
    }

    /**
     * DEFENSIVE THREAD GUARD for every ExoPlayer interaction.
     *
     * ExoPlayer throws "IllegalStateException: Player is accessed on the
     * wrong thread" when touched off the application (main) looper — the
     * exact v1.1.9 production crash seen from NetGuard's ConnectivityManager
     * callbacks. Every player entry point routes through this helper:
     *   - re-dispatches onto the main looper when called from a background
     *     thread (ConnectivityManager callbacks, broadcast receivers, tests);
     *   - no-ops when the activity is finishing/destroyed or the player has
     *     been released (prevents use-after-release on teardown races).
     */
    private fun onPlayerThread(block: () -> Unit) {
        if (isFinishing || isDestroyed) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (this::player.isInitialized) block()
        } else {
            handler.post { onPlayerThread(block) }
        }
    }

    private val uiTick = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed ||
                !this@PlayerActivity::player.isInitialized) return
            val dur = player.duration
            val pos = player.currentPosition
            if (dur > 0) {
                seekBar.max = dur.toInt()
                seekBar.progress = pos.toInt()
                timeTotal.text = fmt(dur)
            }
            timeNow.text = fmt(pos)
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)

        hlsUrl = intent.getStringExtra(EXTRA_HLS)
        mp4Url = intent.getStringExtra(EXTRA_MP4)
        if (hlsUrl == null && mp4Url == null) {
            // Silent-failure guard: a handoff with no direct URLs must NEVER
            // just die — fall back to the sandboxed web player when the
            // /p/<token> page is known, with a brief status toast.
            val page = intent.getStringExtra(EXTRA_PLAYER_PAGE)
            if (!page.isNullOrBlank()) {
                Toast.makeText(this, getString(R.string.no_direct_stream), Toast.LENGTH_LONG).show()
                startActivity(Intent(this, WebViewPlayerActivity::class.java)
                    .putExtra(WebViewPlayerActivity.EXTRA_URL, Net.absolutizeActive(page))
                    .putExtra(WebViewPlayerActivity.EXTRA_TITLE,
                        intent.getStringExtra(EXTRA_TITLE) ?: ""))
            } else {
                Toast.makeText(this, getString(R.string.error_no_streams), Toast.LENGTH_LONG).show()
            }
            finish(); return
        }
        detailUrl = intent.getStringExtra(EXTRA_DETAIL_URL) ?: ""
        playerPage = intent.getStringExtra(EXTRA_PLAYER_PAGE) ?: ""
        streamIndex = intent.getIntExtra(EXTRA_STREAM_INDEX, 0)
        streamLabel = intent.getStringExtra(EXTRA_STREAM_LABEL) ?: ""

        playerView = findViewById(R.id.playerView)
        osd = findViewById(R.id.osd)
        seekBar = findViewById(R.id.seekBar)
        timeNow = findViewById(R.id.timeNow)
        timeTotal = findViewById(R.id.timeTotal)
        btnPlay = findViewById(R.id.btnPlay)
        btnAspect = findViewById(R.id.btnAspect)
        btnTracks = findViewById(R.id.btnTracks)
        osdHint = findViewById(R.id.osdHint)
        seekBadge = findViewById(R.id.seekBadge)
        bufferSpinner = findViewById(R.id.bufferSpinner)
        fatalOverlay = findViewById(R.id.fatalOverlay)
        fatalStatus = findViewById(R.id.fatalStatus)
        btnRetryNow = findViewById(R.id.btnRetryNow)
        btnExitPlayer = findViewById(R.id.btnExitPlayer)

        // D-pad friendly recovery overlay buttons: NEVER auto-close here.
        btnRetryNow.setOnClickListener {
            hideFatalOverlay()
            recoverAttempt = 0          // manual retry gets a fresh ladder
            runRecovery("manual retry")
        }
        btnExitPlayer.setOnClickListener { finish() }

        httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(Net.UA)
            .setConnectTimeoutMs(Net.CONNECT_TIMEOUT_MS.toInt())
            .setReadTimeoutMs(Net.READ_TIMEOUT_MS.toInt())
            .setAllowCrossProtocolRedirects(true)

        // Small buffers keep memory bounded on 1GB boxes.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 30_000, 1_500, 3_000)
            .setTargetBufferBytes(6 * 1024 * 1024)
            .setBackBuffer(5_000, false)
            .build()

        player = ExoPlayer.Builder(this, DefaultRenderersFactory(this))
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .setLoadControl(loadControl)
            .setTrackSelector(DefaultTrackSelector(this))
            .build()
        playerView.player = player
        playerView.isFocusable = true   // focus anchor when OSD is hidden
        playerView.isClickable = true

        // D-PAD OK ROOT-CAUSE FIX (v1.1.14): when the OSD is hidden the video
        // area itself holds D-pad focus. As a CLICKABLE view it consumes
        // KEYCODE_DPAD_CENTER (View.onKeyDown → performClick) and the
        // activity-level onKeyDown NEVER runs — OK presses were silently
        // swallowed. The click listener is therefore the OK handler: toggle
        // the OSD and anchor focus on Play/Pause. (Touch taps keep going
        // through the OnTouchListener, which consumes gestures before any
        // click synthesis, so the two paths never double-fire.)
        playerView.setOnClickListener {
            if (osd.visibility == View.VISIBLE) hideOsd() else showOsd()
        }

        // Touch / air-mouse gestures on the video area. The listener consumes
        // all events; taps toggle the OSD, double taps seek silently.
        gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (osd.visibility == View.VISIBLE) hideOsd() else showOsd()
                return true
            }

            // Fires on the 2nd tap's DOWN: start the multi-tap gesture. The
            // actual seeks happen in onDoubleTapEvent so that every completed
            // tap of a rapid sequence counts once (+10s → +20s → +30s).
            override fun onDoubleTap(e: MotionEvent): Boolean {
                inDoubleTap = true
                return true
            }

            override fun onDoubleTapEvent(e: MotionEvent): Boolean {
                if (inDoubleTap && e.actionMasked == MotionEvent.ACTION_UP) {
                    val half = playerView.width / 2f
                    seekBy(if (e.x >= half) SEEK_MS else -SEEK_MS)
                }
                return true
            }
        })
        playerView.setOnTouchListener { _, e ->
            gestureDetector.onTouchEvent(e)
            true
        }

        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                handlePlaybackError(error)
            }

            override fun onPlaybackStateChanged(state: Int) {
                handler.removeCallbacks(stallWatchdog)
                when (state) {
                    Player.STATE_READY -> {
                        // The (possibly recovery-fetched) stream is healthy:
                        // reset the ladder and clear every overlay.
                        recovering = false
                        recoverAttempt = 0
                        hideSpinner()
                        hideFatalOverlay()
                    }
                    Player.STATE_BUFFERING -> {
                        if (!recoverInFlight) showSpinner()
                        handler.postDelayed(stallWatchdog, STALL_TIMEOUT_MS)
                    }
                    else -> if (state == Player.STATE_IDLE && !recoverInFlight) {
                        // Idle without an in-flight recovery = something tore
                        // the source down; treat as an implicit stall.
                        handler.postDelayed(stallWatchdog, STALL_TIMEOUT_MS)
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                btnPlay.text = if (isPlaying) "Pause" else "Play"
                if (isPlaying && osd.visibility == View.VISIBLE) scheduleHide()
            }
        })

        btnPlay.setOnClickListener { togglePlay() }
        findViewById<Button>(R.id.btnRew).setOnClickListener { seekBy(-SEEK_MS) }
        findViewById<Button>(R.id.btnFwd).setOnClickListener { seekBy(SEEK_MS) }
        btnAspect.setOnClickListener { cycleAspect() }
        btnTracks.setOnClickListener { showTrackDialog() }
        seekBar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) player.seekTo(progress.toLong())
            }
            override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
        })

        title = intent.getStringExtra(EXTRA_TITLE)
        playingHls = hlsUrl != null
        watcher.start()   // connectivity watcher for the whole playback session
        play(hlsUrl ?: mp4Url!!)
        prefetchDlSources()   // v1.1.15: cache decoded download links for the Source pill
    }

    // ---- Direct Download-Link Stream Fallback (v1.1.15) ----------------------

    /** Decoded download links of the current title, cached for the Source pill. */
    @Volatile private var dlSources: List<DownloadLink> = emptyList()

    /**
     * One bounded background fetch of the detail page's download buttons so
     * the Source/Quality pill can offer them without a mid-dialog wait.
     * Best-effort: failure simply leaves the pill with stream sources only.
     */
    private fun prefetchDlSources() {
        if (detailUrl.isBlank()) return
        lifecycleScope.launch {
            try {
                val html = withTimeoutOrNull(NetGuard.LOADING_TIMEOUT_MS) {
                    Net.getHtmlSmart(Net.absolutizeActive(detailUrl), referer = Net.activeBase)
                } ?: return@launch
                dlSources = DlCodec.parseDownloadLinks(html)
            } catch (_: Exception) { /* pill just stays stream-only */ }
        }
    }

    /**
     * LAST-RESORT recovery when the /p/<token> player page is dead or the
     * online stream is disabled: re-scrape the DETAIL page, decode the
     * matching episode's download button (LCG data-dl cipher) and hop it to
     * a direct video URL. Returns ONE resolved StreamOption or empty.
     */
    private suspend fun resolveDlFallback(): List<StreamOption> {
        if (detailUrl.isBlank()) return emptyList()
        val detail = Net.absolutizeActive(detailUrl)
        val html = Net.getHtmlSmart(detail, referer = Net.activeBase) ?: return emptyList()
        val links = DlCodec.parseDownloadLinks(html)
        if (links.isEmpty()) return emptyList()
        // Prefer the link matching the current episode ("Ep 3" label), else
        // the first available download source.
        val epNum = Regex("Ep (\\d+)").find(streamLabel)?.groupValues?.get(1)?.toIntOrNull()
        val chosen = links.firstOrNull { it.episode != null && it.episode == epNum }
            ?: links.firstOrNull() ?: return emptyList()
        return listOfNotNull(Resolver.resolveDownloadStream(chosen, referer = detail))
    }

    /** User picked a download source in the Source/Quality pill: resolve + swap. */
    private fun switchToDlSource(dl: DownloadLink) {
        showSpinner()
        lifecycleScope.launch {
            val resolved = withTimeoutOrNull(NetGuard.LOADING_TIMEOUT_MS) {
                Resolver.resolveDownloadStream(dl, referer = Net.absolutizeActive(detailUrl))
            }
            if (isFinishing || isDestroyed || !::player.isInitialized) return@launch
            if (resolved == null) {
                showFatalOverlay("Download source unavailable — try another source")
                return@launch
            }
            saveExactPosition()
            hlsUrl = resolved.hlsUrl
            mp4Url = resolved.mp4Url
            playingHls = resolved.hlsUrl != null
            streamLabel = resolved.label
            hideFatalOverlay()
            hideSpinner()
            updateMediaHeaders()
            play(resolved.hlsUrl ?: resolved.mp4Url ?: return@launch, resumeMs)
        }
    }

    // ---- position bookkeeping ----------------------------------------------

    /** Snapshot the EXACT position now; resume target keeps a 2s rewind. */
    private fun saveExactPosition() {
        if (isFinishing || isDestroyed) return
        if (this::player.isInitialized && player.playbackState != Player.STATE_IDLE) {
            exactPositionMs = player.currentPosition
            resumeMs = (exactPositionMs - RESUME_BACK_MS).coerceAtLeast(0L)
        }
    }

    // ---- playback-error handling -------------------------------------------

    private fun handlePlaybackError(error: PlaybackException) {
        // Media3 delivers listener callbacks on the application (main)
        // looper; the guards below keep that contract airtight even if a
        // future caller violates it, and stop teardown-race touches.
        if (isFinishing || isDestroyed) return
        if (!this::player.isInitialized || recoverInFlight) return
        saveExactPosition()
        try { player.pause() } catch (_: Exception) {}

        // BehindLiveWindowException (live HLS gap): a plain default-position
        // re-prepare fixes it — no re-scrape needed.
        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            try {
                showSpinner()
                player.seekToDefaultPosition()
                player.prepare()
                player.playWhenReady = true
                return
            } catch (_: Exception) { /* fall through to full recovery */ }
        }

        // Classify: session/token death (401/403/410/503, HttpDataSource IO)
        // vs a plain transient drop. Both go through the SAME bounded
        // recovery; the token case additionally forces cookie clearing and
        // a fresh /p/<token> scrape inside stepRecovery().
        val httpCode = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
            ?: findResponseCode(error)
        runRecovery("playback error: ${error.errorCodeName}" +
            (if (httpCode != null) " (HTTP $httpCode)" else ""))
    }

    /** Walk nested causes to find an InvalidResponseCodeException code. */
    private fun findResponseCode(error: PlaybackException): Int? {
        var c: Throwable? = error.cause
        var hops = 0
        while (c != null && hops < 6) {
            if (c is HttpDataSource.InvalidResponseCodeException) return c.responseCode
            c = c.cause; hops++
        }
        return null
    }

    /**
     * Bounded recovery entry point. Everything below runs inside ONE strict
     * 20-second budget (withTimeoutOrNull) so the overlay can never hang:
     *   cookies cleared → mirror re-verified → detail → iframe#mlbdHdFrame →
     *   window.__PD2 → fresh stream URL → re-prepare at resumeMs.
     * On timeout / still-offline: the D-pad fatal overlay appears (Retry Now
     * / Exit Player) and the watcher keeps auto-resuming on reconnect.
     */
    private fun runRecovery(reason: String) {
        if (!this::player.isInitialized || isFinishing || isDestroyed) return
        if (recoverInFlight) return
        if (recoverAttempt >= MAX_RECOVERY_ATTEMPTS && fatalOverlay.visibility != View.VISIBLE) {
            showFatalOverlay("Playback error: $reason — stream unavailable")
            return
        }
        recoverInFlight = true
        recoverAttempt++
        saveExactPosition()
        showSpinner()
        lifecycleScope.launch {
            val ok: Boolean = try {
                withTimeoutOrNull(NetGuard.LOADING_TIMEOUT_MS) { stepRecovery() } ?: false
            } catch (_: Exception) { false }
            recoverInFlight = false
            if (isFinishing || !::player.isInitialized) return@launch

            if (ok && !NetGuard.isOnline(applicationContext)) {
                // Fresh URL in hand but the net flapped again mid-way: wait.
                showFatalOverlay("No internet connection — waiting to reconnect…")
            } else if (ok) {
                val url = if (playingHls) hlsUrl else mp4Url
                if (url == null) {
                    showFatalOverlay("Stream timed out — no playable URL")
                } else {
                    hideFatalOverlay()
                    hideSpinner()
                    updateMediaHeaders()   // fresh Referer/Origin for the new mirror
                    play(url, resumeMs)    // re-prepare, rewind 2s, auto-resume
                }
            } else if (!NetGuard.isOnline(applicationContext)) {
                showFatalOverlay("No internet connection — waiting to reconnect…")
            } else {
                showFatalOverlay("Stream timed out — recovery failed")
            }
        }
    }

    /**
     * One recovery step (must stay network-light to fit the 20s budget):
     *  1. cheapest fix — flip HLS↔MP4 representation, no refetch;
     *  2. full session renewal — clear stale cookies, re-verify mirror;
     *  3. re-scrape detail → iframe#mlbdHdFrame → window.__PD2 (fresh tokens).
     */
    private suspend fun stepRecovery(): Boolean {
        if (!NetGuard.isOnline(applicationContext)) return false

        if (!recovering) {
            val alt = if (playingHls) mp4Url else hlsUrl
            if (alt != null) {
                playingHls = !playingHls
                return true
            }
        }

        // Cookie + stream-token session renewal (Net: also re-resolves the
        // mirror when the domain rotated; TTL is zeroed first so the cache
        // is never trusted while we are healing).
        val host = try {
            java.net.URL(Net.absolutizeActive(if (detailUrl.isNotBlank()) detailUrl else Net.activeBase ?: "")).host
        } catch (_: Exception) { null }
        Net.renewSession(host)

        val streams = reResolveStreams()
        if (streams.isEmpty()) return false

        val idx = if (recoverAttempt >= 2) (streamIndex + 1) % streams.size
        else preferredIndex(streams)
        streamIndex = idx
        val s = streams[idx]
        hlsUrl = s.hlsUrl
        mp4Url = s.mp4Url
        playingHls = s.hlsUrl != null
        streamLabel = s.label
        recovering = true
        return true
    }

    /** Same label first (e.g. "Ep 3"), else the saved index clamped in range. */
    private fun preferredIndex(streams: List<StreamOption>): Int {
        val byLabel = streams.indexOfFirst { it.label == streamLabel }
        if (byLabel >= 0) return byLabel
        return streamIndex.coerceAtMost(streams.size - 1).coerceAtLeast(0)
    }

    /**
     * Fresh resolution, never a cached URL: re-fetch the detail/player pages
     * through the current mirror and re-parse window.__PD2 for brand-new
     * tokens. Falls back to the last-resort direct-URL scan.
     */
    private suspend fun reResolveStreams(): List<StreamOption> {
        val detail = Net.absolutizeActive(detailUrl)
        var streams = emptyList<StreamOption>()
        if (playerPage.isNotBlank()) {
            streams = Scraper.parseStreams(detail, Net.absolutizeActive(playerPage), referer = detail)
        }
        if (streams.isEmpty()) {
            val html = Net.getHtmlSmart(detail, referer = Net.activeBase) ?: return emptyList()
            val page = Scraper.parseDetail(html, detail).iframeUrl?.let { Net.absolutizeActive(it) }
            if (page != null) streams = Scraper.parseStreams(detail, page, referer = detail)
            if (streams.isEmpty()) streams = Scraper.fallbackStreamsPublic(html)
            if (streams.isEmpty()) streams = resolveDlFallback()   // v1.1.15 DL fallback
        }
        if (streams.isEmpty()) streams = resolveDlFallback()       // player page dead entirely
        return streams.filter { it.hlsUrl != null || it.mp4Url != null }
    }

    // ---- overlays ----------------------------------------------------------

    /**
     * Loading / buffering / refreshing state: ONLY the centered cyan circular
     * spinner (#37D9EE, transparent background) — no "Buffering" text label
     * (spec). Focus-free so recovery never steals D-pad focus.
     */
    private fun showSpinner() {
        if (fatalOverlay.visibility == View.VISIBLE) return
        bufferSpinner.visibility = View.VISIBLE
    }

    private fun hideSpinner() {
        bufferSpinner.visibility = View.GONE
    }

    /**
     * Terminal-looking but NON-closing state: D-pad navigable Retry Now /
     * Exit Player. The connectivity watcher keeps auto-retrying, so if the
     * internet simply returns this overlay heals itself without any input.
     */
    private fun showFatalOverlay(text: String) {
        hideSpinner()
        fatalStatus.text = text
        fatalOverlay.visibility = View.VISIBLE
        osd.visibility = View.GONE
        btnRetryNow.requestFocus()
    }

    private fun hideFatalOverlay() {
        fatalOverlay.visibility = View.GONE
        playerView.requestFocus()
    }

    // ---- playback ----------------------------------------------------------

    private fun play(url: String, startMs: Long = 0L) {
        try {
            updateMediaHeaders()
            val item = MediaItem.Builder().setUri(url).build()
            if (startMs > 0) player.setMediaItem(item, startMs) else player.setMediaItem(item)
            player.prepare()
            player.playWhenReady = true
            osdHint.visibility = View.VISIBLE
            handler.postDelayed({ osdHint.visibility = View.GONE }, 6000)
            handler.removeCallbacks(uiTick)
            handler.post(uiTick)
        } catch (e: Exception) {
            // Malformed stream URL: stay open, offer Retry / Exit — never crash.
            showFatalOverlay("Bad stream URL: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * Keep-alive: attach UA/Referer/Origin matching the CURRENT active mirror
     * to every media request so edge/CDN layers accept the stream. Called
     * before every play() (fresh tokens are useless with a stale referer).
     */
    private fun updateMediaHeaders() {
        val base = Net.activeBase ?: return
        val origin = try {
            val u = java.net.URL(base); u.protocol + "://" + u.host
        } catch (_: Exception) { null }
        val referer = if (detailUrl.isNotBlank()) Net.absolutizeActive(detailUrl) else base
        val headers = HashMap<String, String>()
        headers["Referer"] = referer
        origin?.let { headers["Origin"] = it }
        httpFactory.setDefaultRequestProperties(headers)
    }

    /**
     * Test hooks (same compilation unit — visible to unit tests only).
     * The autoplay handoff contract: a launch must always prepare with
     * playWhenReady = true on the main thread.
     */
    internal fun playWhenReadyForTest(): Boolean =
        if (this::player.isInitialized) player.playWhenReady else false

    internal fun spinnerVisibleForTest(): Boolean = bufferSpinner.visibility == View.VISIBLE

    internal fun osdVisibleForTest(): Boolean = osd.visibility == View.VISIBLE

    internal fun fatalVisibleForTest(): Boolean = fatalOverlay.visibility == View.VISIBLE

    internal fun playbackStateForTest(): Int =
        if (this::player.isInitialized) player.playbackState else -1

    private fun togglePlay() {
        if (player.isPlaying) player.pause() else player.play()
    }

    /**
     * Silent 10s seek: clamps between 0 and media duration, shows only the
     * small auto-fading seek badge. NEVER touches the OSD footer taskbar —
     * if it is hidden it stays completely hidden (View.GONE), if it is
     * already visible it is left exactly as-is.
     */
    private fun seekBy(delta: Long) {
        if (!::player.isInitialized) return
        val dur = player.duration
        val target = (player.currentPosition + delta)
            .coerceIn(0L, if (dur > 0) dur else Long.MAX_VALUE)
        player.seekTo(target)
        showSeekBadge(delta, target)
    }

    private fun showSeekBadge(delta: Long, targetMs: Long) {
        val sign = if (delta >= 0) "+" else "-"
        seekBadge.text = "$sign${kotlin.math.abs(delta) / 1000}s · ${fmt(targetMs)}"
        seekBadge.visibility = View.VISIBLE
        seekBadge.animate().cancel()          // no flicker while accumulating
        seekBadge.alpha = 1f
        handler.removeCallbacks(fadeBadge)    // re-arm the 800ms fade timer
        handler.postDelayed(fadeBadge, BADGE_HOLD_MS)
    }

    private fun cycleAspect() {
        aspectMode = (aspectMode + 1) % 3
        playerView.resizeMode = when (aspectMode) {
            0 -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            1 -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        }
        Toast.makeText(this, "Aspect: " + when (aspectMode) {
            0 -> "Fit"
            1 -> "Fill"
            else -> "Zoom"
        }, Toast.LENGTH_SHORT).show()
    }

    private fun osdHasFocus(): Boolean =
        listOf<View>(btnPlay, btnAspect, btnTracks, findViewById(R.id.btnRew), findViewById(R.id.btnFwd), seekBar)
            .any { it.hasFocus() }

    private fun showOsd() {
        osd.visibility = View.VISIBLE
        osdHint.visibility = View.GONE
        btnPlay.requestFocus()
        scheduleHide()
    }

    private fun hideOsd() {
        osd.visibility = View.GONE
        handler.removeCallbacks(autoHide)
        playerView.requestFocus()
    }

    private fun scheduleHide() {
        handler.removeCallbacks(autoHide)
        handler.postDelayed(autoHide, OSD_AUTOHIDE_MS)
    }

    private fun fmt(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return "%d:%02d".format(s / 60, s % 60)
    }

    // ---- D-pad -------------------------------------------------------------

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // While the fatal overlay is up, D-pad belongs to Retry / Exit.
        if (fatalOverlay.visibility == View.VISIBLE) return super.onKeyDown(keyCode, event)
        if (!::player.isInitialized) return super.onKeyDown(keyCode, event)
        val osdShown = osd.visibility == View.VISIBLE
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE -> {
                if (osdShown) {
                    // OSD up but focus was lost (recycled row / overlay race):
                    // OK re-anchors the Play/Pause button instead of dying.
                    if (!osdHasFocus()) { btnPlay.requestFocus(); true }
                    else super.onKeyDown(keyCode, event)
                } else { showOsd(); true }
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (osdShown) super.onKeyDown(keyCode, event) else { seekBy(-SEEK_MS); true }
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (osdShown) super.onKeyDown(keyCode, event) else { seekBy(SEEK_MS); true }
            }
            // Media keys have no focus role — always seek, never open the OSD.
            KeyEvent.KEYCODE_MEDIA_REWIND -> { seekBy(-SEEK_MS); true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { seekBy(SEEK_MS); true }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (osdShown) super.onKeyDown(keyCode, event) else { showOsd(); true }
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { togglePlay(); true }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (fatalOverlay.visibility == View.VISIBLE) {
            // BACK on the fatal overlay exits the player deliberately.
            finish()
        } else if (osd.visibility == View.VISIBLE) hideOsd() else super.onBackPressed()
    }

    // ---- audio / subtitle track chooser ------------------------------------

    private fun showTrackDialog() {
        val tracks: Tracks = player.currentTracks
        val items = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()

        // Source selector (v1.1.15): current stream + decoded download sources
        // (720p / 1080p / 4K) when the title exposes any.
        if (dlSources.isNotEmpty()) {
            items.add("Source: Stream (current)")
            actions.add { /* stay on the current stream */ }
            for (dl in dlSources.take(8)) {
                items.add("Source: ${dl.label.removeSuffix(" [DL]")}")
                actions.add { switchToDlSource(dl) }
            }
        }

        // Video qualities
        val videoGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        if (videoGroups.isNotEmpty()) {
            items.add("Quality: Auto")
            actions.add { player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_VIDEO).build() }
            for (g in videoGroups) {
                for (i in 0 until g.mediaTrackGroup.length) {
                    val f = g.getTrackFormat(i)
                    val h = f.height
                    if (h > 0 && g.isTrackSupported(i)) {
                        items.add("Quality: ${h}p")
                        actions.add { player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                            .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)).build() }
                    }
                }
            }
        }

        // Audio tracks
        val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        for (g in audioGroups) {
            for (i in 0 until g.mediaTrackGroup.length) {
                val f = g.getTrackFormat(i)
                val label = f.label ?: f.language ?: "Audio ${items.count { it.startsWith("Audio") } + 1}"
                items.add("Audio: $label")
                actions.add { player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)).build() }
            }
        }

        // Subtitles: off / each text track
        items.add("Subtitles: Off")
        actions.add { player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT).build() }
        val textGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        for (g in textGroups) {
            for (i in 0 until g.mediaTrackGroup.length) {
                val f = g.getTrackFormat(i)
                val label = f.label ?: f.language ?: "Subtitle ${i + 1}"
                items.add("Subtitles: $label")
                actions.add { player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)).build() }
            }
        }

        if (items.isEmpty()) {
            Toast.makeText(this, "No alternate audio/subtitle tracks", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Audio / Subtitles / Quality")
            .setItems(items.toTypedArray()) { d, which ->
                actions.getOrNull(which)?.invoke()
                d.dismiss()
                showOsd()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---- lifecycle ---------------------------------------------------------

    override fun onStop() {
        super.onStop()
        if (::player.isInitialized) player.pause()   // don't hold decoders in background
    }

    override fun onDestroy() {
        super.onDestroy()
        watcher.stop()
        handler.removeCallbacksAndMessages(null)
        if (::player.isInitialized) {
            playerView.player = null
            player.release()
        }
    }
}
