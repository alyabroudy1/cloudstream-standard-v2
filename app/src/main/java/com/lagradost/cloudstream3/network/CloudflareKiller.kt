package com.lagradost.cloudstream3.network

import android.util.Log
import android.webkit.CookieManager
import androidx.annotation.AnyThread
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.debugWarning
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.nicehttp.Requests.Companion.await
import com.lagradost.nicehttp.cookies
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

@AnyThread
class CloudflareKiller internal constructor(
    private val clientProvider: () -> OkHttpClient,
    private val cookieGetter: (String) -> String?,
    private val cookieFlusher: () -> Unit,
    private val hostCookieExpirer: (String) -> Unit,
    private val userAgentProvider: suspend () -> String?,
    private val syncUserAgentProvider: () -> String?,
    private val webViewSolver: suspend (url: String, checkSolved: (Request) -> Boolean) -> Unit,
) : Interceptor {

    /** Binary-compatible public zero-arg constructor used by `:app` and external plugins. */
    constructor() : this(
        clientProvider = { app.baseClient },
        cookieGetter = { url -> safe { CookieManager.getInstance()?.getCookie(url) } },
        cookieFlusher = { safe { CookieManager.getInstance()?.flush() } },
        hostCookieExpirer = { host -> defaultExpireHostClearanceCookie(host) },
        userAgentProvider = { WebViewResolver.getWebViewUserAgent() },
        syncUserAgentProvider = { WebViewResolver.webViewUserAgent },
        webViewSolver = { url, checkSolved ->
            WebViewResolver(
                Regex(".^"),
                userAgent = null,
                useOkhttp = false,
                additionalUrls = listOf(Regex("."))
            ).resolveUsingWebView(url, requestCallBack = checkSolved)
        }
    )

    companion object {
        const val TAG = "CloudflareKiller"
        private val ERROR_CODES = listOf(403, 503)
        private val CLOUDFLARE_SERVERS = listOf("cloudflare-nginx", "cloudflare")
        private const val FRESH_SOLVE_WINDOW_MS = 10_000L

        // Shared across all CloudflareKiller instances so plugins creating a new instance per
        // request still reuse freshly solved cf_clearance cookies and serialize per host.
        private val sharedCookies = ConcurrentHashMap<String, Map<String, String>>()
        private val knownRedirectTargets = ConcurrentHashMap<String, String>()
        private val hostMutexes = ConcurrentHashMap<String, Mutex>()
        private val hostSolvedAt = ConcurrentHashMap<String, Long>()

        internal fun resetSharedStateForTests() {
            sharedCookies.clear()
            knownRedirectTargets.clear()
            hostMutexes.clear()
            hostSolvedAt.clear()
        }

        private fun normalizeHost(host: String): String =
            host.lowercase().removePrefix("www.")

        private fun mutexForHost(host: String): Mutex =
            hostMutexes.getOrPut(normalizeHost(host)) { Mutex() }

        private fun defaultExpireHostClearanceCookie(host: String) {
            val norm = normalizeHost(host)
            safe {
                val cm = CookieManager.getInstance() ?: return@safe
                val expired = "cf_clearance=; Max-Age=0; Path=/"
                cm.setCookie("https://$norm/", expired)
                cm.setCookie("https://www.$norm/", expired)
                cm.setCookie("https://$host/", expired)
                cm.flush()
            }
        }

        fun parseCookieMap(cookie: String): Map<String, String> {
            return cookie.split(";").associate {
                val split = it.split("=", limit = 2)
                (split.getOrNull(0)?.trim() ?: "") to (split.getOrNull(1)?.trim() ?: "")
            }.filter { it.key.isNotBlank() && it.value.isNotBlank() }
        }
    }

    // Do NOT wipe global CookieManager in init — doing so erased valid cf_clearance cookies
    // already solved by other providers or earlier in the session.

    val savedCookies: MutableMap<String, Map<String, String>> = ConcurrentHashMap()

    private fun findSavedCookies(host: String): Map<String, String>? {
        val norm = normalizeHost(host)
        return savedCookies[host]
            ?: savedCookies[norm]
            ?: savedCookies["www.$norm"]
            ?: sharedCookies[host]
            ?: sharedCookies[norm]
            ?: sharedCookies["www.$norm"]
    }

    private fun storeSavedCookies(host: String, cookies: Map<String, String>) {
        val norm = normalizeHost(host)
        savedCookies[host] = cookies
        savedCookies[norm] = cookies
        sharedCookies[host] = cookies
        sharedCookies[norm] = cookies
        hostSolvedAt[norm] = System.currentTimeMillis()
    }

    private fun evictSavedCookies(host: String) {
        val norm = normalizeHost(host)
        savedCookies.remove(host)
        savedCookies.remove(norm)
        savedCookies.remove("www.$norm")
        sharedCookies.remove(host)
        sharedCookies.remove(norm)
        sharedCookies.remove("www.$norm")
    }

    private fun isCloudflareChallenge(response: Response): Boolean {
        val server = response.header("Server")?.lowercase() ?: ""
        val cfMitigated = response.header("cf-mitigated") != null
        return (server in CLOUDFLARE_SERVERS || cfMitigated) && response.code in ERROR_CODES
    }

    /**
     * Gets the headers with cookies, webview user agent included!
     */
    fun getCookieHeaders(url: String): Headers {
        val userAgentHeaders = syncUserAgentProvider()?.let {
            mapOf("user-agent" to it)
        } ?: emptyMap()

        val host = safe { URI(url).host } ?: ""
        return getHeaders(userAgentHeaders, findSavedCookies(host) ?: emptyMap())
    }

    override fun intercept(chain: Interceptor.Chain): Response = runBlocking {
        val request = chain.request()
        val host = request.url.host
        val norm = normalizeHost(host)

        val directCookies = findSavedCookies(host) ?: run {
            if (trySolveWithSavedCookies(request, expiredClearance = null)) findSavedCookies(host) else null
        }
        val knownRedirectHost = knownRedirectTargets[norm]
        val hasKnownRedirectCookies = knownRedirectHost != null && findSavedCookies(knownRedirectHost) != null

        if (directCookies != null || hasKnownRedirectCookies) {
            val resp = proceedPerHop(request)
            if (!isCloudflareChallenge(resp)) {
                return@runBlocking resp
            }
            val finalReq = resp.request
            val finalHost = finalReq.url.host
            val redirectedCrossDomain = normalizeHost(finalHost) != norm
            resp.close()

            if (redirectedCrossDomain) {
                knownRedirectTargets[norm] = normalizeHost(finalHost)
                val staleRedirectClearance = findSavedCookies(finalHost)?.get("cf_clearance")
                val forceRedirectSolve = staleRedirectClearance != null
                if (forceRedirectSolve) evictSavedCookies(finalHost)
                bypassCloudflare(
                    request = finalReq,
                    originHost = host,
                    forceSolve = forceRedirectSolve,
                    expiredClearance = staleRedirectClearance,
                )?.let {
                    safe { Log.d(TAG, "Solved/refreshed cross-domain CF cookies for $finalHost") }
                    return@runBlocking it
                }
                return@runBlocking chain.proceed(request)
            }

            // Same host returned 403/503 — cached cf_clearance expired; evict ONLY this host and re-solve once
            val expiredClearance = directCookies?.get("cf_clearance")
            evictSavedCookies(host)
            bypassCloudflare(
                request = finalReq,
                originHost = host,
                forceSolve = true,
                expiredClearance = expiredClearance,
            )?.let {
                safe { Log.d(TAG, "Refreshed expired cloudflare cookies: ${finalReq.url}") }
                return@runBlocking it
            }
            return@runBlocking chain.proceed(request)
        }

        val response = chain.proceed(request)
        if (!isCloudflareChallenge(response)) {
            return@runBlocking response
        }

        // Solve against response.request (the actual post-redirect domain if an HTTP 301/302 occurred!)
        val challengeReq = response.request
        if (normalizeHost(challengeReq.url.host) != norm) {
            knownRedirectTargets[norm] = normalizeHost(challengeReq.url.host)
        }
        response.close()
        bypassCloudflare(
            request = challengeReq,
            originHost = host,
            forceSolve = false,
            expiredClearance = null,
        )?.let {
            safe { Log.d(TAG, "Succeeded bypassing cloudflare: ${challengeReq.url}") }
            return@runBlocking it
        }

        debugWarning({ true }) { "Failed cloudflare at: ${challengeReq.url}" }
        return@runBlocking chain.proceed(request)
    }

    /**
     * Returns true if valid (and non-expired) cf cookies exist in CookieManager for [request].
     * Saves under both exact and normalized host.
     */
    private fun trySolveWithSavedCookies(request: Request, expiredClearance: String?): Boolean {
        val host = request.url.host
        val norm = normalizeHost(host)
        val scheme = request.url.scheme
        val portPart = if (request.url.port != 80 && request.url.port != 443) ":${request.url.port}" else ""
        val raw = cookieGetter(request.url.toString())
            ?: cookieGetter("$scheme://$norm$portPart/")
            ?: cookieGetter("$scheme://www.$norm$portPart/")
            ?: return false
        if (!raw.contains("cf_clearance")) return false
        val parsed = parseCookieMap(raw)
        val token = parsed["cf_clearance"].orEmpty()
        if (token.isBlank()) return false
        if (!expiredClearance.isNullOrBlank() && token == expiredClearance) {
            return false
        }
        storeSavedCookies(host, parsed)
        cookieFlusher()
        return true
    }

    /**
     * Executes [request] while attaching cookies PER-HOP at the network interceptor level:
     * - Never leaks Domain A's `cf_clearance` onto Domain B across 301/302 redirects.
     * - Automatically attaches Domain B's own `cf_clearance` when Domain A redirects to Domain B.
     */
    private suspend fun proceedPerHop(request: Request): Response {
        val ua = userAgentProvider()
        val initialNormHost = normalizeHost(request.url.host)
        val initialCallerCookies = request.cookies

        val hopClient = clientProvider().newBuilder()
            .addNetworkInterceptor { hopChain ->
                val hopReq = hopChain.request()
                val hopHost = hopReq.url.host
                val hopNorm = normalizeHost(hopHost)
                val hostCookies = findSavedCookies(hopHost) ?: run {
                    if (trySolveWithSavedCookies(hopReq, expiredClearance = null)) {
                        findSavedCookies(hopHost)
                    } else null
                }

                // Use OkHttp's case-insensitive removeHeader/header so we never emit duplicate
                // "User-Agent"/"user-agent" headers or clobber BridgeInterceptor headers
                // (Host, Accept-Encoding, Content-Type, Content-Length, etc.), and never leak
                // the origin host's cf_clearance across a 301/302 cross-domain redirect.
                val mergedCookies = when {
                    hopNorm == initialNormHost -> (hostCookies ?: emptyMap()) + initialCallerCookies
                    else -> hostCookies ?: emptyMap()
                }
                val rebuiltHop = hopReq.newBuilder().apply {
                    removeHeader("Cookie")
                    if (!ua.isNullOrBlank()) {
                        header("User-Agent", ua)
                    }
                    if (mergedCookies.isNotEmpty()) {
                        header(
                            "Cookie",
                            mergedCookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
                        )
                    }
                }.build()
                hopChain.proceed(rebuiltHop)
            }
            .build()

        // Strip top-level Cookie header on initial call so the network interceptor owns per-hop Cookie injection
        val cleanInitial = request.newBuilder().removeHeader("Cookie").build()
        return hopClient.newCall(cleanInitial).await()
    }

    private suspend fun bypassCloudflare(
        request: Request,
        originHost: String,
        forceSolve: Boolean,
        expiredClearance: String?,
    ): Response? {
        val url = request.url.toString()
        val host = request.url.host
        val norm = normalizeHost(host)
        var webViewRedirectedHost: String? = null
        var webViewRedirectedScheme: String? = null
        var webViewRedirectedPort: Int? = null

        val solvedHost = mutexForHost(host).withLock {
            // Double-checked locking: if a sibling request just solved CF for this host, reuse immediately!
            val lastSolved = hostSolvedAt[norm] ?: 0L
            val fresh = findSavedCookies(host)
            val freshToken = fresh?.get("cf_clearance")
            if (fresh != null &&
                !freshToken.isNullOrBlank() &&
                freshToken != expiredClearance &&
                (System.currentTimeMillis() - lastSolved) < FRESH_SOLVE_WINDOW_MS
            ) {
                safe { Log.d(TAG, "Reusing freshly solved CF cookies for $host (skipping duplicate WebView)") }
                return@withLock host
            }

            if (!forceSolve && trySolveWithSavedCookies(request, expiredClearance)) {
                return@withLock host
            }

            if (forceSolve) {
                hostCookieExpirer(host)
            }

            safe { Log.d(TAG, "Loading webview to solve cloudflare for ${request.url}") }
            webViewSolver(url) { webReq ->
                if (trySolveWithSavedCookies(request, expiredClearance)) {
                    true
                } else if (normalizeHost(webReq.url.host) != norm &&
                    trySolveWithSavedCookies(webReq, expiredClearance)
                ) {
                    // In-WebView JS/Meta redirect to a new mirror domain (e.g. faslhds.cam -> fasel-hds.care).
                    // Record ONLY the host/scheme/port — NEVER use webReq's path (which may be /favicon.ico or /style.css)!
                    webViewRedirectedHost = webReq.url.host
                    webViewRedirectedScheme = webReq.url.scheme
                    webViewRedirectedPort = webReq.url.port
                    knownRedirectTargets[norm] = normalizeHost(webReq.url.host)
                    knownRedirectTargets[normalizeHost(originHost)] = normalizeHost(webReq.url.host)
                    safe { Log.d(TAG, "Detected in-WebView cross-domain CF solve: $host -> ${webReq.url.host}") }
                    true
                } else {
                    false
                }
            }

            val finalHost = webViewRedirectedHost ?: host
            if (findSavedCookies(finalHost) != null) finalHost else null
        } ?: return null

        val targetReq = if (webViewRedirectedHost != null && normalizeHost(solvedHost) != norm) {
            // Preserve the exact original path & query while targeting the new mirror host!
            val rebuiltUrl = request.url.newBuilder()
                .scheme(webViewRedirectedScheme ?: request.url.scheme)
                .host(solvedHost)
                .port(webViewRedirectedPort ?: request.url.port)
                .build()
            request.newBuilder().url(rebuiltUrl).build()
        } else {
            request
        }

        return proceedPerHop(targetReq)
    }
}
