package com.streamtube.app

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.streamtube.app.data.innertube.WebComment
import com.streamtube.app.data.model.VideoItem
import com.streamtube.app.ui.AppActions
import com.streamtube.app.ui.LocalActions
import com.streamtube.app.ui.LocalContainer
import com.streamtube.app.ui.LocalSettings
import com.streamtube.app.ui.components.ComposerOverlayHost
import com.streamtube.app.ui.components.ComposerOverlayLayer
import com.streamtube.app.ui.components.LocalComposerOverlay
import com.streamtube.app.ui.components.computeLegacyImeBottomPx
import com.streamtube.app.ui.screens.comments.CommentsController
import com.streamtube.app.ui.screens.comments.CommentsSection
import com.streamtube.app.ui.screens.comments.CommentsUi
import com.streamtube.app.ui.screens.watch.LiveChatContent
import com.streamtube.app.ui.screens.watch.LiveChatController
import com.streamtube.app.ui.screens.watch.PanelScaffold
import com.streamtube.app.ui.theme.StreamTubeTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h640dp-normal-notlong-notround-port-night-320dpi-keyshidden-nonav")
class ComposerKeyboardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = ApplicationProvider.getApplicationContext<StreamTubeApp>().container
    private val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val actions = object : AppActions {
        override fun playVideo(video: VideoItem, queue: List<VideoItem>?, queueTitle: String?, startMs: Long?) {}
        override fun playOffline(video: VideoItem, uri: Uri) {}
        override fun openShort(video: VideoItem, list: List<VideoItem>) {}
        override fun openChannel(url: String, name: String?) {}
        override fun openPlaylist(url: String) {}
        override fun openLocalPlaylist(id: Long) {}
        override fun openSearch(query: String?) {}
        override fun openSettings(category: String?) {}
        override fun openHistory() {}
        override fun openAccount() {}
        override fun openDownloads() {}
        override fun openSubscriptionsManager() {}
        override fun showVideoMenu(video: VideoItem, playlistId: Long?, fromHistory: Boolean) {}
        override fun share(title: String, url: String) {}
        override fun openUrl(url: String) {}
        override fun toast(message: String, actionLabel: String?, action: (() -> Unit)?) {}
        override fun back() {}
        override fun handleLink(url: String) = false
    }

    @Before fun warmUp() = warmUpNativeGraphics()

    @After fun tearDown() {
        testScope.cancel()
    }

    private fun mountWatchPanel(
        title: String,
        subtitle: String? = null,
        keyboardInset: Dp = 321.dp,
        panelContent: @androidx.compose.runtime.Composable () -> Unit,
    ): Density {
        lateinit var capturedDensity: Density
        compose.setContent {
            val s by c.settings.settings.collectAsState()
            val overlayHost = remember { ComposerOverlayHost() }
            capturedDensity = LocalDensity.current
            StreamTubeTheme(s) {
                CompositionLocalProvider(
                    LocalContainer provides c,
                    LocalSettings provides s,
                    LocalActions provides actions,
                    LocalComposerOverlay provides overlayHost,
                ) {
                    Box(Modifier.size(360.dp, 640.dp).background(MaterialTheme.colorScheme.background)) {
                        Column(Modifier.fillMaxSize()) {
                            // Status bar (24dp) + 16:9 portrait video (202.5dp)
                            Box(Modifier.fillMaxWidth().height(24.dp).background(Color.Black))
                            Box(Modifier.fillMaxWidth().height(202.5.dp).background(Color.DarkGray))
                            Box(Modifier.fillMaxWidth().weight(1f)) {
                                PanelScaffold(title, subtitle = subtitle, onClose = {}) {
                                    panelContent()
                                }
                            }
                        }
                        ComposerOverlayLayer(overlayHost, bottomInsetOverride = keyboardInset)
                    }
                }
            }
        }
        compose.waitForIdle()
        return capturedDensity
    }

    private fun assertAboveKeyboard(tag: String, density: Density, minHeight: Dp, maxBottom: Dp = 320.dp) {
        val bounds = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val minHeightPx = with(density) { minHeight.toPx() }
        val maxBottomPx = with(density) { maxBottom.toPx() }
        assertTrue("$tag top (${bounds.top}) should be >= 0", bounds.top >= 0f)
        assertTrue("$tag height (${bounds.height}) should be >= $minHeightPx", bounds.height >= minHeightPx)
        assertTrue("$tag bottom (${bounds.bottom}) should be <= $maxBottomPx", bounds.bottom <= maxBottomPx)
    }

    @Test fun commentComposerStaysAboveTallKeyboardOnCompactScreen() {
        val ctrl = CommentsController(testScope, c, "vid-compact")
        ctrl.seedForTest(CommentsUi(loaded = true, signedIn = true, canComment = true))
        val density = mountWatchPanel("Comments", subtitle = "101") {
            CommentsSection(ctrl, onLink = {})
        }

        compose.onNodeWithTag("comment_composer_trigger").performClick()
        compose.onNodeWithTag("comment_composer_input").performTextInput("Hello from compact screen")
        compose.waitForIdle()

        assertAboveKeyboard("comment_composer_input", density, minHeight = 16.dp)
        assertAboveKeyboard("comment_composer_send", density, minHeight = 16.dp)
        compose.onNodeWithTag("comment_composer_send").assertIsEnabled()
    }

    @Test fun replyComposerWithBannerStaysAboveTallKeyboard() {
        val comment = WebComment(
            id = "c1",
            author = "@creator",
            authorChannelId = null,
            authorAvatar = null,
            text = "Great video",
            published = "1h ago",
            likes = "5",
            replyCount = "",
            repliesToken = null,
            isCreator = false,
            verified = false,
            pinned = false,
            hearted = false,
            image = null,
            liked = false,
            likeActions = emptyList(),
            unlikeActions = emptyList(),
            replyParams = "rp1",
        )
        val ctrl = CommentsController(testScope, c, "vid-reply")
        ctrl.seedForTest(CommentsUi(loaded = true, signedIn = true, canComment = true, items = listOf(comment)))
        val density = mountWatchPanel("Comments", subtitle = "1") {
            CommentsSection(ctrl, onLink = {})
        }

        compose.onNode(hasContentDescription("Reply")).performClick()
        compose.waitForIdle()

        val bannerBounds = compose.onNodeWithText("Replying to @creator").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val maxBottomPx = with(density) { 320.dp.toPx() }
        assertTrue("Reply banner should have positive height (${bannerBounds.height})", bannerBounds.height > 0f)
        assertTrue("Reply banner bottom (${bannerBounds.bottom}) should be <= $maxBottomPx", bannerBounds.bottom <= maxBottomPx)
        assertAboveKeyboard("comment_composer_input", density, minHeight = 16.dp)
        assertAboveKeyboard("comment_composer_send", density, minHeight = 16.dp)
        compose.onNodeWithTag("comment_composer_send").assertIsEnabled()
    }

    @Test fun dismissingOverlayPreservesDraftText() {
        val ctrl = CommentsController(testScope, c, "vid-draft")
        ctrl.seedForTest(CommentsUi(loaded = true, signedIn = true, canComment = true))
        mountWatchPanel("Comments") {
            CommentsSection(ctrl, onLink = {})
        }

        compose.onNodeWithTag("comment_composer_trigger").performClick()
        compose.onNodeWithTag("comment_composer_input").performTextInput("Unsent draft")
        compose.onNodeWithTag("composer_overlay_scrim").performClick()
        compose.waitForIdle()

        compose.onNodeWithTag("comment_composer_input").assertDoesNotExist()
        compose.onNodeWithText("Unsent draft").assertIsDisplayed()
    }

    @Test fun liveChatComposerStaysAboveTallKeyboardOnCompactScreen() {
        val chat = LiveChatController(testScope, c, "live-1", "https://www.youtube.com/channel/UC1")
        val density = mountWatchPanel("Live chat") {
            LiveChatContent(chat, signedInOverride = true)
        }

        compose.onNodeWithTag("live_chat_composer_trigger").performClick()
        compose.onNodeWithTag("live_chat_composer_input").performTextInput("Hi chat")
        compose.waitForIdle()

        assertAboveKeyboard("live_chat_composer_input", density, minHeight = 32.dp)
        assertAboveKeyboard("live_chat_composer_send", density, minHeight = 32.dp)
        compose.onNodeWithTag("live_chat_composer_send").assertIsEnabled()
    }

    @Test fun legacyImeBottomCalculation() {
        // Full-screen unresized view covered from below by IME
        assertEquals(642, computeLegacyImeBottomPx(0, 1280, 638, 1190))
        // Full-screen view with no keyboard occlusion
        assertEquals(0, computeLegacyImeBottomPx(0, 1280, 1280, 1232))
        // View already shrunk by adjustResize -> no double padding
        assertEquals(0, computeLegacyImeBottomPx(0, 638, 638, 590))
        // Bottom split-screen window partially occluded by IME
        assertEquals(380, computeLegacyImeBottomPx(640, 640, 900, 260))
        // Top split-screen window above IME
        assertEquals(0, computeLegacyImeBottomPx(0, 640, 900, 900))
        // Zero/invalid heights
        assertEquals(0, computeLegacyImeBottomPx(0, 0, 500, 500))
        assertEquals(0, computeLegacyImeBottomPx(0, 1280, 0, 0))
    }
}
