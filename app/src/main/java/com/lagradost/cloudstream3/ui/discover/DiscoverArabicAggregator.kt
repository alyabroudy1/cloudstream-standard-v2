package com.lagradost.cloudstream3.ui.discover

import com.lagradost.api.Log
import com.lagradost.cloudstream3.APIHolder.apis
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Provider-agnostic Arabic content aggregator for [DiscoverProvider] with full pagination (`page >= 1`).
 *
 * Probes installed Arabic providers with a fast raw OkHttp check (never triggering
 * Cloudflare WebView dialogs), picks fast responsive providers matching each Arabic
 * bucket (Arabic Movies, Arabic Series, Ramadan, Turkish, Anime), and merges their
 * items into clean Discover rows. Clicking any item opens directly on its working provider.
 */
object DiscoverArabicAggregator {

    private const val TAG = "DiscoverArabic"
    private const val CACHE_TTL_MS = 20 * 60 * 1000L // 20 minutes
    private const val PROBE_TTL_MS = 10 * 60 * 1000L // 10 minutes
    private const val MAX_PROVIDERS_PER_BUCKET = 2
    private const val MAX_ITEMS_PER_BUCKET = 25

    data class ArabicBucket(
        val key: String,
        val title: String,
        val includeRegex: Regex,
        val excludeRegex: Regex? = null,
    )

    val buckets = listOf(
        ArabicBucket(
            key = "arabic/movies",
            title = "أفلام عربية • Arabic Movies",
            includeRegex = Regex("""(أفلام|افلام)\s*(عربي|عربية|مصرية|مصري)|arabic\s*movie""", RegexOption.IGNORE_CASE),
            excludeRegex = Regex("""مدبلج|تركي|هندي|آسيو|اسيو|انمي|أنمي|كوري|اجنبي|أجنبي""", RegexOption.IGNORE_CASE),
        ),
        ArabicBucket(
            key = "arabic/series",
            title = "مسلسلات عربية • Arabic Series",
            includeRegex = Regex("""مسلسلات\s*(عربي|عربية|مصرية|مصري|سورية|سوري|خليجية|خليجي|شامية)|arabic\s*series""", RegexOption.IGNORE_CASE),
            excludeRegex = Regex("""تركي|هندي|آسيو|اسيو|كوري|انمي|أنمي|اجنبي|أجنبي""", RegexOption.IGNORE_CASE),
        ),
        ArabicBucket(
            key = "arabic/ramadan",
            title = "مسلسلات رمضان • Ramadan",
            includeRegex = Regex("""رمضان|ramadan""", RegexOption.IGNORE_CASE),
        ),
        ArabicBucket(
            key = "arabic/turkish",
            title = "مسلسلات تركية • Turkish",
            includeRegex = Regex("""تركي|تركية|turkish""", RegexOption.IGNORE_CASE),
        ),
        ArabicBucket(
            key = "arabic/anime",
            title = "أنمي مترجم • Anime",
            includeRegex = Regex("""أنمي|انمي|anime""", RegexOption.IGNORE_CASE),
        ),
    )

    private val bucketPageCache = ConcurrentHashMap<String, Pair<Long, HomePageList>>()
    private val fastReachableCache = ConcurrentHashMap<String, Pair<Long, Boolean>>()

    suspend fun fetchBucket(bucketKey: String, page: Int = 1): HomePageList? = withContext(Dispatchers.IO) {
        val bucket = buckets.firstOrNull { it.key == bucketKey } ?: return@withContext null
        val cacheKey = "$bucketKey/$page"
        bucketPageCache[cacheKey]?.let { (ts, list) ->
            if (System.currentTimeMillis() - ts < CACHE_TTL_MS && list.list.isNotEmpty()) {
                return@withContext list
            }
        }

        val fastApis = findFastArabicApis()
        if (fastApis.isEmpty()) return@withContext null

        val matches = fastApis.mapNotNull { api ->
            val pageData = api.mainPage.firstOrNull { mp ->
                bucket.includeRegex.containsMatchIn(mp.name) &&
                    (bucket.excludeRegex == null || !bucket.excludeRegex.containsMatchIn(mp.name))
            }
            if (pageData != null) api to pageData else null
        }.take(MAX_PROVIDERS_PER_BUCKET)

        if (matches.isEmpty()) return@withContext null

        val collected = coroutineScope {
            matches.map { (api, mp) ->
                async {
                    withTimeoutOrNull(6_000L) {
                        try {
                            val resp = api.getMainPage(
                                page,
                                MainPageRequest(mp.name, mp.data, mp.horizontalImages)
                            )
                            resp?.items?.flatMap { it.list }.orEmpty()
                        } catch (e: Exception) {
                            Log.w(TAG, "Arabic bucket '${bucket.title}' p=$page failed on ${api.name}: ${e.message}")
                            emptyList()
                        }
                    }.orEmpty()
                }
            }.awaitAll().flatten()
        }

        val deduped = deduplicateItems(collected).take(MAX_ITEMS_PER_BUCKET)
        if (deduped.isEmpty()) return@withContext null

        HomePageList(bucket.title, deduped).also {
            bucketPageCache[cacheKey] = System.currentTimeMillis() to it
        }
    }

    private suspend fun findFastArabicApis(): List<MainAPI> = coroutineScope {
        val arApis = synchronized(apis) { apis.toList() }.filter { api ->
            api.hasMainPage &&
                api.mainPage.isNotEmpty() &&
                api.lang.equals("ar", ignoreCase = true) &&
                api.name != DiscoverProvider.NAME
        }
        if (arApis.isEmpty()) return@coroutineScope emptyList()
        arApis.map { api ->
            async { if (isFastNonCfProvider(api)) api else null }
        }.awaitAll().filterNotNull()
    }

    private fun isFastNonCfProvider(api: MainAPI): Boolean {
        val url = api.mainUrl
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return false
        }
        fastReachableCache[url]?.let { (ts, ok) ->
            if (System.currentTimeMillis() - ts < PROBE_TTL_MS) return ok
        }
        val ok = try {
            val client = app.baseClient.newBuilder()
                .connectTimeout(2_200, java.util.concurrent.TimeUnit.MILLISECONDS)
                .readTimeout(2_200, java.util.concurrent.TimeUnit.MILLISECONDS)
                .build()
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36")
                .build()
            client.newCall(req).execute().use { resp ->
                val server = resp.header("Server")?.lowercase(Locale.ROOT) ?: ""
                val isCfChallenge = (resp.code == 403 || resp.code == 503 || resp.code == 429) &&
                    (server.contains("cloudflare") || resp.header("cf-mitigated") != null)
                resp.isSuccessful && !isCfChallenge
            }
        } catch (_: Exception) {
            false
        }
        fastReachableCache[url] = System.currentTimeMillis() to ok
        return ok
    }

    private fun deduplicateItems(items: List<SearchResponse>): List<SearchResponse> {
        val seen = HashSet<String>()
        val out = ArrayList<SearchResponse>(items.size)
        for (item in items) {
            if (item.url.isBlank() || item.name.isBlank()) continue
            val norm = item.name.lowercase(Locale.ROOT)
                .replace(Regex("""[^\p{L}\p{N}]"""), "")
            val key = norm.ifBlank { item.url }
            if (seen.add(key)) {
                out.add(item)
            }
        }
        return out
    }
}
