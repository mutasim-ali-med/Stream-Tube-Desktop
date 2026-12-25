package com.streamtube.app

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.streamtube.app.data.account.AccountInfo
import com.streamtube.app.data.account.AccountRepository
import com.streamtube.app.data.account.MemorySecureStore
import com.streamtube.app.data.account.WebChannel
import com.streamtube.app.data.innertube.InnerTube
import com.streamtube.app.data.prefs.AppSettings
import com.streamtube.app.ui.screens.account.ChannelPickerContent
import com.streamtube.app.ui.screens.account.SignedIn
import com.streamtube.app.ui.screens.account.channelSubtitle
import com.streamtube.app.ui.screens.account.isYouTubeLandingPage
import com.streamtube.app.ui.screens.account.parseYtCfgProbe
import com.streamtube.app.ui.theme.StreamTubeTheme
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BrandAccountTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @org.junit.Before fun warmUp() = warmUpNativeGraphics()

    private fun accountItem(
        name: String,
        datasync: String? = null,
        pageId: String? = null,
        handle: String? = null,
        byline: String? = null,
        avatar: String? = null,
        hasChannel: Boolean? = true,
        isSelected: Boolean = false,
        isDisabled: Boolean = false,
        withTokens: Boolean = true,
        key: String = "accountItem",
    ): JsonObject = buildJsonObject {
        putJsonObject(key) {
            putJsonObject("accountName") { put("simpleText", name) }
            handle?.let { putJsonObject("channelHandle") { put("simpleText", it) } }
            byline?.let { putJsonObject("accountByline") { put("simpleText", it) } }
            avatar?.let {
                putJsonObject("accountPhoto") {
                    putJsonArray("thumbnails") {
                        add(buildJsonObject { put("url", it); put("width", 88); put("height", 88) })
                    }
                }
            }
            if (isSelected) put("isSelected", true)
            if (isDisabled) put("isDisabled", true)
            if (withTokens) {
                putJsonObject("serviceEndpoint") {
                    putJsonObject("selectActiveIdentityEndpoint") {
                        putJsonArray("supportedTokens") {
                            hasChannel?.let { hc ->
                                add(buildJsonObject { putJsonObject("accountStateToken") { put("hasChannel", hc) } })
                            }
                            datasync?.let { ds ->
                                add(buildJsonObject { putJsonObject("datasyncIdToken") { put("datasyncIdToken", ds) } })
                            }
                            pageId?.let { pid ->
                                add(buildJsonObject { putJsonObject("pageIdToken") { put("pageId", pid) } })
                            }
                        }
                    }
                }
            }
        }
    }

    private fun listResponse(vararg items: JsonObject): JsonObject = buildJsonObject {
        putJsonArray("contents") {
            items.forEach { add(it) }
        }
    }

    @Test fun parseWebChannelsKeepsOnlyActiveLoginMainAndBrands() {
        val resp = listResponse(
            accountItem("Main User", datasync = "1000||", handle = "@main", isSelected = true),
            accountItem("My Brand", datasync = "2000||1000", pageId = "105391234567890123456", handle = "@mybrand", avatar = "https://yt3.example/b.jpg"),
            accountItem("Second Login", datasync = "3000||", handle = "@second"),
            accountItem("Second Brand", datasync = "4000||3000", pageId = "22222222222222222222", handle = "@secondbrand"),
        )
        val channels = AccountRepository.parseWebChannels(resp)
        assertEquals(listOf("Main User", "My Brand"), channels.map { it.name })
        assertNull(channels[0].pageId)
        assertFalse(channels[0].isBrandAccount)
        assertEquals("105391234567890123456", channels[1].pageId)
        assertTrue(channels[1].isBrandAccount)
        assertEquals("@mybrand", channels[1].handle)
        assertEquals("https://yt3.example/b.jpg", channels[1].avatar)
    }

    @Test fun parseWebChannelsPutsBrandsBeforeChannelLessMainAccount() {
        val resp = listResponse(
            accountItem("Personal", datasync = "1000||", byline = "No channel", hasChannel = false, isSelected = true),
            accountItem("Studio Brand", datasync = "2000||1000", pageId = "105390000000000000001", handle = "@studio", hasChannel = true),
        )
        val channels = AccountRepository.parseWebChannels(resp)
        assertEquals(listOf("Studio Brand", "Personal"), channels.map { it.name })
        assertTrue(channels[0].hasChannel)
        assertTrue(channels[0].isBrandAccount)
        assertFalse(channels[1].hasChannel)
        assertEquals("No channel", channels[1].byline)
    }

    @Test fun parseWebChannelsFiltersDisabledTokenlessDuplicateAndInvalidPageIds() {
        val tooLong = "1".repeat(33)
        val resp = listResponse(
            accountItem("Main", datasync = "1000||", isSelected = true),
            accountItem("Disabled Brand", datasync = "2000||1000", pageId = "11111111111111111111", isDisabled = true),
            accountItem("No Tokens", datasync = "3000||1000", withTokens = false),
            accountItem("Valid Brand", datasync = "4000||1000", pageId = "12345678901234567890"),
            accountItem("Duplicate Brand", datasync = "4000||1000", pageId = "12345678901234567890"),
            accountItem("Bad Chars", datasync = "5000||1000", pageId = "123abc"),
            accountItem("Too Long", datasync = "6000||1000", pageId = tooLong),
        )
        val channels = AccountRepository.parseWebChannels(resp)
        assertEquals(listOf("Main", "Valid Brand"), channels.map { it.name })
    }

    @Test fun parseWebChannelsSupportsAccountItemRendererAndTrailingSeparator() {
        val resp = listResponse(
            accountItem("Main", datasync = "9001||", key = "accountItemRenderer"),
            accountItem("Brand", datasync = "9002||9001||", pageId = "98765432109876543210", byline = "@brandhandle", key = "accountItemRenderer"),
        )
        val channels = AccountRepository.parseWebChannels(resp)
        assertEquals(listOf("Main", "Brand"), channels.map { it.name })
        assertEquals("@brandhandle", channels[1].handle)
    }

    @Test fun parseWebChannelsFallbackWhenNoOwnChannelEntryExists() {
        val singleLogin = listResponse(
            accountItem("Brand A", datasync = "2001||1000", pageId = "10000000000000000001"),
            accountItem("Brand B", datasync = "2002||1000", pageId = "10000000000000000002"),
        )
        assertEquals(listOf("Brand A", "Brand B"), AccountRepository.parseWebChannels(singleLogin).map { it.name })

        val ambiguousMultipleLogins = listResponse(
            accountItem("Brand A", datasync = "2001||1000", pageId = "10000000000000000001"),
            accountItem("Brand B", datasync = "3001||2000", pageId = "10000000000000000002"),
        )
        assertEquals(emptyList<WebChannel>(), AccountRepository.parseWebChannels(ambiguousMultipleLogins))
    }

    @Test fun isYouTubeLandingPageRejectsAuthAndSwitcherHops() {
        val rejected = listOf(
            "https://accounts.youtube.com/accounts/SetSID",
            "https://www.youtube.com/signin?action_handle_signin=true",
            "https://www.youtube.com/channel_switcher",
            "https://m.youtube.com/select_site",
            "https://www.youtube.com/account_switcher",
            "https://accounts.google.com/ServiceLogin",
            "http://www.youtube.com/",
        )
        for (u in rejected) {
            assertFalse("Expected rejected: $u", isYouTubeLandingPage(Uri.parse(u)))
        }
        val accepted = listOf(
            "https://www.youtube.com/",
            "https://m.youtube.com/",
            "https://youtube.com/?hl=en",
        )
        for (u in accepted) {
            assertTrue("Expected accepted: $u", isYouTubeLandingPage(Uri.parse(u)))
        }
    }

    @Test fun parseYtCfgProbeAndValidPageId() {
        assertTrue(InnerTube.isValidPageId("105391234567890123456"))
        assertFalse(InnerTube.isValidPageId(""))
        assertFalse(InnerTube.isValidPageId(null))
        assertFalse(InnerTube.isValidPageId("123abc"))
        assertFalse(InnerTube.isValidPageId("1".repeat(33)))

        val brand = parseYtCfgProbe("\"OK|105391234567890123456|0\"")
        assertEquals("105391234567890123456", brand?.pageId)
        assertEquals(0, brand?.sessionIndex)

        val mainSlot2 = parseYtCfgProbe("\"OK||2\"")
        assertNull(mainSlot2?.pageId)
        assertEquals(2, mainSlot2?.sessionIndex)

        val badPageId = parseYtCfgProbe("\"OK|not-digits|1\"")
        assertNull(badPageId?.pageId)
        assertEquals(1, badPageId?.sessionIndex)

        assertNull(parseYtCfgProbe("\"NOT_LOGGED_IN\""))
        assertNull(parseYtCfgProbe(null))
    }

    @Test fun legacyWebSessionDeserializesWithoutSessionIndex() {
        val store = MemorySecureStore()
        store.write(
            """{"web":{"cookies":{"SAPISID":"a","SID":"b"},"pageId":"105391234567890123456","account":{"name":"My Brand","handle":"@mybrand"}}}"""
        )
        val repo = AccountRepository(store)
        assertEquals("My Brand", repo.web.value?.name)
        assertEquals("105391234567890123456", repo.webPageId.value)
        assertEquals("105391234567890123456", repo.webAuth()?.pageId)
        assertEquals(0, repo.webAuth()?.sessionIndex)
    }

    @Test fun channelSubtitleFormatsMainAndBrandAccounts() {
        assertEquals("@mybrand · Brand account", channelSubtitle(WebChannel("My Brand", handle = "@mybrand", pageId = "12345")))
        assertEquals("No channel · Main account", channelSubtitle(WebChannel("Personal", hasChannel = false)))
        assertEquals("@main · Main account", channelSubtitle(WebChannel("Main", handle = "@main")))
        assertEquals("Brand account", channelSubtitle(WebChannel("Plain Brand", pageId = "12345")))
    }

    @Test fun channelPickerSelectsBrandAccountAndOpensWebSwitcher() {
        val brand = WebChannel(name = "My Brand", handle = "@mybrand", pageId = "105391234567890123456")
        val personal = WebChannel(name = "Personal", hasChannel = false)
        var picked: WebChannel? = null
        var webSwitcherOpened = false
        compose.setContent {
            StreamTubeTheme(AppSettings()) {
                ChannelPickerContent(
                    channels = listOf(brand, personal),
                    error = null,
                    onSelect = { picked = it },
                    onSwitchOnWeb = { webSwitcherOpened = true },
                )
            }
        }
        compose.onNodeWithText("My Brand").performClick()
        assertEquals("105391234567890123456", picked?.pageId)
        compose.onNodeWithText("Switch on youtube.com instead").performClick()
        assertTrue(webSwitcherOpened)
    }

    @Test fun sameAccountMatchesByHandleThenName() {
        assertTrue(AccountRepository.sameAccount(AccountInfo("Brand One", "@BrandOne"), AccountInfo("Different", "@brandone")))
        assertFalse(AccountRepository.sameAccount(AccountInfo("Same Name", "@first"), AccountInfo("Same Name", "@second")))
        assertTrue(AccountRepository.sameAccount(AccountInfo("My Channel"), AccountInfo("my channel")))
        assertFalse(AccountRepository.sameAccount(AccountInfo("Channel A"), AccountInfo("Channel B")))
    }

    @Test fun multiTvAccountSwitchAndRemove() = runBlocking {
        val brandA = AccountInfo("Brand A", "@branda")
        val brandB = AccountInfo("Brand B", "@brandb")
        val store = MemorySecureStore()
        store.write(
            """{"tv":{"accessToken":"t1","refreshToken":"r1","expiresAt":9999999999999,"account":{"name":"Brand A","handle":"@branda"}},"savedTv":[{"accessToken":"t2","refreshToken":"r2","expiresAt":9999999999999,"account":{"name":"Brand B","handle":"@brandb"}}]}"""
        )
        val repo = AccountRepository(store)
        assertEquals(listOf(brandA, brandB), repo.tvAccounts.value)

        repo.switchTvAccount(brandB)
        assertEquals(brandB, repo.tv.value)
        assertEquals(listOf(brandB, brandA), repo.tvAccounts.value)

        val reloaded = AccountRepository(store)
        assertEquals(brandB, reloaded.tv.value)
        assertEquals(listOf(brandB, brandA), reloaded.tvAccounts.value)

        reloaded.removeTvAccount(brandB)
        assertEquals(brandA, reloaded.tv.value)
        assertEquals(listOf(brandA), reloaded.tvAccounts.value)
    }

    @Test fun tvMatchesActiveChannelAndAutoSync() = runBlocking {
        val tvOnlyStore = MemorySecureStore()
        tvOnlyStore.write(
            """{"tv":{"accessToken":"t1","refreshToken":"r1","expiresAt":9999999999999,"account":{"name":"Brand A","handle":"@branda"}}}"""
        )
        assertTrue(AccountRepository(tvOnlyStore).tvMatchesActiveChannel())

        val store = MemorySecureStore()
        val brandB = AccountInfo("Brand B", "@brandb")
        store.write(
            """{"tv":{"accessToken":"t1","refreshToken":"r1","expiresAt":9999999999999,"account":{"name":"Brand A","handle":"@branda"}},"savedTv":[{"accessToken":"t2","refreshToken":"r2","expiresAt":9999999999999,"account":{"name":"Brand B","handle":"@brandb"}}],"web":{"cookies":{"SAPISID":"a","SID":"b"},"pageId":"105391234567890123456","account":{"name":"Brand B","handle":"@brandb"}}}"""
        )
        val repo = AccountRepository(store)
        assertFalse(repo.tvMatchesActiveChannel())
        assertTrue(repo.selectMatchingTv(brandB))
        assertTrue(repo.tvMatchesActiveChannel())
        assertEquals(brandB, repo.tv.value)
    }

    @Test fun signOutClearsBothWebAndTvSessions() = runBlocking {
        val store = MemorySecureStore()
        store.write(
            """{"tv":{"accessToken":"t1","refreshToken":"r1","expiresAt":9999999999999,"account":{"name":"Brand A","handle":"@branda"}},"savedTv":[{"accessToken":"t2","refreshToken":"r2","expiresAt":9999999999999,"account":{"name":"Brand B","handle":"@brandb"}}],"web":{"cookies":{"SAPISID":"a","SID":"b"},"pageId":"105391234567890123456","account":{"name":"Brand A","handle":"@branda"}}}"""
        )
        val repo = AccountRepository(store)
        assertTrue(repo.signedIn)
        repo.signOut()
        assertFalse(repo.signedIn)
        assertNull(repo.web.value)
        assertNull(repo.tv.value)
        assertEquals(emptyList<AccountInfo>(), repo.tvAccounts.value)
    }

    @Test fun signedInGoogleShowsUnifiedAccountWithoutTvRow() {
        val web = AccountInfo("My Brand", "@mybrand")
        compose.setContent {
            StreamTubeTheme(AppSettings()) {
                SignedIn(
                    web = web,
                    webPageId = "105391234567890123456",
                    tv = null,
                    tvAccounts = emptyList(),
                    onWebSignIn = {},
                    onSwitchChannel = {},
                    onImport = {},
                    onSignOutAll = {},
                )
            }
        }
        compose.onNodeWithText("Channel").assertExists()
        compose.onNodeWithText("Google account").assertExists()
        compose.onNodeWithText("Reconnect").assertExists()
        compose.onNodeWithText("Sync account").assertExists()
        compose.onNodeWithText("Sign out").assertExists()
        compose.onNodeWithText("TV sign-in").assertDoesNotExist()
    }

    @Test fun signedInTvOnlyOffersUpgradeToGoogleSignIn() {
        val tv = AccountInfo("TV Brand", "@tvbrand")
        compose.setContent {
            StreamTubeTheme(AppSettings()) {
                SignedIn(
                    web = null,
                    webPageId = null,
                    tv = tv,
                    tvAccounts = listOf(tv),
                    onWebSignIn = {},
                    onSwitchChannel = {},
                    onImport = {},
                    onSignOutAll = {},
                )
            }
        }
        compose.onNodeWithText("Channel").assertExists()
        compose.onNodeWithText("Switch to Google sign-in").assertExists()
        compose.onNodeWithText("Sync account").assertExists()
        compose.onNodeWithText("Sign out").assertExists()
    }
}
