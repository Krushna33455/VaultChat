package com.vaultchat.app.ui.chat

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.SentimentSatisfied
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultchat.app.ui.theme.VaultChatThemeTokens
import com.vaultchat.app.ui.theme.VaultDangerRed

@Composable
fun ChatInputBar(
    inputText: String,
    isRecording: Boolean,
    recordingElapsedMs: Long,
    onInputChange: (String) -> Unit,
    onSendText: () -> Unit,
    onAttachClick: () -> Unit,
    onCameraClick: () -> Unit,
    onStartRecording: () -> Unit,
    onCancelRecording: () -> Unit,
    onFinishAndSendRecording: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = VaultChatThemeTokens.colors
    val hasText = inputText.isNotBlank()

    Row(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 6.dp, vertical = 6.dp),
        verticalAlignment = Alignment.Bottom
    ) {
        Surface(
            shape = RoundedCornerShape(26.dp),
            color = colors.receivedBubble,
            shadowElevation = 1.dp,
            modifier = Modifier.weight(1f)
        ) {
            if (isRecording) {
                val pulse = rememberInfiniteTransition(label = "rec_pulse")
                val dotAlpha by pulse.animateFloat(
                    initialValue = 0.25f, targetValue = 1f,
                    animationSpec = infiniteRepeatable(tween(500), RepeatMode.Reverse),
                    label = "rec_alpha"
                )
                val sec = (recordingElapsedMs / 1000L).toInt()
                val timerText = "%d:%02d".format(sec / 60, sec % 60)

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .alpha(dotAlpha)
                                .clip(CircleShape)
                                .background(VaultDangerRed)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Recording $timerText",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.textPrimary
                        )
                    }
                    IconButton(onClick = onCancelRecording) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteOutline,
                            contentDescription = "Cancel recording",
                            tint = VaultDangerRed
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = { onInputChange("$inputText\uD83D\uDD12") },
                        modifier = Modifier.size(38.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.SentimentSatisfied,
                            contentDescription = "Emoji",
                            tint = colors.textSecondary
                        )
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        if (inputText.isEmpty()) {
                            Text(
                                text = "Message",
                                fontSize = 16.sp,
                                color = colors.textSecondary
                            )
                        }
                        BasicTextField(
                            value = inputText,
                            onValueChange = onInputChange,
                            textStyle = TextStyle(
                                fontSize = 16.sp,
                                color = colors.textPrimary
                            ),
                            maxLines = 5,
                            cursorBrush = SolidColor(colors.topBarContainer),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    IconButton(
                        onClick = onAttachClick,
                        modifier = Modifier.size(38.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.AttachFile,
                            contentDescription = "Attach media",
                            tint = colors.textSecondary
                        )
                    }
                    if (!hasText) {
                        IconButton(
                            onClick = onCameraClick,
                            modifier = Modifier.size(38.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.CameraAlt,
                                contentDescription = "Open camera",
                                tint = colors.textSecondary
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.width(6.dp))

        FloatingActionButton(
            onClick = {
                when {
                    isRecording -> onFinishAndSendRecording()
                    hasText -> onSendText()
                    else -> onStartRecording()
                }
            },
            shape = CircleShape,
            containerColor = colors.topBarContainer,
            contentColor = Color.White,
            elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 1.dp),
            modifier = Modifier.size(48.dp)
        ) {
            Icon(
                imageVector = if (hasText || isRecording) Icons.AutoMirrored.Rounded.Send else Icons.Rounded.Mic,
                contentDescription = when {
                    isRecording -> "Send voice note"
                    hasText -> "Send encrypted message"
                    else -> "Record voice note"
                }
            )
        }
    }
}
