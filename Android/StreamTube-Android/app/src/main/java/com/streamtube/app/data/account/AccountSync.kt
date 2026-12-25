package com.streamtube.app.data.account

import com.streamtube.app.data.FeedRepository
import com.streamtube.app.data.LibraryRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What one sync brought in; an error per part that failed. */
class SyncResult(
    val subscriptions: Int,
    val history: Int,
    val searches: Int,
    val errors: List<String>,
) {
    fun summary(): String {
        val parts = buildList {
            add("$subscriptions subscription${if (subscriptions == 1) "" else "s"}")
            add("$history new watched video${if (history == 1) "" else "s"}")
            add("$searches new search${if (searches == 1) "" else "es"}")
        }
        val head = "Synced " + parts.joinToString(", ")
        return if (errors.isEmpty()) head else "$head. ${errors.first()}"
    }
}

/**
 * Brings the signed-in account's subscriptions, watch history and search history into the
 * local library, which is what Home, History and Search read from.
 */
class AccountSync(
    private val account: AccountRepository,
    private val library: LibraryRepository,
    private val feed: FeedRepository? = null,
) {
    private val lock = Mutex()
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _results = kotlinx.coroutines.flow.MutableSharedFlow<SyncResult>(extraBufferCapacity = 2)
    /** Every finished sync, for the app to report. */
    val results: kotlinx.coroutines.flow.SharedFlow<SyncResult> = _results

    @Volatile var lastSync = 0L
        private set

    @Volatile private var lastChannelKey: String? = null

    private fun currentChannelKey(): String = listOf(
        account.webPageId.value.orEmpty(),
        account.web.value?.name.orEmpty(),
        account.tv.value?.handle.orEmpty(),
        account.tv.value?.name.orEmpty(),
    ).joinToString("|")

    /** Syncs unless the last sync was within [maxAgeMs]. */
    suspend fun syncIfStale(maxAgeMs: Long = 6 * 3600_000L): SyncResult? =
        if (System.currentTimeMillis() - lastSync < maxAgeMs) null else sync(report = false)

    /** [report]: announce the result (a sync the user started, or the first after signing in). */
    suspend fun sync(report: Boolean = true, replace: Boolean = false): SyncResult? {
        if (!account.signedIn) return null
        return lock.withLock {
            _running.value = true
            try {
                val key = currentChannelKey()
                val shouldReplace = replace || (lastChannelKey != null && lastChannelKey != key)
                val errors = ArrayList<String>()
                var subsOk = false
                val subs = runCatching {
                    val channels = account.subscribedChannels()
                    if (shouldReplace) {
                        library.replaceSubscriptions(channels)
                        feed?.lastRefresh = 0L
                    } else {
                        channels.forEach { library.subscribe(it) }
                    }
                    subsOk = true
                    channels.size
                }.onFailure { errors += "Subscriptions: ${it.message ?: "failed"}" }.getOrDefault(0)
                val history = runCatching {
                    val videos = account.watchHistory()
                    if (shouldReplace) library.replaceHistory(videos) else library.importHistory(videos)
                }.onFailure { errors += "Watch history: ${it.message ?: "failed"}" }.getOrDefault(0)
                val searches = runCatching {
                    val queries = account.searchHistory()
                    if (shouldReplace) library.replaceSearches(queries) else library.importSearches(queries)
                }.onFailure { errors += "Search history: ${it.message ?: "failed"}" }.getOrDefault(0)
                if (subsOk) lastChannelKey = key
                lastSync = System.currentTimeMillis()
                SyncResult(subs, history, searches, errors).also { if (report) _results.tryEmit(it) }
            } finally {
                _running.value = false
            }
        }
    }
}
