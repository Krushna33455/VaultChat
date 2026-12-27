package com.vaultchat.app.ui.chat

import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import kotlinx.coroutines.delay
import java.io.File
import java.util.Locale

private val SUPPORTED_VIDEO_EXTENSIONS = setOf("mp4", "m4v", "webm", "mkv", "mov", "3gp", "3gpp", "avi")

fun isSupportedVideoFormat(fileName: String?, mimeType: String?): Boolean {
    val ext = fileName?.substringAfterLast('.', "")?.lowercase(Locale.ROOT).orEmpty()
    if (ext in SUPPORTED_VIDEO_EXTENSIONS) return true
    val mime = mimeType?.lowercase(Locale.ROOT).orEmpty()
    return mime == "video/mp4" ||
        mime == "video/webm" ||
        mime == "video/x-matroska" ||
        mime == "video/quicktime" ||
        mime == "video/3gpp" ||
        mime == "video/x-m4v" ||
        mime == "video/avi" ||
        mime == "video/x-msvideo"
}

@Composable
fun VideoPlayerDialog(
    videoFile: File,
    title: String,
    onDismiss: () -> Unit
) {
    var mediaPlayerRef by remember { mutableStateOf<MediaPlayer?>(null) }
    var surfaceRef by remember { mutableStateOf<Surface?>(null) }
    var isPrepared by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(false) }
    var isMuted by remember { mutableStateOf(false) }
    var isSeeking by remember { mutableStateOf(false) }
    var controlsVisible by remember { mutableStateOf(true) }
    var hideTrigger by remember { mutableIntStateOf(0) }
    var currentMs by remember { mutableIntStateOf(0) }
    var durationMs by remember { mutableIntStateOf(0) }
    var videoAspect by remember { mutableFloatStateOf(16f / 9f) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    var scale by remember(videoFile) { mutableFloatStateOf(1f) }
    var offset by remember(videoFile) { mutableStateOf(Offset.Zero) }

    LaunchedEffect(isPlaying, isPrepared, isSeeking) {
        while (isPrepared && isPlaying && !isSeeking) {
            mediaPlayerRef?.let { mp ->
                runCatching {
                    currentMs = mp.currentPosition.coerceAtLeast(0)
                    if (durationMs <= 0 && mp.duration > 0) durationMs = mp.duration
                }
            }
            delay(150L)
        }
    }

    LaunchedEffect(controlsVisible, isPlaying, isPrepared, isSeeking, hideTrigger) {
        if (controlsVisible && isPlaying && isPrepared && !isSeeking) {
            delay(2_500L)
            controlsVisible = false
        }
    }

    DisposableEffect(videoFile) {
        onDispose {
            runCatching { mediaPlayerRef?.stop() }
            runCatching { mediaPlayerRef?.release() }
            mediaPlayerRef = null
            runCatching { surfaceRef?.release() }
            surfaceRef = null
            runCatching { videoFile.delete() }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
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

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .clipToBounds()
                .pointerInput(videoFile) {
                    detectTapGestures(
                        onTap = { controlsVisible = !controlsVisible },
                        onDoubleTap = {
                            if (scale > 1.2f) {
                                scale = 1f
                                offset = Offset.Zero
                            } else {
                                scale = 2.5f
                            }
                        }
                    )
                }
                .pointerInput(videoFile) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        val nextScale = (scale * zoom).coerceIn(1f, 5f)
                        scale = nextScale
                        if (nextScale <= 1.01f) {
                            offset = Offset.Zero
                        } else {
                            val maxX = (size.width * (nextScale - 1f)) / 2f
                            val maxY = (size.height * (nextScale - 1f)) / 2f
                            offset = Offset(
                                x = (offset.x + pan.x).coerceIn(-maxX, maxX),
                                y = (offset.y + pan.y).coerceIn(-maxY, maxY)
                            )
                        }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            // Fit video strictly inside available viewport so portrait videos never push controls off-screen
            val screenRatio = if (maxHeight.value > 0f) maxWidth.value / maxHeight.value else 1f
            val videoW = if (videoAspect > screenRatio) maxWidth else maxHeight * videoAspect
            val videoH = if (videoAspect > screenRatio) maxWidth / videoAspect else maxHeight
            val videoModifier = Modifier
                .width(videoW)
                .height(videoH)
            val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            val controlsBottomOffset = maxOf(bottomInset + 29.dp, 45.dp)

            Box(
                modifier = videoModifier.graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
                contentAlignment = Alignment.Center
            ) {
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                    if (mediaPlayerRef != null) return
                                    val surface = Surface(st)
                                    surfaceRef = surface
                                    runCatching {
                                        val mp = MediaPlayer().apply {
                                            setDataSource(ctx, Uri.fromFile(videoFile))
                                            setSurface(surface)
                                            setOnVideoSizeChangedListener { _, w, h ->
                                                if (w > 0 && h > 0) {
                                                    videoAspect = (w.toFloat() / h.toFloat()).coerceIn(0.35f, 3.0f)
                                                }
                                            }
                                            setOnPreparedListener { prepared ->
                                                if (prepared.videoWidth > 0 && prepared.videoHeight > 0) {
                                                    videoAspect = (prepared.videoWidth.toFloat() / prepared.videoHeight.toFloat())
                                                        .coerceIn(0.35f, 3.0f)
                                                }
                                                val vol = if (isMuted) 0f else 1f
                                                prepared.setVolume(vol, vol)
                                                durationMs = prepared.duration.coerceAtLeast(0)
                                                isPrepared = true
                                                prepared.start()
                                                isPlaying = true
                                            }
                                            setOnCompletionListener {
                                                isPlaying = false
                                                currentMs = durationMs
                                                controlsVisible = true
                                            }
                                            setOnErrorListener { _, _, _ ->
                                                errorMessage = "Unable to play this video format."
                                                isPrepared = false
                                                isPlaying = false
                                                controlsVisible = true
                                                true
                                            }
                                            prepareAsync()
                                        }
                                        mediaPlayerRef = mp
                                    }.onFailure {
                                        errorMessage = "Unable to play this video format."
                                        controlsVisible = true
                                    }
                                }

                                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit

                                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true

                                override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                            }
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }

            if (!isPrepared && errorMessage == null) {
                CircularProgressIndicator(
                    color = Color.White,
                    strokeWidth = 2.5.dp,
                    modifier = Modifier.size(36.dp)
                )
            }

            errorMessage?.let { err ->
                Text(
                    text = err,
                    color = Color.White,
                    fontSize = 14.sp,
                    modifier = Modifier.padding(24.dp)
                )
            }

            if (controlsVisible) {
                // Top bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color.Black.copy(alpha = 0.78f), Color.Transparent)
                            )
                        )
                        .statusBarsPadding()
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Close player",
                            tint = Color.White
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = title.ifBlank { "Video" },
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = {
                            isMuted = !isMuted
                            runCatching {
                                val vol = if (isMuted) 0f else 1f
                                mediaPlayerRef?.setVolume(vol, vol)
                            }
                        }
                    ) {
                        Icon(
                            imageVector = if (isMuted) {
                                Icons.AutoMirrored.Rounded.VolumeOff
                            } else {
                                Icons.AutoMirrored.Rounded.VolumeUp
                            },
                            contentDescription = if (isMuted) "Unmute" else "Mute",
                            tint = Color.White
                        )
                    }
                }

                // Center play/pause button
                if (isPrepared) {
                    Surface(
                        shape = CircleShape,
                        color = Color.Black.copy(alpha = 0.55f),
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(64.dp)
                            .clickable {
                                val mp = mediaPlayerRef ?: return@clickable
                                if (isPlaying) {
                                    runCatching { mp.pause() }
                                    isPlaying = false
                                } else {
                                    if (durationMs > 0 && currentMs >= durationMs - 250) {
                                        runCatching { mp.seekTo(0) }
                                        currentMs = 0
                                    }
                                    runCatching { mp.start() }
                                    isPlaying = true
                                }
                            }
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = if (isPlaying) "Pause" else "Play",
                                tint = Color.White,
                                modifier = Modifier.size(36.dp)
                            )
                        }
                    }
                }

                // Bottom slim progress bar + timers anchored consistently to the phone screen bottom
                Surface(
                    color = Color.Black.copy(alpha = 0.62f),
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = controlsBottomOffset)
                ) {
                    val safeDuration = durationMs.coerceAtLeast(1)
                    val progress = if (durationMs > 0) {
                        (currentMs.toFloat() / safeDuration.toFloat()).coerceIn(0f, 1f)
                    } else {
                        0f
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = formatVideoDuration(currentMs.toLong()),
                            color = Color.White,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium
                        )

                        SlimSeekBar(
                            progress = progress,
                            onSeekChange = { fraction ->
                                if (durationMs > 0) {
                                    isSeeking = true
                                    currentMs = (fraction * durationMs).toInt()
                                }
                            },
                            onSeekFinished = { fraction ->
                                if (durationMs > 0) {
                                    val target = (fraction * durationMs).toInt()
                                    currentMs = target
                                    runCatching { mediaPlayerRef?.seekTo(target) }
                                }
                                isSeeking = false
                                hideTrigger++
                            },
                            modifier = Modifier.weight(1f)
                        )

                        Text(
                            text = formatVideoDuration(durationMs.toLong()),
                            color = Color.White.copy(alpha = 0.9f),
                            fontSize = 11.5.sp
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SlimSeekBar(
    progress: Float,
    onSeekChange: (Float) -> Unit,
    onSeekFinished: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val currentOnSeekChange by rememberUpdatedState(onSeekChange)
    val currentOnSeekFinished by rememberUpdatedState(onSeekFinished)
    var trackWidthPx by remember { mutableIntStateOf(1) }
    var dragFraction by remember { mutableFloatStateOf(progress) }
    val clamped = progress.coerceIn(0f, 1f)

    Canvas(
        modifier = modifier
            .height(28.dp)
            .fillMaxWidth()
            .onSizeChanged { trackWidthPx = it.width.coerceAtLeast(1) }
            .pointerInput(Unit) {
                detectTapGestures { pos ->
                    val frac = (pos.x / trackWidthPx.toFloat()).coerceIn(0f, 1f)
                    currentOnSeekFinished(frac)
                }
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { pos ->
                        dragFraction = (pos.x / trackWidthPx.toFloat()).coerceIn(0f, 1f)
                        currentOnSeekChange(dragFraction)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        dragFraction = (change.position.x / trackWidthPx.toFloat()).coerceIn(0f, 1f)
                        currentOnSeekChange(dragFraction)
                    },
                    onDragEnd = { currentOnSeekFinished(dragFraction) },
                    onDragCancel = { currentOnSeekFinished(dragFraction) }
                )
            }
    ) {
        val trackHeightPx = 3.5.dp.toPx()
        val thumbRadiusPx = 6.dp.toPx()
        val centerY = size.height / 2f
        val startX = thumbRadiusPx
        val usableWidth = (size.width - thumbRadiusPx * 2f).coerceAtLeast(1f)
        val corner = CornerRadius(trackHeightPx / 2f, trackHeightPx / 2f)

        // Inactive track
        drawRoundRect(
            color = Color.White.copy(alpha = 0.45f),
            topLeft = Offset(startX, centerY - trackHeightPx / 2f),
            size = Size(usableWidth, trackHeightPx),
            cornerRadius = corner
        )

        // Active track
        val activeWidth = (usableWidth * clamped).coerceAtLeast(0f)
        if (activeWidth > 0f) {
            drawRoundRect(
                color = Color(0xFF00D49F),
                topLeft = Offset(startX, centerY - trackHeightPx / 2f),
                size = Size(activeWidth, trackHeightPx),
                cornerRadius = corner
            )
        }

        // Crisp thumb centered vertically on the track
        drawCircle(
            color = Color(0xFF00D49F),
            radius = thumbRadiusPx,
            center = Offset(startX + activeWidth, centerY)
        )
    }
}

internal fun formatVideoDuration(durationMs: Long): String {
    val totalSeconds = (durationMs / 1000L).coerceAtLeast(0L)
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        "%d:%02d:%02d".format(Locale.getDefault(), hours, minutes, seconds)
    } else {
        "%d:%02d".format(Locale.getDefault(), minutes, seconds)
    }
}
