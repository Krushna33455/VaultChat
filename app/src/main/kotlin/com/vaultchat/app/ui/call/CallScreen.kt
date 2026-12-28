package com.vaultchat.app.ui.call

import android.app.Activity
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallMissed
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.vaultchat.app.core.call.CallPhase
import com.vaultchat.app.core.call.CallUiState
import com.vaultchat.app.core.call.VaultCallManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import kotlin.math.roundToInt

private val EmeraldAccent = Color(0xFF25D366)
private val EndCallRed = Color(0xFFE53935)
private val CallSurfaceDark = Color(0xFF0A1419)
private val GlassBarBg = Color(0xCC16232B)

@Composable
fun CallScreen(
    state: CallUiState,
    callManager: VaultCallManager,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
    onEnd: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit,
    onToggleCamera: () -> Unit,
    onSwitchCamera: () -> Unit
) {
    val context = LocalContext.current
    var showControls by remember { mutableStateOf(true) }
    var showSecurityDialog by remember { mutableStateOf(false) }
    var swapVideoStreams by remember { mutableStateOf(false) }
    var bigRenderer by remember { mutableStateOf<SurfaceViewRenderer?>(null) }
    var smallRenderer by remember { mutableStateOf<SurfaceViewRenderer?>(null) }
    var displayedPeerName by remember { mutableStateOf(state.peerName) }
    if (state.peerName.isNotBlank()) {
        displayedPeerName = state.peerName
    }

    LaunchedEffect(state.isVideo, state.phase) {
        if (!state.isVideo || state.phase == CallPhase.IDLE) {
            swapVideoStreams = false
        }
    }

    // Atomically swap local <-> remote sinks on tap without recreating EGL surfaces
    LaunchedEffect(swapVideoStreams, bigRenderer, smallRenderer, state.phase) {
        if (!state.isVideo) return@LaunchedEffect
        val localTarget = if (swapVideoStreams) bigRenderer else smallRenderer
        val remoteTarget = if (swapVideoStreams) smallRenderer else bigRenderer
        callManager.bindRenderers(local = localTarget, remote = remoteTarget)
    }

    // Block screenshots/screen recording & keep the screen awake during active calls
    DisposableEffect(Unit) {
        val window = generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>()
            .firstOrNull()
            ?.window
        val hadSecureFlag = window != null &&
            (window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
        val hadKeepScreenOnFlag = window != null &&
            (window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
        if (window != null) {
            if (!hadSecureFlag) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            if (!hadKeepScreenOnFlag) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            if (window != null) {
                if (!hadSecureFlag) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                if (!hadKeepScreenOnFlag) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    // Prevent accidental back press from navigating behind or dropping an active call
    BackHandler(enabled = state.isActiveOrRinging) {
        if (showSecurityDialog) {
            showSecurityDialog = false
        } else if (state.phase == CallPhase.INCOMING_RINGING) {
            onDecline()
        }
    }

    // Auto-hide video overlay controls after 4 seconds while connected
    LaunchedEffect(showControls, state.phase, state.isVideo) {
        if (state.isVideo && state.phase == CallPhase.CONNECTED && showControls && !showSecurityDialog) {
            delay(4_000L)
            showControls = false
        }
    }

    val statusText = when (state.phase) {
        CallPhase.OUTGOING_RINGING -> if (state.isPeerRinging) "Ringing…" else "Calling…"
        CallPhase.INCOMING_RINGING -> if (state.isVideo) "Incoming encrypted video call" else "Incoming encrypted voice call"
        CallPhase.CONNECTING -> "Securing P2P tunnel…"
        CallPhase.CONNECTED -> formatCallDuration(state.durationSec)
        CallPhase.RECONNECTING -> "Connection lost • reconnecting…"
        CallPhase.ENDED -> state.endReason.ifBlank { "Call ended" }
        CallPhase.IDLE -> ""
    }

    val initials = remember(displayedPeerName) {
        displayedPeerName.trim()
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }
            .take(2)
            .joinToString("") { it.first().uppercase() }
            .ifBlank { "V" }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(Color(0xFF0D2126), CallSurfaceDark, Color(0xFF070F13))
                )
            )
            .pointerInput(state.isVideo, state.phase) {
                detectTapGestures {
                    if (state.isVideo && state.phase == CallPhase.CONNECTED) {
                        showControls = !showControls
                    }
                }
            }
    ) {
        val density = LocalDensity.current
        val maxWidthPx = with(density) { maxWidth.toPx() }
        val maxHeightPx = with(density) { maxHeight.toPx() }
        val pipWidthDp = 114.dp
        val pipHeightDp = 162.dp
        val pipWidthPx = with(density) { pipWidthDp.toPx() }
        val pipHeightPx = with(density) { pipHeightDp.toPx() }
        val edgePadPx = with(density) { 12.dp.toPx() }
        val topGuardPx = with(density) { 36.dp.toPx() }
        val bottomGuardPx = with(density) { 104.dp.toPx() }

        var hasPipInitialized by remember { mutableStateOf(false) }
        var pipOffsetX by remember { mutableFloatStateOf(0f) }
        var pipOffsetY by remember { mutableFloatStateOf(0f) }
        if (!hasPipInitialized && maxWidthPx > 0f) {
            hasPipInitialized = true
            pipOffsetX = (maxWidthPx - pipWidthPx - edgePadPx).coerceAtLeast(edgePadPx)
            pipOffsetY = with(density) { 104.dp.toPx() }
        }
        val latestMaxPipX by rememberUpdatedState((maxWidthPx - pipWidthPx - edgePadPx).coerceAtLeast(edgePadPx))
        val latestMaxPipY by rememberUpdatedState((maxHeightPx - pipHeightPx - bottomGuardPx).coerceAtLeast(topGuardPx))
        val clampedPipX = pipOffsetX.coerceIn(edgePadPx, latestMaxPipX)
        val clampedPipY = pipOffsetY.coerceIn(topGuardPx, latestMaxPipY)

        val remoteVideoAvailable = state.hasRemoteVideo && !state.isPeerCameraOff
        val localVideoAvailable = state.hasLocalVideo && !state.isCameraOff
        val showRemoteVideoLayer = state.isVideo &&
            state.phase == CallPhase.CONNECTED &&
            (if (swapVideoStreams) localVideoAvailable else remoteVideoAvailable)
        val pipShowsLiveVideo = if (swapVideoStreams) {
            state.phase == CallPhase.CONNECTED && remoteVideoAvailable
        } else {
            localVideoAvailable
        }
        val showPipWindow = state.isVideo &&
            (state.phase == CallPhase.OUTGOING_RINGING ||
                state.phase == CallPhase.CONNECTING ||
                state.phase == CallPhase.CONNECTED ||
                state.phase == CallPhase.RECONNECTING)

        // Full-screen GPU-rendered primary video layer (Remote normally, Local when swapped)
        if (state.isVideo && (state.phase == CallPhase.CONNECTED || state.phase == CallPhase.RECONNECTING)) {
            val eglCtx = remember { callManager.getEglContext() }
            if (eglCtx != null) {
                AndroidView(
                    factory = { ctx ->
                        SurfaceViewRenderer(ctx).apply {
                            init(eglCtx, null)
                            setEnableHardwareScaler(true)
                            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                            bigRenderer = this
                        }
                    },
                    update = { renderer ->
                        renderer.visibility = if (showRemoteVideoLayer) android.view.View.VISIBLE else android.view.View.INVISIBLE
                    },
                    onRelease = { renderer ->
                        if (bigRenderer === renderer) bigRenderer = null
                        callManager.detachRenderer(renderer)
                        runCatching { renderer.release() }
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .alpha(if (showRemoteVideoLayer) 1f else 0f)
                )
            }
        }

        // Ambient avatar + pulsing rings (voice calls, ringing, or when remote camera is off)
        if (!showRemoteVideoLayer) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                val pulse = rememberInfiniteTransition(label = "call_pulse")
                val ringScale by pulse.animateFloat(
                    initialValue = 1f,
                    targetValue = 1.48f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(1600, easing = FastOutSlowInEasing),
                        repeatMode = RepeatMode.Restart
                    ),
                    label = "ring_scale"
                )
                val ringAlpha by pulse.animateFloat(
                    initialValue = 0.38f,
                    targetValue = 0f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(1600, easing = FastOutSlowInEasing),
                        repeatMode = RepeatMode.Restart
                    ),
                    label = "ring_alpha"
                )
                val showPulse = state.phase == CallPhase.OUTGOING_RINGING ||
                    state.phase == CallPhase.INCOMING_RINGING ||
                    state.phase == CallPhase.CONNECTING ||
                    state.phase == CallPhase.RECONNECTING

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(bottom = 80.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        if (showPulse) {
                            Box(
                                modifier = Modifier
                                    .size(132.dp)
                                    .scale(ringScale)
                                    .alpha(ringAlpha)
                                    .clip(CircleShape)
                                    .background(EmeraldAccent)
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(126.dp)
                                .clip(CircleShape)
                                .background(
                                    Brush.linearGradient(
                                        listOf(Color(0xFF1D6B57), Color(0xFF0E3E37))
                                    )
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = initials,
                                fontSize = 44.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                        }
                    }
                    if (state.phase == CallPhase.ENDED || state.phase == CallPhase.RECONNECTING) {
                        val isError = state.phase == CallPhase.ENDED
                        val pillBg = if (isError) EndCallRed.copy(alpha = 0.24f) else Color(0xFFFFB74D).copy(alpha = 0.22f)
                        val pillBorder = if (isError) EndCallRed.copy(alpha = 0.65f) else Color(0xFFFFB74D).copy(alpha = 0.6f)
                        val pillTint = if (isError) Color(0xFFFF8A80) else Color(0xFFFFCC80)
                        val pillIcon = when {
                            state.phase == CallPhase.RECONNECTING -> Icons.Rounded.WifiOff
                            state.endReason.contains("offline", ignoreCase = true) -> Icons.Rounded.WifiOff
                            state.endReason.contains("dropped", ignoreCase = true) -> Icons.Rounded.WifiOff
                            state.endReason.contains("No answer", ignoreCase = true) -> Icons.AutoMirrored.Rounded.CallMissed
                            state.endReason.contains("Missed", ignoreCase = true) -> Icons.AutoMirrored.Rounded.CallMissed
                            else -> Icons.Rounded.CallEnd
                        }
                        Spacer(modifier = Modifier.height(22.dp))
                        Surface(
                            color = pillBg,
                            shape = RoundedCornerShape(24.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, pillBorder)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = pillIcon,
                                    contentDescription = null,
                                    tint = pillTint,
                                    modifier = Modifier.size(19.dp)
                                )
                                Text(
                                    text = statusText,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color.White
                                )
                            }
                        }
                    }
                    val bigCamOff = if (swapVideoStreams) state.isCameraOff else state.isPeerCameraOff
                    if (bigCamOff && state.phase == CallPhase.CONNECTED && state.isVideo) {
                        Spacer(modifier = Modifier.height(14.dp))
                        Surface(
                            color = Color.Black.copy(alpha = 0.45f),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.VideocamOff,
                                    contentDescription = null,
                                    tint = Color.White.copy(alpha = 0.85f),
                                    modifier = Modifier.size(15.dp)
                                )
                                Text(
                                    text = "Camera off",
                                    color = Color.White.copy(alpha = 0.85f),
                                    fontSize = 12.5.sp
                                )
                            }
                        }
                    }
                }
            }
        }

        // Subtle top gradient for legibility over bright video
        AnimatedVisibility(
            visible = !showRemoteVideoLayer || showControls,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180)),
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Black.copy(alpha = 0.65f), Color.Transparent)
                        )
                    )
                    .statusBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Tappable E2EE DTLS-SRTP verification chip
                Surface(
                    color = Color.Black.copy(alpha = 0.42f),
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.clickable(enabled = state.isSecurityVerified) {
                        showSecurityDialog = true
                    }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            imageVector = if (state.isSecurityVerified) Icons.Rounded.Shield else Icons.Rounded.Lock,
                            contentDescription = "End-to-end encrypted",
                            tint = EmeraldAccent,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = "End-to-end encrypted",
                            fontSize = 11.5.sp,
                            color = Color.White.copy(alpha = 0.92f)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))
                Text(
                    text = displayedPeerName.ifBlank { "Call" },
                    fontSize = 24.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val statusTint = when (state.phase) {
                        CallPhase.ENDED -> Color(0xFFFF8A80)
                        CallPhase.RECONNECTING -> Color(0xFFFFCC80)
                        CallPhase.OUTGOING_RINGING,
                        CallPhase.CONNECTING -> EmeraldAccent
                        else -> Color.White.copy(alpha = 0.86f)
                    }
                    if (state.phase == CallPhase.CONNECTED ||
                        state.phase == CallPhase.OUTGOING_RINGING ||
                        state.phase == CallPhase.INCOMING_RINGING ||
                        state.phase == CallPhase.CONNECTING
                    ) {
                        Text(
                            text = statusText,
                            fontSize = if (state.phase == CallPhase.CONNECTED) 14.5.sp else 16.sp,
                            fontWeight = if (state.phase == CallPhase.CONNECTED) FontWeight.Normal else FontWeight.SemiBold,
                            color = statusTint
                        )
                    }
                    if (state.isPeerMuted && state.phase == CallPhase.CONNECTED) {
                        Icon(
                            imageVector = Icons.Rounded.MicOff,
                            contentDescription = "Peer muted",
                            tint = Color(0xFFFFB74D),
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
            }
        }

        // Freely draggable rectangular floating PiP preview — thin edge border, tap to swap caller & receiver video views
        if (showPipWindow) {
            val eglCtx = remember { callManager.getEglContext() }
            val canSwapVideos by rememberUpdatedState(
                state.phase == CallPhase.CONNECTED && remoteVideoAvailable && localVideoAvailable
            )
            if (eglCtx != null) {
                Box(
                    modifier = Modifier
                        .offset { IntOffset(clampedPipX.roundToInt(), clampedPipY.roundToInt()) }
                        .size(width = pipWidthDp, height = pipHeightDp)
                        .background(Color(0xFF142128))
                        .border(width = 1.dp, color = Color.White.copy(alpha = 0.72f))
                        .padding(1.dp)
                        .pointerInput(Unit) {
                            detectTapGestures {
                                if (canSwapVideos) {
                                    swapVideoStreams = !swapVideoStreams
                                }
                            }
                        }
                        .pointerInput(Unit) {
                            detectDragGestures(
                                onDragStart = {
                                    // Sync live base offset with currently clamped position before dragging
                                    pipOffsetX = pipOffsetX.coerceIn(edgePadPx, latestMaxPipX)
                                    pipOffsetY = pipOffsetY.coerceIn(topGuardPx, latestMaxPipY)
                                },
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    pipOffsetX = (pipOffsetX + dragAmount.x).coerceIn(edgePadPx, latestMaxPipX)
                                    pipOffsetY = (pipOffsetY + dragAmount.y).coerceIn(topGuardPx, latestMaxPipY)
                                }
                            )
                        },
                    contentAlignment = Alignment.Center
                ) {
                    AndroidView(
                        factory = { ctx ->
                            SurfaceViewRenderer(ctx).apply {
                                init(eglCtx, null)
                                setZOrderMediaOverlay(true)
                                setEnableHardwareScaler(true)
                                setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                                smallRenderer = this
                            }
                        },
                        update = { renderer ->
                            renderer.visibility = if (pipShowsLiveVideo) android.view.View.VISIBLE else android.view.View.INVISIBLE
                        },
                        onRelease = { renderer ->
                            if (smallRenderer === renderer) smallRenderer = null
                            callManager.detachRenderer(renderer)
                            runCatching { renderer.release() }
                        },
                        modifier = Modifier
                            .fillMaxSize()
                            .alpha(if (pipShowsLiveVideo) 1f else 0f)
                    )
                    if (!pipShowsLiveVideo) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.VideocamOff,
                                contentDescription = "Camera off",
                                tint = Color.White.copy(alpha = 0.78f),
                                modifier = Modifier.size(28.dp)
                            )
                            Text(
                                text = "Camera off",
                                fontSize = 11.sp,
                                color = Color.White.copy(alpha = 0.7f)
                            )
                        }
                    }
                }
            }
        }

        // Bottom controls bar
        AnimatedVisibility(
            visible = !showRemoteVideoLayer || showControls || state.phase == CallPhase.INCOMING_RINGING,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180)),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.72f))
                        )
                    )
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 28.dp),
                contentAlignment = Alignment.Center
            ) {
                if (state.phase == CallPhase.INCOMING_RINGING) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.Bottom
                    ) {
                        SwipeableIncomingCallButton(
                            icon = Icons.Rounded.CallEnd,
                            label = "Swipe up to decline",
                            hintIconTint = EndCallRed,
                            containerColor = EndCallRed,
                            iconTint = Color.White,
                            animateHint = true,
                            onTrigger = onDecline
                        )
                        SwipeableIncomingCallButton(
                            icon = if (state.isVideo) Icons.Rounded.Videocam else Icons.Rounded.Call,
                            label = "Swipe up to answer",
                            hintIconTint = EmeraldAccent,
                            containerColor = EmeraldAccent,
                            iconTint = Color(0xFF07140D),
                            animateHint = true,
                            onTrigger = onAccept
                        )
                    }
                } else {
                    Surface(
                        color = GlassBarBg,
                        shape = RoundedCornerShape(38.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        val btnSize = if (state.isVideo) 48.dp else 54.dp
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CallRoundButton(
                                icon = if (state.isSpeakerOn) Icons.AutoMirrored.Rounded.VolumeUp else Icons.AutoMirrored.Rounded.VolumeOff,
                                contentDescription = "Toggle speaker",
                                containerColor = if (state.isSpeakerOn) Color.White else Color.White.copy(alpha = 0.14f),
                                iconTint = if (state.isSpeakerOn) Color(0xFF0B141A) else Color.White,
                                size = btnSize,
                                onClick = onToggleSpeaker
                            )
                            if (state.isVideo) {
                                CallRoundButton(
                                    icon = if (state.isCameraOff) Icons.Rounded.VideocamOff else Icons.Rounded.Videocam,
                                    contentDescription = "Toggle camera",
                                    containerColor = if (!state.isCameraOff) Color.White else Color.White.copy(alpha = 0.14f),
                                    iconTint = if (!state.isCameraOff) Color(0xFF0B141A) else Color.White,
                                    size = btnSize,
                                    onClick = onToggleCamera
                                )
                                CallRoundButton(
                                    icon = Icons.Rounded.Cameraswitch,
                                    contentDescription = "Switch camera",
                                    containerColor = Color.White.copy(alpha = 0.14f),
                                    iconTint = Color.White,
                                    size = btnSize,
                                    onClick = onSwitchCamera
                                )
                            }
                            CallRoundButton(
                                icon = if (state.isMuted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                                contentDescription = "Toggle mute",
                                containerColor = if (state.isMuted) Color.White else Color.White.copy(alpha = 0.14f),
                                iconTint = if (state.isMuted) Color(0xFF0B141A) else Color.White,
                                size = btnSize,
                                onClick = onToggleMute
                            )
                            CallRoundButton(
                                icon = Icons.Rounded.CallEnd,
                                contentDescription = "End call",
                                containerColor = EndCallRed,
                                iconTint = Color.White,
                                size = btnSize,
                                onClick = onEnd
                            )
                        }
                    }
                }
            }
        }
    }

    if (showSecurityDialog) {
        Dialog(
            onDismissRequest = { showSecurityDialog = false },
            properties = DialogProperties(usePlatformDefaultWidth = true)
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = Color(0xFF162229),
                tonalElevation = 6.dp
            ) {
                Column(
                    modifier = Modifier.padding(22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Shield,
                        contentDescription = null,
                        tint = EmeraldAccent,
                        modifier = Modifier.size(34.dp)
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "End-to-end encrypted call",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Audio and video travel directly between your devices using DTLS-SRTP encryption. No call media is uploaded or stored on any server.",
                        fontSize = 13.sp,
                        color = Color.White.copy(alpha = 0.78f),
                        textAlign = TextAlign.Center
                    )
                    if (state.sasCode.isNotBlank()) {
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = "Security code",
                            fontSize = 11.5.sp,
                            color = Color.White.copy(alpha = 0.6f)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Surface(
                            color = Color.Black.copy(alpha = 0.35f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(
                                text = state.sasCode.chunked(3).joinToString("  "),
                                fontSize = 20.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                color = EmeraldAccent,
                                modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "If this code matches on ${displayedPeerName.ifBlank { "the other device" }}'s screen, your call is protected against interception.",
                            fontSize = 12.sp,
                            color = Color.White.copy(alpha = 0.68f),
                            textAlign = TextAlign.Center
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    TextButton(onClick = { showSecurityDialog = false }) {
                        Text("Close", color = EmeraldAccent, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun SwipeableIncomingCallButton(
    icon: ImageVector,
    label: String,
    hintIconTint: Color,
    containerColor: Color,
    iconTint: Color,
    animateHint: Boolean,
    onTrigger: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val thresholdPx = remember(density) { with(density) { 68.dp.toPx() } }
    val maxDragPx = remember(density) { with(density) { 96.dp.toPx() } }
    val dragOffsetY = remember { Animatable(0f) }
    var triggered by remember { mutableStateOf(false) }

    val anim = rememberInfiniteTransition(label = "swipe_hint_$label")
    val bouncePx by anim.animateFloat(
        initialValue = 0f,
        targetValue = if (animateHint) with(density) { -12.dp.toPx() } else 0f,
        animationSpec = infiniteRepeatable(
            animation = tween(850, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "btn_bounce"
    )
    val chevronPhase by anim.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "chevron_phase"
    )

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.width(140.dp)
    ) {
        if (animateHint) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .padding(bottom = 10.dp)
                    .graphicsLayer { alpha = (1f + dragOffsetY.value / thresholdPx).coerceIn(0f, 1f) }
            ) {
                repeat(3) { idx ->
                    val wave = (chevronPhase + (2 - idx) * 0.25f) % 1f
                    val alpha = if (wave < 0.5f) wave * 2f else (1f - wave) * 2f
                    Icon(
                        imageVector = Icons.Rounded.KeyboardArrowUp,
                        contentDescription = null,
                        tint = hintIconTint.copy(alpha = (0.2f + 0.75f * alpha).coerceIn(0f, 1f)),
                        modifier = Modifier
                            .size(20.dp)
                            .offset(y = (idx * -5).dp)
                    )
                }
            }
        } else {
            Spacer(modifier = Modifier.height(70.dp))
        }

        Box(
            modifier = Modifier
                .graphicsLayer {
                    translationY = dragOffsetY.value + if (dragOffsetY.value == 0f) bouncePx else 0f
                }
                .size(66.dp)
                .clip(CircleShape)
                .background(containerColor)
                .pointerInput(thresholdPx) {
                    detectVerticalDragGestures(
                        onDragStart = { triggered = false },
                        onVerticalDrag = { change, dragAmount ->
                            change.consume()
                            val next = (dragOffsetY.value + dragAmount).coerceIn(-maxDragPx, 0f)
                            if (!triggered && next <= -thresholdPx) {
                                triggered = true
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            }
                            scope.launch { dragOffsetY.snapTo(next) }
                        },
                        onDragEnd = {
                            val accepted = dragOffsetY.value <= -thresholdPx
                            if (accepted) {
                                onTrigger()
                            } else {
                                scope.launch {
                                    dragOffsetY.animateTo(
                                        0f,
                                        spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMediumLow)
                                    )
                                }
                            }
                        },
                        onDragCancel = {
                            scope.launch {
                                dragOffsetY.animateTo(
                                    0f,
                                    spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMediumLow)
                                )
                            }
                        }
                    )
                }
                .clickable(onClick = onTrigger),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = iconTint,
                modifier = Modifier.size(30.dp)
            )
        }
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = label,
            color = Color.White.copy(alpha = 0.85f),
            fontSize = 12.5.sp,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun CallRoundButton(
    icon: ImageVector,
    contentDescription: String,
    containerColor: Color,
    iconTint: Color,
    size: androidx.compose.ui.unit.Dp = 54.dp,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(containerColor)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = iconTint,
            modifier = Modifier.size(if (size >= 60.dp) 30.dp else 25.dp)
        )
    }
}

private fun formatCallDuration(totalSeconds: Long): String {
    val hrs = totalSeconds / 3600L
    val mins = (totalSeconds % 3600L) / 60L
    val secs = totalSeconds % 60L
    return if (hrs > 0L) "%d:%02d:%02d".format(hrs, mins, secs) else "%02d:%02d".format(mins, secs)
}
