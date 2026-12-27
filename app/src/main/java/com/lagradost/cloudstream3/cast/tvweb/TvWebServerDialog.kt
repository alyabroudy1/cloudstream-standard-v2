package com.lagradost.cloudstream3.cast.tvweb

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat

import com.lagradost.cloudstream3.cast.CastSessionManager
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Compact Smart TV Host control dialog:
 * - Does NOT auto-start the server on open; includes a clean ON/OFF switch instead.
 * - Lets the user choose a Smart TV (Samsung Tizen, LG webOS, or Copy URL) and open the Phone TV Remote.
 */
object TvWebServerDialog {

    fun show(activity: Activity) {
        val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(6))
        }

        // ── Top Switch Row (Start / Stop Hosting) ──
        val switchRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(8))
        }
        val statusTv = TextView(activity).apply {
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val hostSwitch = SwitchCompat(activity).apply {
            isChecked = TvWebServer.isRunning
        }
        switchRow.addView(statusTv)
        switchRow.addView(hostSwitch)

        val urlTv = TextView(activity).apply {
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFB300"))
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(10))
            setTextIsSelectable(true)
        }

        val activeControls = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        val openOnTvBtn = Button(activity).apply {
            text = "Open on Smart TV"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#1565C0"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                val targetUrl = TvWebServer.currentUrl
                if (targetUrl.isNullOrBlank()) {
                    Toast.makeText(activity, "Turn on Smart TV Host first", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                Toast.makeText(activity, "Scanning Wi-Fi for Smart TVs...", Toast.LENGTH_SHORT).show()
                ioSafe {
                    try {
                        CastSessionManager.startAllDiscovery(activity)
                    } catch (_: Exception) {}
                    var tvs = SamsungTvBrowserLauncher.findSmartTvs()
                    if (tvs.isEmpty()) {
                        delay(2_000L)
                        tvs = SamsungTvBrowserLauncher.findSmartTvs()
                    }
                    withContext(Dispatchers.Main) {
                        val labels = tvs.map {
                            "${it.name} [${it.platform.label}]"
                        } + listOf("Other TV / Projector (Copy URL)")

                        AlertDialog.Builder(activity)
                            .setTitle(if (tvs.isEmpty()) "No Samsung / LG TV Found" else "Choose Smart TV")
                            .setItems(labels.toTypedArray()) { _, idx ->
                                if (idx < tvs.size) {
                                    launchToSingleTv(activity, tvs[idx], targetUrl)
                                } else {
                                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("CloudStream TV URL", targetUrl))
                                    Toast.makeText(activity, "Copied: $targetUrl", Toast.LENGTH_SHORT).show()
                                }
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                }
            }
        }

        val openRemoteBtn = Button(activity).apply {
            text = "Phone TV Remote (D-Pad)"
            isAllCaps = false
            setTextColor(Color.parseColor("#111111"))
            setBackgroundColor(Color.parseColor("#FFB300"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                TvWebRemoteDialog.show(activity)
            }
        }

        val uiStatusTv = TextView(activity).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#90A4AE"))
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(2))
            text = TvWebTemplateManager.getStatusSummary(activity)
        }

        val updateUiBtn = Button(activity).apply {
            text = "Update TV Web UI (omarC)"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#263238"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                Toast.makeText(activity, "Checking omarC for TV Web UI update...", Toast.LENGTH_SHORT).show()
                ioSafe {
                    val res = TvWebTemplateManager.refreshNow(activity, force = true)
                    withContext(Dispatchers.Main) {
                        uiStatusTv.text = TvWebTemplateManager.getStatusSummary(activity)
                        res.onSuccess { msg ->
                            Toast.makeText(activity, "$msg — refresh TV browser", Toast.LENGTH_SHORT).show()
                        }.onFailure { err ->
                            Toast.makeText(activity, err.message ?: "Update failed", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }

        val batteryBtn = Button(activity).apply {
            text = "Allow Background"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#37474F"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        val intent = Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:${activity.packageName}")
                        )
                        activity.startActivity(intent)
                    }
                } catch (_: Exception) {
                    try {
                        activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } catch (_: Exception) {
                    }
                }
            }
        }

        val pm = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val isBatteryUnrestricted = Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            (pm?.isIgnoringBatteryOptimizations(activity.packageName) == true)
        batteryBtn.visibility = if (isBatteryUnrestricted) View.GONE else View.VISIBLE

        activeControls.addView(urlTv)
        activeControls.addView(openOnTvBtn)
        activeControls.addView(openRemoteBtn)
        activeControls.addView(updateUiBtn)
        activeControls.addView(batteryBtn)
        activeControls.addView(uiStatusTv)

        root.addView(switchRow)
        root.addView(activeControls)

        var dialogRef: AlertDialog? = null

        fun refreshUi() {
            val running = TvWebServer.isRunning
            val runningUrl = TvWebServer.currentUrl
            if (running && !runningUrl.isNullOrBlank()) {
                statusTv.text = "● Hosting ON"
                statusTv.setTextColor(Color.parseColor("#4CAF50"))
                urlTv.text = runningUrl
                activeControls.visibility = View.VISIBLE
            } else {
                statusTv.text = "○ Hosting OFF"
                statusTv.setTextColor(Color.parseColor("#9E9E9E"))
                activeControls.visibility = View.GONE
            }
            dialogRef?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = running
            dialogRef?.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = running
        }

        hostSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                if (!TvWebServer.isRunning) {
                    val started = TvWebServer.start(activity)
                    if (started == null) {
                        hostSwitch.isChecked = false
                        Toast.makeText(activity, "Connect to Wi-Fi first", Toast.LENGTH_SHORT).show()
                    }
                }
            } else {
                if (TvWebServer.isRunning) {
                    TvWebServer.stop()
                    Toast.makeText(activity, "Smart TV Host stopped", Toast.LENGTH_SHORT).show()
                }
            }
            refreshUi()
        }

        refreshUi()

        val dialog = AlertDialog.Builder(activity)
            .setTitle("Smart TV Web App")
            .setView(root)
            .setPositiveButton("Copy URL", null)
            .setNeutralButton("Preview", null)
            .setNegativeButton("Close", null)
            .create()
        dialogRef = dialog

        dialog.setOnShowListener {
            refreshUi()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val u = TvWebServer.currentUrl
                if (!u.isNullOrBlank()) {
                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("CloudStream TV URL", u))
                    Toast.makeText(activity, "Copied: $u", Toast.LENGTH_SHORT).show()
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val u = TvWebServer.currentUrl
                if (!u.isNullOrBlank()) {
                    try {
                        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)))
                    } catch (_: Exception) {
                    }
                }
            }
        }
        dialog.show()
    }

    private fun launchToSingleTv(
        activity: Activity,
        tv: SamsungTvBrowserLauncher.DiscoveredSmartTv,
        targetUrl: String,
    ) {
        Toast.makeText(activity, "Sending to ${tv.name}...", Toast.LENGTH_SHORT).show()
        ioSafe {
            val res = SamsungTvBrowserLauncher.launchUrlOnTv(tv, targetUrl)
            withContext(Dispatchers.Main) {
                res.onSuccess { msg ->
                    Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    Toast.makeText(
                        activity,
                        err.message ?: "Failed to open on ${tv.name}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }
}
