package com.vaultchat.app.ui.chat

import android.graphics.Bitmap
import android.icu.text.BreakIterator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallMissed
import androidx.compose.material.icons.automirrored.rounded.MissedVideoCall
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultchat.app.domain.model.FileTransferState
import com.vaultchat.app.domain.model.Message
import com.vaultchat.app.domain.model.MessageStatus
import com.vaultchat.app.domain.model.MessageType
import com.vaultchat.app.domain.model.ReplyCodec
import kotlinx.coroutines.launch
import com.vaultchat.app.ui.components.ReceiptTicks
import com.vaultchat.app.ui.theme.VaultChatThemeTokens
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val TIME_FORMATTER: ThreadLocal<SimpleDateFormat> = ThreadLocal.withInitial {
    SimpleDateFormat("HH:mm", Locale.getDefault())
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MessageBubble(
    message: Message,
    thumbnailProvider: (String?) -> Bitmap? = { null },
    thumbnailLoader: suspend (String?) -> Bitmap? = { null },
    singlePhotoProvider: (String?) -> Bitmap? = { null },
    singlePhotoLoader: (suspend (String?) -> Bitmap?)? = null,
    videoThumbnailLoader: suspend (String?) -> Bitmap? = { null },
    rawMediaLoader: suspend (String?) -> ByteArray? = { null },
    onImageClick: (String) -> Unit,
    onOpenMediaClick: (Message) -> Unit = {},
    onReceiveOrResumeClick: (String) -> Unit = {},
    onRequestResendClick: (String) -> Unit = {},
    onResendClick: (Message) -> Unit = {},
    onBubbleClick: () -> Unit,
    onBubbleLongClick: () -> Unit = {},
    isSelected: Boolean = false,
    isSelectionMode: Boolean = false,
    onSwipeReply: (Message) -> Unit = {},
    onQuoteClick: (String) -> Unit = {},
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
        TIME_FORMATTER.get()?.format(Date(message.timestamp)).orEmpty()
    }

    // WhatsApp-style call log bubble vs centered system notice
    if (message.type == MessageType.SYSTEM || message.isSystemMessage) {
        val callInfo = remember(message.content) { parseCallLogBubble(message.content) }
        if (callInfo != null) {
            val (isVideoCall, isUnanswered, subtitle) = callInfo
            val iconBg = when {
                isUnanswered -> Color(0xFFEF5350).copy(alpha = 0.22f)
                message.isOutgoing -> Color.White.copy(alpha = 0.16f)
                else -> Color.White.copy(alpha = 0.14f)
            }
            val iconTint = if (isUnanswered) Color(0xFFEF5350) else colors.textPrimary
            Row(
                modifier = modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 3.dp),
                horizontalArrangement = if (message.isOutgoing) Arrangement.End else Arrangement.Start
            ) {
                val innerCardColor = if (message.isOutgoing) {
                    Color.Black.copy(alpha = 0.22f)
                } else {
                    Color.Black.copy(alpha = 0.20f)
                }
                Surface(
                    shape = bubbleShape,
                    color = bubbleColor,
                    shadowElevation = 0.dp,
                    modifier = Modifier.widthIn(min = 212.dp, max = 264.dp)
                ) {
                    Box(modifier = Modifier.padding(4.dp)) {
                        Surface(
                            shape = RoundedCornerShape(9.dp),
                            color = innerCardColor,
                            shadowElevation = 0.dp
                        ) {
                            Box(
                                modifier = Modifier
                                    .widthIn(min = 204.dp)
                                    .padding(horizontal = 10.dp, vertical = 9.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(end = 36.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(38.dp)
                                            .clip(CircleShape)
                                            .background(iconBg),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = when {
                                                isVideoCall && isUnanswered -> Icons.AutoMirrored.Rounded.MissedVideoCall
                                                isVideoCall -> Icons.Rounded.Videocam
                                                isUnanswered -> Icons.AutoMirrored.Rounded.CallMissed
                                                else -> Icons.Rounded.Call
                                            },
                                            contentDescription = if (isVideoCall) "Video call" else "Voice call",
                                            tint = iconTint,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Column {
                                        Text(
                                            text = if (isVideoCall) "Video call" else "Voice call",
                                            fontSize = 14.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.textPrimary,
                                            maxLines = 1
                                        )
                                        Text(
                                            text = subtitle,
                                            fontSize = 12.5.sp,
                                            color = colors.textSecondary,
                                            maxLines = 1
                                        )
                                    }
                                }
                                Text(
                                    text = timeLabel,
                                    fontSize = 10.5.sp,
                                    color = colors.textSecondary.copy(alpha = 0.85f),
                                    modifier = Modifier.align(Alignment.BottomEnd)
                                )
                            }
                        }
                    }
                }
            }
            return
        }

        Box(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                color = colors.encryptionBannerBg,
                shape = RoundedCornerShape(10.dp),
                shadowElevation = 0.dp
            ) {
                Text(
                    text = message.content,
                    fontSize = 11.5.sp,
                    color = colors.encryptionBannerText,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                )
            }
        }
        return
    }

    // WhatsApp-style deleted message tombstone
    if (message.isDeleted) {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 2.dp),
            horizontalArrangement = if (message.isOutgoing) Arrangement.End else Arrangement.Start
        ) {
            Surface(
                shape = bubbleShape,
                color = bubbleColor,
                shadowElevation = 0.dp,
                modifier = Modifier.widthIn(max = 280.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Block,
                        contentDescription = null,
                        tint = colors.textSecondary.copy(alpha = 0.7f),
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (message.isOutgoing) "You deleted this message" else "This message was deleted",
                        fontSize = 14.sp,
                        fontStyle = FontStyle.Italic,
                        color = colors.textSecondary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = timeLabel,
                        fontSize = 10.5.sp,
                        color = colors.textSecondary.copy(alpha = 0.85f),
                        modifier = Modifier.align(Alignment.Bottom)
                    )
                }
            }
        }
        return
    }

    val isPurePhoto = message.type == MessageType.IMAGE &&
        (message.content.isBlank() || message.content == message.originalFileName)
    val isInlineCard = isPurePhoto ||
        message.type == MessageType.VIDEO ||
        message.type == MessageType.FILE ||
        message.type == MessageType.VOICE_NOTE

    val dragOffset = remember(message.id) { Animatable(0f) }
    val swipeScope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val thresholdPx = remember(density) { with(density) { 56.dp.toPx() } }
    val maxDragPx = remember(density) { with(density) { 76.dp.toPx() } }
    var triggeredHaptic by remember(message.id) { mutableStateOf(false) }

    val progress = (kotlin.math.abs(dragOffset.value) / thresholdPx).coerceIn(0f, 1f)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(if (isSelected) colors.accentGreen.copy(alpha = 0.18f) else Color.Transparent)
            .then(
                if (isSelectionMode) {
                    Modifier.clickable(onClick = onBubbleClick)
                } else {
                    Modifier
                }
            )
            .pointerInput(message.id, message.isOutgoing, isSelectionMode) {
                if (isSelectionMode) return@pointerInput
                detectHorizontalDragGestures(
                    onDragStart = { triggeredHaptic = false },
                    onHorizontalDrag = { change, dragAmount ->
                        val next = if (message.isOutgoing) {
                            // Own message: LEFT swipe only
                            (dragOffset.value + dragAmount).coerceIn(-maxDragPx, 0f)
                        } else {
                            // Remote sender message: RIGHT swipe only
                            (dragOffset.value + dragAmount).coerceIn(0f, maxDragPx)
                        }
                        if (kotlin.math.abs(next) > 0.5f) {
                            change.consume()
                        }
                        if (!triggeredHaptic && kotlin.math.abs(next) >= thresholdPx) {
                            triggeredHaptic = true
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        }
                        swipeScope.launch { dragOffset.snapTo(next) }
                    },
                    onDragEnd = {
                        val shouldReply = kotlin.math.abs(dragOffset.value) >= thresholdPx
                        triggeredHaptic = false
                        swipeScope.launch {
                            dragOffset.animateTo(
                                targetValue = 0f,
                                animationSpec = spring(
                                    dampingRatio = 0.72f,
                                    stiffness = Spring.StiffnessMediumLow
                                )
                            )
                        }
                        if (shouldReply) onSwipeReply(message)
                    },
                    onDragCancel = {
                        triggeredHaptic = false
                        swipeScope.launch {
                            dragOffset.animateTo(
                                targetValue = 0f,
                                animationSpec = spring(
                                    dampingRatio = 0.72f,
                                    stiffness = Spring.StiffnessMediumLow
                                )
                            )
                        }
                    }
                )
            }
    ) {
        if (progress > 0.05f) {
            Box(
                modifier = Modifier
                    .align(if (message.isOutgoing) Alignment.CenterEnd else Alignment.CenterStart)
                    .padding(horizontal = 16.dp)
                    .size(32.dp)
                    .graphicsLayer {
                        alpha = progress
                        scaleX = 0.6f + 0.4f * progress
                        scaleY = 0.6f + 0.4f * progress
                    }
                    .clip(CircleShape)
                    .background(colors.chipInactive.copy(alpha = 0.9f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.Reply,
                    contentDescription = "Reply",
                    tint = colors.accentGreen,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer { translationX = dragOffset.value }
                .padding(horizontal = 10.dp, vertical = 2.dp),
            horizontalAlignment = if (message.isOutgoing) Alignment.End else Alignment.Start
        ) {
        Surface(
            shape = bubbleShape,
            color = bubbleColor,
            shadowElevation = 0.dp,
            modifier = Modifier
                .widthIn(max = if (message.type == MessageType.IMAGE || message.type == MessageType.VIDEO) 264.dp else 290.dp)
                .combinedClickable(
                    onClick = {
                        if (isSelectionMode) {
                            onBubbleClick()
                        } else if (message.isOutgoing && message.status == MessageStatus.FAILED) {
                            onResendClick(message)
                        } else {
                            onBubbleClick()
                        }
                    },
                    onLongClick = onBubbleLongClick
                )
        ) {
            Column(
                modifier = Modifier.padding(
                    start = if (isInlineCard) 3.dp else 10.dp,
                    end = if (isInlineCard) 3.dp else 8.dp,
                    top = if (isInlineCard) 3.dp else 6.dp,
                    bottom = if (isInlineCard) 3.dp else 4.dp
                )
            ) {
                when (message.type) {
                    MessageType.IMAGE -> {
                        val mightAnimate = remember(message.mediaMimeType, message.mediaPath) {
                            isPossiblyAnimatedMedia(message.mediaMimeType, message.mediaPath)
                        }
                        val animatedBytes by produceState<ByteArray?>(initialValue = null, message.mediaPath, mightAnimate) {
                            if (mightAnimate && message.mediaPath != null) {
                                value = rawMediaLoader(message.mediaPath)
                            }
                        }
                        val isAnimated = remember(animatedBytes, message.mediaMimeType, message.mediaPath) {
                            isGifMedia(message.mediaMimeType, message.mediaPath) ||
                                (animatedBytes != null && isAnimatedImageBytes(animatedBytes!!))
                        }
                        val cachedHq = remember(message.mediaPath) {
                            singlePhotoProvider(message.mediaPath)
                        }
                        val cachedBmp = remember(message.mediaPath) {
                            cachedHq ?: thumbnailProvider(message.mediaPath)
                        }
                        val loadedBmp by produceState(initialValue = cachedBmp, message.mediaPath) {
                            if (cachedHq == null && message.mediaPath != null) {
                                val hq = singlePhotoLoader?.invoke(message.mediaPath)
                                if (hq != null) {
                                    value = hq
                                } else if (value == null) {
                                    value = thumbnailLoader(message.mediaPath)
                                }
                            }
                        }
                        val imageBitmap = remember(loadedBmp) { loadedBmp?.asImageBitmap() }
                        val aspect = remember(imageBitmap) {
                            if (imageBitmap != null && imageBitmap.height > 0) {
                                (imageBitmap.width.toFloat() / imageBitmap.height.toFloat())
                                    .coerceIn(0.75f, 1.55f)
                            } else {
                                1.0f
                            }
                        }
                        val hasVisual = (isAnimated && animatedBytes != null) || imageBitmap != null
                        val missingFileForReceiver = !message.isOutgoing &&
                            !hasVisual &&
                            message.transferId != null &&
                            (message.isFileDelivered ||
                                message.transferState == FileTransferState.DELETED_LOCAL ||
                                message.transferState == FileTransferState.CACHE_EXPIRED ||
                                message.transferState == FileTransferState.FAILED)

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(aspect)
                                .clip(RoundedCornerShape(9.dp))
                                .combinedClickable(
                                    onClick = {
                                        if (isSelectionMode) {
                                            onBubbleClick()
                                        } else if (hasVisual && message.mediaPath != null) {
                                            onImageClick(message.mediaPath)
                                        } else if (missingFileForReceiver) {
                                            val tid = message.transferId
                                            if (message.transferState == FileTransferState.FAILED) {
                                                onReceiveOrResumeClick(tid)
                                            } else {
                                                onRequestResendClick(tid)
                                            }
                                        }
                                    },
                                    onLongClick = onBubbleLongClick
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            when {
                                isAnimated && animatedBytes != null -> {
                                    AnimatedGifImage(
                                        bytes = animatedBytes!!,
                                        scaleType = android.widget.ImageView.ScaleType.CENTER_CROP,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                }

                                imageBitmap != null -> {
                                    Image(
                                        bitmap = imageBitmap,
                                        contentDescription = "Photo",
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                }

                                missingFileForReceiver -> {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .background(colors.chipInactive),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Surface(
                                            shape = RoundedCornerShape(20.dp),
                                            color = Color.Black.copy(alpha = 0.55f)
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Icon(
                                                    imageVector = if (message.transferState == FileTransferState.FAILED) {
                                                        Icons.Rounded.Download
                                                    } else {
                                                        Icons.Rounded.Refresh
                                                    },
                                                    contentDescription = null,
                                                    tint = Color.White,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                                Spacer(modifier = Modifier.width(6.dp))
                                                Text(
                                                    text = if (message.transferState == FileTransferState.FAILED) {
                                                        "Retry"
                                                    } else {
                                                        "Request again"
                                                    },
                                                    color = Color.White,
                                                    fontSize = 12.5.sp,
                                                    fontWeight = FontWeight.Medium
                                                )
                                            }
                                        }
                                    }
                                }

                                else -> {
                                    // Smooth shimmer skeleton while loading/receiving
                                    PhotoShimmerSkeleton(
                                        progress = if (message.fileSizeBytes > 0L &&
                                            message.transferState == FileTransferState.TRANSFERRING
                                        ) {
                                            (message.bytesTransferred.toFloat() / message.fileSizeBytes.toFloat())
                                                .coerceIn(0.05f, 1f)
                                        } else {
                                            null
                                        }
                                    )
                                }
                            }

                            // Pure photo bubble: overlay ONLY timestamp + lock + double ticks in bottom-right
                            if (isAnimated && hasVisual) {
                                Surface(
                                    shape = RoundedCornerShape(4.dp),
                                    color = Color.Black.copy(alpha = 0.6f),
                                    modifier = Modifier
                                        .align(Alignment.BottomStart)
                                        .padding(start = 7.dp, bottom = 6.dp)
                                ) {
                                    Text(
                                        text = "GIF",
                                        color = Color.White,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                    )
                                }
                            }
                            if (isPurePhoto) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .fillMaxWidth()
                                        .height(44.dp)
                                        .background(
                                            Brush.verticalGradient(
                                                colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.55f))
                                            )
                                        )
                                )
                                Row(
                                    modifier = Modifier
                                        .align(Alignment.BottomEnd)
                                        .padding(end = 7.dp, bottom = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Lock,
                                        contentDescription = "Encrypted",
                                        tint = Color.White.copy(alpha = 0.85f),
                                        modifier = Modifier.size(10.dp)
                                    )
                                    Text(
                                        text = timeLabel,
                                        fontSize = 11.sp,
                                        color = Color.White
                                    )
                                    if (message.isOutgoing) {
                                        ReceiptTicks(
                                            status = message.status,
                                            size = 15.dp,
                                            tintOverride = Color.White
                                        )
                                    }
                                }
                            }
                        }

                        if (!isInlineCard) {
                            Spacer(modifier = Modifier.height(3.dp))
                            MessageTextWithMeta(
                                textContent = { onTextLayout ->
                                    EmojiAwareMessageText(
                                        text = message.content,
                                        baseFontSize = 14.sp,
                                        baseLineHeight = 19.sp,
                                        color = colors.textPrimary,
                                        onTextLayout = onTextLayout
                                    )
                                },
                                metaContent = {
                                    MessageMetaRow(
                                        timeLabel = timeLabel,
                                        isOutgoing = message.isOutgoing,
                                        status = message.status
                                    )
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 6.dp)
                            )
                        }
                    }

                    MessageType.VIDEO -> {
                        val hasLocal = message.mediaPath != null
                        val cachedThumb = remember(message.mediaPath) {
                            thumbnailProvider(message.mediaPath)
                        }
                        val loadedThumb by produceState(initialValue = cachedThumb, message.mediaPath) {
                            if (value == null && message.mediaPath != null) {
                                value = videoThumbnailLoader(message.mediaPath)
                            }
                        }
                        val videoBitmap = remember(loadedThumb) { loadedThumb?.asImageBitmap() }
                        val aspect = remember(videoBitmap) {
                            if (videoBitmap != null && videoBitmap.height > 0) {
                                (videoBitmap.width.toFloat() / videoBitmap.height.toFloat())
                                    .coerceIn(0.75f, 1.55f)
                            } else {
                                1.33f
                            }
                        }
                        val isMissingForReceiver = !message.isOutgoing &&
                            !hasLocal &&
                            message.transferId != null &&
                            (message.isFileDelivered ||
                                message.transferState == FileTransferState.DELETED_LOCAL ||
                                message.transferState == FileTransferState.CACHE_EXPIRED ||
                                message.transferState == FileTransferState.FAILED)
                        val isLoading = !hasLocal && !isMissingForReceiver && message.transferId != null

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(aspect)
                                .clip(RoundedCornerShape(9.dp))
                                .background(Color(0xFF141E24))
                                .combinedClickable(
                                    onClick = {
                                        if (isSelectionMode) {
                                            onBubbleClick()
                                        } else {
                                            when {
                                                hasLocal -> onOpenMediaClick(message)
                                                isMissingForReceiver -> {
                                                    val tid = message.transferId
                                                    if (message.transferState == FileTransferState.FAILED) {
                                                        onReceiveOrResumeClick(tid)
                                                    } else {
                                                        onRequestResendClick(tid)
                                                    }
                                                }
                                                !message.isOutgoing && message.transferId != null -> {
                                                    // Allow tapping a stuck/stalled download to resume immediately
                                                    onReceiveOrResumeClick(message.transferId)
                                                }
                                            }
                                        }
                                    },
                                    onLongClick = onBubbleLongClick
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            when {
                                videoBitmap != null -> {
                                    Image(
                                        bitmap = videoBitmap,
                                        contentDescription = "Video preview",
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                }
                                isLoading -> {
                                    PhotoShimmerSkeleton(
                                        progress = if (message.fileSizeBytes > 0L &&
                                            message.transferState == FileTransferState.TRANSFERRING
                                        ) {
                                            (message.bytesTransferred.toFloat() / message.fileSizeBytes.toFloat())
                                                .coerceIn(0.05f, 1f)
                                        } else {
                                            null
                                        }
                                    )
                                }
                            }

                            if (!isLoading) {
                                if (isMissingForReceiver) {
                                    Surface(
                                        shape = RoundedCornerShape(20.dp),
                                        color = Color.Black.copy(alpha = 0.6f)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                imageVector = if (message.transferState == FileTransferState.FAILED) {
                                                    Icons.Rounded.Download
                                                } else {
                                                    Icons.Rounded.Refresh
                                                },
                                                contentDescription = null,
                                                tint = Color.White,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(
                                                text = if (message.transferState == FileTransferState.FAILED) {
                                                    "Retry"
                                                } else {
                                                    "Request again"
                                                },
                                                color = Color.White,
                                                fontSize = 12.5.sp,
                                                fontWeight = FontWeight.Medium
                                            )
                                        }
                                    }
                                } else {
                                    Box(
                                        modifier = Modifier
                                            .size(52.dp)
                                            .clip(CircleShape)
                                            .background(Color.Black.copy(alpha = 0.55f)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.PlayArrow,
                                            contentDescription = "Play video",
                                            tint = Color.White,
                                            modifier = Modifier.size(32.dp)
                                        )
                                    }
                                }
                            }

                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .height(44.dp)
                                    .background(
                                        Brush.verticalGradient(
                                            colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.62f))
                                        )
                                    )
                            )

                            val metaLabel = buildString {
                                if (message.mediaDurationMs > 0L) {
                                    append(formatVideoDuration(message.mediaDurationMs))
                                    append(" • ")
                                }
                                append(formatFileSize(message.fileSizeBytes))
                            }
                            Text(
                                text = metaLabel,
                                fontSize = 10.5.sp,
                                color = Color.White.copy(alpha = 0.92f),
                                modifier = Modifier
                                    .align(Alignment.BottomStart)
                                    .padding(start = 8.dp, bottom = 6.dp)
                            )

                            Row(
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(end = 7.dp, bottom = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Lock,
                                    contentDescription = "Encrypted",
                                    tint = Color.White.copy(alpha = 0.85f),
                                    modifier = Modifier.size(10.dp)
                                )
                                Text(
                                    text = timeLabel,
                                    fontSize = 11.sp,
                                    color = Color.White
                                )
                                if (message.isOutgoing) {
                                    ReceiptTicks(
                                        status = message.status,
                                        size = 15.dp,
                                        tintOverride = Color.White
                                    )
                                }
                            }
                        }
                    }

                    MessageType.FILE -> {
                        val hasLocal = message.mediaPath != null
                        val isMissingForReceiver = !message.isOutgoing &&
                            !hasLocal &&
                            message.transferId != null &&
                            (message.isFileDelivered ||
                                message.transferState == FileTransferState.DELETED_LOCAL ||
                                message.transferState == FileTransferState.CACHE_EXPIRED ||
                                message.transferState == FileTransferState.FAILED)
                        val isLoading = !hasLocal && !isMissingForReceiver && message.transferId != null

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(9.dp))
                                .background(colors.chipInactive.copy(alpha = 0.7f))
                                .combinedClickable(
                                    onClick = {
                                        if (isSelectionMode) {
                                            onBubbleClick()
                                        } else {
                                            when {
                                                hasLocal -> onOpenMediaClick(message)
                                                isMissingForReceiver -> {
                                                    val tid = message.transferId
                                                    if (message.transferState == FileTransferState.FAILED) {
                                                        onReceiveOrResumeClick(tid)
                                                    } else {
                                                        onRequestResendClick(tid)
                                                    }
                                                }
                                                !message.isOutgoing && message.transferId != null -> {
                                                    // Allow tapping a stuck/stalled download to resume immediately
                                                    onReceiveOrResumeClick(message.transferId)
                                                }
                                            }
                                        }
                                    },
                                    onLongClick = onBubbleLongClick
                                )
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 10.dp, top = 10.dp, end = 10.dp, bottom = 14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(42.dp)
                                        .clip(CircleShape)
                                        .background(Color(0xFF5E35B1)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (isLoading) {
                                        CircularProgressIndicator(
                                            color = Color.White,
                                            strokeWidth = 2.dp,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    } else {
                                        Icon(
                                            imageVector = if (isMissingForReceiver) Icons.Rounded.Refresh else Icons.Rounded.AttachFile,
                                            contentDescription = "File",
                                            tint = Color.White,
                                            modifier = Modifier.size(22.dp)
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.width(10.dp))
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(end = 4.dp)
                                ) {
                                    Text(
                                        text = message.originalFileName ?: "File",
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = colors.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = if (isMissingForReceiver) {
                                            "Tap to request again • ${formatFileSize(message.fileSizeBytes)}"
                                        } else {
                                            buildString {
                                                append(formatFileSize(message.fileSizeBytes))
                                                val mimeShort = message.mediaMimeType?.substringAfterLast('/')?.uppercase()
                                                if (!mimeShort.isNullOrBlank()) {
                                                    append(" • ")
                                                    append(mimeShort.take(10))
                                                }
                                            }
                                        },
                                        fontSize = 11.5.sp,
                                        color = colors.textSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(end = if (message.isOutgoing) 64.dp else 46.dp)
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(end = 8.dp, bottom = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Lock,
                                    contentDescription = "Encrypted",
                                    tint = colors.textSecondary.copy(alpha = 0.7f),
                                    modifier = Modifier.size(10.dp)
                                )
                                Text(
                                    text = timeLabel,
                                    fontSize = 10.5.sp,
                                    color = colors.textSecondary
                                )
                                if (message.isOutgoing) {
                                    ReceiptTicks(status = message.status, size = 14.dp)
                                }
                            }
                        }
                    }

                    MessageType.VOICE_NOTE -> {
                        VoiceNoteContent(
                            mediaPath = message.mediaPath,
                            durationMs = message.mediaDurationMs,
                            waveformSamples = message.waveformSamples,
                            isOutgoing = message.isOutgoing,
                            isLoadingMedia = !message.isOutgoing &&
                                message.mediaPath == null &&
                                message.transferId != null &&
                                message.transferState != FileTransferState.FAILED,
                            rawMediaLoader = rawMediaLoader,
                            timeLabel = timeLabel,
                            status = message.status
                        )
                    }

                    MessageType.TEXT -> {
                        val (quote, bodyText) = remember(message.content) {
                            ReplyCodec.parse(message.content)
                        }
                        if (!message.isOutgoing && message.senderDisplayName.isNotBlank()) {
                            Text(
                                text = message.senderDisplayName,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.accentGreen
                            )
                            Spacer(modifier = Modifier.height(1.dp))
                        }
                        if (quote != null) {
                            val accent = if (quote.isSelf) colors.accentGreen else Color(0xFF9C8CFF)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 4.dp)
                                    .clip(RoundedCornerShape(7.dp))
                                    .background(Color.Black.copy(alpha = 0.16f))
                                    .clickable {
                                        if (quote.messageId.isNotBlank()) onQuoteClick(quote.messageId)
                                    }
                                    .padding(end = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .width(3.5.dp)
                                        .height(38.dp)
                                        .background(accent)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Column(
                                    modifier = Modifier
                                        .padding(vertical = 4.dp)
                                ) {
                                    Text(
                                        text = quote.authorName,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = accent,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = quote.snippet.ifBlank { "Message" },
                                        fontSize = 12.sp,
                                        color = colors.textSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                        MessageTextWithMeta(
                            textContent = { onTextLayout ->
                                EmojiAwareMessageText(
                                    text = bodyText,
                                    baseFontSize = 15.sp,
                                    baseLineHeight = 20.sp,
                                    color = colors.textPrimary,
                                    onTextLayout = onTextLayout
                                )
                            },
                            metaContent = {
                                MessageMetaRow(
                                    timeLabel = timeLabel,
                                    isOutgoing = message.isOutgoing,
                                    status = message.status
                                )
                            },
                            modifier = if (quote != null) Modifier.fillMaxWidth() else Modifier
                        )
                    }

                    MessageType.SYSTEM -> {}
                }
            }
        }
        if (message.isOutgoing && message.status == MessageStatus.FAILED && !message.isDeleted) {
            Row(
                modifier = Modifier
                    .padding(top = 2.dp, end = 4.dp)
                    .combinedClickable(onClick = { onResendClick(message) }),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = "Resend",
                    tint = androidx.compose.ui.graphics.Color(0xFFD93025),
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = "User offline • Resend",
                    fontSize = 11.sp,
                    color = androidx.compose.ui.graphics.Color(0xFFD93025)
                )
            }
        }
    }
    }
}

@Composable
private fun PhotoShimmerSkeleton(progress: Float?) {
    val transition = rememberInfiniteTransition(label = "photo_skeleton")
    // Read animation State ONLY inside drawBehind so zero recompositions occur per frame
    val shiftState = transition.animateFloat(
        initialValue = -0.5f,
        targetValue = 1.5f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "shimmer_shift"
    )
    val baseColor = VaultChatThemeTokens.colors.chipInactive.copy(alpha = 0.55f)
    val highlightColor = VaultChatThemeTokens.colors.chipInactive.copy(alpha = 0.92f)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                val w = size.width
                val h = size.height
                val x = w * shiftState.value
                drawRect(
                    brush = Brush.linearGradient(
                        colors = listOf(baseColor, highlightColor, baseColor),
                        start = Offset(x - w * 0.35f, 0f),
                        end = Offset(x + w * 0.35f, h)
                    )
                )
            },
        contentAlignment = Alignment.Center
    ) {
        if (progress != null) {
            CircularProgressIndicator(
                progress = { progress },
                color = Color.White,
                trackColor = Color.Black.copy(alpha = 0.25f),
                strokeWidth = 3.dp,
                modifier = Modifier.size(34.dp)
            )
        } else {
            CircularProgressIndicator(
                color = Color.White.copy(alpha = 0.85f),
                strokeWidth = 2.5.dp,
                modifier = Modifier.size(28.dp)
            )
        }
    }
}

internal fun formatFileSize(bytes: Long): String = when {
    bytes <= 0L -> "0 B"
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> "%.1f KB".format(bytes / 1024f)
    else -> "%.1f MB".format(bytes / (1024f * 1024f))
}

private val CALL_DURATION_REGEX = Regex("""\b(\d+:\d{2})\b""")

/**
 * Parses new and legacy call-log system messages into (isVideo, isUnanswered, subtitle)
 * so they render as authentic WhatsApp-style call bubbles instead of centered yellow pills.
 */
private fun parseCallLogBubble(content: String): Triple<Boolean, Boolean, String>? {
    val trimmed = content.trim()
    val lower = trimmed.lowercase(Locale.ROOT)
    val isCallEntry = lower.startsWith("voice call") ||
        lower.startsWith("video call") ||
        lower.startsWith("encrypted voice call") ||
        lower.startsWith("encrypted video call") ||
        lower.startsWith("missed encrypted voice call") ||
        lower.startsWith("missed encrypted video call")
    if (!isCallEntry) return null

    val isVideo = lower.contains("video call")
    val durationMatch = CALL_DURATION_REGEX.find(trimmed)?.groupValues?.getOrNull(1)
    return if (durationMatch != null) {
        Triple(isVideo, false, durationMatch)
    } else {
        Triple(isVideo, true, "No answer")
    }
}

private val EMOJI_BUBBLE_FONT_SIZE = 26.sp
private val EMOJI_ONLY_LINE_HEIGHT = 33.sp

private data class ParsedEmojiText(
    val hasEmoji: Boolean,
    val isEmojiOnly: Boolean,
    val annotated: androidx.compose.ui.text.AnnotatedString?
)

private fun isEmojiCluster(cluster: String): Boolean {
    if (cluster.isEmpty()) return false
    var i = 0
    while (i < cluster.length) {
        val cp = cluster.codePointAt(i)
        if (cp == 0xFE0F || cp == 0x20E3) return true
        if (cp in 0x1F000..0x1FAFF ||
            cp in 0x2600..0x27BF ||
            cp in 0x2300..0x23FF ||
            cp in 0x2B00..0x2BFF ||
            cp == 0x203C ||
            cp == 0x2049 ||
            cp == 0x2139 ||
            cp in 0x2194..0x21AA ||
            cp in 0x25AA..0x25FE ||
            cp == 0x2934 ||
            cp == 0x2935 ||
            cp == 0x3030 ||
            cp == 0x303D ||
            cp == 0x3297 ||
            cp == 0x3299
        ) {
            return true
        }
        i += Character.charCount(cp)
    }
    return false
}

private fun parseEmojiText(text: String): ParsedEmojiText {
    if (text.isEmpty()) return ParsedEmojiText(false, false, null)
    // Fast path: pure ASCII never contains emoji
    var hasNonAscii = false
    for (idx in text.indices) {
        if (text[idx].code >= 0x80) {
            hasNonAscii = true
            break
        }
    }
    if (!hasNonAscii) return ParsedEmojiText(false, false, null)

    val iterator = BreakIterator.getCharacterInstance()
    iterator.setText(text)
    val emojiRanges = ArrayList<IntRange>()
    var onlyEmojiOrSpace = true
    var start = iterator.first()
    var end = iterator.next()
    while (end != BreakIterator.DONE) {
        val cluster = text.substring(start, end)
        if (isEmojiCluster(cluster)) {
            emojiRanges.add(start until end)
        } else if (cluster.isNotBlank()) {
            onlyEmojiOrSpace = false
        }
        start = end
        end = iterator.next()
    }

    if (emojiRanges.isEmpty()) return ParsedEmojiText(false, false, null)
    if (onlyEmojiOrSpace) return ParsedEmojiText(hasEmoji = true, isEmojiOnly = true, annotated = null)

    val annotated = buildAnnotatedString {
        append(text)
        for (range in emojiRanges) {
            addStyle(SpanStyle(fontSize = EMOJI_BUBBLE_FONT_SIZE), range.first, range.last + 1)
        }
    }
    return ParsedEmojiText(hasEmoji = true, isEmojiOnly = false, annotated = annotated)
}

@Composable
private fun MessageMetaRow(
    timeLabel: String,
    isOutgoing: Boolean,
    status: MessageStatus,
    modifier: Modifier = Modifier
) {
    val colors = VaultChatThemeTokens.colors
    Row(
        modifier = modifier,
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
        if (isOutgoing) {
            ReceiptTicks(status = status, size = 15.dp)
        }
    }
}

private class TextLineMetrics {
    var lineCount: Int = 0
    var lastLineWidth: Float = 0f
    var lastLineBaseline: Float = 0f
}

/**
 * WhatsApp-style text + timestamp layout: places the lock/time/ticks inline to the
 * right of the last line when space allows, aligning the timer's top edge with the
 * bottom (baseline) of the message text, and tucks them closely below when full.
 */
@Composable
private fun MessageTextWithMeta(
    textContent: @Composable (onTextLayout: (TextLayoutResult) -> Unit) -> Unit,
    metaContent: @Composable () -> Unit,
    modifier: Modifier = Modifier
) {
    val metrics = remember { TextLineMetrics() }
    val onTextLayout: (TextLayoutResult) -> Unit = remember(metrics) {
        { result ->
            metrics.lineCount = result.lineCount
            if (result.lineCount > 0) {
                val last = result.lineCount - 1
                metrics.lastLineWidth = (result.getLineRight(last) - result.getLineLeft(last)).coerceAtLeast(0f)
                metrics.lastLineBaseline = result.getLineBaseline(last)
            } else {
                metrics.lastLineWidth = 0f
                metrics.lastLineBaseline = 0f
            }
        }
    }

    Layout(
        content = {
            textContent(onTextLayout)
            metaContent()
        },
        modifier = modifier
    ) { measurables, constraints ->
        val gapPx = 8.dp.roundToPx()
        val belowPullPx = 4.dp.roundToPx()
        // Compensate for top leading inside MessageMetaRow so the visible top of timer digits aligns with message text baseline
        val metaTopAdjustPx = 4.dp.roundToPx()

        val metaPlaceable = measurables[1].measure(Constraints(maxWidth = constraints.maxWidth))
        val textPlaceable = measurables[0].measure(constraints.copy(minWidth = 0))

        val lastLineWidth = if (metrics.lineCount > 0) {
            kotlin.math.ceil(metrics.lastLineWidth).toInt().coerceAtLeast(0)
        } else {
            textPlaceable.width
        }

        val fitsInline = lastLineWidth + gapPx + metaPlaceable.width <= constraints.maxWidth
        val totalWidth = if (fitsInline) {
            maxOf(textPlaceable.width, lastLineWidth + gapPx + metaPlaceable.width, constraints.minWidth)
        } else {
            maxOf(textPlaceable.width, metaPlaceable.width, constraints.minWidth)
        }.coerceAtMost(constraints.maxWidth)

        val metaY = if (fitsInline) {
            if (metrics.lineCount > 0) {
                // Align top of timer/ticks with the bottom (baseline) of the last line of message text
                (metrics.lastLineBaseline - metaTopAdjustPx).toInt().coerceAtLeast(0)
            } else {
                (textPlaceable.height - metaPlaceable.height / 2).coerceAtLeast(0)
            }
        } else {
            (textPlaceable.height - belowPullPx).coerceAtLeast(0)
        }

        val totalHeight = maxOf(textPlaceable.height, metaY + metaPlaceable.height)

        layout(totalWidth, totalHeight) {
            textPlaceable.placeRelative(0, 0)
            val metaX = totalWidth - metaPlaceable.width
            metaPlaceable.placeRelative(metaX, metaY)
        }
    }
}

@Composable
private fun EmojiAwareMessageText(
    text: String,
    baseFontSize: TextUnit,
    baseLineHeight: TextUnit,
    color: Color,
    modifier: Modifier = Modifier,
    onTextLayout: (TextLayoutResult) -> Unit = {}
) {
    val parsed = remember(text) { parseEmojiText(text) }
    val baseStyle = LocalTextStyle.current
    when {
        parsed.isEmojiOnly -> {
            Text(
                text = text,
                style = baseStyle.copy(
                    fontSize = EMOJI_BUBBLE_FONT_SIZE,
                    lineHeight = EMOJI_ONLY_LINE_HEIGHT,
                    color = color
                ),
                onTextLayout = onTextLayout,
                modifier = modifier
            )
        }
        parsed.hasEmoji && parsed.annotated != null -> {
            // Clear inherited Material lineHeight so lines containing 30.sp emojis expand without clipping
            Text(
                text = parsed.annotated,
                style = baseStyle.copy(
                    fontSize = baseFontSize,
                    lineHeight = TextUnit.Unspecified,
                    color = color
                ),
                onTextLayout = onTextLayout,
                modifier = modifier
            )
        }
        else -> {
            Text(
                text = text,
                fontSize = baseFontSize,
                lineHeight = baseLineHeight,
                color = color,
                onTextLayout = onTextLayout,
                modifier = modifier
            )
        }
    }
}
