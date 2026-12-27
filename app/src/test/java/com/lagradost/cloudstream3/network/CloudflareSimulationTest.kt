package com.lagradost.cloudstream3.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end JVM simulation suite exercising [CloudflareKiller] and [Http429RetryInterceptor]
 * against a real local TCP HTTP/1.1 socket server with real domain names (`faslhds.cam`,
 * `www.faslhds.cam`, `fasel-hds.care`, `www.fasel-hds.care`) mapped via OkHttp [Dns] to `127.0.0.1`.
 */
class CloudflareSimulationTest {

    private class MiniExchange(
        val requestMethod: String,
        val requestURI: URI,
        private val reqHeaders: Map<String, String>,
    ) {
        val responseHeaders = LinkedHashMap<String, String>()
        var statusCode: Int = 200
        var responseBytes: ByteArray = ByteArray(0)

        fun header(name: String): String = reqHeaders[name.lowercase()].orEmpty()

        fun respond(code: Int, body: String = "", headers: Map<String, String> = emptyMap()) {
            statusCode = code
            responseHeaders.putAll(headers)
            responseBytes = body.toByteArray(Charsets.UTF_8)
        }
    }

    private class MiniHttpServer(private val dispatch: (MiniExchange) -> Unit) {
        private val serverSocket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        private val pool: ExecutorService = Executors.newCachedThreadPool()
        val port: Int = serverSocket.localPort

        init {
            pool.execute {
                while (running.get()) {
                    val sock = try {
                        serverSocket.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    pool.execute { handleClient(sock) }
                }
            }
        }

        private fun readLineCrLf(ins: InputStream): String? {
            val buf = ByteArrayOutputStream()
            var sawAny = false
            while (true) {
                val b = ins.read()
                if (b == -1) return if (sawAny) buf.toString("UTF-8") else null
                sawAny = true
                if (b == '\n'.code) {
                    val arr = buf.toByteArray()
                    val len = if (arr.isNotEmpty() && arr[arr.size - 1] == '\r'.code.toByte()) arr.size - 1 else arr.size
                    return String(arr, 0, len, Charsets.UTF_8)
                }
                buf.write(b)
            }
        }

        private fun handleClient(socket: Socket) {
            socket.use { s ->
                s.soTimeout = 5_000
                val ins = BufferedInputStream(s.getInputStream())
                val outs = BufferedOutputStream(s.getOutputStream())
                val reqLine = readLineCrLf(ins) ?: return
                val parts = reqLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0]
                val rawTarget = parts[1]

                val headers = HashMap<String, String>()
                while (true) {
                    val line = readLineCrLf(ins) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        val k = line.substring(0, idx).trim().lowercase()
                        val v = line.substring(idx + 1).trim()
                        headers[k] = if (headers.containsKey(k)) "${headers[k]}; $v" else v
                    }
                }
                val contentLen = headers["content-length"]?.toIntOrNull() ?: 0
                var remaining = contentLen
                val drain = ByteArray(1024)
                while (remaining > 0) {
                    val n = ins.read(drain, 0, minOf(drain.size, remaining))
                    if (n <= 0) break
                    remaining -= n
                }

                val ex = MiniExchange(method, URI.create(rawTarget), headers)
                try {
                    dispatch(ex)
                } catch (t: Throwable) {
                    ex.respond(500, "ERR: ${t.message}")
                }

                val reason = when (ex.statusCode) {
                    200 -> "OK"
                    302 -> "Found"
                    403 -> "Forbidden"
                    429 -> "Too Many Requests"
                    else -> "Status"
                }
                val sb = StringBuilder()
                sb.append("HTTP/1.1 ").append(ex.statusCode).append(' ').append(reason).append("\r\n")
                ex.responseHeaders.forEach { (k, v) ->
                    sb.append(k).append(": ").append(v).append("\r\n")
                }
                sb.append("Content-Length: ").append(ex.responseBytes.size).append("\r\n")
                sb.append("Connection: close\r\n\r\n")
                outs.write(sb.toString().toByteArray(Charsets.UTF_8))
                if (ex.responseBytes.isNotEmpty()) {
                    outs.write(ex.responseBytes)
                }
                outs.flush()
            }
        }

        fun stop() {
            running.set(false)
            try { serverSocket.close() } catch (_: Throwable) {}
            pool.shutdownNow()
        }
    }

    private lateinit var server: MiniHttpServer
    private var port: Int = 0

    // Simulated Android CookieManager keyed by normalized host
    private val fakeCookieManager = ConcurrentHashMap<String, String>()
    private val solveCount = AtomicInteger(0)
    private val server403Count = AtomicInteger(0)

    @Volatile
    private var handler: (MiniExchange) -> Unit = {}

    private val loopbackDns = Dns {
        listOf(InetAddress.getByName("127.0.0.1"))
    }

    private lateinit var baseClient: OkHttpClient

    @Before
    fun setUp() {
        CloudflareKiller.resetSharedStateForTests()
        fakeCookieManager.clear()
        solveCount.set(0)
        server403Count.set(0)

        server = MiniHttpServer { ex -> handler(ex) }
        port = server.port

        baseClient = OkHttpClient.Builder()
            .dns(loopbackDns)
            .followRedirects(true)
            .build()
    }

    @After
    fun tearDown() {
        server.stop()
        CloudflareKiller.resetSharedStateForTests()
    }

    private fun normHost(rawHost: String): String =
        rawHost.substringBefore(":").lowercase().removePrefix("www.")

    private fun newKiller(
        solverBehavior: suspend (url: String, checkSolved: (Request) -> Boolean) -> Unit,
    ): CloudflareKiller {
        return CloudflareKiller(
            clientProvider = { baseClient },
            cookieGetter = { url ->
                val h = try { normHost(URI(url).host ?: "") } catch (_: Exception) { "" }
                fakeCookieManager[h]
            },
            cookieFlusher = {},
            hostCookieExpirer = { host ->
                fakeCookieManager.remove(normHost(host))
            },
            userAgentProvider = { "TestWebViewUA/1.0" },
            syncUserAgentProvider = { "TestWebViewUA/1.0" },
            webViewSolver = { url, checkSolved ->
                solveCount.incrementAndGet()
                solverBehavior(url, checkSolved)
            }
        )
    }

    private fun clientWithKiller(killer: CloudflareKiller): OkHttpClient =
        baseClient.newBuilder().addInterceptor(killer).build()

    private fun respondCf403(ex: MiniExchange, body: String = "Just a moment...") {
        server403Count.incrementAndGet()
        ex.respond(
            403,
            body,
            mapOf("Server" to "cloudflare", "cf-mitigated" to "challenge")
        )
    }

    private fun respondOk(ex: MiniExchange, body: String) {
        ex.respond(200, body)
    }

    @Test
    fun `case 1 - single domain solve and cross-instance www reuse`() {
        handler = { ex ->
            val cookie = ex.header("Cookie")
            val ua = ex.header("User-Agent")
            if (cookie.contains("cf_clearance=CAM_OK") && ua == "TestWebViewUA/1.0") {
                respondOk(ex, "HOME_OK:${ex.requestURI.path}")
            } else {
                respondCf403(ex)
            }
        }

        val solver: suspend (String, (Request) -> Boolean) -> Unit = { url, checkSolved ->
            val h = normHost(URI(url).host)
            fakeCookieManager[h] = "cf_clearance=CAM_OK; other=1"
            checkSolved(Request.Builder().url(url).build())
        }

        // Instance 1 solves on apex domain (even when caller pre-sets a desktop "User-Agent" header!)
        val client1 = clientWithKiller(newKiller(solver))
        val req1 = Request.Builder()
            .url("http://faslhds.cam:$port/home")
            .header("User-Agent", "ProviderDesktopUA/99.0")
            .build()
        client1.newCall(req1).execute().use { r1 ->
            assertEquals(200, r1.code)
            assertEquals("HOME_OK:/home", r1.body?.string())
        }
        assertEquals(1, solveCount.get())

        // Verify getCookieHeaders() also never emits duplicate User-Agent headers
        val cookieHeaders = newKiller(solver).getCookieHeaders("http://www.faslhds.cam:$port/movies")
        assertEquals(1, cookieHeaders.values("User-Agent").size)
        assertEquals("TestWebViewUA/1.0", cookieHeaders["User-Agent"])

        // Brand-new Instance 2 hits www. subdomain — must reuse without solving again!
        val client2 = clientWithKiller(newKiller(solver))
        client2.newCall(Request.Builder().url("http://www.faslhds.cam:$port/movies").build()).execute().use { r2 ->
            assertEquals(200, r2.code)
            assertEquals("HOME_OK:/movies", r2.body?.string())
        }
        assertEquals(1, solveCount.get())
    }

    @Test
    fun `case 2 - 8 parallel requests trigger only 1 single-flight CF solve`() = runBlocking {
        handler = { ex ->
            val cookie = ex.header("Cookie")
            if (cookie.contains("cf_clearance=PARALLEL_OK")) {
                respondOk(ex, "OK:${ex.requestURI.path}")
            } else {
                respondCf403(ex)
            }
        }

        val killer = newKiller { url, checkSolved ->
            delay(120) // Simulate user/Turnstile solve latency while all 8 requests wait
            fakeCookieManager[normHost(URI(url).host)] = "cf_clearance=PARALLEL_OK"
            checkSolved(Request.Builder().url(url).build())
        }
        val client = clientWithKiller(killer)

        val responses = (1..8).map { idx ->
            async(Dispatchers.IO) {
                client.newCall(Request.Builder().url("http://faslhds.cam:$port/cat$idx").build())
                    .execute().use { it.code to it.body?.string() }
            }
        }.awaitAll()

        responses.forEachIndexed { idx, (code, body) ->
            assertEquals(200, code)
            assertEquals("OK:/cat${idx + 1}", body)
        }
        assertEquals("Expected strictly 1 WebView solve across 8 parallel 403s", 1, solveCount.get())
    }

    @Test
    fun `case 3 - stale expired cf_clearance in CookieManager is evicted and re-solved once`() {
        // Pre-populate an EXPIRED token in CookieManager
        fakeCookieManager["faslhds.cam"] = "cf_clearance=EXPIRED_OLD_TOKEN"

        handler = { ex ->
            val cookie = ex.header("Cookie")
            if (cookie.contains("cf_clearance=FRESH_NEW_TOKEN")) {
                respondOk(ex, "REFRESHED_OK")
            } else {
                respondCf403(ex)
            }
        }

        var sawOldCookieStillRejected = false
        val killer = newKiller { url, checkSolved ->
            // Simulate first subresource firing BEFORE new cookie arrives
            val premature = checkSolved(Request.Builder().url(url).build())
            sawOldCookieStillRejected = !premature
            // Now Cloudflare issues the genuinely new token
            fakeCookieManager[normHost(URI(url).host)] = "cf_clearance=FRESH_NEW_TOKEN"
            val solved = checkSolved(Request.Builder().url(url).build())
            assertTrue(solved)
        }

        val client = clientWithKiller(killer)
        client.newCall(Request.Builder().url("http://faslhds.cam:$port/watch").build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("REFRESHED_OK", resp.body?.string())
        }
        assertTrue("Solver must not exit prematurely before fresh token arrives", sawOldCookieStillRejected)
        assertEquals(1, solveCount.get())
    }

    @Test
    fun `case 4 - HTTP 302 cross-domain redirect (faslhds_cam to fasel-hds_care) isolates cookies per hop`() {
        val leakedWrongCookie = AtomicInteger(0)

        // Pre-seed valid cookie for main domain faslhds.cam
        fakeCookieManager["faslhds.cam"] = "cf_clearance=CAM_TOKEN"

        handler = { ex ->
            val reqHost = normHost(ex.header("Host"))
            val cookie = ex.header("Cookie")
            val path = ex.requestURI.path

            when (reqHost) {
                "faslhds.cam" -> {
                    if (path == "/home") {
                        if (cookie.contains("cf_clearance=CAM_TOKEN")) respondOk(ex, "CAM_HOME_OK")
                        else respondCf403(ex)
                    } else {
                        // Redirect episodes to mirror domain fasel-hds.care!
                        ex.respond(302, "", mapOf("Location" to "http://fasel-hds.care:$port$path"))
                    }
                }
                "fasel-hds.care" -> {
                    // MUST NEVER receive faslhds.cam's CAM_TOKEN!
                    if (cookie.contains("CAM_TOKEN")) {
                        leakedWrongCookie.incrementAndGet()
                        respondCf403(ex, "Leaked cross-domain cookie!")
                    } else if (cookie.contains("cf_clearance=CARE_TOKEN")) {
                        respondOk(ex, "CARE_EP_OK:$path")
                    } else {
                        respondCf403(ex)
                    }
                }
                else -> respondCf403(ex)
            }
        }

        val killer = newKiller { url, checkSolved ->
            val h = normHost(URI(url).host)
            fakeCookieManager[h] = if (h == "fasel-hds.care") "cf_clearance=CARE_TOKEN" else "cf_clearance=CAM_TOKEN"
            checkSolved(Request.Builder().url(url).build())
        }
        val client = clientWithKiller(killer)

        // 1. Main domain /home works with CAM_TOKEN (0 solves)
        client.newCall(Request.Builder().url("http://faslhds.cam:$port/home").build()).execute().use { r ->
            assertEquals(200, r.code)
            assertEquals("CAM_HOME_OK", r.body?.string())
        }
        assertEquals(0, solveCount.get())

        // 2. Episode 1 on faslhds.cam 302-redirects to fasel-hds.care -> solves CARE_TOKEN once, zero CAM_TOKEN leak!
        client.newCall(Request.Builder().url("http://faslhds.cam:$port/episodes/ep1").build()).execute().use { r ->
            assertEquals(200, r.code)
            assertEquals("CARE_EP_OK:/episodes/ep1", r.body?.string())
        }
        assertEquals(1, solveCount.get())
        assertEquals("CAM_TOKEN must never leak across 302 redirect to fasel-hds.care", 0, leakedWrongCookie.get())

        val count403AfterEp1 = server403Count.get()

        // 3. Episode 2 on faslhds.cam 302-redirects to fasel-hds.care -> succeeds on FIRST hop with ZERO new 403s!
        client.newCall(Request.Builder().url("http://faslhds.cam:$port/episodes/ep2").build()).execute().use { r ->
            assertEquals(200, r.code)
            assertEquals("CARE_EP_OK:/episodes/ep2", r.body?.string())
        }
        assertEquals("Episode 2 should attach CARE_TOKEN on redirect hop with 0 extra 403s", count403AfterEp1, server403Count.get())
        assertEquals(1, solveCount.get())

        // 4. Main domain /home STILL works with its untouched CAM_TOKEN!
        client.newCall(Request.Builder().url("http://faslhds.cam:$port/home").build()).execute().use { r ->
            assertEquals(200, r.code)
            assertEquals("CAM_HOME_OK", r.body?.string())
        }
        assertEquals(1, solveCount.get())
    }

    @Test
    fun `case 5 - mixed-domain episodes (main faslhds_cam + direct fasel-hds_care episode URLs) coexist cleanly`() {
        handler = { ex ->
            val reqHost = normHost(ex.header("Host"))
            val cookie = ex.header("Cookie")
            when (reqHost) {
                "faslhds.cam" -> {
                    if (cookie.contains("cf_clearance=CAM_V1") && !cookie.contains("CARE_V1")) {
                        respondOk(ex, "CAM:${ex.requestURI.path}")
                    } else respondCf403(ex)
                }
                "fasel-hds.care" -> {
                    if (cookie.contains("cf_clearance=CARE_V1") && !cookie.contains("CAM_V1")) {
                        respondOk(ex, "CARE:${ex.requestURI.path}")
                    } else respondCf403(ex)
                }
                else -> respondCf403(ex)
            }
        }

        val killer = newKiller { url, checkSolved ->
            val h = normHost(URI(url).host)
            fakeCookieManager[h] = if (h == "faslhds.cam") "cf_clearance=CAM_V1" else "cf_clearance=CARE_V1"
            checkSolved(Request.Builder().url(url).build())
        }
        val client = clientWithKiller(killer)

        val urls = listOf(
            "http://faslhds.cam:$port/series/1" to "CAM:/series/1",
            "http://fasel-hds.care:$port/episodes/s1e1" to "CARE:/episodes/s1e1",
            "http://www.faslhds.cam:$port/series/2" to "CAM:/series/2",
            "http://www.fasel-hds.care:$port/episodes/s1e2" to "CARE:/episodes/s1e2",
        )
        for ((u, expected) in urls) {
            client.newCall(Request.Builder().url(u).build()).execute().use { r ->
                assertEquals(200, r.code)
                assertEquals(expected, r.body?.string())
            }
        }
        // Exactly 1 solve for faslhds.cam + 1 solve for fasel-hds.care = 2 total
        assertEquals(2, solveCount.get())
    }

    @Test
    fun `case 6 - in-WebView JS redirect firing callback on favicon subresource preserves original movie path`() {
        handler = { ex ->
            val reqHost = normHost(ex.header("Host"))
            val cookie = ex.header("Cookie")
            val fullPath = ex.requestURI.rawPath + (ex.requestURI.rawQuery?.let { "?$it" } ?: "")

            if (reqHost == "faslhds.cam") {
                // Old domain returns 403 CF page (JS redirect happens only inside WebView, no HTTP 302)
                respondCf403(ex)
            } else if (reqHost == "fasel-hds.care" && cookie.contains("cf_clearance=CARE_JS_OK")) {
                if (fullPath.contains("favicon.ico")) {
                    respondOk(ex, "WRONG_FAVICON_BINARY")
                } else {
                    respondOk(ex, "MOVIE_HTML:$fullPath")
                }
            } else {
                respondCf403(ex)
            }
        }

        val killer = newKiller { _, checkSolved ->
            // Simulate WebView JS-redirecting from faslhds.cam to fasel-hds.care, solving CF,
            // and firing requestCallBack on /favicon.ico!
            fakeCookieManager["fasel-hds.care"] = "cf_clearance=CARE_JS_OK"
            val subresourceReq = Request.Builder()
                .url("http://fasel-hds.care:$port/favicon.ico")
                .build()
            assertTrue(checkSolved(subresourceReq))
        }
        val client = clientWithKiller(killer)

        client.newCall(Request.Builder().url("http://faslhds.cam:$port/movies/foreigner-2017?server=1").build())
            .execute().use { r ->
                assertEquals(200, r.code)
                val body = r.body?.string().orEmpty()
                assertFalse("Must NOT clobber movie URL with /favicon.ico!", body.contains("WRONG_FAVICON"))
                assertEquals("MOVIE_HTML:/movies/foreigner-2017?server=1", body)
            }
    }

    @Test
    fun `case 7 and 8 - Http429RetryInterceptor staggers concurrent GET retries and never retries POST`() = runBlocking {
        val pathAttempts = ConcurrentHashMap<String, AtomicInteger>()
        val acceptLock = Any()
        var lastRetryAcceptedAt = 0L
        val postCalls = AtomicInteger(0)

        handler = { ex ->
            if (ex.requestMethod.equals("POST", ignoreCase = true)) {
                postCalls.incrementAndGet()
                ex.respond(429, "RATE_LIMITED_POST", mapOf("Retry-After" to "1"))
            } else {
                val path = ex.requestURI.path
                val attempt = pathAttempts.getOrPut(path) { AtomicInteger(0) }.incrementAndGet()
                if (attempt == 1) {
                    // First wave of 4 parallel GETs all get 429
                    ex.respond(429, "BURST_429", mapOf("Retry-After" to "1"))
                } else {
                    // Retries succeed ONLY if staggered >= 90ms apart (proving no simultaneous retry storm)
                    synchronized(acceptLock) {
                        val now = System.currentTimeMillis()
                        val gap = now - lastRetryAcceptedAt
                        if (lastRetryAcceptedAt > 0L && gap < 90L) {
                            ex.respond(429, "REBURST_429_GAP_$gap")
                        } else {
                            lastRetryAcceptedAt = now
                            respondOk(ex, "STAGGERED_OK:$path")
                        }
                    }
                }
            }
        }

        val retryClient = baseClient.newBuilder()
            .addInterceptor(Http429RetryInterceptor(minWaitMs = 300L, maxWaitMs = 1_200L, staggerStepMs = 180L))
            .build()

        val getResults = (1..4).map { idx ->
            async(Dispatchers.IO) {
                retryClient.newCall(Request.Builder().url("http://faslhds.cam:$port/item$idx").get().build())
                    .execute().use { it.code to it.body?.string() }
            }
        }.awaitAll()

        getResults.forEachIndexed { i, (code, body) ->
            assertEquals("GET retry #${i + 1} failed with body=$body", 200, code)
            assertEquals("STAGGERED_OK:/item${i + 1}", body)
        }

        // Case 8: POST receiving 429 must NOT be retried!
        val postReq = Request.Builder()
            .url("http://faslhds.cam:$port/submit")
            .post("a=1".toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()
        retryClient.newCall(postReq).execute().use { r ->
            assertEquals(429, r.code)
        }
        assertEquals("POST must execute strictly once (never auto-retried on 429)", 1, postCalls.get())
    }
}
