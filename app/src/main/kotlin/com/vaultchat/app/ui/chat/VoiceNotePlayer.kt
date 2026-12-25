package com.vaultchat.app.ui.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultchat.app.ui.theme.VaultChatThemeTokens
import kotlinx.coroutines.delay

@Composable
fun VoiceNoteContent(
    durationMs: Long,
    waveformSamples: List<Float>,
    isOutgoing: Boolean,
    modifier: Modifier = Modifier
) {
    val colors = VaultChatThemeTokens.colors
    var isPlaying by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }

    val safeDurationMs = durationMs.coerceAtLeast(1_000L)
    val bars = remember(waveformSamples) {
        if (waveformSamples.isNotEmpty()) waveformSamples
        else List(26) { i -> 0.25f + ((i * 13 + 3) % 10) * 0.07f }
    }

    LaunchedEffect(isPlaying) {
        if (!isPlaying) return@LaunchedEffect
        val stepMs = 80L
        val increment = stepMs.toFloat() / safeDurationMs.toFloat()
        while (isPlaying && progress < 1f) {
            delay(stepMs)
            progress = (progress + increment).coerceAtMost(1f)
        }
        if (progress >= 1f) {
            isPlaying = false
            progress = 0f
        }
    }

    val totalSeconds = ((safeDurationMs * (if (isPlaying || progress > 0f) progress else 1f)) / 1000L).toInt()
    val durationLabel = "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)

    Row(
        modifier = modifier.width(220.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(colors.topBarContainer.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.Mic,
                contentDescription = "Voice note",
                tint = if (isOutgoing) colors.topBarContainer else colors.accentGreen,
                modifier = Modifier.size(18.dp)
            )
        }
        Spacer(modifier = Modifier.width(6.dp))
        Icon(
            imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
            contentDescription = if (isPlaying) "Pause" else "Play",
            tint = colors.textSecondary,
            modifier = Modifier
                .size(30.dp)
                .clip(CircleShape)
                .clickable { isPlaying = !isPlaying }
        )
        Spacer(modifier = Modifier.width(4.dp))
        Column(modifier = Modifier.weight(1f)) {
            val activeColor = if (isOutgoing) colors.readTickBlue else colors.accentGreen
            val inactiveColor = colors.textSecondary.copy(alpha = 0.35f)
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(24.dp)
            ) {
                val barCount = bars.size
                val barWidth = (size.width / (barCount * 1.65f)).coerceAtLeast(2.dp.toPx())
                val gap = if (barCount > 1) {
                    (size.width - barCount * barWidth) / (barCount - 1)
                } else 0f
                bars.forEachIndexed { idx, amplitude ->
                    val ratio = idx.toFloat() / barCount.toFloat()
                    val barHeight = (amplitude.coerceIn(0.15f, 1f) * size.height)
                    val topY = (size.height - barHeight) / 2f
                    val x = idx * (barWidth + gap)
                    drawRoundRect(
                        color = if (ratio <= progress) activeColor else inactiveColor,
                        topLeft = Offset(x, topY),
                        size = Size(barWidth, barHeight),
                        cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f)
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Start
            ) {
                Text(
                    text = durationLabel,
                    fontSize = 11.sp,
                    color = colors.textSecondary
                )
            }
        }
    }
}
