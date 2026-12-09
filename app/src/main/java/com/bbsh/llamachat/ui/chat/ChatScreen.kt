package com.bbsh.llamachat.ui.chat

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.bbsh.llamachat.helpers.GenerationStats
import com.bbsh.llamachat.helpers.MemoryStats
import com.bbsh.llamachat.ui.theme.LlamaChatTheme
import com.bbsh.llamachat.ui.theme.StatusColors
import com.bbsh.llamachat.viewmodels.ChatMessage
import com.bbsh.llamachat.viewmodels.ChatUiState

/** Stateless: everything comes from [ChatUiState]; only the unsent draft lives here. */
@Composable
fun ChatScreen(
    state: ChatUiState,
    memory: MemoryStats?,
    onLoadModel: () -> Unit,
    onSend: (String) -> Unit,
    onNewChat: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Surface also sets the default text color (onBackground); without it, text with no
    // explicit color is drawn black.
    Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            ChatTopBar(state, onLoadModel, onNewChat)

            Box(
                Modifier
                    .weight(1f)
                    .dismissKeyboardOnTouch(),
            ) {
                if (state.messages.isEmpty()) {
                    EmptyState(state, onLoadModel = onLoadModel)
                } else {
                    MessageList(state)
                }
            }

            if (state.messages.isNotEmpty()) {
                StatsPanel(state, memory, Modifier.padding(horizontal = 12.dp))
            }
            Composer(state, onSend)
        }
    }
}

/**
 * Hides the keyboard when a touch in this area ends (a tap, or the end of a scroll).
 * Watches in the Initial pass without consuming, so taps, scrolling and text selection
 * inside still work.
 */
private fun Modifier.dismissKeyboardOnTouch(): Modifier = composed {
    val focusManager = LocalFocusManager.current
    pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
            } while (event.changes.any { it.pressed })
            focusManager.clearFocus()
        }
    }
}

@Composable
private fun ChatTopBar(state: ChatUiState, onLoadModel: () -> Unit, onNewChat: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LlamaLogo(size = 40.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("LLaMA Chat", style = MaterialTheme.typography.titleMedium)
            ModelStatus(state)
        }
        if (state.isModelLoaded) {
            IconButton(onClick = onNewChat, enabled = state.canStartNewChat) {
                Icon(Icons.Filled.Edit, contentDescription = "New chat")
            }
        }
        Spacer(Modifier.width(4.dp))
        FilledTonalButton(
            onClick = onLoadModel,
            enabled = state.canLoadModel,
            contentPadding = PaddingValues(start = 12.dp, end = 16.dp),
            colors = ButtonDefaults.filledTonalButtonColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.primary,
            ),
        ) {
            Icon(
                if (state.isModelLoaded) Icons.Filled.Refresh else Icons.Filled.Add,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(if (state.isModelLoaded) "Switch" else "Model")
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun ModelStatus(state: ChatUiState) {
    val (color, text, busy) = when {
        state.isGenerating -> Triple(StatusColors.Busy, "Generating…", true)
        state.isModelLoaded -> Triple(StatusColors.Ready, state.modelName ?: "Model ready", false)
        state.isBusy -> Triple(StatusColors.Busy, "Loading ${state.modelName ?: "model"}…", true)
        else -> Triple(StatusColors.Idle, "No model loaded", false)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        StatusDot(color, pulsing = busy)
        Spacer(Modifier.width(6.dp))
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis,
        )
    }
}

@Composable
private fun EmptyState(state: ChatUiState, onLoadModel: () -> Unit) {
    val ready = state.isModelLoaded
    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        LlamaLogo(size = 84.dp)
        Spacer(Modifier.height(24.dp))
        Text(
            if (ready) "What's on your mind?" else "Chat with a local LLM",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            if (ready) "${state.modelName ?: "The model"} is loaded. Send a message to start a new chat."
            else "Pick a GGUF model from your device. Everything runs offline, right on this phone.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (!ready) {
            Spacer(Modifier.height(28.dp))
            GradientButton(text = "Load model", enabled = state.canLoadModel, onClick = onLoadModel)
        }
    }
}

@Composable
private fun MessageList(state: ChatUiState) {
    val messages = state.messages
    val listState = rememberLazyListState()

    // Reversed layout: the newest item sits at the bottom and stays there when the
    // keyboard opens. Index 0 is the newest item.
    val itemCount = messages.size + if (state.isGenerating) 1 else 0
    LaunchedEffect(itemCount) {
        if (itemCount > 0) listState.animateScrollToItem(0)
    }

    LazyColumn(
        state = listState,
        reverseLayout = true,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 12.dp),
    ) {
        if (state.isGenerating) {
            item(key = "typing") {
                val afterAssistant = messages.lastOrNull()?.sender == ChatMessage.Sender.ASSISTANT
                TypingBubble(
                    generation = state.generation,
                    showAvatar = !afterAssistant,
                    modifier = Modifier
                        .animateItem()
                        .padding(top = if (afterAssistant) 4.dp else 14.dp),
                )
            }
        }
        // Messages are only ever appended, so the index is a stable key.
        items(count = messages.size, key = { messages.size - 1 - it }) { reversedIndex ->
            val index = messages.size - 1 - reversedIndex
            val message = messages[index]
            val sameAsPrevious = index > 0 && messages[index - 1].sender == message.sender
            val itemModifier = Modifier
                .animateItem()
                .padding(top = if (index == 0) 0.dp else if (sameAsPrevious) 4.dp else 14.dp)
            when (message.sender) {
                ChatMessage.Sender.USER -> UserBubble(message.text, itemModifier)
                ChatMessage.Sender.ASSISTANT -> AssistantBubble(
                    message.text,
                    showAvatar = !sameAsPrevious,
                    truncated = message.isTruncated,
                    modifier = itemModifier,
                )
                ChatMessage.Sender.SYSTEM -> SystemNote(message.text, message.isError, itemModifier)
            }
        }
    }
}

@Composable
private fun Composer(state: ChatUiState, onSend: (String) -> Unit) {
    var draft by rememberSaveable { mutableStateOf("") }
    val sendEnabled = state.canSend && draft.isNotBlank()
    val send = {
        if (sendEnabled) {
            onSend(draft)
            draft = ""
        }
    }

    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        TextField(
            value = draft,
            onValueChange = { draft = it },
            modifier = Modifier.weight(1f),
            placeholder = {
                Text(
                    when {
                        state.isModelLoaded -> "Message"
                        state.isBusy -> "Loading model…"
                        else -> "Load a model to start chatting"
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            textStyle = MaterialTheme.typography.bodyLarge,
            shape = RoundedCornerShape(28.dp),
            maxLines = 6,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            colors = TextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
                disabledIndicatorColor = Color.Transparent,
                cursorColor = MaterialTheme.colorScheme.primary,
            ),
        )
        Spacer(Modifier.width(8.dp))
        SendButton(
            enabled = sendEnabled,
            working = state.isGenerating,
            onClick = send,
            modifier = Modifier.padding(bottom = 2.dp),
        )
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF0D0E12, heightDp = 760)
@Composable
private fun ChatScreenPreview() {
    LlamaChatTheme {
        ChatScreen(
            state = ChatUiState(
                messages = listOf(
                    ChatMessage(ChatMessage.Sender.SYSTEM, "Model loaded and ready! (2.4 s)"),
                    ChatMessage(ChatMessage.Sender.USER, "What is a GGUF file?"),
                    ChatMessage(
                        ChatMessage.Sender.ASSISTANT,
                        "GGUF is a binary file format for storing LLM weights and metadata, " +
                            "designed for fast loading with llama.cpp.",
                    ),
                    ChatMessage(ChatMessage.Sender.USER, "Can it run on my phone?"),
                ),
                isModelLoaded = true,
                modelName = "qwen2.5-1.5b-instruct-q4_k_m.gguf",
                isBusy = true,
                isGenerating = true,
                generation = GenerationStats(
                    promptTokens = 164, reusedTokens = 140, generatedTokens = 37, contextSize = 4096, tokensPerSecond = 14.2,
                ),
                sessionTokens = 412,
            ),
            memory = MemoryStats(appBytes = 1_350_000_000, deviceAvailableBytes = 3_100_000_000, deviceTotalBytes = 8_000_000_000),
            onLoadModel = {},
            onSend = {},
            onNewChat = {},
        )
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF0D0E12, heightDp = 760)
@Composable
private fun EmptyChatScreenPreview() {
    LlamaChatTheme {
        ChatScreen(state = ChatUiState(), memory = null, onLoadModel = {}, onSend = {}, onNewChat = {})
    }
}
