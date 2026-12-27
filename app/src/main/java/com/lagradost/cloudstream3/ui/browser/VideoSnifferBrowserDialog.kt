package com.lagradost.cloudstream3.ui.browser

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.navigation.NavController
import androidx.navigation.fragment.NavHostFragment
import com.lagradost.cloudstream3.AcraApplication.Companion.getKey
import com.lagradost.cloudstream3.AcraApplication.Companion.setKey
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.actions.AlwaysAskAction
import com.lagradost.cloudstream3.actions.VideoClickActionHolder
import com.lagradost.cloudstream3.cast.CastDevice
import com.lagradost.cloudstream3.cast.CastHeaderManager
import com.lagradost.cloudstream3.cast.CastMediaPayload
import com.lagradost.cloudstream3.cast.CastSessionManager
import com.lagradost.cloudstream3.cast.CastSessionState
import com.lagradost.cloudstream3.cast.CastSubtitle
import com.lagradost.cloudstream3.ui.player.ExtractorLinkGenerator
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.result.LinkLoadingResult
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.AppContextUtils.openBrowser
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Interactive WebView browser with real-time video sniffing, modelled after Web Video Caster.
 *
 * Intercepts playable media streams (`.m3u8`, `.mp4`, `.mkv`, `.webm`, `/hls`, signed video CDNs)
 * and subtitles (`.vtt`, `.srt`) via both network interception (`shouldInterceptRequest`) and
 * passive JS hooks (`SnifferBridge`), displaying them in an expandable list at the top of the
 * browser where the user can launch any stream in CloudStream's built-in player or an external
 * player app.
 */
class VideoSnifferBrowserDialog(
    private val activity: FragmentActivity,
    private val initialUrl: String,
    private val mediaTitle: String? = null,
    private val mediaPoster: String? = null,
    private val apiName: String = "Sniffer"
) {
    companion object {
        private const val TAG = "VideoSnifferBrowser"

        private const val MOBILE_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        private const val REDIRECT_TIMEOUT_SECONDS = 8
        private const val BOOKMARKS_KEY = "sniffer_browser_bookmarks"
        private const val SITE_ADBLOCK_OFF_KEY = "sniffer_site_adblock_off"
        private const val SITE_DESKTOP_ON_KEY = "sniffer_site_desktop_on"
        private const val SHORT_CLIP_BYTES = 1_500_000L // 1.5 MB threshold for sorting short/ad clips lower

        fun show(
            activity: FragmentActivity,
            url: String,
            title: String? = null,
            poster: String? = null,
            apiName: String = "Sniffer"
        ): VideoSnifferBrowserDialog {
            return VideoSnifferBrowserDialog(activity, url, title, poster, apiName).also {
                it.show()
            }
        }
    }

    data class CapturedVideo(
        val url: String,
        val formatBadge: String,
        val qualityValue: Int,
        val qualityLabel: String,
        val source: String,
        val headers: Map<String, String>,
        val referer: String,
        val isMaster: Boolean,
        val contentLengthBytes: Long = -1L,
        val detectedAt: Long = System.currentTimeMillis()
    )

    data class CapturedSubtitle(
        val url: String,
        val name: String,
        val headers: Map<String, String>
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val capturedVideos = CopyOnWriteArrayList<CapturedVideo>()
    private val capturedSubtitles = CopyOnWriteArrayList<CapturedSubtitle>()

    @Volatile
    private var currentPageUrl: String = initialUrl

    @Volatile
    private var adBlockEnabled: Boolean = true

    @Volatile
    private var desktopMode: Boolean = false

    private var isVideoListExpanded: Boolean = false
    private var isCleanedUp: Boolean = false
    private var lastBackPressMs: Long = 0L

    private var dialog: Dialog? = null
    private var webView: WebView? = null
    private var urlEditText: EditText? = null
    private var progressBar: ProgressBar? = null
    private var videoBadgeButton: TextView? = null
    private var adBlockButton: TextView? = null
    private var backButton: TextView? = null
    private var forwardButton: TextView? = null
    private var videoPanelContainer: LinearLayout? = null
    private var videoListContainer: LinearLayout? = null
    private var videoPanelHeaderText: TextView? = null
    private var redirectBannerContainer: LinearLayout? = null
    private var redirectTitleText: TextView? = null
    private var redirectUrlText: TextView? = null
    private var redirectAllowBtn: TextView? = null
    private var redirectAlwaysBtn: TextView? = null
    private var redirectBlockBtn: TextView? = null
    private var redirectCountdownJob: Job? = null
    private var pendingRedirectUrl: String? = null
    @Volatile
    private var approvedNavigationUrl: String? = null
    private val sessionAllowedBaseDomains = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val sessionBlockedBaseDomains = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private var fullscreenContainer: FrameLayout? = null
    private var toolbarContainer: LinearLayout? = null
    private var rootContainer: FrameLayout? = null
    private var tvMouseController: SnifferTvMouseController? = null
    private var fullscreenController: SnifferFullscreenController? = null
    private var playerReturnListener: NavController.OnDestinationChangedListener? = null

    private fun dp(value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    private fun roundedBg(
        fillColor: Int,
        radiusDp: Int = 8,
        strokeColor: Int? = null,
        strokeWidthDp: Int = 1
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(fillColor)
        if (strokeColor != null) {
            setStroke(dp(strokeWidthDp), strokeColor)
        }
    }

    private fun focusableButtonBg(fillColor: Int, radiusDp: Int = 8): StateListDrawable {
        return StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_focused),
                roundedBg(fillColor, radiusDp, Color.WHITE, 2)
            )
            addState(
                intArrayOf(),
                roundedBg(fillColor, radiusDp)
            )
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun show() {
        // Restore per-site AdBlock / Desktop UA preferences for the initial domain
        val initialDomain = extractBaseDomain(SnifferUrlClassifier.extractHost(initialUrl))
        if (initialDomain.isNotEmpty()) {
            adBlockEnabled = !getSitePrefSet(SITE_ADBLOCK_OFF_KEY).contains(initialDomain)
            desktopMode = getSitePrefSet(SITE_DESKTOP_ON_KEY).contains(initialDomain)
        }

        // Subclass Dialog and override onBackPressed() so Android 13+/16 predictive swipe-back
        // gesture on phones AND hardware/remote Back buttons all follow the same smart Back flow
        // (navigate WebView back if possible, double-press Back to exit at the root page).
        val dlg = object : Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen) {
            @Suppress("DEPRECATION")
            override fun onBackPressed() {
                handleBackPress()
            }
        }
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dlg.setCancelable(false)
        this.dialog = dlg

        val root = FrameLayout(activity).apply {
            setBackgroundColor(Color.parseColor("#121212"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        this.rootContainer = root

        val mainColumn = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // ── Top Toolbar ───────────────────────────────────────────────────────
        val toolbar = buildToolbar()
        this.toolbarContainer = toolbar
        mainColumn.addView(toolbar)

        // ── Loading Progress Bar ──────────────────────────────────────────────
        val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(3)
            )
        }
        this.progressBar = progress
        mainColumn.addView(progress)

        // ── WebView + Top Dropdown Overlay Container ──────────────────────────
        val contentFrame = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        val wv = createWebView()
        this.webView = wv
        contentFrame.addView(
            wv,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // Expandable intercepted video list panel anchored at the TOP (Web Video Caster style)
        val panel = buildVideoListPanel()
        this.videoPanelContainer = panel
        contentFrame.addView(panel)

        // Cross-domain redirect confirmation banner anchored at the BOTTOM (Web Video Caster style,
        // auto-rejects after 8s and works seamlessly with both touch and TV remote cursor)
        val redirectBanner = buildRedirectBanner()
        this.redirectBannerContainer = redirectBanner
        contentFrame.addView(redirectBanner)

        mainColumn.addView(contentFrame)
        root.addView(mainColumn)

        // Fullscreen HTML5 video container (for sites where user taps fullscreen in-page)
        val fsContainer = FrameLayout(activity).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        this.fullscreenContainer = fsContainer
        root.addView(fsContainer)

        // TV Remote Mouse Cursor Controller (auto-enabled on TV layout, or on first D-pad press)
        val mouseController = SnifferTvMouseController(
            context = activity,
            targetRoot = root,
            webViewProvider = { webView },
            shouldScrollWebView = { !isVideoListExpanded && fullscreenController?.isFullscreen != true }
        )
        this.tvMouseController = mouseController
        if (isLayout(TV)) {
            attachTvMouse()
        }

        // Lifecycle-safe Fullscreen Player Controller (native HTML5 fullscreen + 1-tap iframe fullscreen)
        val fsController = SnifferFullscreenController(
            activity = activity,
            dialog = dlg,
            toolbarView = toolbar,
            fullscreenContainer = fsContainer,
            webViewProvider = { webView },
            isHiddenBehindPlayer = { playerReturnListener != null },
            onActivityDestroyed = { dlg.dismiss() }
        )
        this.fullscreenController = fsController

        dlg.setContentView(root)
        dlg.window?.apply {
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }

        // Handle hardware / remote Back + Hybrid TV Remote Control:
        // 1) Back: Dismiss redirect banner -> exit fullscreen -> collapse video list -> WebView back -> double-back to exit
        // 2) MENU / INFO / PLAY_PAUSE: Toggle Intercepted Videos list instantly
        // 3) CHANNEL_UP/DOWN or PAGE_UP/DOWN: Fast-scroll the WebView page
        // 4) When Intercepted Videos or Redirect Banner is open: use native D-pad focus for 1-tap selection
        // 5) Otherwise: route D-pad / OK to SnifferTvMouseController (auto-attaching on first D-pad press)
        dlg.setOnKeyListener { _, keyCode, event ->
            val redirectOpen = redirectBannerContainer?.visibility == View.VISIBLE
            when {
                keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP -> {
                    handleBackPress()
                    true
                }
                keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN -> true
                (keyCode == KeyEvent.KEYCODE_MENU ||
                    keyCode == KeyEvent.KEYCODE_INFO ||
                    keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                    keyCode == KeyEvent.KEYCODE_BOOKMARK) && event.action == KeyEvent.ACTION_UP -> {
                    setVideoListExpanded(!isVideoListExpanded)
                    true
                }
                (keyCode == KeyEvent.KEYCODE_CHANNEL_UP || keyCode == KeyEvent.KEYCODE_PAGE_UP) &&
                    event.action == KeyEvent.ACTION_DOWN -> {
                    val step = (activity.resources.displayMetrics.heightPixels * 0.45f).toInt()
                    webView?.scrollBy(0, -step)
                    true
                }
                (keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN || keyCode == KeyEvent.KEYCODE_PAGE_DOWN) &&
                    event.action == KeyEvent.ACTION_DOWN -> {
                    val step = (activity.resources.displayMetrics.heightPixels * 0.45f).toInt()
                    webView?.scrollBy(0, step)
                    true
                }
                urlEditText?.hasFocus() == true -> false
                isVideoListExpanded || redirectOpen -> {
                    // Let Android's native D-pad focus navigate overlay buttons directly
                    false
                }
                else -> {
                    val isDpadArrow = keyCode == KeyEvent.KEYCODE_DPAD_UP ||
                        keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                        keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                        keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                    if (isDpadArrow && event.action == KeyEvent.ACTION_DOWN && tvMouseController?.isAttached != true) {
                        attachTvMouse()
                    }
                    if (tvMouseController?.isAttached == true) {
                        tvMouseController?.onKeyEvent(event) == true
                    } else {
                        false
                    }
                }
            }
        }

        dlg.setOnDismissListener {
            cleanup()
        }

        dlg.show()
        fsController.attach()
        refreshVideoBadge()
        wv.loadUrl(initialUrl)
    }

    /**
     * Smart Back handling for both phone swipe-back / nav-back and TV remote Back:
     * 1. Dismisses redirect banner if open
     * 2. Exits fullscreen player (HTML5 native or 1-tap iframe fullscreen) if active
     * 3. Collapses Intercepted Videos list if expanded
     * 4. Navigates WebView back if history exists
     * 5. Requires double-press Back (within 2s) to exit the browser so accidental presses don't lose progress
     */
    private fun handleBackPress() {
        when {
            redirectBannerContainer?.visibility == View.VISIBLE -> {
                dismissRedirectBanner()
            }
            fullscreenController?.isFullscreen == true -> {
                fullscreenController?.exitFullscreen()
            }
            isVideoListExpanded -> {
                setVideoListExpanded(false)
            }
            webView?.canGoBack() == true -> {
                webView?.goBack()
            }
            else -> {
                val now = SystemClock.elapsedRealtime()
                if (now - lastBackPressMs <= 2000L) {
                    dialog?.dismiss()
                } else {
                    lastBackPressMs = now
                    Toast.makeText(activity, "Press Back again to close browser", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun buildToolbar(): LinearLayout {
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#1B1D24"))
            setPadding(dp(6), dp(6), dp(6), dp(6))
            elevation = dp(4).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        fun navButton(symbol: String, desc: String, onClick: () -> Unit): TextView {
            return TextView(activity).apply {
                text = symbol
                contentDescription = desc
                textSize = 17f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = roundedBg(Color.TRANSPARENT, 6)
                setPadding(dp(8), dp(6), dp(8), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    dp(36)
                ).apply { marginEnd = dp(2) }
                setOnClickListener { onClick() }
            }
        }

        // Back
        val back = navButton("←", "Back") {
            if (webView?.canGoBack() == true) webView?.goBack()
        }
        this.backButton = back
        bar.addView(back)

        // Forward
        val fwd = navButton("→", "Forward") {
            if (webView?.canGoForward() == true) webView?.goForward()
        }
        this.forwardButton = fwd
        bar.addView(fwd)

        // Reload
        val reload = navButton("↻", "Reload") {
            webView?.reload()
        }
        bar.addView(reload)

        // Editable URL bar
        val urlInput = EditText(activity).apply {
            setText(initialUrl)
            setTextColor(Color.parseColor("#E6E6E6"))
            setHintTextColor(Color.parseColor("#888888"))
            hint = "Enter URL"
            textSize = 12.5f
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            imeOptions = EditorInfo.IME_ACTION_GO
            background = roundedBg(Color.parseColor("#2A2D38"), 16)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply {
                marginStart = dp(4)
                marginEnd = dp(6)
            }
            setOnEditorActionListener { v, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_GO ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    val raw = v.text.toString().trim()
                    if (raw.isNotEmpty()) {
                        val target = if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) {
                            raw
                        } else {
                            "https://$raw"
                        }
                        approvedNavigationUrl = target
                        webView?.loadUrl(target)
                        clearFocus()
                        hideKeyboard(v)
                    }
                    true
                } else {
                    false
                }
            }
        }
        this.urlEditText = urlInput
        bar.addView(urlInput)

        // Web Video Caster-style Intercepted Videos Badge Pill
        val badge = TextView(activity).apply {
            text = "▶ 0"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(36)
            ).apply { marginEnd = dp(4) }
            setOnClickListener {
                setVideoListExpanded(!isVideoListExpanded)
            }
        }
        this.videoBadgeButton = badge
        bar.addView(badge)

        // AdBlock quick toggle
        val adBtn = TextView(activity).apply {
            text = "AD"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(36)
            ).apply { marginEnd = dp(2) }
            setOnClickListener {
                adBlockEnabled = !adBlockEnabled
                val domain = extractBaseDomain(SnifferUrlClassifier.extractHost(currentPageUrl))
                if (domain.isNotEmpty()) {
                    updateSitePrefSet(SITE_ADBLOCK_OFF_KEY, domain, add = !adBlockEnabled)
                }
                refreshAdBlockButton()
                Toast.makeText(
                    activity,
                    if (adBlockEnabled) "AdBlock ON — reloading" else "AdBlock OFF (saved for site) — reloading",
                    Toast.LENGTH_SHORT
                ).show()
                webView?.reload()
            }
        }
        this.adBlockButton = adBtn
        refreshAdBlockButton()
        bar.addView(adBtn)

        // 1-Tap Fullscreen Player Mode button (great for iframe-only players like Abyssplayer)
        val fsBtn = navButton("⛶", "Fullscreen Player") {
            setVideoListExpanded(false)
            dismissRedirectBanner()
            fullscreenController?.toggleIframeFullscreen()
        }
        bar.addView(fsBtn)

        // Overflow menu (External Browser, Desktop UA, Clear Videos, Fullscreen Player)
        val moreBtn = navButton("⋮", "More") {}
        moreBtn.setOnClickListener { showOverflowMenu(it) }
        bar.addView(moreBtn)

        // Close button
        val closeBtn = navButton("✕", "Close") {
            dialog?.dismiss()
        }
        bar.addView(closeBtn)

        return bar
    }

    private fun attachTvMouse() {
        val root = rootContainer ?: return
        webView?.apply {
            isFocusable = false
            isFocusableInTouchMode = false
        }
        tvMouseController?.attach(root)
    }

    private fun detachTvMouse() {
        tvMouseController?.detach()
        webView?.apply {
            isFocusable = true
            isFocusableInTouchMode = true
        }
    }

    private fun showOverflowMenu(anchor: View) {
        val bookmarks = loadBookmarks()
        val popup = PopupMenu(activity, anchor)
        popup.menu.add(0, 1, 0, "Open in External Browser")
        popup.menu.add(0, 2, 1, if (desktopMode) "Switch to Mobile Site" else "Switch to Desktop Site")
        popup.menu.add(0, 5, 2, "Bookmark This Page")
        popup.menu.add(0, 6, 3, "Bookmarks (${bookmarks.size})")
        popup.menu.add(0, 3, 4, "Clear Detected Videos (${capturedVideos.size})")
        popup.menu.add(
            0,
            4,
            5,
            if (tvMouseController?.isAttached == true) "Hide TV Mouse Cursor" else "Show TV Mouse Cursor"
        )
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    activity.openBrowser(currentPageUrl)
                    true
                }
                2 -> {
                    desktopMode = !desktopMode
                    val domain = extractBaseDomain(SnifferUrlClassifier.extractHost(currentPageUrl))
                    if (domain.isNotEmpty()) {
                        updateSitePrefSet(SITE_DESKTOP_ON_KEY, domain, add = desktopMode)
                    }
                    webView?.settings?.userAgentString =
                        if (desktopMode) DESKTOP_USER_AGENT else MOBILE_USER_AGENT
                    Toast.makeText(
                        activity,
                        if (desktopMode) "Desktop mode enabled (saved for site)" else "Mobile mode enabled",
                        Toast.LENGTH_SHORT
                    ).show()
                    webView?.reload()
                    true
                }
                3 -> {
                    capturedVideos.clear()
                    capturedSubtitles.clear()
                    refreshVideoBadge()
                    refreshVideoListUi()
                    true
                }
                4 -> {
                    if (tvMouseController?.isAttached == true) {
                        detachTvMouse()
                    } else {
                        attachTvMouse()
                    }
                    true
                }
                5 -> {
                    addCurrentPageBookmark()
                    true
                }
                6 -> {
                    showBookmarksDialog()
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun getSitePrefSet(key: String): MutableSet<String> {
        val raw = runCatching { getKey<Array<String>>(key) }.getOrNull() ?: emptyArray()
        return raw.toMutableSet()
    }

    private fun updateSitePrefSet(key: String, domain: String, add: Boolean) {
        val set = getSitePrefSet(key)
        if (add) set.add(domain) else set.remove(domain)
        runCatching { setKey(key, set.toTypedArray()) }
    }

    private fun loadBookmarks(): List<Pair<String, String>> {
        val raw = runCatching { getKey<Array<String>>(BOOKMARKS_KEY) }.getOrNull() ?: return emptyList()
        return raw.mapNotNull { entry ->
            val sep = entry.indexOf("|||")
            if (sep <= 0) null else entry.substring(0, sep) to entry.substring(sep + 3)
        }
    }

    private fun saveBookmarks(list: List<Pair<String, String>>) {
        runCatching {
            setKey(BOOKMARKS_KEY, list.map { "${it.first}|||${it.second}" }.toTypedArray())
        }
    }

    private fun addCurrentPageBookmark() {
        val url = currentPageUrl.takeIf { it.startsWith("http", ignoreCase = true) } ?: return
        val title = webView?.title?.takeIf { it.isNotBlank() }
            ?: SnifferUrlClassifier.extractHost(url).ifBlank { url }
        val existing = loadBookmarks().toMutableList()
        existing.removeAll { it.second == url }
        existing.add(0, title to url)
        saveBookmarks(existing.take(30))
        Toast.makeText(activity, "Bookmarked: $title", Toast.LENGTH_SHORT).show()
    }

    private fun showBookmarksDialog() {
        val bookmarks = loadBookmarks()
        if (bookmarks.isEmpty()) {
            Toast.makeText(activity, "No bookmarks saved yet", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = bookmarks.map { (title, url) ->
            "$title\n${SnifferUrlClassifier.extractHost(url)}"
        }.toTypedArray()

        AlertDialog.Builder(activity)
            .setTitle("Sniffer Bookmarks")
            .setItems(labels) { _, which ->
                val (_, targetUrl) = bookmarks.getOrNull(which) ?: return@setItems
                approvedNavigationUrl = targetUrl
                webView?.loadUrl(targetUrl)
            }
            .setNeutralButton("Clear All") { _, _ ->
                saveBookmarks(emptyList())
                Toast.makeText(activity, "Bookmarks cleared", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun buildVideoListPanel(): LinearLayout {
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            elevation = dp(12).toFloat()
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F2181A22"))
                setStroke(dp(1), Color.parseColor("#33FFFFFF"))
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }

        // Panel Header
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#232634"))
            setPadding(dp(12), dp(8), dp(8), dp(8))
        }

        val titleTv = TextView(activity).apply {
            text = "Intercepted Videos (0)"
            setTextColor(Color.WHITE)
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        this.videoPanelHeaderText = titleTv
        header.addView(titleTv)

        val clearBtn = TextView(activity).apply {
            text = "Clear"
            setTextColor(Color.parseColor("#FF8A80"))
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener {
                capturedVideos.clear()
                capturedSubtitles.clear()
                refreshVideoBadge()
                refreshVideoListUi()
            }
        }
        header.addView(clearBtn)

        val hideBtn = TextView(activity).apply {
            text = "▲ Hide"
            setTextColor(Color.parseColor("#B0BEC5"))
            textSize = 12.5f
            setPadding(dp(10), dp(4), dp(8), dp(4))
            setOnClickListener { setVideoListExpanded(false) }
        }
        header.addView(hideBtn)

        panel.addView(header)

        // Scrollable list of captured videos (max height ~52% of screen)
        val maxPanelHeight = (activity.resources.displayMetrics.heightPixels * 0.52f).toInt()
        val scroll = object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val boundedSpec = MeasureSpec.makeMeasureSpec(maxPanelHeight, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, boundedSpec)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(10))
        }
        this.videoListContainer = listContainer
        scroll.addView(listContainer)
        panel.addView(scroll)

        return panel
    }

    private fun buildRedirectBanner(): LinearLayout {
        val banner = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            elevation = dp(14).toFloat()
            background = roundedBg(
                fillColor = Color.parseColor("#F51E2230"),
                radiusDp = 12,
                strokeColor = Color.parseColor("#FFB300"),
                strokeWidthDp = 1
            )
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply {
                setMargins(dp(10), dp(10), dp(10), dp(12))
            }
        }

        val titleTv = TextView(activity).apply {
            text = "Redirect Detected"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFE082"))
        }
        this.redirectTitleText = titleTv
        banner.addView(titleTv)

        val urlTv = TextView(activity).apply {
            text = ""
            textSize = 11.5f
            setTextColor(Color.parseColor("#CFD8DC"))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.MIDDLE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(3)
                bottomMargin = dp(8)
            }
        }
        this.redirectUrlText = urlTv
        banner.addView(urlTv)

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }

        val blockBtn = TextView(activity).apply {
            text = "Block (${REDIRECT_TIMEOUT_SECONDS}s)"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FF8A80"))
            background = focusableButtonBg(Color.parseColor("#382328"), 8)
            isFocusable = true
            setPadding(dp(12), dp(7), dp(12), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
        }
        this.redirectBlockBtn = blockBtn
        btnRow.addView(blockBtn)

        val alwaysBtn = TextView(activity).apply {
            text = "Always Allow"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = focusableButtonBg(Color.parseColor("#2E7D32"), 8)
            isFocusable = true
            setPadding(dp(12), dp(7), dp(12), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
        }
        this.redirectAlwaysBtn = alwaysBtn
        btnRow.addView(alwaysBtn)

        val allowBtn = TextView(activity).apply {
            text = "Allow"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#111111"))
            background = focusableButtonBg(Color.parseColor("#FFB300"), 8)
            isFocusable = true
            setPadding(dp(14), dp(7), dp(14), dp(7))
        }
        this.redirectAllowBtn = allowBtn
        btnRow.addView(allowBtn)

        banner.addView(btnRow)
        return banner
    }

    private fun extractBaseDomain(host: String): String {
        val clean = host.lowercase().removePrefix("www.")
        val parts = clean.split(".")
        return if (parts.size >= 2) parts.takeLast(2).joinToString(".") else clean
    }

    private fun buildRedirectHeaders(
        requestHeaders: Map<String, String>?,
        fallbackReferer: String
    ): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val existingReferer = requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Referer", ignoreCase = true) }
            ?.value
        val referer = existingReferer?.takeIf { it.isNotBlank() }
            ?: fallbackReferer.takeIf { it.startsWith("http", ignoreCase = true) }
        if (!referer.isNullOrBlank()) {
            out["Referer"] = referer
        }
        return out
    }

    /**
     * Evaluates a cross-domain navigation or popup:
     * - Auto-allows same base domain, session-approved domains, embed player paths, or direct videos.
     * - Auto-blocks non-HTTP schemes, known ad domains, and session-blocked domains.
     * - Otherwise blocks immediately and shows a non-stacking bottom confirmation banner that
     *   auto-rejects after [REDIRECT_TIMEOUT_SECONDS] seconds if the user ignores it.
     *
     * Preserves the original `Referer` header when the user approves a redirect so sites like
     * CimaLight / CimaNow that validate `Referer` on their redirect chain work properly.
     *
     * Returns `true` if the navigation should be intercepted/blocked right now, `false` to allow.
     */
    private fun handleNavigationPolicy(
        nextUrl: String,
        isPopup: Boolean,
        requestHeaders: Map<String, String>? = null
    ): Boolean {
        val scheme = try { Uri.parse(nextUrl).scheme?.lowercase() } catch (_: Exception) { null }
        if (scheme != "http" && scheme != "https") {
            Log.d(TAG, "Blocked non-HTTP scheme: $scheme ($nextUrl)")
            return true
        }

        if (adBlockEnabled && SnifferAdBlocker.shouldBlockRequest(nextUrl)) {
            Log.d(TAG, "Blocked ad redirect: $nextUrl")
            return true
        }

        // Explicitly approved by user (from URL bar or Redirect Confirmation Banner)
        if (approvedNavigationUrl == nextUrl) {
            approvedNavigationUrl = null
            return false
        }

        val currentHost = SnifferUrlClassifier.extractHost(currentPageUrl)
        val nextHost = SnifferUrlClassifier.extractHost(nextUrl)
        val currentBase = extractBaseDomain(currentHost)
        val nextBase = extractBaseDomain(nextHost)

        // Same base domain (e.g. www.site.com <-> m.site.com) -> allow silently
        if (currentBase.isNotEmpty() && currentBase == nextBase) {
            return false
        }

        // User already chose "Always Allow" for this domain in this session
        if (nextBase.isNotEmpty() && sessionAllowedBaseDomains.contains(nextBase)) {
            return false
        }

        // User already blocked this domain in this session -> silently drop
        if (nextBase.isNotEmpty() && sessionBlockedBaseDomains.contains(nextBase)) {
            Log.d(TAG, "Auto-blocked previously rejected domain: $nextBase")
            return true
        }

        // Auto-allow direct video URLs and standard embed player paths (/e/, /v/, /f/, /embed/)
        val first80 = nextUrl.take(80).lowercase()
        if (SnifferUrlClassifier.isVideoUrl(nextUrl) ||
            first80.contains("/e/") ||
            first80.contains("/v/") ||
            first80.contains("/f/") ||
            first80.contains("/embed/")
        ) {
            return false
        }

        // Cross-domain redirect or popup -> block for now and prompt user with auto-reject timer
        val preservedHeaders = buildRedirectHeaders(requestHeaders, currentPageUrl)
        showRedirectConfirmation(nextUrl, nextHost.ifBlank { nextBase }, nextBase, isPopup, preservedHeaders)
        return true
    }

    private fun showRedirectConfirmation(
        targetUrl: String,
        displayHost: String,
        baseDomain: String,
        isPopup: Boolean,
        preservedHeaders: Map<String, String>
    ) {
        scope.launch {
            // Avoid stacking multiple prompts for rapid ad bursts; keep the current prompt visible
            if (pendingRedirectUrl != null && redirectBannerContainer?.visibility == View.VISIBLE) {
                Log.d(TAG, "Redirect prompt already active, ignoring burst redirect to $displayHost")
                return@launch
            }

            pendingRedirectUrl = targetUrl
            redirectTitleText?.text = if (isPopup) {
                "Popup Redirect → $displayHost"
            } else {
                "Redirect → $displayHost"
            }
            redirectUrlText?.text = targetUrl
            redirectBannerContainer?.visibility = View.VISIBLE
            if (tvMouseController?.isAttached == true) {
                redirectAllowBtn?.post { redirectAllowBtn?.requestFocus() }
            }

            redirectAllowBtn?.setOnClickListener {
                dismissRedirectBanner()
                approvedNavigationUrl = targetUrl
                try { CookieManager.getInstance().flush() } catch (_: Exception) {}
                if (preservedHeaders.isNotEmpty()) {
                    webView?.loadUrl(targetUrl, preservedHeaders)
                } else {
                    webView?.loadUrl(targetUrl)
                }
            }

            redirectAlwaysBtn?.setOnClickListener {
                if (baseDomain.isNotEmpty()) {
                    sessionAllowedBaseDomains.add(baseDomain)
                }
                dismissRedirectBanner()
                approvedNavigationUrl = targetUrl
                try { CookieManager.getInstance().flush() } catch (_: Exception) {}
                if (preservedHeaders.isNotEmpty()) {
                    webView?.loadUrl(targetUrl, preservedHeaders)
                } else {
                    webView?.loadUrl(targetUrl)
                }
            }

            redirectBlockBtn?.setOnClickListener {
                if (baseDomain.isNotEmpty()) {
                    sessionBlockedBaseDomains.add(baseDomain)
                }
                dismissRedirectBanner()
            }

            redirectCountdownJob?.cancel()
            redirectCountdownJob = scope.launch {
                for (remaining in REDIRECT_TIMEOUT_SECONDS downTo 1) {
                    redirectBlockBtn?.text = "Block (${remaining}s)"
                    delay(1000L)
                }
                // Timed out -> auto-reject silently
                Log.d(TAG, "Auto-rejected redirect after ${REDIRECT_TIMEOUT_SECONDS}s: $displayHost")
                dismissRedirectBanner()
            }
        }
    }

    private fun dismissRedirectBanner() {
        redirectCountdownJob?.cancel()
        redirectCountdownJob = null
        pendingRedirectUrl = null
        redirectBannerContainer?.visibility = View.GONE
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView {
        val wv = WebView(activity).apply {
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                @Suppress("DEPRECATION")
                databaseEnabled = true
                useWideViewPort = true
                loadWithOverviewMode = true
                builtInZoomControls = true
                displayZoomControls = false
                cacheMode = WebSettings.LOAD_DEFAULT
                userAgentString = if (desktopMode) DESKTOP_USER_AGENT else MOBILE_USER_AGENT
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                mediaPlaybackRequiresUserGesture = false
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(true)
            }
        }

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(wv, true)
        }

        wv.addJavascriptInterface(SnifferBridge(), "SnifferBridge")

        wv.webViewClient = object : WebViewClient() {

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val reqUrl = request?.url?.toString() ?: return null
                val headers = request.requestHeaders ?: emptyMap()

                // 1. Ad blocking (unless disabled or on an adblock-sensitive host)
                val sensitiveHost = SnifferAdBlocker.isAdblockSensitive(currentPageUrl) ||
                    SnifferAdBlocker.isAdblockSensitive(reqUrl)
                if (adBlockEnabled && !sensitiveHost && SnifferAdBlocker.shouldBlockRequest(reqUrl)) {
                    return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                }

                // 2. Real video stream detection (URL patterns + Chromium media headers)
                if (SnifferUrlClassifier.isVideoRequest(reqUrl, headers)) {
                    val isHeaderOnly = !SnifferUrlClassifier.isVideoUrl(reqUrl)
                    captureVideo(
                        rawUrl = reqUrl,
                        source = if (isHeaderOnly) "Media" else "Network",
                        requestHeaders = headers,
                        pageUrl = currentPageUrl
                    )
                } else if (SnifferUrlClassifier.isSubtitleUrl(reqUrl)) {
                    captureSubtitle(reqUrl, headers)
                }

                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val nextUrl = request?.url?.toString() ?: return false
                // Only apply cross-domain redirect guard to main-frame navigations;
                // subframes (player embeds) are allowed to load inside their iframe.
                if (request.isForMainFrame == false) {
                    val scheme = request.url?.scheme?.lowercase()
                    if (scheme != null && scheme != "http" && scheme != "https") return true
                    if (adBlockEnabled && SnifferAdBlocker.shouldBlockRequest(nextUrl)) return true
                    return false
                }
                return handleNavigationPolicy(nextUrl, isPopup = false, requestHeaders = request.requestHeaders)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                if (!url.isNullOrBlank()) {
                    currentPageUrl = url
                    urlEditText?.let { et ->
                        if (!et.hasFocus()) et.setText(url)
                    }
                }
                updateNavButtons()
                view?.evaluateJavascript(SnifferJsHooks.FINGERPRINT_SPOOF_JS, null)
                super.onPageStarted(view, url, favicon)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (!url.isNullOrBlank()) {
                    currentPageUrl = url
                    urlEditText?.let { et ->
                        if (!et.hasFocus()) et.setText(url)
                    }
                }
                updateNavButtons()

                val sensitiveHost = SnifferAdBlocker.isAdblockSensitive(currentPageUrl)
                if (adBlockEnabled && !sensitiveHost) {
                    view?.evaluateJavascript(SnifferAdBlocker.AD_BLOCK_CSS, null)
                    view?.evaluateJavascript(SnifferAdBlocker.AD_BLOCK_JS, null)
                }
                view?.evaluateJavascript(SnifferJsHooks.PASSIVE_SNIFFER_JS, null)
                try { CookieManager.getInstance().flush() } catch (_: Exception) {}
                super.onPageFinished(view, url)
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progressBar?.apply {
                    if (newProgress in 1..99) {
                        visibility = View.VISIBLE
                        progress = newProgress
                    } else {
                        visibility = View.GONE
                    }
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                // CRITICAL: While in fullscreen video playback (e.g. Abyssplayer), refuse all
                // window.open popups by returning false. Returning true causes Chromium to
                // immediately exit HTML5 fullscreen (onHideCustomView), resetting rotation and
                // showing the toolbar whenever the user taps player controls.
                if (fullscreenController?.isFullscreen == true) {
                    Log.d(TAG, "Blocked popup during fullscreen playback")
                    return false
                }
                // Swallow popup windows (almost always popunder ads); if a user genuinely
                // clicks a target="_blank" link to the same site, load it in the current tab.
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val tempWebView = WebView(activity)
                tempWebView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        v: WebView?,
                        req: WebResourceRequest?
                    ): Boolean {
                        val popupUrl = req?.url?.toString()
                        if (!popupUrl.isNullOrBlank()) {
                            // If allowed by policy (same domain, approved host, embed/video), load in current tab
                            // with preserved Referer; otherwise handleNavigationPolicy shows the 8s confirmation banner.
                            if (!handleNavigationPolicy(popupUrl, isPopup = true, requestHeaders = req.requestHeaders)) {
                                approvedNavigationUrl = popupUrl
                                val headers = buildRedirectHeaders(req.requestHeaders, currentPageUrl)
                                if (headers.isNotEmpty()) {
                                    webView?.loadUrl(popupUrl, headers)
                                } else {
                                    webView?.loadUrl(popupUrl)
                                }
                            }
                        }
                        // Defer destruction so Chromium finishes the callback cleanly without AwContents warnings
                        v?.post {
                            try {
                                v.stopLoading()
                                v.destroy()
                            } catch (_: Exception) {
                            }
                        }
                        return true
                    }
                }
                transport.webView = tempWebView
                resultMsg.sendToTarget()
                return true
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                setVideoListExpanded(false)
                dismissRedirectBanner()
                fullscreenController?.showCustomView(view, callback)
            }

            override fun onHideCustomView() {
                fullscreenController?.hideCustomView()
            }
        }

        return wv
    }

    inner class SnifferBridge {
        @JavascriptInterface
        fun onSourceFound(url: String?, label: String?, pageUrl: String?) {
            if (url.isNullOrBlank()) return
            val effectivePage = pageUrl?.takeIf { it.isNotBlank() } ?: currentPageUrl
            val isVerifiedMediaResponse = label == "M3U8" || label == "XHR-CT" || label == "Fetch-CT"
            if (SnifferUrlClassifier.isVideoUrl(url) ||
                (isVerifiedMediaResponse && SnifferUrlClassifier.isPlayableCapture(url))
            ) {
                captureVideo(
                    rawUrl = url,
                    source = label?.takeIf { it.isNotBlank() } ?: "JS",
                    requestHeaders = emptyMap(),
                    pageUrl = effectivePage
                )
            } else if (SnifferUrlClassifier.isSubtitleUrl(url)) {
                captureSubtitle(url, emptyMap())
            }
        }
    }

    private fun captureVideo(
        rawUrl: String,
        source: String,
        requestHeaders: Map<String, String>,
        pageUrl: String
    ) {
        val canonical = SnifferUrlClassifier.canonicalizeUrl(rawUrl)
        if (!SnifferUrlClassifier.isPlayableCapture(canonical)) return

        val existingIndex = capturedVideos.indexOfFirst { it.url == canonical }
        val isNetworkCapture = requestHeaders.isNotEmpty()
        // If already captured, only upgrade if this is a real Network capture replacing a weaker JS capture
        if (existingIndex >= 0) {
            val existing = capturedVideos[existingIndex]
            if (!isNetworkCapture || existing.source == "Network" || existing.source == "Media") {
                return
            }
        }

        // Preserve exact Chromium headers (Referer, Origin, User-Agent, Authorization, Cookie, etc.)
        // while stripping Chromium-internal / hop-by-hop headers that can confuse ExoPlayer or VLC.
        val ignoredHeaders = setOf(
            "host", "accept-encoding", "range", "connection", "content-length",
            "upgrade-insecure-requests", "sec-fetch-site", "sec-fetch-mode",
            "sec-fetch-dest", "sec-fetch-user", "sec-ch-ua", "sec-ch-ua-mobile",
            "sec-ch-ua-platform", "priority", "pragma", "cache-control"
        )
        val mergedHeaders = LinkedHashMap<String, String>()
        var referer = ""
        for ((k, v) in requestHeaders) {
            val lowerKey = k.lowercase()
            when {
                lowerKey == "referer" -> referer = v
                lowerKey !in ignoredHeaders && v.isNotBlank() -> mergedHeaders[k] = v
            }
        }
        if (referer.isBlank() && pageUrl.startsWith("http", ignoreCase = true)) {
            referer = pageUrl
        }
        if (mergedHeaders.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
            mergedHeaders["User-Agent"] = if (desktopMode) DESKTOP_USER_AGENT else MOBILE_USER_AGENT
        }
        // Only synthesize Origin for HLS manifests if the browser didn't send one;
        // do NOT fabricate Origin on progressive MP4s where some CDNs reject unexpected Origin headers.
        val isHls = SnifferUrlClassifier.inferLinkType(canonical) == com.lagradost.cloudstream3.utils.ExtractorLinkType.M3U8
        if (isHls &&
            mergedHeaders.keys.none { it.equals("Origin", ignoreCase = true) } &&
            referer.startsWith("http", ignoreCase = true)
        ) {
            try {
                val uri = Uri.parse(referer)
                if (!uri.scheme.isNullOrBlank() && !uri.host.isNullOrBlank()) {
                    mergedHeaders["Origin"] = "${uri.scheme}://${uri.host}"
                }
            } catch (_: Exception) {
            }
        }
        try {
            if (mergedHeaders.keys.none { it.equals("Cookie", ignoreCase = true) }) {
                val cm = CookieManager.getInstance()
                val cookie = cm.getCookie(canonical)
                    ?.takeIf { it.isNotBlank() }
                    ?: run {
                        // Fall back to Referer cookies only if same base domain (e.g. player CDN subdomain)
                        val streamBase = extractBaseDomain(SnifferUrlClassifier.extractHost(canonical))
                        val refBase = extractBaseDomain(SnifferUrlClassifier.extractHost(referer))
                        if (streamBase.isNotEmpty() && streamBase == refBase) {
                            cm.getCookie(referer)?.takeIf { it.isNotBlank() }
                        } else {
                            null
                        }
                    }
                if (!cookie.isNullOrBlank()) {
                    mergedHeaders["Cookie"] = cookie
                }
            }
        } catch (_: Exception) {
        }

        val (qualityVal, qualityLbl) = SnifferUrlClassifier.inferQuality(canonical)
        val isMaster = SnifferUrlClassifier.isMasterM3u8(canonical)
        val badge = SnifferUrlClassifier.formatBadge(canonical)

        val item = CapturedVideo(
            url = canonical,
            formatBadge = badge,
            qualityValue = qualityVal,
            qualityLabel = qualityLbl,
            source = source,
            headers = mergedHeaders,
            referer = referer,
            isMaster = isMaster
        )

        if (existingIndex >= 0) {
            capturedVideos[existingIndex] = item
            Log.i(TAG, "Upgraded video headers [$badge $qualityLbl] ($source, ref=${referer.take(50)}): ${canonical.take(120)}")
        } else {
            capturedVideos.add(item)
            Log.i(TAG, "Captured video #${capturedVideos.size} [$badge $qualityLbl] ($source, ref=${referer.take(50)}): ${canonical.take(120)}")
            // Lightweight async HEAD probe for progressive direct files (MP4/MKV/WEBM) to display file size
            // without ever deleting items if HEAD fails or is unsupported.
            if (!isHls) {
                probeDirectVideoSize(item)
            }
        }

        scope.launch {
            refreshVideoBadge(pulse = existingIndex < 0)
            if (isVideoListExpanded) {
                refreshVideoListUi()
            }
        }
    }

    private fun probeDirectVideoSize(video: CapturedVideo) {
        scope.launch(Dispatchers.IO) {
            var conn: java.net.HttpURLConnection? = null
            try {
                conn = (java.net.URL(video.url).openConnection() as? java.net.HttpURLConnection) ?: return@launch
                conn.requestMethod = "HEAD"
                conn.connectTimeout = 4000
                conn.readTimeout = 4000
                conn.instanceFollowRedirects = true
                if (video.referer.isNotBlank()) conn.setRequestProperty("Referer", video.referer)
                for ((k, v) in video.headers) {
                    conn.setRequestProperty(k, v)
                }
                val code = conn.responseCode
                if (code in 200..299) {
                    val len = conn.contentLengthLong
                    if (len > 0L) {
                        val idx = capturedVideos.indexOfFirst { it.url == video.url }
                        if (idx >= 0 && !isCleanedUp) {
                            capturedVideos[idx] = capturedVideos[idx].copy(contentLengthBytes = len)
                            withContext(Dispatchers.Main) {
                                if (isVideoListExpanded) refreshVideoListUi()
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Non-fatal: some CDNs disallow HEAD; keep the video entry untouched
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
    }

    private fun formatFileSize(bytes: Long): String {
        if (bytes <= 0L) return ""
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format(java.util.Locale.US, "%.2f GB", gb)
            mb >= 1.0 -> String.format(java.util.Locale.US, "%.0f MB", mb)
            else -> String.format(java.util.Locale.US, "%.0f KB", kb)
        }
    }

    private fun captureSubtitle(rawUrl: String, requestHeaders: Map<String, String>) {
        val clean = rawUrl.trim()
        if (capturedSubtitles.any { it.url == clean }) return
        val filename = try {
            Uri.parse(clean).lastPathSegment?.substringBefore('?') ?: "Subtitle"
        } catch (_: Exception) {
            "Subtitle"
        }
        capturedSubtitles.add(CapturedSubtitle(clean, filename, requestHeaders))
    }

    private fun sortedVideos(): List<CapturedVideo> {
        // Full streams first (pushing confirmed tiny <1.5 MB clips below), then most recently detected first
        return capturedVideos.sortedWith(
            compareBy<CapturedVideo> { it.contentLengthBytes in 1L until SHORT_CLIP_BYTES }
                .thenByDescending { it.detectedAt }
                .thenByDescending { it.isMaster }
                .thenByDescending { it.qualityValue }
        )
    }

    private fun setVideoListExpanded(expanded: Boolean) {
        isVideoListExpanded = expanded
        videoPanelContainer?.visibility = if (expanded) View.VISIBLE else View.GONE
        if (expanded) {
            refreshVideoListUi()
        }
    }

    private fun refreshVideoBadge(pulse: Boolean = false) {
        val count = capturedVideos.size
        videoBadgeButton?.apply {
            text = "▶ $count"
            if (count > 0) {
                setTextColor(Color.parseColor("#111111"))
                background = roundedBg(Color.parseColor("#FFB300"), 16)
            } else {
                setTextColor(Color.parseColor("#B0BEC5"))
                background = roundedBg(Color.parseColor("#2E3240"), 16)
            }
            if (pulse && count > 0) {
                animate().scaleX(1.16f).scaleY(1.16f).setDuration(140).withEndAction {
                    animate().scaleX(1f).scaleY(1f).setDuration(140).start()
                }.start()
            }
        }
        videoPanelHeaderText?.text = "Intercepted Videos ($count)"
    }

    private fun refreshAdBlockButton() {
        adBlockButton?.apply {
            if (adBlockEnabled) {
                setTextColor(Color.parseColor("#A5D6A7"))
                background = roundedBg(Color.parseColor("#1E3A24"), 12, Color.parseColor("#4CAF50"), 1)
            } else {
                setTextColor(Color.parseColor("#9E9E9E"))
                background = roundedBg(Color.parseColor("#2A2D38"), 12)
            }
        }
    }

    private fun updateNavButtons() {
        backButton?.alpha = if (webView?.canGoBack() == true) 1.0f else 0.35f
        forwardButton?.alpha = if (webView?.canGoForward() == true) 1.0f else 0.35f
    }

    private fun refreshVideoListUi() {
        val container = videoListContainer ?: return
        container.removeAllViews()

        val videos = sortedVideos()
        videoPanelHeaderText?.text = "Intercepted Videos (${videos.size})"

        if (videos.isEmpty()) {
            val tvHint = if (isLayout(TV) || tvMouseController?.isAttached == true) {
                "\n\nTV Remote: D-pad moves cursor • OK clicks • Menu opens video list • Ch+/Ch- scrolls"
            } else {
                ""
            }
            val emptyTv = TextView(activity).apply {
                text = "No videos intercepted yet.\nNavigate to a video and press Play — real streams (.m3u8, .mp4, etc.) will appear here automatically.$tvHint"
                setTextColor(Color.parseColor("#B0BEC5"))
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(20), dp(16), dp(20))
            }
            container.addView(emptyTv)
            return
        }

        var firstPlayView: View? = null
        videos.forEachIndexed { idx, video ->
            val (rowView, playBtn) = buildVideoRow(video, idx)
            if (idx == 0) firstPlayView = playBtn
            container.addView(rowView)
        }
        if (tvMouseController?.isAttached == true) {
            firstPlayView?.post { firstPlayView?.requestFocus() }
        }
    }

    private fun buildVideoRow(video: CapturedVideo, index: Int): Pair<View, View> {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(Color.parseColor("#242836"), 10, Color.parseColor("#353A4D"), 1)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                if (index > 0) topMargin = dp(8)
            }
        }

        // Top badges row: Format + Quality + Source
        val badgeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val formatColor = when {
            video.isMaster -> Color.parseColor("#2E7D32")
            video.formatBadge == "HLS" -> Color.parseColor("#1565C0")
            video.formatBadge == "MP4" -> Color.parseColor("#6A1B9A")
            else -> Color.parseColor("#455A64")
        }

        badgeRow.addView(TextView(activity).apply {
            text = video.formatBadge
            textSize = 10.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundedBg(formatColor, 6)
            setPadding(dp(6), dp(2), dp(6), dp(2))
        })

        if (video.qualityLabel.isNotBlank()) {
            badgeRow.addView(TextView(activity).apply {
                text = video.qualityLabel
                textSize = 10.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#FFE082"))
                background = roundedBg(Color.parseColor("#3E3320"), 6)
                setPadding(dp(6), dp(2), dp(6), dp(2))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(6) }
            })
        }

        if (video.contentLengthBytes > 0L) {
            val isShort = video.contentLengthBytes < SHORT_CLIP_BYTES
            val sizeText = formatFileSize(video.contentLengthBytes)
            badgeRow.addView(TextView(activity).apply {
                text = if (isShort) "Short ($sizeText)" else sizeText
                textSize = 10.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (isShort) Color.parseColor("#FFAB91") else Color.parseColor("#B2DFDB"))
                background = roundedBg(if (isShort) Color.parseColor("#3B2420") else Color.parseColor("#1D3634"), 6)
                setPadding(dp(6), dp(2), dp(6), dp(2))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(6) }
            })
        }

        val host = SnifferUrlClassifier.extractHost(video.url).ifBlank { "stream" }
        badgeRow.addView(TextView(activity).apply {
            text = "$host  •  ${video.source}"
            textSize = 11.5f
            setTextColor(Color.parseColor("#B0BEC5"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
            }
        })

        card.addView(badgeRow)

        // URL preview
        card.addView(TextView(activity).apply {
            text = video.url
            textSize = 11f
            setTextColor(Color.parseColor("#8A93A6"))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.MIDDLE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(8)
            }
        })

        // Action buttons row: [Quick Cast if connected] | Copy | External | Play in CloudStream
        val actionsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }

        val activeCastSession = CastSessionManager.activeSession.value
        val activeCastDevice = if (activeCastSession != null &&
            activeCastSession.state.value != CastSessionState.DISCONNECTED &&
            activeCastSession.state.value != CastSessionState.ERROR
        ) activeCastSession.device else null

        if (activeCastDevice != null) {
            val quickCastBtn = TextView(activity).apply {
                text = "Cast"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                background = focusableButtonBg(Color.parseColor("#2E7D32"), 8)
                isFocusable = true
                setPadding(dp(12), dp(7), dp(12), dp(7))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
                setOnClickListener { performCast(activeCastDevice, video) }
            }
            actionsRow.addView(quickCastBtn)
        }

        val copyBtn = TextView(activity).apply {
            text = "Copy"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#CFD8DC"))
            background = focusableButtonBg(Color.parseColor("#323748"), 8)
            isFocusable = true
            setPadding(dp(12), dp(7), dp(12), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            setOnClickListener { copyUrlToClipboard(video.url) }
        }
        actionsRow.addView(copyBtn)

        val externalBtn = TextView(activity).apply {
            text = "External"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = focusableButtonBg(Color.parseColor("#3949AB"), 8)
            isFocusable = true
            setPadding(dp(14), dp(7), dp(14), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            setOnClickListener { showExternalPlayerPicker(video) }
        }
        actionsRow.addView(externalBtn)

        val playInAppBtn = TextView(activity).apply {
            text = "▶ CloudStream"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#111111"))
            background = focusableButtonBg(Color.parseColor("#FFB300"), 8)
            isFocusable = true
            setPadding(dp(14), dp(7), dp(14), dp(7))
            setOnClickListener { playInCloudStream(video) }
        }
        actionsRow.addView(playInAppBtn)

        card.addView(actionsRow)
        card.setOnClickListener { playInCloudStream(video) }

        return card to playInAppBtn
    }

    private suspend fun buildExtractorLink(video: CapturedVideo): ExtractorLink {
        val labelParts = listOfNotNull(
            mediaTitle?.takeIf { it.isNotBlank() },
            video.formatBadge,
            video.qualityLabel.takeIf { it.isNotBlank() }
        )
        val displayName = labelParts.joinToString(" • ").ifBlank { video.formatBadge }
        return newExtractorLink(
            source = "Sniffer (${SnifferUrlClassifier.extractHost(video.url)})",
            name = displayName,
            url = video.url,
            type = SnifferUrlClassifier.inferLinkType(video.url)
        ) {
            this.referer = video.referer
            this.headers = video.headers
            this.quality = video.qualityValue
        }
    }

    private fun buildSubtitleDataList(): List<SubtitleData> {
        return capturedSubtitles.map { sub ->
            SubtitleData(
                originalName = sub.name,
                nameSuffix = "",
                url = sub.url,
                origin = SubtitleOrigin.URL,
                mimeType = when {
                    sub.url.contains(".srt", ignoreCase = true) -> "application/x-subrip"
                    sub.url.contains(".ass", ignoreCase = true) ||
                        sub.url.contains(".ssa", ignoreCase = true) -> "text/x-ssa"
                    else -> "text/vtt"
                },
                headers = sub.headers,
                languageCode = null
            )
        }
    }

    /**
     * Launches the selected stream in CloudStream's built-in player (`GeneratorPlayer`),
     * including all other captured streams as alternative sources and any captured subtitles.
     * Hides this dialog while the player is open and restores it when the user exits the player.
     */
    private fun playInCloudStream(selected: CapturedVideo) {
        scope.launch {
            try {
                // Pause in-page playback so audio never overlaps
                webView?.evaluateJavascript(SnifferJsHooks.PAUSE_ALL_MEDIA_JS, null)
                webView?.onPause()

                // Put selected stream first, followed by other intercepted streams as fallback sources
                val ordered = listOf(selected) + sortedVideos().filter { it.url != selected.url }
                val links = withContext(Dispatchers.IO) {
                    ordered.map { buildExtractorLink(it) }
                }
                val subs = buildSubtitleDataList()
                val generator = ExtractorLinkGenerator(links, subs)

                setVideoListExpanded(false)

                val navHostFragment =
                    activity.supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as? NavHostFragment
                val navController = navHostFragment?.navController

                if (navController != null) {
                    // Remove any previous listener
                    playerReturnListener?.let { navController.removeOnDestinationChangedListener(it) }
                    var enteredPlayer = false
                    val listener = NavController.OnDestinationChangedListener { _, destination, _ ->
                        if (destination.id == R.id.navigation_player) {
                            enteredPlayer = true
                        } else if (enteredPlayer && !isCleanedUp) {
                            navController.removeOnDestinationChangedListener(playerReturnListener ?: return@OnDestinationChangedListener)
                            playerReturnListener = null
                            dialog?.show()
                            webView?.onResume()
                        }
                    }
                    playerReturnListener = listener
                    navController.addOnDestinationChangedListener(listener)
                    dialog?.hide()
                } else {
                    dialog?.dismiss()
                }

                activity.navigate(
                    R.id.global_to_navigation_player,
                    GeneratorPlayer.newInstance(generator)
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to launch CloudStream player", e)
                dialog?.show()
                webView?.onResume()
                Toast.makeText(activity, "Failed to open player: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Shows a picker with CloudStream Cast (cast to another CloudStream app on the network,
     * DLNA TVs, Chromecast, etc.), installed CloudStream external players (VLC, MPV, NextPlayer,
     * JustPlayer, Web Video Cast, FCast, etc.), Android's generic system video chooser, and Copy URL.
     */
    private fun showExternalPlayerPicker(video: CapturedVideo) {
        webView?.evaluateJavascript(SnifferJsHooks.PAUSE_ALL_MEDIA_JS, null)
        // Start network cast discovery on phones so devices are ready; keep paused on TV
        if (!isLayout(TV)) {
            try {
                CastSessionManager.startAllDiscovery(activity)
            } catch (_: Exception) {
            }
        }

        val installedActions = VideoClickActionHolder.getPlayers(activity)
            .filter { it !is AlwaysAskAction }

        val labels = mutableListOf<String>()
        labels.add("Cast to Device (CloudStream / DLNA / Cast)")
        labels.add("System Video Player (Choose App)")
        installedActions.forEach { action ->
            labels.add(action.name.asString(activity))
        }
        labels.add("Copy Video URL")

        AlertDialog.Builder(activity)
            .setTitle("Play External (${video.formatBadge})")
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which == 0 -> showCastDevicePicker(video)
                    which == 1 -> launchSystemExternalPlayer(video)
                    which == labels.lastIndex -> copyUrlToClipboard(video.url)
                    else -> {
                        val action = installedActions.getOrNull(which - 2) ?: return@setItems
                        ioSafe {
                            try {
                                val link = buildExtractorLink(video)
                                val subs = buildSubtitleDataList()
                                val episode = ResultEpisode(
                                    headerName = mediaTitle ?: "Sniffed Video",
                                    name = mediaTitle ?: video.formatBadge,
                                    poster = mediaPoster,
                                    episode = 1,
                                    seasonIndex = null,
                                    season = null,
                                    data = video.url,
                                    apiName = apiName,
                                    id = video.url.hashCode(),
                                    index = 0,
                                    position = 0L,
                                    duration = 0L,
                                    score = null,
                                    description = null,
                                    isFiller = null,
                                    tvType = TvType.Movie,
                                    parentId = initialUrl.hashCode(),
                                    videoWatchState = VideoWatchState.None
                                )
                                action.runAction(
                                    activity,
                                    episode,
                                    LinkLoadingResult(listOf(link), subs, HashMap()),
                                    0
                                )
                            } catch (e: Exception) {
                                Log.e(TAG, "External player action failed", e)
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(
                                        activity,
                                        "Failed to launch player: ${e.message}",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * Shows the same CloudStream network cast device picker used on the details page
     * (CloudStream-to-CloudStream receivers on the LAN, DLNA TVs, Chromecast, etc.).
     */
    private fun showCastDevicePicker(video: CapturedVideo) {
        val devices = CastSessionManager.allDevices.value
        val activeSession = CastSessionManager.activeSession.value

        val options = mutableListOf<String>()
        devices.forEach { d ->
            val suffix = if (activeSession?.device?.id == d.id) " ✓" else ""
            options.add("${d.name} (${d.type})$suffix")
        }
        options.add("Smart TV Web App (Samsung / Browser)")
        options.add(activity.getString(R.string.scan_for_devices))

        AlertDialog.Builder(activity)
            .setTitle(R.string.cast_to_device)
            .setItems(options.toTypedArray()) { _, index ->
                val scanIndex = options.lastIndex
                val tvWebIndex = options.lastIndex - 1
                if (index == tvWebIndex) {
                    com.lagradost.cloudstream3.cast.tvweb.TvWebServerDialog.show(activity)
                    return@setItems
                }
                if (index == scanIndex) {
                    CastSessionManager.startAllDiscovery(activity)
                    Toast.makeText(activity, R.string.scanning_for_devices, Toast.LENGTH_SHORT).show()
                    scope.launch {
                        delay(2000L)
                        if (!isCleanedUp) showCastDevicePicker(video)
                    }
                    return@setItems
                }
                val device = devices.getOrNull(index) ?: return@setItems
                performCast(device, video)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun performCast(device: CastDevice, video: CapturedVideo) {
        Toast.makeText(activity, "Casting to ${device.name}...", Toast.LENGTH_SHORT).show()
        ioSafe {
            try {
                val link = buildExtractorLink(video)
                val subs = buildSubtitleDataList()
                val session = CastSessionManager.connect(device)
                val readyLink = CastHeaderManager.prepareForCast(
                    link, device, CastSessionManager.relay
                )
                val castSubtitles = subs.map { sub ->
                    CastSubtitle(
                        url = sub.url,
                        language = sub.languageCode ?: "",
                        label = sub.name,
                        mimeType = sub.mimeType
                    )
                }
                val payload = CastMediaPayload(
                    url = readyLink.url,
                    mimeType = readyLink.mimeType,
                    title = mediaTitle ?: video.formatBadge,
                    subtitles = castSubtitles,
                    startPositionMs = 0L,
                    headers = CastHeaderManager.buildFullHeaders(link),
                    isRelayed = readyLink.isRelayed,
                    metadata = if (readyLink.streamId != null) {
                        mapOf("relayStreamId" to readyLink.streamId)
                    } else emptyMap()
                )
                session.loadMedia(payload)
                withContext(Dispatchers.Main) {
                    Toast.makeText(activity, "Playing on ${device.name}", Toast.LENGTH_SHORT).show()
                    openCastControllerOverlay()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Cast failed to ${device.name}", e)
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        activity,
                        "Cast failed: ${e.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    /**
     * Temporarily hides the browser dialog and opens CloudStream's full-screen Cast Controller
     * (with seekbar, play/pause, stop, volume) — restoring the browser when the user presses Back.
     */
    private fun openCastControllerOverlay() {
        try {
            webView?.evaluateJavascript(SnifferJsHooks.PAUSE_ALL_MEDIA_JS, null)
            webView?.onPause()
            setVideoListExpanded(false)

            val navHostFragment =
                activity.supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as? NavHostFragment
            val navController = navHostFragment?.navController

            if (navController != null) {
                playerReturnListener?.let { navController.removeOnDestinationChangedListener(it) }
                var enteredCast = false
                val listener = NavController.OnDestinationChangedListener { _, destination, _ ->
                    if (destination.id == R.id.navigation_cast_controller) {
                        enteredCast = true
                    } else if (enteredCast && !isCleanedUp) {
                        navController.removeOnDestinationChangedListener(playerReturnListener ?: return@OnDestinationChangedListener)
                        playerReturnListener = null
                        dialog?.show()
                        webView?.onResume()
                    }
                }
                playerReturnListener = listener
                navController.addOnDestinationChangedListener(listener)
                dialog?.hide()
            }
            activity.navigate(R.id.global_to_navigation_cast_controller)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open cast controller", e)
            dialog?.show()
            webView?.onResume()
        }
    }

    private fun launchSystemExternalPlayer(video: CapturedVideo) {
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                val mime = if (video.formatBadge.startsWith("HLS")) {
                    "application/x-mpegURL"
                } else {
                    "video/*"
                }
                setDataAndType(Uri.parse(video.url), mime)
                putExtra("title", mediaTitle ?: "Sniffed Video")
                putExtra("secure_uri", true)

                // Standard header extras understood by MX Player, VLC, MPV, Web Video Cast, etc.
                val headerList = mutableListOf<String>()
                val headerBundle = Bundle()
                if (video.referer.isNotBlank()) {
                    headerList.add("Referer")
                    headerList.add(video.referer)
                    headerBundle.putString("Referer", video.referer)
                }
                val ua = video.headers.entries
                    .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
                    ?: USER_AGENT
                headerList.add("User-Agent")
                headerList.add(ua)
                headerBundle.putString("User-Agent", ua)
                for ((k, v) in video.headers) {
                    if (!k.equals("User-Agent", ignoreCase = true) && !k.equals("Referer", ignoreCase = true)) {
                        headerList.add(k)
                        headerList.add(v)
                        headerBundle.putString(k, v)
                    }
                }
                putExtra("headers", headerList.toTypedArray())
                putExtra("android.media.intent.extra.HTTP_HEADERS", headerBundle)
            }
            activity.startActivity(Intent.createChooser(intent, "Open video with"))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch system external player", e)
            Toast.makeText(activity, "No external video player found", Toast.LENGTH_SHORT).show()
        }
    }

    private fun copyUrlToClipboard(url: String) {
        try {
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("Video URL", url))
            Toast.makeText(activity, "Video URL copied", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
        }
    }

    private fun hideKeyboard(view: View) {
        try {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        } catch (_: Exception) {
        }
    }

    private fun cleanup() {
        if (isCleanedUp) return
        isCleanedUp = true

        playerReturnListener?.let { listener ->
            try {
                val navHostFragment =
                    activity.supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as? NavHostFragment
                navHostFragment?.navController?.removeOnDestinationChangedListener(listener)
            } catch (_: Exception) {
            }
            playerReturnListener = null
        }

        redirectCountdownJob?.cancel()
        redirectCountdownJob = null
        scope.cancel()
        tvMouseController?.detach()
        tvMouseController = null
        fullscreenController?.release()
        fullscreenController = null
        try {
            webView?.apply {
                stopLoading()
                removeJavascriptInterface("SnifferBridge")
                loadUrl("about:blank")
                clearHistory()
                removeAllViews()
                destroy()
            }
        } catch (_: Exception) {
        }
        webView = null
        dialog = null
    }
}
