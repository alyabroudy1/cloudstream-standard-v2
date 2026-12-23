package com.lagradost.cloudstream3.ui.player

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import androidx.appcompat.app.AppCompatActivity
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.ui.player.OfflinePlaybackHelper.playLink
import com.lagradost.cloudstream3.ui.player.OfflinePlaybackHelper.playUri
import com.lagradost.cloudstream3.utils.BackPressedCallbackHelper.attachBackPressedCallback

class DownloadedPlayerActivity : AppCompatActivity() {
    private val dTAG = "DownloadedPlayerAct"

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        CommonActivity.dispatchKeyEvent(this, event) ?: super.dispatchKeyEvent(event)

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean =
        CommonActivity.onKeyDown(this, keyCode, event) ?: super.onKeyDown(keyCode, event)

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        CommonActivity.onUserLeaveHint(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CommonActivity.loadThemes(this)
        CommonActivity.init(this)
        setContentView(R.layout.empty_layout)
        Log.i(dTAG, "onCreate")

        if (!handleIncomingIntent(intent)) {
            finish()
            return
        }

        attachBackPressedCallback("DownloadedPlayerActivity") { finish() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        val data = intent.data

        if (OfflinePlaybackHelper.playIntent(activity = this, intent = intent)) {
            return true
        }

        // Handle Web Video Caster / external casting HTTP(S) video intents with headers & subtitles
        if (OfflinePlaybackHelper.playExternalVideoIntent(activity = this, intent = intent)) {
            return true
        }

        if (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_OPEN_DOCUMENT || intent.action == Intent.ACTION_VIEW) {
            val extraText = safe { // I dont trust android
                intent.getStringExtra(Intent.EXTRA_TEXT)
            }
            val cd = intent.clipData
            val item = if (cd != null && cd.itemCount > 0) cd.getItemAt(0) else null
            val url = item?.text?.toString()

            // idk what I am doing, just hope any of these work
            if (item?.uri != null)
                playUri(this, item.uri)
            else if (url != null)
                playLink(this, url)
            else if (data != null)
                playUri(this, data)
            else if (extraText != null)
                playLink(this, extraText)
            else {
                return false
            }
            return true
        } else if (data?.scheme == "content") {
            playUri(this, data)
            return true
        }
        return false
    }

    override fun onResume() {
        super.onResume()
        CommonActivity.setActivityInstance(this)
    }
}