package com.lagradost.cloudstream3.cast.relay

import android.content.Context
import com.lagradost.api.Log
import com.lagradost.cloudstream3.cast.NetworkUtils
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Local HTTP server that routes video streams through the phone.
 *
 * The phone fetches the source stream with full headers (Referer, cookies, etc.)
 * and re-serves it as a plain HTTP URL that any device can play.
 *
 * Flow:
 * ```
 * Old TV / Projector  <── plain HTTP ──  Phone (this server)  ──> Source CDN (with auth headers)
 * ```
 *
 * Supports:
 * - Direct video proxy (MP4/WebM) with Range request forwarding for seeking
 * - DASH manifest rewriting (segment URLs → relay URLs)
 * - HLS playlist rewriting (.ts segment URLs → relay URLs)
 *
 * Uses raw [ServerSocket] since `com.sun.net.httpserver` is not available on Android.
 *
 * Lifecycle is managed by [CastSessionManager] — starts when a relay-needing
 * session connects, stops when it disconnects.
 */
class StreamRelayServer {

    companion object {
        private const val TAG = "StreamRelayServer"
        private const val DEFAULT_PORT = 48721
        private const val BUFFER_SIZE = 64 * 1024 // 64 KB chunks
        /** Standard DLNA seekability flags: time-seek (1) + byte-range seek (1) enabled, streaming mode. */
        const val DLNA_CONTENT_FEATURES =
            "DLNA.ORG_OP=11;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
    }

    private var serverSocket: ServerSocket? = null
    private val activeStreams = ConcurrentHashMap<String, RelayStream>()
    private var executor = Executors.newCachedThreadPool()
    @Volatile private var running = false

    /** The port the server is running on. */
    var port: Int = DEFAULT_PORT
        private set

    /** Whether the server is currently accepting connections. */
    val isRunning: Boolean get() = running

    // ── Lifecycle ────────────────────────────────────────────────────

    /**
     * Start the relay server. Idempotent — calling twice is safe.
     */
    fun start(context: Context? = null) {
        if (running) return

        // Recreate executor if it was previously shut down
        if (executor.isShutdown) {
            executor = Executors.newCachedThreadPool()
        }

        // Resolve and cache WiFi IP before starting
        NetworkUtils.invalidateCache()
        NetworkUtils.getWifiIpAddress(context)

        try {
            val ss = ServerSocket(port)
            serverSocket = ss
            running = true
            port = ss.localPort
            executor.submit { acceptLoop(ss) }
            Log.d(TAG, "Relay server started on port $port")
        } catch (e: Exception) {
            // Port conflict — try an ephemeral port
            Log.w(TAG, "Port $port in use, trying ephemeral port: ${e.message}")
            try {
                val ss = ServerSocket(0)
                serverSocket = ss
                running = true
                port = ss.localPort
                executor.submit { acceptLoop(ss) }
                Log.d(TAG, "Relay server started on fallback port $port")
            } catch (e2: Exception) {
                Log.e(TAG, "Failed to start relay server: ${e2.message}")
            }
        }
    }

    /**
     * Stop the server and clean up all active streams.
     */
    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        activeStreams.clear()
        NetworkUtils.invalidateCache()
        executor.shutdownNow()
        Log.d(TAG, "Relay server stopped")
    }

    // ── Accept Loop ──────────────────────────────────────────────────

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            try {
                val client = ss.accept()
                executor.submit { handleClient(client) }
            } catch (e: Exception) {
                if (running) {
                    Log.w(TAG, "Accept error: ${e.message}")
                }
            }
        }
    }

    // ── Stream Registration ──────────────────────────────────────────

    /**
     * Register a stream for relaying.
     *
     * @param link    The source [ExtractorLink].
     * @param headers Full header map (built by [CastHeaderManager]).
     * @return A [RelayUrl] with a clean URL the cast device can fetch.
     */
    fun registerStream(
        link: ExtractorLink,
        headers: Map<String, String>
    ): RelayUrl {
        val streamId = UUID.randomUUID().toString().take(12)
        val relay = RelayStream(
            originalUrl = link.url,
            headers = headers,
            mimeType = link.type.getMimeType(),
            type = link.type
        )
        activeStreams[streamId] = relay

        val localIp = getLocalIpAddress()
        val extension = when (link.type) {
            ExtractorLinkType.DASH -> ".mpd"
            ExtractorLinkType.M3U8 -> ".m3u8"
            else -> ".mp4"
        }

        val url = "http://$localIp:$port/relay/$streamId$extension"
        Log.d(TAG, "Registered stream $streamId → ${link.url.take(80)}...")

        return RelayUrl(
            url = url,
            mimeType = relay.effectiveMimeType,
            streamId = streamId
        )
    }

    /**
     * Returns the known/computed duration in milliseconds for a registered stream (if available).
     * For HLS VOD playlists, sums `#EXTINF` durations on first call and caches the result so
     * both DIDL-Lite `<res duration="...">` and Samsung's `MediaInfo.sec: SEC_Duration=...;`
     * header report the exact movie duration.
     */
    fun getStreamDurationMs(streamId: String): Long {
        val relay = activeStreams[streamId] ?: return -1L
        if (relay.durationMs > 0L) return relay.durationMs
        if (relay.type != ExtractorLinkType.M3U8) return -1L
        return try {
            val conn = openConnection(relay.originalUrl, relay.headers)
            conn.connect()
            val playlist = conn.inputStream.bufferedReader().readText()
            val mediaPlaylist = if (playlist.contains("#EXT-X-STREAM-INF")) {
                val variantUrl = pickBestVariant(playlist, relay.originalUrl) ?: return -1L
                val vConn = openConnection(variantUrl, relay.headers)
                vConn.connect()
                vConn.inputStream.bufferedReader().readText()
            } else {
                playlist
            }
            val ms = computeHlsDurationMs(mediaPlaylist)
            if (ms > 0L) relay.durationMs = ms
            ms
        } catch (_: Exception) {
            -1L
        }
    }

    private fun computeHlsDurationMs(mediaPlaylist: String): Long {
        var totalSeconds = 0.0
        val extinf = Regex("""#EXTINF:\s*([0-9]+(?:\.[0-9]+)?)""")
        for (m in extinf.findAll(mediaPlaylist)) {
            totalSeconds += m.groupValues[1].toDoubleOrNull() ?: 0.0
        }
        return if (totalSeconds > 0.0) (totalSeconds * 1000.0).toLong() else -1L
    }

    /**
     * Remove a stream registration.
     */
    fun unregisterStream(streamId: String) {
        activeStreams.remove(streamId)
        Log.d(TAG, "Unregistered stream $streamId")
    }

    // ── HTTP Request Handling ────────────────────────────────────────

    /**
     * Handle an incoming HTTP client connection.
     * Uses raw InputStream to avoid BufferedReader consuming bytes past headers.
     */
    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 30_000
            val input = client.getInputStream()
            val output = client.getOutputStream()

            // Read the request line
            val requestLine = readHttpLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return

            val method = parts[0]
            val path = parts[1]
            Log.d(TAG, "INCOMING REQUEST: $method $path")

            // Read headers
            val requestHeaders = mutableMapOf<String, String>()
            while (true) {
                val headerLine = readHttpLine(input) ?: break
                if (headerLine.isBlank()) break
                val colonIdx = headerLine.indexOf(':')
                if (colonIdx > 0) {
                    val key = headerLine.substring(0, colonIdx).trim()
                    val value = headerLine.substring(colonIdx + 1).trim()
                    requestHeaders[key] = value
                    Log.d(TAG, "HEADER: $key: $value")
                }
            }

            // Handle CORS preflight
            if (method.equals("OPTIONS", ignoreCase = true)) {
                val corsHeaders = mapOf(
                    "Access-Control-Allow-Origin" to "*",
                    "Access-Control-Allow-Methods" to "GET, HEAD, OPTIONS",
                    "Access-Control-Allow-Headers" to "Origin, Accept, X-Requested-With, Content-Type, Access-Control-Request-Method, Access-Control-Request-Headers, Range",
                    "Access-Control-Max-Age" to "86400"
                )
                sendHttpResponse(output, 204, "", corsHeaders, null)
                return
            }

            val isHead = method.equals("HEAD", ignoreCase = true)

            // Route
            when {
                path.startsWith("/relay/") -> handleRelayRequest(path, requestHeaders, output, isHead)
                path.startsWith("/segment/") -> handleSegmentRequest(path, requestHeaders, output, isHead)
                path.startsWith("/variant/") -> handleVariantRequest(path, requestHeaders, output, isHead)
                else -> sendHttpResponse(output, 404, "Not Found", emptyMap(), null)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error handling client: ${e.message}")
        } finally {
            try { client.close() } catch (_: Exception) {}
        }
    }

    /**
     * Read a single HTTP line (terminated by \r\n) from raw InputStream.
     * Avoids BufferedReader which can read ahead and consume body bytes.
     */
    private fun readHttpLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\r'.code) {
                input.read() // consume \n
                return sb.toString()
            }
            if (b == '\n'.code) return sb.toString()
            sb.append(b.toChar())
        }
    }

    private fun handleRelayRequest(
        path: String,
        requestHeaders: Map<String, String>,
        output: OutputStream,
        isHead: Boolean = false
    ) {
        // Path: /relay/{streamId}.ext or /relay/{streamId}.m3u8?startSec=120
        val cleanPath = path.substringBefore("?")
        val query = if (path.contains("?")) path.substringAfter("?") else ""
        val streamId = cleanPath.substringAfter("/relay/").substringBefore(".")
        val startSecFromQuery = Regex("""(?:^|&)startSec=([0-9]+(?:\.[0-9]+)?)""")
            .find(query)?.groupValues?.get(1)?.toDoubleOrNull()
        val timeSeekHeader = requestHeaders["TimeSeekRange.dlna.org"]
            ?: requestHeaders["timeseekrange.dlna.org"]
        val startSecFromHeader = timeSeekHeader?.let {
            Regex("""npt=([0-9]+(?:\.[0-9]+)?)""", RegexOption.IGNORE_CASE)
                .find(it)?.groupValues?.get(1)?.toDoubleOrNull()
        }
        val startSec = startSecFromQuery ?: startSecFromHeader ?: 0.0

        val relay = activeStreams[streamId]
        if (relay == null) {
            sendHttpResponse(output, 404, "Not Found", emptyMap(), null)
            return
        }

        try {
            when {
                relay.type == ExtractorLinkType.VIDEO ->
                    proxyDirect(output, relay, requestHeaders, isHead)
                relay.type == ExtractorLinkType.DASH ->
                    proxyDashManifest(output, relay, isHead)
                relay.type == ExtractorLinkType.M3U8 ->
                    proxyHlsPlaylist(output, relay, requestHeaders, isHead, startSec)
                else ->
                    proxyDirect(output, relay, requestHeaders, isHead)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error handling relay request: ${e.message}")
            try {
                sendHttpResponse(output, 500, "Internal Server Error", emptyMap(), null)
            } catch (_: Exception) {}
        }
    }

    /**
     * Handle requests for individual DASH/HLS segments.
     * Path: /segment/{streamId}?url={encoded_segment_url}
     */
    private fun handleSegmentRequest(
        path: String,
        requestHeaders: Map<String, String>,
        output: OutputStream,
        isHead: Boolean = false
    ) {
        try {
            val streamId = path.substringAfter("/segment/").substringBefore("?")
            val query = if (path.contains("?")) path.substringAfter("?") else ""
            val segmentUrl = query.substringAfter("url=").let {
                URLDecoder.decode(it, "UTF-8")
            }

            val relay = activeStreams[streamId]
            if (relay == null || segmentUrl.isBlank()) {
                sendHttpResponse(output, 404, "Not Found", emptyMap(), null)
                return
            }

            // Proxy the segment with the same headers as the main stream
            proxyUrl(output, segmentUrl, relay.headers, requestHeaders, isHead)
        } catch (e: Exception) {
            Log.e(TAG, "Error handling segment request: ${e.message}")
            try {
                sendHttpResponse(output, 500, "Internal Server Error", emptyMap(), null)
            } catch (_: Exception) {}
        }
    }

    /**
     * Handle requests for HLS variant (sub) playlists from a master playlist.
     * Path: /variant/{streamId}?url={encoded_variant_playlist_url}
     *
     * Fetches the variant playlist, rewrites its segment URLs through the relay,
     * and serves the rewritten playlist to the device.
     */
    private fun handleVariantRequest(
        path: String,
        @Suppress("UNUSED_PARAMETER") requestHeaders: Map<String, String>,
        output: OutputStream,
        isHead: Boolean = false
    ) {
        try {
            val streamId = path.substringAfter("/variant/").substringBefore("?")
            val query = if (path.contains("?")) path.substringAfter("?") else ""
            val variantUrl = query.substringAfter("url=").let {
                URLDecoder.decode(it, "UTF-8")
            }

            val relay = activeStreams[streamId]
            if (relay == null || variantUrl.isBlank()) {
                sendHttpResponse(output, 404, "Not Found", emptyMap(), null)
                return
            }

            // Fetch the variant playlist with auth headers
            val conn = openConnection(variantUrl, relay.headers)
            conn.connect()
            val playlist = conn.inputStream.bufferedReader().readText()

            // Create a temporary relay with the variant URL as base for resolving relative segments
            val variantRelay = relay.copy(originalUrl = variantUrl)

            // Rewrite as a media playlist (segments only, not nested variants)
            val rewritten = rewriteHlsMediaPlaylist(playlist, variantRelay, streamId)
            val durMs = computeHlsDurationMs(playlist)
            if (durMs > 0L) relay.durationMs = durMs

            val bytes = rewritten.toByteArray()
            val responseHeaders = mutableMapOf(
                "Content-Type" to "application/vnd.apple.mpegurl",
                "Access-Control-Allow-Origin" to "*",
                "Accept-Ranges" to "bytes",
                "transferMode.dlna.org" to "Streaming",
                "contentFeatures.dlna.org" to DLNA_CONTENT_FEATURES,
                "Content-Length" to bytes.size.toString()
            )
            if (relay.durationMs > 0L) {
                responseHeaders["MediaInfo.sec"] = "SEC_Duration=${relay.durationMs};"
            }
            sendHttpResponseHeaders(output, 200, responseHeaders)
            if (!isHead) {
                output.write(bytes)
            }
            output.flush()
        } catch (e: Exception) {
            Log.e(TAG, "Error handling variant request: ${e.message}")
            try {
                sendHttpResponse(output, 500, "Internal Server Error", emptyMap(), null)
            } catch (_: Exception) {}
        }
    }

    // ── Proxy Strategies ─────────────────────────────────────────────

    /**
     * Direct proxy: fetch from source with headers, pipe bytes to client.
     * Supports HTTP Range requests and proper HEAD responses with DLNA seek headers
     * (`Accept-Ranges`, `transferMode.dlna.org`, `contentFeatures.dlna.org`) for Samsung Smart TVs.
     */
    private fun proxyDirect(
        output: OutputStream,
        relay: RelayStream,
        requestHeaders: Map<String, String>,
        isHead: Boolean = false
    ) {
        if (isHead) {
            proxyDirectHead(output, relay)
            return
        }

        val conn = openConnection(relay.originalUrl, relay.headers)

        // Forward Range header from the client (for seeking)
        val rangeHeader = requestHeaders["Range"] ?: requestHeaders["range"]
        if (rangeHeader != null) {
            conn.setRequestProperty("Range", rangeHeader)
        }

        conn.connect()

        val responseCode = conn.responseCode
        val contentType = conn.contentType ?: relay.mimeType
        val contentLength = conn.contentLengthLong

        val responseHeaders = mutableMapOf<String, String>()
        responseHeaders["Content-Type"] = contentType
        conn.getHeaderField("Content-Range")?.let { responseHeaders["Content-Range"] = it }
        val acceptRanges = conn.getHeaderField("Accept-Ranges")
        responseHeaders["Accept-Ranges"] = acceptRanges ?: "bytes"
        responseHeaders["transferMode.dlna.org"] = "Streaming"
        responseHeaders["contentFeatures.dlna.org"] = DLNA_CONTENT_FEATURES
        responseHeaders["Access-Control-Allow-Origin"] = "*"
        if (contentLength >= 0) {
            responseHeaders["Content-Length"] = contentLength.toString()
        }

        sendHttpResponseHeaders(output, responseCode, responseHeaders)

        // Stream the data
        conn.inputStream.use { input ->
            input.copyTo(output, BUFFER_SIZE)
        }
        output.flush()
    }

    /**
     * Responds cleanly to DLNA `HEAD` probes (Samsung TVs always send `HEAD` before playback
     * to check `Content-Length`, `Accept-Ranges`, and `contentFeatures.dlna.org`).
     * Falls back to a `Range: bytes=0-0` GET if upstream rejects HEAD (405/403).
     */
    private fun proxyDirectHead(output: OutputStream, relay: RelayStream) {
        var contentType = relay.mimeType
        var contentLength = -1L
        var acceptRanges = "bytes"

        var conn: HttpURLConnection? = null
        try {
            conn = openConnection(relay.originalUrl, relay.headers).apply {
                requestMethod = "HEAD"
            }
            conn.connect()
            if (conn.responseCode in 200..299) {
                conn.contentType?.let { contentType = it }
                contentLength = conn.contentLengthLong
                conn.getHeaderField("Accept-Ranges")?.let { acceptRanges = it }
            }
        } catch (_: Exception) {
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }

        // Fallback if upstream rejected HEAD or omitted Content-Length: probe total size via bytes=0-0
        if (contentLength < 0L) {
            var rangeConn: HttpURLConnection? = null
            try {
                rangeConn = openConnection(relay.originalUrl, relay.headers).apply {
                    setRequestProperty("Range", "bytes=0-0")
                }
                rangeConn.connect()
                rangeConn.contentType?.let { contentType = it }
                val contentRange = rangeConn.getHeaderField("Content-Range")
                val totalFromRange = contentRange?.substringAfter("/", "")?.trim()?.toLongOrNull()
                if (totalFromRange != null && totalFromRange > 0L) {
                    contentLength = totalFromRange
                } else if (rangeConn.responseCode == 200 && rangeConn.contentLengthLong > 0L) {
                    contentLength = rangeConn.contentLengthLong
                }
                rangeConn.getHeaderField("Accept-Ranges")?.let { acceptRanges = it }
            } catch (_: Exception) {
            } finally {
                try { rangeConn?.disconnect() } catch (_: Exception) {}
            }
        }

        val responseHeaders = mutableMapOf(
            "Content-Type" to contentType,
            "Accept-Ranges" to acceptRanges,
            "transferMode.dlna.org" to "Streaming",
            "contentFeatures.dlna.org" to DLNA_CONTENT_FEATURES,
            "Access-Control-Allow-Origin" to "*"
        )
        if (contentLength >= 0L) {
            responseHeaders["Content-Length"] = contentLength.toString()
        }
        sendHttpResponseHeaders(output, 200, responseHeaders)
        output.flush()
    }

    /**
     * DASH manifest proxy: fetch MPD, rewrite segment BaseURLs to relay URLs.
     */
    private fun proxyDashManifest(output: OutputStream, relay: RelayStream, isHead: Boolean = false) {
        val conn = openConnection(relay.originalUrl, relay.headers)
        conn.connect()

        val mpd = conn.inputStream.bufferedReader().readText()
        val rewritten = rewriteDashManifest(mpd, relay)

        val bytes = rewritten.toByteArray()
        val responseHeaders = mutableMapOf(
            "Content-Type" to "application/dash+xml",
            "Access-Control-Allow-Origin" to "*",
            "Accept-Ranges" to "bytes",
            "transferMode.dlna.org" to "Streaming",
            "contentFeatures.dlna.org" to DLNA_CONTENT_FEATURES,
            "Content-Length" to bytes.size.toString()
        )
        sendHttpResponseHeaders(output, 200, responseHeaders)
        if (!isHead) {
            output.write(bytes)
        }
        output.flush()
    }

    /**
     * HLS playlist proxy: fetch m3u8, rewrite .ts segment URLs to relay URLs.
     * Supports Samsung DLNA `TimeSeekRange.dlna.org`, `MediaInfo.sec`, `206 Partial Content`
     * on `Range:` probes, and optional [startSec] slicing for relay-assisted seeking.
     */
    private fun proxyHlsPlaylist(
        output: OutputStream,
        relay: RelayStream,
        requestHeaders: Map<String, String>,
        isHead: Boolean = false,
        startSec: Double = 0.0
    ) {
        val conn = openConnection(relay.originalUrl, relay.headers)
        conn.connect()

        val rawPlaylist = conn.inputStream.bufferedReader().readText()
        val effectivePlaylist = if (startSec > 0.5 && !rawPlaylist.contains("#EXT-X-STREAM-INF")) {
            sliceHlsMediaPlaylistFrom(rawPlaylist, startSec)
        } else {
            rawPlaylist
        }
        val rewritten = rewriteHlsPlaylist(effectivePlaylist, relay)
        if (relay.durationMs <= 0L && !rawPlaylist.contains("#EXT-X-STREAM-INF")) {
            val durMs = computeHlsDurationMs(rawPlaylist)
            if (durMs > 0L) relay.durationMs = durMs
        }

        val bytes = rewritten.toByteArray()
        val totalLen = bytes.size
        val rangeHeader = requestHeaders["Range"] ?: requestHeaders["range"]
        val hasTimeSeek = requestHeaders.keys.any { it.equals("TimeSeekRange.dlna.org", ignoreCase = true) }

        var statusCode = 200
        var sliceStart = 0
        var sliceEnd = (totalLen - 1).coerceAtLeast(0)

        if (!isHead && rangeHeader != null && rangeHeader.startsWith("bytes=", ignoreCase = true) && totalLen > 0) {
            val rangeSpec = rangeHeader.substringAfter("bytes=").substringBefore(",").trim()
            val parts = rangeSpec.split("-")
            val parsedStart = parts.getOrNull(0)?.toIntOrNull() ?: 0
            val parsedEnd = parts.getOrNull(1)?.takeIf { it.isNotBlank() }?.toIntOrNull() ?: (totalLen - 1)
            if (parsedStart in 0 until totalLen && parsedEnd >= parsedStart) {
                sliceStart = parsedStart
                sliceEnd = parsedEnd.coerceAtMost(totalLen - 1)
                statusCode = 206
            }
        }

        val responseLen = if (totalLen == 0) 0 else (sliceEnd - sliceStart + 1)
        val responseHeaders = mutableMapOf(
            "Content-Type" to "application/vnd.apple.mpegurl",
            "Access-Control-Allow-Origin" to "*",
            "Accept-Ranges" to "bytes",
            "transferMode.dlna.org" to "Streaming",
            "contentFeatures.dlna.org" to DLNA_CONTENT_FEATURES,
            "Content-Length" to (if (isHead) totalLen else responseLen).toString()
        )
        if (statusCode == 206) {
            responseHeaders["Content-Range"] = "bytes $sliceStart-$sliceEnd/$totalLen"
        }
        if (relay.durationMs > 0L) {
            val durSecStr = String.format(java.util.Locale.US, "%.3f", relay.durationMs / 1000.0)
            val startSecStr = String.format(java.util.Locale.US, "%.3f", startSec.coerceAtLeast(0.0))
            responseHeaders["MediaInfo.sec"] = "SEC_Duration=${relay.durationMs};"
            if (hasTimeSeek || isHead) {
                responseHeaders["TimeSeekRange.dlna.org"] = "npt=$startSecStr-$durSecStr/$durSecStr"
            }
        }
        sendHttpResponseHeaders(output, statusCode, responseHeaders)
        if (!isHead && responseLen > 0) {
            output.write(bytes, sliceStart, responseLen)
        }
        output.flush()
    }

    /**
     * Slices an HLS VOD media playlist to start at [startSec] seconds by skipping earlier
     * `#EXTINF` segments while preserving all header tags (`#EXTM3U`, `#EXT-X-VERSION`,
     * `#EXT-X-TARGETDURATION`, `#EXT-X-KEY`, `#EXT-X-MAP`, `#EXT-X-PLAYLIST-TYPE`) and `#EXT-X-ENDLIST`.
     */
    private fun sliceHlsMediaPlaylistFrom(playlist: String, startSec: Double): String {
        val lines = playlist.lines()
        val header = mutableListOf<String>()
        val keptSegments = mutableListOf<String>()
        var elapsed = 0.0
        var skipping = true
        var i = 0
        var passedFirstExtinf = false

        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("#EXTINF:")) {
                passedFirstExtinf = true
                val segDur = Regex("""#EXTINF:\s*([0-9]+(?:\.[0-9]+)?)""")
                    .find(line)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
                val urlLine = lines.getOrNull(i + 1)
                if (skipping && elapsed + segDur < startSec) {
                    elapsed += segDur
                    i += if (urlLine != null && !urlLine.startsWith("#")) 2 else 1
                    continue
                }
                skipping = false
                keptSegments.add(line)
                if (urlLine != null && !urlLine.startsWith("#")) {
                    keptSegments.add(urlLine)
                    i += 2
                } else {
                    i += 1
                }
            } else if (!passedFirstExtinf) {
                header.add(line)
                i++
            } else {
                if (!skipping || line.startsWith("#EXT-X-ENDLIST") || line.startsWith("#EXT-X-KEY")) {
                    keptSegments.add(line)
                }
                i++
            }
        }
        if (keptSegments.none { it.startsWith("#EXTINF:") }) {
            return playlist
        }
        return (header + keptSegments).joinToString("\n")
    }

    /**
     * HLS-to-Direct-Stream proxy for DLNA devices.
     *
     * Fetches the M3U8 playlist, resolves segment URLs, and pipes each
     * segment's bytes sequentially as a continuous MPEG-TS stream.
     * The TV sees a single long-running HTTP response with Content-Type: video/mp2t.
     *
     * Supports:
     * - Master playlists (picks highest bandwidth variant)
     * - Media playlists (iterates all segments)
     * - Live streams (re-polls playlist for new segments)
     */
    private fun proxyHlsAsDirectStream(output: OutputStream, relay: RelayStream) {
        Log.d(TAG, "HLS direct stream: fetching playlist ${relay.originalUrl.take(80)}")

        val conn = openConnection(relay.originalUrl, relay.headers)
        conn.connect()
        val playlist = conn.inputStream.bufferedReader().readText()

        // Resolve the media playlist URL
        val mediaPlaylistUrl: String
        // Only #EXT-X-STREAM-INF definitively indicates a master playlist.
        // #EXT-X-MEDIA can appear in both master and media playlists (alternate renditions).
        val isMaster = playlist.contains("#EXT-X-STREAM-INF")

        if (isMaster) {
            // Pick the highest bandwidth variant
            mediaPlaylistUrl = pickBestVariant(playlist, relay.originalUrl)
                ?: relay.originalUrl // fallback
            Log.d(TAG, "HLS direct stream: master playlist, picked variant: ${mediaPlaylistUrl.take(80)}")
        } else {
            mediaPlaylistUrl = relay.originalUrl
        }

        // Send response headers — chunked transfer since we don't know total length
        val responseHeaders = mutableMapOf(
            "Content-Type" to "video/mp2t",
            "Access-Control-Allow-Origin" to "*",
            "Transfer-Encoding" to "chunked",
            "Connection" to "keep-alive"
        )
        sendHttpResponseHeaders(output, 200, responseHeaders)

        // Track already-served segments for live streams
        val servedSegments = mutableSetOf<String>()
        var currentPlaylistUrl = mediaPlaylistUrl
        var consecutiveEmptyPolls = 0
        val maxEmptyPolls = 10 // Give up after 10 polls with no new segments

        while (running) {
            try {
                val mediaConn = openConnection(currentPlaylistUrl, relay.headers)
                mediaConn.connect()
                val mediaPlaylist = mediaConn.inputStream.bufferedReader().readText()

                val isLive = !mediaPlaylist.contains("#EXT-X-ENDLIST")
                val segments = parseHlsSegmentUrls(mediaPlaylist, currentPlaylistUrl)

                var newSegmentsFound = false
                for (segmentUrl in segments) {
                    if (segmentUrl in servedSegments) continue
                    servedSegments.add(segmentUrl)
                    newSegmentsFound = true

                    try {
                        val segConn = openConnection(segmentUrl, relay.headers)
                        segConn.connect()
                        segConn.inputStream.use { segInput ->
                            // Write chunked transfer encoding
                            val buffer = ByteArray(BUFFER_SIZE)
                            var bytesRead: Int
                            while (segInput.read(buffer).also { bytesRead = it } != -1) {
                                // Chunked encoding: size in hex + CRLF + data + CRLF
                                val sizeHex = Integer.toHexString(bytesRead)
                                output.write("$sizeHex\r\n".toByteArray())
                                output.write(buffer, 0, bytesRead)
                                output.write("\r\n".toByteArray())
                                output.flush()
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "HLS direct stream: segment fetch error: ${e.message}")
                        // If the TV disconnected (broken pipe), stop
                        if (e.message?.contains("Broken pipe") == true ||
                            e.message?.contains("Connection reset") == true) {
                            return
                        }
                    }
                }

                if (!isLive) {
                    // VOD: all segments served, send terminating chunk and done
                    output.write("0\r\n\r\n".toByteArray())
                    output.flush()
                    Log.d(TAG, "HLS direct stream: VOD complete, ${servedSegments.size} segments")
                    return
                }

                // Live: wait and re-poll for new segments
                if (newSegmentsFound) {
                    consecutiveEmptyPolls = 0
                } else {
                    consecutiveEmptyPolls++
                    if (consecutiveEmptyPolls >= maxEmptyPolls) {
                        Log.d(TAG, "HLS direct stream: no new segments after $maxEmptyPolls polls, ending")
                        output.write("0\r\n\r\n".toByteArray())
                        output.flush()
                        return
                    }
                }

                // Parse target duration for poll interval (default 5s)
                val targetDuration = Regex("#EXT-X-TARGETDURATION:(\\d+)")
                    .find(mediaPlaylist)?.groupValues?.get(1)?.toLongOrNull() ?: 5
                Thread.sleep(targetDuration * 1000 / 2) // Poll at half the target duration

            } catch (e: Exception) {
                Log.e(TAG, "HLS direct stream: playlist poll error: ${e.message}")
                if (e.message?.contains("Broken pipe") == true ||
                    e.message?.contains("Connection reset") == true) {
                    return
                }
                Thread.sleep(2000) // Back off on error
            }
        }
    }

    /**
     * Pick the highest bandwidth variant from an HLS master playlist.
     */
    private fun pickBestVariant(masterPlaylist: String, baseUrl: String): String? {
        var bestBandwidth = -1L
        var bestUrl: String? = null
        val lines = masterPlaylist.lines()

        for (i in lines.indices) {
            val line = lines[i]
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                val bw = Regex("BANDWIDTH=(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0
                val urlLine = lines.getOrNull(i + 1)?.trim()
                if (urlLine != null && !urlLine.startsWith("#") && urlLine.isNotBlank()) {
                    if (bw > bestBandwidth) {
                        bestBandwidth = bw
                        bestUrl = resolveUrl(baseUrl, urlLine)
                    }
                }
            }
        }
        return bestUrl
    }

    /**
     * Parse segment URLs from an HLS media playlist.
     */
    private fun parseHlsSegmentUrls(playlist: String, baseUrl: String): List<String> {
        return playlist.lines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { resolveUrl(baseUrl, it.trim()) }
    }

    /**
     * Generic URL proxy — used for individual segments.
     */
    private fun proxyUrl(
        output: OutputStream,
        url: String,
        headers: Map<String, String>,
        requestHeaders: Map<String, String>,
        isHead: Boolean = false
    ) {
        val conn = openConnection(url, headers)
        if (isHead) conn.requestMethod = "HEAD"

        val rangeHeader = requestHeaders["Range"] ?: requestHeaders["range"]
        if (rangeHeader != null && !isHead) {
            conn.setRequestProperty("Range", rangeHeader)
        }

        conn.connect()

        val responseCode = conn.responseCode
        val contentLength = conn.contentLengthLong

        val responseHeaders = mutableMapOf<String, String>()
        conn.contentType?.let { responseHeaders["Content-Type"] = it }
        responseHeaders["Access-Control-Allow-Origin"] = "*"
        responseHeaders["Accept-Ranges"] = conn.getHeaderField("Accept-Ranges") ?: "bytes"
        responseHeaders["transferMode.dlna.org"] = "Streaming"
        conn.getHeaderField("Content-Range")?.let { responseHeaders["Content-Range"] = it }
        if (contentLength >= 0) {
            responseHeaders["Content-Length"] = contentLength.toString()
        }

        sendHttpResponseHeaders(output, responseCode, responseHeaders)
        if (!isHead) {
            conn.inputStream.use { input ->
                input.copyTo(output, BUFFER_SIZE)
            }
        }
        output.flush()
    }

    // ── Raw HTTP Response ────────────────────────────────────────────

    private fun sendHttpResponseHeaders(
        output: OutputStream,
        statusCode: Int,
        headers: Map<String, String>
    ) {
        val statusText = when (statusCode) {
            200 -> "OK"
            204 -> "No Content"
            206 -> "Partial Content"
            404 -> "Not Found"
            500 -> "Internal Server Error"
            else -> "OK"
        }
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $statusCode $statusText\r\n")
        headers.forEach { (key, value) -> sb.append("$key: $value\r\n") }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray())
    }

    private fun sendHttpResponse(
        output: OutputStream,
        statusCode: Int,
        body: String,
        headers: Map<String, String>,
        @Suppress("UNUSED_PARAMETER") unused: Nothing?
    ) {
        val bodyBytes = body.toByteArray()
        val allHeaders = headers.toMutableMap()
        if (body.isNotEmpty()) {
            allHeaders["Content-Length"] = bodyBytes.size.toString()
            allHeaders["Content-Type"] = "text/plain"
        }
        sendHttpResponseHeaders(output, statusCode, allHeaders)
        output.write(bodyBytes)
        output.flush()
    }

    // ── Manifest Rewriting ───────────────────────────────────────────

    /**
     * Rewrite DASH MPD — handles BaseURL, SegmentTemplate, and SegmentList.
     *
     * Strategy: rewrite existing <BaseURL> tags, and for manifests without a
     * top-level BaseURL, inject one pointing to the relay segment handler.
     * This makes all relative template/segment URLs route through the relay.
     */
    private fun rewriteDashManifest(mpd: String, relay: RelayStream): String {
        val streamId = activeStreams.entries.find { it.value === relay }?.key ?: return mpd
        val localIp = getLocalIpAddress()
        val segmentBase = "http://$localIp:$port/segment/$streamId"
        val manifestBaseDir = relay.originalUrl.substringBeforeLast("/") + "/"

        var result = mpd

        // 1. Rewrite existing <BaseURL> tags
        val hasBaseUrl = result.contains("<BaseURL>")
        if (hasBaseUrl) {
            result = result.replace(Regex("<BaseURL>([^<]+)</BaseURL>")) { match ->
                val originalUrl = resolveUrl(relay.originalUrl, match.groupValues[1])
                val encoded = URLEncoder.encode(originalUrl, "UTF-8")
                "<BaseURL>$segmentBase?url=$encoded</BaseURL>"
            }
        } else {
            // 2. No BaseURL — inject one after <MPD ...> so relative URLs route through relay
            val encodedBase = URLEncoder.encode(manifestBaseDir, "UTF-8")
            val mpdRegex = Regex("(<MPD[^>]*>)")
            val mpdMatch = mpdRegex.find(result)
            if (mpdMatch != null) {
                val injection = "${mpdMatch.groupValues[1]}\n<BaseURL>$segmentBase?url=$encodedBase</BaseURL>"
                result = result.replaceRange(mpdMatch.range, injection)
            }
        }

        // 3. Rewrite SegmentURL media attributes (used by <SegmentList>)
        val segUrlRegex = Regex("<SegmentURL\\s+media=\"([^\"]+)\"")
        result = result.replace(segUrlRegex) { match ->
            val url = resolveUrl(relay.originalUrl, match.groupValues[1])
            val encoded = URLEncoder.encode(url, "UTF-8")
            "<SegmentURL media=\"$segmentBase?url=$encoded\""
        }

        return result
    }

    /**
     * Rewrite HLS playlist — detects master vs media and handles both.
     */
    private fun rewriteHlsPlaylist(playlist: String, relay: RelayStream): String {
        val streamId = activeStreams.entries.find { it.value === relay }?.key ?: return playlist
        // Only #EXT-X-STREAM-INF definitively indicates a master playlist.
        // #EXT-X-MEDIA can appear in both master and media playlists (alternate renditions).
        val isMaster = playlist.contains("#EXT-X-STREAM-INF")

        return if (isMaster) {
            rewriteHlsMasterPlaylist(playlist, relay, streamId)
        } else {
            rewriteHlsMediaPlaylist(playlist, relay, streamId)
        }
    }

    /**
     * Rewrite HLS master playlist — route variant playlist URLs through /variant/ handler.
     */
    private fun rewriteHlsMasterPlaylist(playlist: String, relay: RelayStream, streamId: String): String {
        val localIp = getLocalIpAddress()

        return playlist.lines().joinToString("\n") { line ->
            when {
                line.startsWith("#") -> {
                    // Rewrite URI= attributes in #EXT-X-MEDIA tags
                    if (line.contains("URI=\"")) {
                        line.replace(Regex("URI=\"([^\"]+)\"")) { match ->
                            val originalUrl = resolveUrl(relay.originalUrl, match.groupValues[1])
                            val encoded = URLEncoder.encode(originalUrl, "UTF-8")
                            "URI=\"http://$localIp:$port/variant/$streamId?url=$encoded\""
                        }
                    } else line
                }
                line.isBlank() -> line
                else -> {
                    // Variant playlist URL
                    val originalUrl = resolveUrl(relay.originalUrl, line.trim())
                    val encoded = URLEncoder.encode(originalUrl, "UTF-8")
                    "http://$localIp:$port/variant/$streamId?url=$encoded"
                }
            }
        }
    }

    /**
     * Rewrite HLS media playlist — route .ts/.m4s segment URLs through /segment/ handler.
     */
    private fun rewriteHlsMediaPlaylist(playlist: String, relay: RelayStream, streamId: String): String {
        val localIp = getLocalIpAddress()
        val segmentBase = "http://$localIp:$port/segment/$streamId"
        val isVod = playlist.contains("#EXT-X-ENDLIST")
        val hasPlaylistType = playlist.contains("#EXT-X-PLAYLIST-TYPE:")
        var injectedVod = false

        return playlist.lines().joinToString("\n") { line ->
            when {
                line.startsWith("#EXTM3U") && isVod && !hasPlaylistType && !injectedVod -> {
                    injectedVod = true
                    "$line\n#EXT-X-PLAYLIST-TYPE:VOD"
                }
                line.startsWith("#") -> {
                    // Rewrite URI= in #EXT-X-MAP or #EXT-X-KEY tags
                    if (line.contains("URI=\"")) {
                        line.replace(Regex("URI=\"([^\"]+)\"")) { match ->
                            val originalUrl = resolveUrl(relay.originalUrl, match.groupValues[1])
                            val encoded = URLEncoder.encode(originalUrl, "UTF-8")
                            "URI=\"$segmentBase?url=$encoded\""
                        }
                    } else line
                }
                line.isBlank() -> line
                else -> {
                    // Segment URL
                    val originalUrl = resolveUrl(relay.originalUrl, line.trim())
                    val encoded = URLEncoder.encode(originalUrl, "UTF-8")
                    "$segmentBase?url=$encoded"
                }
            }
        }
    }

    // ── Utilities ────────────────────────────────────────────────────

    private fun openConnection(url: String, headers: Map<String, String>): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        headers.forEach { (key, value) -> conn.setRequestProperty(key, value) }
        return conn
    }

    /**
     * Resolve a potentially relative URL against a base URL.
     */
    private fun resolveUrl(base: String, relative: String): String {
        return if (relative.startsWith("http://") || relative.startsWith("https://")) {
            relative
        } else {
            try {
                URL(URL(base), relative).toString()
            } catch (_: Exception) {
                relative
            }
        }
    }

    /**
     * Get the phone's WiFi IP address via shared utility.
     */
    private fun getLocalIpAddress(): String {
        return NetworkUtils.getWifiIpAddress()
    }
}

// ── Data Classes ─────────────────────────────────────────────────────

/**
 * Internal representation of a stream being relayed.
 */
data class RelayStream(
    val originalUrl: String,
    val headers: Map<String, String>,
    val mimeType: String,
    val type: ExtractorLinkType,
    @Volatile var durationMs: Long = -1L
) {
    /**
     * The MIME type the device will see.
     * For DASH/HLS we serve the manifest type; segments get their own type.
     */
    val effectiveMimeType: String get() = mimeType
}

/**
 * A relay URL ready for the cast device.
 */
data class RelayUrl(
    /** The URL the device should fetch. */
    val url: String,
    /** MIME type for the stream / manifest. */
    val mimeType: String,
    /** Internal stream ID for management. */
    val streamId: String
)
