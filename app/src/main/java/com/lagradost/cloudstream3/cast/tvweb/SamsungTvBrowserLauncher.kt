package com.lagradost.cloudstream3.cast.tvweb

import android.annotation.SuppressLint
import android.util.Base64
import com.lagradost.api.Log
import com.lagradost.cloudstream3.AcraApplication
import com.lagradost.cloudstream3.cast.CastDeviceType
import com.lagradost.cloudstream3.cast.CastSessionManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Discovers Smart TVs on Wi-Fi and 1-tap launches their built-in browser directly to
 * [TvWebServer.currentUrl] without typing:
 * - **Samsung Tizen**: `wss://<ip>:8002` (or `ws://<ip>:8001`) `ed.apps.launch` (`org.tizen.browser`)
 * - **LG webOS**: `ws://<ip>:3000` SSAP `ssap://system.launcher/open`
 */
object SamsungTvBrowserLauncher {

    private const val TAG = "SmartTvLauncher"

    enum class TvPlatform(val label: String) {
        SAMSUNG_TIZEN("Samsung TV"),
        LG_WEBOS("LG webOS"),
        GOOGLE_CAST("Google Cast / Android TV"),
        CLOUDSTREAM_TV("CloudStream TV"),
        DLNA_OTHER("DLNA / Smart TV"),
    }

    data class DiscoveredSmartTv(
        val name: String,
        val ip: String,
        val platform: TvPlatform,
        val port: Int = 0,
    )

    /**
     * Returns ALL Cast-discovered devices on Wi-Fi (same list as the Cast Icon: Samsung TV,
     * NVIDIA SHIELD, Chromecast, Android TV, LG webOS, CloudStream TV, DLNA renderers),
     * classifying each device with its best open-URL launch protocol.
     */
    suspend fun findSmartTvs(): List<DiscoveredSmartTv> = withContext(Dispatchers.IO) {
        val all = CastSessionManager.allDevices.value
        val seen = LinkedHashSet<String>()
        val out = mutableListOf<DiscoveredSmartTv>()

        for (dev in all) {
            val key = if (dev.host.isNotBlank()) "${dev.host}|${dev.type}" else dev.id
            if (!seen.add(key)) continue

            val platform = when {
                dev.type == CastDeviceType.CLOUDSTREAM -> TvPlatform.CLOUDSTREAM_TV
                dev.type == CastDeviceType.GOOGLE_CAST -> TvPlatform.GOOGLE_CAST
                dev.host.isNotBlank() && (dev.name.contains("samsung", ignoreCase = true) || isSamsungTizenApiAvailable(dev.host)) ->
                    TvPlatform.SAMSUNG_TIZEN
                dev.host.isNotBlank() && (dev.name.contains("lg", ignoreCase = true) ||
                    dev.name.contains("webos", ignoreCase = true) ||
                    isTcpPortOpen(dev.host, 3000)) ->
                    TvPlatform.LG_WEBOS
                else -> TvPlatform.DLNA_OTHER
            }
            out.add(DiscoveredSmartTv(dev.name, dev.host, platform, dev.port))
        }
        out.sortedWith(
            compareBy<DiscoveredSmartTv> {
                when (it.platform) {
                    TvPlatform.SAMSUNG_TIZEN -> 0
                    TvPlatform.LG_WEBOS -> 1
                    TvPlatform.GOOGLE_CAST -> 2
                    TvPlatform.CLOUDSTREAM_TV -> 3
                    TvPlatform.DLNA_OTHER -> 4
                }
            }.thenBy { it.name.lowercase() }
        )
    }

    private fun isSamsungTizenApiAvailable(ip: String): Boolean {
        return try {
            val client = OkHttpClient.Builder()
                .connectTimeout(1500, TimeUnit.MILLISECONDS)
                .readTimeout(1500, TimeUnit.MILLISECONDS)
                .build()
            val req = Request.Builder().url("http://$ip:8001/api/v2/").build()
            client.newCall(req).execute().use { resp ->
                resp.isSuccessful && (resp.body?.string()?.contains("Tizen", ignoreCase = true) == true)
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun isTcpPortOpen(ip: String, port: Int): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(ip, port), 1000)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    suspend fun launchUrlOnTv(tv: DiscoveredSmartTv, targetUrl: String): Result<String> {
        return when (tv.platform) {
            TvPlatform.SAMSUNG_TIZEN -> launchOnSamsung(tv.ip, targetUrl)
            TvPlatform.LG_WEBOS -> launchOnLgWebOs(tv.ip, targetUrl)
            TvPlatform.GOOGLE_CAST, TvPlatform.CLOUDSTREAM_TV, TvPlatform.DLNA_OTHER ->
                launchViaDialOrFallback(tv, targetUrl)
        }
    }

    /**
     * Attempts to open [targetUrl] on Google Cast / Android TV / NVIDIA SHIELD / generic DLNA
     * devices by probing Samsung Tizen, LG webOS, and standard DIAL (`:8008/apps/...`) endpoints.
     */
    private suspend fun launchViaDialOrFallback(
        tv: DiscoveredSmartTv,
        targetUrl: String,
    ): Result<String> = withContext(Dispatchers.IO) {
        if (tv.ip.isBlank()) {
            return@withContext Result.failure(
                IllegalStateException("${tv.name} has no reachable IP for remote browser launch — URL copied")
            )
        }

        // 1. Some multi-protocol TVs advertise as Google Cast / DLNA but also expose Tizen or webOS
        if (isSamsungTizenApiAvailable(tv.ip)) {
            val res = launchOnSamsung(tv.ip, targetUrl)
            if (res.isSuccess) return@withContext res
        }
        if (isTcpPortOpen(tv.ip, 3000)) {
            val res = launchOnLgWebOs(tv.ip, targetUrl)
            if (res.isSuccess) return@withContext res
        }

        // 2. Try DIAL (port 8008) — supported by Chromecast, NVIDIA SHIELD, Android TV, Fire TV, Smart TVs
        val dialEndpoints = listOf(
            "http://${tv.ip}:8008/apps/Browser",
            "http://${tv.ip}:8008/apps/Chrome",
            "http://${tv.ip}:8008/apps/WebBrowser",
            "http://${tv.ip}:8008/apps/org.tizen.browser",
        )
        val client = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .build()
        val body = targetUrl.toRequestBody("text/plain; charset=utf-8".toMediaType())
        for (endpoint in dialEndpoints) {
            try {
                val req = Request.Builder().url(endpoint).post(body).build()
                client.newCall(req).execute().use { resp ->
                    if (resp.code in 200..204) {
                        Log.d(TAG, "DIAL launch succeeded on ${tv.name} via $endpoint")
                        return@withContext Result.success("Sent open-page request to ${tv.name}")
                    }
                }
            } catch (_: Exception) {
            }
        }

        Result.failure(
            IllegalStateException("${tv.name} does not allow remote browser launch — URL copied to clipboard")
        )
    }

    // ── Samsung Tizen ────────────────────────────────────────────────

    private suspend fun launchOnSamsung(tvIp: String, targetUrl: String): Result<String> = withContext(Dispatchers.IO) {
        val tokenKey = "samsung_tv_token/$tvIp"
        val savedToken = try { AcraApplication.getKey<String>(tokenKey) } catch (_: Exception) { null }
        val nameB64 = Base64.encodeToString("CloudStream".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

        val wssUrl = buildString {
            append("wss://$tvIp:8002/api/v2/channels/samsung.remote.control?name=$nameB64")
            if (!savedToken.isNullOrBlank()) append("&token=$savedToken")
        }
        val firstTry = sendSamsungLaunch(wssUrl, tvIp, tokenKey, targetUrl)
        if (firstTry.isSuccess) return@withContext firstTry

        val wsUrl = "ws://$tvIp:8001/api/v2/channels/samsung.remote.control?name=$nameB64"
        val fallbackTry = sendSamsungLaunch(wsUrl, tvIp, tokenKey, targetUrl)
        if (fallbackTry.isSuccess) fallbackTry else firstTry
    }

    private suspend fun sendSamsungLaunch(
        wsUrl: String,
        tvIp: String,
        tokenKey: String,
        targetUrl: String,
    ): Result<String> {
        val client = buildLocalTvOkHttpClient()
        val resultDeferred = CompletableDeferred<Result<String>>()
        var activeSocket: WebSocket? = null

        val listener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                Log.d(TAG, "Samsung [$tvIp] msg: ${text.take(200)}")
                try {
                    val json = JSONObject(text)
                    when (json.optString("event")) {
                        "ms.channel.connect" -> {
                            val newToken = json.optJSONObject("data")?.optString("token")?.takeIf { it.isNotBlank() }
                            if (newToken != null) {
                                try { AcraApplication.setKey(tokenKey, newToken) } catch (_: Exception) {}
                            }
                            val launchPayload = JSONObject().apply {
                                put("method", "ms.channel.emit")
                                put("params", JSONObject().apply {
                                    put("event", "ed.apps.launch")
                                    put("to", "host")
                                    put("data", JSONObject().apply {
                                        put("appId", "org.tizen.browser")
                                        put("action_type", "NATIVE_LAUNCH")
                                        put("metaTag", targetUrl)
                                    })
                                })
                            }
                            webSocket.send(launchPayload.toString())
                            resultDeferred.complete(Result.success("Opened on Samsung TV ($tvIp)"))
                        }
                        "ms.channel.unauthorized", "ms.channel.timeOut" -> {
                            try { AcraApplication.removeKey(tokenKey) } catch (_: Exception) {}
                            resultDeferred.complete(
                                Result.failure(IllegalStateException("Press Allow on your Samsung TV and try again"))
                            )
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed parsing Samsung message: ${e.message}")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!resultDeferred.isCompleted) {
                    resultDeferred.complete(Result.failure(t))
                }
            }
        }

        return try {
            activeSocket = client.newWebSocket(Request.Builder().url(wsUrl).build(), listener)
            val res = withTimeoutOrNull(25_000L) { resultDeferred.await() }
                ?: Result.failure(IllegalStateException("Timed out waiting for Samsung TV approval"))
            if (res.isSuccess) delay(1_200L)
            res
        } finally {
            try { activeSocket?.close(1000, "Done") } catch (_: Exception) {}
            try { client.dispatcher.executorService.shutdown() } catch (_: Exception) {}
        }
    }

    // ── LG webOS (SSAP) ──────────────────────────────────────────────

    private suspend fun launchOnLgWebOs(tvIp: String, targetUrl: String): Result<String> = withContext(Dispatchers.IO) {
        val keyPref = "lg_webos_key/$tvIp"
        val savedKey = try { AcraApplication.getKey<String>(keyPref) } catch (_: Exception) { null }
        val client = buildLocalTvOkHttpClient()
        val resultDeferred = CompletableDeferred<Result<String>>()
        var activeSocket: WebSocket? = null

        val registerPayload = JSONObject().apply {
            put("type", "register")
            put("id", "reg_1")
            put("payload", JSONObject().apply {
                put("forcePairing", false)
                put("pairingType", "PROMPT")
                if (!savedKey.isNullOrBlank()) put("client-key", savedKey)
                put("manifest", JSONObject().apply {
                    put("manifestVersion", 1)
                    put("appVersion", "1.0")
                    put("permissions", JSONArray().apply {
                        put("LAUNCH")
                        put("LAUNCH_WEBAPP")
                        put("CONTROL_INPUT_TEXT")
                    })
                })
            })
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(registerPayload.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                Log.d(TAG, "LG [$tvIp] msg: ${text.take(200)}")
                try {
                    val json = JSONObject(text)
                    val type = json.optString("type")
                    if (type == "registered") {
                        val clientKey = json.optJSONObject("payload")?.optString("client-key")
                        if (!clientKey.isNullOrBlank()) {
                            try { AcraApplication.setKey(keyPref, clientKey) } catch (_: Exception) {}
                        }
                        val openCmd = JSONObject().apply {
                            put("id", "open_1")
                            put("type", "request")
                            put("uri", "ssap://system.launcher/open")
                            put("payload", JSONObject().put("target", targetUrl))
                        }
                        webSocket.send(openCmd.toString())
                        resultDeferred.complete(Result.success("Opened on LG TV ($tvIp)"))
                    } else if (type == "error") {
                        resultDeferred.complete(
                            Result.failure(IllegalStateException("Press Accept on your LG TV and try again"))
                        )
                    }
                } catch (_: Exception) {
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!resultDeferred.isCompleted) {
                    resultDeferred.complete(Result.failure(t))
                }
            }
        }

        return@withContext try {
            activeSocket = client.newWebSocket(Request.Builder().url("ws://$tvIp:3000").build(), listener)
            val res = withTimeoutOrNull(25_000L) { resultDeferred.await() }
                ?: Result.failure(IllegalStateException("Timed out waiting for LG TV approval"))
            if (res.isSuccess) delay(1_200L)
            res
        } finally {
            try { activeSocket?.close(1000, "Done") } catch (_: Exception) {}
            try { client.dispatcher.executorService.shutdown() } catch (_: Exception) {}
        }
    }

    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private fun buildLocalTvOkHttpClient(): OkHttpClient {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
        }
        return OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
    }
}
