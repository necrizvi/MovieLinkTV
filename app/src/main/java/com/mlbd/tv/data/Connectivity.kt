package com.mlbd.tv.data

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper

/**
 * Shared offline / reconnect guard for the whole app.
 *
 * Every screen (MainActivity, DetailActivity, PlayerActivity) uses the same
 * primitives so behaviour is consistent:
 *   - [isOnline]        — cheap synchronous connectivity check (API 21+).
 *   - [LOADING_TIMEOUT_MS] — the ONE bounded loading timeout used everywhere:
 *     catalog fetch, search, pagination jump, detail resolution, player
 *     buffering / stream re-resolution. No spinner may ever spin past it.
 *   - [Watcher]         — registers a ConnectivityManager NetworkCallback
 *     (API 21+, always available on supported devices) and, additionally,
 *     a legacy CONNECTIVITY_ACTION broadcast receiver as belt-and-braces
 *     fallback for OEM-firmware boxes where the callback sometimes stops
 *     firing. Listeners fire on the transitions only (never duplicated).
 *
 * THREAD SAFETY (v1.1.10 fix): ConnectivityManager invokes NetworkCallback
 * methods (onAvailable / onLost / onCapabilitiesChanged) on its OWN binder
 * thread named "ConnectivityManager" — never the main thread. ExoPlayer and
 * every Android View STRICTLY require the main thread, so the watcher
 * dispatches every listener callback onto Handler(Looper.getMainLooper()).
 * This is the root-cause fix for the production crash
 * "IllegalStateException: Player is accessed on the wrong thread —
 * current thread: 'ConnectivityManager', expected thread: 'main'".
 */
object NetGuard {

    /** The single bounded loading timeout shared across ALL screens. */
    const val LOADING_TIMEOUT_MS = 20_000L

    /** Player keeps its position and rewinds 2s for keyframe alignment. */
    const val RESUME_BACK_MS = 2_000L

    /** Synchronous online check. Never throws. */
    @SuppressLint("MissingPermission")
    fun isOnline(ctx: Context): Boolean {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                val nw = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(nw) ?: return false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } else {
                @Suppress("DEPRECATION")
                val info = cm.activeNetworkInfo
                info != null && info.isConnected
            }
        } catch (_: Exception) {
            // Permission / service missing on exotic firmware: assume online so
            // the UI never locks itself into "offline" mode by mistake.
            true
        }
    }

    /**
     * Lifecycle-scoped connectivity watcher. Call [start] in onCreate and
     * [stop] in onDestroy. Callbacks run on the MAIN thread.
     */
    class Watcher(
        ctx: Context,
        private val onRestored: () -> Unit,
        private val onLost: (() -> Unit)? = null
    ) {
        private val app = ctx.applicationContext

        /** Every listener callback is delivered on the MAIN looper only. */
        private val mainHandler = Handler(Looper.getMainLooper())

        private var callback: ConnectivityManager.NetworkCallback? = null
        private var receiver: BroadcastReceiver? = null
        private var wasOnline: Boolean = isOnline(app)
        private var started = false

        @SuppressLint("MissingPermission")
        fun start() {
            if (started) return
            started = true
            wasOnline = isOnline(app)
            val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            try {
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) { notifyIfChanged() }
                    override fun onLost(network: Network) { notifyIfChanged() }
                    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                        notifyIfChanged()
                    }
                }
                cm.registerNetworkCallback(
                    android.net.NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build(), cb)
                callback = cb
            } catch (_: Exception) {
                // Old/exotic firmware without working callbacks: the legacy
                // broadcast below is the sole (and sufficient) signal there.
            }
            try {
                val br = object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) { notifyIfChanged() }
                }
                app.registerReceiver(br, IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION))
                receiver = br
            } catch (_: Exception) {
            }
        }

        fun stop() {
            if (!started) return
            started = false
            // Drop any connectivity event still pending on the main looper:
            // after stop() no listener may ever fire again.
            mainHandler.removeCallbacksAndMessages(null)
            try {
                callback?.let {
                    val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                    cm.unregisterNetworkCallback(it)
                }
            } catch (_: Exception) { }
            callback = null
            try { receiver?.let { app.unregisterReceiver(it) } } catch (_: Exception) { }
            receiver = null
        }

        /**
         * Fire listeners exactly once per online→offline / offline→online flip.
         *
         * May be CALLED from any thread (ConnectivityManager binder threads,
         * broadcast receivers, tests) but the state evaluation and the
         * listener dispatch ALWAYS run on the main thread:
         *   - on the main thread the check runs inline (no post = no delay);
         *   - off the main thread it is posted onto Handler(mainLooper).
         * Pending posts are dropped by [stop], and the posted body re-checks
         * [started] so an event queued before stop() can never fire after it.
         * Internal (friend-module visible) so Robolectric tests can trigger
         * the exact production path from a background thread.
         */
        internal fun notifyIfChanged() {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                evaluateAndNotify()
            } else {
                mainHandler.post {
                    if (started) evaluateAndNotify()
                }
            }
        }

        /** Main-thread-only state evaluation + listener dispatch. */
        private fun evaluateAndNotify() {
            val now = isOnline(app)
            val onlineBefore = wasOnline
            wasOnline = now
            if (now && !onlineBefore) {
                android.util.Log.i("NetGuard", "connectivity restored — auto-reload")
                onRestored()
            } else if (!now && onlineBefore) {
                android.util.Log.i("NetGuard", "connectivity lost")
                onLost?.invoke()
            }
        }
    }
}
