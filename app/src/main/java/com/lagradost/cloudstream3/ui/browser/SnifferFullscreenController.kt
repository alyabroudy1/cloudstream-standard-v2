package com.lagradost.cloudstream3.ui.browser

import android.app.Dialog
import android.content.pm.ActivityInfo
import android.view.View
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

/**
 * Self-contained controller for fullscreen playback and Activity lifecycle safety inside
 * [VideoSnifferBrowserDialog].
 *
 * Manages:
 * - Native HTML5 fullscreen (`onShowCustomView` / `onHideCustomView`)
 * - 1-tap Iframe Fullscreen Player mode (adapted from `omarC/shared/VideoSnifferEngine.kt`)
 *   for iframe-only players like Abyssplayer (Hydrax)
 * - Landscape orientation locking with guaranteed restoration
 * - Immersive sticky system bars (`WindowInsetsControllerCompat`) & `FLAG_KEEP_SCREEN_ON`
 * - Activity `DefaultLifecycleObserver` (`onPause` / `onResume` / `onDestroy`) to prevent
 *   background audio leaks and `WindowLeaked` crashes
 */
class SnifferFullscreenController(
    private val activity: FragmentActivity,
    private val dialog: Dialog,
    private val toolbarView: View,
    private val fullscreenContainer: FrameLayout,
    private val webViewProvider: () -> WebView?,
    private val isHiddenBehindPlayer: () -> Boolean,
    private val onActivityDestroyed: () -> Unit
) : DefaultLifecycleObserver {

    companion object {
        private const val FULLSCREEN_STYLE_ID = "cs-sniffer-iframe-fullscreen-css"

        /**
         * Finds the largest visible player `<iframe>` (or `<video>` when directly on an embed page),
         * tags it with `data-cs-fs-target="1"`, and makes ONLY that element fill `100vw x 100vh`.
         *
         * Uses `visibility: hidden` on `body *` + `visibility: visible !important` on the target
         * instead of `display: none` on `body > *:not(iframe)` so nested iframes inside wrapper
         * `<div>`s are never hidden (preventing black screen).
         */
        private val ENTER_IFRAME_FULLSCREEN_JS = """
            (function() {
                document.querySelectorAll('[data-cs-fs-target]').forEach(function(el) {
                    el.removeAttribute('data-cs-fs-target');
                });
                var best = null;
                var bestArea = 0;
                function consider(el) {
                    if (!el) return;
                    var r = el.getBoundingClientRect();
                    if (r.width < 120 || r.height < 80) return;
                    var area = r.width * r.height;
                    if (area > bestArea) {
                        bestArea = area;
                        best = el;
                    }
                }
                // Prefer player iframes (excluding tiny ad/tracker frames)
                document.querySelectorAll('iframe').forEach(function(f) {
                    var src = (f.src || '').toLowerCase();
                    if (src.indexOf('doubleclick') !== -1 || src.indexOf('googlesyndication') !== -1 ||
                        src.indexOf('recaptcha') !== -1 || src.indexOf('challenges.cloudflare') !== -1) return;
                    consider(f);
                });
                // Fallback: if directly on an embed page with a <video>, maximize the player wrapper or <video>
                if (!best) {
                    document.querySelectorAll('video').forEach(function(v) {
                        var wrapper = v.closest('.jwplayer, .video-js, .plyr, [id*="player"], [class*="player"]') || v;
                        consider(wrapper);
                    });
                }
                if (!best) return 'NO_TARGET';
                best.setAttribute('data-cs-fs-target', '1');

                var oldStyle = document.getElementById('$FULLSCREEN_STYLE_ID');
                if (oldStyle && oldStyle.parentNode) oldStyle.parentNode.removeChild(oldStyle);
                var style = document.createElement('style');
                style.id = '$FULLSCREEN_STYLE_ID';
                style.textContent = `
                    html, body {
                        margin: 0 !important;
                        padding: 0 !important;
                        overflow: hidden !important;
                        background: #000 !important;
                    }
                    body * {
                        visibility: hidden !important;
                    }
                    [data-cs-fs-target="1"],
                    [data-cs-fs-target="1"] * {
                        visibility: visible !important;
                    }
                    [data-cs-fs-target="1"] {
                        position: fixed !important;
                        top: 0 !important;
                        left: 0 !important;
                        width: 100vw !important;
                        height: 100vh !important;
                        max-width: none !important;
                        max-height: none !important;
                        margin: 0 !important;
                        padding: 0 !important;
                        z-index: 2147483647 !important;
                        border: none !important;
                        background: #000 !important;
                    }
                `;
                (document.head || document.documentElement).appendChild(style);
                return 'OK';
            })();
        """.trimIndent()

        private val REMOVE_IFRAME_FULLSCREEN_JS = """
            (function() {
                var style = document.getElementById('$FULLSCREEN_STYLE_ID');
                if (style && style.parentNode) {
                    style.parentNode.removeChild(style);
                }
                document.querySelectorAll('[data-cs-fs-target]').forEach(function(el) {
                    el.removeAttribute('data-cs-fs-target');
                });
            })();
        """.trimIndent()
    }

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var isIframeFullscreen: Boolean = false
    private var savedOrientation: Int? = null
    private var isAttached: Boolean = false
    private var isReleased: Boolean = false

    val isFullscreen: Boolean
        get() = customView != null || isIframeFullscreen

    fun attach() {
        if (isAttached || isReleased) return
        isAttached = true
        activity.lifecycle.addObserver(this)
    }

    // ── Activity Lifecycle ────────────────────────────────────────────────────

    override fun onPause(owner: LifecycleOwner) {
        if (isReleased || isHiddenBehindPlayer()) return
        try {
            webViewProvider()?.onPause()
        } catch (_: Exception) {
        }
    }

    override fun onResume(owner: LifecycleOwner) {
        if (isReleased || isHiddenBehindPlayer()) return
        try {
            webViewProvider()?.onResume()
            if (isFullscreen) {
                applyImmersiveBars(hide = true)
            }
        } catch (_: Exception) {
        }
    }

    override fun onDestroy(owner: LifecycleOwner) {
        if (isReleased) return
        release()
        onActivityDestroyed()
    }

    // ── Native HTML5 Fullscreen (onShowCustomView / onHideCustomView) ─────────

    fun showCustomView(view: View?, callback: WebChromeClient.CustomViewCallback?) {
        if (view == null || isReleased) {
            callback?.onCustomViewHidden()
            return
        }
        if (customView != null) {
            callback?.onCustomViewHidden()
            return
        }
        // Exit CSS iframe fullscreen first if active so layers don't fight
        if (isIframeFullscreen) {
            isIframeFullscreen = false
            webViewProvider()?.evaluateJavascript(REMOVE_IFRAME_FULLSCREEN_JS, null)
        }

        customView = view
        customViewCallback = callback
        toolbarView.visibility = View.GONE
        fullscreenContainer.apply {
            removeAllViews()
            addView(
                view,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            visibility = View.VISIBLE
        }
        enterFullscreenWindowState()
    }

    fun hideCustomView() {
        if (customView == null) return
        fullscreenContainer.apply {
            removeAllViews()
            visibility = View.GONE
        }
        try {
            customViewCallback?.onCustomViewHidden()
        } catch (_: Exception) {
        }
        customView = null
        customViewCallback = null
        toolbarView.visibility = View.VISIBLE
        exitFullscreenWindowState()
    }

    // ── 1-Tap Iframe Fullscreen Player Mode (for Abyssplayer, etc.) ───────────

    fun toggleIframeFullscreen(): Boolean {
        if (isFullscreen) {
            exitFullscreen()
            return false
        }
        enterIframeFullscreen()
        return true
    }

    fun enterIframeFullscreen() {
        if (isReleased || isIframeFullscreen) return
        val wv = webViewProvider() ?: return
        wv.evaluateJavascript(ENTER_IFRAME_FULLSCREEN_JS) { result ->
            if (isReleased) return@evaluateJavascript
            if (result != null && result.contains("NO_TARGET")) {
                android.widget.Toast.makeText(
                    activity,
                    "No video player found on this page yet",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            } else {
                isIframeFullscreen = true
                toolbarView.visibility = View.GONE
                enterFullscreenWindowState()
            }
        }
    }

    fun exitFullscreen() {
        if (customView != null) {
            hideCustomView()
            return
        }
        if (isIframeFullscreen) {
            isIframeFullscreen = false
            webViewProvider()?.evaluateJavascript(REMOVE_IFRAME_FULLSCREEN_JS, null)
            toolbarView.visibility = View.VISIBLE
            exitFullscreenWindowState()
        }
    }

    // ── Window / Orientation Helpers ──────────────────────────────────────────

    private fun enterFullscreenWindowState() {
        if (savedOrientation == null) {
            savedOrientation = activity.requestedOrientation
        }
        try {
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } catch (_: Exception) {
        }
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyImmersiveBars(hide = true)
    }

    private fun exitFullscreenWindowState() {
        applyImmersiveBars(hide = false)
        dialog.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        savedOrientation?.let { prev ->
            try {
                activity.requestedOrientation = prev
            } catch (_: Exception) {
            }
            savedOrientation = null
        }
    }

    private fun applyImmersiveBars(hide: Boolean) {
        val window = dialog.window ?: return
        try {
            WindowCompat.setDecorFitsSystemWindows(window, !hide)
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            if (hide) {
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        } catch (_: Exception) {
        }
    }

    fun release() {
        if (isReleased) return
        isReleased = true

        if (isAttached) {
            isAttached = false
            try {
                activity.lifecycle.removeObserver(this)
            } catch (_: Exception) {
            }
        }

        if (customView != null) {
            fullscreenContainer.apply {
                removeAllViews()
                visibility = View.GONE
            }
            try {
                customViewCallback?.onCustomViewHidden()
            } catch (_: Exception) {
            }
            customView = null
            customViewCallback = null
        }
        isIframeFullscreen = false
        exitFullscreenWindowState()
    }
}
