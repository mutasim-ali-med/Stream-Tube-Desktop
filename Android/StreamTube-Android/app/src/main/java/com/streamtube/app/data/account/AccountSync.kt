package com.streamtube.app.data.account

import com.streamtube.app.data.FeedRepository
import com.streamtube.app.data.LibraryRepository
import com.streamtube.app.data.db.AppDatabase
import com.streamtube.app.data.prefs.K
import com.streamtube.app.data.prefs.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest

/** What one sync brought in; an error per part that failed. */
class SyncResult(
    val subscriptions: Int,
    val history: Int,
    val searches: Int,
    val errors: List<String>,
    val watchLater: Int = 0,
    val liked: Int = 0,
) {
    fun summary(): String {
        val parts = buildList {
            add("$subscriptions subscription${if (subscriptions == 1) "" else "s"}")
            add("$history new watched video${if (history == 1) "" else "s"}")
            if (watchLater > 0) add("$watchLater watch later")
            if (liked > 0) add("$liked liked")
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
    private val settings: SettingsRepository? = null,
) {
    private val lock = Mutex()
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _results = kotlinx.coroutines.flow.MutableSharedFlow<SyncResult>(extraBufferCapacity = 2)
    /** Every finished sync, for the app to report. */
    val results: kotlinx.coroutines.flow.SharedFlow<SyncResult> = _results

    @Volatile var lastSync = 0L
        private set

    @Volatile private var lastChannelHash: String? = null

    private fun currentChannelKey(): String = channelKey(
        web = account.web.value,
        webPageId = account.webPageId.value,
        tv = account.tv.value,
    )

    /** Syncs unless the last sync was within [maxAgeMs] for the active channel. */
    suspend fun syncIfStale(maxAgeMs: Long = 6 * 3600_000L): SyncResult? {
        val activeHash = channelKeyHash(currentChannelKey())
        val needsReplace = shouldReplaceForChannel(
            replace = false,
            activeHash = activeHash,
            lastInMemoryHash = lastChannelHash,
            persistedHash = settings?.current?.syncedChannelKey,
        )
        return if (!needsReplace && System.currentTimeMillis() - lastSync < maxAgeMs) null
        else sync(report = false, replace = needsReplace)
    }

    /** [report]: announce the result (a sync the user started, or a channel switch). */
    suspend fun sync(report: Boolean = true, replace: Boolean = false): SyncResult? {
        val startKey = currentChannelKey()
        if (startKey.isEmpty()) return null
        return lock.withLock {
            val key = currentChannelKey()
            if (key.isEmpty()) return@withLock null
            val keyHash = channelKeyHash(key)
            _running.value = true
            try {
                val shouldReplace = shouldReplaceForChannel(
                    replace = replace,
                    activeHash = keyHash,
                    lastInMemoryHash = lastChannelHash,
                    persistedHash = settings?.current?.syncedChannelKey,
                )
                val (subsRes, historyRes, searchesRes, watchLaterRes, likedRes) = coroutineScope {
                    val s = async { runCatchingNonCancel { account.subscribedChannels() } }
                    val h = async { runCatchingNonCancel { account.watchHistory() } }
                    val q = async { runCatchingNonCancel { account.searchHistory() } }
                    val wl = async { runCatchingNonCancel { account.watchLater() } }
                    val ll = async { runCatchingNonCancel { account.likedVideos() } }
                    arrayOf(s.await(), h.await(), q.await(), wl.await(), ll.await())
                }
                // Discard stale results if the user switched channels mid-fetch.
                if (currentChannelKey() != key) return@withLock null

                @Suppress("UNCHECKED_CAST")
                val subsTyped = subsRes as Result<List<com.streamtube.app.data.model.ChannelItem>>
                @Suppress("UNCHECKED_CAST")
                val historyTyped = historyRes as Result<List<com.streamtube.app.data.model.VideoItem>>
                @Suppress("UNCHECKED_CAST")
                val searchesTyped = searchesRes as Result<List<String>>
                @Suppress("UNCHECKED_CAST")
                val watchLaterTyped = watchLaterRes as Result<List<com.streamtube.app.data.model.VideoItem>>
                @Suppress("UNCHECKED_CAST")
                val likedTyped = likedRes as Result<List<com.streamtube.app.data.model.VideoItem>>

                val errors = ArrayList<String>()
                var subsOk = false
                val subs = subsTyped.map { channels ->
                    if (shouldReplace) {
                        library.replaceSubscriptions(channels)
                        feed?.lastRefresh = 0L
                    } else {
                        channels.forEach { library.subscribe(it) }
                    }
                    subsOk = true
                    channels.size
                }.onFailure { errors += "Subscriptions: ${it.message ?: "failed"}" }.getOrDefault(0)

                var historyOk = false
                val history = historyTyped.map { videos ->
                    val count = if (shouldReplace) library.replaceHistory(videos) else library.importHistory(videos)
                    historyOk = true
                    count
                }.onFailure { errors += "Watch history: ${it.message ?: "failed"}" }.getOrDefault(0)

                val watchLater = watchLaterTyped.map { videos ->
                    if (shouldReplace) library.replacePlaylist(AppDatabase.WATCH_LATER, videos)
                    else library.importPlaylist(AppDatabase.WATCH_LATER, videos)
                }.onFailure { errors += "Watch later: ${it.message ?: "failed"}" }.getOrDefault(0)

                val liked = likedTyped.map { videos ->
                    if (shouldReplace) library.replacePlaylist(AppDatabase.LIKED, videos)
                    else library.importPlaylist(AppDatabase.LIKED, videos)
                }.onFailure { errors += "Liked videos: ${it.message ?: "failed"}" }.getOrDefault(0)

                val searches = searchesTyped.map { queries ->
                    if (shouldReplace) library.replaceSearches(queries) else library.importSearches(queries)
                }.onFailure { errors += "Search history: ${it.message ?: "failed"}" }.getOrDefault(0)

                if (subsOk && historyOk) {
                    lastChannelHash = keyHash
                    settings?.set(K.syncedChannelKey, keyHash)
                }
                lastSync = System.currentTimeMillis()
                SyncResult(subs, history, searches, errors, watchLater = watchLater, liked = liked).also { if (report) _results.tryEmit(it) }
            } finally {
                _running.value = false
            }
        }
    }

    private inline fun <T> runCatchingNonCancel(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Result.failure(t)
    }

    companion object {
        fun channelKey(web: AccountInfo?, webPageId: String?, tv: AccountInfo?): String = when {
            web != null -> "web:${webPageId.orEmpty()}|${web.name}"
            tv != null -> "tv:${tv.handle.orEmpty()}|${tv.name}"
            else -> ""
        }

        /** Opaque 16-hex-char hash of [key] so persisted state never stores raw channel names or page IDs. */
        fun channelKeyHash(key: String): String {
            if (key.isBlank()) return ""
            val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }

        internal fun shouldReplaceForChannel(
            replace: Boolean,
            activeHash: String,
            lastInMemoryHash: String?,
            persistedHash: String?,
        ): Boolean {
            if (replace) return true
            if (activeHash.isEmpty()) return false
            val previous = lastInMemoryHash ?: persistedHash?.takeIf { it.isNotEmpty() }
            return previous != activeHash
        }
    }
}
