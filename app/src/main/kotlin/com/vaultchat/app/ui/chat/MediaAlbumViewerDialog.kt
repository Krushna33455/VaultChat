package com.vaultchat.app.ui.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.vaultchat.app.domain.model.FileTransferState
import com.vaultchat.app.domain.model.Message
import com.vaultchat.app.domain.model.MessageStatus
import com.vaultchat.app.domain.model.MessageType
import com.vaultchat.app.ui.components.ReceiptTicks
import com.vaultchat.app.ui.theme.VaultChatThemeTokens
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed interface ChatTimelineItem {
    data class Single(val message: Message) : ChatTimelineItem
    data class Album(val messages: List<Message>) : ChatTimelineItem
}

/**
 * Groups consecutive same-sender non-deleted IMAGE/VIDEO messages sent within 2 minutes
 * into a single WhatsApp-style album bubble.
 */
private const val BATCH_GROUP_WINDOW_MS = 50L

fun groupTimelineItems(messages: List<Message>): List<ChatTimelineItem> {
    if (messages.isEmpty()) return emptyList()
    val result = ArrayList<ChatTimelineItem>(messages.size)
    var i = 0
    while (i < messages.size) {
        val current = messages[i]
        // Collapse consecutive deleted batch-album photos/videos from the same sender into 1 clean deleted bubble
        if (current.isDeleted &&
            !current.isSystemMessage &&
            (current.type == MessageType.IMAGE || current.type == MessageType.VIDEO)
        ) {
            var lastTs = current.timestamp
            var j = i + 1
            while (j < messages.size) {
                val next = messages[j]
                val sameDeletedGroup = next.isDeleted &&
                    !next.isSystemMessage &&
                    (next.type == MessageType.IMAGE || next.type == MessageType.VIDEO) &&
                    next.isOutgoing == current.isOutgoing &&
                    next.senderId == current.senderId &&
                    kotlin.math.abs(next.timestamp - lastTs) <= BATCH_GROUP_WINDOW_MS
                if (sameDeletedGroup) {
                    lastTs = next.timestamp
                    j++
                } else {
                    break
                }
            }
            result.add(ChatTimelineItem.Single(current))
            i = j
            continue
        }
        val isMedia = !current.isDeleted &&
            !current.isSystemMessage &&
            (current.type == MessageType.IMAGE || current.type == MessageType.VIDEO)
        if (!isMedia) {
            result.add(ChatTimelineItem.Single(current))
            i++
            continue
        }
        val group = mutableListOf(current)
        var j = i + 1
        while (j < messages.size) {
            val next = messages[j]
            val sameGroup = !next.isDeleted &&
                !next.isSystemMessage &&
                (next.type == MessageType.IMAGE || next.type == MessageType.VIDEO) &&
                next.isOutgoing == current.isOutgoing &&
                next.senderId == current.senderId &&
                kotlin.math.abs(next.timestamp - group.last().timestamp) <= BATCH_GROUP_WINDOW_MS
            if (sameGroup) {
                group.add(next)
                j++
            } else {
                break
            }
        }
        if (group.size >= 2) {
            result.add(ChatTimelineItem.Album(group))
        } else {
            result.add(ChatTimelineItem.Single(current))
        }
        i = j
    }
    return result
}

private val ALBUM_TIME_FORMATTER: ThreadLocal<SimpleDateFormat> = ThreadLocal.withInitial {
    SimpleDateFormat("HH:mm", Locale.getDefault())
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MediaAlbumBubble(
    messages: List<Message>,
    thumbnailProvider: (String?) -> Bitmap?,
    thumbnailLoader: suspend (String?) -> Bitmap?,
    videoThumbnailLoader: suspend (String?) -> Bitmap?,
    isSelected: Boolean,
    isSelectionMode: Boolean,
    onAlbumClick: () -> Unit,
    onAlbumLongClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = VaultChatThemeTokens.colors
    val last = messages.last()
    val bubbleColor = if (last.isOutgoing) colors.sentBubble else colors.receivedBubble
    val bubbleShape = if (last.isOutgoing) {
        RoundedCornerShape(topStart = 12.dp, topEnd = 2.dp, bottomStart = 12.dp, bottomEnd = 12.dp)
    } else {
        RoundedCornerShape(topStart = 2.dp, topEnd = 12.dp, bottomStart = 12.dp, bottomEnd = 12.dp)
    }
    val timeLabel = remember(last.timestamp) {
        ALBUM_TIME_FORMATTER.get()?.format(Date(last.timestamp)).orEmpty()
    }
    val extraCount = (messages.size - 4).coerceAtLeast(0)
    val failedCount = remember(messages) {
        messages.count { it.isOutgoing && it.status == MessageStatus.FAILED }
    }
    // Show double tick as soon as 1 or more images are delivered; blue double tick only when ALL are read
    val aggregateStatus = remember(messages) {
        when {
            messages.all { it.status == MessageStatus.READ } -> MessageStatus.READ
            messages.any { it.status == MessageStatus.DELIVERED || it.status == MessageStatus.READ } -> MessageStatus.DELIVERED
            messages.any { it.status == MessageStatus.SENDING } -> MessageStatus.SENDING
            messages.any { it.status == MessageStatus.SENT } -> MessageStatus.SENT
            else -> MessageStatus.FAILED
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(if (isSelected) colors.accentGreen.copy(alpha = 0.18f) else Color.Transparent)
            .padding(horizontal = 10.dp, vertical = 2.dp),
        horizontalAlignment = if (last.isOutgoing) Alignment.End else Alignment.Start
    ) {
        Surface(
            shape = bubbleShape,
            color = bubbleColor,
            shadowElevation = 0.dp,
            modifier = Modifier
                .width(264.dp)
                .combinedClickable(
                    onClick = {
                        if (isSelectionMode) onAlbumLongClick() else onAlbumClick()
                    },
                    onLongClick = onAlbumLongClick
                )
        ) {
            Box(
                modifier = Modifier
                    .padding(3.dp)
                    .clip(RoundedCornerShape(9.dp))
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    when (messages.size) {
                        2 -> {
                            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                AlbumTile(
                                    message = messages[0],
                                    thumbnailProvider = thumbnailProvider,
                                    thumbnailLoader = thumbnailLoader,
                                    videoThumbnailLoader = videoThumbnailLoader,
                                    extraOverlayCount = 0,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(148.dp)
                                )
                                AlbumTile(
                                    message = messages[1],
                                    thumbnailProvider = thumbnailProvider,
                                    thumbnailLoader = thumbnailLoader,
                                    videoThumbnailLoader = videoThumbnailLoader,
                                    extraOverlayCount = 0,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(148.dp)
                                )
                            }
                        }

                        3 -> {
                            AlbumTile(
                                message = messages[0],
                                thumbnailProvider = thumbnailProvider,
                                thumbnailLoader = thumbnailLoader,
                                videoThumbnailLoader = videoThumbnailLoader,
                                extraOverlayCount = 0,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(136.dp)
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                AlbumTile(
                                    message = messages[1],
                                    thumbnailProvider = thumbnailProvider,
                                    thumbnailLoader = thumbnailLoader,
                                    videoThumbnailLoader = videoThumbnailLoader,
                                    extraOverlayCount = 0,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(112.dp)
                                )
                                AlbumTile(
                                    message = messages[2],
                                    thumbnailProvider = thumbnailProvider,
                                    thumbnailLoader = thumbnailLoader,
                                    videoThumbnailLoader = videoThumbnailLoader,
                                    extraOverlayCount = 0,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(112.dp)
                                )
                            }
                        }

                        else -> {
                            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                AlbumTile(
                                    message = messages[0],
                                    thumbnailProvider = thumbnailProvider,
                                    thumbnailLoader = thumbnailLoader,
                                    videoThumbnailLoader = videoThumbnailLoader,
                                    extraOverlayCount = 0,
                                    modifier = Modifier
                                        .weight(1f)
                                        .aspectRatio(1f)
                                )
                                AlbumTile(
                                    message = messages[1],
                                    thumbnailProvider = thumbnailProvider,
                                    thumbnailLoader = thumbnailLoader,
                                    videoThumbnailLoader = videoThumbnailLoader,
                                    extraOverlayCount = 0,
                                    modifier = Modifier
                                        .weight(1f)
                                        .aspectRatio(1f)
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                AlbumTile(
                                    message = messages[2],
                                    thumbnailProvider = thumbnailProvider,
                                    thumbnailLoader = thumbnailLoader,
                                    videoThumbnailLoader = videoThumbnailLoader,
                                    extraOverlayCount = 0,
                                    modifier = Modifier
                                        .weight(1f)
                                        .aspectRatio(1f)
                                )
                                AlbumTile(
                                    message = messages[3],
                                    thumbnailProvider = thumbnailProvider,
                                    thumbnailLoader = thumbnailLoader,
                                    videoThumbnailLoader = videoThumbnailLoader,
                                    extraOverlayCount = extraCount,
                                    modifier = Modifier
                                        .weight(1f)
                                        .aspectRatio(1f)
                                )
                            }
                        }
                    }
                }

                // Bottom-right timestamp + lock + double ticks overlay
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(38.dp)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.58f))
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
                    if (last.isOutgoing) {
                        ReceiptTicks(
                            status = aggregateStatus,
                            size = 15.dp,
                            tintOverride = Color.White
                        )
                    }
                }
            }
        }
        if (last.isOutgoing && failedCount > 0) {
            Row(
                modifier = Modifier
                    .padding(top = 2.dp, end = 4.dp)
                    .combinedClickable(onClick = onAlbumClick),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = "Retry failed photos",
                    tint = Color(0xFFD93025),
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = if (failedCount == messages.size) "Failed • Tap to retry" else "$failedCount failed • Tap to retry",
                    fontSize = 11.sp,
                    color = Color(0xFFD93025)
                )
            }
        }
    }
}

@Composable
private fun AlbumTile(
    message: Message,
    thumbnailProvider: (String?) -> Bitmap?,
    thumbnailLoader: suspend (String?) -> Bitmap?,
    videoThumbnailLoader: suspend (String?) -> Bitmap?,
    extraOverlayCount: Int,
    modifier: Modifier = Modifier
) {
    val cached = remember(message.mediaPath) { thumbnailProvider(message.mediaPath) }
    val loaded by produceState(initialValue = cached, message.mediaPath) {
        if (value == null && message.mediaPath != null) {
            value = if (message.type == MessageType.VIDEO) {
                videoThumbnailLoader(message.mediaPath)
            } else {
                thumbnailLoader(message.mediaPath)
            }
        }
    }
    val img = remember(loaded) { loaded?.asImageBitmap() }
    val isGif = remember(message.mediaMimeType, message.mediaPath) {
        isGifMedia(message.mediaMimeType, message.mediaPath)
    }

    val isOutgoingFailed = message.isOutgoing && message.status == MessageStatus.FAILED
    val isSending = message.isOutgoing && message.status == MessageStatus.SENDING

    Box(
        modifier = modifier.background(Color(0xFF1A252C)),
        contentAlignment = Alignment.Center
    ) {
        if (img != null) {
            Image(
                bitmap = img,
                contentDescription = if (message.type == MessageType.VIDEO) "Video" else "Photo",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else if (isSending || (!message.isOutgoing && message.transferId != null)) {
            CircularProgressIndicator(
                color = Color.White.copy(alpha = 0.7f),
                strokeWidth = 2.dp,
                modifier = Modifier.size(20.dp)
            )
        }

        if (isSending && img != null && extraOverlayCount == 0) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.25f)),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(
                    color = Color.White,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(22.dp)
                )
            }
        }

        if (isOutgoingFailed && extraOverlayCount == 0) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.38f)),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(Color(0xFFD93025).copy(alpha = 0.9f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "Retry",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }

        if (isGif && extraOverlayCount == 0 && img != null) {
            Surface(
                shape = RoundedCornerShape(4.dp),
                color = Color.Black.copy(alpha = 0.62f),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(6.dp)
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

        if (message.type == MessageType.VIDEO && extraOverlayCount == 0 && img != null) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = "Video",
                    tint = Color.White,
                    modifier = Modifier.size(22.dp)
                )
            }
        }

        if (extraOverlayCount > 0) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "+$extraOverlayCount",
                    color = Color.White,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

/**
 * Full-screen WhatsApp-style album viewer displaying all grouped photos & videos together.
 * Tapping a photo opens zoomable fullscreen view; tapping a video opens VideoPlayerDialog.
 * Closing or pressing Back inside either returns straight back to this album viewer.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MediaAlbumViewerDialog(
    messages: List<Message>,
    title: String,
    thumbnailProvider: (String?) -> Bitmap?,
    thumbnailLoader: suspend (String?) -> Bitmap?,
    videoThumbnailLoader: suspend (String?) -> Bitmap?,
    loadFullImageBytes: suspend (String) -> ByteArray?,
    exportDecryptedVideo: suspend (File, String, String?) -> File?,
    onReceiveOrResumeClick: (String) -> Unit,
    onRequestResendClick: (String) -> Unit,
    onResendMessage: (Message) -> Unit = {},
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val albumPhotos = remember(messages) {
        messages.filter { it.type == MessageType.IMAGE && it.mediaPath != null }
    }
    var activePhotoIndex by remember { mutableStateOf<Int?>(null) }
    var activeVideo by remember { mutableStateOf<Pair<File, String>?>(null) }

    Dialog(
        onDismissRequest = {
            when {
                activePhotoIndex != null -> activePhotoIndex = null
                activeVideo != null -> activeVideo = null
                else -> onDismiss()
            }
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect {
            dialogWindow?.setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        BackHandler {
            when {
                activePhotoIndex != null -> activePhotoIndex = null
                activeVideo != null -> activeVideo = null
                else -> onDismiss()
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF0B141A))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF1F2C34))
                        .padding(horizontal = 4.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back to chat",
                            tint = Color.White
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = title,
                            color = Color.White,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "${messages.size} items",
                            color = Color.White.copy(alpha = 0.72f),
                            fontSize = 12.sp
                        )
                    }
                }

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(0.dp)
                ) {
                    itemsIndexed(messages, key = { _, it -> it.id }) { idx, msg ->
                        val cachedThumb = remember(msg.mediaPath) { thumbnailProvider(msg.mediaPath) }
                        val thumbLoaded by produceState(initialValue = cachedThumb, msg.mediaPath) {
                            if (value == null && msg.mediaPath != null) {
                                value = if (msg.type == MessageType.VIDEO) {
                                    videoThumbnailLoader(msg.mediaPath)
                                } else {
                                    thumbnailLoader(msg.mediaPath)
                                }
                            }
                        }
                        val mightAnimate = remember(msg.mediaMimeType, msg.mediaPath) {
                            isPossiblyAnimatedMedia(msg.mediaMimeType, msg.mediaPath)
                        }
                        val rawBytes by produceState<ByteArray?>(initialValue = null, msg.mediaPath, msg.type) {
                            if (msg.type == MessageType.IMAGE && msg.mediaPath != null) {
                                value = loadFullImageBytes(msg.mediaPath)
                            }
                        }
                        // Decode full original photo quality (never low-res thumbnail) inside the photo viewing window
                        val fullPhotoBmp by produceState<Bitmap?>(initialValue = null, rawBytes, msg.type) {
                            val bytes = rawBytes
                            if (msg.type == MessageType.IMAGE && bytes != null && !isAnimatedImageBytes(bytes)) {
                                value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    runCatching {
                                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                                        var sample = 1
                                        while (bounds.outWidth / sample > 2560 || bounds.outHeight / sample > 2560) {
                                            sample *= 2
                                        }
                                        val opts = BitmapFactory.Options().apply {
                                            inSampleSize = sample
                                            inPreferredConfig = Bitmap.Config.ARGB_8888
                                        }
                                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                                    }.getOrNull()
                                }
                            }
                        }
                        val animBytes = if (mightAnimate) rawBytes else null
                        val isAnim = remember(animBytes, msg.mediaMimeType, msg.mediaPath) {
                            isGifMedia(msg.mediaMimeType, msg.mediaPath) ||
                                (animBytes != null && isAnimatedImageBytes(animBytes))
                        }
                        val displayedBmp = fullPhotoBmp ?: thumbLoaded
                        val img = remember(displayedBmp) { displayedBmp?.asImageBitmap() }
                        val aspect = remember(img) {
                            if (img != null && img.height > 0) {
                                (img.width.toFloat() / img.height.toFloat()).coerceIn(0.65f, 1.85f)
                            } else 1.25f
                        }
                        val missingForReceiver = !msg.isOutgoing &&
                            msg.mediaPath == null &&
                            msg.transferId != null &&
                            (msg.isFileDelivered ||
                                msg.transferState == FileTransferState.DELETED_LOCAL ||
                                msg.transferState == FileTransferState.CACHE_EXPIRED ||
                                msg.transferState == FileTransferState.FAILED)

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(aspect)
                                .background(Color(0xFF141E24))
                                .combinedClickable(
                                    onClick = {
                                        val path = msg.mediaPath
                                        when {
                                            path != null && msg.type == MessageType.IMAGE -> {
                                                val photoIdx = albumPhotos.indexOfFirst { it.id == msg.id }
                                                if (photoIdx >= 0) activePhotoIndex = photoIdx
                                            }
                                            path != null && msg.type == MessageType.VIDEO -> {
                                                scope.launch {
                                                    val exported = exportDecryptedVideo(
                                                        context.cacheDir,
                                                        path,
                                                        msg.originalFileName
                                                    ) ?: return@launch
                                                    activeVideo = exported to (msg.originalFileName?.ifBlank { null } ?: "Video")
                                                }
                                            }
                                            missingForReceiver -> {
                                                val tid = msg.transferId ?: return@combinedClickable
                                                if (msg.transferState == FileTransferState.FAILED) {
                                                    onReceiveOrResumeClick(tid)
                                                } else {
                                                    onRequestResendClick(tid)
                                                }
                                            }
                                            !msg.isOutgoing && msg.transferId != null -> {
                                                onReceiveOrResumeClick(msg.transferId)
                                            }
                                        }
                                    }
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            if (isAnim && animBytes != null) {
                                AnimatedGifImage(
                                    bytes = animBytes!!,
                                    scaleType = android.widget.ImageView.ScaleType.CENTER_CROP,
                                    modifier = Modifier.fillMaxSize()
                                )
                            } else if (img != null) {
                                Image(
                                    bitmap = img,
                                    contentDescription = if (msg.type == MessageType.VIDEO) "Video" else "Photo",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize()
                                )
                            } else if (missingForReceiver) {
                                Surface(
                                    shape = RoundedCornerShape(20.dp),
                                    color = Color.Black.copy(alpha = 0.6f)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = if (msg.transferState == FileTransferState.FAILED) {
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
                                            text = if (msg.transferState == FileTransferState.FAILED) "Retry" else "Request again",
                                            color = Color.White,
                                            fontSize = 12.5.sp
                                        )
                                    }
                                }
                            } else {
                                CircularProgressIndicator(
                                    color = Color.White.copy(alpha = 0.8f),
                                    strokeWidth = 2.5.dp,
                                    modifier = Modifier.size(30.dp)
                                )
                            }

                            if (msg.isOutgoing && msg.status == MessageStatus.FAILED) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(Color.Black.copy(alpha = 0.38f))
                                        .combinedClickable(onClick = { onResendMessage(msg) }),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(20.dp),
                                        color = Color(0xFFD93025).copy(alpha = 0.92f)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Refresh,
                                                contentDescription = "Retry",
                                                tint = Color.White,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(
                                                text = "Retry",
                                                color = Color.White,
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                    }
                                }
                            } else if (msg.isOutgoing && msg.status == MessageStatus.SENDING) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(Color.Black.copy(alpha = 0.25f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    CircularProgressIndicator(
                                        color = Color.White,
                                        strokeWidth = 2.5.dp,
                                        modifier = Modifier.size(30.dp)
                                    )
                                }
                            }

                            if (msg.type == MessageType.VIDEO && img != null &&
                                !(msg.isOutgoing && msg.status == MessageStatus.FAILED)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(54.dp)
                                        .clip(CircleShape)
                                        .background(Color.Black.copy(alpha = 0.58f)),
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

                        if (idx < messages.lastIndex) {
                            HorizontalDivider(
                                color = Color.White.copy(alpha = 0.14f),
                                thickness = 0.75.dp,
                                modifier = Modifier.padding(horizontal = 24.dp, vertical = 14.dp)
                            )
                        }
                    }
                }
            }

            // Fullscreen swipeable photo pager INSIDE the album viewer (only for grouped album photos)
            activePhotoIndex?.let { startIndex ->
                if (albumPhotos.isNotEmpty()) {
                    val safeStart = startIndex.coerceIn(0, albumPhotos.lastIndex)
                    val pagerState = rememberPagerState(initialPage = safeStart) { albumPhotos.size }
                    var isCurrentPageZoomed by remember { mutableStateOf(false) }

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black)
                    ) {
                        HorizontalPager(
                            state = pagerState,
                            userScrollEnabled = !isCurrentPageZoomed,
                            beyondViewportPageCount = 1,
                            modifier = Modifier.fillMaxSize()
                        ) { page ->
                            val photoMsg = albumPhotos[page]
                            val path = photoMsg.mediaPath
                            var scale by remember(photoMsg.id) { mutableFloatStateOf(1f) }
                            var offset by remember(photoMsg.id) { mutableStateOf(Offset.Zero) }

                            // Reset zoom/pan when leaving this page
                            androidx.compose.runtime.LaunchedEffect(pagerState.currentPage) {
                                if (pagerState.currentPage != page) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    isCurrentPageZoomed = scale > 1.05f
                                }
                            }

                            val pageBytes by produceState<ByteArray?>(initialValue = null, path) {
                                if (path != null) value = loadFullImageBytes(path)
                            }
                            val pageBmp by produceState<androidx.compose.ui.graphics.ImageBitmap?>(initialValue = null, pageBytes) {
                                val bytes = pageBytes ?: return@produceState
                                if (!isAnimatedImageBytes(bytes)) {
                                    value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()
                                    }
                                }
                            }

                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .pointerInput(photoMsg.id) {
                                        detectTapGestures(
                                            onDoubleTap = {
                                                if (scale > 1.2f) {
                                                    scale = 1f
                                                    offset = Offset.Zero
                                                    isCurrentPageZoomed = false
                                                } else {
                                                    scale = 2.5f
                                                    isCurrentPageZoomed = true
                                                }
                                            }
                                        )
                                    }
                                    .pointerInput(photoMsg.id) {
                                        // Allow 1-finger horizontal swipes to pass straight to HorizontalPager when not zoomed
                                        awaitEachGesture {
                                            awaitFirstDown(requireUnconsumed = false)
                                            do {
                                                val event = awaitPointerEvent()
                                                val isMultiTouch = event.changes.count { it.pressed } >= 2
                                                if (isMultiTouch || scale > 1.05f) {
                                                    val zoomChange = event.calculateZoom()
                                                    val panChange = event.calculatePan()
                                                    val nextScale = (scale * zoomChange).coerceIn(1f, 5f)
                                                    if (zoomChange != 1f || scale > 1.05f) {
                                                        scale = nextScale
                                                        isCurrentPageZoomed = nextScale > 1.05f
                                                        if (nextScale <= 1.01f) {
                                                            offset = Offset.Zero
                                                        } else {
                                                            val maxX = (size.width * (nextScale - 1f)) / 2f
                                                            val maxY = (size.height * (nextScale - 1f)) / 2f
                                                            offset = Offset(
                                                                x = (offset.x + panChange.x).coerceIn(-maxX, maxX),
                                                                y = (offset.y + panChange.y).coerceIn(-maxY, maxY)
                                                            )
                                                        }
                                                        event.changes.forEach { it.consume() }
                                                    }
                                                }
                                            } while (event.changes.any { it.pressed })
                                        }
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                val bytes = pageBytes
                                when {
                                    bytes != null && isAnimatedImageBytes(bytes) -> {
                                        AnimatedGifImage(
                                            bytes = bytes,
                                            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER,
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .graphicsLayer {
                                                    scaleX = scale
                                                    scaleY = scale
                                                    translationX = offset.x
                                                    translationY = offset.y
                                                }
                                        )
                                    }
                                    pageBmp != null -> {
                                        Image(
                                            bitmap = pageBmp!!,
                                            contentDescription = "Fullscreen photo",
                                            contentScale = ContentScale.Fit,
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .graphicsLayer {
                                                    scaleX = scale
                                                    scaleY = scale
                                                    translationX = offset.x
                                                    translationY = offset.y
                                                }
                                        )
                                    }
                                    else -> {
                                        CircularProgressIndicator(
                                            color = Color.White.copy(alpha = 0.85f),
                                            strokeWidth = 2.5.dp,
                                            modifier = Modifier.size(32.dp)
                                        )
                                    }
                                }
                            }
                        }

                        // Top counter + close button
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .align(Alignment.TopCenter)
                                .background(
                                    Brush.verticalGradient(
                                        colors = listOf(Color.Black.copy(alpha = 0.65f), Color.Transparent)
                                    )
                                )
                                .statusBarsPadding()
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Spacer(modifier = Modifier.size(48.dp))
                            Text(
                                text = "${pagerState.currentPage + 1} / ${albumPhotos.size}",
                                color = Color.White,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium
                            )
                            IconButton(onClick = { activePhotoIndex = null }) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Close photo",
                                    tint = Color.White
                                )
                            }
                        }
                    }
                }
            }

            // Video player overlay INSIDE the album viewer so closing/back returns here
            activeVideo?.let { (videoFile, videoTitle) ->
                VideoPlayerDialog(
                    videoFile = videoFile,
                    title = videoTitle,
                    onDismiss = { activeVideo = null }
                )
            }
        }
    }
}
