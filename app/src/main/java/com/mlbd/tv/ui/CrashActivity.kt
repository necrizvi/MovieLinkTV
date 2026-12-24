package com.mlbd.tv.ui

import android.content.Intent
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.mlbd.tv.MlbdApp
import java.io.File

/**
 * Full-screen crash report, 100% D-pad navigable: scrollable trace + two
 * focusable buttons (Restart app / Close app). Shown in two cases:
 *  1. directly after an uncaught exception (launched by MlbdApp's handler),
 *  2. on the next launch when a crash log is still pending (the process
 *     usually dies before the activity can render).
 */
class CrashActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val trace = intent.getStringExtra(EXTRA_TRACE)
            ?: runCatching { File(cacheDir, "crash_log.txt").takeIf { it.exists() }?.readText() }
                .getOrNull().orEmpty()

        val pad = (resources.displayMetrics.density * 16).toInt()
        val btnPadV = (resources.displayMetrics.density * 12).toInt()
        val btnPadH = (resources.displayMetrics.density * 24).toInt()

        val root = ScrollView(this).apply {
            setBackgroundColor(0xFF0B0F17.toInt())
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        fun label(text: String, size: Float, color: Int, bold: Boolean = false): TextView =
            TextView(this).apply {
                this.text = text
                textSize = size
                setTextColor(color)
                setPadding(0, 0, 0, pad / 2)
                gravity = Gravity.START
            }

        box.addView(label("The app stopped unexpectedly", 20f, 0xFFFBBF24.toInt(), true))
        box.addView(label(
            "Device: Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT}), " +
                "app ${MlbdApp.appVersion(this)}", 13f, 0xFFCBD5E1.toInt()))
        box.addView(label("Error:", 15f, 0xFFE6EDF6.toInt(), true))
        box.addView(label(trace.take(1200).ifBlank { "Unknown error" }, 13f, 0xFFE6EDF6.toInt()))

        val traceView = TextView(this).apply {
            text = trace.take(20_000)
            textSize = 11f
            setTextColor(0xFF94A3B8.toInt())
            setPadding(0, pad / 2, 0, pad)
            // Vertical text scroll is part of the D-pad model here.
            movementMethod = ScrollingMovementMethod()
            isFocusable = true
            isFocusableInTouchMode = true
        }
        box.addView(traceView)

        fun button(text: String, action: () -> Unit): Button =
            Button(this).apply {
                this.text = text
                isFocusable = true
                isFocusableInTouchMode = true
                setPadding(btnPadH, btnPadV, btnPadH, btnPadV)
                setOnClickListener { action() }
            }

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        buttons.addView(button("Restart app") {
            // Clear the pending-crash marker, then relaunch fresh.
            runCatching { File(cacheDir, "crash_pending").delete() }
            startActivity(Intent(this@CrashActivity, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            finish()
        })
        buttons.addView(button("Close app") {
            runCatching { File(cacheDir, "crash_pending").delete() }
            finishAffinity()
        })
        box.addView(buttons)
        root.addView(box)
        setContentView(root)

        // D-pad: trace first (scroll), then buttons.
        traceView.post { traceView.requestFocus() }
    }

    companion object {
        const val EXTRA_TRACE = "trace"

        /** Launch over a live activity (in-process crash with UI intact). */
        fun start(activity: android.app.Activity, trace: String) {
            activity.startActivity(Intent(activity, CrashActivity::class.java)
                .putExtra(EXTRA_TRACE, trace))
        }

        /** Launch from an Application-level handler (needs the NEW_TASK flag). */
        fun startGlobal(appContext: android.content.Context, trace: String) {
            appContext.startActivity(Intent(appContext, CrashActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(EXTRA_TRACE, trace))
        }
    }
}
