package com.bbsh.llamachat.ui.chat

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bbsh.llamachat.helpers.GenerationStats
import com.bbsh.llamachat.helpers.LlamaChatEngine
import com.bbsh.llamachat.helpers.MemoryStats
import com.bbsh.llamachat.ui.theme.AccentGradient
import com.bbsh.llamachat.ui.theme.OnAccent
import com.bbsh.llamachat.ui.theme.StatTextStyle
import com.bbsh.llamachat.viewmodels.ChatUiState

private val UserBubbleShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomEnd = 6.dp, bottomStart = 20.dp)
private val AssistantBubbleShape = RoundedCornerShape(topStart = 6.dp, topEnd = 20.dp, bottomEnd = 20.dp, bottomStart = 20.dp)
private val AvatarSize = 28.dp
private val BubblePadding = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)

@Composable
internal fun LlamaLogo(size: Dp, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(size)
            .background(AccentGradient, RoundedCornerShape(size * 0.3f)),
        contentAlignment = Alignment.Center,
    ) {
        Text("🦙", fontSize = (size.value * 0.5f).sp)
    }
}

@Composable
internal fun StatusDot(color: Color, pulsing: Boolean) {
    val alpha = if (pulsing) {
        val transition = rememberInfiniteTransition(label = "statusPulse")
        val a by transition.animateFloat(
            initialValue = 1f,
            targetValue = 0.3f,
            animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
            label = "statusAlpha",
        )
        a
    } else {
        1f
    }
    Box(
        Modifier
            .size(8.dp)
            .graphicsLayer { this.alpha = alpha }
            .background(color, CircleShape),
    )
}

@Composable
internal fun GradientButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .alpha(if (enabled) 1f else 0.4f)
            .clip(CircleShape)
            .background(AccentGradient)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(start = 20.dp, end = 24.dp, top = 14.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.Add, contentDescription = null, tint = OnAccent, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(text, color = OnAccent, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
internal fun SendButton(enabled: Boolean, working: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(52.dp)
            .clip(CircleShape)
            .background(if (enabled) AccentGradient else SolidColor(MaterialTheme.colorScheme.surfaceContainerHigh))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (working) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.primary,
            )
        } else {
            Icon(
                Icons.AutoMirrored.Filled.Send,
                contentDescription = "Send",
                tint = if (enabled) OnAccent else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

@Composable
internal fun UserBubble(text: String, modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .padding(start = 48.dp),
        contentAlignment = Alignment.CenterEnd,
    ) {
        SelectionContainer {
            Text(
                text,
                color = OnAccent,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier
                    .background(AccentGradient, UserBubbleShape)
                    .then(BubblePadding),
            )
        }
    }
}

@Composable
private fun AssistantRow(showAvatar: Boolean, modifier: Modifier, content: @Composable () -> Unit) {
    Row(
        modifier
            .fillMaxWidth()
            .padding(end = 32.dp),
        verticalAlignment = Alignment.Top,
    ) {
        if (showAvatar) LlamaLogo(size = AvatarSize) else Spacer(Modifier.width(AvatarSize))
        Spacer(Modifier.width(8.dp))
        Box(
            Modifier
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, AssistantBubbleShape)
                .then(BubblePadding),
        ) {
            content()
        }
    }
}

@Composable
internal fun AssistantBubble(text: String, showAvatar: Boolean, truncated: Boolean, modifier: Modifier = Modifier) {
    AssistantRow(showAvatar, modifier) {
        Column {
            SelectionContainer {
                Text(text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            }
            if (truncated) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "Cut off at the reply limit (${formatCount(LlamaChatEngine.MAX_TOKENS)} tokens)",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
        }
    }
}

/** Stands in for the reply until it is finished: the engine returns the text only at the end. */
@Composable
internal fun TypingBubble(generation: GenerationStats?, showAvatar: Boolean, modifier: Modifier = Modifier) {
    AssistantRow(showAvatar, modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TypingDots()
            Spacer(Modifier.width(12.dp))
            Text(
                if (generation == null) "reading prompt…"
                else "${formatCount(generation.generatedTokens)} tokens · ${formatSpeed(generation.tokensPerSecond)}",
                style = StatTextStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TypingDots() {
    val transition = rememberInfiniteTransition(label = "typing")
    val color = MaterialTheme.colorScheme.primary
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.height(22.dp), verticalAlignment = Alignment.CenterVertically) {
        repeat(3) { i ->
            val dotAlpha by transition.animateFloat(
                initialValue = 0.25f,
                targetValue = 0.25f,
                animationSpec = infiniteRepeatable(
                    animation = keyframes {
                        durationMillis = 1200
                        0.25f at 0
                        1f at 300
                        0.25f at 600
                    },
                    initialStartOffset = StartOffset(i * 200),
                ),
                label = "dot$i",
            )
            Box(
                Modifier
                    .size(7.dp)
                    .graphicsLayer { alpha = dotAlpha }
                    .background(color, CircleShape),
            )
        }
    }
}

@Composable
internal fun SystemNote(text: String, isError: Boolean, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            color = if (isError) colors.error else colors.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .background(
                    if (isError) colors.error.copy(alpha = 0.12f) else colors.surfaceContainerLow,
                    RoundedCornerShape(14.dp),
                )
                .padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

/** Live token usage and memory, updated while a reply is generated. */
@Composable
internal fun StatsPanel(state: ChatUiState, memory: MemoryStats?, modifier: Modifier = Modifier) {
    val gen = state.generation
    val speed = gen?.takeIf { it.generatedTokens > 0 }?.let { formatSpeed(it.tokensPerSecond) } ?: "–"
    val reply = when {
        state.isGenerating && gen == null -> "reading…"
        gen == null -> "–"
        else -> "${formatCount(gen.newPromptTokens)} in · ${formatCount(gen.generatedTokens)} out"
    }
    // Earlier turns kept in the KV cache: not processed again for this reply.
    val cached = gen?.let { "${formatCount(it.reusedTokens)} tok" } ?: "–"
    val ram = when {
        memory == null -> "–"
        memory.appBytes < 0 -> "${formatBytes(memory.deviceAvailableBytes)} free"
        else -> "${formatBytes(memory.appBytes)} · ${formatBytes(memory.deviceAvailableBytes)} free"
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Stat("SPEED", speed)
                Stat(if (state.isGenerating || gen == null) "REPLY" else "LAST REPLY", reply)
                Stat("CACHED", cached)
                Stat("SESSION", "${formatCount(state.sessionTokensLive)} tok")
                Stat("RAM", ram)
            }
            Spacer(Modifier.height(10.dp))
            ContextBar(used = gen?.totalTokens, size = gen?.contextSize)
        }
    }
}

@Composable
private fun Stat(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(2.dp))
        Text(value, style = StatTextStyle, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
    }
}

@Composable
private fun ContextBar(used: Int?, size: Int?) {
    val fraction = if (used != null && size != null && size > 0) (used.toFloat() / size).coerceIn(0f, 1f) else 0f
    val progress by animateFloatAsState(fraction, label = "context")
    val color = when {
        fraction > 0.95f -> MaterialTheme.colorScheme.error
        fraction > 0.8f -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("CONTEXT", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(10.dp))
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier
                .weight(1f)
                .height(4.dp),
            color = color,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            strokeCap = StrokeCap.Round,
            gapSize = 0.dp,
            drawStopIndicator = {},
        )
        Spacer(Modifier.width(10.dp))
        Text(
            if (used != null && size != null) "${formatCount(used)} / ${formatCount(size)}" else "– / –",
            style = StatTextStyle,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
