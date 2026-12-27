package com.lagradost.cloudstream3.ui.browser.healing

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.api.Log
import com.lagradost.cloudstream3.AcraApplication
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.ui.browser.SnifferAdBlocker
import com.lagradost.cloudstream3.ui.browser.SnifferJsHooks
import com.lagradost.cloudstream3.ui.browser.SnifferUrlClassifier
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Tier 2 Self-Healing Watch-Link Pipeline (provider-agnostic, zero `:library` changes).
 *
 * Invoked by `APIRepository.loadLinks()` ONLY when a provider's native parser emits 0 links
 * and an HTTP/HTTPS episode or movie URL is available. Orchestrates:
 *
 * 1. **Headless Page Discovery** ([PageEmbedDiscoverer]): Loads the page in a muted, image-blocked
 *    `ApplicationContext` WebView (zero Activity leaks), follows structural player bridges with
 *    preserved `Referer`, and collects direct network streams + discovered embed URLs.
 * 2. **Ordered [EmbedResolver] Chain**:
 *    - [BuiltinExtractorResolver] (`loadExtractor()`)
 *    - [PackedJsEmbedResolver] (`getAndUnpack()` + `SnifferUrlClassifier`)
 * 3. **Headless Embed Sniff Fallback**: If all HTTP/extractor resolvers return 0 links for the
 *    discovered embeds, loads up to 2 discovered embed URLs directly in the headless WebView so
 *    Chromium's JS engine resolves obfuscated players and `shouldInterceptRequest` captures the stream.
 */
object SelfHealingLinkPipeline {

    private const val TAG = "SelfHealingLinks"
    private const val DEFAULT_TIMEOUT_MS = 15_000L
    private const val GRACE_WINDOW_MS = 2_000L
    private const val BRIDGE_NAV_DELAY_MS = 350L
    private const val MAX_EMBED_CANDIDATES = 8
    private const val MAX_WEBVIEW_EMBED_PROBES = 2

    @Volatile
    private var cachedWebViewUa: String? = null

    private fun resolveUserAgent(context: Context): String {
        cachedWebViewUa?.let { return it }
        val ua = try {
            WebSettings.getDefaultUserAgent(context)
        } catch (_: Throwable) {
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        }
        cachedWebViewUa = ua
        return ua
    }

    private val IGNORED_HEADERS = setOf(
        "host", "accept-encoding", "range", "connection", "content-length",
        "upgrade-insecure-requests", "sec-fetch-site", "sec-fetch-mode",
        "sec-fetch-dest", "sec-fetch-user", "sec-ch-ua", "sec-ch-ua-mobile",
        "sec-ch-ua-platform", "priority", "pragma", "cache-control"
    )

    private val embedResolvers: List<EmbedResolver> = listOf(
        BuiltinExtractorResolver(),
        PackedJsEmbedResolver(),
    )

    private val pipelineMutex = Mutex()

    suspend fun resolveFallbackLinks(
        pageUrl: String,
        providerName: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): Boolean {
        val trimmedUrl = pageUrl.trim()
        if (!trimmedUrl.startsWith("http://", ignoreCase = true) &&
            !trimmedUrl.startsWith("https://", ignoreCase = true)
        ) {
            return false
        }

        val appCtx = AcraApplication.context ?: return false

        return pipelineMutex.withLock {
            runPipeline(
                appCtx = appCtx,
                pageUrl = trimmedUrl,
                providerName = providerName,
                subtitleCallback = subtitleCallback,
                callback = callback,
                timeoutMs = timeoutMs,
            )
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun runPipeline(
        appCtx: Context,
        pageUrl: String,
        providerName: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        timeoutMs: Long,
    ): Boolean {
        Log.d(TAG, "Starting Tier-2 self-healing pipeline for [$providerName]: $pageUrl")

        val effectiveUa = resolveUserAgent(appCtx)
        val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val emittedLinkUrls = Collections.synchronizedSet(HashSet<String>())
        val emittedSubUrls = Collections.synchronizedSet(HashSet<String>())
        val probedEmbedUrls = Collections.synchronizedSet(HashSet<String>())
        val unresolvedEmbeds = ConcurrentLinkedQueue<Pair<String, String>>()
        val emittedCount = AtomicInteger(0)
        val embedCount = AtomicInteger(0)
        val activeEmbedJobs = AtomicInteger(0)
        val webViewEmbedProbes = AtomicInteger(0)
        val autoClickCount = AtomicInteger(0)
        val clickedPageUrls = Collections.synchronizedSet(HashSet<String>())
        val doneSignal = CompletableDeferred<Unit>()
        val graceScheduled = AtomicBoolean(false)
        val currentPageUrlRef = AtomicReference(pageUrl)
        var webView: WebView? = null
        var graceJob: Job? = null

        fun scheduleEarlyCompletion() {
            if (graceScheduled.compareAndSet(false, true)) {
                graceJob = workerScope.launch {
                    delay(GRACE_WINDOW_MS)
                    doneSignal.complete(Unit)
                }
            }
        }

        fun emitLink(link: ExtractorLink) {
            if (link.url.isBlank()) return
            if (!emittedLinkUrls.add(link.url)) return
            emittedCount.incrementAndGet()
            Log.d(TAG, "Recovered link [$providerName]: ${link.name} -> ${link.url.take(100)}")
            try {
                callback(link)
            } catch (e: Exception) {
                Log.w(TAG, "Callback failed: ${e.message}")
            }
            scheduleEarlyCompletion()
        }

        fun emitSubtitle(sub: SubtitleFile) {
            if (sub.url.isBlank()) return
            if (!emittedSubUrls.add(sub.url)) return
            try {
                subtitleCallback(sub)
            } catch (_: Exception) {
            }
        }

        fun captureDirectStream(
            rawUrl: String,
            source: String,
            requestHeaders: Map<String, String>,
            refererPage: String,
        ) {
            val canonical = SnifferUrlClassifier.canonicalizeUrl(rawUrl)
            if (!SnifferUrlClassifier.isPlayableCapture(canonical)) return
            if (emittedLinkUrls.contains(canonical)) return

            val cleanHeaders = LinkedHashMap<String, String>()
            for ((k, v) in requestHeaders) {
                if (!IGNORED_HEADERS.contains(k.lowercase()) && v.isNotBlank()) {
                    cleanHeaders[k] = v
                }
            }
            if (cleanHeaders.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                cleanHeaders["User-Agent"] = effectiveUa
            }
            val effectiveReferer = cleanHeaders.entries
                .firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
                ?: refererPage.ifBlank { pageUrl }
            if (effectiveReferer.startsWith("http", ignoreCase = true) &&
                cleanHeaders.keys.none { it.equals("Referer", ignoreCase = true) }
            ) {
                cleanHeaders["Referer"] = effectiveReferer
            }
            try {
                val cookie = CookieManager.getInstance().getCookie(canonical)
                    ?: CookieManager.getInstance().getCookie(refererPage)
                if (!cookie.isNullOrBlank() &&
                    cleanHeaders.keys.none { it.equals("Cookie", ignoreCase = true) }
                ) {
                    cleanHeaders["Cookie"] = cookie
                }
            } catch (_: Exception) {
            }

            val hostLabel = SnifferUrlClassifier.extractHost(effectiveReferer)
                .ifBlank { SnifferUrlClassifier.extractHost(canonical) }
                .removePrefix("www.")
                .substringBefore('.')
                .replaceFirstChar { it.uppercaseChar() }
                .ifBlank { "Auto-Sniff" }
            val badge = SnifferUrlClassifier.formatBadge(canonical)
            val (qualityVal, qualityLabel) = SnifferUrlClassifier.inferQuality(canonical)
            val linkName = buildString {
                append(hostLabel)
                append(" • ")
                append(badge)
                if (qualityLabel.isNotBlank()) {
                    append(" ")
                    append(qualityLabel)
                }
            }

            workerScope.launch {
                try {
                    val link = newExtractorLink(
                        source = "$providerName ($hostLabel)",
                        name = linkName,
                        url = canonical,
                        type = SnifferUrlClassifier.inferLinkType(canonical)
                    ) {
                        this.referer = effectiveReferer
                        this.headers = cleanHeaders
                        this.quality = qualityVal
                    }
                    emitLink(link)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to build ExtractorLink ($source): ${e.message}")
                }
            }
        }

        fun tryNextWebViewEmbedFallback() {
            if (emittedCount.get() > 0 || doneSignal.isCompleted) return
            if (activeEmbedJobs.get() > 0) return
            if (webViewEmbedProbes.get() >= MAX_WEBVIEW_EMBED_PROBES) return

            val next = unresolvedEmbeds.poll() ?: return
            webViewEmbedProbes.incrementAndGet()
            val (embedUrl, refUrl) = next
            Log.d(TAG, "Fallback WebView sniff on embed [$providerName]: $embedUrl")
            workerScope.launch(Dispatchers.Main.immediate) {
                if (!doneSignal.isCompleted && emittedCount.get() == 0) {
                    webView?.loadUrl(
                        embedUrl,
                        mapOf("User-Agent" to effectiveUa, "Referer" to refUrl)
                    )
                }
            }
        }

        fun probeEmbedUrl(rawEmbedUrl: String, refererPage: String) {
            val cleanUrl = rawEmbedUrl.trim()
            if (!cleanUrl.startsWith("http://", ignoreCase = true) &&
                !cleanUrl.startsWith("https://", ignoreCase = true)
            ) return
            if (SnifferAdBlocker.shouldBlockRequest(cleanUrl)) return
            if (probedEmbedUrls.size >= MAX_EMBED_CANDIDATES) return
            if (!probedEmbedUrls.add(cleanUrl)) return

            if (SnifferUrlClassifier.isVideoUrl(cleanUrl)) {
                captureDirectStream(cleanUrl, "Embed", emptyMap(), refererPage)
                return
            }

            embedCount.incrementAndGet()
            activeEmbedJobs.incrementAndGet()
            val ref = refererPage.ifBlank { pageUrl }
            Log.d(TAG, "Probing embed [$providerName]: $cleanUrl")

            workerScope.launch {
                try {
                    var resolved = false
                    for (resolver in embedResolvers) {
                        if (doneSignal.isCompleted) break
                        if (resolver.resolve(
                                embedUrl = cleanUrl,
                                refererUrl = ref,
                                providerName = providerName,
                                userAgent = effectiveUa,
                                subtitleCallback = { sub -> emitSubtitle(sub) },
                                linkCallback = { link -> emitLink(link) },
                            )
                        ) {
                            resolved = true
                            break
                        }
                    }
                    if (!resolved) {
                        unresolvedEmbeds.add(cleanUrl to ref)
                    }
                } finally {
                    if (activeEmbedJobs.decrementAndGet() == 0 && emittedCount.get() == 0) {
                        tryNextWebViewEmbedFallback()
                    }
                }
            }
        }

        val bridge = object {
            @JavascriptInterface
            fun onSourceFound(url: String?, label: String?, srcPageUrl: String?) {
                if (url.isNullOrBlank()) return
                val effectivePage = srcPageUrl?.takeIf { it.isNotBlank() } ?: currentPageUrlRef.get()
                val isVerified = label == "M3U8" || label == "XHR-CT" || label == "Fetch-CT"
                if (SnifferUrlClassifier.isVideoUrl(url) ||
                    (isVerified && SnifferUrlClassifier.isPlayableCapture(url))
                ) {
                    captureDirectStream(url, label ?: "JS", emptyMap(), effectivePage)
                } else if (SnifferUrlClassifier.isSubtitleUrl(url)) {
                    workerScope.launch { emitSubtitle(newSubtitleFile("Auto", url)) }
                }
            }

            @JavascriptInterface
            fun onEmbedFound(embedUrl: String?, srcPageUrl: String?) {
                if (embedUrl.isNullOrBlank()) return
                val effectivePage = srcPageUrl?.takeIf { it.isNotBlank() } ?: currentPageUrlRef.get()
                probeEmbedUrl(embedUrl, effectivePage)
            }

            @JavascriptInterface
            fun onNavigateBridge(targetUrl: String?, refererUrl: String?) {
                if (targetUrl.isNullOrBlank()) return
                val cleanTarget = targetUrl.trim()
                if (!cleanTarget.startsWith("http://", ignoreCase = true) &&
                    !cleanTarget.startsWith("https://", ignoreCase = true)
                ) return
                if (SnifferAdBlocker.shouldBlockRequest(cleanTarget)) return

                val ref = refererUrl?.takeIf { it.startsWith("http", ignoreCase = true) }
                    ?: currentPageUrlRef.get()
                workerScope.launch(Dispatchers.Main.immediate) {
                    if (!doneSignal.isCompleted) {
                        val headers = LinkedHashMap<String, String>()
                        headers["User-Agent"] = effectiveUa
                        if (ref.startsWith("http", ignoreCase = true)) headers["Referer"] = ref
                        webView?.loadUrl(cleanTarget, headers)
                    }
                }
            }

            @JavascriptInterface
            fun onLog(message: String?) {
                if (!message.isNullOrBlank()) Log.d(TAG, "JS [$providerName]: $message")
            }
        }

        val initialBaseDomain = extractBaseDomain(SnifferUrlClassifier.extractHost(pageUrl))

        try {
            withContext(Dispatchers.Main.immediate) {
                val wv = WebView(appCtx).apply {
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        @Suppress("DEPRECATION")
                        databaseEnabled = true
                        blockNetworkImage = true
                        loadsImagesAutomatically = false
                        cacheMode = WebSettings.LOAD_DEFAULT
                        userAgentString = effectiveUa
                        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                        mediaPlaybackRequiresUserGesture = false
                        javaScriptCanOpenWindowsAutomatically = false
                        setSupportMultipleWindows(false)
                    }
                }
                webView = wv

                CookieManager.getInstance().apply {
                    setAcceptCookie(true)
                    setAcceptThirdPartyCookies(wv, true)
                }

                wv.addJavascriptInterface(bridge, "SnifferBridge")

                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val reqUrl = request?.url?.toString() ?: return null
                        val headers = request.requestHeaders ?: emptyMap()
                        val activeUrl = currentPageUrlRef.get()

                        val sensitiveHost = SnifferAdBlocker.isAdblockSensitive(activeUrl) ||
                            SnifferAdBlocker.isAdblockSensitive(reqUrl)
                        if (!sensitiveHost && SnifferAdBlocker.shouldBlockRequest(reqUrl)) {
                            return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                        }

                        if (SnifferUrlClassifier.isVideoRequest(reqUrl, headers)) {
                            captureDirectStream(reqUrl, "Network", headers, activeUrl)
                        } else if (SnifferUrlClassifier.isSubtitleUrl(reqUrl)) {
                            workerScope.launch { emitSubtitle(newSubtitleFile("Auto", reqUrl)) }
                        }
                        return super.shouldInterceptRequest(view, request)
                    }

                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        val nextUrl = request?.url?.toString() ?: return false
                        val scheme = request.url?.scheme?.lowercase()
                        if (scheme != null && scheme != "http" && scheme != "https") return true
                        if (SnifferAdBlocker.shouldBlockRequest(nextUrl)) return true
                        if (request.isForMainFrame == false) return false

                        val nextBase = extractBaseDomain(SnifferUrlClassifier.extractHost(nextUrl))
                        if (initialBaseDomain.isNotEmpty() && nextBase == initialBaseDomain) return false
                        val lower = nextUrl.lowercase()
                        if (SnifferUrlClassifier.isVideoUrl(nextUrl) ||
                            lower.contains("play.php") ||
                            lower.contains("/play") ||
                            lower.contains("/watch") ||
                            lower.contains("vid=") ||
                            lower.contains("/e/") ||
                            lower.contains("/v/") ||
                            lower.contains("/f/") ||
                            lower.contains("/embed/") ||
                            autoClickCount.get() > 0 ||
                            webViewEmbedProbes.get() > 0
                        ) {
                            return false
                        }
                        return true
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        if (!url.isNullOrBlank()) currentPageUrlRef.set(url)
                        view?.evaluateJavascript(SnifferJsHooks.FINGERPRINT_SPOOF_JS, null)
                        view?.evaluateJavascript(PageEmbedDiscoverer.MUTE_MEDIA_JS, null)
                        super.onPageStarted(view, url, favicon)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (!url.isNullOrBlank()) currentPageUrlRef.set(url)
                        val finishedUrl = currentPageUrlRef.get()
                        Log.d(TAG, "Page finished [$providerName]: $finishedUrl")

                        val sensitiveHost = SnifferAdBlocker.isAdblockSensitive(finishedUrl)
                        if (!sensitiveHost) {
                            view?.evaluateJavascript(SnifferAdBlocker.AD_BLOCK_CSS, null)
                            view?.evaluateJavascript(SnifferAdBlocker.AD_BLOCK_JS, null)
                        }
                        view?.evaluateJavascript(PageEmbedDiscoverer.MUTE_MEDIA_JS, null)
                        view?.evaluateJavascript(SnifferJsHooks.PASSIVE_SNIFFER_JS, null)
                        view?.evaluateJavascript(PageEmbedDiscoverer.DISCOVER_EMBEDS_JS, null)

                        if (webViewEmbedProbes.get() == 0 &&
                            autoClickCount.get() < 2 &&
                            clickedPageUrls.add(finishedUrl)
                        ) {
                            workerScope.launch {
                                delay(BRIDGE_NAV_DELAY_MS)
                                if (emittedCount.get() == 0 && embedCount.get() == 0 &&
                                    !doneSignal.isCompleted && currentPageUrlRef.get() == finishedUrl
                                ) {
                                    autoClickCount.incrementAndGet()
                                    withContext(Dispatchers.Main.immediate) {
                                        webView?.evaluateJavascript(PageEmbedDiscoverer.NAVIGATE_PLAYER_BRIDGE_JS, null)
                                    }
                                    repeat(3) {
                                        delay(1_500L)
                                        if (!doneSignal.isCompleted) {
                                            withContext(Dispatchers.Main.immediate) {
                                                webView?.evaluateJavascript(PageEmbedDiscoverer.DISCOVER_EMBEDS_JS, null)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        super.onPageFinished(view, url)
                    }
                }

                wv.loadUrl(pageUrl, mapOf("User-Agent" to effectiveUa))
            }

            withTimeoutOrNull(timeoutMs) {
                doneSignal.await()
            }
        } finally {
            graceJob?.cancel()
            workerScope.cancel()
            val wvToDestroy = webView
            webView = null
            if (wvToDestroy != null) {
                try {
                    withContext(Dispatchers.Main.immediate + NonCancellable) {
                        wvToDestroy.apply {
                            stopLoading()
                            removeJavascriptInterface("SnifferBridge")
                            loadUrl("about:blank")
                            clearHistory()
                            clearCache(false)
                            removeAllViews()
                            destroy()
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }

        val total = emittedCount.get()
        Log.d(TAG, "Tier-2 pipeline finished for [$providerName]: $total link(s) recovered")
        return total > 0
    }

    private fun extractBaseDomain(host: String): String {
        val clean = host.lowercase().removePrefix("www.")
        val parts = clean.split(".")
        return if (parts.size >= 2) parts.takeLast(2).joinToString(".") else clean
    }
}
