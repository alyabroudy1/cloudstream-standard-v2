package com.lagradost.cloudstream3.ui.browser.healing

import android.net.Uri
import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.ui.browser.SnifferAdBlocker
import com.lagradost.cloudstream3.ui.browser.SnifferUrlClassifier
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pluggable strategy for resolving an embedded player URL (e.g. from an `<iframe>` or
 * `data-embed*` attribute) into playable [ExtractorLink]s and [SubtitleFile]s.
 */
interface EmbedResolver {
    val name: String

    suspend fun resolve(
        embedUrl: String,
        refererUrl: String,
        providerName: String,
        userAgent: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        linkCallback: (ExtractorLink) -> Unit,
    ): Boolean
}

/**
 * Strategy 1: Delegates to CloudStream's built-in `loadExtractor()` registry.
 */
class BuiltinExtractorResolver(
    private val timeoutMs: Long = 6_000L,
) : EmbedResolver {
    override val name: String = "BuiltinExtractor"

    override suspend fun resolve(
        embedUrl: String,
        refererUrl: String,
        providerName: String,
        userAgent: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        linkCallback: (ExtractorLink) -> Unit,
    ): Boolean {
        val found = AtomicBoolean(false)
        try {
            withTimeoutOrNull(timeoutMs) {
                loadExtractor(
                    url = embedUrl,
                    referer = refererUrl,
                    subtitleCallback = subtitleCallback,
                    callback = { link ->
                        found.set(true)
                        linkCallback(link)
                    }
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "BuiltinExtractor failed for $embedUrl: ${e.message}")
        }
        return found.get()
    }

    companion object {
        private const val TAG = "BuiltinExtractorRes"
    }
}

/**
 * Strategy 2: Generic HTTP + JS-Unpacker resolver.
 *
 * Heals domain-rotated or broken JWPlayer / VideoJS / Flowplayer embed hosts (e.g. when a host
 * moves to a new TLD or breaks a hardcoded extractor) by fetching the embed HTML with the proper
 * `Referer`, unpacking standard Dean Edwards `eval(function(p,a,c,k,e,d)...)` blocks via
 * [getAndUnpack], and extracting playable `.m3u8` / `.mp4` streams and subtitles.
 */
class PackedJsEmbedResolver(
    private val timeoutMs: Long = 4_500L,
) : EmbedResolver {
    override val name: String = "PackedJsUnpack"

    override suspend fun resolve(
        embedUrl: String,
        refererUrl: String,
        providerName: String,
        userAgent: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        linkCallback: (ExtractorLink) -> Unit,
    ): Boolean {
        return try {
            val html = withTimeoutOrNull(timeoutMs) {
                app.get(
                    embedUrl,
                    referer = refererUrl,
                    headers = mapOf("User-Agent" to userAgent)
                ).text
            } ?: return false

            if (html.isBlank()) return false

            val unpacked = try {
                getAndUnpack(html)
            } catch (_: Exception) {
                ""
            }
            val combined = if (unpacked.isNotBlank()) "$html\n$unpacked" else html

            val embedOrigin = try {
                val parsed = Uri.parse(embedUrl)
                if (!parsed.scheme.isNullOrBlank() && !parsed.host.isNullOrBlank()) {
                    "${parsed.scheme}://${parsed.host}"
                } else ""
            } catch (_: Exception) {
                ""
            }

            val headers = LinkedHashMap<String, String>().apply {
                put("Referer", embedUrl)
                if (embedOrigin.isNotBlank()) put("Origin", embedOrigin)
                put("User-Agent", userAgent)
            }

            val embedHostLabel = SnifferUrlClassifier.extractHost(embedUrl)
                .removePrefix("www.")
                .substringBefore('.')
                .replaceFirstChar { it.uppercaseChar() }
                .ifBlank { "Auto-Sniff" }

            var recovered = 0
            val seenUrls = HashSet<String>()
            MEDIA_URL_REGEX.findAll(combined).forEach { match ->
                val mediaUrl = SnifferUrlClassifier.canonicalizeUrl(match.value.replace("\\/", "/"))
                if (!seenUrls.add(mediaUrl)) return@forEach
                if (!SnifferUrlClassifier.isPlayableCapture(mediaUrl)) return@forEach

                val badge = SnifferUrlClassifier.formatBadge(mediaUrl)
                val (qualityVal, qualityLabel) = SnifferUrlClassifier.inferQuality(mediaUrl)
                val displayName = buildString {
                    append(embedHostLabel)
                    append(" • ")
                    append(badge)
                    if (qualityLabel.isNotBlank()) {
                        append(" ")
                        append(qualityLabel)
                    }
                }
                val link = newExtractorLink(
                    source = "$providerName ($embedHostLabel)",
                    name = displayName,
                    url = mediaUrl,
                    type = SnifferUrlClassifier.inferLinkType(mediaUrl)
                ) {
                    this.referer = embedUrl
                    this.headers = headers
                    this.quality = qualityVal
                }
                recovered++
                linkCallback(link)
            }

            if (recovered > 0) {
                Log.d(TAG, "Recovered $recovered stream(s) from $embedUrl")
                SUBTITLE_URL_REGEX.findAll(combined).forEach { match ->
                    val subUrl = match.value.replace("\\/", "/")
                    if (!SnifferAdBlocker.shouldBlockRequest(subUrl) &&
                        !subUrl.contains("thumb", ignoreCase = true) &&
                        !subUrl.contains("sprite", ignoreCase = true) &&
                        !subUrl.contains("_sli.", ignoreCase = true)
                    ) {
                        val lowerSub = subUrl.lowercase()
                        val subLang = when {
                            lowerSub.contains("arab") || Regex("""[/_.\-]ar[/_.\-]""").containsMatchIn(lowerSub) -> "Arabic"
                            lowerSub.contains("engl") || Regex("""[/_.\-]en[/_.\-]""").containsMatchIn(lowerSub) -> "English"
                            lowerSub.contains("fren") || Regex("""[/_.\-]fr[/_.\-]""").containsMatchIn(lowerSub) -> "French"
                            else -> "Auto"
                        }
                        subtitleCallback(newSubtitleFile(subLang, subUrl))
                    }
                }
            }
            recovered > 0
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "PackedJsUnpack failed for $embedUrl: ${e.message}")
            false
        }
    }

    companion object {
        private const val TAG = "PackedJsEmbedRes"
        private val MEDIA_URL_REGEX = Regex(
            """https?://[^"'\s<>\\]+(?:\.m3u8|\.mp4|master\.txt|index\.txt)[^"'\s<>\\]*""",
            RegexOption.IGNORE_CASE
        )
        private val SUBTITLE_URL_REGEX = Regex(
            """https?://[^"'\s<>\\]+(?:\.vtt|\.srt)[^"'\s<>\\]*""",
            RegexOption.IGNORE_CASE
        )
    }
}
