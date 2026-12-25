package com.streamtube.app

import androidx.test.core.app.ApplicationProvider
import com.streamtube.app.data.LibraryRepository
import com.streamtube.app.data.PersonalFeed
import com.streamtube.app.data.account.AccountRepository
import com.streamtube.app.data.account.MemorySecureStore
import com.streamtube.app.data.db.AppDatabase
import com.streamtube.app.data.db.FeedVideo
import com.streamtube.app.data.db.SearchQuery
import com.streamtube.app.data.model.ChannelItem
import com.streamtube.app.data.model.VideoItem
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.random.Random

/** Account history import and the personal Home feed built from it. */
@RunWith(RobolectricTestRunner::class)
class AccountSyncTest {
    private val context get() = ApplicationProvider.getApplicationContext<StreamTubeApp>()
    private lateinit var db: AppDatabase
    private lateinit var lib: LibraryRepository

    @Before fun setUp() {
        db = AppDatabase.build(context, inMemory = true)
        val settings = context.container.settings
        val end = System.currentTimeMillis() + 10_000
        while (settings.current.sbUserId.isBlank() && System.currentTimeMillis() < end) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(10)
        }
        lib = LibraryRepository(db, settings)
    }

    @After fun tearDown() = db.close()

    private fun v(id: String) = VideoItem(id = id, title = "Video $id", channelName = "Ch", channelUrl = "https://www.youtube.com/channel/UC$id")

    @Test fun importedHistoryKeepsYouTubeOrderAndLocalProgress() = runBlocking {
        lib.recordWatch(v("local1"))
        db.history().setPosition("local1", 5000)
        val added = lib.importHistory(listOf(v("new1"), v("local1"), v("old1"), v("old2")))
        assertEquals(3, added)
        val order = db.history().recent(10).map { it.videoId }
        assertEquals(listOf("local1", "new1", "old1", "old2"), order)
        assertEquals(5000L, db.history().get("local1")!!.positionMs)
        assertEquals(0, lib.importHistory(listOf(v("new1"))))
    }

    @Test fun importedSearchesSkipDuplicatesAndStayBelowLocalOnes() = runBlocking {
        db.misc().addSearch(SearchQuery("lofi beats"))
        val added = lib.importSearches(listOf("Lofi Beats", "rust tutorial", "  ", "cats"))
        assertEquals(2, added)
        assertEquals(listOf("lofi beats", "rust tutorial", "cats"), db.misc().recentSearches(10).map { it.query })
    }

    @Test fun parsesSuggestQueriesAnswers() {
        val answer = """window.google.ac.h(["",[["minecraft",0,[512]],["lofi",0]],{"k":1}])"""
        assertEquals(listOf("minecraft", "lofi"), AccountRepository.parseSuggestions(answer))
        assertEquals(emptyList<String>(), AccountRepository.parseSuggestions("garbage"))
    }

    @Test fun homeFollowsLatestWatchAndSkipsWatchedVideos() = runBlocking {
        lib.recordWatch(v("older"))
        Thread.sleep(5)
        lib.recordWatch(v("latest"))
        val related = mapOf(
            "latest" to listOf(v("r1"), v("older"), v("r2")),
            "older" to listOf(v("o1"), v("r1")),
            "r1" to listOf(v("deep1")),
            "r2" to listOf(v("deep2")),
            "o1" to listOf(v("deep3")),
        )
        val feed = PersonalFeed(
            db, AccountRepository(MemorySecureStore()),
            related = { related[it].orEmpty() }, search = { emptyList() }, random = Random(1),
        )
        val first = feed.first().map { (it as VideoItem).id }
        assertEquals("r1", first.first())
        assertFalse("watched videos are not recommended", "older" in first || "latest" in first)
        assertEquals(first.size, first.toSet().size)
        assertEquals("latest", feed.builtFrom)
        assertTrue(feed.hasMore)
        val next = feed.next().map { (it as VideoItem).id }
        assertTrue(next.isNotEmpty() && next.none { it in first })
    }

    @Test fun replaceSubscriptionsDropsOldChannelsAndPrunesFeed() = runBlocking {
        val brandA = ChannelItem("https://www.youtube.com/channel/UCaaaaaaaaaaaaaaaaaaaaaa", "UCaaaaaaaaaaaaaaaaaaaaaa", "Brand A", null)
        val brandB = ChannelItem("https://www.youtube.com/channel/UCbbbbbbbbbbbbbbbbbbbbbb", "UCbbbbbbbbbbbbbbbbbbbbbb", "Brand B", null)
        lib.subscribe(brandA)
        db.feed().upsert(
            listOf(FeedVideo("vidA", brandA.url, "Brand A", "Old Video", "", 120, 100, System.currentTimeMillis(), false))
        )
        assertEquals(1, db.feed().latest(10).size)

        lib.replaceSubscriptions(listOf(brandB))
        assertEquals(listOf(brandB.url), db.subscriptions().list().map { it.channelUrl })
        assertTrue(db.feed().latest(10).isEmpty())
    }

    @Test fun replaceHistorySwapsHistoryAndKeepsMatchingProgress() = runBlocking {
        lib.recordWatch(v("vA"))
        db.history().setPosition("vA", 5000)
        lib.recordWatch(v("vShared"))
        db.history().setPosition("vShared", 9000)

        val count = lib.replaceHistory(listOf(v("vB"), v("vShared")))
        assertEquals(2, count)
        assertEquals(listOf("vB", "vShared"), db.history().recent(10).map { it.videoId })
        assertEquals(9000L, db.history().get("vShared")!!.positionMs)
        assertEquals(null, db.history().get("vA"))
    }

    @Test fun replaceSearchesSwapsQueries() = runBlocking {
        db.misc().addSearch(SearchQuery("brand a query"))
        val count = lib.replaceSearches(listOf("brand b query", "Brand B Query", "  "))
        assertEquals(1, count)
        assertEquals(listOf("brand b query"), db.misc().recentSearches(10).map { it.query })
    }
}
