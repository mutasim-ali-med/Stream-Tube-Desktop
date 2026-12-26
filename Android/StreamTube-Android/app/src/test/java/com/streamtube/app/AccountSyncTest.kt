package com.streamtube.app

import androidx.test.core.app.ApplicationProvider
import com.streamtube.app.data.FeedRepository
import com.streamtube.app.data.LibraryRepository
import com.streamtube.app.data.PersonalFeed
import com.streamtube.app.data.YouTubeRepository
import com.streamtube.app.data.account.AccountInfo
import com.streamtube.app.data.account.AccountRepository
import com.streamtube.app.data.account.AccountSync
import com.streamtube.app.data.account.MemorySecureStore
import com.streamtube.app.data.account.SyncResult
import com.streamtube.app.data.db.AppDatabase
import com.streamtube.app.data.db.FeedVideo
import com.streamtube.app.data.db.SearchQuery
import com.streamtube.app.data.db.Subscription
import com.streamtube.app.data.innertube.InnerTube
import com.streamtube.app.data.innertube.Items
import com.streamtube.app.data.model.ChannelItem
import com.streamtube.app.data.model.VideoItem
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request as NpRequest
import org.schabi.newpipe.extractor.downloader.Response as NpResponse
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

    @Test fun itemsCollectParsesOnResponseReceivedCommands() {
        val json = InnerTube.parse(
            """
            {
              "onResponseReceivedCommands": [
                {
                  "appendContinuationItemsAction": {
                    "continuationItems": [
                      {
                        "lockupViewModel": {
                          "contentId": "videoAppend1",
                          "contentType": "LOCKUP_CONTENT_TYPE_VIDEO",
                          "metadata": {
                            "lockupMetadataViewModel": {
                              "title": { "content": "Appended video" }
                            }
                          }
                        }
                      },
                      {
                        "continuationItemRenderer": {
                          "continuationEndpoint": {
                            "continuationCommand": { "token": "nextToken1" }
                          }
                        }
                      }
                    ]
                  }
                },
                {
                  "reloadContinuationItemsCommand": {
                    "continuationItems": [
                      {
                        "lockupViewModel": {
                          "contentId": "videoReload1",
                          "contentType": "LOCKUP_CONTENT_TYPE_VIDEO",
                          "metadata": {
                            "lockupMetadataViewModel": {
                              "title": { "content": "Reloaded video" }
                            }
                          }
                        }
                      }
                    ]
                  }
                }
              ]
            }
            """.trimIndent()
        )
        val page = Items.collect(json)
        assertEquals(listOf("videoAppend1", "videoReload1"), page.items.filterIsInstance<VideoItem>().map { it.id })
        assertEquals("nextToken1", page.continuation)
    }

    @Test fun channelKeyHashIsOpaqueAndDeterministic() {
        val key = AccountSync.channelKey(AccountInfo("My Brand", "@brand"), "105391234567890123456", null)
        val h1 = AccountSync.channelKeyHash(key)
        val h2 = AccountSync.channelKeyHash(key)
        assertEquals(h1, h2)
        assertEquals(16, h1.length)
        assertTrue(h1.all { it in '0'..'9' || it in 'a'..'f' })
        assertFalse(h1.contains("My Brand"))
        assertFalse(h1.contains("10539"))
        assertEquals("", AccountSync.channelKeyHash(""))
    }

    @Test fun shouldReplaceForChannelCoversUpgradeSwitchAndManualSync() {
        val hashA = AccountSync.channelKeyHash("web:1|Brand A")
        val hashB = AccountSync.channelKeyHash("web:2|Brand B")
        assertTrue(AccountSync.shouldReplaceForChannel(replace = false, activeHash = hashA, lastInMemoryHash = null, persistedHash = ""))
        assertTrue(AccountSync.shouldReplaceForChannel(replace = false, activeHash = hashB, lastInMemoryHash = null, persistedHash = hashA))
        assertTrue(AccountSync.shouldReplaceForChannel(replace = false, activeHash = hashB, lastInMemoryHash = hashA, persistedHash = hashA))
        assertTrue(AccountSync.shouldReplaceForChannel(replace = true, activeHash = hashA, lastInMemoryHash = hashA, persistedHash = hashA))
        assertFalse(AccountSync.shouldReplaceForChannel(replace = false, activeHash = hashA, lastInMemoryHash = null, persistedHash = hashA))
        assertFalse(AccountSync.shouldReplaceForChannel(replace = false, activeHash = hashA, lastInMemoryHash = hashA, persistedHash = ""))
    }

    @Test fun personalFeedAndFeedRepositoryIgnoreUnsubscribedFeedRows() = runBlocking {
        val brandA = ChannelItem("https://www.youtube.com/channel/UCaaaaaaaaaaaaaaaaaaaaaa", "UCaaaaaaaaaaaaaaaaaaaaaa", "Brand A", null)
        val brandB = ChannelItem("https://www.youtube.com/channel/UCbbbbbbbbbbbbbbbbbbbbbb", "UCbbbbbbbbbbbbbbbbbbbbbb", "Brand B", null)
        val now = System.currentTimeMillis()
        lib.subscribe(brandB)
        db.feed().upsert(
            listOf(
                FeedVideo("vidA", brandA.url, "Brand A", "Stale Brand A Video", "", 120, 100, now, false),
                FeedVideo("vidB", brandB.url, "Brand B", "Active Brand B Video", "", 120, 100, now - 1000, false),
            )
        )

        val repoFeed = FeedRepository(db, YouTubeRepository()).feed.first()
        assertEquals(listOf("vidB"), repoFeed.map { it.id })

        val personalFirst = PersonalFeed(
            db, AccountRepository(MemorySecureStore()),
            related = { emptyList() }, search = { emptyList() }, random = Random(1),
        ).first().filterIsInstance<VideoItem>()
        assertEquals(listOf("vidB"), personalFirst.map { it.id })

        db.feed().pruneUnsubscribed()
        assertEquals(listOf("vidB"), db.feed().latest(10).map { it.videoId })
    }

    @Test fun itemsCollectParsesWatchedProgressFromWebLockupAndTv() {
        val json = InnerTube.parse(
            """
            {
              "contents": [
                {
                  "videoRenderer": {
                    "videoId": "webHist1",
                    "title": { "simpleText": "Web video" },
                    "lengthText": { "simpleText": "10:00" },
                    "navigationEndpoint": { "watchEndpoint": { "videoId": "webHist1", "startTimeSeconds": "83" } },
                    "thumbnailOverlays": [
                      { "thumbnailOverlayResumePlaybackRenderer": { "percentDurationWatched": 15 } }
                    ]
                  }
                },
                {
                  "lockupViewModel": {
                    "contentId": "lockupHist1",
                    "contentType": "LOCKUP_CONTENT_TYPE_VIDEO",
                    "contentImage": {
                      "thumbnailViewModel": {
                        "overlays": [
                          { "thumbnailBadgeViewModel": { "text": "10:00" } },
                          { "thumbnailOverlayProgressBarViewModel": { "startPercent": 45 } }
                        ]
                      }
                    },
                    "metadata": {
                      "lockupMetadataViewModel": {
                        "title": { "content": "Lockup video" }
                      }
                    }
                  }
                },
                {
                  "tileRenderer": {
                    "contentId": "tvHist1",
                    "metadata": { "tileMetadataRenderer": { "title": { "simpleText": "TV video" } } },
                    "header": {
                      "tileHeaderRenderer": {
                        "thumbnail": {
                          "overlays": [
                            { "thumbnailOverlayTimeStatusRenderer": { "text": { "simpleText": "10:00" } } },
                            { "thumbnailOverlayResumePlaybackRenderer": { "percentDurationWatched": 30 } }
                          ]
                        }
                      }
                    }
                  }
                },
                {
                  "videoRenderer": {
                    "videoId": "noProg1",
                    "title": { "simpleText": "No progress" }
                  }
                }
              ]
            }
            """.trimIndent()
        )
        val byId = Items.collect(json).items.filterIsInstance<VideoItem>().associateBy { it.id }
        assertEquals(83_000L, byId["webHist1"]?.watchedPositionMs)
        assertEquals(270_000L, byId["lockupHist1"]?.watchedPositionMs)
        assertEquals(180_000L, byId["tvHist1"]?.watchedPositionMs)
        assertEquals(0L, byId["noProg1"]?.watchedPositionMs)
    }

    @Test fun importAndReplaceHistoryPersistSyncedWatchProgress() = runBlocking {
        lib.recordWatch(v("hasLocal").copy(durationSec = 600))
        db.history().setPosition("hasLocal", 45_000L)
        lib.recordWatch(v("zeroLocal"))

        val imported = lib.importHistory(
            listOf(
                v("freshSynced").copy(durationSec = 600, watchedPositionMs = 120_000L),
                v("hasLocal").copy(durationSec = 600, watchedPositionMs = 99_000L),
                v("zeroLocal").copy(durationSec = 600, watchedPositionMs = 180_000L),
            )
        )
        assertEquals(1, imported)
        assertEquals(120_000L, db.history().get("freshSynced")!!.positionMs)
        assertEquals(45_000L, db.history().get("hasLocal")!!.positionMs)
        assertEquals(180_000L, db.history().get("zeroLocal")!!.positionMs)
        assertEquals(600L, db.history().get("zeroLocal")!!.durationSec)

        lib.replaceHistory(
            listOf(
                v("freshSynced").copy(durationSec = 600, watchedPositionMs = 240_000L),
                v("hasLocal").copy(durationSec = 600, watchedPositionMs = 0L),
            )
        )
        assertEquals(240_000L, db.history().get("freshSynced")!!.positionMs)
        assertEquals(45_000L, db.history().get("hasLocal")!!.positionMs)
    }

    @Test fun itemsCollectParsesLockupAndVideoRendererDurationsAndSkipsMembersOnly() {
        val json = InnerTube.parse(
            """
            {
              "contents": [
                {
                  "lockupViewModel": {
                    "contentId": "lkStr",
                    "contentType": "LOCKUP_CONTENT_TYPE_VIDEO",
                    "contentImage": {
                      "thumbnailViewModel": {
                        "overlays": [
                          { "thumbnailBadgeViewModel": { "text": "4K" } },
                          { "thumbnailBadgeViewModel": { "text": "2026" } },
                          { "thumbnailBadgeViewModel": { "text": "4:56" } }
                        ]
                      }
                    },
                    "metadata": {
                      "lockupMetadataViewModel": {
                        "title": { "content": "String badge" }
                      }
                    }
                  }
                },
                {
                  "lockupViewModel": {
                    "contentId": "lkObj",
                    "contentType": "LOCKUP_CONTENT_TYPE_VIDEO",
                    "contentImage": {
                      "thumbnailViewModel": {
                        "overlays": [
                          { "thumbnailBadgeViewModel": { "text": { "content": "\u200E١٢:٣٤\u200F" } } }
                        ]
                      }
                    },
                    "metadata": {
                      "lockupMetadataViewModel": {
                        "title": { "content": "Arabic content badge" },
                        "metadata": {
                          "contentMetadataViewModel": {
                            "metadataRows": [
                              {
                                "metadataParts": [
                                  { "text": { "content": "٥١٤ ألف مشاهدة" } },
                                  { "text": { "content": "2 days ago" } }
                                ]
                              }
                            ]
                          }
                        }
                      }
                    }
                  }
                },
                {
                  "lockupViewModel": {
                    "contentId": "lkLive",
                    "contentType": "LOCKUP_CONTENT_TYPE_VIDEO",
                    "contentImage": {
                      "thumbnailViewModel": {
                        "overlays": [
                          {
                            "thumbnailBadgeViewModel": {
                              "text": "مباشر",
                              "badgeStyle": "THUMBNAIL_OVERLAY_BADGE_STYLE_LIVE"
                            }
                          }
                        ]
                      }
                    },
                    "metadata": {
                      "lockupMetadataViewModel": {
                        "title": { "content": "Arabic live" }
                      }
                    }
                  }
                },
                {
                  "lockupViewModel": {
                    "contentId": "lkMember",
                    "contentType": "LOCKUP_CONTENT_TYPE_VIDEO",
                    "contentImage": {
                      "thumbnailViewModel": {
                        "overlays": [
                          { "thumbnailBadgeViewModel": { "text": "29:44" } }
                        ]
                      }
                    },
                    "metadata": {
                      "lockupMetadataViewModel": {
                        "title": { "content": "Members only" },
                        "metadata": {
                          "contentMetadataViewModel": {
                            "metadataRows": [
                              {
                                "badges": [
                                  { "badgeViewModel": { "badgeText": "Members only", "badgeStyle": "BADGE_MEMBERS_ONLY" } }
                                ]
                              }
                            ]
                          }
                        }
                      }
                    }
                  }
                },
                {
                  "videoRenderer": {
                    "videoId": "vrBadge",
                    "title": { "simpleText": "Badge fallback" },
                    "contentImage": {
                      "thumbnailViewModel": {
                        "overlays": [
                          { "thumbnailBadgeViewModel": { "text": "7:05" } }
                        ]
                      }
                    }
                  }
                },
                {
                  "videoRenderer": {
                    "videoId": "vrSecs",
                    "title": { "simpleText": "Seconds fallback" },
                    "lengthSeconds": "185"
                  }
                }
              ]
            }
            """.trimIndent()
        )
        val filtered = Items.collect(json, skipMembersOnly = true).items.filterIsInstance<VideoItem>().associateBy { it.id }
        assertEquals(296L, filtered["lkStr"]?.durationSec)
        assertEquals(754L, filtered["lkObj"]?.durationSec)
        assertEquals("", filtered["lkObj"]?.channelName)
        assertTrue(filtered["lkLive"]?.isLive == true)
        assertEquals(0L, filtered["lkLive"]?.durationSec)
        assertNull(filtered["lkMember"])
        assertEquals(425L, filtered["vrBadge"]?.durationSec)
        assertEquals(185L, filtered["vrSecs"]?.durationSec)

        val unfiltered = Items.collect(json, skipMembersOnly = false).items.filterIsInstance<VideoItem>().associateBy { it.id }
        assertEquals(1784L, unfiltered["lkMember"]?.durationSec)
    }

    @Test fun feedRepositoryMapAccountFeedMatchesChannelsAndPreservesOrderAndDurations() {
        val subA = Subscription("https://www.youtube.com/channel/UCaaaaaaaaaaaaaaaaaaaaaa", "UCaaaaaaaaaaaaaaaaaaaaaa", "Alpha Channel", null)
        val subB = Subscription("https://www.youtube.com/channel/UCbbbbbbbbbbbbbbbbbbbbbb", "UCbbbbbbbbbbbbbbbbbbbbbb", "Beta Channel", null)
        val subC = Subscription("https://www.youtube.com/channel/UCcccccccccccccccccccccc", "UCcccccccccccccccccccccc", "Gamma Channel", null)
        val now = 1_800_000_000_000L
        val existing = mapOf(
            "vByUrl" to FeedVideo("vByUrl", subA.channelUrl, subA.name, "Old", "", 333L, 10L, now - 10_000L, false)
        )
        val remote = listOf(
            VideoItem("vByUrl", "URL match", channelName = "Other", channelUrl = subA.channelUrl, durationSec = 0L, uploadedAt = now - 3_600_000L),
            VideoItem("vById", "ID match", channelName = "Other", channelUrl = "https://www.youtube.com/channel/UCbbbbbbbbbbbbbbbbbbbbbb?sub=1", durationSec = 240L, uploadedAt = now - 3_600_000L),
            VideoItem("vByName", "Name match", channelName = " gamma channel ", channelUrl = "", durationSec = 180L, uploadedAt = now - 1_800_000L),
            VideoItem("vUnsub", "Ignored", channelName = "Stranger", channelUrl = "https://www.youtube.com/channel/UCdddddddddddddddddddddd", durationSec = 100L, uploadedAt = now),
        )

        val mapped = FeedRepository.mapAccountFeed(remote, listOf(subA, subB, subC), existing, now)
        assertEquals(listOf("vByUrl", "vById", "vByName"), mapped.map { it.videoId })
        val byId = mapped.associateBy { it.videoId }
        assertEquals(333L, byId["vByUrl"]!!.durationSec)
        assertEquals(subB.channelUrl, byId["vById"]!!.channelUrl)
        assertEquals(240L, byId["vById"]!!.durationSec)
        assertEquals(subC.channelUrl, byId["vByName"]!!.channelUrl)
        assertEquals(180L, byId["vByName"]!!.durationSec)
        assertTrue(byId["vByUrl"]!!.uploadedAt > byId["vById"]!!.uploadedAt)
        assertTrue(byId["vByName"]!!.uploadedAt > byId["vByUrl"]!!.uploadedAt)
    }

    @Test fun feedRepositoryRefreshUsesChannelVideosAndPreservesDurationOnRssFallback() = runBlocking {
        val chWeb = ChannelItem("https://www.youtube.com/channel/UCaaaaaaaaaaaaaaaaaaaaaa", "UCaaaaaaaaaaaaaaaaaaaaaa", "Web Ch", null)
        val chRss = ChannelItem("https://www.youtube.com/channel/UCbbbbbbbbbbbbbbbbbbbbbb", "UCbbbbbbbbbbbbbbbbbbbbbb", "RSS Ch", null)
        lib.subscribe(chWeb)
        lib.subscribe(chRss)
        db.feed().upsert(
            listOf(FeedVideo("rssVid12345", chRss.url, chRss.name, "Old RSS", "", 615L, 5L, System.currentTimeMillis() - 5_000L, false))
        )
        val rssXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015" xmlns:media="http://search.yahoo.com/mrss/" xmlns="http://www.w3.org/2005/Atom">
              <id>yt:channel:${chRss.id}</id>
              <yt:channelId>${chRss.id}</yt:channelId>
              <title>RSS Ch</title>
              <author><name>RSS Ch</name><uri>${chRss.url}</uri></author>
              <entry>
                <id>yt:video:rssVid12345</id>
                <yt:videoId>rssVid12345</yt:videoId>
                <yt:channelId>${chRss.id}</yt:channelId>
                <title>Updated RSS Title</title>
                <link rel="alternate" href="https://www.youtube.com/watch?v=rssVid12345"/>
                <author><name>RSS Ch</name><uri>${chRss.url}</uri></author>
                <published>2026-12-24T12:00:00+00:00</published>
                <updated>2026-12-24T12:00:00+00:00</updated>
                <media:group>
                  <media:title>Updated RSS Title</media:title>
                  <media:thumbnail url="https://i.ytimg.com/vi/rssVid12345/hqdefault.jpg" width="480" height="360"/>
                  <media:community><media:statistics views="42"/></media:community>
                </media:group>
              </entry>
            </feed>
        """.trimIndent()
        val previous = NewPipe.getDownloader()
        NewPipe.init(object : Downloader() {
            override fun execute(request: NpRequest): NpResponse =
                NpResponse(200, "OK", emptyMap(), rssXml, request.url())
        })
        try {
            val repo = FeedRepository(
                db = db,
                yt = YouTubeRepository(),
                channelVideos = { id ->
                    if (id == chWeb.id) {
                        listOf(
                            VideoItem(
                                id = "webVid12345", title = "Web Upload", channelName = chWeb.name,
                                channelUrl = chWeb.url, durationSec = 512L, viewCount = 99L,
                                uploadedAt = System.currentTimeMillis() - 1_000L,
                            )
                        )
                    } else emptyList()
                },
            )
            assertEquals(0, repo.refresh())
            val stored = db.feed().latest(10).associateBy { it.videoId }
            assertEquals(512L, stored["webVid12345"]?.durationSec)
            assertEquals("Updated RSS Title", stored["rssVid12345"]?.title)
            assertEquals(615L, stored["rssVid12345"]?.durationSec)
        } finally {
            NewPipe.init(previous)
        }
    }

    @Test fun personalFeedPrefersNonZeroDurationWhenMergingDuplicates() = runBlocking {
        lib.recordWatch(v("seed"))
        db.misc().addSearch(SearchQuery("kotlin"))
        val feed = PersonalFeed(
            db, AccountRepository(MemorySecureStore()),
            related = { listOf(v("dup1").copy(durationSec = 0L), v("only0").copy(durationSec = 0L)) },
            search = { listOf(v("dup1").copy(durationSec = 420L)) },
            random = Random(1),
        )
        val byId = feed.first().filterIsInstance<VideoItem>().associateBy { it.id }
        assertEquals(420L, byId["dup1"]?.durationSec)
        assertEquals(0L, byId["only0"]?.durationSec)
    }

    @Test fun itemsCollectKeepsFirstContinuationItemViewModelAndParsesPlaylistLockups() {
        val json = InnerTube.parse(
            """
            {
              "contents": [
                {
                  "lockupViewModel": {
                    "contentId": "plVid123456",
                    "contentType": "LOCKUP_CONTENT_TYPE_VIDEO",
                    "contentImage": {
                      "thumbnailViewModel": {
                        "overlays": [
                          { "thumbnailBottomOverlayViewModel": { "badges": [ { "thumbnailBadgeViewModel": { "text": "3:55" } } ] } }
                        ]
                      }
                    },
                    "metadata": {
                      "lockupMetadataViewModel": {
                        "title": { "content": "Playlist video" }
                      }
                    }
                  }
                },
                {
                  "continuationItemViewModel": {
                    "continuationCommand": {
                      "innertubeCommand": {
                        "continuationCommand": { "token": "firstMainToken" }
                      }
                    }
                  }
                },
                {
                  "continuationItemViewModel": {
                    "continuationCommand": {
                      "innertubeCommand": {
                        "continuationCommand": { "token": "secondFooterToken" }
                      }
                    }
                  }
                }
              ]
            }
            """.trimIndent()
        )
        val page = Items.collect(json)
        val v = page.items.filterIsInstance<VideoItem>().single()
        assertEquals("plVid123456", v.id)
        assertEquals(235L, v.durationSec)
        assertEquals("firstMainToken", page.continuation)
    }

    @Test fun importAndReplacePlaylistSyncWatchLaterAndLikedWithoutCrossAccountLeaks() = runBlocking {
        lib.addToPlaylist(AppDatabase.WATCH_LATER, v("localOnly11").copy(durationSec = 111L))
        lib.addToPlaylist(AppDatabase.WATCH_LATER, v("sharedVid11").copy(durationSec = 222L))

        val added = lib.importPlaylist(
            AppDatabase.WATCH_LATER,
            listOf(
                v("remoteNew11").copy(durationSec = 333L),
                v("sharedVid11").copy(durationSec = 0L),
            ),
        )
        assertEquals(1, added)
        val merged = db.playlists().videosList(AppDatabase.WATCH_LATER)
        assertEquals(listOf("remoteNew11", "sharedVid11", "localOnly11"), merged.map { it.videoId })
        assertEquals(333L, merged[0].durationSec)
        assertEquals(222L, merged[1].durationSec)
        assertEquals(111L, merged[2].durationSec)

        lib.addToPlaylist(AppDatabase.LIKED, v("accountALiked"))
        val replaced = lib.replacePlaylist(AppDatabase.LIKED, listOf(v("accountBLiked").copy(durationSec = 444L)))
        assertEquals(1, replaced)
        assertEquals(listOf("accountBLiked"), db.playlists().videosList(AppDatabase.LIKED).map { it.videoId })
        assertEquals(444L, db.playlists().videosList(AppDatabase.LIKED).single().durationSec)
    }

    @Test fun feedRepositorySkipsZeroDurationAccountFeedAndBackfillsHistoryDuration() = runBlocking {
        val ch = ChannelItem("https://www.youtube.com/channel/UCaaaaaaaaaaaaaaaaaaaaaa", "UCaaaaaaaaaaaaaaaaaaaaaa", "Ch A", null)
        lib.subscribe(ch)
        db.feed().upsert(
            listOf(FeedVideo("histDur1234", ch.url, ch.name, "From Feed", "", 0L, 10L, System.currentTimeMillis() - 1_000L, false))
        )
        lib.recordWatch(v("histDur1234").copy(durationSec = 777L))

        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val repo = FeedRepository(
            db = db,
            yt = YouTubeRepository(),
            channelVideos = { _ ->
                calls.incrementAndGet()
                kotlinx.coroutines.delay(50)
                listOf(
                    VideoItem(
                        id = "webDur12345", title = "With Duration", channelName = ch.name,
                        channelUrl = ch.url, durationSec = 512L, viewCount = 99L,
                        uploadedAt = System.currentTimeMillis(),
                    )
                )
            },
        )
        val backfilled = repo.feed.first().first { it.id == "histDur1234" }
        assertEquals(777L, backfilled.durationSec)

        val (r1, r2) = kotlinx.coroutines.coroutineScope {
            val a = kotlinx.coroutines.async { repo.refresh() }
            val b = kotlinx.coroutines.async { repo.refresh() }
            a.await() to b.await()
        }
        assertEquals(0, r1)
        assertEquals(0, r2)
        assertEquals(1, calls.get())
        assertEquals(512L, db.feed().latest(10).first { it.videoId == "webDur12345" }.durationSec)
    }

    @Test fun syncResultSummaryIncludesWatchLaterAndLikedWhenPresent() {
        assertEquals(
            "Synced 2 subscriptions, 1 new watched video, 0 new searches",
            SyncResult(2, 1, 0, emptyList()).summary(),
        )
        assertEquals(
            "Synced 2 subscriptions, 1 new watched video, 5 watch later, 12 liked, 3 new searches",
            SyncResult(2, 1, 3, emptyList(), watchLater = 5, liked = 12).summary(),
        )
    }
}
