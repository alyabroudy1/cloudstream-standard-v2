package com.lagradost.cloudstream3.cast.tvweb

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog

/**
 * Universal Phone TV Remote (D-Pad + Keyboard Search + Media Controls) that drives
 * the open TV Web App over Wi-Fi on ANY Smart TV or projector (Samsung Tizen, LG webOS,
 * Hisense VIDAA, Android TV, Fire TV, etc.) with zero TV-side installation.
 */
object TvWebRemoteDialog {

    fun show(activity: Activity) {
        if (!TvWebServer.isRunning) {
            val started = TvWebServer.start(activity)
            if (started == null) {
                Toast.makeText(activity, "Connect to Wi-Fi first", Toast.LENGTH_SHORT).show()
                return
            }
        }

        val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }

        fun styledBtn(
            label: String,
            bgColor: String = "#1D2436",
            textColor: Int = Color.WHITE,
            heightDp: Int = 54,
            cmd: String,
        ): Button {
            return Button(activity).apply {
                text = label
                isAllCaps = false
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                setTextColor(textColor)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(bgColor))
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), Color.parseColor("#33415E"))
                }
                layoutParams = LinearLayout.LayoutParams(0, dp(heightDp), 1f).apply {
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                }
                setOnClickListener { v ->
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    TvWebServer.sendRemoteCommand(cmd)
                }
            }
        }

        val scroll = ScrollView(activity)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D1018"))
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }
        scroll.addView(root)

        val subtitle = TextView(activity).apply {
            text = "Controls your TV browser directly (no mouse pointer needed)"
            textSize = 13f
            setTextColor(Color.parseColor("#9AA5BB"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(12))
        }
        root.addView(subtitle)

        // ── Phone Keyboard Search for TV ──
        val searchRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        val searchEt = EditText(activity).apply {
            hint = "Type to search on TV..."
            setHintTextColor(Color.parseColor("#7D8AA5"))
            setTextColor(Color.WHITE)
            textSize = 15f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#161B29"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#33415E"))
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        fun submitSearch() {
            val q = searchEt.text?.toString()?.trim().orEmpty()
            if (q.isNotEmpty()) {
                TvWebServer.sendRemoteCommand("search", q)
                Toast.makeText(activity, "Searching on TV: $q", Toast.LENGTH_SHORT).show()
            }
        }
        searchEt.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                submitSearch()
                true
            } else false
        }
        val searchBtn = Button(activity).apply {
            text = "Search"
            isAllCaps = false
            setTextColor(Color.parseColor("#0B0D14"))
            setTypeface(null, Typeface.BOLD)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FFB300"))
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                submitSearch()
            }
        }
        searchRow.addView(searchEt)
        searchRow.addView(searchBtn)
        root.addView(searchRow)

        // ── Provider Picker Row ──
        val providerBtn = Button(activity).apply {
            text = "📺 Choose Provider on TV"
            isAllCaps = false
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1B263B"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#33415E"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(46)
            ).apply { bottomMargin = dp(12) }
            setOnClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                val providers = TvWebServer.getAvailableProviders()
                if (providers.isEmpty()) {
                    Toast.makeText(activity, "No providers installed", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                AlertDialog.Builder(activity)
                    .setTitle("Choose Provider on TV")
                    .setItems(providers.toTypedArray()) { _, which ->
                        val picked = providers[which]
                        TvWebServer.sendRemoteCommand("provider", picked)
                        text = "📺 Provider: $picked"
                        Toast.makeText(activity, "Switched TV to $picked", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
        root.addView(providerBtn)

        // ── Tactile D-Pad ──
        fun makeRow() = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val upRow = makeRow().apply {
            addView(LinearLayout(activity).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
            addView(styledBtn("▲", "#1F283D", Color.WHITE, 60, "up"))
            addView(LinearLayout(activity).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        }
        val midRow = makeRow().apply {
            addView(styledBtn("◀", "#1F283D", Color.WHITE, 60, "left"))
            addView(styledBtn("OK", "#FFB300", Color.parseColor("#0B0D14"), 60, "ok"))
            addView(styledBtn("▶", "#1F283D", Color.WHITE, 60, "right"))
        }
        val downRow = makeRow().apply {
            addView(LinearLayout(activity).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
            addView(styledBtn("▼", "#1F283D", Color.WHITE, 60, "down"))
            addView(LinearLayout(activity).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        }
        root.addView(upRow)
        root.addView(midRow)
        root.addView(downRow)

        // ── Navigation Row ──
        val navRow = makeRow().apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
            addView(styledBtn("← Back", "#262F45", Color.WHITE, 50, "back"))
            addView(styledBtn("⌂ Home", "#262F45", Color.WHITE, 50, "home"))
            addView(styledBtn("Page ▲", "#1A2233", Color.WHITE, 50, "page_up"))
            addView(styledBtn("Page ▼", "#1A2233", Color.WHITE, 50, "page_down"))
        }
        root.addView(navRow)

        // ── Media Playback Row ──
        val mediaRow = makeRow().apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
            addView(styledBtn("⏪ -15s", "#1A2233", Color.WHITE, 50, "rw"))
            addView(styledBtn("⏯ Play", "#1565C0", Color.WHITE, 50, "play_pause"))
            addView(styledBtn("⏩ +30s", "#1A2233", Color.WHITE, 50, "ff"))
        }
        val extraRow = makeRow().apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(4)
            addView(styledBtn("🔊 Mute", "#1A2233", Color.WHITE, 46, "mute"))
            addView(styledBtn("⛶ Fullscreen", "#1A2233", Color.WHITE, 46, "fullscreen"))
        }
        root.addView(mediaRow)
        root.addView(extraRow)

        AlertDialog.Builder(activity)
            .setTitle("TV Remote (D-Pad & Keyboard)")
            .setView(scroll)
            .setNegativeButton("Close", null)
            .show()
    }
}
