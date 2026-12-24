package com.mlbd.tv.ui

import android.view.LayoutInflater
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.mlbd.tv.R
import com.mlbd.tv.data.Resolver
import kotlinx.coroutines.launch

/** "Server / Domain" dialog: view resolved state, manually override, re-resolve. */
object ServerDialog {

    fun show(activity: MainActivity, onApplied: () -> Unit) {
        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_server, null)
        val info = view.findViewById<TextView>(R.id.serverInfo)
        val override = view.findViewById<EditText>(R.id.serverOverride)
        val status = view.findViewById<TextView>(R.id.serverStatus)
        val btnUse = view.findViewById<TextView>(R.id.btnUseOverride)
        val btnAuto = view.findViewById<TextView>(R.id.btnAutoResolve)

        val st = activity.serverState
        info.text = buildString {
            appendLine("Active base:  ${st?.activeBase ?: "(not resolved)"}")
            appendLine("Resolved via: ${st?.source ?: "-"}")
            appendLine("Hub main URL:  ${st?.mainUrl ?: "(hub unreachable)"}")
            appendLine("Hub proxy URL: ${st?.proxyUrl ?: "-"}")
            appendLine("Fallback mirrors: ${Resolver.MIRRORS.joinToString()}")
        }

        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.server_dialog_title)
            .setView(view)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        btnUse.setOnClickListener {
            val raw = override.text?.toString()?.trim() ?: ""
            val base = Resolver.sanitizeBase(raw)
            if (base == null) {
                status.text = "Invalid URL — use https://host/"
                return@setOnClickListener
            }
            status.text = "Testing $base …"
            // Validate on IO, then persist + reload.
            activity.lifecycleScope.launch {
                val ok = Resolver.validate(base)
                if (ok) {
                    Resolver.setManualOverride(activity, base)
                    dialog.dismiss()
                    onApplied()
                } else {
                    status.text = "$base did not return a valid catalog page."
                }
            }
        }

        btnAuto.setOnClickListener {
            Resolver.setManualOverride(activity, null)
            Resolver.expireTtl(activity)
            dialog.dismiss()
            activity.fullReload(force = true)
            Toast.makeText(activity, "Re-resolving servers…", Toast.LENGTH_SHORT).show()
        }

        dialog.show()
    }
}
