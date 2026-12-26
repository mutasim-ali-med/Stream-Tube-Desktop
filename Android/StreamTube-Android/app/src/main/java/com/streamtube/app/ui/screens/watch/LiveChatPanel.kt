package com.streamtube.app.ui.screens.watch

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.foundation.text.appendInlineContent
import com.streamtube.app.data.innertube.ChatMessage
import com.streamtube.app.data.innertube.ChatRole
import com.streamtube.app.ui.FocusSurface
import com.streamtube.app.ui.LocalActions
import com.streamtube.app.ui.LocalContainer
import com.streamtube.app.ui.components.Avatar
import com.streamtube.app.ui.components.ChipRow
import com.streamtube.app.ui.components.ComposerOverlayEffect
import com.streamtube.app.ui.components.ComposerOverlayHost
import com.streamtube.app.ui.components.ComposerOverlayLayer
import com.streamtube.app.ui.components.LocalComposerOverlay
import com.streamtube.app.ui.theme.StreamTubeTheme
import kotlinx.coroutines.launch

/** The watch page's entry to a live stream's chat: the newest message. */
@Composable
fun LiveChatTeaser(ctrl: LiveChatController, onClick: () -> Unit) {
    val st by ctrl.state.collectAsState()
    FocusSurface(
        onClick = onClick, shape = RoundedCornerShape(12.dp), color = StreamTubeTheme.extra.chip,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).background(Color(0xFFFF0033), RoundedCornerShape(4.dp)))
                Spacer(Modifier.width(8.dp))
                Text("Live chat", style = MaterialTheme.typography.titleSmall)
            }
            Spacer(Modifier.height(8.dp))
            val last = st.messages.lastOrNull()
            when {
                last != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Avatar(last.authorPhoto, 24.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(line(last), style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis, inlineContent = emojiContent(last))
                }
                st.unavailable -> Text("Chat is turned off for this stream.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                st.error != null -> Text(st.error!!, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                else -> Text("Waiting for messages…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
fun LiveChatPanel(vm: WatchViewModel, onClose: () -> Unit) {
    val ctrl by vm.liveChat.collectAsState()
    val chat = ctrl ?: return
    PanelScaffold("Live chat", onClose = onClose) { LiveChatContent(chat) }
}

@Composable
fun LiveChatContent(chat: LiveChatController, modifier: Modifier = Modifier, signedInOverride: Boolean? = null) {
    val c = LocalContainer.current
    val actions = LocalActions.current
    val st by chat.state.collectAsState()
    val signedIn by c.account.account.collectAsState(null)
    val isSignedIn = signedInOverride ?: (signedIn != null)
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var draft by rememberSaveable(chat.videoId) { mutableStateOf("") }
    var composing by remember(chat) { mutableStateOf(false) }
    val parentHost = LocalComposerOverlay.current
    val fallbackHost = remember { ComposerOverlayHost() }
    val activeHost = parentHost ?: fallbackHost

    val send: () -> Unit = {
        val text = draft.trim()
        if (text.isNotEmpty() && !st.sending) scope.launch {
            val err = chat.send(text)
            when {
                err == null -> {
                    draft = ""
                    composing = false
                }
                err.contains("Sign in with Google") -> actions.toast(err, "Sign in") {
                    composing = false
                    actions.openAccount()
                }
                else -> actions.toast(err)
            }
        }
    }

    ComposerOverlayEffect(
        host = activeHost,
        active = composing && isSignedIn && !st.unavailable,
        onDismiss = { composing = false },
    ) { _ ->
        ActiveLiveChatComposer(
            draft = draft,
            onDraft = { if (it.length <= 200) draft = it },
            sending = st.sending,
            onSend = send,
        )
    }

    // New messages arrive at the bottom; follow them unless the user scrolled up to read.
    val newest = st.messages.lastOrNull()?.id
    LaunchedEffect(newest) { if (list.firstVisibleItemIndex <= 2) list.scrollToItem(0) }

    Box(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            ChipRow(listOf("Top chat", "Live chat"), if (st.top) 0 else 1, { chat.setTop(it == 0) }, Modifier.padding(vertical = 6.dp))
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    st.messages.isEmpty() && st.loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                    st.messages.isEmpty() -> Text(
                        when { st.unavailable -> "Chat is turned off for this stream."; st.error != null -> st.error!!; else -> "No messages yet" },
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.Center).padding(24.dp),
                    )
                    else -> LazyColumn(
                        state = list, reverseLayout = true, modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(st.messages.asReversed(), key = { it.id.ifEmpty { it.hashCode().toString() } }) { m -> ChatRow(m) }
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).navigationBarsPadding().padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!isSignedIn) {
                    OutlinedButton(onClick = { actions.openAccount() }, modifier = Modifier.fillMaxWidth()) { Text("Sign in to chat") }
                } else {
                    Box(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(24.dp))
                            .background(StreamTubeTheme.extra.chip)
                            .testTag("live_chat_composer_trigger")
                            .clickable(enabled = !st.unavailable) { composing = true }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                    ) {
                        Text(
                            draft.ifEmpty { "Chat…" },
                            color = if (draft.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = send, enabled = draft.isNotBlank() && !st.sending) {
                        if (st.sending) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        else Icon(Icons.AutoMirrored.Filled.Send, "Send")
                    }
                }
            }
        }
        if (parentHost == null) ComposerOverlayLayer(fallbackHost)
    }
}

@Composable
private fun ActiveLiveChatComposer(
    draft: String,
    onDraft: (String) -> Unit,
    sending: Boolean,
    onSend: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) {
        runCatching { focus.requestFocus() }
        keyboard?.show()
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextField(
            value = draft,
            onValueChange = onDraft,
            placeholder = { Text("Chat…") },
            singleLine = true,
            shape = RoundedCornerShape(24.dp),
            colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { keyboard?.hide(); onSend() }),
            modifier = Modifier.weight(1f).focusRequester(focus).testTag("live_chat_composer_input"),
        )
        IconButton(
            onClick = { keyboard?.hide(); onSend() },
            enabled = draft.isNotBlank() && !sending,
            modifier = Modifier.testTag("live_chat_composer_send"),
        ) {
            if (sending) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            else Icon(Icons.AutoMirrored.Filled.Send, "Send")
        }
    }
}

@Composable
private fun ChatRow(m: ChatMessage) {
    val paid = m.paid != null
    Row(
        Modifier.fillMaxWidth().then(
            if (paid) Modifier.background(Color(0xFFFFCA28).copy(alpha = 0.22f), RoundedCornerShape(8.dp)).padding(8.dp) else Modifier
        ),
        verticalAlignment = Alignment.Top,
    ) {
        Avatar(m.authorPhoto, 24.dp)
        Spacer(Modifier.width(10.dp))
        Text(line(m), style = MaterialTheme.typography.bodyMedium, inlineContent = emojiContent(m))
    }
}

@Composable
private fun line(m: ChatMessage) = buildAnnotatedString {
    val color = when (m.role) {
        ChatRole.Owner -> Color(0xFFFFD600)
        ChatRole.Moderator -> Color(0xFF5E84F1)
        ChatRole.Member -> Color(0xFF2BA640)
        ChatRole.Viewer -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    withStyle(SpanStyle(color = color, fontWeight = FontWeight.Medium)) { append(m.author + if (m.verified) " ✓" else "") }
    if (m.paid != null) withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append("  ${m.paid}") }
    append("  ")
    if (m.emojis.isEmpty()) { append(m.text); return@buildAnnotatedString }
    // Custom emoji are pictures, drawn in the line where their shortcut stands.
    val pattern = Regex(m.emojis.keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) })
    var at = 0
    for (hit in pattern.findAll(m.text)) {
        append(m.text, at, hit.range.first)
        appendInlineContent("emoji:" + hit.value, hit.value)
        at = hit.range.last + 1
    }
    append(m.text, at, m.text.length)
}

private fun emojiContent(m: ChatMessage): Map<String, androidx.compose.foundation.text.InlineTextContent> =
    m.emojis.entries.associate { (shortcut, url) ->
        "emoji:$shortcut" to androidx.compose.foundation.text.InlineTextContent(
            androidx.compose.ui.text.Placeholder(1.35.em, 1.35.em, androidx.compose.ui.text.PlaceholderVerticalAlign.TextCenter)
        ) {
            coil3.compose.AsyncImage(model = url, contentDescription = shortcut, modifier = Modifier.fillMaxSize())
        }
    }
