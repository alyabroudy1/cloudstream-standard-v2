package com.lagradost.cloudstream3.ui.discover

import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject

/**
 * Built-in virtual "Discover" provider (never injected into [com.lagradost.cloudstream3.APIHolder.apis]
 * so it never disturbs normal external CloudStream providers or global search).
 *
 * Works seamlessly on Phone Home, Android TV Home, and the Smart TV Web App with full
 * per-section pagination (`page = 1, 2, 3...`) for both Global and Arabic content heads!
 */
class DiscoverProvider : MainAPI() {

    companion object {
        const val NAME = "Discover"
        private const val META_PREFIX = "https://v3-cinemeta.strem.io/meta/"
        private val META_URL_REGEX = Regex("""/meta/(movie|series)/([^/?#.]+)""", RegexOption.IGNORE_CASE)
        val instance: DiscoverProvider by lazy { DiscoverProvider() }

        fun isDiscoverUrl(url: String?): Boolean =
            url != null && url.startsWith(META_PREFIX, ignoreCase = true)
    }

    override var name = NAME
    override var mainUrl = "https://v3-cinemeta.strem.io"
    override var lang = "ar"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "global/movie/top" to "Trending Movies • الأكثر رواجاً",
        "global/series/top" to "Popular Series • أشهر المسلسلات",
        "arabic/movies" to "أفلام عربية • Arabic Movies",
        "arabic/series" to "مسلسلات عربية • Arabic Series",
        "arabic/ramadan" to "مسلسلات رمضان • Ramadan",
        "arabic/turkish" to "مسلسلات تركية • Turkish",
        "arabic/anime" to "أنمي مترجم • Anime",
        "global/movie/year/2026" to "2026 New Movies • جديد الأفلام",
        "global/movie/imdbRating" to "Top Rated Movies • الأعلى تقييماً",
        "global/series/imdbRating" to "Top Rated Series • مسلسلات الأعلى تقييماً",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val data = request.data
        if (data.startsWith("arabic/")) {
            val list = DiscoverArabicAggregator.fetchBucket(data, page)
            return newHomePageResponse(
                listOfNotNull(list),
                hasNext = list != null && list.list.isNotEmpty()
            )
        }
        val parts = data.removePrefix("global/").split("/")
        val type = parts.getOrNull(0) ?: "movie"
        val catalogId = parts.getOrNull(1) ?: "top"
        val genre = parts.getOrNull(2)
        val items = DiscoverCatalogClient.fetchCatalog(type, catalogId, page, genre)
        val responses = items.map { toSearchResponse(it) }
        val homeList = if (responses.isEmpty()) emptyList() else listOf(HomePageList(request.name, responses))
        return newHomePageResponse(homeList, hasNext = responses.isNotEmpty())
    }

    override suspend fun search(query: String, page: Int): SearchResponseList = coroutineScope {
        if (page > 1) return@coroutineScope newSearchResponseList(emptyList(), hasNext = false)
        val movies = async { DiscoverCatalogClient.searchCatalog("movie", query) }
        val series = async { DiscoverCatalogClient.searchCatalog("series", query) }
        val all = (movies.await() + series.await()).map { toSearchResponse(it) }
        newSearchResponseList(all, hasNext = false)
    }

    override suspend fun load(url: String): LoadResponse? {
        val match = META_URL_REGEX.find(url) ?: return null
        val type = match.groupValues[1].lowercase()
        val imdbId = match.groupValues[2]

        val meta = DiscoverCatalogClient.fetchMeta(type, imdbId) ?: return null
        val trailerUrl = meta.trailerYoutubeId?.let { "https://www.youtube.com/watch?v=$it" }

        return if (type == "series") {
            val eps = meta.episodes.map { ep ->
                val payload = JSONObject().apply {
                    put("title", meta.name)
                    meta.year?.let { put("year", it) }
                    put("isSeries", true)
                    put("season", ep.season)
                    put("episode", ep.episode)
                }.toString()
                newEpisode(payload) {
                    this.name = ep.title
                    this.season = ep.season
                    this.episode = ep.episode
                    this.description = ep.overview
                    this.posterUrl = ep.thumbnail ?: meta.background ?: meta.poster
                }
            }
            newTvSeriesLoadResponse(meta.name, url, TvType.TvSeries, eps) {
                this.posterUrl = meta.poster
                this.backgroundPosterUrl = meta.background ?: meta.poster
                this.plot = meta.description
                this.year = meta.year
                this.tags = meta.genres
                this.score = meta.rating?.let { Score.from10(it) }
                if (meta.cast.isNotEmpty()) {
                    this.actors = meta.cast.map { ActorData(Actor(it)) }
                }
                if (!trailerUrl.isNullOrBlank()) addTrailer(trailerUrl)
            }
        } else {
            val payload = JSONObject().apply {
                put("title", meta.name)
                meta.year?.let { put("year", it) }
                put("isSeries", false)
            }.toString()
            newMovieLoadResponse(meta.name, url, TvType.Movie, payload) {
                this.posterUrl = meta.poster
                this.backgroundPosterUrl = meta.background ?: meta.poster
                this.plot = meta.description
                this.year = meta.year
                this.tags = meta.genres
                this.score = meta.rating?.let { Score.from10(it) }
                if (meta.cast.isNotEmpty()) {
                    this.actors = meta.cast.map { ActorData(Actor(it)) }
                }
                if (!trailerUrl.isNullOrBlank()) addTrailer(trailerUrl)
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val obj = try {
            JSONObject(data)
        } catch (_: Exception) {
            return false
        }
        val title = obj.optString("title").ifBlank { return false }
        val year = obj.optInt("year", 0).takeIf { it > 1900 }
        val isSeries = obj.optBoolean("isSeries", false)
        val season = obj.optInt("season", 0).takeIf { it > 0 }
        val episode = obj.optInt("episode", 0).takeIf { it > 0 }

        return CrossProviderResolver.resolveLinks(
            req = CrossProviderResolver.ResolveRequest(
                title = title,
                year = year,
                isSeries = isSeries,
                season = season,
                episode = episode,
            ),
            isCasting = isCasting,
            subtitleCallback = subtitleCallback,
            callback = callback,
        )
    }

    private fun toSearchResponse(item: DiscoverCatalogClient.CatalogItem): SearchResponse {
        val itemUrl = "$META_PREFIX${item.type}/${item.id}.json"
        return if (item.type == "series") {
            newTvSeriesSearchResponse(item.name, itemUrl, TvType.TvSeries) {
                this.posterUrl = item.poster
                this.year = item.year
                this.score = item.rating?.let { Score.from10(it) }
            }
        } else {
            newMovieSearchResponse(item.name, itemUrl, TvType.Movie) {
                this.posterUrl = item.poster
                this.year = item.year
                this.score = item.rating?.let { Score.from10(it) }
            }
        }
    }
}
