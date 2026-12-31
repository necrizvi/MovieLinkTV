package com.mlbd.tv.ui

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mlbd.tv.R
import com.mlbd.tv.data.EpisodeInfo
import com.mlbd.tv.data.EpisodeVariant
import com.mlbd.tv.data.Net
import com.mlbd.tv.data.NetGuard
import com.mlbd.tv.data.Playlist
import com.mlbd.tv.data.PlaylistData
import com.mlbd.tv.data.Scraper
import com.mlbd.tv.data.StreamOption
import com.mlbd.tv.data.SubtitleTrack
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Built-in hardware-accelerated player (Media3/ExoPlayer + HLS) with FULL
 * MovieLinkBD web-player parity (v1.1.12).
 *
 * MULTI-EPISODE PLAYLIST
 *   The detail screen hands the COMPLETE ordered episode list (EP 1 …
 *   EP 118+ / NEW, quality variants, audio-language tags, subtitle tracks)
 *   via EXTRA_PLAYLIST_JSON. Everything happens inside THIS activity:
 *     · Episode drawer (≡ pill / EP list on the right, current highlighted);
 *     · Previous / Next episode buttons; instant, never exits;
 *     · Auto-next: on STATE_ENDED a 5s countdown pill ("Up next · EP 46 —
 *       starting in 5s · OK: play now · BACK: cancel") auto-plays the next
 *       episode seamlessly (per-episode watch positions are remembered in
 *      -session and resumed with a 2s keyframe rewind).
 *
 * QUALITY / AUDIO / SUBTITLES / SPEED / ASPECT (no progress loss)
 *   · Quality pill — ABR auto + per-height track overrides + source-level
 *     variants (HLS master ↔ MP4 ↔ 720p/1080p renditions); switching re-
 *     prepares at the CURRENT position, never from zero;
 *   · Audio pill — in-stream audio tracks + dubbed alternate sources
 *     ("Bangla Dubbed" / "Hindi" …);
 *   · CC — subtitle track chooser (site .vtt/.srt tracks + in-stream);
 *   · Speed 0.5x–2.0x; Aspect Fit/Fill/Zoom; Mute; Source server failover.
 *
 * LIVE COOKIE / TOKEN BEHAVIOUR (the web player's secret sauce)
 *   Media requests ride the SAME OkHttp client as the app
 *   (OkHttpDataSource.Factory(Net.client)): every .m3u8/.ts/MP4 request
 *   carries the persisted cookie jar + browser UA + Referer/Origin headers
 *   (Net.mediaHeaders), and any Set-Cookie returned mid-stream is captured
 *   back into the jar LIVE. When a session visibly dies the recovery chain
 *   hot-swaps a freshly scraped URL WITHOUT closing the activity.
 *
 * BUFFERING / TIMEOUT
 *   Every STATE_BUFFERING, quality/episode switch and session refresh shows
 *   the centered cyan ring + status pill on a TRANSPARENT background (the
 *   video frame stays visible); the center transport hides cleanly while it
 *   spins. A strict 20s budget gates every load; expiry routes into the
 *   bounded recovery ladder and — worst case — a NON-closing D-pad overlay
 *   (Retry Now / Exit Player) that heals automatically when the internet
 *   returns (NetGuard watcher).
 *
 * D-pad mapping:
 *   OK/ENTER  — toggle OSD controls (first press) / focused button (after)
 *   LEFT/RIGHT — silent seek ±10s when OSD hidden (arrow focus when shown)
 *   REWIND/FAST-FORWARD — silent seek ±10s (always); MEDIA_NEXT/PREV episode
 *   UP/DOWN   — show OSD when hidden (focus when shown)
 *   BACK      — hide OSD / close drawer / cancel countdown / exit
 *
 * Touch / air-mouse (video area): tap toggles the OSD; double-tap seeks
 * silently ±10s (rapid taps accumulate). Seeks NEVER show the footer.
 *
 * 1GB-RAM safety: small load-control buffers, bounded HTTP reads, player
 * released on destroy.
 */
class PlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TITLE = "title"
        const val EXTRA_HLS = "hls"
        const val EXTRA_MP4 = "mp4"
        // Re-resolution context (relative paths) so expired stream URLs can
        // be silently re-fetched mid-playback.
        const val EXTRA_DETAIL_URL = "detail_url"
        const val EXTRA_PLAYER_PAGE = "player_page"
        const val EXTRA_STREAM_INDEX = "stream_index"
        const val EXTRA_STREAM_LABEL = "stream_label"
        // v1.1.12: complete ordered episode playlist handed over by DetailActivity.
        const val EXTRA_PLAYLIST_JSON = "playlist_json"
        const val EXTRA_PLAYLIST_INDEX = "playlist_index"
        const val EXTRA_PREFER_MASTER = "prefer_master"

        private const val SEEK_MS = 10_000L
        private const val OSD_AUTOHIDE_MS = 8_000L
        private const val BADGE_HOLD_MS = 800L        // silent-seek badge auto-fade
        private const val MAX_RECOVERY_ATTEMPTS = 3   // bounded ladder per session
        private const val STALL_TIMEOUT_MS = 20_000L  // STRICT 20s buffering budget
        private const val RESUME_BACK_MS = NetGuard.RESUME_BACK_MS  // keyframe align (2s)
        private const val AUTO_NEXT_SECONDS = 5       // seamless auto-play countdown
        private const val AUTO_RESUME = -1L           // sentinel: resume from saved progress
        /** Fatal tokens: cookie/session visibly dead → full re-scrape path. */
        private val SESSION_EXPIRED_CODES = setOf(401, 403, 410, 503)
    }

    private lateinit var player: ExoPlayer
    private lateinit var playerView: PlayerView
    private lateinit var osd: View
    private lateinit var topBar: View
    private lateinit var centerTransport: View
    private lateinit var seekBar: android.widget.SeekBar
    private lateinit var timeNow: TextView
    private lateinit var timeTotal: TextView
    private lateinit var btnPlay: Button
    private lateinit var btnCenterPlay: Button
    private lateinit var btnAspect: Button
    private lateinit var btnTracks: Button
    private lateinit var btnEpPill: Button
    private lateinit var btnQualityPill: Button
    private lateinit var btnAudioPill: Button
    private lateinit var btnPrevEp: Button
    private lateinit var btnNextEp: Button
    private lateinit var btnMute: Button
    private lateinit var btnSpeed: Button
    private lateinit var btnSettings: Button
    private lateinit var btnRew10: Button
    private lateinit var btnFwd10: Button
    private lateinit var osdHint: TextView
    private lateinit var seekBadge: TextView
    private lateinit var bufferingBox: View
    private lateinit var bufferingSpinner: ProgressBar
    private lateinit var statusOverlay: TextView
    private lateinit var episodeDrawer: View
    private lateinit var episodeList: RecyclerView
    private lateinit var drawerAdapter: EpisodeDrawerAdapter
    private lateinit var autoNextOverlay: View
    private lateinit var autoNextText: TextView
    private lateinit var fatalOverlay: View
    private lateinit var fatalStatus: TextView
    private lateinit var btnRetryNow: Button
    private lateinit var btnExitPlayer: Button
    private lateinit var gestureDetector: GestureDetector
    private lateinit var httpFactory: OkHttpDataSource.Factory

    // ---- playlist state (v1.1.12) ------------------------------------------
    private var playlist: PlaylistData = PlaylistData(emptyList())
    private var episodeIndex = 0
    private var preferMaster = false
    private var activeVariant: EpisodeVariant? = null
    private var muted = false
    private var speed = 1.0f
    private var aspectMode = 0            // FIT, FILL, ZOOM
    private var inDoubleTap = false       // multi-tap gesture in progress

    // Stream-expiry recovery state
    private var hlsUrl: String? = null
    private var mp4Url: String? = null
    private var playingHls = true
    private var detailUrl: String = ""    // relative detail path from DetailActivity
    private var playerPage: String = ""   // relative /p/<token> player page
    private var streamIndex: Int = 0
    private var streamLabel: String = ""
    private var exactPositionMs: Long = 0L  // exact position at failure time
    private var resumeMs: Long = 0L         // exactPositionMs − 2s, for re-prepare
    private var recoverAttempt: Int = 0     // bounded ladder counter
    private var recoverInFlight = false     // recovery coroutine running
    private var recovering = false          // a recovery-built item is playing out

    /** Per-episode watch positions ("detailUrl|epN" → ms), session-scoped. */
    private val progressPrefs by lazy {
        getSharedPreferences("mlbd_player_progress", Context.MODE_PRIVATE)
    }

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
                        saveProgress(episodeIndex)
                        player.pause()
                        showTransientOverlay("Reconnecting…")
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
        // Buffering for > STALL_TIMEOUT_MS (strict 20s) usually means the
        // tokenized URL expired mid-session. Treat it exactly like a playback
        // error: bounded recovery, spinner stays up, activity NEVER closes.
        onPlayerThread {
            if (!recoverInFlight && player.playbackState == Player.STATE_BUFFERING) {
                runRecovery("buffering stalled >${STALL_TIMEOUT_MS / 1000}s")
            }
        }
    }

    // ---- seamless auto-next countdown --------------------------------------
    private var autoNextRunning = false
    private var autoNextRemaining = 0
    private val autoNextTick = Runnable {
        if (isFinishing || isDestroyed || !autoNextRunning) return@Runnable
        autoNextRemaining--
        if (autoNextRemaining <= 0) {
            startNextEpisodeNow()
            return@Runnable
        }
        autoNextText.text = countdownText(autoNextRemaining)
        handler.postDelayed(autoNextTick, 1_000)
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
            if (dur > 0 && dur != C.TIME_UNSET) {
                seekBar.max = dur.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                seekBar.progress = pos.coerceIn(0L, dur).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                timeTotal.text = fmt(dur)
            }
            timeNow.text = fmt(pos)
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)

        // ---- intent: playlist first, raw extras as the resilient fallback
        hlsUrl = intent.getStringExtra(EXTRA_HLS)
        mp4Url = intent.getStringExtra(EXTRA_MP4)
        detailUrl = intent.getStringExtra(EXTRA_DETAIL_URL) ?: ""
        playerPage = intent.getStringExtra(EXTRA_PLAYER_PAGE) ?: ""
        streamIndex = intent.getIntExtra(EXTRA_STREAM_INDEX, 0)
        streamLabel = intent.getStringExtra(EXTRA_STREAM_LABEL) ?: ""

        val parsed = intent.getStringExtra(EXTRA_PLAYLIST_JSON)?.let { Playlist.fromJson(it) }
        val parsedList = parsed?.first
        playlist = if (parsedList != null && parsedList.episodes.any { it.playable }) parsedList
        else Playlist.single(streamLabel.ifBlank { "Play" }, hlsUrl, mp4Url)
        val wantedIdx = parsed?.second ?: streamIndex
        episodeIndex = if (playlist.episodes.isEmpty()) 0
        else wantedIdx.coerceIn(0, playlist.episodes.size - 1)
        preferMaster = intent.getBooleanExtra(EXTRA_PREFER_MASTER, false) && playlist.masterUrl != null

        if (playlist.episodes.none { it.playable } && hlsUrl == null && mp4Url == null) {
            Toast.makeText(this, getString(R.string.error_no_streams), Toast.LENGTH_LONG).show()
            finish(); return
        }

        // ---- views
        playerView = findViewById(R.id.playerView)
        osd = findViewById(R.id.osd)
        topBar = findViewById(R.id.topBar)
        centerTransport = findViewById(R.id.centerTransport)
        seekBar = findViewById(R.id.seekBar)
        timeNow = findViewById(R.id.timeNow)
        timeTotal = findViewById(R.id.timeTotal)
        btnPlay = findViewById(R.id.btnPlay)
        btnCenterPlay = findViewById(R.id.btnCenterPlay)
        btnAspect = findViewById(R.id.btnAspect)
        btnTracks = findViewById(R.id.btnTracks)
        btnEpPill = findViewById(R.id.btnEpPill)
        btnQualityPill = findViewById(R.id.btnQualityPill)
        btnAudioPill = findViewById(R.id.btnAudioPill)
        btnPrevEp = findViewById(R.id.btnPrevEp)
        btnNextEp = findViewById(R.id.btnNextEp)
        btnMute = findViewById(R.id.btnMute)
        btnSpeed = findViewById(R.id.btnSpeed)
        btnSettings = findViewById(R.id.btnSettings)
        btnRew10 = findViewById(R.id.btnRew10)
        btnFwd10 = findViewById(R.id.btnFwd10)
        osdHint = findViewById(R.id.osdHint)
        seekBadge = findViewById(R.id.seekBadge)
        bufferingBox = findViewById(R.id.bufferingBox)
        bufferingSpinner = findViewById(R.id.bufferingSpinner)
        statusOverlay = findViewById(R.id.statusOverlay)
        episodeDrawer = findViewById(R.id.episodeDrawer)
        episodeList = findViewById(R.id.episodeList)
        autoNextOverlay = findViewById(R.id.autoNextOverlay)
        autoNextText = findViewById(R.id.autoNextText)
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

        // ---- episode drawer
        drawerAdapter = EpisodeDrawerAdapter { idx ->
            closeEpisodeDrawer()
            playEpisode(idx, AUTO_RESUME)
        }
        episodeList.layoutManager = LinearLayoutManager(this)
        episodeList.itemAnimator = null
        episodeList.adapter = drawerAdapter

        // ---- media datasource: ride the SAME OkHttp client as the app.
        // Every media request carries the shared persisted cookie jar (live
        // Set-Cookie capture mid-stream) + TLS stack; Referer/Origin are
        // attached per mirror by updateMediaHeaders().
        httpFactory = OkHttpDataSource.Factory(Net.client)
            .setUserAgent(Net.UA)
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

        // Touch / air-mouse gestures on the video area. The listener consumes
        // all events; taps toggle the OSD, double taps seek silently.
        playerView.isClickable = true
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
                        hideTransientOverlay()
                        hideFatalOverlay()
                    }
                    Player.STATE_BUFFERING -> {
                        if (!recoverInFlight) showTransientOverlay("Buffering…")
                        handler.postDelayed(stallWatchdog, STALL_TIMEOUT_MS)
                    }
                    Player.STATE_ENDED -> {
                        if (!recoverInFlight) {
                            saveProgress(episodeIndex)
                            beginAutoNext()
                        }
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
                btnCenterPlay.text = if (isPlaying) "II" else "▶"
                if (!isPlaying) saveProgress(episodeIndex)
                if (isPlaying && osd.visibility == View.VISIBLE) scheduleHide()
            }
        })

        // ---- wiring
        btnPlay.setOnClickListener { togglePlay() }
        btnCenterPlay.setOnClickListener { togglePlay() }
        btnRew10.setOnClickListener { seekBy(-SEEK_MS) }
        btnFwd10.setOnClickListener { seekBy(SEEK_MS) }
        btnPrevEp.setOnClickListener { playPreviousEpisode() }
        btnNextEp.setOnClickListener { playNextEpisode() }
        btnMute.setOnClickListener { toggleMute() }
        btnAspect.setOnClickListener { cycleAspect() }
        btnTracks.setOnClickListener { showTrackDialog() }
        btnSpeed.setOnClickListener { showSpeedDialog() }
        btnSettings.setOnClickListener { showSettingsDialog() }
        btnEpPill.setOnClickListener { openEpisodeDrawer() }
        btnQualityPill.setOnClickListener { showQualityDialog() }
        btnAudioPill.setOnClickListener { showAudioDialog() }
        seekBar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) onPlayerThread { player.seekTo(progress.toLong()) }
            }
            override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
        })

        title = intent.getStringExtra(EXTRA_TITLE)
        watcher.start()   // connectivity watcher for the whole playback session

        // Initial stream: page master (streams row 0) or the chosen episode.
        playEpisode(episodeIndex, AUTO_RESUME, useMaster = preferMaster)
        updateTopPills()
        showOsd()   // web-player behaviour: controls visible on load, auto-hide
    }

    // ---- playlist / episode switching --------------------------------------

    /**
     * Switch to episode [idx] INSIDE the player (never leaves the activity).
     * [startMs] = explicit start position, or [AUTO_RESUME] to resume the
     * saved watch position (2s keyframe rewind). [useMaster] prefers the
     * page master HLS (streams row 0); [forcedVariant] pins an explicit
     * quality/audio variant (quality & audio pill switches).
     */
    private fun playEpisode(
        idx: Int,
        startMs: Long,
        useMaster: Boolean = false,
        forcedVariant: EpisodeVariant? = null
    ) {
        if (isFinishing || isDestroyed || !this::player.isInitialized) return
        val eps = playlist.episodes
        if (eps.isEmpty() || idx < 0 || idx >= eps.size) return
        if (idx != episodeIndex) saveProgress(episodeIndex)   // persist the one we leave
        episodeIndex = idx
        val ep = eps[idx]

        val variant = forcedVariant
            ?: (if (useMaster && playlist.masterUrl != null)
                EpisodeVariant(playlist.masterUrl, null, "Auto", ep.audioTag)
            else null)
            ?: ep.variants.firstOrNull { it.hlsUrl != null || it.mp4Url != null }
            ?: EpisodeVariant(ep.hlsUrl, ep.mp4Url, "Auto", ep.audioTag)
        val url = variant.hlsUrl ?: variant.mp4Url
        if (url == null) {
            showFatalOverlay("No playable source for ${ep.displayLabel()} — press Retry")
            return
        }
        hlsUrl = variant.hlsUrl
        mp4Url = variant.mp4Url
        playingHls = variant.hlsUrl != null
        activeVariant = variant
        streamLabel = ep.displayLabel()

        updateMediaHeaders()
        try {
            val item = buildMediaItem(url, ep.subtitles, ep.displayLabel())
            val resume = if (startMs >= 0) startMs else autoResumeFor(idx)
            if (resume > 0) player.setMediaItem(item, resume) else player.setMediaItem(item)
            player.prepare()
            player.playWhenReady = true
            applyVolumeAndSpeed()
            updateTopPills()
            cancelAutoNext()
        } catch (e: Exception) {
            // Malformed stream URL: stay open, offer Retry / Exit — never crash.
            showFatalOverlay("Bad stream URL: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** MediaItem with site subtitle tracks attached (vtt/srt, default-on). */
    private fun buildMediaItem(url: String, subs: List<SubtitleTrack>, label: String): MediaItem {
        val b = MediaItem.Builder().setUri(Uri.parse(url))
        if (subs.isNotEmpty()) {
            val configs = subs.mapNotNull { s ->
                try {
                    MediaItem.SubtitleConfiguration.Builder(Uri.parse(s.url))
                        .setLabel(s.label.ifBlank { "Subtitles" })
                        .setLanguage(s.language ?: "en")
                        .setMimeType(guessSubtitleMime(s.url))
                        .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                        .build()
                } catch (_: Exception) {
                    null
                }
            }
            if (configs.isNotEmpty()) b.setSubtitleConfigurations(configs)
        }
        return b.build()
    }

    private fun guessSubtitleMime(u: String): String = when {
        u.contains(".vtt") -> MimeTypes.TEXT_VTT
        u.contains(".srt") -> MimeTypes.APPLICATION_SUBRIP
        else -> MimeTypes.TEXT_VTT
    }

    /**
     * Quality/audio pill switch: re-prepare the SAME episode with a pinned
     * variant at the CURRENT position — never from zero, never exiting.
     */
    private fun switchVariant(v: EpisodeVariant) {
        onPlayerThread {
            if (!this::player.isInitialized || isFinishing || isDestroyed) return@onPlayerThread
            val pos = if (player.playbackState != Player.STATE_IDLE) player.currentPosition else 0L
            val ep = playlist.episodes.getOrNull(episodeIndex)
            val url = v.hlsUrl ?: v.mp4Url ?: return@onPlayerThread
            hlsUrl = v.hlsUrl
            mp4Url = v.mp4Url
            playingHls = v.hlsUrl != null
            activeVariant = v
            updateMediaHeaders()
            try {
                val item = buildMediaItem(url, ep?.subtitles ?: emptyList(), ep?.displayLabel() ?: "")
                player.setMediaItem(item, pos.coerceAtLeast(0L))
                player.prepare()
                player.playWhenReady = true
                applyVolumeAndSpeed()
                updateTopPills()
            } catch (e: Exception) {
                showFatalOverlay("Bad stream URL: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /** Refresh the CURRENT episode's variants in-place after a re-scrape. */
    private fun replaceCurrentEpisodeStreams(streams: List<StreamOption>) {
        if (episodeIndex < 0 || episodeIndex >= playlist.episodes.size) return
        val ep = playlist.episodes[episodeIndex]
        val fresh = streams.map { s ->
            EpisodeVariant(s.hlsUrl, s.mp4Url, if (s.hlsUrl != null) "Auto" else "Direct", ep.audioTag)
        }.filter { it.hlsUrl != null || it.mp4Url != null }
        if (fresh.isEmpty()) return
        playlist = PlaylistData(
            playlist.episodes.mapIndexed { i, e ->
                if (i == episodeIndex) e.copy(variants = fresh) else e
            },
            playlist.masterUrl
        )
        activeVariant = fresh.firstOrNull()
    }

    // ---- per-episode watch positions ---------------------------------------

    private fun progressKey(idx: Int) = "$detailUrl|ep$idx"

    /** Remember the current position of episode [idx] (>30s only). */
    private fun saveProgress(idx: Int) {
        if (detailUrl.isBlank() || !this::player.isInitialized) return
        if (idx < 0 || idx >= playlist.episodes.size) return
        try {
            if (player.playbackState != Player.STATE_IDLE && player.duration > 60_000) {
                val pos = player.currentPosition
                if (pos > 30_000) progressPrefs.edit().putLong(progressKey(idx), pos).apply()
            }
        } catch (_: Exception) {
            // best-effort persistence
        }
    }

    /** Saved position of episode [idx], 2s rewound for keyframe alignment. */
    private fun autoResumeFor(idx: Int): Long = try {
        val saved = progressPrefs.getLong(progressKey(idx), 0L)
        if (saved > 30_000) (saved - RESUME_BACK_MS).coerceAtLeast(0L) else 0L
    } catch (_: Exception) {
        0L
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
        saveProgress(episodeIndex)
        try { player.pause() } catch (_: Exception) {}

        // BehindLiveWindowException (live HLS gap): a plain default-position
        // re-prepare fixes it — no re-scrape needed.
        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            try {
                showTransientOverlay("Reconnecting…")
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
     * / Exit Player) and the watcher keeps auto-resuming on reconnect. The
     * cyan spinner + status pill stay up for the whole ride — the activity
     * is never force-closed.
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
        saveProgress(episodeIndex)
        showTransientOverlay(if (NetGuard.isOnline(applicationContext))
            "Refreshing stream & cookies…" else "Reconnecting…")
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
                    hideTransientOverlay()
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
     *  3. re-scrape detail → iframe#mlbdHdFrame → window.__PD2 (fresh tokens
     *     + live-captured cookies), current episode variants refreshed in-place.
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
        replaceCurrentEpisodeStreams(streams)
        activeVariant = EpisodeVariant(s.hlsUrl, s.mp4Url,
            if (s.hlsUrl != null) "Auto" else "Direct",
            playlist.episodes.getOrNull(episodeIndex)?.audioTag)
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
        }
        return streams.filter { it.hlsUrl != null || it.mp4Url != null }
    }

    // ---- overlays (cyan buffering ring / fatal) -----------------------------

    /**
     * Centered cyan ring + status pill on a TRANSPARENT background: the last
     * video frame stays visible behind it. Shown for STATE_BUFFERING, quality
     * / episode switches and session refreshes; the center transport hides
     * cleanly while it spins. Never focusable — D-pad focus is untouched.
     */
    private fun showTransientOverlay(text: String) {
        if (fatalOverlay.visibility == View.VISIBLE) return
        bufferingSpinner.visibility = View.VISIBLE
        statusOverlay.text = text
        statusOverlay.visibility = View.VISIBLE
        bufferingBox.visibility = View.VISIBLE
        centerTransport.visibility = View.GONE
    }

    private fun hideTransientOverlay() {
        bufferingBox.visibility = View.GONE
        statusOverlay.visibility = View.GONE
        if (osd.visibility == View.VISIBLE && !isFinishing && !isDestroyed) {
            centerTransport.visibility = View.VISIBLE
        }
    }

    /**
     * Terminal-looking but NON-closing state: D-pad navigable Retry Now /
     * Exit Player. The connectivity watcher keeps auto-retrying, so if the
     * internet simply returns this overlay heals itself without any input.
     */
    private fun showFatalOverlay(text: String) {
        bufferingBox.visibility = View.GONE
        statusOverlay.visibility = View.GONE
        cancelAutoNext()
        fatalStatus.text = text
        fatalOverlay.visibility = View.VISIBLE
        osd.visibility = View.GONE
        topBar.visibility = View.GONE
        centerTransport.visibility = View.GONE
        episodeDrawer.visibility = View.GONE
        btnRetryNow.requestFocus()
    }

    private fun hideFatalOverlay() {
        fatalOverlay.visibility = View.GONE
        playerView.requestFocus()
    }

    // ---- playback core ------------------------------------------------------

    /** Recovery re-prepare (fresh URL, 2s rewound resume, same episode). */
    private fun play(url: String, startMs: Long = 0L) {
        try {
            updateMediaHeaders()
            val ep = playlist.episodes.getOrNull(episodeIndex)
            val item = buildMediaItem(url, ep?.subtitles ?: emptyList(), ep?.displayLabel() ?: "")
            if (startMs > 0) player.setMediaItem(item, startMs) else player.setMediaItem(item)
            player.prepare()
            player.playWhenReady = true
            applyVolumeAndSpeed()
            updateTopPills()
        } catch (e: Exception) {
            showFatalOverlay("Bad stream URL: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * Keep-alive: attach UA/Referer/Origin matching the CURRENT active mirror
     * to every media request so edge/CDN layers accept the stream (fresh
     * tokens are useless with a stale referer). Cookies ride the shared jar.
     */
    private fun updateMediaHeaders() {
        val headers = HashMap(Net.mediaHeaders(detailUrl))
        if (headers.isEmpty()) headers["User-Agent"] = Net.UA
        httpFactory.setDefaultRequestProperties(headers)
    }

    private fun applyVolumeAndSpeed() {
        onPlayerThread {
            if (!this::player.isInitialized) return@onPlayerThread
            try {
                player.volume = if (muted) 0f else 1f
                player.setPlaybackSpeed(speed.toDouble())
            } catch (_: Exception) {
                // player tearing down — nothing to apply
            }
        }
    }

    private fun toggleMute() {
        muted = !muted
        applyVolumeAndSpeed()
        updateTopPills()
    }

    private fun togglePlay() {
        onPlayerThread {
            if (player.isPlaying) player.pause() else player.play()
        }
    }

    /**
     * Silent 10s seek: clamps between 0 and media duration, shows only the
     * small auto-fading seek badge. NEVER touches the OSD footer taskbar —
     * if it is hidden it stays completely hidden (View.GONE), if it is
     * already visible it is left exactly as-is.
     */
    private fun seekBy(delta: Long) {
        onPlayerThread {
            val dur = player.duration
            val target = (player.currentPosition + delta)
                .coerceIn(0L, if (dur > 0 && dur != C.TIME_UNSET) dur else Long.MAX_VALUE)
            player.seekTo(target)
            showSeekBadge(delta, target)
        }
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

    // ---- top pills -----------------------------------------------------------

    private fun updateTopPills() {
        val ep = playlist.episodes.getOrNull(episodeIndex)
        btnEpPill.text = "≡ " + (ep?.displayLabel() ?: streamLabel.ifBlank { "Play" })
        val q = activeVariant?.quality
        btnQualityPill.text = when {
            playingHls && (q == null || q == "Auto") ->
                "Auto" + (ep?.qualityTags?.lastOrNull { it != "Auto" }?.let { " ($it)" } ?: "")
            else -> q ?: "Auto"
        }
        btnAudioPill.text = "♪ " + (ep?.audioTag ?: "Original")
        btnSpeed.text = "${speed}x"
        btnMute.text = if (muted) "Unmute" else "Mute"
    }

    // ---- dialogs: quality / audio / tracks / speed / source ------------------

    /**
     * Quality: in-stream ABR ladder (Auto + per-height overrides, applied
     * WITHOUT re-buffering) + source-level variants of the current episode
     * (HLS/MP4/720p/1080p, re-prepared at the current position).
     */
    private fun showQualityDialog() {
        onPlayerThread {
            val items = ArrayList<String>()
            val actions = ArrayList<() -> Unit>()
            val videoGroups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
            if (videoGroups.isNotEmpty()) {
                items.add("Auto (adaptive)")
                actions.add {
                    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_VIDEO).build()
                    activeVariant = activeVariant?.copy(quality = "Auto")
                    updateTopPills()
                }
                for (g in videoGroups) {
                    for (i in 0 until g.mediaTrackGroup.length) {
                        val h = g.getTrackFormat(i).height
                        if (h > 0 && g.isTrackSupported(i)) {
                            items.add("${h}p")
                            actions.add {
                                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                                    .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)).build()
                                activeVariant = activeVariant?.copy(quality = "${h}p")
                                updateTopPills()
                            }
                        }
                    }
                }
            }
            playlist.episodes.getOrNull(episodeIndex)?.variants
                ?.filter { it.hlsUrl != null || it.mp4Url != null }
                ?.forEach { v ->
                    val name = buildString {
                        append(if (v.hlsUrl != null) "HLS" else "MP4")
                        v.quality?.takeIf { it.isNotBlank() && it != "Auto" }?.let { append(" · ").append(it) }
                        v.audio?.let { append(" · ").append(it) }
                    }
                    items.add("Source: $name")
                    actions.add { switchVariant(v) }
                }
            if (items.isEmpty()) {
                Toast.makeText(this, "No alternate qualities", Toast.LENGTH_SHORT).show()
                return@onPlayerThread
            }
            AlertDialog.Builder(this)
                .setTitle("Quality")
                .setItems(items.toTypedArray()) { d, which ->
                    actions.getOrNull(which)?.invoke()
                    d.dismiss()
                    showOsd()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    /** Audio: in-stream audio tracks + dubbed alternate sources of the episode. */
    private fun showAudioDialog() {
        onPlayerThread {
            val items = ArrayList<String>()
            val actions = ArrayList<() -> Unit>()
            val audioGroups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
            for (g in audioGroups) {
                for (i in 0 until g.mediaTrackGroup.length) {
                    val f = g.getTrackFormat(i)
                    val label = f.label ?: f.language ?: "Audio ${items.size + 1}"
                    items.add("Track: $label")
                    actions.add {
                        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                            .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)).build()
                    }
                }
            }
            playlist.episodes.getOrNull(episodeIndex)?.variants
                ?.filter { !it.audio.isNullOrBlank() && (it.hlsUrl != null || it.mp4Url != null) }
                ?.forEach { v ->
                    items.add("Source: ${v.audio}")
                    actions.add { switchVariant(v) }
                }
            if (items.isEmpty()) {
                Toast.makeText(this, "No alternate audio tracks", Toast.LENGTH_SHORT).show()
                return@onPlayerThread
            }
            AlertDialog.Builder(this)
                .setTitle("Audio / Language")
                .setItems(items.toTypedArray()) { d, which ->
                    actions.getOrNull(which)?.invoke()
                    d.dismiss()
                    showOsd()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    /** Combined chooser: video qualities + audio + subtitles off/each track. */
    private fun showTrackDialog() {
        onPlayerThread {
            val tracks = player.currentTracks
            val items = ArrayList<String>()
            val actions = ArrayList<() -> Unit>()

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
                return@onPlayerThread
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
    }

    private fun showSpeedDialog() {
        val opts = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val items = opts.map { "${it}x" }
        AlertDialog.Builder(this)
            .setTitle("Playback speed")
            .setItems(items.toTypedArray()) { d, which ->
                speed = opts[which]
                applyVolumeAndSpeed()
                updateTopPills()
                d.dismiss()
                showOsd()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Server / source failover: fresh scrape, representation flip, mirror verify. */
    private fun showSettingsDialog() {
        val altName = if (playingHls) "direct MP4" else "HLS adaptive"
        val options = arrayOf(
            "Reload fresh sources (re-scrape + new cookies)",
            "Switch to $altName",
            "Re-verify active mirror"
        )
        AlertDialog.Builder(this)
            .setTitle("Server / Source")
            .setItems(options) { d, which ->
                when (which) {
                    0 -> {
                        recoverAttempt = 0
                        runRecovery("manual source reload")
                    }
                    1 -> {
                        val alt = if (playingHls) mp4Url else hlsUrl
                        if (alt != null) {
                            switchVariant(EpisodeVariant(
                                if (playingHls) null else hlsUrl,
                                if (playingHls) mp4Url else null,
                                if (playingHls) "Direct" else "Auto",
                                activeVariant?.audio))
                        } else {
                            Toast.makeText(this, "No alternate source available", Toast.LENGTH_SHORT).show()
                        }
                    }
                    2 -> lifecycleScope.launch {
                        Net.renewSession(null)
                        Toast.makeText(this@PlayerActivity, "Mirror re-verified", Toast.LENGTH_SHORT).show()
                    }
                }
                d.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---- episode drawer ------------------------------------------------------

    private fun openEpisodeDrawer() {
        if (playlist.episodes.size <= 1) {
            Toast.makeText(this, "Single stream — no episode list", Toast.LENGTH_SHORT).show()
            return
        }
        drawerAdapter.update(playlist.episodes, episodeIndex)
        osd.visibility = View.GONE
        topBar.visibility = View.GONE
        centerTransport.visibility = View.GONE
        handler.removeCallbacks(autoHide)
        episodeDrawer.visibility = View.VISIBLE
        episodeList.scrollToPosition(episodeIndex)
        episodeList.postDelayed({
            episodeList.findViewHolderForAdapterPosition(episodeIndex)?.itemView?.requestFocus()
        }, 150)
    }

    private fun closeEpisodeDrawer() {
        episodeDrawer.visibility = View.GONE
        showOsd()
    }

    // ---- auto-next (seamless continuous playback) -----------------------------

    private fun countdownText(remaining: Int): String {
        val label = playlist.episodes.getOrNull(episodeIndex + 1)?.displayLabel() ?: ""
        return "Up next · $label — starting in ${remaining}s   (OK: play now · BACK: cancel)"
    }

    private fun beginAutoNext() {
        if (autoNextRunning || isFinishing || isDestroyed) return
        if (Playlist.nextIndex(playlist.episodes.size, episodeIndex) < 0) {
            showOsd()   // last episode: bring the controls back for a replay
            return
        }
        autoNextRunning = true
        autoNextRemaining = AUTO_NEXT_SECONDS
        autoNextText.text = countdownText(autoNextRemaining)
        autoNextOverlay.visibility = View.VISIBLE
        handler.postDelayed(autoNextTick, 1_000)
    }

    private fun startNextEpisodeNow() {
        cancelAutoNext()
        if (episodeIndex + 1 < playlist.episodes.size) {
            saveProgress(episodeIndex)
            playEpisode(episodeIndex + 1, AUTO_RESUME)
        }
    }

    private fun cancelAutoNext() {
        autoNextRunning = false
        handler.removeCallbacks(autoNextTick)
        autoNextOverlay.visibility = View.GONE
    }

    private fun playPreviousEpisode() {
        if (episodeIndex > 0) {
            saveProgress(episodeIndex)
            playEpisode(episodeIndex - 1, AUTO_RESUME)
        } else {
            Toast.makeText(this, "This is the first episode", Toast.LENGTH_SHORT).show()
        }
    }

    private fun playNextEpisode() {
        if (Playlist.nextIndex(playlist.episodes.size, episodeIndex) >= 0) {
            saveProgress(episodeIndex)
            playEpisode(episodeIndex + 1, AUTO_RESUME)
        } else {
            Toast.makeText(this, "No more episodes", Toast.LENGTH_SHORT).show()
        }
    }

    // ---- OSD visibility -------------------------------------------------------

    private fun osdHasFocus(): Boolean {
        if (episodeDrawer.visibility == View.VISIBLE) return true
        return listOf<View>(btnPlay, btnCenterPlay, btnAspect, btnTracks, btnMute, btnSpeed,
            btnSettings, btnPrevEp, btnNextEp, btnEpPill, btnQualityPill, btnAudioPill,
            btnRew10, btnFwd10, seekBar)
            .any { it.hasFocus() }
    }

    private fun showOsd() {
        if (isFinishing || isDestroyed) return
        episodeDrawer.visibility = View.GONE
        osd.visibility = View.VISIBLE
        topBar.visibility = View.VISIBLE
        if (bufferingBox.visibility != View.VISIBLE) centerTransport.visibility = View.VISIBLE
        osdHint.visibility = View.GONE
        btnPlay.requestFocus()
        scheduleHide()
    }

    private fun hideOsd() {
        osd.visibility = View.GONE
        topBar.visibility = View.GONE
        centerTransport.visibility = View.GONE
        handler.removeCallbacks(autoHide)
        if (episodeDrawer.visibility != View.VISIBLE && !isFinishing && !isDestroyed) {
            playerView.requestFocus()
        }
    }

    private fun scheduleHide() {
        handler.removeCallbacks(autoHide)
        handler.postDelayed(autoHide, OSD_AUTOHIDE_MS)
    }

    private fun fmt(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    // ---- D-pad -----------------------------------------------------------------

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // While the fatal overlay is up, D-pad belongs to Retry / Exit.
        if (fatalOverlay.visibility == View.VISIBLE) return super.onKeyDown(keyCode, event)
        if (!::player.isInitialized) return super.onKeyDown(keyCode, event)

        // Auto-next countdown: OK starts immediately, BACK cancels.
        if (autoNextRunning) {
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE -> {
                    startNextEpisodeNow(); true
                }
                KeyEvent.KEYCODE_BACK -> { cancelAutoNext(); true }
                else -> { cancelAutoNext(); super.onKeyDown(keyCode, event) }
            }
        }

        // Episode drawer: D-pad belongs to the list; BACK closes it.
        if (episodeDrawer.visibility == View.VISIBLE) {
            return when (keyCode) {
                KeyEvent.KEYCODE_BACK -> { closeEpisodeDrawer(); true }
                else -> super.onKeyDown(keyCode, event)
            }
        }

        val osdShown = osd.visibility == View.VISIBLE
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE -> {
                if (osdShown) super.onKeyDown(keyCode, event)
                else { showOsd(); true }
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (osdShown) super.onKeyDown(keyCode, event) else { seekBy(-SEEK_MS); true }
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (osdShown) super.onKeyDown(keyCode, event) else { seekBy(SEEK_MS); true }
            }
            // Media keys have no focus role — always seek / switch episodes.
            KeyEvent.KEYCODE_MEDIA_REWIND -> { seekBy(-SEEK_MS); true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { seekBy(SEEK_MS); true }
            KeyEvent.KEYCODE_MEDIA_NEXT -> { playNextEpisode(); true }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { playPreviousEpisode(); true }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (osdShown) super.onKeyDown(keyCode, event) else { showOsd(); true }
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { togglePlay(); true }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            episodeDrawer.visibility == View.VISIBLE -> closeEpisodeDrawer()
            autoNextRunning -> cancelAutoNext()
            fatalOverlay.visibility == View.VISIBLE -> finish()
            osd.visibility == View.VISIBLE -> hideOsd()
            else -> super.onBackPressed()
        }
    }

    // ---- lifecycle ---------------------------------------------------------

    override fun onStop() {
        super.onStop()
        if (::player.isInitialized) {
            saveProgress(episodeIndex)   // don't lose the watch position
            player.pause()               // don't hold decoders in background
        }
    }

    override fun onDestroy() {
        if (::player.isInitialized) saveProgress(episodeIndex)
        super.onDestroy()
        watcher.stop()
        handler.removeCallbacksAndMessages(null)
        if (::player.isInitialized) {
            playerView.player = null
            player.release()
        }
    }
}
