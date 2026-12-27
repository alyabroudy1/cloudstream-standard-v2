package com.lagradost.cloudstream3.ui.search

import android.os.SystemClock
import android.widget.Toast
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lagradost.cloudstream3.APIHolder.apis
import com.lagradost.cloudstream3.AcraApplication.Companion.getKey
import com.lagradost.cloudstream3.AcraApplication.Companion.getKeys
import com.lagradost.cloudstream3.AcraApplication.Companion.setKey
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.debugAssert
import com.lagradost.cloudstream3.mvvm.debugWarning
import com.lagradost.cloudstream3.mvvm.launchSafe
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.DataStoreHelper.currentAccount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger


data class ExpandableSearchList(
    var list: List<SearchResponse>, var currentPage: Int, var hasNext: Boolean,
)

data class SearchProgress(
    val completed: Int,
    val total: Int,
    val hasResults: Boolean,
    val isDone: Boolean,
)

const val SEARCH_HISTORY_KEY = "search_history"

/** URL prefix used by lazy search placeholder SearchResponses */
const val LAZY_SEARCH_PREFIX = "lazy://"

class SearchViewModel : ViewModel() {
    companion object {
        private const val EMIT_THROTTLE_MS = 160L
        /** Cap per-provider wait during parallel search so one dead host never hangs the spinner. */
        private const val PROVIDER_SEARCH_TIMEOUT_MS = 18_000L
    }

    private val _searchResponse: MutableLiveData<Resource<ExpandableSearchList>> =
        MutableLiveData()
    val searchResponse: LiveData<Resource<ExpandableSearchList>> get() = _searchResponse

    private val _currentSearch: MutableLiveData<Map<String, ExpandableSearchList>> =
        MutableLiveData()
    val currentSearch: LiveData<Map<String, ExpandableSearchList>> get() = _currentSearch

    private val _searchProgress: MutableLiveData<SearchProgress?> = MutableLiveData()
    val searchProgress: LiveData<SearchProgress?> get() = _searchProgress

    private val _lastResolvedProvider: MutableLiveData<String?> = MutableLiveData()
    val lastResolvedProvider: LiveData<String?> get() = _lastResolvedProvider

    /**
     * One-shot target provider name set ONLY when a user clicks a lazy placeholder and it
     * resolves with real items. Consumed by SearchFragment / QuickSearchFragment after
     * DiffUtil commits so the list scrolls to the resolved row and restores TV focus there.
     */
    private val pendingLazyFocusProvider = java.util.concurrent.atomic.AtomicReference<String?>(null)

    fun consumePendingLazyFocusProvider(): String? = pendingLazyFocusProvider.getAndSet(null)

    private val _currentHistory: MutableLiveData<List<SearchHistoryItem>> = MutableLiveData()
    val currentHistory: LiveData<List<SearchHistoryItem>> get() = _currentHistory

    private var repos = synchronized(apis) { apis.map { APIRepository(it) } }

    private val searchMapLock = Any()

    /**
     * Save which providers can be searched again and which search result page they are on.
     * Always mutated under [searchMapLock] and posted as an immutable snapshot copy so
     * parallel IO coroutines never race with RecyclerView DiffUtil on the main thread.
     */
    private val expandableSearches: LinkedHashMap<String, ExpandableSearchList> = linkedMapOf()

    /** Tracks providers that returned a lazy placeholder during search. Maps provider name → query. */
    private val lazyProviders: MutableMap<String, String> = mutableMapOf()

    /** Active per-provider lazy resolve jobs so duplicate taps are ignored and new searches cancel them. */
    private val activeLazyJobs: MutableMap<String, Job> = mutableMapOf()

    @Volatile
    private var lastEmitMs: Long = 0L

    var lastQuery: String? = null

    @Volatile
    private var currentSearchIndex = 0
    private var onGoingSearch: Job? = null

    private fun cancelActiveLazyJobs() {
        synchronized(searchMapLock) {
            activeLazyJobs.values.forEach { it.cancel() }
            activeLazyJobs.clear()
        }
    }

    private fun relevanceScore(title: String, queryLower: String, queryTokens: List<String>): Int {
        if (queryLower.isBlank()) return 0
        val t = title.trim().lowercase()
        if (t == queryLower) return 100
        if (t.startsWith(queryLower)) return 80
        if (t.contains(queryLower)) return 60
        if (queryTokens.isNotEmpty() && queryTokens.all { t.contains(it) }) return 40
        return 0
    }

    /**
     * Builds an immutable, DiffUtil-safe snapshot of non-empty provider results.
     * Ranks real result items and provider rows by relevance to [lastQuery] (exact/strong
     * matches first, preserving arrival order within each tier), followed by lazy placeholder
     * providers at the bottom.
     */
    private fun snapshotCurrentSearch(): Map<String, ExpandableSearchList> {
        val qLower = lastQuery?.trim()?.lowercase().orEmpty()
        val qTokens = qLower.split(Regex("""\s+""")).filter { it.length >= 2 }
        return synchronized(searchMapLock) {
            val realScored = mutableListOf<Triple<String, ExpandableSearchList, Int>>()
            val lazy = LinkedHashMap<String, ExpandableSearchList>()
            for ((name, value) in expandableSearches) {
                if (value.list.isEmpty()) continue
                val itemsCopy = value.list.toList()
                val isLazyOnly = itemsCopy.all { it.url.contains(LAZY_SEARCH_PREFIX) }
                if (isLazyOnly) {
                    lazy[name] = ExpandableSearchList(
                        list = itemsCopy,
                        currentPage = value.currentPage,
                        hasNext = value.hasNext
                    )
                } else {
                    val sortedItems = if (qLower.isNotBlank()) {
                        itemsCopy.sortedByDescending { relevanceScore(it.name, qLower, qTokens) }
                    } else itemsCopy
                    val bestScore = if (qLower.isNotBlank()) {
                        sortedItems.firstOrNull()?.let { relevanceScore(it.name, qLower, qTokens) } ?: 0
                    } else 0
                    val tier = when {
                        bestScore >= 80 -> 2
                        bestScore >= 40 -> 1
                        else -> 0
                    }
                    realScored.add(
                        Triple(
                            name,
                            ExpandableSearchList(
                                list = sortedItems,
                                currentPage = value.currentPage,
                                hasNext = value.hasNext
                            ),
                            tier
                        )
                    )
                }
            }
            // Stable sort by relevance tier so arrival order is preserved within each tier
            val orderedReal = realScored.sortedByDescending { it.third }
            LinkedHashMap<String, ExpandableSearchList>(orderedReal.size + lazy.size).apply {
                for ((name, list, _) in orderedReal) {
                    put(name, list)
                }
                putAll(lazy)
            }
        }
    }

    private fun postCurrentSearchSnapshot(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastEmitMs < EMIT_THROTTLE_MS) return
        lastEmitMs = now
        _currentSearch.postValue(snapshotCurrentSearch())
    }

    fun clearSearch() {
        currentSearchIndex++
        onGoingSearch?.cancel()
        cancelActiveLazyJobs()
        pendingLazyFocusProvider.set(null)
        synchronized(searchMapLock) {
            expandableSearches.clear()
            lazyProviders.clear()
        }
        _searchResponse.postValue(Resource.Success(ExpandableSearchList(emptyList(), 0, false)))
        _currentSearch.postValue(emptyMap())
        _searchProgress.postValue(null)
    }

    fun reloadRepos() {
        repos = synchronized(apis) { apis.map { APIRepository(it) } }
    }

    fun searchAndCancel(
        query: String,
        providersActive: Set<String> = setOf(),
        ignoreSettings: Boolean = false,
        isQuickSearch: Boolean = false,
    ) {
        currentSearchIndex++
        onGoingSearch?.cancel()
        cancelActiveLazyJobs()
        pendingLazyFocusProvider.set(null)
        onGoingSearch = search(query, providersActive, ignoreSettings, isQuickSearch)
    }

    fun updateHistory() = viewModelScope.launch {
        ioSafe {
            val items = getKeys("$currentAccount/$SEARCH_HISTORY_KEY")?.mapNotNull {
                getKey<SearchHistoryItem>(it)
            }?.sortedByDescending { it.searchedAt } ?: emptyList()
            _currentHistory.postValue(items)
        }
    }

    private val lock: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())

    // ExpandableHomepageList because the home adapter is reused in the search fragment
    suspend fun expandAndReturn(name: String): HomeViewModel.ExpandableHomepageList? {
        if (!lock.add(name)) return null
        try {
            val query = lastQuery ?: return null
            val repo = repos.find { it.name == name } ?: return null

            val currentSnapshot = synchronized(searchMapLock) { expandableSearches[name] } ?: return null
            debugAssert({ !currentSnapshot.hasNext }) {
                "Expand called when not needed"
            }

            val nextPage = currentSnapshot.currentPage + 1
            val next = repo.search(query, nextPage)
            val updated = synchronized(searchMapLock) {
                val entry = expandableSearches[name] ?: return@synchronized null
                if (next is Resource.Success) {
                    val nextValue = next.value
                    val existingUrls = entry.list.mapTo(HashSet()) { it.url }
                    val uniqueNew = nextValue.items.filter { existingUrls.add(it.url) }
                    if (uniqueNew.isNotEmpty()) {
                        entry.list = entry.list + uniqueNew
                        entry.currentPage = nextPage
                        entry.hasNext = nextValue.hasNext
                    } else {
                        // Provider returned no new unique items — stop paginating
                        entry.hasNext = false
                    }
                } else {
                    entry.hasNext = false
                }
                ExpandableSearchList(entry.list.toList(), entry.currentPage, entry.hasNext)
            } ?: return null

            val snapshot = snapshotCurrentSearch()
            _searchResponse.postValue(Resource.Success(bundleSearch(snapshot)))
            _currentSearch.postValue(snapshot)

            return HomeViewModel.ExpandableHomepageList(
                HomePageList(name, updated.list),
                updated.currentPage,
                updated.hasNext
            )
        } finally {
            lock.remove(name)
        }
    }

    private fun bundleSearch(lists: Map<String, ExpandableSearchList>): ExpandableSearchList {
        if (lists.isEmpty()) {
            return ExpandableSearchList(emptyList(), 0, false)
        }
        if (lists.size == 1) {
            return lists.values.first()
        }

        val list = ArrayList<SearchResponse>()
        val nestedList = lists.map { it.value.list }

        // Interleave top results from each provider so relevant matches surface near the top
        var index = 0
        while (true) {
            var added = 0
            for (sublist in nestedList) {
                if (sublist.size > index) {
                    list.add(sublist[index])
                    added++
                }
            }
            if (added == 0) break
            index++
        }

        return ExpandableSearchList(list, 1, false)
    }

    private fun search(
        query: String,
        providersActive: Set<String>,
        ignoreSettings: Boolean = false,
        isQuickSearch: Boolean = false,
    ) =
        viewModelScope.launchSafe {
            val currentIndex = currentSearchIndex
            if (query.length <= 1) {
                clearSearch()
                return@launchSafe
            }

            if (!isQuickSearch) {
                val key = query.hashCode().toString()
                setKey(
                    "$currentAccount/$SEARCH_HISTORY_KEY",
                    key,
                    SearchHistoryItem(
                        searchedAt = System.currentTimeMillis(),
                        searchText = query,
                        type = emptyList(),
                        key = key,
                    )
                )
            }

            _searchResponse.postValue(Resource.Loading())
            _currentSearch.postValue(emptyMap())
            synchronized(searchMapLock) {
                expandableSearches.clear()
                lazyProviders.clear()
            }
            lastEmitMs = 0L
            lastQuery = query

            withContext(Dispatchers.IO) {
                val activeRepos = repos.filter { a ->
                    (ignoreSettings || (providersActive.isEmpty() || providersActive.contains(a.name))) &&
                        (!isQuickSearch || a.hasQuickSearch)
                }
                val totalProviders = activeRepos.size
                val completedProviders = AtomicInteger(0)
                _searchProgress.postValue(SearchProgress(0, totalProviders, hasResults = false, isDone = totalProviders == 0))

                activeRepos.amap { a -> // Parallel with per-provider timeout
                    val search = withTimeoutOrNull(PROVIDER_SEARCH_TIMEOUT_MS) {
                        if (isQuickSearch) a.quickSearch(query) else a.search(query, 1)
                    }
                    if (currentSearchIndex != currentIndex) return@amap
                    if (search is Resource.Success) {
                        val searchValue = search.value
                        if (searchValue.items.isNotEmpty()) {
                            synchronized(searchMapLock) {
                                if (currentSearchIndex != currentIndex) return@amap
                                expandableSearches[a.name] =
                                    ExpandableSearchList(searchValue.items, 1, searchValue.hasNext)
                                if (searchValue.items.any { it.url.contains(LAZY_SEARCH_PREFIX) }) {
                                    lazyProviders[a.name] = query
                                    android.util.Log.d(
                                        "LazySearch",
                                        "SearchViewModel -> saved lazy provider: ${a.name} for query: $query"
                                    )
                                }
                            }
                            postCurrentSearchSnapshot(force = false)
                        }
                    }
                    val doneCount = completedProviders.incrementAndGet()
                    val anyResults = synchronized(searchMapLock) { expandableSearches.isNotEmpty() }
                    _searchProgress.postValue(
                        SearchProgress(doneCount, totalProviders, hasResults = anyResults, isDone = false)
                    )
                }

                if (currentSearchIndex != currentIndex) return@withContext

                val finalSnapshot = snapshotCurrentSearch()
                _currentSearch.postValue(finalSnapshot)
                _searchProgress.postValue(
                    SearchProgress(totalProviders, totalProviders, hasResults = finalSnapshot.isNotEmpty(), isDone = true)
                )
                _searchResponse.postValue(Resource.Success(bundleSearch(finalSnapshot)))
            }
        }

    /**
     * Resolves a lazy search placeholder: runs the FULL search (with CF WebView fallback)
     * for a single provider that was previously blocked by Cloudflare.
     *
     * Guarded by [currentSearchIndex] and deduplicated per provider so double-taps or stale
     * resolutions after starting a new search never corrupt current results.
     */
    fun resolveLazySearch(providerName: String, requestedQuery: String? = null) {
        val targetIndex = currentSearchIndex
        val existingJob = synchronized(searchMapLock) { activeLazyJobs[providerName] }
        if (existingJob?.isActive == true) {
            android.util.Log.d("LazySearch", "Already resolving '$providerName', ignoring duplicate tap")
            return
        }

        val job = viewModelScope.launchSafe {
            try {
                android.util.Log.d(
                    "LazySearch",
                    "SearchViewModel.resolveLazySearch called for provider='$providerName', requestedQuery='$requestedQuery'"
                )
                val query = requestedQuery?.takeIf { it.isNotBlank() }
                    ?: synchronized(searchMapLock) { lazyProviders.remove(providerName) }
                    ?: lastQuery
                if (query == null) {
                    android.util.Log.e("LazySearch", "SearchViewModel -> No query for '$providerName'")
                    return@launchSafe
                }
                synchronized(searchMapLock) { lazyProviders.remove(providerName) }

                val repo = repos.find { it.name == providerName }
                if (repo == null) {
                    android.util.Log.e("LazySearch", "SearchViewModel -> No repo found for '$providerName'")
                    return@launchSafe
                }

                _searchResponse.postValue(Resource.Loading())
                showToast("Searching $providerName...", Toast.LENGTH_SHORT)

                withContext(Dispatchers.IO) {
                    val search = try {
                        repo.search("LAZY_BYPASS:$query", 1)
                    } catch (e: Exception) {
                        Resource.Failure(false, e.message ?: "Failed lazy resolve")
                    }

                    // Discard if the user started a new search or cleared search while CF was running
                    if (currentSearchIndex != targetIndex) return@withContext

                    val resolvedItems = (search as? Resource.Success)?.value?.items.orEmpty()
                    synchronized(searchMapLock) {
                        if (currentSearchIndex != targetIndex) return@withContext
                        if (search is Resource.Success && resolvedItems.isNotEmpty()) {
                            expandableSearches[providerName] =
                                ExpandableSearchList(resolvedItems, 1, search.value.hasNext)
                            android.util.Log.d(
                                "LazySearch",
                                "SearchViewModel -> Resolved ${resolvedItems.size} items for '$providerName'"
                            )
                        } else {
                            // Remove placeholder cleanly instead of leaving an empty provider row
                            expandableSearches.remove(providerName)
                            android.util.Log.d(
                                "LazySearch",
                                "SearchViewModel -> No items for '$providerName' ($search), removing placeholder"
                            )
                        }
                    }

                    if (resolvedItems.isEmpty()) {
                        showToast("No results from $providerName", Toast.LENGTH_SHORT)
                    }

                    val snapshot = snapshotCurrentSearch()
                    if (resolvedItems.isNotEmpty()) {
                        pendingLazyFocusProvider.set(providerName)
                        _lastResolvedProvider.postValue(providerName)
                    }
                    _currentSearch.postValue(snapshot)
                    _searchResponse.postValue(Resource.Success(bundleSearch(snapshot)))
                }
            } finally {
                synchronized(searchMapLock) {
                    activeLazyJobs.remove(providerName)
                }
            }
        }

        synchronized(searchMapLock) {
            activeLazyJobs[providerName] = job
        }
    }
}
