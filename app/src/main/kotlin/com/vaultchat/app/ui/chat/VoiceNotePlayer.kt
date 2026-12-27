package com.vaultchat.app.ui.chat

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.util.Log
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Headset
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultchat.app.domain.model.MessageStatus
import com.vaultchat.app.ui.components.ReceiptTicks
import com.vaultchat.app.ui.theme.VaultChatThemeTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private val SPEED_STEPS = listOf(1.0f, 1.5f, 2.0f)

@Composable
fun VoiceNoteContent(
    mediaPath: String? = null,
    durationMs: Long,
    waveformSamples: List<Float>,
    isOutgoing: Boolean,
    isLoadingMedia: Boolean = false,
    rawMediaLoader: suspend (String?) -> ByteArray? = { null },
    timeLabel: String = "",
    status: MessageStatus = MessageStatus.SENT,
    modifier: Modifier = Modifier
) {
    val colors = VaultChatThemeTokens.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var isPreparing by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(false) }
    var hasPlayedOnce by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var actualDurationMs by remember(durationMs) { mutableStateOf(durationMs.coerceAtLeast(1_000L)) }
    var speedIdx by remember { mutableIntStateOf(0) }
    var playbackError by remember { mutableStateOf<String?>(null) }

    val playerHolder = remember { arrayOfNulls<MediaPlayer>(1) }
    val tempFileHolder = remember { arrayOfNulls<File>(1) }

    fun releasePlayer() {
        val mp = playerHolder[0]
        playerHolder[0] = null
        runCatching {
            mp?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        }
        tempFileHolder[0]?.let { runCatching { it.delete() } }
        tempFileHolder[0] = null
    }

    DisposableEffect(mediaPath) {
        onDispose {
            isPlaying = false
            releasePlayer()
        }
    }

    val bars = remember(waveformSamples) {
        if (waveformSamples.isNotEmpty()) waveformSamples
        else List(30) { i -> 0.22f + ((i * 13 + 3) % 10) * 0.07f }
    }

    fun applySpeed(mp: MediaPlayer, speed: Float) {
        runCatching {
            mp.playbackParams = PlaybackParams().setSpeed(speed)
        }
    }

    fun togglePlayPause() {
        if (isPreparing || isLoadingMedia) return
        playbackError = null
        val existing = playerHolder[0]
        if (existing != null) {
            runCatching {
                if (existing.isPlaying) {
                    existing.pause()
                    isPlaying = false
                } else {
                    applySpeed(existing, SPEED_STEPS[speedIdx])
                    existing.start()
                    isPlaying = true
                    hasPlayedOnce = true
                }
            }.onFailure {
                releasePlayer()
                isPlaying = false
                playbackError = "Unable to play"
            }
            return
        }

        if (mediaPath == null) {
            playbackError = "Audio unavailable"
            return
        }

        isPreparing = true
        scope.launch {
            val tempFile = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = rawMediaLoader(mediaPath) ?: return@withContext null
                    if (bytes.size < 256) return@withContext null
                    File.createTempFile("vn_play_", ".m4a", context.cacheDir).apply {
                        writeBytes(bytes)
                    }
                }.getOrNull()
            }
            if (tempFile == null) {
                isPreparing = false
                playbackError = "Audio unavailable"
                return@launch
            }
            runCatching {
                val mp = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    setDataSource(tempFile.absolutePath)
                    prepare()
                    setOnCompletionListener {
                        isPlaying = false
                        progress = 0f
                        runCatching { seekTo(0) }
                    }
                }
                if (mp.duration > 0) actualDurationMs = mp.duration.toLong()
                tempFileHolder[0] = tempFile
                playerHolder[0] = mp
                if (progress > 0f && mp.duration > 0) {
                    mp.seekTo((progress * mp.duration).toInt())
                }
                applySpeed(mp, SPEED_STEPS[speedIdx])
                mp.start()
                isPlaying = true
                hasPlayedOnce = true
            }.onFailure { ex ->
                Log.w("VaultChatVoice", "Voice playback failed: ${ex.message}")
                runCatching { tempFile.delete() }
                playbackError = "Unable to play"
            }
            isPreparing = false
        }
    }

    LaunchedEffect(isPlaying) {
        while (isPlaying) {
            val mp = playerHolder[0]
            if (mp != null && mp.duration > 0) {
                progress = (mp.currentPosition.toFloat() / mp.duration.toFloat()).coerceIn(0f, 1f)
            }
            delay(50L)
        }
    }

    val displayMs = if (isPlaying || progress > 0f) (actualDurationMs * progress).toLong() else actualDurationMs
    val displaySec = (displayMs / 1000L).toInt()
    val durationLabel = "%d:%02d".format(displaySec / 60, displaySec % 60)

    val playedColor = if (isOutgoing) colors.readTickBlue else Color(0xFF53BDEB)
    val activeAccent = if (isOutgoing) colors.readTickBlue else colors.accentGreen
    val inactiveBarColor = colors.textSecondary.copy(alpha = 0.36f)
    val badgeBg = if (isOutgoing) Color.White.copy(alpha = 0.14f) else Color.White.copy(alpha = 0.12f)

    val innerCardColor = if (isOutgoing) {
        Color.Black.copy(alpha = 0.22f)
    } else {
        Color.Black.copy(alpha = 0.20f)
    }

    Surface(
        shape = RoundedCornerShape(9.dp),
        color = innerCardColor,
        shadowElevation = 0.dp,
        modifier = modifier.width(256.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 5.dp)
        ) {
            // Headset/speed badge, Play/Pause, and waveform all aligned on the exact same center line
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clickable(enabled = isPlaying || hasPlayedOnce) {
                            speedIdx = (speedIdx + 1) % SPEED_STEPS.size
                            playerHolder[0]?.let { mp ->
                                if (isPlaying) applySpeed(mp, SPEED_STEPS[speedIdx])
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    if (isPlaying) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.34f)),
                            contentAlignment = Alignment.Center
                        ) {
                            val label = when (SPEED_STEPS[speedIdx]) {
                                1.5f -> "1.5×"
                                2.0f -> "2×"
                                else -> "1×"
                            }
                            Text(
                                text = label,
                                fontSize = if (SPEED_STEPS[speedIdx] == 1.5f) 11.sp else 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                maxLines = 1
                            )
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(badgeBg),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Headset,
                                contentDescription = "Voice message",
                                tint = colors.textPrimary.copy(alpha = 0.85f),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .size(17.dp)
                                .clip(CircleShape)
                                .background(if (isOutgoing) colors.sentBubble else colors.receivedBubble),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Mic,
                                contentDescription = null,
                                tint = if (hasPlayedOnce) playedColor else colors.accentGreen,
                                modifier = Modifier.size(12.dp)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.width(4.dp))

                // Crisp Play / Pause button
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .clickable(onClick = ::togglePlayPause),
                    contentAlignment = Alignment.Center
                ) {
                    if (isPreparing || isLoadingMedia) {
                        CircularProgressIndicator(
                            color = activeAccent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(20.dp)
                        )
                    } else {
                        Icon(
                            imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = if (isPlaying) "Pause voice note" else "Play voice note",
                            tint = colors.textPrimary,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.width(6.dp))

                // Clean rounded waveform bars (display-only, non-interactive) centered vertically with Play/Pause
                Canvas(
                    modifier = Modifier
                        .weight(1f)
                        .height(26.dp)
                ) {
                    val barCount = bars.size
                    val barWidth = 2.5.dp.toPx()
                    val usableWidth = (size.width - barWidth).coerceAtLeast(1f)
                    val step = if (barCount > 1) usableWidth / (barCount - 1) else usableWidth
                    bars.forEachIndexed { idx, amplitude ->
                        val ratio = if (barCount > 1) idx.toFloat() / (barCount - 1).toFloat() else 0f
                        val barHeight = (amplitude.coerceIn(0.16f, 1f) * (size.height * 0.85f))
                        val topY = (size.height - barHeight) / 2f
                        val x = idx * step
                        drawRoundRect(
                            color = if (ratio <= progress) activeAccent else inactiveBarColor,
                            topLeft = Offset(x, topY),
                            size = Size(barWidth, barHeight),
                            cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f)
                        )
                    }
                }
            }

            // Bottom row inside the same shaded card: duration on left, lock/time/ticks on right
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 48.dp, top = 1.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = playbackError ?: if (isLoadingMedia) "Downloading…" else durationLabel,
                    fontSize = 11.sp,
                    color = if (playbackError != null) Color(0xFFEF5350) else colors.textSecondary
                )
                if (timeLabel.isNotEmpty()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = "Encrypted",
                            tint = colors.textSecondary.copy(alpha = 0.65f),
                            modifier = Modifier.size(10.dp)
                        )
                        Text(
                            text = timeLabel,
                            fontSize = 10.5.sp,
                            color = colors.textSecondary
                        )
                        if (isOutgoing) {
                            ReceiptTicks(status = status, size = 14.dp)
                        }
                    }
                }
            }
        }
    }
}
