package com.lagradost.cloudstream3.cast.tvweb

import android.content.Context
import com.lagradost.api.Log
import com.lagradost.cloudstream3.APIHolder.apis
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.AcraApplication
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.cast.CastHeaderManager
import com.lagradost.cloudstream3.cast.CastSessionManager
import com.lagradost.cloudstream3.cast.NetworkUtils
import com.lagradost.cloudstream3.cast.relay.CastRelayService
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.search.LAZY_SEARCH_PREFIX
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.universalchardet.UniversalDetector
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.Charset
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Phone-hosted Smart TV Web App server (for Samsung Tizen Internet Browser, LG webOS,
 * Hisense VIDAA, and any Smart TV or desktop browser on the same Wi-Fi).
 *
 * All provider HTTP/Cloudflare requests and Tier-2 self-healing link resolution run on the
 * phone, while video streams are proxied through [CastSessionManager.relay] with full CORS
 * and proper `Referer` / `Cookie` / `User-Agent` headers.
 */
object TvWebServer {

    private const val TAG = "TvWebServer"
    private const val BASE_PORT = 8765
    private const val MAX_PORT_TRIES = 10

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    var port: Int = BASE_PORT
        private set

    @Volatile
    var currentUrl: String? = null
        private set

    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null
    private var acceptThread: Thread? = null
    private var appContext: Context? = null

    /** Short-lived in-memory cache of successful Home responses (3 min) so post-CF retries/refreshes are instant. */
    private val recentHomeCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, JSONObject>>()
    private const val HOME_CACHE_TTL_MS = 3 * 60 * 1000L

    private data class RemoteEvent(val seq: Long, val cmd: String, val text: String = "")
    private val remoteLock = Object()
    private val remoteEvents = ArrayList<RemoteEvent>()
    private var remoteSeq = 0L

    private val stateListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    fun addStateListener(listener: (Boolean) -> Unit) {
        stateListeners.addIfAbsent(listener)
    }

    fun removeStateListener(listener: (Boolean) -> Unit) {
        stateListeners.remove(listener)
    }

    private fun notifyStateChanged(running: Boolean) {
        mainHandler.post {
            stateListeners.forEach { listener ->
                try { listener(running) } catch (_: Exception) {}
            }
        }
    }

    /** Sends a real-time D-Pad / media / search command from the phone remote to any connected TV browser. */
    fun sendRemoteCommand(cmd: String, text: String = "") {
        synchronized(remoteLock) {
            remoteSeq++
            remoteEvents.add(RemoteEvent(remoteSeq, cmd, text))
            while (remoteEvents.size > 40) {
                remoteEvents.removeAt(0)
            }
            remoteLock.notifyAll()
        }
    }

    fun start(context: Context): String? {
        if (!com.lagradost.cloudstream3.ui.settings.Globals.isLayout(
                com.lagradost.cloudstream3.ui.settings.Globals.PHONE
            )
        ) {
            return null
        }
        appContext = context.applicationContext
        if (isRunning && currentUrl != null) return currentUrl

        NetworkUtils.invalidateCache()
        val ip = NetworkUtils.getWifiIpAddress(appContext)
        if (ip.isBlank() || ip == "0.0.0.0" || ip == "127.0.0.1") {
            Log.e(TAG, "Cannot start TvWebServer: no local Wi-Fi IP found ($ip)")
            return null
        }

        // Bind to 8765 (or next free port up to 8774)
        var boundSocket: ServerSocket? = null
        for (p in BASE_PORT until BASE_PORT + MAX_PORT_TRIES) {
            try {
                boundSocket = ServerSocket(p).apply { reuseAddress = true }
                port = p
                break
            } catch (_: Exception) {
            }
        }
        if (boundSocket == null) {
            Log.e(TAG, "Failed to bind TvWebServer on ports $BASE_PORT..${BASE_PORT + MAX_PORT_TRIES - 1}")
            return null
        }

        serverSocket = boundSocket
        executor = Executors.newFixedThreadPool(16)
        isRunning = true
        currentUrl = "http://$ip:$port"
        notifyStateChanged(true)

        // Ensure relay server + foreground keep-alive service are running so streaming
        // continues smoothly even when the phone screen locks.
        CastSessionManager.relay.start(appContext)
        appContext?.let {
            CastRelayService.start(it)
            TvWebTemplateManager.refreshAsync(it, force = false)
        }

        acceptThread = Thread({
            Log.d(TAG, "TvWebServer listening on $currentUrl")
            while (isRunning) {
                try {
                    val client = boundSocket.accept()
                    executor?.execute { handleClient(client) }
                } catch (e: Exception) {
                    if (isRunning) Log.w(TAG, "Accept error: ${e.message}")
                }
            }
        }, "TvWebServer-Accept").apply {
            isDaemon = true
            start()
        }

        return currentUrl
    }

    fun stop() {
        if (!isRunning) return
        isRunning = false
        currentUrl = null
        notifyStateChanged(false)
        synchronized(remoteLock) { remoteLock.notifyAll() }
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        try { executor?.shutdownNow() } catch (_: Exception) {}
        executor = null
        acceptThread = null

        // Stop foreground service only if no other cast session is active
        if (!CastSessionManager.isConnected()) {
            CastSessionManager.relay.stop()
            appContext?.let { CastRelayService.stop(it) }
        }
        Log.d(TAG, "TvWebServer stopped")
    }

    // ── HTTP Handling ────────────────────────────────────────────────

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 30_000
            val input = client.getInputStream()
            val output = client.getOutputStream()

            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val fullPath = parts[1]

            // Drain headers
            while (true) {
                val line = readLine(input) ?: break
                if (line.isBlank()) break
            }

            if (method.equals("OPTIONS", ignoreCase = true)) {
                sendResponse(output, 204, "text/plain", ByteArray(0))
                return
            }

            val path = fullPath.substringBefore('?')
            val query = parseQuery(fullPath.substringAfter('?', ""))

            when (path) {
                "/", "/index.html" -> {
                    val isRtl = Locale.getDefault().language.equals("ar", ignoreCase = true)
                    val html = TvWebTemplateManager.getHtml(appContext, isRtl).toByteArray(Charsets.UTF_8)
                    sendResponse(output, 200, "text/html; charset=utf-8", html)
                }
                "/api/providers" -> sendJson(output, handleProviders())
                "/api/home" -> sendJson(
                    output,
                    handleHome(
                        apiName = query["api"].orEmpty(),
                        page = query["page"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1,
                        sectionIndex = query["section"]?.toIntOrNull()?.takeIf { it >= 0 },
                    )
                )
                "/api/search" -> sendJson(
                    output,
                    handleSearch(
                        rawQuery = query["q"].orEmpty(),
                        onlyApi = query["api"],
                        page = query["page"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1,
                    )
                )
                "/api/details" -> sendJson(output, handleDetails(query["api"].orEmpty(), query["url"].orEmpty()))
                "/api/links" -> sendJson(
                    output,
                    handleLinks(query["api"].orEmpty(), query["url"].orEmpty(), query["fallback"])
                )
                "/api/cf-status" -> sendJson(
                    output,
                    handleCfStatus(query["id"].orEmpty())
                )
                "/api/remote-poll" -> sendJson(
                    output,
                    handleRemotePoll(query["since"]?.toLongOrNull())
                )
                "/api/img" -> handleImageProxy(output, query["url"].orEmpty(), query["ref"])
                "/api/sub" -> handleSubtitleProxy(output, query["url"].orEmpty())
                else -> sendResponse(output, 404, "text/plain; charset=utf-8", "Not Found".toByteArray())
            }
        } catch (e: Exception) {
            Log.w(TAG, "Client error: ${e.message}")
        } finally {
            try { client.close() } catch (_: Exception) {}
        }
    }

    // ── API Handlers ─────────────────────────────────────────────────

    private fun resolveApi(apiName: String): com.lagradost.cloudstream3.MainAPI? {
        if (apiName == com.lagradost.cloudstream3.ui.discover.DiscoverProvider.NAME) {
            return com.lagradost.cloudstream3.ui.discover.DiscoverProvider.instance
        }
        return getApiFromNameNull(apiName)
    }

    /** Returns the ordered list of provider names (Discover + installed providers) for the phone TV remote. */
    fun getAvailableProviders(): List<String> {
        val selectedHome = try {
            AcraApplication.getKey<String>(com.lagradost.cloudstream3.utils.USER_SELECTED_HOMEPAGE_API)
        } catch (_: Exception) {
            null
        }
        return (listOf(com.lagradost.cloudstream3.ui.discover.DiscoverProvider.instance) +
            synchronized(apis) { apis.toList() })
            .sortedWith(
                compareByDescending<com.lagradost.cloudstream3.MainAPI> { it.name == selectedHome }
                    .thenByDescending { it.name == com.lagradost.cloudstream3.ui.discover.DiscoverProvider.NAME }
                    .thenByDescending { it.hasMainPage }
            )
            .map { it.name }
            .distinct()
    }

    private fun handleProviders(): JSONObject {
        val arr = JSONArray()
        val selectedHome = try {
            AcraApplication.getKey<String>(com.lagradost.cloudstream3.utils.USER_SELECTED_HOMEPAGE_API)
        } catch (_: Exception) {
            null
        }
        val list = (listOf(com.lagradost.cloudstream3.ui.discover.DiscoverProvider.instance) +
            synchronized(apis) { apis.toList() })
            .sortedWith(
                compareByDescending<com.lagradost.cloudstream3.MainAPI> { it.name == selectedHome }
                    .thenByDescending { it.name == com.lagradost.cloudstream3.ui.discover.DiscoverProvider.NAME }
                    .thenByDescending { it.hasMainPage }
            )
        for (api in list) {
            arr.put(
                JSONObject().apply {
                    put("name", api.name)
                    put("lang", api.lang)
                    put("hasMainPage", api.hasMainPage)
                    put("mainUrl", api.mainUrl)
                }
            )
        }
        val defaultProvider = selectedHome?.takeIf { s -> list.any { it.name == s } }
            ?: list.firstOrNull { it.hasMainPage }?.name
            ?: list.firstOrNull()?.name
            ?: ""
        return JSONObject()
            .put("ok", true)
            .put("defaultProvider", defaultProvider)
            .put("providers", arr)
    }

    /**
     * When the phone is backgrounded/locked, a quick lightweight HTTP check detects if [url]
     * is behind an active Cloudflare 403/503 challenge BEFORE invoking the provider's own
     * `APIRepository` — preventing the provider's internal `DomainCircuitBreaker` from tripping
     * in the background before the user taps the phone notification.
     */
    private fun isCloudflareBlockedWhileBackgrounded(url: String): Boolean {
        if (com.lagradost.cloudstream3.MainActivity.isActivityResumed) return false
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return false
        }
        // If we already have a cf_clearance cookie for this domain, let the provider run directly!
        val existingCookie = try {
            android.webkit.CookieManager.getInstance().getCookie(url).orEmpty()
        } catch (_: Exception) {
            ""
        }
        if (existingCookie.contains("cf_clearance=", ignoreCase = true)) return false

        return try {
            runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(3_500L) {
                    val resp = app.get(url)
                    // If the site redirected to a new mirror domain (e.g. faselhds.biz -> faslhds.cam),
                    // check if we already hold a valid cf_clearance cookie for that final domain too!
                    val finalUrl = resp.url
                    if (finalUrl.isNotBlank() && finalUrl != url) {
                        val redirectedCookie = try {
                            android.webkit.CookieManager.getInstance().getCookie(finalUrl).orEmpty()
                        } catch (_: Exception) {
                            ""
                        }
                        if (redirectedCookie.contains("cf_clearance=", ignoreCase = true)) {
                            return@withTimeoutOrNull false
                        }
                    }
                    val code = resp.code
                    val server = resp.headers["server"] ?: resp.headers["Server"] ?: ""
                    val isCf = server.contains("cloudflare", ignoreCase = true) ||
                        resp.headers["cf-mitigated"] != null ||
                        resp.headers["CF-Mitigated"] != null
                    (code == 403 || code == 503) && isCf
                } ?: false
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun handleHome(
        apiName: String,
        page: Int = 1,
        sectionIndex: Int? = null,
        allowForegroundEscalation: Boolean = true,
    ): JSONObject {
        val api = resolveApi(apiName)
            ?: return errorJson("Provider '$apiName' not found")

        // Return fresh in-memory cached Home immediately for initial page 1 load
        if (page == 1 && sectionIndex == null) {
            recentHomeCache[api.name]?.let { (savedAt, cachedJson) ->
                if (System.currentTimeMillis() - savedAt < HOME_CACHE_TTL_MS) {
                    return cachedJson
                }
            }
        }

        if (allowForegroundEscalation && appContext != null &&
            isCloudflareBlockedWhileBackgrounded(api.mainUrl)
        ) {
            Log.d(TAG, "CF detected while backgrounded for ${api.name} — escalating before calling provider")
            return escalateToPhoneForeground(api.name) {
                handleHome(apiName, page, sectionIndex, allowForegroundEscalation = false)
            }
        }
        return try {
            val res = runBlocking(Dispatchers.IO) {
                APIRepository(api).getMainPage(page, sectionIndex)
            }
            when (res) {
                is Resource.Success -> {
                    val sections = JSONArray()
                    res.value.forEach { home ->
                        home?.items?.forEach { list ->
                            if (list.list.isEmpty()) return@forEach
                            val itemsArr = JSONArray()
                            list.list.take(30).forEach { item ->
                                itemsArr.put(
                                    JSONObject().apply {
                                        put("name", item.name)
                                        put("url", item.url)
                                        put("apiName", item.apiName)
                                        put("poster", buildProxyImgUrl(item.posterUrl, api.mainUrl))
                                        put("type", item.type?.name ?: "")
                                        put("isLive", item.type == com.lagradost.cloudstream3.TvType.Live)
                                        put("isLazy", false)
                                    }
                                )
                            }
                            val matchedIdx = sectionIndex
                                ?: api.mainPage.indexOfFirst { it.name == list.name }.takeIf { it >= 0 }
                            sections.put(
                                JSONObject().apply {
                                    put("name", list.name)
                                    put("apiName", api.name)
                                    put("page", page)
                                    put("hasNext", home.hasNext && matchedIdx != null)
                                    if (matchedIdx != null) put("sectionIndex", matchedIdx)
                                    put("items", itemsArr)
                                }
                            )
                        }
                    }
                    if (sections.length() == 0 && page == 1 && sectionIndex == null &&
                        api.hasMainPage && allowForegroundEscalation && appContext != null
                    ) {
                        return escalateToPhoneForeground(api.name) {
                            handleHome(apiName, page, sectionIndex, allowForegroundEscalation = false)
                        }
                    }
                    if (sections.length() == 0 && page == 1) {
                        return errorJson("No home sections available for ${api.name}")
                    }
                    val okJson = JSONObject().put("ok", true).put("page", page).put("sections", sections)
                    if (page == 1 && sectionIndex == null) {
                        recentHomeCache[api.name] = System.currentTimeMillis() to okJson
                    }
                    okJson
                }
                is Resource.Failure -> {
                    val err = res.errorString.ifBlank { "Home load failed" }
                    if (allowForegroundEscalation && TvWebCfChallengeManager.isCloudflareError(err) && appContext != null) {
                        escalateToPhoneForeground(api.name) {
                            handleHome(apiName, page, sectionIndex, allowForegroundEscalation = false)
                        }
                    } else {
                        errorJson(err)
                    }
                }
                else -> errorJson("Timed out loading $apiName")
            }
        } catch (e: Exception) {
            errorJson(e.message ?: "Home error")
        }
    }

    private fun handleSearch(rawQuery: String, onlyApi: String?, page: Int = 1): JSONObject {
        val q = rawQuery.trim()
        if (q.isBlank()) return JSONObject().put("ok", true).put("sections", JSONArray())

        val targetApis = if (!onlyApi.isNullOrBlank()) {
            listOfNotNull(resolveApi(onlyApi))
        } else {
            synchronized(apis) { apis.toList() }
        }

        val qLower = q.removePrefix("LAZY_BYPASS:").trim().lowercase()
        val qTokens = qLower.split(Regex("""\s+""")).filter { it.length >= 2 }

        return try {
            val results = runBlocking(Dispatchers.IO) {
                targetApis.map { api ->
                    async {
                        val res = withTimeoutOrNull(14_000L) {
                            APIRepository(api).search(q, page)
                        }
                        val resp = (res as? Resource.Success)?.value
                        Triple(api, resp?.items.orEmpty(), resp?.hasNext == true)
                    }
                }.awaitAll()
            }

            // Order real results first (ranked by relevance), lazy CF placeholders at the bottom
            val realSections = mutableListOf<Pair<Int, JSONObject>>()
            val lazySections = mutableListOf<JSONObject>()

            for ((api, items, hasNext) in results) {
                if (items.isEmpty()) continue
                val isLazyOnly = items.all { it.url.contains(LAZY_SEARCH_PREFIX) }
                val sortedItems = if (!isLazyOnly && qLower.isNotBlank()) {
                    items.sortedByDescending { scoreTitle(it.name, qLower, qTokens) }
                } else items

                val itemsArr = JSONArray()
                sortedItems.take(25).forEach { item ->
                    val isLazy = item.url.contains(LAZY_SEARCH_PREFIX)
                    val lazyQuery = if (isLazy) {
                        item.url.substringAfter(LAZY_SEARCH_PREFIX).substringAfter("|", qLower)
                    } else ""
                    itemsArr.put(
                        JSONObject().apply {
                            put("name", item.name)
                            put("url", item.url)
                            put("apiName", item.apiName)
                            put("poster", buildProxyImgUrl(item.posterUrl, api.mainUrl))
                            put("type", item.type?.name ?: "")
                            put("isLive", item.type == com.lagradost.cloudstream3.TvType.Live)
                            put("isLazy", isLazy)
                            if (isLazy) put("lazyQuery", lazyQuery)
                        }
                    )
                }
                val secJson = JSONObject().apply {
                    put("name", api.name)
                    put("apiName", api.name)
                    put("page", page)
                    put("hasNext", hasNext && !isLazyOnly)
                    put("searchQuery", q)
                    put("items", itemsArr)
                }
                if (isLazyOnly) {
                    lazySections.add(secJson)
                } else {
                    val best = sortedItems.firstOrNull()?.let { scoreTitle(it.name, qLower, qTokens) } ?: 0
                    realSections.add(best to secJson)
                }
            }

            val sections = JSONArray()
            realSections.sortedByDescending { it.first }.forEach { sections.put(it.second) }
            lazySections.forEach { sections.put(it) }
            JSONObject().put("ok", true).put("page", page).put("sections", sections)
        } catch (e: Exception) {
            errorJson(e.message ?: "Search error")
        }
    }

    private fun scoreTitle(title: String, qLower: String, qTokens: List<String>): Int {
        val t = title.trim().lowercase()
        if (t == qLower) return 100
        if (t.startsWith(qLower)) return 80
        if (t.contains(qLower)) return 60
        if (qTokens.isNotEmpty() && qTokens.all { t.contains(it) }) return 40
        return 0
    }

    private fun handleDetails(
        apiName: String,
        url: String,
        allowForegroundEscalation: Boolean = true
    ): JSONObject {
        val api = resolveApi(apiName)
            ?: return errorJson("Provider '$apiName' not found")
        if (url.isBlank()) return errorJson("Missing URL")
        if (allowForegroundEscalation && appContext != null &&
            isCloudflareBlockedWhileBackgrounded(url)
        ) {
            Log.d(TAG, "CF detected while backgrounded for ${api.name} details — escalating")
            return escalateToPhoneForeground(api.name) {
                handleDetails(apiName, url, allowForegroundEscalation = false)
            }
        }

        return try {
            val res = runBlocking(Dispatchers.IO) {
                APIRepository(api).load(url)
            }
            when (res) {
                is Resource.Success -> {
                    val d = res.value
                    val eps = JSONArray()
                    when (d) {
                        is MovieLoadResponse -> {
                            eps.put(
                                JSONObject().apply {
                                    put("name", d.name)
                                    put("data", d.dataUrl)
                                    put("episode", 1)
                                }
                            )
                        }
                        is TvSeriesLoadResponse -> {
                            d.episodes.forEachIndexed { idx, ep ->
                                val label = buildString {
                                    if (ep.season != null) append("S${ep.season} ")
                                    append(ep.name?.takeIf { it.isNotBlank() } ?: "Episode ${ep.episode ?: (idx + 1)}")
                                }
                                eps.put(
                                    JSONObject().apply {
                                        put("name", label)
                                        put("data", ep.data)
                                        put("episode", ep.episode ?: (idx + 1))
                                    }
                                )
                            }
                        }
                        else -> {
                            eps.put(
                                JSONObject().apply {
                                    put("name", d.name)
                                    put("data", d.url)
                                    put("episode", 1)
                                }
                            )
                        }
                    }
                    JSONObject().apply {
                        put("ok", true)
                        put("title", d.name)
                        put("url", d.url)
                        put("apiName", d.apiName)
                        put("poster", buildProxyImgUrl(d.posterUrl, api.mainUrl))
                        put("plot", d.plot ?: "")
                        put("year", d.year?.toString() ?: "")
                        put("type", d.type.name)
                        put("episodes", eps)
                    }
                }
                is Resource.Failure -> {
                    val err = res.errorString.ifBlank { "Details load failed" }
                    if (allowForegroundEscalation && appContext != null) {
                        escalateToPhoneForeground(api.name) {
                            handleDetails(apiName, url, allowForegroundEscalation = false)
                        }
                    } else {
                        errorJson(err)
                    }
                }
                else -> errorJson("Timed out loading details")
            }
        } catch (e: Exception) {
            errorJson(e.message ?: "Details error")
        }
    }

    private val ytEmbedRegex = Regex(
        """(?:https?:)?//(?:www\.)?(?:youtube\.com/(?:embed/|watch\?v=)|youtu\.be/)([A-Za-z0-9_-]{11})""",
        RegexOption.IGNORE_CASE
    )

    private fun extractYouTubeId(text: String): String? =
        ytEmbedRegex.find(text)?.groupValues?.getOrNull(1)

    private fun handleLinks(
        apiName: String,
        epData: String,
        fallbackUrl: String?,
        allowForegroundEscalation: Boolean = true
    ): JSONObject {
        val api = resolveApi(apiName)
            ?: return errorJson("Provider '$apiName' not found")
        if (epData.isBlank()) return errorJson("Missing episode data")

        // Fast path: if episode data itself is a YouTube link, play directly in TV YouTube iframe
        extractYouTubeId(epData)?.let { ytId ->
            return JSONObject()
                .put("ok", true)
                .put("youtubeEmbed", "https://www.youtube.com/embed/$ytId?autoplay=1")
                .put("links", JSONArray())
                .put("subtitles", JSONArray())
        }

        // Quick non-invasive check: if epData is an HTTP page containing a YouTube embed
        // (e.g. Watanflix, which otherwise opens a phone-only YouTubePlayer dialog and blocks),
        // play the YouTube embed natively on the TV!
        if (epData.startsWith("http://", ignoreCase = true) || epData.startsWith("https://", ignoreCase = true)) {
            val ytId = try {
                runBlocking(Dispatchers.IO) {
                    withTimeoutOrNull(4_000L) {
                        val html = app.get(epData, referer = api.mainUrl).text
                        extractYouTubeId(html)
                    }
                }
            } catch (_: Exception) {
                null
            }
            if (!ytId.isNullOrBlank()) {
                return JSONObject()
                    .put("ok", true)
                    .put("youtubeEmbed", "https://www.youtube.com/embed/$ytId?autoplay=1")
                    .put("links", JSONArray())
                    .put("subtitles", JSONArray())
            }
        }

        val collectedLinks = CopyOnWriteArrayList<ExtractorLink>()
        val collectedSubs = CopyOnWriteArrayList<Pair<String, String>>()

        return try {
            // Race against a 25s timer WITHOUT cancelling the provider coroutine (prevents
            // providers with non-main-thread invokeOnCancellation from crashing on timeout).
            val done = CompletableDeferred<Unit>()
            val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            bgScope.launch {
                try {
                    APIRepository(api).loadLinks(
                        data = epData,
                        isCasting = true,
                        fallbackPageUrl = fallbackUrl,
                        subtitleCallback = { sub ->
                            if (sub.url.isNotBlank()) {
                                collectedSubs.add(sub.lang to sub.url)
                            }
                        },
                        callback = { link ->
                            if (link.url.isNotBlank()) {
                                collectedLinks.add(link)
                            }
                        }
                    )
                } finally {
                    done.complete(Unit)
                }
            }
            runBlocking {
                withTimeoutOrNull(25_000L) { done.await() }
            }

            // Only escalate to phone notification if the app is actually backgrounded
            // (so a CF WebView couldn't open); if already in foreground, 0 links means
            // the provider genuinely has no playable streams for this item.
            if (collectedLinks.isEmpty() && allowForegroundEscalation && appContext != null &&
                !com.lagradost.cloudstream3.MainActivity.isActivityResumed
            ) {
                return escalateToPhoneForeground(api.name) {
                    handleLinks(apiName, epData, fallbackUrl, allowForegroundEscalation = false)
                }
            }

            // Ensure relay server is alive and register each link so Samsung TV gets
            // clean CORS + Referer/Cookie/UA-proxied local HTTP URLs.
            CastSessionManager.relay.start(appContext)
            val linksArr = JSONArray()
            collectedLinks.distinctBy { it.url }.forEach { link ->
                try {
                    val headers = CastHeaderManager.buildFullHeaders(link)
                    val relayed = CastSessionManager.relay.registerStream(link, headers)
                    linksArr.put(
                        JSONObject().apply {
                            put("name", link.name.ifBlank { link.source })
                            put("url", relayed.url)
                            put("mimeType", relayed.mimeType)
                            put("isHls", link.type == ExtractorLinkType.M3U8 || relayed.url.contains(".m3u8", ignoreCase = true))
                        }
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to relay link ${link.url}: ${e.message}")
                }
            }

            val subsArr = JSONArray()
            collectedSubs.distinctBy { it.second }.forEach { (lang, subUrl) ->
                subsArr.put(
                    JSONObject().apply {
                        put("lang", lang.ifBlank { "Auto" })
                        put("url", "/api/sub?url=${URLEncoder.encode(subUrl, "UTF-8")}")
                    }
                )
            }

            JSONObject().apply {
                put("ok", true)
                put("links", linksArr)
                put("subtitles", subsArr)
            }
        } catch (e: Exception) {
            errorJson(e.message ?: "Link loading error")
        }
    }

    private fun handleRemotePoll(since: Long?): JSONObject {
        synchronized(remoteLock) {
            // Initial handshake: return current sequence without replaying old commands
            if (since == null) {
                return JSONObject()
                    .put("ok", true)
                    .put("seq", remoteSeq)
                    .put("events", JSONArray())
            }
            if (remoteSeq <= since && isRunning) {
                try {
                    remoteLock.wait(12_000L)
                } catch (_: InterruptedException) {
                }
            }
            val arr = JSONArray()
            for (ev in remoteEvents) {
                if (ev.seq > since) {
                    arr.put(
                        JSONObject()
                            .put("seq", ev.seq)
                            .put("cmd", ev.cmd)
                            .put("text", ev.text)
                    )
                }
            }
            return JSONObject()
                .put("ok", true)
                .put("seq", remoteSeq)
                .put("events", arr)
        }
    }

    private fun handleCfStatus(id: String): JSONObject {
        val task = TvWebCfChallengeManager.getTask(id)
            ?: return JSONObject().put("ok", true).put("status", "CANCELLED").put("cancelled", true)
        return JSONObject().apply {
            put("ok", true)
            put("status", task.status.name)
            put("solved", task.status == TvWebCfChallengeManager.Status.SOLVED)
            put("failed", task.status == TvWebCfChallengeManager.Status.FAILED)
            put("cancelled", task.status == TvWebCfChallengeManager.Status.CANCELLED)
            if (task.status == TvWebCfChallengeManager.Status.SOLVED && task.result != null) {
                put("result", task.result)
            }
            if (!task.errorMessage.isNullOrBlank()) {
                put("error", sanitizeError(task.errorMessage))
            }
        }
    }

    private fun escalateToPhoneForeground(label: String, executor: () -> JSONObject): JSONObject {
        val ctx = appContext ?: return errorJson("Server context unavailable")
        val task = TvWebCfChallengeManager.enqueueForegroundTask(ctx, label, executor)
        return JSONObject()
            .put("ok", false)
            .put("cfRequired", true)
            .put("cfId", task.id)
            .put("error", "Verification needed for $label — tap the notification on your phone.")
    }

    private val proxyClient by lazy {
        app.baseClient.newBuilder()
            .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    private fun handleImageProxy(output: OutputStream, url: String, referer: String?) {
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            sendResponse(output, 404, "text/plain", ByteArray(0))
            return
        }
        try {
            val reqBuilder = okhttp3.Request.Builder().url(url)
            if (!referer.isNullOrBlank()) reqBuilder.header("Referer", referer)
            proxyClient.newCall(reqBuilder.build()).execute().use { resp ->
                val bytes = if (resp.isSuccessful) resp.body?.bytes() else null
                if (bytes != null && bytes.isNotEmpty()) {
                    val ct = resp.header("Content-Type") ?: "image/jpeg"
                    sendResponse(
                        output,
                        200,
                        ct,
                        bytes,
                        extraHeaders = mapOf("Cache-Control" to "public, max-age=3600")
                    )
                } else {
                    sendResponse(output, 404, "text/plain", ByteArray(0))
                }
            }
        } catch (_: Exception) {
            sendResponse(output, 502, "text/plain", ByteArray(0))
        }
    }

    private fun handleSubtitleProxy(output: OutputStream, url: String) {
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            sendResponse(output, 404, "text/plain", ByteArray(0))
            return
        }
        try {
            val rawBytes = proxyClient.newCall(okhttp3.Request.Builder().url(url).build()).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.bytes() else null
            } ?: run {
                sendResponse(output, 504, "text/plain", ByteArray(0))
                return
            }

            // Auto-detect UTF-8 vs Arabic Windows-1256 so Arabic subtitles render cleanly on TV
            val text = decodeSubtitleBytes(rawBytes)
            val vtt = convertToWebVtt(text)
            sendResponse(output, 200, "text/vtt; charset=utf-8", vtt.toByteArray(Charsets.UTF_8))
        } catch (_: Exception) {
            sendResponse(output, 502, "text/plain", ByteArray(0))
        }
    }

    private fun decodeSubtitleBytes(bytes: ByteArray): String {
        val detector = UniversalDetector()
        detector.handleData(bytes, 0, bytes.size)
        detector.dataEnd()
        val detected = detector.detectedCharset
        val charsetName = when {
            detected != null -> detected
            else -> {
                val utf8 = String(bytes, Charsets.UTF_8)
                val hasInvalid = utf8.indexOf('\uFFFD') >= 0
                val highBytes = bytes.count { (it.toInt() and 0xFF) in 0xC1..0xFA }
                if (hasInvalid && highBytes > 15) "windows-1256" else "UTF-8"
            }
        }
        return try {
            String(bytes, Charset.forName(charsetName))
        } catch (_: Exception) {
            String(bytes, Charsets.UTF_8)
        }
    }

    private fun convertToWebVtt(raw: String): String {
        val clean = raw.trimStart('\uFEFF', '\u200B').replace("\r\n", "\n").replace("\r", "\n")
        if (clean.startsWith("WEBVTT", ignoreCase = true)) return clean
        // Convert SRT timestamp commas (00:01:23,456 --> 00:01:25,789) to WebVTT dots
        val converted = clean.replace(
            Regex("""(\d{2}:\d{2}:\d{2}),(\d{3})"""),
            "$1.$2"
        )
        return "WEBVTT\n\n$converted"
    }

    // ── Utilities ────────────────────────────────────────────────────

    private fun buildProxyImgUrl(posterUrl: String?, referer: String?): String {
        if (posterUrl.isNullOrBlank()) return ""
        val encUrl = URLEncoder.encode(posterUrl, "UTF-8")
        val encRef = if (!referer.isNullOrBlank()) "&ref=${URLEncoder.encode(referer, "UTF-8")}" else ""
        return "/api/img?url=$encUrl$encRef"
    }

    private fun errorJson(msg: String): JSONObject =
        JSONObject().put("ok", false).put("error", sanitizeError(msg))

    private fun sanitizeError(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isBlank()) return "Provider temporarily unavailable"
        val lower = text.lowercase()
        return when {
            lower.contains("unexpected character ('<'") || lower.contains("jsonparseexception") ->
                "Provider returned an HTML error page (Cloudflare or site down). Try another provider."
            lower.contains("timeout") || lower.contains("timed out") ->
                "Provider timed out. Try again or pick another provider."
            lower.contains("unable to resolve host") || lower.contains("unknownhost") ->
                "Provider domain is unreachable."
            lower.contains("403") || lower.contains("cloudflare") ->
                "Blocked by Cloudflare. Try searching or another provider."
            else -> text.lineSequence().firstOrNull { it.isNotBlank() }?.take(140)
                ?: "Provider temporarily unavailable"
        }
    }

    private fun sendJson(output: OutputStream, json: JSONObject) {
        sendResponse(output, 200, "application/json; charset=utf-8", json.toString().toByteArray(Charsets.UTF_8))
    }

    private fun sendResponse(
        output: OutputStream,
        status: Int,
        contentType: String,
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val reason = when (status) {
            200 -> "OK"
            204 -> "No Content"
            404 -> "Not Found"
            502 -> "Bad Gateway"
            504 -> "Gateway Timeout"
            else -> "Error"
        }
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $status $reason\r\n")
        sb.append("Content-Type: $contentType\r\n")
        sb.append("Content-Length: ${body.size}\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Access-Control-Allow-Methods: GET, OPTIONS\r\n")
        if (!extraHeaders.containsKey("Cache-Control")) {
            sb.append("Cache-Control: no-store, no-cache, must-revalidate\r\n")
        }
        sb.append("Connection: close\r\n")
        for ((k, v) in extraHeaders) {
            sb.append("$k: $v\r\n")
        }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (body.isNotEmpty()) output.write(body)
        output.flush()
    }

    private fun parseQuery(qs: String): Map<String, String> {
        if (qs.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in qs.split('&')) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                out[k] = v
            }
        }
        return out
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.deleteCharAt(sb.length - 1)
                return sb.toString()
            }
            sb.append(b.toChar())
        }
    }
}
