package com.lagradost.cloudstream3.ui.player

import android.app.Activity
import android.content.ContentUris
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.core.content.ContextCompat.getString
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.actions.temp.CloudStreamPackage
import com.lagradost.cloudstream3.ui.browser.SnifferUrlClassifier
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.safefile.SafeFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object OfflinePlaybackHelper {
    fun playLink(activity: Activity, url: String) {
        activity.navigate(
            R.id.global_to_navigation_player, GeneratorPlayer.newInstance(
                LinkGenerator(
                    listOf(
                        BasicLink(url)
                    )
                )
            )
        )
    }

    /**
     * Handles incoming `ACTION_VIEW` video stream intents from apps like Web Video Caster,
     * BubbleUPnP, VLC, or MX Player — preserving HTTP headers (`Referer`, `User-Agent`, `Cookie`,
     * `Origin`, etc.), title, and subtitles for CloudStream's ExoPlayer (`GeneratorPlayer`).
     */
    @Suppress("DEPRECATION")
    fun playExternalVideoIntent(activity: Activity, intent: Intent?): Boolean {
        if (intent == null || intent.action != Intent.ACTION_VIEW) return false
        val url = intent.dataString?.takeIf {
            it.startsWith("http://", ignoreCase = true) ||
                it.startsWith("https://", ignoreCase = true)
        } ?: return false

        val title = intent.getStringExtra("title")
            ?: intent.getStringExtra(Intent.EXTRA_TITLE)
            ?: intent.getStringExtra(Intent.EXTRA_SUBJECT)
            ?: SnifferUrlClassifier.extractHost(url).ifBlank { "External Stream" }

        // Collect HTTP headers from all common Android player intent conventions
        val headers = LinkedHashMap<String, String>()
        var referer = ""

        fun putHeader(rawKey: String?, rawValue: String?) {
            val k = rawKey?.trim()?.takeIf { it.isNotEmpty() } ?: return
            val v = rawValue?.trim()?.takeIf { it.isNotEmpty() } ?: return
            if (k.equals("Referer", ignoreCase = true)) {
                referer = v
            } else {
                headers[k] = v
            }
        }

        // 1. Web Video Caster / Android media standard: Bundle extra "android.media.intent.extra.HTTP_HEADERS"
        val httpHeadersBundle: Bundle? = runCatching {
            intent.getBundleExtra("android.media.intent.extra.HTTP_HEADERS")
        }.getOrNull()
        httpHeadersBundle?.keySet()?.forEach { key ->
            putHeader(key, httpHeadersBundle.getString(key))
        }

        // 2. String[] alternating key/value format: "headers" or "android.media.intent.extra.HTTP_HEADERS"
        val headerArrays = listOfNotNull(
            runCatching { intent.getStringArrayExtra("headers") }.getOrNull(),
            runCatching { intent.getStringArrayExtra("android.media.intent.extra.HTTP_HEADERS") }.getOrNull()
        )
        headerArrays.forEach { arr ->
            var i = 0
            while (i + 1 < arr.size) {
                putHeader(arr[i], arr[i + 1])
                i += 2
            }
        }

        // 3. Top-level fallback extras used by some casting apps
        putHeader("Referer", intent.getStringExtra("Referer") ?: intent.getStringExtra("referer"))
        putHeader("User-Agent", intent.getStringExtra("User-Agent") ?: intent.getStringExtra("user-agent"))
        putHeader("Cookie", intent.getStringExtra("Cookie") ?: intent.getStringExtra("cookie"))
        putHeader("Origin", intent.getStringExtra("Origin") ?: intent.getStringExtra("origin"))

        // Collect subtitles (Web Video Caster `subs` Uri[]/String[], VLC `subtitles_location`)
        val subtitles = mutableListOf<SubtitleData>()
        val subNames = runCatching { intent.getStringArrayExtra("subs.name") }.getOrNull()

        fun addSub(subUrl: String, index: Int) {
            if (subUrl.isBlank()) return
            val label = subNames?.getOrNull(index)?.takeIf { it.isNotBlank() } ?: "Subtitle ${index + 1}"
            val mime = when {
                subUrl.contains(".srt", ignoreCase = true) -> "application/x-subrip"
                subUrl.contains(".ass", ignoreCase = true) ||
                    subUrl.contains(".ssa", ignoreCase = true) -> "text/x-ssa"
                else -> "text/vtt"
            }
            subtitles.add(
                SubtitleData(
                    originalName = label,
                    nameSuffix = "",
                    url = subUrl,
                    origin = SubtitleOrigin.URL,
                    mimeType = mime,
                    headers = headers,
                    languageCode = null
                )
            )
        }

        val parcelableSubs = runCatching { intent.getParcelableArrayExtra("subs") }.getOrNull()
        if (parcelableSubs != null) {
            parcelableSubs.forEachIndexed { idx, p ->
                (p as? Uri)?.toString()?.let { addSub(it, idx) }
            }
        } else {
            runCatching { intent.getStringArrayExtra("subs") }.getOrNull()
                ?.forEachIndexed { idx, s -> addSub(s, idx) }
        }
        intent.getStringExtra("subtitles_location")?.let { addSub(it, subtitles.size) }

        val mimeType = intent.type?.lowercase() ?: ""
        val linkType = when {
            mimeType.contains("mpegurl") -> ExtractorLinkType.M3U8
            mimeType.contains("dash") -> ExtractorLinkType.DASH
            else -> SnifferUrlClassifier.inferLinkType(url)
        }

        ioSafe {
            val link = newExtractorLink(
                source = "External Cast",
                name = title,
                url = url,
                type = linkType
            ) {
                this.referer = referer
                this.headers = headers
                this.quality = Qualities.Unknown.value
            }
            withContext(Dispatchers.Main) {
                activity.navigate(
                    R.id.global_to_navigation_player,
                    GeneratorPlayer.newInstance(ExtractorLinkGenerator(listOf(link), subtitles))
                )
            }
        }
        return true
    }

    // See CloudStreamPackage
    fun playIntent(activity: Activity, intent: Intent?): Boolean {
        if (intent == null) return false
        val links = intent.getStringArrayExtra(CloudStreamPackage.LINKS_EXTRA)
            ?.mapNotNull { tryParseJson<CloudStreamPackage.MinimalVideoLink>(it) } ?: emptyList()
        if (links.isEmpty()) return false
        val subs = intent.getStringArrayExtra(CloudStreamPackage.SUBTITLE_EXTRA)
            ?.mapNotNull { tryParseJson<CloudStreamPackage.MinimalSubtitleLink>(it) } ?: emptyList()

        val id = intent.getIntExtra(CloudStreamPackage.ID_EXTRA, -1)
        //val title = intent.getStringExtra(CloudStreamPackage.TITLE_EXTRA) // unused
        val pos = intent.getLongExtra(CloudStreamPackage.POSITION_EXTRA, -1L)
        val dur = intent.getLongExtra(CloudStreamPackage.DURATION_EXTRA, -1L)

        if (id != -1 && pos != -1L) {
            val duration = if (dur != -1L) {
                dur
            } else DataStoreHelper.getViewPos(id)?.duration ?: pos
            DataStoreHelper.setViewPos(id, pos, duration)
        }

        activity.navigate(
            R.id.global_to_navigation_player, GeneratorPlayer.newInstance(
                MinimalLinkGenerator(
                    links,
                    subs,
                    if (id != -1) id else null,
                )
            )
        )
        return true
    }

    fun playUri(activity: Activity, uri: Uri) {
        if (uri.scheme == "magnet") {
            playLink(activity, uri.toString())
            return
        }
        val name = SafeFile.fromUri(activity, uri)?.name()
        activity.navigate(
            R.id.global_to_navigation_player, GeneratorPlayer.newInstance(
                DownloadFileGenerator(
                    listOf(
                        ExtractorUri(
                            uri = uri,
                            name = name ?: getString(activity, R.string.downloaded_file),
                            // well not the same as a normal id, but we take it as users may want to
                            // play downloaded files and save the location
                            id = kotlin.runCatching { ContentUris.parseId(uri) }.getOrNull()
                                ?.hashCode()
                        )
                    )
                )
            )
        )
    }
}