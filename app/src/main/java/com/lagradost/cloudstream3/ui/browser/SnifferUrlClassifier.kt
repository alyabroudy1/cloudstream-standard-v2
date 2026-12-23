package com.lagradost.cloudstream3.ui.browser

import android.net.Uri
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities

/**
 * URL classification and metadata extraction for the built-in Video Sniffer Browser.
 *
 * Adapted from `omarC/shared` (`VideoUrlClassifier` + `NavigationEngine` stream heuristics),
 * tailored to capture real, playable video streams (and subtitles) while filtering out
 * HLS/DASH segments, thumbnails, trackers, page documents, and unplayable `blob:` URLs.
 */
object SnifferUrlClassifier {

    /** Domains whose streams are DRM-protected and cannot be played in ExoPlayer without keys. */
    private val DRM_DOMAIN_KEYWORDS = listOf("mbc")

    /** File extensions that indicate DRM manifests (unplayable without Widevine). */
    private val DRM_EXTENSIONS = listOf(".mpd")

    /** Segment/asset patterns that should never be captured as playable video links. */
    private val SEGMENT_EXTENSIONS = listOf(
        ".ts", ".m4s", ".m4a", ".fmp4", ".cmfv", ".cmfa", ".mp4s", ".aac", ".key",
        ".png", ".jpg", ".jpeg", ".gif", ".webp", ".bmp", ".svg", ".avif", ".heic",
        ".heif", ".ico", ".css", ".js", ".swf", ".woff", ".woff2", ".ttf", ".otf",
        ".json", ".xml", ".vtt", ".srt", ".ass", ".ssa", ".wasm", ".bin", ".zip", ".pdf"
    )
    private val SEGMENT_KEYWORDS = listOf("favicon", "init.mp4", "init.m4s", "segment-", "chunk-")

    private val SEGMENT_REGEXES = listOf(
        Regex("""[/_\-]seg(ment)?\d+""", RegexOption.IGNORE_CASE),
        Regex("""[/_\-]part\d+""", RegexOption.IGNORE_CASE),
        Regex("""[/_\-]chunk\d+""", RegexOption.IGNORE_CASE),
        Regex("""[/_\-]frag\d+""", RegexOption.IGNORE_CASE),
        Regex("""[/_\-]init\.""", RegexOption.IGNORE_CASE),
        Regex("""[/_\-]s\d+\.(ts|m4s|mp4|aac)(\?|$)""", RegexOption.IGNORE_CASE),
        Regex("""/\d+/[^/]+\.(ts|m4s|aac)(\?|$)""", RegexOption.IGNORE_CASE),
        Regex("""[?&](sq|seg|chunk|fragment)=\d+""", RegexOption.IGNORE_CASE)
    )

    /** Ad video networks, VAST/pre-roll paths, and decorative theme background video paths. */
    private val AD_OR_DECORATIVE_VIDEO_PATTERNS = listOf(
        "/wp-content/themes/", "/themes/", "/preroll", "/midroll", "/postroll",
        "/vast/", "/vpaid/", "/ads/", "/ad/", "/advert", "/promo/", "/banner/",
        "vidoomy.", "teads.tv", "spotxchange.", "springserve.", "brid.tv/ads",
        "exosrv.", "realsrv.", "tsyndicate.", "trafficjunky.", "juicyads.",
        "adsterra.", "propellerads.", "hilltopads.", "clickadu.", "popads."
    )

    /** Page shapes that are documents, never media, even when a query contains a media word. */
    private val DOCUMENT_EXTENSIONS = listOf(".html", ".htm", ".xhtml")
    private val PLAYER_PAGE_PATHS = listOf("/video_player", "/watch", "/embed")
    private val GENERIC_DETAIL_QUERY = Regex("""(?:^|&)p=\d+(?:&|$)""", RegexOption.IGNORE_CASE)

    /** Analytics / telemetry / ad-beacon hosts that must never be mistaken for media. */
    private val TRACKER_HOSTS = listOf(
        "mc.yandex.", "yandex.ru/metrika", "yandex.com/metrika", "/metrika/",
        "google-analytics.com", "googletagmanager.com", "doubleclick.net",
        "scorecardresearch.com", "facebook.com/tr", "/collect?", "/gtag/",
        "imasdk.googleapis.com", "2mdn.net", "googlesyndication.com",
        "googleadservices.com", "adtrafficquality.google"
    )

    /** Preview / thumbnail endpoints that live on video CDNs and carry no image extension. */
    private val PREVIEW_KEYWORDS = listOf(
        "getvideopreview", "/preview", "thumb", "poster", "storyboard", "sprite", "/vid_"
    )

    /** Quality markers that identify a variant playlist rather than a master playlist. */
    private val QUALITY_MARKERS = listOf(
        "2160", "1440", "1080", "720", "480", "360", "240", "144",
        "low", "mobile", "chunklist"
    )

    private val SUBTITLE_EXTENSIONS = listOf(".vtt", ".srt", ".ass", ".ssa")

    /** Disguised HLS manifest filenames used by embed hosts (Supervideo, Streamwish, Vidhide, etc.). */
    private val DISGUISED_MANIFEST_NAMES = listOf(
        "master.txt", "index.txt", "playlist.txt", "manifest.txt",
        "master.m3u", "index.m3u", "playlist.m3u", ".urlset/"
    )

    /**
     * Header-aware video detection (Web Video Caster style).
     *
     * Catches both URL-recognized streams ([isVideoUrl]) AND extensionless video streams
     * identified by Chromium's own media fetch headers (`Sec-Fetch-Dest: video`,
     * `Accept: video/...`, or initial `Range: bytes=0-` media probe).
     */
    fun isVideoRequest(url: String, requestHeaders: Map<String, String>): Boolean {
        if (!isPlayableCapture(url)) return false
        if (isVideoUrl(url)) return true

        // Check Chromium media-specific request headers for extensionless streams
        // (e.g., Supervideo, Streamaz, Mixdrop, Doodstream, VK, etc.)
        var secFetchDest = ""
        var accept = ""
        var range = ""
        for ((k, v) in requestHeaders) {
            when {
                k.equals("Sec-Fetch-Dest", ignoreCase = true) -> secFetchDest = v.lowercase()
                k.equals("Accept", ignoreCase = true) -> accept = v.lowercase()
                k.equals("Range", ignoreCase = true) -> range = v.lowercase()
            }
        }

        if (secFetchDest == "video") return true
        if (accept.contains("video/")) return true
        // Only accept open-ended `Range: bytes=0-` (Chromium's progressive <video> start probe).
        // Bounded ranges like `bytes=0-1023` or `bytes=1048576-2097151` are segments/probes, not streams.
        if (range == "bytes=0-" && secFetchDest != "audio" && !accept.contains("audio/")) {
            val path = url.lowercase().substringBefore('?').substringBefore('#')
            // Ignore plain document/script endpoints that happen to receive a range header
            if (!path.endsWith(".txt") && !path.endsWith(".php") && !path.endsWith(".aspx")) {
                return true
            }
        }

        return false
    }

    /**
     * Returns true if [url] is a real, directly playable video stream URL.
     *
     * Rejects `blob:`, `data:`, `javascript:`, trackers, HTML pages, segments, thumbnails,
     * and DRM manifests. Accepts `.m3u8`, `.m3u`, `.mp4`, `.mkv`, `.webm`, `.mov`,
     * disguised HLS manifests (`master.txt`, `/hls2/`, `.urlset/`), and known signed video CDNs.
     */
    fun isVideoUrl(url: String): Boolean {
        if (!isPlayableCapture(url)) return false

        val lower = url.lowercase()
        val path = lower.substringBefore('?').substringBefore('#')

        // Direct media extensions (in path or query string)
        if (lower.contains(".m3u8") ||
            path.endsWith(".m3u") ||
            lower.contains(".mp4") ||
            lower.contains(".mkv") ||
            lower.contains(".webm") ||
            path.endsWith(".mov") ||
            path.endsWith(".m4v")
        ) {
            return true
        }

        // Disguised HLS manifest names or /hls* paths
        if (DISGUISED_MANIFEST_NAMES.any { lower.contains(it) }) return true
        if (isLikelyHlsManifest(lower)) return true

        // Known signed video CDN hosts & streaming query signatures that omit extensions
        val host = extractHost(lower)
        if (lower.contains("videoplayback") ||
            lower.contains("mime=video") ||
            lower.contains("type=video") ||
            host.endsWith("vkuser.net") ||
            host.endsWith("vkontakte.ru") ||
            host.endsWith("userapi.net") ||
            (host.contains("okcdn.ru") && lower.contains("type=")) ||
            (host.contains("vkcdn") && path.contains("video"))
        ) {
            return true
        }

        return false
    }

    /**
     * Returns true if [url] looks like a subtitle track (`.vtt`, `.srt`, `.ass`, `.ssa`).
     */
    fun isSubtitleUrl(url: String): Boolean {
        if (url.isBlank() || !url.startsWith("http", ignoreCase = true)) return false
        val path = url.lowercase().substringBefore('?').substringBefore('#')
        return SUBTITLE_EXTENSIONS.any { path.endsWith(it) }
    }

    /**
     * Rejection filter for any captured URL before adding it to the playable list.
     */
    fun isPlayableCapture(url: String): Boolean {
        if (url.isBlank()) return false
        if (!url.startsWith("http://", ignoreCase = true) &&
            !url.startsWith("https://", ignoreCase = true)
        ) return false
        if (isBlacklisted(url)) return false
        if (SnifferAdBlocker.shouldBlockRequest(url)) return false
        if (isAdOrDecorativeVideo(url)) return false
        if (isLikelyPageUrl(url)) return false
        if (isSegmentOrAsset(url)) return false
        if (isPreviewAsset(url)) return false
        if (isDrmProtected(url)) return false
        return true
    }

    /** True for pre-roll ad videos (VAST/VPAID/ad networks) and decorative site theme background loops. */
    fun isAdOrDecorativeVideo(url: String): Boolean {
        val lower = url.lowercase()
        return AD_OR_DECORATIVE_VIDEO_PATTERNS.any { lower.contains(it) }
    }

    fun isDrmProtected(url: String): Boolean {
        val lower = url.lowercase()
        return DRM_EXTENSIONS.any { lower.contains(it) } ||
            DRM_DOMAIN_KEYWORDS.any { lower.contains(it) }
    }

    fun isSegmentOrAsset(url: String): Boolean {
        val lower = url.lowercase()
        val path = lower.substringBefore('?').substringBefore('#')
        if (SEGMENT_EXTENSIONS.any { path.endsWith(it) }) return true
        if (SEGMENT_KEYWORDS.any { lower.contains(it) }) return true
        if (SEGMENT_REGEXES.any { it.containsMatchIn(path) }) return true
        return false
    }

    fun isLikelyPageUrl(url: String): Boolean {
        if (url.isBlank()) return false
        val lower = url.lowercase().substringBefore('#')
        val withoutScheme = lower.substringAfter("://", lower)
        val query = withoutScheme.substringAfter('?', "")
        val path = "/" + withoutScheme.substringBefore('?').substringAfter('/', "")
        val normalizedPath = path.trimEnd('/').ifBlank { "/" }

        if (DOCUMENT_EXTENSIONS.any { path.endsWith(it) }) return true
        if (PLAYER_PAGE_PATHS.any { normalizedPath == it }) return true
        if (normalizedPath == "/" && GENERIC_DETAIL_QUERY.containsMatchIn(query)) return true
        return false
    }

    fun isBlacklisted(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("/ping.gif") ||
            lower.contains("/analytics") ||
            lower.contains("/google-analytics") ||
            lower.contains("favicon.ico") ||
            TRACKER_HOSTS.any { lower.contains(it) }
    }

    fun isLikelyHlsManifest(url: String): Boolean {
        val lower = url.lowercase()
        if (!lower.contains("/hls") && !lower.contains("/m3u8/")) return false
        if (lower.contains(".m3u8") || lower.contains(".mp4") ||
            lower.contains(".mkv") || lower.contains(".webm")
        ) return false
        if (isSegmentOrAsset(lower)) return false
        return true
    }

    fun isPreviewAsset(url: String): Boolean {
        val lower = url.lowercase()
        return PREVIEW_KEYWORDS.any { lower.contains(it) }
    }

    /**
     * Determines if a URL is an HLS Master M3U8 playlist (contains multiple qualities).
     */
    fun isMasterM3u8(url: String): Boolean {
        val lower = url.lowercase()
        if (lower.contains(".m3u8")) {
            val path = lower.substringBefore('?').substringBefore('#')
            val filename = path.substringAfterLast('/')
            if (filename.contains("master") || filename.contains("manifest")) return true
            val scope = path.split('/').takeLast(2).joinToString("/")
            if (QUALITY_MARKERS.any { scope.contains(it) }) return false
            return true
        }
        if (isLikelyHlsManifest(lower) && lower.contains("master")) return true
        return false
    }

    /**
     * Strips volatile byte-range parameters so repeated range requests for the same stream
     * deduplicate cleanly.
     */
    fun canonicalizeUrl(url: String): String {
        return url.trim().substringBefore("&bytes=")
    }

    /** Infers the [ExtractorLinkType] for CloudStream's ExoPlayer. */
    fun inferLinkType(url: String): ExtractorLinkType {
        val lower = url.lowercase()
        return when {
            lower.contains(".m3u8") ||
                lower.substringBefore('?').endsWith(".m3u") ||
                DISGUISED_MANIFEST_NAMES.any { lower.contains(it) } ||
                isLikelyHlsManifest(lower) -> ExtractorLinkType.M3U8
            lower.contains(".mpd") -> ExtractorLinkType.DASH
            else -> ExtractorLinkType.VIDEO
        }
    }

    /** Short format badge shown in the intercepted video list (e.g. "HLS MASTER", "HLS", "MP4"). */
    fun formatBadge(url: String): String {
        val lower = url.lowercase()
        return when {
            isMasterM3u8(lower) || lower.contains("master.txt") || lower.contains("master.m3u") -> "HLS MASTER"
            lower.contains(".m3u8") ||
                lower.substringBefore('?').endsWith(".m3u") ||
                DISGUISED_MANIFEST_NAMES.any { lower.contains(it) } ||
                isLikelyHlsManifest(lower) -> "HLS"
            lower.contains(".mp4") -> "MP4"
            lower.contains(".mkv") -> "MKV"
            lower.contains(".webm") -> "WEBM"
            else -> "VIDEO"
        }
    }

    /** Best-effort quality hint extracted from the URL path/filename. */
    fun inferQuality(url: String): Pair<Int, String> {
        val path = url.lowercase().substringBefore('?').substringBefore('#')
        val scope = path.split('/').takeLast(3).joinToString("/")
        return when {
            scope.contains("2160") || scope.contains("4k") -> Qualities.P2160.value to "2160p"
            scope.contains("1440") -> Qualities.P1440.value to "1440p"
            scope.contains("1080") -> Qualities.P1080.value to "1080p"
            scope.contains("720") -> Qualities.P720.value to "720p"
            scope.contains("480") -> Qualities.P480.value to "480p"
            scope.contains("360") -> Qualities.P360.value to "360p"
            scope.contains("240") -> Qualities.P240.value to "240p"
            isMasterM3u8(url) -> Qualities.Unknown.value to "Auto"
            else -> Qualities.Unknown.value to ""
        }
    }

    fun extractHost(url: String): String {
        return try {
            Uri.parse(url).host?.lowercase() ?: ""
        } catch (_: Exception) {
            ""
        }
    }
}
