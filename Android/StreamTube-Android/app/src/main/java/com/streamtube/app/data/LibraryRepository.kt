package com.streamtube.app.data

import com.streamtube.app.data.db.AppDatabase
import com.streamtube.app.data.db.BlockedChannel
import com.streamtube.app.data.db.HistoryEntry
import com.streamtube.app.data.db.PlaylistEntity
import com.streamtube.app.data.db.SavedPlaylist
import com.streamtube.app.data.db.SearchQuery
import com.streamtube.app.data.db.Subscription
import com.streamtube.app.data.model.ChannelItem
import com.streamtube.app.data.model.PlaylistDetails
import com.streamtube.app.data.model.VideoItem
import com.streamtube.app.data.prefs.SettingsRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** Local, account-free library: history, subscriptions, playlists, search history, blocks. */
class LibraryRepository(private val db: AppDatabase, private val settings: SettingsRepository) {

    // History
    val history: Flow<List<HistoryEntry>> = db.history().all()
    val progress: Flow<Map<String, Float>> = db.history().progress().map { rows ->
        rows.filter { it.durationSec > 0 && it.positionMs > 0 }
            .associate { it.videoId to (it.positionMs / 1000f / it.durationSec).coerceIn(0f, 1f) }
    }

    suspend fun recordWatch(v: VideoItem) {
        if (!settings.current.saveWatchHistory) return
        val old = db.history().get(v.id)
        db.history().upsert(
            HistoryEntry(
                videoId = v.id, title = v.title, channelName = v.channelName, channelUrl = v.channelUrl,
                thumbnail = v.thumbnail, durationSec = v.durationSec, watchedAt = System.currentTimeMillis(),
                positionMs = old?.positionMs ?: 0, watchCount = (old?.watchCount ?: 0) + 1, isShort = v.isShort,
            )
        )
    }

    suspend fun savePosition(videoId: String, positionMs: Long) {
        if (!settings.current.saveWatchHistory) return
        db.history().setPosition(videoId, positionMs)
    }

    suspend fun resumePosition(videoId: String): Long = db.history().get(videoId)?.positionMs ?: 0
    suspend fun removeFromHistory(id: String) = db.history().delete(id)
    suspend fun clearHistory() = db.history().clear()
    suspend fun recentHistory(n: Int) = db.history().recent(n)

    /**
     * Merges the account's YouTube watch history (most recent first) into the local one. Videos
     * already here keep their own time and progress; new ones are placed just after the nearest
     * newer video both lists share, so the order matches YouTube's.
     */
    suspend fun importHistory(videos: List<VideoItem>): Int {
        if (!settings.current.saveWatchHistory || videos.isEmpty()) return 0
        var anchor = System.currentTimeMillis()
        var added = 0
        for (v in videos) {
            val old = db.history().get(v.id)
            if (old != null) {
                anchor = minOf(anchor, old.watchedAt)
                if (v.watchedPositionMs > 0L && old.positionMs == 0L) {
                    db.history().upsert(old.copy(positionMs = v.watchedPositionMs, durationSec = old.durationSec.takeIf { it > 0L } ?: v.durationSec))
                }
                continue
            }
            anchor -= 1000
            db.history().upsert(
                HistoryEntry(
                    videoId = v.id, title = v.title, channelName = v.channelName, channelUrl = v.channelUrl,
                    thumbnail = v.thumbnail, durationSec = v.durationSec, watchedAt = anchor,
                    positionMs = v.watchedPositionMs, watchCount = 1, isShort = v.isShort,
                )
            )
            added++
        }
        return added
    }

    /** Replaces local watch history with [videos] (most recent first), keeping playback progress for matching videos. */
    suspend fun replaceHistory(videos: List<VideoItem>): Int {
        if (!settings.current.saveWatchHistory) return 0
        val progressById = db.history().recent(500).associate { it.videoId to it.positionMs }
        var anchor = System.currentTimeMillis()
        val entries = videos.distinctBy { it.id }.map { v ->
            anchor -= 1000
            HistoryEntry(
                videoId = v.id, title = v.title, channelName = v.channelName, channelUrl = v.channelUrl,
                thumbnail = v.thumbnail, durationSec = v.durationSec, watchedAt = anchor,
                positionMs = if (v.watchedPositionMs > 0L) v.watchedPositionMs else (progressById[v.id] ?: 0L),
                watchCount = 1, isShort = v.isShort,
            )
        }
        db.history().replaceAll(entries)
        return entries.size
    }

    // Subscriptions
    val subscriptions: Flow<List<Subscription>> = db.subscriptions().all()
    fun isSubscribed(url: String): Flow<Boolean> = db.subscriptions().isSubscribed(url)

    suspend fun subscribe(url: String, name: String, avatar: String?) {
        db.subscriptions().upsert(Subscription(channelUrl = url, channelId = url.substringAfterLast('/'), name = name, avatar = avatar))
    }

    suspend fun subscribe(c: ChannelItem) = subscribe(c.url, c.name, c.avatar)

    suspend fun unsubscribe(url: String) {
        db.subscriptions().delete(url)
        db.feed().pruneUnsubscribed()
    }

    /** Adds channels that aren't subscribed yet; returns how many were new. */
    suspend fun importSubscriptions(list: List<Subscription>): Int =
        db.subscriptions().insertAll(list).count { it != -1L }

    /** Replaces local subscriptions with [channels] and drops feed videos from removed channels. */
    suspend fun replaceSubscriptions(channels: List<ChannelItem>) {
        val rows = channels.map { c ->
            Subscription(channelUrl = c.url, channelId = c.id.ifBlank { c.url.substringAfterLast('/') }, name = c.name, avatar = c.avatar)
        }
        db.subscriptions().replaceAll(rows)
        db.feed().pruneUnsubscribed()
    }

    // Playlists
    val playlists = db.playlists().summaries()
    val savedPlaylists = db.playlists().saved()
    fun playlist(id: Long) = db.playlists().playlist(id)
    fun playlistVideos(id: Long) = db.playlists().videos(id)
    fun inPlaylist(pid: Long, videoId: String) = db.playlists().contains(pid, videoId)
    suspend fun playlistsContaining(videoId: String) = db.playlists().playlistsContaining(videoId).toSet()
    suspend fun createPlaylist(name: String): Long = db.playlists().insert(PlaylistEntity(name = name.trim()))
    suspend fun renamePlaylist(id: Long, name: String) = db.playlists().rename(id, name.trim())
    suspend fun deletePlaylist(id: Long) { db.playlists().clearVideos(id); db.playlists().delete(id) }
    suspend fun addToPlaylist(pid: Long, v: VideoItem) = db.playlists().add(pid, v)
    suspend fun removeFromPlaylist(pid: Long, videoId: String) = db.playlists().removeVideo(pid, videoId)
    suspend fun reorderPlaylist(pid: Long, ids: List<String>) = db.playlists().reorder(pid, ids)

    /**
     * Merges a synced YouTube playlist (most recent first) into local playlist [pid],
     * placing remote items in YouTube order followed by any local-only entries.
     */
    suspend fun importPlaylist(pid: Long, videos: List<VideoItem>): Int {
        if (videos.isEmpty()) return 0
        val existing = db.playlists().videosList(pid)
        val existingById = existing.associateBy { it.videoId }
        val remoteDistinct = videos.filter { it.id.isNotBlank() }.distinctBy { it.id }
        val remoteIds = remoteDistinct.map { it.id }.toHashSet()
        val now = System.currentTimeMillis()
        val merged = ArrayList<com.streamtube.app.data.db.PlaylistVideo>(remoteDistinct.size + existing.size)
        remoteDistinct.forEachIndexed { idx, v ->
            val old = existingById[v.id]
            merged += com.streamtube.app.data.db.PlaylistVideo(
                playlistId = pid,
                videoId = v.id,
                position = idx,
                addedAt = old?.addedAt ?: now,
                title = v.title,
                channelName = v.channelName,
                channelUrl = v.channelUrl,
                thumbnail = v.thumbnail,
                durationSec = v.durationSec.takeIf { it > 0L } ?: old?.durationSec ?: 0L,
            )
        }
        var pos = merged.size
        for (old in existing) {
            if (old.videoId !in remoteIds) {
                merged += old.copy(position = pos++)
            }
        }
        db.playlists().replaceVideos(pid, merged)
        return remoteDistinct.count { it.id !in existingById }
    }

    /** Replaces local playlist [pid] with [videos] (most recent first). */
    suspend fun replacePlaylist(pid: Long, videos: List<VideoItem>): Int {
        val now = System.currentTimeMillis()
        val entries = videos.filter { it.id.isNotBlank() }.distinctBy { it.id }.mapIndexed { idx, v ->
            com.streamtube.app.data.db.PlaylistVideo(
                playlistId = pid,
                videoId = v.id,
                position = idx,
                addedAt = now - idx * 1_000L,
                title = v.title,
                channelName = v.channelName,
                channelUrl = v.channelUrl,
                thumbnail = v.thumbnail,
                durationSec = v.durationSec,
            )
        }
        db.playlists().replaceVideos(pid, entries)
        return entries.size
    }

    suspend fun toggleWatchLater(v: VideoItem): Boolean {
        val has = AppDatabase.WATCH_LATER in playlistsContaining(v.id)
        if (has) removeFromPlaylist(AppDatabase.WATCH_LATER, v.id) else addToPlaylist(AppDatabase.WATCH_LATER, v)
        return !has
    }

    suspend fun setLiked(v: VideoItem, liked: Boolean) {
        if (liked) addToPlaylist(AppDatabase.LIKED, v) else removeFromPlaylist(AppDatabase.LIKED, v.id)
    }

    fun isSaved(url: String) = db.playlists().isSaved(url)
    suspend fun savePlaylist(p: PlaylistDetails) =
        db.playlists().save(SavedPlaylist(p.url, p.name, p.thumbnail, p.uploader, p.count))
    suspend fun unsavePlaylist(url: String) = db.playlists().unsave(url)

    // Search history
    val searches = db.misc().searches()
    suspend fun addSearch(q: String) {
        if (settings.current.saveSearchHistory && q.isNotBlank()) db.misc().addSearch(SearchQuery(q.trim()))
    }

    /** Adds the account's recent searches (most recent first) below the searches made here. */
    suspend fun importSearches(queries: List<String>): Int {
        if (!settings.current.saveSearchHistory || queries.isEmpty()) return 0
        val existing = db.misc().recentSearches(500).map { it.query.trim().lowercase() }.toHashSet()
        val base = System.currentTimeMillis() - 7L * 86_400_000
        var added = 0
        queries.forEachIndexed { idx, raw ->
            val q = raw.trim()
            if (q.isNotEmpty() && existing.add(q.lowercase())) {
                db.misc().addSearch(SearchQuery(query = q, at = base - idx * 60_000L))
                added++
            }
        }
        return added
    }

    /** Replaces local search history with [queries] (most recent first). */
    suspend fun replaceSearches(queries: List<String>): Int {
        if (!settings.current.saveSearchHistory) return 0
        val seen = HashSet<String>()
        val clean = queries.map { it.trim() }.filter { it.isNotEmpty() && seen.add(it.lowercase()) }
        val base = System.currentTimeMillis()
        val rows = clean.mapIndexed { idx, q -> SearchQuery(query = q, at = base - idx * 60_000L) }
        db.misc().replaceSearches(rows)
        return rows.size
    }
    suspend fun deleteSearch(q: String) = db.misc().deleteSearch(q)
    suspend fun clearSearches() = db.misc().clearSearches()
    suspend fun recentSearches(n: Int) = db.misc().recentSearches(n)

    // Blocked channels
    val blocked = db.misc().blocked()
    suspend fun block(url: String, name: String) = db.misc().block(BlockedChannel(url, name))
    suspend fun unblock(url: String) = db.misc().unblock(url)
}
