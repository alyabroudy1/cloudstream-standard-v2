package com.lagradost.cloudstream3.network

import android.content.Context
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.nicehttp.Requests
import com.lagradost.nicehttp.ignoreAllSSLErrors
import okhttp3.Cache
import okhttp3.Headers
import okhttp3.Headers.Companion.toHeaders
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import org.conscrypt.Conscrypt
import java.io.File
import java.security.Security

fun Requests.initClient(context: Context) {
    // Keep buildDefaultClient() untouched for Coil image loading; attach polite HTTP 429
    // backoff strictly to app.baseClient (provider API calls).
    this.baseClient = buildDefaultClient(context)
        .newBuilder()
        .addInterceptor(Http429RetryInterceptor())
        .build()
}

/**
 * Lightweight, cancel-aware HTTP 429 rate-limit backoff for idempotent GET/HEAD requests
 * with per-host slot staggering so concurrent 429 retries never re-burst at the exact same instant.
 */
internal class Http429RetryInterceptor(
    private val minWaitMs: Long = 1_500L,
    private val maxWaitMs: Long = 4_000L,
    private val staggerStepMs: Long = 350L,
) : Interceptor {
    private val hostLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val hostNextSlotMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)

        if (response.code != 429) return response
        // Cloudflare managed challenges sometimes return HTTP 429 with `cf-mitigated: challenge`;
        // sleeping & retrying without solving the challenge only wastes 2s.
        if (response.header("cf-mitigated") != null) return response
        val method = request.method.uppercase()
        if (method != "GET" && method != "HEAD") return response
        if (chain.call().isCanceled()) return response

        val retryAfterSec = response.header("Retry-After")?.trim()?.toLongOrNull()
        val baseWaitMs = ((retryAfterSec ?: 2L) * 1000L).coerceIn(minWaitMs, maxWaitMs)
        response.close()

        val hostKey = request.url.host.lowercase().removePrefix("www.")
        val lock = hostLocks.getOrPut(hostKey) { Any() }
        val now = System.currentTimeMillis()
        val targetAt = synchronized(lock) {
            val prevSlot = hostNextSlotMs[hostKey] ?: 0L
            val candidate = maxOf(now + baseWaitMs, prevSlot + staggerStepMs)
                .coerceAtMost(now + maxWaitMs + staggerStepMs * 4)
            hostNextSlotMs[hostKey] = candidate
            candidate
        }

        // Sleep in small cancel-aware slices so cancelled requests exit immediately
        while (System.currentTimeMillis() < targetAt) {
            if (chain.call().isCanceled()) break
            try {
                Thread.sleep(minOf(120L, (targetAt - System.currentTimeMillis()).coerceAtLeast(1L)))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        if (chain.call().isCanceled()) {
            throw java.io.IOException("Canceled during HTTP 429 backoff")
        }
        return chain.proceed(request)
    }
}

fun buildDefaultClient(context: Context): OkHttpClient {
    safe { Security.insertProviderAt(Conscrypt.newProvider(), 1) }
    
    val settingsManager = PreferenceManager.getDefaultSharedPreferences(context)
    val dns = settingsManager.getInt(context.getString(R.string.dns_pref), 0)
    val baseClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .ignoreAllSSLErrors()
        .cache(
            // Note that you need to add a ResponseInterceptor to make this 100% active.
            // The server response dictates if and when stuff should be cached.
            Cache(
                directory = File(context.cacheDir, "http_cache"),
                maxSize = 50L * 1024L * 1024L // 50 MiB
            )
        ).apply {
            when (dns) {
                1 -> addGoogleDns()
                2 -> addCloudFlareDns()
//                3 -> addOpenDns()
                4 -> addAdGuardDns()
                5 -> addDNSWatchDns()
                6 -> addQuad9Dns()
                7 -> addDnsSbDns()
                8 -> addCanadianShieldDns()
            }
        }
        // Needs to be build as otherwise the other builders will change this object
        .build()
    return baseClient
}

//val Request.cookies: Map<String, String>
//    get() {
//        return this.headers.getCookies("Cookie")
//    }

private val DEFAULT_HEADERS = mapOf("user-agent" to USER_AGENT)

/**
 * Set headers > Set cookies > Default headers > Default Cookies
 * TODO REMOVE AND REPLACE WITH NICEHTTP
 */
fun getHeaders(
    headers: Map<String, String>,
    cookie: Map<String, String>
): Headers {
    val cookieMap =
        if (cookie.isNotEmpty()) mapOf(
            "Cookie" to cookie.entries.joinToString("; ") {
                "${it.key}=${it.value}"
            }) else mapOf()

    // Case-insensitive merge (DEFAULT_HEADERS -> headers -> cookieMap) so callers passing
    // "User-Agent" or "cookie" never emit duplicate headers alongside "user-agent" / "Cookie".
    val merged = LinkedHashMap<String, String>()
    fun putCaseInsensitive(all: Map<String, String>) {
        for ((k, v) in all) {
            val existingKey = merged.keys.firstOrNull { it.equals(k, ignoreCase = true) }
            if (existingKey != null && existingKey != k) {
                merged.remove(existingKey)
            }
            merged[k] = v
        }
    }
    putCaseInsensitive(DEFAULT_HEADERS)
    putCaseInsensitive(headers)
    putCaseInsensitive(cookieMap)
    return merged.toHeaders()
}