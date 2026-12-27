package com.lagradost.cloudstream3.cast.tvweb

import android.content.Context
import com.lagradost.api.Log
import com.lagradost.cloudstream3.AcraApplication
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Remotely updatable Smart TV Web App UI template manager (just like provider repositories).
 *
 * Fetches `tvweb/index.html` from `omarC` on GitHub so you can redesign or fix the Smart TV
 * Web App anytime by pushing to `omarC` without rebuilding or releasing a new APK!
 *
 * Resolution order:
 * 1. Cached remote template in `filesDir/tvweb/index.html` (with `{{DIR}}` & `{{LANG}}` substitution)
 * 2. Built-in fallback [TvWebAppHtml.render] if offline or remote file not published yet
 */
object TvWebTemplateManager {

    private const val TAG = "TvWebTemplate"
    const val DEFAULT_TEMPLATE_URL =
        "https://raw.githubusercontent.com/alyabroudy1/omarC/main/tvweb/index.html"

    private const val PREF_URL = "tvweb_remote_template_url"
    private const val PREF_ETAG = "tvweb_remote_template_etag"
    private const val PREF_LAST_CHECK = "tvweb_remote_template_last_check"
    private const val PREF_VERSION = "tvweb_remote_template_version"
    private const val AUTO_CHECK_INTERVAL_MS = 15 * 60 * 1000L // 15 min (304 Not Modified when unchanged)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val versionRegex = Regex("""<!--\s*tvweb-version:\s*([^\s>]+)\s*-->""", RegexOption.IGNORE_CASE)

    fun getTemplateUrl(): String {
        val custom = try { AcraApplication.getKey<String>(PREF_URL) } catch (_: Exception) { null }
        return custom?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
            ?: DEFAULT_TEMPLATE_URL
    }

    fun getStatusSummary(context: Context): String {
        val f = cacheFile(context)
        if (!f.exists() || f.length() < 500) return "UI: Built-in"
        val ver = try { AcraApplication.getKey<String>(PREF_VERSION) } catch (_: Exception) { null }
        return if (!ver.isNullOrBlank()) "UI: Remote omarC ($ver)" else "UI: Remote omarC"
    }

    fun getHtml(context: Context?, isRtl: Boolean): String {
        if (context != null) {
            try {
                val f = cacheFile(context)
                if (f.exists() && f.length() > 500) {
                    val raw = f.readText(Charsets.UTF_8)
                    if (isValidTemplate(raw)) {
                        val dir = if (isRtl) "rtl" else "ltr"
                        val lang = if (isRtl) "ar" else "en"
                        return raw
                            .replace("{{DIR}}", dir)
                            .replace("{{LANG}}", lang)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed reading cached template, falling back to built-in: ${e.message}")
            }
        }
        return TvWebAppHtml.render(isRtl)
    }

    fun refreshAsync(context: Context, force: Boolean = false) {
        val appCtx = context.applicationContext
        scope.launch {
            refreshNow(appCtx, force)
        }
    }

    suspend fun refreshNow(context: Context, force: Boolean = false): Result<String> = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val now = System.currentTimeMillis()
        if (!force) {
            val lastCheck = try { AcraApplication.getKey<Long>(PREF_LAST_CHECK) ?: 0L } catch (_: Exception) { 0L }
            if (now - lastCheck < AUTO_CHECK_INTERVAL_MS && cacheFile(appCtx).exists()) {
                return@withContext Result.success("Up to date")
            }
        }

        val url = getTemplateUrl()
        val savedEtag = if (!force) {
            try { AcraApplication.getKey<String>(PREF_ETAG) } catch (_: Exception) { null }
        } else null

        try {
            val client = app.baseClient.newBuilder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS)
                .build()
            val reqBuilder = Request.Builder()
                .url(url)
                .header("Cache-Control", "no-cache")
            if (!savedEtag.isNullOrBlank()) {
                reqBuilder.header("If-None-Match", savedEtag)
            }

            client.newCall(reqBuilder.build()).execute().use { resp ->
                try { AcraApplication.setKey(PREF_LAST_CHECK, now) } catch (_: Exception) {}

                if (resp.code == 304) {
                    Log.d(TAG, "TV Web UI unchanged (304 Not Modified)")
                    return@withContext Result.success("TV Web UI is already up to date")
                }
                if (!resp.isSuccessful) {
                    val msg = "Remote UI HTTP ${resp.code} (using ${if (cacheFile(appCtx).exists()) "cached" else "built-in"} UI)"
                    Log.w(TAG, msg)
                    return@withContext Result.failure(Exception(msg))
                }

                val body = resp.body?.string().orEmpty()
                if (!isValidTemplate(body)) {
                    return@withContext Result.failure(Exception("Invalid TV Web HTML template"))
                }

                val target = cacheFile(appCtx)
                target.parentFile?.mkdirs()
                val tmp = File(target.parentFile, "index.html.tmp")
                tmp.writeText(body, Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(body, Charsets.UTF_8)
                    tmp.delete()
                }

                val etag = resp.header("ETag")
                if (!etag.isNullOrBlank()) {
                    try { AcraApplication.setKey(PREF_ETAG, etag) } catch (_: Exception) {}
                }
                val ver = versionRegex.find(body)?.groupValues?.getOrNull(1).orEmpty()
                try { AcraApplication.setKey(PREF_VERSION, ver) } catch (_: Exception) {}

                val label = if (ver.isNotBlank()) "Updated TV Web UI to $ver" else "Updated TV Web UI from omarC"
                Log.d(TAG, "$label (${body.length} bytes)")
                Result.success(label)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Remote UI fetch failed: ${e.message}")
            Result.failure(e)
        }
    }

    private fun isValidTemplate(html: String): Boolean {
        if (html.length < 500) return false
        return html.contains("<!DOCTYPE html>", ignoreCase = true) &&
            html.contains("</html>", ignoreCase = true) &&
            html.contains("/api/providers")
    }

    private fun cacheFile(context: Context): File =
        File(File(context.filesDir, "tvweb"), "index.html")
}
