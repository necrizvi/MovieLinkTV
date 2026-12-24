package com.mlbd.tv.ui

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
import com.mlbd.tv.R
import com.mlbd.tv.data.Net
import com.mlbd.tv.data.Scraper
import com.mlbd.tv.data.StreamOption
import kotlinx.coroutines.launch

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
 * Stream-expiry recovery: CDN tokens rotate, so on expiration errors
 * (403/404/410/416/IO) or >12s stalled buffering the player silently
 * re-resolves a fresh tokenized URL for the SAME server via Resolver/Scraper,
 * resumes at the saved position minus 2s, and falls back to the next stream
 * option after repeated failures — never a dead error screen on the first hit.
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
        private const val MAX_RECOVERY_ATTEMPTS = 3   // bounded silent re-resolves
        private const val STALL_TIMEOUT_MS = 12_000L  // buffering watchdog
        private const val RESUME_BACK_MS = 2_000L     // keyframe alignment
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
    private lateinit var statusOverlay: TextView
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
    private var resumeMs: Long = 0L       // saved position for seamless resume
    private var recoverAttempt: Int = 0   // bounded ladder counter
    private var recoverInFlight = false   // re-resolution coroutine running
    private var recovering = false        // a recovery-built item is playing out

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
        if (::player.isInitialized && !recoverInFlight &&
            player.playbackState == Player.STATE_BUFFERING) {
            launchRecovery("buffering stalled >${STALL_TIMEOUT_MS / 1000}s")
        }
    }

    private val uiTick = object : Runnable {
        override fun run() {
            if (!this@PlayerActivity::player.isInitialized) return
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
            Toast.makeText(this, getString(R.string.error_no_streams), Toast.LENGTH_LONG).show()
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
        statusOverlay = findViewById(R.id.statusOverlay)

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
                        recovering = false          // recovery item plays fine
                        hideStatusOverlay()
                    }
                    Player.STATE_BUFFERING -> handler.postDelayed(stallWatchdog, STALL_TIMEOUT_MS)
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
        play(hlsUrl ?: mp4Url!!)
    }

    // ---- stream-expiry recovery --------------------------------------------

    /** Save the position (minus 2s for keyframe alignment) before a reload. */
    private fun savePosition() {
        if (::player.isInitialized) {
            resumeMs = (player.currentPosition - RESUME_BACK_MS).coerceAtLeast(0L)
        }
    }

    private fun handlePlaybackError(error: PlaybackException) {
        if (!::player.isInitialized) { finish(); return }
        if (recoverInFlight) return
        savePosition()
        // Fast path: same server, alternate URL type (HLS↔MP4) — no refetch.
        if (!recovering) {
            val alt = if (playingHls) mp4Url else hlsUrl
            if (alt != null) {
                recovering = true
                recoverAttempt++
                playingHls = !playingHls
                showStatusOverlay("Stream link expired, refreshing…")
                play(alt, resumeMs)
                return
            }
        }
        launchRecovery("playback error: ${error.errorCodeName}")
    }

    /**
     * Bounded silent recovery: re-resolve a fresh tokenized stream URL for the
     * same server (falling back to the next stream option after repeated
     * failures) and resume from the saved position. Never throws to the UI.
     */
    private fun launchRecovery(reason: String) {
        if (recoverInFlight) return
        if (recoverAttempt >= MAX_RECOVERY_ATTEMPTS) { giveUp(reason); return }
        recoverInFlight = true
        recoverAttempt++
        showStatusOverlay("Stream link expired, refreshing…")
        lifecycleScope.launch {
            val streams = try { reResolveStreams() } catch (_: Exception) { emptyList<StreamOption>() }
            recoverInFlight = false
            if (isFinishing || !::player.isInitialized) return@launch
            if (streams.isEmpty()) { giveUp(reason); return@launch }

            val idx = if (recoverAttempt >= 2) (streamIndex + 1) % streams.size
            else preferredIndex(streams)
            streamIndex = idx
            val s = streams[idx]
            hlsUrl = s.hlsUrl
            mp4Url = s.mp4Url
            playingHls = s.hlsUrl != null
            streamLabel = s.label
            recovering = true
            play(s.hlsUrl ?: s.mp4Url!!, resumeMs)
        }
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

    private fun giveUp(reason: String) {
        hideStatusOverlay()
        Toast.makeText(this, "Playback error: $reason — stream unavailable", Toast.LENGTH_LONG).show()
        finish()
    }

    private fun showStatusOverlay(text: String) {
        statusOverlay.text = text
        statusOverlay.visibility = View.VISIBLE
    }

    private fun hideStatusOverlay() {
        statusOverlay.visibility = View.GONE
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
            // Malformed stream URL: surface as a readable error, never crash.
            Toast.makeText(this, "Bad stream URL: ${e.message ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
            finish()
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
        if (!::player.isInitialized) return super.onKeyDown(keyCode, event)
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
        if (osd.visibility == View.VISIBLE) hideOsd() else super.onBackPressed()
    }

    // ---- audio / subtitle track chooser ------------------------------------

    private fun showTrackDialog() {
        val tracks: Tracks = player.currentTracks
        val items = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()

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
        handler.removeCallbacksAndMessages(null)
        if (::player.isInitialized) {
            playerView.player = null
            player.release()
        }
    }
}
