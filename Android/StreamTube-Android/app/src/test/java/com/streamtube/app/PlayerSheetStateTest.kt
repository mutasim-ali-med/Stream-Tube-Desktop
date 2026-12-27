package com.streamtube.app

import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.ui.unit.dp
import com.streamtube.app.ui.screens.watch.PlayerSheetState
import com.streamtube.app.ui.screens.watch.SheetProgress
import com.streamtube.app.ui.screens.watch.fullscreenPanelWidth
import com.streamtube.app.ui.screens.watch.shouldSnapToExpanded
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerSheetStateTest {
    @Test fun fullscreenTransitionDoesNotUndoCollapse() {
        val clock = BroadcastFrameClock()
        runBlocking(clock) {
            val sheet = PlayerSheetState(screenWidthDp = 800)
            sheet.fullscreen = true
            val collapse = launch(start = CoroutineStart.UNDISPATCHED) { sheet.collapse() }
            clock.sendFrame(0L)
            yield()
            clock.sendFrame(32_000_000L)
            yield()
            assertFalse(sheet.fullscreen)
            assertTrue(sheet.progress.value in 0.01f..0.99f)
            assertEquals(0f, sheet.progress.targetValue, 0f)
            assertFalse(shouldSnapToExpanded(sheet.progress))
            val midpoint = sheet.progress.value
            sheet.progress.finishInterruptedCollapse()
            assertEquals(midpoint, sheet.progress.value, 0f)
            clock.sendFrame(1_000_000_000L)
            yield()
            assertTrue(collapse.isCompleted && !collapse.isCancelled)
            assertEquals(0f, sheet.progress.value, 0f)
        }
    }

    @Test fun reentryFinishesAnInterruptedCollapse() {
        val clock = BroadcastFrameClock()
        runBlocking(clock) {
            val sheet = PlayerSheetState(screenWidthDp = 800)
            sheet.fullscreen = true
            val collapse = launch(start = CoroutineStart.UNDISPATCHED) { sheet.collapse() }
            clock.sendFrame(0L)
            yield()
            clock.sendFrame(32_000_000L)
            yield()
            collapse.cancelAndJoin()
            assertTrue(sheet.progress.value in 0.01f..0.99f)
            assertEquals(0f, sheet.progress.targetValue, 0f)
            assertFalse(shouldSnapToExpanded(sheet.progress))
            sheet.progress.finishInterruptedCollapse()
            assertEquals(0f, sheet.progress.value, 0f)
        }
    }

    @Test fun rotationCanFinishAnInterruptedExpand() {
        val clock = BroadcastFrameClock()
        runBlocking(clock) {
            val progress = SheetProgress(0f)
            val expand = launch(start = CoroutineStart.UNDISPATCHED) { progress.animateTo(1f) }
            clock.sendFrame(0L)
            yield()
            clock.sendFrame(32_000_000L)
            yield()
            expand.cancelAndJoin()
            assertTrue(shouldSnapToExpanded(progress))
            progress.snapTo(1f)
            assertFalse(shouldSnapToExpanded(progress))
        }
    }

    @Test fun dragIsNotAnExpand() {
        val progress = SheetProgress(1f)
        progress.dragBy(-0.4f)
        assertFalse(shouldSnapToExpanded(progress))
        progress.finishInterruptedCollapse()
        assertEquals(0.6f, progress.value, 0f)
        assertEquals(0.6f, progress.targetValue, 0f)
    }

    @Test fun cancelledFloatDragRestoresVisiblePositionWhenDocked() = runBlocking {
        val sheet = PlayerSheetState(screenWidthDp = 360)
        sheet.progress.snapTo(0f)
        sheet.floatY = 560f
        sheet.dismiss = 0.6f
        sheet.cancelFloatDrag(10f, 500f)
        assertEquals(0f, sheet.dismiss, 0f)
        assertEquals(500f, sheet.floatY, 0f)
    }

    @Test fun fullscreenPanelWidthLeavesRoomForPlayerControls() {
        assertEquals(0f, fullscreenPanelWidth(360.dp).value, 0.01f)
        assertEquals(0f, fullscreenPanelWidth(559.dp).value, 0f)
        assertEquals(260f, fullscreenPanelWidth(560.dp).value, 0f)
        val compact = fullscreenPanelWidth(640.dp).value
        assertEquals(268.8f, compact, 0.01f)
        assertTrue(640f - compact > 360f)
        assertEquals(440f, fullscreenPanelWidth(1200.dp).value, 0.01f)
    }

    @Test fun sheetProgressAndGestureStateStayClean() = runBlocking {
        val progress = SheetProgress(1f)
        progress.dragBy(0.5f)
        assertEquals(1f, progress.value, 0.001f)
        progress.dragBy(-1.5f)
        assertEquals(0f, progress.value, 0.001f)
        progress.snapTo(0.4f)
        assertEquals(0.4f, progress.value, 0.001f)
        progress.stop()
        assertEquals(0.4f, progress.targetValue, 0.001f)

        val sheet = PlayerSheetState(screenWidthDp = 360)
        sheet.pullUp = 0.7f
        sheet.dismiss = 0.3f
        sheet.fsPull = 0.5f
        sheet.clearTransientGestures()
        assertEquals(0f, sheet.pullUp, 0.001f)
        assertEquals(0f, sheet.dismiss, 0.001f)
        assertEquals(0f, sheet.fsPull, 0.001f)
    }
}
