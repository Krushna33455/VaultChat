package com.vaultchat.app.ui.chat

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultchat.app.domain.model.Message
import com.vaultchat.app.domain.model.MessageType
import com.vaultchat.app.ui.components.ReceiptTicks
import com.vaultchat.app.ui.theme.VaultChatThemeTokens
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun MessageBubble(
    message: Message,
    mediaBytesProvider: (String?) -> ByteArray?,
    onImageClick: (String) -> Unit,
    onBubbleClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = VaultChatThemeTokens.colors
    val bubbleColor = if (message.isOutgoing) colors.sentBubble else colors.receivedBubble
    val bubbleShape = if (message.isOutgoing) {
        RoundedCornerShape(topStart = 12.dp, topEnd = 2.dp, bottomStart = 12.dp, bottomEnd = 12.dp)
    } else {
        RoundedCornerShape(topStart = 2.dp, topEnd = 12.dp, bottomStart = 12.dp, bottomEnd = 12.dp)
    }

    val timeLabel = remember(message.timestamp) {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(message.timestamp))
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 2.dp),
        horizontalArrangement = if (message.isOutgoing) Arrangement.End else Arrangement.Start
    ) {
        Surface(
            shape = bubbleShape,
            color = bubbleColor,
            shadowElevation = 0.8.dp,
            modifier = Modifier
                .widthIn(max = 290.dp)
                .clickable(onClick = onBubbleClick)
        ) {
            Column(
                modifier = Modifier.padding(
                    start = if (message.type == MessageType.IMAGE) 4.dp else 10.dp,
                    end = if (message.type == MessageType.IMAGE) 4.dp else 10.dp,
                    top = if (message.type == MessageType.IMAGE) 4.dp else 6.dp,
                    bottom = 5.dp
                )
            ) {
                when (message.type) {
                    MessageType.IMAGE -> {
                        val imageBitmap = remember(message.mediaPath) {
                            val bytes = mediaBytesProvider(message.mediaPath) ?: return@remember null
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                        }
                        if (imageBitmap != null) {
                            Image(
                                bitmap = imageBitmap,
                                contentDescription = message.content.ifBlank { "Encrypted image" },
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(210.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        message.mediaPath?.let(onImageClick)
                                    }
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .width(220.dp)
                                    .height(140.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(colors.chipInactive),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "Encrypted photo",
                                    fontSize = 12.sp,
                                    color = colors.textSecondary
                                )
                            }
                        }
                        if (message.content.isNotBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = message.content,
                                fontSize = 14.sp,
                                color = colors.textPrimary,
                                modifier = Modifier.padding(horizontal = 6.dp)
                            )
                        }
                    }

                    MessageType.VOICE_NOTE -> {
                        VoiceNoteContent(
                            durationMs = message.mediaDurationMs,
                            waveformSamples = message.waveformSamples,
                            isOutgoing = message.isOutgoing
                        )
                    }

                    MessageType.TEXT -> {
                        Text(
                            text = message.content,
                            fontSize = 15.sp,
                            lineHeight = 20.sp,
                            color = colors.textPrimary
                        )
                    }
                }

                Spacer(modifier = Modifier.height(2.dp))

                Row(
                    modifier = Modifier
                        .align(Alignment.End)
                        .padding(horizontal = if (message.type == MessageType.IMAGE) 6.dp else 0.dp),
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
                        fontSize = 11.sp,
                        color = colors.textSecondary
                    )
                    if (message.isOutgoing) {
                        ReceiptTicks(status = message.status, size = 15.dp)
                    }
                }
            }
        }
    }
}
