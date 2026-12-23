package com.lagradost.cloudstream3.ui.search

import android.widget.Toast
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.AcraApplication.Companion.setKey
import com.lagradost.cloudstream3.CommonActivity.activity
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.download.DOWNLOAD_ACTION_PLAY_FILE
import com.lagradost.cloudstream3.ui.download.DownloadButtonSetup.handleDownloadClick
import com.lagradost.cloudstream3.ui.download.DownloadClickEvent
import com.lagradost.cloudstream3.ui.result.START_ACTION_LOAD_EP
import com.lagradost.cloudstream3.utils.AppContextUtils.loadResult
import com.lagradost.cloudstream3.utils.AppContextUtils.loadSearchResult
import com.lagradost.cloudstream3.utils.AppContextUtils.handleDirectPlay
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.VideoDownloadHelper
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModelProvider
import com.lagradost.cloudstream3.ui.search.LAZY_SEARCH_PREFIX

object SearchHelper {
    fun handleSearchClickCallback(
        callback: SearchClickCallback,
        searchViewModelOverride: SearchViewModel? = null
    ) {
        val card = callback.card
        android.util.Log.d("LazySearch", "SearchHelper.handleSearchClickCallback -> action=${callback.action}, card.url=${card.url}")
        when (callback.action) {
            SEARCH_ACTION_LOAD -> {
                // Intercept lazy search placeholder clicks
                if (card.url.contains(LAZY_SEARCH_PREFIX)) {
                    // Placeholder URL is "<prefix><providerName>?q=<urlencoded query>". The query is
                    // carried here rather than looked up in SearchViewModel, because the ViewModel
                    // that ran the search is not necessarily the one resolved below: quick search
                    // scopes its ViewModel to the fragment, this resolves the activity-scoped one.
                    fun decode(value: String): String? = try {
                        java.net.URLDecoder.decode(value, "UTF-8")
                    } catch (e: Exception) {
                        null
                    }

                    val payload = card.url.substringAfter(LAZY_SEARCH_PREFIX)
                    // Both segments are percent-encoded by the provider; a provider name can be
                    // non-ASCII, so decode rather than comparing the raw segment.
                    val rawProvider = payload.substringBefore("?")
                    val providerName = decode(rawProvider) ?: rawProvider
                    val query = payload.substringAfter("?q=", "")
                        .takeIf { it.isNotBlank() }
                        ?.let { decode(it) }
                    android.util.Log.d("LazySearch", "SearchHelper intercepted lazy URL. providerName='$providerName', query='$query'")
                    val vm = searchViewModelOverride ?: (activity as? FragmentActivity)?.let { act ->
                        ViewModelProvider(act)[SearchViewModel::class.java]
                    }
                    if (vm != null) {
                        android.util.Log.d("LazySearch", "SearchHelper found ViewModel. Calling resolveLazySearch...")
                        vm.resolveLazySearch(providerName, query)
                    } else {
                        android.util.Log.e("LazySearch", "SearchHelper failed to get ViewModel. activity=$activity")
                    }
                    return
                }
                
                android.util.Log.d("LazySearch", "SearchHelper passing normal URL to loadSearchResult...")
                // Direct play for live/IPTV items — bypass the details page only on TV
                if ((card.type == TvType.Live || card.url.contains(".m3u8")) &&
                    com.lagradost.cloudstream3.ui.settings.Globals.isLayout(com.lagradost.cloudstream3.ui.settings.Globals.TV)
                ) {
                    android.util.Log.d("LazySearch", "SearchHelper detected Live Stream on TV. Invoking handleDirectPlay...")
                    handleDirectPlay(card)
                } else {
                    loadSearchResult(card)
                }
            }

            SEARCH_ACTION_PLAY_FILE -> {
                if (card is DataStoreHelper.ResumeWatchingResult) {
                    val id = card.id
                    if (id == null) {
                        showToast(R.string.error_invalid_id, Toast.LENGTH_SHORT)
                    } else {
                        if (card.isFromDownload) {
                            handleDownloadClick(
                                DownloadClickEvent(
                                    DOWNLOAD_ACTION_PLAY_FILE,
                                    VideoDownloadHelper.DownloadEpisodeCached(
                                        name = card.name,
                                        poster = card.posterUrl,
                                        episode = card.episode ?: 0,
                                        season = card.season,
                                        id = id,
                                        parentId = card.parentId ?: return,
                                        score = null,
                                        description = null,
                                        cacheTime = System.currentTimeMillis(),
                                    )
                                )
                            )
                        } else {
                            loadSearchResult(card, START_ACTION_LOAD_EP, id)
                        }
                    }
                } else {
                    handleSearchClickCallback(
                        SearchClickCallback(SEARCH_ACTION_LOAD, callback.view, -1, callback.card)
                    )
                }
            }

            SEARCH_ACTION_SHOW_METADATA -> {
                (activity as? MainActivity?)?.apply {
                    loadPopup(callback.card)
                } ?: kotlin.run {
                    showToast(callback.card.name, Toast.LENGTH_SHORT)
                }
            }
        }
    }

    /**
     * Direct play for TvType.Live items (e.g., IPTV channels).
     *
     * 1. Stores a [DownloadHeaderCached] entry so the item appears in
     *    continue watching with proper name and poster.
     * 2. Navigates to the result page with START_ACTION_LOAD_EP to
     *    trigger immediate playback.
     *
     * Falls back to normal details page if the provider isn't found.
     */
    private fun handleDirectPlay(card: com.lagradost.cloudstream3.SearchResponse) {
        val parentId = card.id ?: card.url.hashCode()

        // Store header cache so continue watching shows name + poster
        setKey(
            DOWNLOAD_HEADER_CACHE,
            parentId.toString(),
            VideoDownloadHelper.DownloadHeaderCached(
                apiName = card.apiName,
                url = card.url,
                type = card.type ?: TvType.Live,
                name = card.name,
                poster = card.posterUrl,
                cacheTime = System.currentTimeMillis(),
                id = parentId
            )
        )

        activity?.handleDirectPlay(card)
    }
}