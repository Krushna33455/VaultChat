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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultchat.app.domain.model.FileTransferState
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
    onOpenMediaClick: (Message) -> Unit = {},
    onReceiveOrResumeClick: (String) -> Unit = {},
    onRequestResendClick: (String) -> Unit = {},
    onDeleteLocalCopyClick: (Message) -> Unit = {},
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

    val isMedia = message.type == MessageType.IMAGE ||
        message.type == MessageType.VIDEO ||
        message.type == MessageType.FILE ||
        (message.type == MessageType.VOICE_NOTE && message.transferId != null)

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
                                    text = imagePlaceholderText(message),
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

                    MessageType.VIDEO -> {
                        val hasLocal = message.mediaPath != null
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(colors.chipInactive.copy(alpha = 0.7f))
                                .clickable(enabled = hasLocal) { onOpenMediaClick(message) }
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(42.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFF1E88E5)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (hasLocal) Icons.Rounded.PlayArrow else Icons.Rounded.Download,
                                    contentDescription = "Video",
                                    tint = Color.White,
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = message.originalFileName ?: "Encrypted video",
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = formatFileSize(message.fileSizeBytes),
                                    fontSize = 11.5.sp,
                                    color = colors.textSecondary
                                )
                            }
                        }
                        if (message.content.isNotBlank() && message.content != message.originalFileName) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = message.content,
                                fontSize = 14.sp,
                                color = colors.textPrimary
                            )
                        }
                    }

                    MessageType.FILE -> {
                        val hasLocal = message.mediaPath != null
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(colors.chipInactive.copy(alpha = 0.7f))
                                .clickable(enabled = hasLocal) { onOpenMediaClick(message) }
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(42.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFF5E35B1)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.AttachFile,
                                    contentDescription = "File",
                                    tint = Color.White,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = message.originalFileName ?: "Encrypted file",
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = buildString {
                                        append(formatFileSize(message.fileSizeBytes))
                                        val mimeShort = message.mediaMimeType?.substringAfterLast('/')?.uppercase()
                                        if (!mimeShort.isNullOrBlank()) {
                                            append(" • ")
                                            append(mimeShort.take(10))
                                        }
                                    },
                                    fontSize = 11.5.sp,
                                    color = colors.textSecondary
                                )
                            }
                        }
                        if (message.content.isNotBlank() && message.content != message.originalFileName) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = message.content,
                                fontSize = 14.sp,
                                color = colors.textPrimary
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

                // Direct P2P transfer status, progress bar, and Resume / Resend / Delete actions
                if (isMedia && message.transferId != null) {
                    val horizontalPad = if (message.type == MessageType.IMAGE) 6.dp else 0.dp
                    val progress = if (message.fileSizeBytes > 0L) {
                        (message.bytesTransferred.toFloat() / message.fileSizeBytes.toFloat()).coerceIn(0f, 1f)
                    } else 0f

                    if (message.transferState == FileTransferState.TRANSFERRING) {
                        Spacer(modifier = Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = horizontalPad)
                                .height(4.dp)
                                .clip(RoundedCornerShape(2.dp)),
                            color = colors.accentGreen,
                            trackColor = colors.chipInactive
                        )
                    }

                    val statusText = p2pStatusLabel(message, progress)
                    if (statusText.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = horizontalPad),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = statusText,
                                fontSize = 10.5.sp,
                                color = when (message.transferState) {
                                    FileTransferState.DELIVERED -> colors.accentGreen
                                    FileTransferState.FAILED,
                                    FileTransferState.CACHE_EXPIRED -> Color(0xFFE53935)
                                    else -> colors.textSecondary
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )

                            val tid = message.transferId
                            if (!message.isOutgoing &&
                                !message.isFileDelivered &&
                                (message.transferState == FileTransferState.PENDING ||
                                    message.transferState == FileTransferState.WAITING_FOR_PEER ||
                                    message.transferState == FileTransferState.FAILED)
                            ) {
                                TextButton(
                                    onClick = { onReceiveOrResumeClick(tid) },
                                    modifier = Modifier.height(26.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Download,
                                        contentDescription = "Receive",
                                        tint = colors.accentGreen,
                                        modifier = Modifier.size(13.dp)
                                    )
                                    Spacer(modifier = Modifier.width(3.dp))
                                    Text(
                                        text = if (message.lastVerifiedChunk > 0) "Resume" else "Receive",
                                        fontSize = 10.5.sp,
                                        color = colors.accentGreen
                                    )
                                }
                            } else if (!message.isOutgoing &&
                                message.transferState == FileTransferState.DELETED_LOCAL
                            ) {
                                TextButton(
                                    onClick = { onRequestResendClick(tid) },
                                    modifier = Modifier.height(26.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Refresh,
                                        contentDescription = "Request again",
                                        tint = colors.accentGreen,
                                        modifier = Modifier.size(13.dp)
                                    )
                                    Spacer(modifier = Modifier.width(3.dp))
                                    Text(
                                        text = "Request again",
                                        fontSize = 10.5.sp,
                                        color = colors.accentGreen
                                    )
                                }
                            } else if (message.mediaPath != null &&
                                (!message.isOutgoing || message.isFileDelivered)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.DeleteOutline,
                                    contentDescription = "Delete local copy",
                                    tint = colors.textSecondary.copy(alpha = 0.8f),
                                    modifier = Modifier
                                        .size(16.dp)
                                        .clickable { onDeleteLocalCopyClick(message) }
                                )
                            }
                        }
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

private fun imagePlaceholderText(message: Message): String = when (message.transferState) {
    FileTransferState.DELETED_LOCAL -> "Deleted locally • tap Request again"
    FileTransferState.CACHE_EXPIRED -> "Sender cache expired"
    FileTransferState.TRANSFERRING -> "Receiving encrypted photo..."
    FileTransferState.WAITING_FOR_PEER,
    FileTransferState.PENDING -> if (message.isOutgoing) "Queued for P2P delivery" else "Waiting for P2P photo..."
    FileTransferState.FAILED -> "Transfer paused • tap Resume"
    else -> "Encrypted photo"
}

private fun p2pStatusLabel(message: Message, progress: Float): String {
    val pct = (progress * 100).toInt()
    val size = formatFileSize(message.fileSizeBytes)
    return when (message.transferState) {
        FileTransferState.PENDING -> if (message.isOutgoing) "Pending P2P • $size" else "Pending receive • $size"
        FileTransferState.WAITING_FOR_PEER -> if (message.isOutgoing) "Waiting for peer • $size" else "Waiting for sender • $size"
        FileTransferState.TRANSFERRING -> if (message.isOutgoing) "Sending $pct% • $size" else "Receiving $pct% • $size"
        FileTransferState.DELIVERED -> if (message.isFileDelivered) "Delivered (P2P verified) • $size" else "Delivered • $size"
        FileTransferState.FAILED -> "Transfer paused • $pct%"
        FileTransferState.DELETED_LOCAL -> "Deleted locally"
        FileTransferState.CACHE_EXPIRED -> "Sender cache expired"
        FileTransferState.NONE -> ""
    }
}

internal fun formatFileSize(bytes: Long): String = when {
    bytes <= 0L -> "0 B"
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> "%.1f KB".format(bytes / 1024f)
    else -> "%.1f MB".format(bytes / (1024f * 1024f))
}
