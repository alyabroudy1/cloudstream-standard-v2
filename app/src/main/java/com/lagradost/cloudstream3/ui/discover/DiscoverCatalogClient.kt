package com.lagradost.cloudstream3.ui.discover

import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Lightweight, zero-API-key metadata client backed by Cinemeta (v3-cinemeta.strem.io).
 * Provides Trending/Top-Rated Movies & Series, HD posters/backdrops, IMDb ratings,
 * cast, synopsis, YouTube trailers, and season/episode lists with in-memory TTL caching.
 */
object DiscoverCatalogClient {

    private const val TAG = "DiscoverCatalog"
    private const val BASE = "https://v3-cinemeta.strem.io"
    private const val CATALOG_TTL_MS = 6 * 60 * 60 * 1000L // 6 hours
    private const val META_TTL_MS = 60 * 60 * 1000L        // 1 hour

    data class CatalogItem(
        val id: String,
        val type: String, // "movie" | "series"
        val name: String,
        val poster: String?,
        val year: Int?,
        val rating: Double?,
    )

    data class MetaEpisode(
        val id: String,
        val title: String,
        val season: Int,
        val episode: Int,
        val overview: String?,
        val thumbnail: String?,
    )

    data class MetaDetails(
        val id: String,
        val type: String,
        val name: String,
        val poster: String?,
        val background: String?,
        val description: String?,
        val year: Int?,
        val rating: Double?,
        val genres: List<String>,
        val cast: List<String>,
        val trailerYoutubeId: String?,
        val episodes: List<MetaEpisode>,
    )

    private val catalogCache = ConcurrentHashMap<String, Pair<Long, List<CatalogItem>>>()
    private val metaCache = ConcurrentHashMap<String, Pair<Long, MetaDetails>>()

    suspend fun fetchCatalog(type: String, catalogId: String, page: Int = 1, genre: String? = null): List<CatalogItem> {
        val skip = ((page - 1).coerceAtLeast(0)) * 25
        val key = "$type/$catalogId/${genre.orEmpty()}/$skip"
        catalogCache[key]?.let { (ts, items) ->
            if (System.currentTimeMillis() - ts < CATALOG_TTL_MS && items.isNotEmpty()) {
                return items
            }
        }

        val extras = buildList {
            if (!genre.isNullOrBlank()) add("genre=${URLEncoder.encode(genre, "UTF-8")}")
            if (skip > 0) add("skip=$skip")
        }
        val url = if (extras.isNotEmpty()) {
            "$BASE/catalog/$type/$catalogId/${extras.joinToString("&")}.json"
        } else {
            "$BASE/catalog/$type/$catalogId.json"
        }

        return try {
            val text = app.get(url, timeout = 12).text
            val items = parseCatalogItems(text, type)
            if (items.isNotEmpty()) {
                catalogCache[key] = System.currentTimeMillis() to items
            }
            items
        } catch (e: Exception) {
            Log.w(TAG, "Catalog fetch failed ($url): ${e.message}")
            emptyList()
        }
    }

    suspend fun searchCatalog(type: String, query: String): List<CatalogItem> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8")
        val url = "$BASE/catalog/$type/top/search=$encoded.json"
        return try {
            val text = app.get(url, timeout = 10).text
            parseCatalogItems(text, type)
        } catch (e: Exception) {
            Log.w(TAG, "Catalog search failed ($url): ${e.message}")
            emptyList()
        }
    }

    suspend fun fetchMeta(type: String, imdbId: String): MetaDetails? {
        val key = "$type/$imdbId"
        metaCache[key]?.let { (ts, meta) ->
            if (System.currentTimeMillis() - ts < META_TTL_MS) return meta
        }

        val url = "$BASE/meta/$type/$imdbId.json"
        return try {
            val text = app.get(url, timeout = 12).text
            val root = JSONObject(text)
            val m = root.optJSONObject("meta") ?: return null
            val name = m.optString("name").ifBlank { return null }
            val poster = m.optString("poster").takeIf { it.startsWith("http") }
            val background = m.optString("background").takeIf { it.startsWith("http") }
            val desc = m.optString("description").takeIf { it.isNotBlank() }
            val year = parseYear(m.optString("releaseInfo").ifBlank { m.optString("year") })
            val rating = m.optString("imdbRating").toDoubleOrNull()

            val genres = mutableListOf<String>()
            m.optJSONArray("genres")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optString(i).takeIf { it.isNotBlank() }?.let { genres.add(it) }
                }
            }

            val cast = mutableListOf<String>()
            m.optJSONArray("cast")?.let { arr ->
                for (i in 0 until minOf(arr.length(), 10)) {
                    arr.optString(i).takeIf { it.isNotBlank() }?.let { cast.add(it) }
                }
            }

            var trailerId: String? = null
            m.optJSONArray("trailers")?.let { arr ->
                if (arr.length() > 0) {
                    trailerId = arr.optJSONObject(0)?.optString("source")?.takeIf { it.isNotBlank() }
                }
            }

            val episodes = mutableListOf<MetaEpisode>()
            m.optJSONArray("videos")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val v = arr.optJSONObject(i) ?: continue
                    val season = v.optInt("season", 0)
                    val ep = v.optInt("episode", v.optInt("number", 0))
                    if (season <= 0 || ep <= 0) continue // skip specials (season 0)
                    episodes.add(
                        MetaEpisode(
                            id = v.optString("id"),
                            title = v.optString("title").ifBlank { v.optString("name").ifBlank { "Episode $ep" } },
                            season = season,
                            episode = ep,
                            overview = v.optString("overview").takeIf { it.isNotBlank() },
                            thumbnail = v.optString("thumbnail").takeIf { it.startsWith("http") },
                        )
                    )
                }
            }
            episodes.sortWith(compareBy<MetaEpisode> { it.season }.thenBy { it.episode })

            MetaDetails(
                id = imdbId,
                type = type,
                name = name,
                poster = poster,
                background = background,
                description = desc,
                year = year,
                rating = rating,
                genres = genres,
                cast = cast,
                trailerYoutubeId = trailerId,
                episodes = episodes,
            ).also {
                metaCache[key] = System.currentTimeMillis() to it
            }
        } catch (e: Exception) {
            Log.w(TAG, "Meta fetch failed ($url): ${e.message}")
            null
        }
    }

    private fun parseCatalogItems(rawJson: String, fallbackType: String): List<CatalogItem> {
        val root = JSONObject(rawJson)
        val metas = root.optJSONArray("metas") ?: return emptyList()
        val out = ArrayList<CatalogItem>(minOf(metas.length(), 30))
        for (i in 0 until minOf(metas.length(), 30)) {
            val obj = metas.optJSONObject(i) ?: continue
            val id = obj.optString("id").ifBlank { continue }
            val name = obj.optString("name").ifBlank { continue }
            val type = obj.optString("type").ifBlank { fallbackType }
            val poster = obj.optString("poster").takeIf { it.startsWith("http") }
            val year = parseYear(obj.optString("releaseInfo").ifBlank { obj.optString("year") })
            val rating = obj.optString("imdbRating").toDoubleOrNull()
            out.add(CatalogItem(id, type, name, poster, year, rating))
        }
        return out
    }

    private fun parseYear(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        return Regex("""(19|20)\d{2}""").find(raw)?.value?.toIntOrNull()
    }
}
