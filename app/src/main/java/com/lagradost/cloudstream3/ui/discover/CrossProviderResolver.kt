package com.lagradost.cloudstream3.ui.discover

import com.lagradost.api.Log
import com.lagradost.cloudstream3.APIHolder.apis
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * Resolves watch links for a [DiscoverProvider] title by searching the user's installed
 * CloudStream providers in parallel, picking the top matching sources, and delegating
 * to each provider's normal [APIRepository.load] + [APIRepository.loadLinks] pipeline
 * (without modifying or interfering with any provider).
 */
object CrossProviderResolver {

    private const val TAG = "CrossProviderResolver"
    private const val LAZY_PREFIX = "LAZY_SEARCH_TRIGGER|"
    private const val MAX_PROVIDERS_TO_LOAD = 4

    data class ResolveRequest(
        val title: String,
        val year: Int?,
        val isSeries: Boolean,
        val season: Int?,
        val episode: Int?,
    )

    suspend fun resolveLinks(
        req: ResolveRequest,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        val targetTypes = if (req.isSeries) {
            setOf(TvType.TvSeries, TvType.Anime, TvType.AsianDrama, TvType.Cartoon)
        } else {
            setOf(TvType.Movie, TvType.AnimeMovie, TvType.Documentary, TvType.Cartoon)
        }

        val candidateApis = synchronized(apis) { apis.toList() }.filter { api ->
            api.name != DiscoverProvider.NAME &&
                api.name != APIRepository.noneApi.name &&
                api.name != APIRepository.randomApi.name &&
                api.supportedTypes.any { it in targetTypes }
        }
        if (candidateApis.isEmpty()) return@withContext false

        val normalizedQuery = normalize(req.title)
        val queryTokens = normalizedQuery.split(" ").filter { it.length >= 2 }

        // Step 1: Search installed providers in parallel (8s timeout each)
        val matchedHits = coroutineScope {
            candidateApis.map { api ->
                async {
                    try {
                        val res = withTimeoutOrNull(8_000L) {
                            APIRepository(api).search(req.title, 1)
                        }
                        val items = (res as? Resource.Success)?.value?.items.orEmpty()
                            .filter { !it.url.contains(LAZY_PREFIX) }
                        val best = items.maxByOrNull { scoreMatch(it.name, normalizedQuery, queryTokens, req.year) }
                            ?: return@async null
                        val score = scoreMatch(best.name, normalizedQuery, queryTokens, req.year)
                        if (score < 45) return@async null
                        Triple(api, best.url, score)
                    } catch (_: Exception) {
                        null
                    }
                }
            }.awaitAll().filterNotNull()
        }.sortedByDescending { it.third }.take(MAX_PROVIDERS_TO_LOAD)

        Log.d(TAG, "Matched ${matchedHits.size} providers for '${req.title}': ${matchedHits.map { "${it.first.name}(${it.third})" }}")
        if (matchedHits.isEmpty()) return@withContext false

        // Step 2: Load details + watch links from the top matching providers in parallel
        var anyFound = false
        coroutineScope {
            matchedHits.map { (api, hitUrl, _) ->
                async {
                    withTimeoutOrNull(20_000L) {
                        try {
                            val repo = APIRepository(api)
                            val loadRes = repo.load(hitUrl)
                            val loaded = (loadRes as? Resource.Success)?.value ?: return@withTimeoutOrNull

                            val epData: String? = when {
                                !req.isSeries && loaded is MovieLoadResponse -> loaded.dataUrl
                                req.isSeries && loaded is TvSeriesLoadResponse ->
                                    findMatchingEpisode(loaded.episodes, req.season, req.episode)?.data
                                req.isSeries && loaded is AnimeLoadResponse -> {
                                    val allEps = loaded.episodes.values.flatten()
                                    findMatchingEpisode(allEps, req.season, req.episode)?.data
                                }
                                loaded is MovieLoadResponse -> loaded.dataUrl
                                else -> null
                            }

                            if (epData.isNullOrBlank()) return@withTimeoutOrNull

                            repo.loadLinks(
                                data = epData,
                                isCasting = isCasting,
                                fallbackPageUrl = loaded.url,
                                subtitleCallback = subtitleCallback,
                                callback = { link ->
                                    anyFound = true
                                    callback(link)
                                }
                            )
                        } catch (e: Exception) {
                            Log.w(TAG, "Provider ${api.name} resolve failed: ${e.message}")
                        }
                    }
                }
            }.awaitAll()
        }

        anyFound
    }

    private fun findMatchingEpisode(episodes: List<Episode>, targetSeason: Int?, targetEp: Int?): Episode? {
        if (episodes.isEmpty()) return null
        if (targetEp == null) return episodes.firstOrNull()
        // 1. Exact season + episode match
        if (targetSeason != null) {
            episodes.firstOrNull { it.season == targetSeason && it.episode == targetEp }?.let { return it }
        }
        // 2. Episode number match (for single-season or unnumbered-season providers)
        episodes.firstOrNull { it.episode == targetEp }?.let { return it }
        // 3. Fallback by 1-based index if season 1
        if (targetSeason == null || targetSeason == 1) {
            return episodes.getOrNull(targetEp - 1)
        }
        return null
    }

    private fun normalize(raw: String): String {
        return raw.lowercase(Locale.ROOT)
            .replace(Regex("""[^\p{L}\p{N}\s]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun scoreMatch(candidateRaw: String, qNorm: String, qTokens: List<String>, targetYear: Int?): Int {
        val cNorm = normalize(candidateRaw)
        if (cNorm.isBlank() || qNorm.isBlank()) return 0
        var score = when {
            cNorm == qNorm -> 100
            cNorm.contains(qNorm) -> 80
            qNorm.contains(cNorm) && cNorm.length >= 4 -> 65
            else -> {
                if (qTokens.isEmpty()) 0
                else {
                    val matched = qTokens.count { cNorm.contains(it) }
                    (matched * 60) / qTokens.size
                }
            }
        }
        if (targetYear != null && candidateRaw.contains(targetYear.toString())) {
            score += 15
        }
        return score
    }
}
