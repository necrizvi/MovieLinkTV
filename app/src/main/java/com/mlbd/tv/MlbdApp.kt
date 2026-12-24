package com.mlbd.tv

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.mlbd.tv.data.Net
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Application entry.
 *  - Global uncaught-exception handler: logs the trace to a file and shows a
 *    readable error dialog instead of the app silently vanishing.
 *  - Coil image pipeline with strict memory limits for 1GB-RAM / Android 5.0
 *    boxes (RAM cache capped to 15% of available heap, RGB_565 bitmaps,
 *    64 MB disk cache).
 *  - Initialises the shared OkHttp/TLS stack before any network use.
 */
class MlbdApp : Application(), ImageLoaderFactory {

    override fun onCreate() {
        super.onCreate()
        Net.init(this)
        installCrashHandler()
    }

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            // 1. Persist the trace for post-mortem debugging + a pending-crash
            //    marker so the report can be shown on the NEXT launch too
            //    (on old TV boxes the process often dies before an activity
            //    launched from a crashing process can render).
            var trace = throwable.javaClass.name
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                trace = sw.toString()
                val line = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()) +
                    " [" + thread.name + "]\n" + trace + "\n\n"
                File(cacheDir, "crash_log.txt").appendText(line.take(200_000))
                File(cacheDir, "crash_pending").writeText(trace.take(50_000))
            } catch (_: Exception) {
            }

            // 2. Best-effort: bring the D-pad-navigable crash screen up right
            //    now (new task — the crashing activity may be unusable).
            try {
                if (Looper.myLooper() != Looper.getMainLooper()) {
                    Handler(Looper.getMainLooper()).post { showCrashScreen(trace) }
                    Thread.sleep(1200)   // give the crash screen a moment to draw
                } else {
                    showCrashScreen(trace)
                }
            } catch (_: Exception) {
            }

            // 3. Delegate to the platform handler so the process exits normally.
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun showCrashScreen(trace: String) {
        try {
            val activity = findForegroundActivity()
            if (activity != null && !activity.isFinishing) {
                AlertDialog.Builder(activity)
                    .setTitle("Unexpected error")
                    .setMessage(
                        "Something went wrong and the app had to stop.\n\n" +
                            (trace.lineSequence().firstOrNull { it.isNotBlank() } ?: "Unknown error")
                                .take(300)
                    )
                    .setPositiveButton("Details") { d, _ ->
                        d.dismiss()
                        com.mlbd.tv.ui.CrashActivity.start(activity, trace)
                    }
                    .setNegativeButton("Close app") { d, _ ->
                        d.dismiss()
                        activity.finish()
                    }
                    .setCancelable(false)
                    .show()
            } else {
                com.mlbd.tv.ui.CrashActivity.startGlobal(applicationContext, trace)
            }
        } catch (_: Exception) {
        }
    }

    private fun showErrorDialog(throwable: Throwable) {
        try {
            val activity = findForegroundActivity()
            if (activity == null || activity.isFinishing) return
            AlertDialog.Builder(activity)
                .setTitle("Unexpected error")
                .setMessage(
                    "Something went wrong and the app had to stop.\n\n" +
                        (throwable.message ?: throwable.javaClass.simpleName).take(300) +
                        "\n\n(The full trace is saved in the app cache: crash_log.txt)"
                )
                .setPositiveButton("Close app") { d, _ ->
                    d.dismiss()
                    activity.finish()
                }
                .setCancelable(false)
                .show()
        } catch (_: Exception) {
        }
    }

    private fun findForegroundActivity(): Activity? {
        try {
            val field = java.lang.Class.forName("android.app.ActivityThread")
                .getDeclaredMethod("currentActivityThread")
            field.isAccessible = true
            val at = field.invoke(null)
            val activitiesField = at.javaClass.getDeclaredField("mActivities")
            activitiesField.isAccessible = true
            val activities = activitiesField.get(at) as? Map<*, *> ?: return null
            for (record in activities.values) {
                if (record == null) continue
                val pausedField = record.javaClass.getDeclaredField("paused")
                pausedField.isAccessible = true
                if (!pausedField.getBoolean(record)) {
                    val actField = record.javaClass.getDeclaredField("activity")
                    actField.isAccessible = true
                    return actField.get(record) as? Activity
                }
            }
        } catch (_: Throwable) {
        }
        return null
    }

    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .memoryCache {
                MemoryCache.Builder(this)
                    // 15% of available heap — tuned for 1GB-RAM TV boxes.
                    .maxSizePercent(0.15)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("img_cache"))
                    .maxSizeBytes(64L * 1024 * 1024)
                    .build()
            }
            .bitmapConfig(Bitmap.Config.RGB_565)
            .allowRgb565(true)
            .respectCacheHeaders(false)
            .crossfade(120)
            .build()

    companion object {
        @Suppress("unused")
        private const val TAG = "MlbdApp"

        /** Version string for crash reports (no PackageInfo exception risk). */
        fun appVersion(context: Context): String = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
        } catch (_: Exception) {
            "?"
        }

        /** Convenience accessor for crash-log path (used in error dialogs). */
        fun crashLogDir(context: Context): File = context.cacheDir
    }
}
