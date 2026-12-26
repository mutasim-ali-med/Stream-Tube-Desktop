package com.streamtube.app.ui.components

import android.graphics.Rect
import android.os.Build
import android.view.ViewTreeObserver
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.streamtube.app.ui.theme.StreamTubeTheme

/** Hosts a single active text composer docked above the software keyboard. */
@Stable
class ComposerOverlayHost {
    internal class Entry(
        val owner: Any,
        val onDismiss: () -> Unit,
        val content: @Composable (availableHeight: Dp) -> Unit,
    )

    internal var entry by mutableStateOf<Entry?>(null)
        private set

    fun show(
        owner: Any,
        onDismiss: () -> Unit,
        content: @Composable (availableHeight: Dp) -> Unit,
    ) {
        entry = Entry(owner, onDismiss, content)
    }

    fun clear(owner: Any) {
        if (entry?.owner === owner) entry = null
    }
}

val LocalComposerOverlay = staticCompositionLocalOf<ComposerOverlayHost?> { null }

/** Registers [content] with [host] while [active] is true, clearing automatically on dispose. */
@Composable
fun ComposerOverlayEffect(
    host: ComposerOverlayHost,
    active: Boolean,
    onDismiss: () -> Unit,
    content: @Composable (availableHeight: Dp) -> Unit,
) {
    val owner = remember { Any() }
    val latestDismiss by rememberUpdatedState(onDismiss)
    val latestContent by rememberUpdatedState(content)
    LaunchedEffect(host, active) {
        if (active) {
            host.show(
                owner = owner,
                onDismiss = { latestDismiss() },
                content = { h -> latestContent(h) },
            )
        } else {
            host.clear(owner)
        }
    }
    DisposableEffect(host, owner) {
        onDispose { host.clear(owner) }
    }
}

/**
 * Computes how many pixels of [viewHeight] are covered from below by an overlaid IME window.
 * Using the view's own bounds (not the root view's) avoids double-padding when adjustResize
 * has already shrunk the view and handles split-screen placement cleanly.
 */
internal fun computeLegacyImeBottomPx(
    viewTopOnScreen: Int,
    viewHeight: Int,
    visibleFrameBottom: Int,
    visibleFrameHeight: Int,
): Int {
    if (viewHeight <= 0 || visibleFrameHeight <= 0) return 0
    val occluded = (viewTopOnScreen + viewHeight - visibleFrameBottom).coerceAtLeast(0)
    return if (occluded < viewHeight) occluded else 0
}

@Composable
internal fun rememberImeBottomPadding(): Dp {
    val density = LocalDensity.current
    val insetsBottomPx = WindowInsets.navigationBars.union(WindowInsets.ime).getBottom(density)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        return with(density) { insetsBottomPx.toDp() }
    }
    val view = LocalView.current
    var legacyBottomPx by remember(view) { mutableIntStateOf(0) }
    DisposableEffect(view) {
        val rect = Rect()
        val loc = IntArray(2)
        val listener = ViewTreeObserver.OnGlobalLayoutListener {
            if (!view.isAttachedToWindow || view.height <= 0) return@OnGlobalLayoutListener
            runCatching {
                view.getWindowVisibleDisplayFrame(rect)
                view.getLocationOnScreen(loc)
                legacyBottomPx = computeLegacyImeBottomPx(loc[1], view.height, rect.bottom, rect.height())
            }
        }
        view.viewTreeObserver.addOnGlobalLayoutListener(listener)
        listener.onGlobalLayout()
        onDispose {
            if (view.viewTreeObserver.isAlive) {
                view.viewTreeObserver.removeOnGlobalLayoutListener(listener)
            }
        }
    }
    return with(density) { maxOf(insetsBottomPx, legacyBottomPx).toDp() }
}

/** Full-screen layer that floats the active composer directly above the IME and navigation bar. */
@Composable
fun ComposerOverlayLayer(
    host: ComposerOverlayHost,
    modifier: Modifier = Modifier,
    bottomInsetOverride: Dp? = null,
) {
    val entry = host.entry ?: return
    val keyboard = LocalSoftwareKeyboardController.current
    val dismiss = {
        keyboard?.hide()
        entry.onDismiss()
    }
    BackHandler(enabled = true, onBack = dismiss)
    val bottomInset = bottomInsetOverride ?: rememberImeBottomPadding()
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val horizontalInsets = WindowInsets.navigationBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal)
    val scrimInteraction = remember { MutableInteractionSource() }
    val panelInteraction = remember { MutableInteractionSource() }

    Box(modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.35f))
                .testTag("composer_overlay_scrim")
                .clickable(interactionSource = scrimInteraction, indication = null, onClick = dismiss),
        )
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .padding(top = topInset),
            contentAlignment = Alignment.BottomCenter,
        ) {
            val availableAboveIme = (maxHeight - bottomInset).coerceAtLeast(0.dp)
            Box(
                Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainer)
                    .clickable(interactionSource = panelInteraction, indication = null, onClick = {})
                    .padding(bottom = bottomInset)
                    .windowInsetsPadding(horizontalInsets),
            ) {
                Column(Modifier.fillMaxWidth().heightIn(max = availableAboveIme)) {
                    Box(Modifier.fillMaxWidth().height(1.dp).background(StreamTubeTheme.extra.divider))
                    entry.content((availableAboveIme - 1.dp).coerceAtLeast(0.dp))
                }
            }
        }
    }
}
