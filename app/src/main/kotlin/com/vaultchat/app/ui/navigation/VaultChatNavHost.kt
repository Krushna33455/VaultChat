package com.vaultchat.app.ui.navigation

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.vaultchat.app.core.call.CallPhase
import com.vaultchat.app.core.call.CallUiState
import com.vaultchat.app.core.notification.VaultChatNotifier
import com.vaultchat.app.di.AppContainer
import com.vaultchat.app.di.VaultChatViewModelFactory
import com.vaultchat.app.ui.call.CallScreen
import com.vaultchat.app.ui.chat.ChatScreen
import com.vaultchat.app.ui.chat.ChatViewModel
import com.vaultchat.app.ui.home.HomeScreen
import com.vaultchat.app.ui.home.HomeViewModel
import com.vaultchat.app.ui.profile.ProfileScreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

object VaultChatRoutes {
    const val HOME = "home"
    const val CHAT = "chat/{chatId}"

    fun chatRoute(chatId: String): String = "chat/$chatId"
}

private const val SLIDE_ENTER_MS = 280
private const val SLIDE_EXIT_MS = 240
private val SmoothSlideEasing = FastOutSlowInEasing

/**
 * Silky WhatsApp-style GPU-composited chat transition:
 * - Pre-loads messages + downsampled thumbnails off the main thread BEFORE mounting ChatScreen.
 * - Composes ChatScreen off-screen at translationX = width and waits 2 frames so Measure/Layout/
 *   GPU upload finish completely before starting the glide.
 * - Freezes Room emissions in ChatViewModel until the glide completes, eliminating the halfway
 *   recomposition stall.
 * - Animates strictly via RenderThread `graphicsLayer { translationX = ... }` with zero clipping
 *   overhead or layout invalidation.
 */
@Composable
fun VaultChatNavHost(
    container: AppContainer,
    initialChatId: String? = null,
    incomingInviteLink: String? = null,
    autoAcceptCallToken: Int = 0,
    onCallLockScreenChanged: (Boolean) -> Unit = {},
    onInviteLinkConsumed: () -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val callManager = container.chatRepository.callManager
    val fallbackCallState = remember { MutableStateFlow(CallUiState()) }
    val callState by (callManager?.uiState ?: fallbackCallState).collectAsStateWithLifecycle()
    var pendingAcceptVideo by remember { mutableStateOf(false) }
    val acceptCallPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true
        if (micGranted) {
            callManager?.acceptIncomingCall()
        } else {
            callManager?.declineIncomingCall()
        }
    }
    val triggerAcceptCall: () -> Unit = {
        pendingAcceptVideo = callState.isVideo
        val needed = buildList {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (pendingAcceptVideo && ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.CAMERA)
            }
        }
        if (needed.isEmpty()) {
            callManager?.acceptIncomingCall()
        } else {
            acceptCallPermissionLauncher.launch(needed.toTypedArray())
        }
    }
    LaunchedEffect(autoAcceptCallToken) {
        if (autoAcceptCallToken > 0 && callState.phase == CallPhase.INCOMING_RINGING) {
            triggerAcceptCall()
        }
    }
    LaunchedEffect(callState.isActiveOrRinging) {
        onCallLockScreenChanged(callState.isActiveOrRinging)
    }
    val slideProgress = remember { Animatable(0f) }
    var activeChatId by remember { mutableStateOf<String?>(null) }
    var activeTargetMessageId by remember { mutableStateOf<String?>(null) }
    var isProfileOpen by remember { mutableStateOf(false) }
    var isTransitioning by remember { mutableStateOf(false) }
    val currentChatVmRef = remember { arrayOfNulls<ChatViewModel>(1) }

    fun openChat(chatId: String, animate: Boolean = true, targetMessageId: String? = null) {
        if (isTransitioning || activeChatId == chatId) return
        isTransitioning = true
        scope.launch {
            container.chatRepository.prepareChatForOpen(chatId)
            slideProgress.snapTo(0f)
            activeTargetMessageId = targetMessageId
            activeChatId = chatId
            if (animate) {
                // Let Compose finish initial compose/measure/layout and let RenderThread upload
                // the ChatScreen GPU layer completely BEFORE animateTo starts its clock.
                withFrameNanos { }
                withFrameNanos { }
                delay(16L)
                slideProgress.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(SLIDE_ENTER_MS, easing = SmoothSlideEasing)
                )
            } else {
                slideProgress.snapTo(1f)
            }
            currentChatVmRef[0]?.onEnterTransitionFinished()
            isTransitioning = false
        }
    }

    fun closeChat() {
        if (isTransitioning || activeChatId == null) return
        isTransitioning = true
        scope.launch {
            slideProgress.animateTo(
                targetValue = 0f,
                animationSpec = tween(SLIDE_EXIT_MS, easing = SmoothSlideEasing)
            )
            currentChatVmRef[0] = null
            activeTargetMessageId = null
            activeChatId = null
            isTransitioning = false
        }
    }

    val onOpenChatStable = remember { { chatId: String -> openChat(chatId, animate = true) } }
    val onOpenChatAtMessageStable = remember {
        { chatId: String, msgId: String -> openChat(chatId, animate = true, targetMessageId = msgId) }
    }
    val onOpenProfileStable = remember { { isProfileOpen = true } }

    LaunchedEffect(activeChatId) {
        VaultChatNotifier.activeChatId = activeChatId
    }
    DisposableEffect(Unit) {
        onDispose { VaultChatNotifier.activeChatId = null }
    }

    LaunchedEffect(initialChatId) {
        if (!initialChatId.isNullOrBlank()) {
            openChat(initialChatId, animate = false)
        }
    }

    BackHandler(enabled = (activeChatId != null || isProfileOpen) && !isTransitioning) {
        if (activeChatId != null) closeChat() else isProfileOpen = false
    }

    val homeViewModel: HomeViewModel = viewModel(
        factory = VaultChatViewModelFactory.forHome(container)
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // HomeScreen stays warm underneath — subtle GPU parallax, zero recomposition
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    translationX = -slideProgress.value * size.width * 0.22f
                }
        ) {
            HomeScreen(
                viewModel = homeViewModel,
                incomingInviteLink = incomingInviteLink,
                onInviteLinkConsumed = onInviteLinkConsumed,
                isForeground = activeChatId == null && !isProfileOpen,
                onOpenProfile = onOpenProfileStable,
                onOpenChat = onOpenChatStable,
                onOpenChatAtMessage = onOpenChatAtMessageStable
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .drawBehind {
                        val alpha = slideProgress.value * 0.2f
                        if (alpha > 0.001f) {
                            drawRect(color = Color.Black.copy(alpha = alpha))
                        }
                    }
            )
        }

        if (isProfileOpen) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
            ) {
                ProfileScreen(
                    chatRepository = container.chatRepository,
                    onNavigateBack = { isProfileOpen = false }
                )
            }
        }

        val chatId = activeChatId
        if (chatId != null) {
            val chatOwner = remember(chatId) {
                object : ViewModelStoreOwner {
                    override val viewModelStore: ViewModelStore = ViewModelStore()
                }
            }
            DisposableEffect(chatOwner) {
                onDispose {
                    currentChatVmRef[0] = null
                    chatOwner.viewModelStore.clear()
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        translationX = (1f - slideProgress.value) * size.width
                    }
                    .background(MaterialTheme.colorScheme.background)
            ) {
                CompositionLocalProvider(LocalViewModelStoreOwner provides chatOwner) {
                    val chatViewModel: ChatViewModel = viewModel(
                        key = "chat_vm_$chatId",
                        factory = VaultChatViewModelFactory.forChat(container, chatId)
                    )
                    SideEffect {
                        currentChatVmRef[0] = chatViewModel
                    }
                    ChatScreen(
                        viewModel = chatViewModel,
                        targetMessageId = activeTargetMessageId,
                        onTargetMessageConsumed = { activeTargetMessageId = null },
                        onStartCall = { isVideo ->
                            val room = chatViewModel.getInviteRoom()
                            if (room != null && !room.isGroup && !room.isTerminated && !room.isRemoved && !room.isExpired) {
                                callManager?.startOutgoingCall(room, isVideo)
                            }
                        },
                        onNavigateBack = { closeChat() }
                    )
                }
            }
        }

        // Full-screen P2P encrypted Voice & Video Call overlay (works over Home, Profile, or any Chat)
        AnimatedVisibility(
            visible = callManager != null && callState.isActiveOrRinging,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180))
        ) {
            if (callManager != null) {
                CallScreen(
                    state = callState,
                    callManager = callManager,
                    onAccept = triggerAcceptCall,
                    onDecline = { callManager.declineIncomingCall() },
                    onEnd = { callManager.endCall() },
                    onToggleMute = { callManager.toggleMute() },
                    onToggleSpeaker = { callManager.toggleSpeaker() },
                    onToggleCamera = { callManager.toggleCamera() },
                    onSwitchCamera = { callManager.switchCamera() }
                )
            }
        }
    }
}
