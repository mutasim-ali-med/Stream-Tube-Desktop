package com.streamtube.app.data

import com.streamtube.app.data.account.AccountRepository
import com.streamtube.app.data.db.AppDatabase
import com.streamtube.app.data.db.FeedVideo
import com.streamtube.app.data.db.Subscription
import com.streamtube.app.data.innertube.YouTubeWeb
import com.streamtube.app.data.model.VideoItem
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Builds the subscription feed from the signed-in account's `FEsubscriptions` feed when possible,
 * or each channel's Videos tab (`channelVideos`), falling back to RSS ([PersonalFeed] builds Home).
 */
class FeedRepository(
    private val db: AppDatabase,
    private val yt: YouTubeRepository,
    private val account: AccountRepository? = null,
    private val channelVideos: suspend (String) -> List<VideoItem> = { YouTubeWeb.channelVideos(it) },
) {
    private val refreshLock = Mutex()

    val feed: Flow<List<VideoItem>> = combine(db.feed().feed(), db.subscriptions().all()) { feed, subs ->
        val avatars = subs.associate { it.channelUrl to it.avatar }
        feed.filter { it.channelUrl in avatars }.map { it.toVideo(avatars[it.channelUrl]) }
    }

    /** When the feed was last refreshed in this process, so tabs don't refetch on every visit. */
    @Volatile var lastRefresh = 0L

    /** Refreshes if the feed is stale or recent non-Short rows are missing durations. */
    suspend fun refreshIfNeeded(maxAgeMs: Long = 30 * 60_000L): Int {
        if (db.subscriptions().list().isEmpty()) return 0
        val stale = lastRefresh == 0L || System.currentTimeMillis() - lastRefresh > maxAgeMs
        val missingDurations = !stale && db.feed().latest(40).any { !it.isShort && it.durationSec <= 0L }
        return if (stale || missingDurations) refresh() else 0
    }

    /** Refreshes every subscribed channel, [parallel] at a time. Returns the number that failed. */
    suspend fun refresh(onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): Int = refreshLock.withLock {
        coroutineScope {
            val subs = db.subscriptions().list()
            val now = System.currentTimeMillis()
            if (subs.isEmpty()) {
                db.feed().pruneUnsubscribed()
                lastRefresh = now
                onProgress(0, 0)
                return@coroutineScope 0
            }
            val existingById = db.feed().latest(600).associateBy { it.videoId }

            if (account?.signedIn == true) {
                onProgress(0, 1)
                val remote = runCatching { account.subscriptionsFeed(maxPages = 4) }.getOrNull().orEmpty()
                val mapped = mapAccountFeed(remote, subs, existingById, now)
                if (mapped.isNotEmpty()) {
                    db.feed().upsert(mapped)
                    if (mapped.any { it.durationSec > 0L }) db.feed().pruneMissingDurations()
                    db.feed().pruneUnsubscribed()
                    db.feed().pruneOlderThan(now - 120L * 86_400_000)
                    lastRefresh = now
                    onProgress(1, 1)
                    return@coroutineScope 0
                }
            }

            val gate = Semaphore(8)
            val done = AtomicInteger()
            val failed = AtomicInteger()
            onProgress(0, subs.size)
            subs.map { sub ->
                async {
                    gate.withPermit {
                        val fromWeb = runCatching { channelVideos(sub.channelId) }.getOrNull()?.takeIf { it.isNotEmpty() }
                        if (fromWeb != null) {
                            db.feed().upsert(mapChannelVideos(fromWeb, sub, existingById, now))
                        } else {
                            runCatching { yt.channelFeed(sub.channelUrl) }
                                .onSuccess { items ->
                                    db.feed().upsert(items.map {
                                        val existing = existingById[it.id]
                                        FeedVideo(
                                            it.id, sub.channelUrl, sub.name, it.title, it.thumbnail,
                                            it.durationSec.takeIf { d -> d > 0L } ?: existing?.durationSec ?: 0L,
                                            if (it.viewCount >= 0L) it.viewCount else existing?.viewCount ?: -1L,
                                            it.uploadedAt ?: existing?.uploadedAt ?: 0L,
                                            it.isShort,
                                        )
                                    })
                                }
                                .onFailure { failed.incrementAndGet() }
                        }
                        onProgress(done.incrementAndGet(), subs.size)
                    }
                }
            }.awaitAll()
            db.feed().pruneUnsubscribed()
            db.feed().pruneOlderThan(now - 120L * 86_400_000)
            lastRefresh = now
            failed.get()
        }
    }

    companion object {
        fun hasPersonalData(historyCount: Int, subsCount: Int) = historyCount > 0 || subsCount > 0

        private fun channelIdFromUrl(url: String): String? =
            url.substringAfter("/channel/", "").substringBefore('/').substringBefore('?').takeIf { it.startsWith("UC") }

        private fun mapChannelVideos(
            items: List<VideoItem>,
            sub: Subscription,
            existingById: Map<String, FeedVideo>,
            now: Long,
        ): List<FeedVideo> {
            var lastKnownTs = now
            return items.mapIndexed { idx, v ->
                val existing = existingById[v.id]
                val ts = v.uploadedAt?.takeIf { it > 0L }?.let { it - idx * 1_000L }
                    ?: existing?.uploadedAt?.takeIf { it > 0L }
                    ?: (lastKnownTs - 1_000L)
                lastKnownTs = ts
                FeedVideo(
                    videoId = v.id,
                    channelUrl = sub.channelUrl,
                    channelName = sub.name,
                    title = v.title,
                    thumbnail = v.thumbnail,
                    durationSec = v.durationSec.takeIf { it > 0L } ?: existing?.durationSec ?: 0L,
                    viewCount = if (v.viewCount >= 0L) v.viewCount else existing?.viewCount ?: -1L,
                    uploadedAt = ts,
                    isShort = v.isShort,
                )
            }
        }

        internal fun mapAccountFeed(
            remote: List<VideoItem>,
            subs: List<Subscription>,
            existingById: Map<String, FeedVideo>,
            now: Long,
        ): List<FeedVideo> {
            if (remote.isEmpty() || subs.isEmpty()) return emptyList()
            val byUrl = subs.associateBy { it.channelUrl }
            val byId = subs.associateBy { it.channelId }
            val byName = subs.associateBy { it.name.trim().lowercase() }
            var lastKnownTs = now
            return remote.mapIndexedNotNull { idx, v ->
                val sub = byUrl[v.channelUrl]
                    ?: channelIdFromUrl(v.channelUrl)?.let { byId[it] }
                    ?: v.channelName.trim().lowercase().takeIf { it.isNotEmpty() }?.let { byName[it] }
                    ?: return@mapIndexedNotNull null
                val existing = existingById[v.id]
                val ts = v.uploadedAt?.takeIf { it > 0L }?.let { it - idx * 1_000L }
                    ?: existing?.uploadedAt?.takeIf { it > 0L }
                    ?: (lastKnownTs - 1_000L)
                lastKnownTs = ts
                FeedVideo(
                    videoId = v.id,
                    channelUrl = sub.channelUrl,
                    channelName = sub.name,
                    title = v.title,
                    thumbnail = v.thumbnail,
                    durationSec = v.durationSec.takeIf { it > 0L } ?: existing?.durationSec ?: 0L,
                    viewCount = if (v.viewCount >= 0L) v.viewCount else existing?.viewCount ?: -1L,
                    uploadedAt = ts,
                    isShort = v.isShort,
                )
            }
        }
    }
}

