package com.vaultchat.app.ui.chat

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import kotlinx.coroutines.launch
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Forward
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import android.content.ClipData
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vaultchat.app.core.media.VoiceNoteRecorder
import com.vaultchat.app.domain.model.Message
import com.vaultchat.app.ui.components.AvatarBadge
import com.vaultchat.app.ui.components.SecurityVerificationSheet
import com.vaultchat.app.ui.components.TypingIndicatorBubble
import com.vaultchat.app.ui.theme.VaultChatThemeTokens
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    viewModel: ChatViewModel,
    targetMessageId: String? = null,
    onTargetMessageConsumed: () -> Unit = {},
    onStartCall: (isVideo: Boolean) -> Unit = {},
    onNavigateBack: () -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val availableChats by viewModel.availableChats.collectAsStateWithLifecycle()
    val timelineItems = remember(state.messages) { groupTimelineItems(state.messages) }
    val colors = VaultChatThemeTokens.colors
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val coroutineScope = rememberCoroutineScope()
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = if (timelineItems.isNotEmpty()) timelineItems.lastIndex + 1 else 0
    )
    var hasScrolledInitially by remember { mutableStateOf(timelineItems.isNotEmpty()) }
    var highlightedMessageId by remember { mutableStateOf<String?>(null) }
    var lastAutoScrolledMessageId by remember {
        mutableStateOf(
            timelineItems.lastOrNull()?.let { ti ->
                when (ti) {
                    is ChatTimelineItem.Single -> ti.message.id
                    is ChatTimelineItem.Album -> ti.messages.last().id
                }
            }
        )
    }
    var hasPendingTarget by remember(targetMessageId) { mutableStateOf(targetMessageId != null) }
    val snackbarHostState = remember { SnackbarHostState() }
    var menuExpanded by remember { mutableStateOf(false) }
    var longPressedMessage by remember { mutableStateOf<Message?>(null) }
    var selectedMessageIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showMultiDeleteDialog by remember { mutableStateOf(false) }
    var showForwardSheet by remember { mutableStateOf(false) }
    var activeAlbumAnchorId by remember { mutableStateOf<String?>(null) }
    var showGroupManage by remember { mutableStateOf(false) }

    val selectedMessages = remember(state.messages, selectedMessageIds) {
        if (selectedMessageIds.isEmpty()) emptyList()
        else state.messages.filter { it.id in selectedMessageIds && !it.isDeleted && !it.isSystemMessage }
    }
    val isSelectionMode = selectedMessages.isNotEmpty()

    LaunchedEffect(selectedMessages.size) {
        if (selectedMessageIds.isNotEmpty() && selectedMessages.isEmpty()) {
            selectedMessageIds = emptySet()
        }
    }

    BackHandler(enabled = isSelectionMode) {
        selectedMessageIds = emptySet()
    }

    fun toggleMessageSelection(msg: Message) {
        if (msg.isDeleted || msg.isSystemMessage || msg.type == com.vaultchat.app.domain.model.MessageType.SYSTEM) return
        selectedMessageIds = if (msg.id in selectedMessageIds) {
            selectedMessageIds - msg.id
        } else {
            selectedMessageIds + msg.id
        }
    }
    var showDisappearingSheet by remember { mutableStateOf(false) }
    var showChatCamera by remember { mutableStateOf(false) }
    var activeVideoPlayback by remember { mutableStateOf<Pair<java.io.File, String>?>(null) }
    var roomRefreshKey by remember { mutableIntStateOf(0) }
    val activeRoom = remember(state.messages.size, roomRefreshKey) { viewModel.getInviteRoom() }

    val voiceRecorderHolder = remember { mutableStateOf<VoiceNoteRecorder?>(null) }
    fun getVoiceRecorder(): VoiceNoteRecorder =
        voiceRecorderHolder.value ?: VoiceNoteRecorder(context).also { voiceRecorderHolder.value = it }
    DisposableEffect(Unit) {
        onDispose { voiceRecorderHolder.value?.stopAndDiscard() }
    }

    var pendingCallIsVideo by remember { mutableStateOf(false) }
    val callPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true
        val camGranted = results[Manifest.permission.CAMERA] == true
        if (!micGranted) {
            coroutineScope.launch {
                snackbarHostState.showSnackbar("Microphone permission is required for calls")
            }
        } else if (pendingCallIsVideo && !camGranted) {
            coroutineScope.launch {
                snackbarHostState.showSnackbar("Camera permission is required for video calls")
            }
        } else {
            onStartCall(pendingCallIsVideo)
        }
    }

    fun requestAndStartCall(isVideo: Boolean) {
        val room = viewModel.getInviteRoom()
        if (room == null) {
            coroutineScope.launch {
                snackbarHostState.showSnackbar("Connect with this user first to start a P2P call")
            }
            return
        }
        if (room.isGroup) {
            coroutineScope.launch {
                snackbarHostState.showSnackbar("Encrypted P2P calls are available in 1-to-1 chats")
            }
            return
        }
        if (room.isTerminated || room.isRemoved || room.isExpired) {
            coroutineScope.launch {
                snackbarHostState.showSnackbar("This room is closed")
            }
            return
        }
        pendingCallIsVideo = isVideo
        val needed = buildList {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (isVideo && ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.CAMERA)
            }
        }
        if (needed.isEmpty()) {
            onStartCall(isVideo)
        } else {
            callPermissionLauncher.launch(needed.toTypedArray())
        }
    }

    val audioPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            if (getVoiceRecorder().startRecording()) {
                viewModel.onStartVoiceRecording()
            } else {
                coroutineScope.launch {
                    snackbarHostState.showSnackbar("Could not start microphone recording")
                }
            }
        } else {
            coroutineScope.launch {
                snackbarHostState.showSnackbar("Microphone permission is required for voice notes")
            }
        }
    }

    // Sample live microphone amplitudes so the voice note waveform matches real audio
    LaunchedEffect(state.isRecordingVoice) {
        while (state.isRecordingVoice) {
            voiceRecorderHolder.value?.sampleAmplitude()
            kotlinx.coroutines.delay(100L)
        }
    }

    val galleryPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            coroutineScope.launch {
                val (bytes, mime) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    encodeMediaItemForSend(context, uri, hd = false)
                } ?: return@launch
                viewModel.onSendImage(bytes, mime, caption = "")
            }
        }
    }

    val videoPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(10)
    ) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach { uri ->
                val mime = context.contentResolver.getType(uri) ?: "video/mp4"
                val name = resolveDisplayName(context, uri) ?: "video_${System.currentTimeMillis()}.mp4"
                viewModel.onSendVideo(
                    inputStreamProvider = { context.contentResolver.openInputStream(uri) },
                    fileName = name,
                    mimeType = mime
                )
            }
        }
    }

    val documentPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach { uri ->
                val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
                val name = resolveDisplayName(context, uri) ?: "file_${System.currentTimeMillis()}"
                viewModel.onSendFile(
                    inputStreamProvider = { context.contentResolver.openInputStream(uri) },
                    fileName = name,
                    mimeType = mime
                )
            }
        }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) showChatCamera = true
    }

    fun startVoiceNoteFlow() {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            if (getVoiceRecorder().startRecording()) {
                viewModel.onStartVoiceRecording()
            } else {
                coroutineScope.launch {
                    snackbarHostState.showSnackbar("Could not start microphone recording")
                }
            }
        } else {
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    fun openCameraFlow() {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            showChatCamera = true
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    val deliveredFilesCount = remember(state.messages) { state.messages.count { it.isFileDelivered } }
    val unreadIncomingCount = remember(state.messages) {
        state.messages.count {
            !it.isOutgoing &&
                !it.isSystemMessage &&
                it.status != com.vaultchat.app.domain.model.MessageStatus.READ
        }
    }
    LaunchedEffect(deliveredFilesCount, unreadIncomingCount) {
        if (deliveredFilesCount > 0 || unreadIncomingCount > 0) {
            viewModel.onMarkReadIfVisible()
        }
    }
    // Auto-clear search jump highlight in its own effect so consuming targetMessageId doesn't cancel the timer
    LaunchedEffect(highlightedMessageId) {
        val active = highlightedMessageId ?: return@LaunchedEffect
        kotlinx.coroutines.delay(1600L)
        if (highlightedMessageId == active) {
            highlightedMessageId = null
        }
    }

    // Jump directly to a matched message/file opened from global Search and flash a highlight
    LaunchedEffect(targetMessageId, timelineItems) {
        val targetId = targetMessageId ?: return@LaunchedEffect
        val targetIdx = timelineItems.indexOfFirst { ti ->
            when (ti) {
                is ChatTimelineItem.Single -> ti.message.id == targetId
                is ChatTimelineItem.Album -> ti.messages.any { it.id == targetId }
            }
        }
        if (targetIdx >= 0) {
            hasScrolledInitially = true
            hasPendingTarget = false
            lastAutoScrolledMessageId = timelineItems.lastOrNull()?.let { ti ->
                when (ti) {
                    is ChatTimelineItem.Single -> ti.message.id
                    is ChatTimelineItem.Album -> ti.messages.last().id
                }
            }
            listState.scrollToItem(index = targetIdx + 1)
            highlightedMessageId = targetId
            onTargetMessageConsumed()
        }
    }

    LaunchedEffect(timelineItems.size, state.chat?.peerUser?.isTyping) {
        if (timelineItems.isNotEmpty()) {
            val currentLastId = timelineItems.lastOrNull()?.let { ti ->
                when (ti) {
                    is ChatTimelineItem.Single -> ti.message.id
                    is ChatTimelineItem.Album -> ti.messages.last().id
                }
            }
            if (hasPendingTarget || targetMessageId != null) {
                // Keep list free to jump to the requested search result once loaded
                lastAutoScrolledMessageId = currentLastId
            } else if (!hasScrolledInitially) {
                listState.scrollToItem(timelineItems.lastIndex + 1)
                hasScrolledInitially = true
                lastAutoScrolledMessageId = currentLastId
            } else if (currentLastId != lastAutoScrolledMessageId || state.chat?.peerUser?.isTyping == true) {
                listState.animateScrollToItem(timelineItems.lastIndex + 1)
                lastAutoScrolledMessageId = currentLastId
            }
            viewModel.onMarkReadIfVisible()
        }
    }

    LaunchedEffect(state.snackbarMessage) {
        val msg = state.snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.onSnackbarDismissed()
    }

    val peer = state.chat?.peerUser

    Scaffold(
        topBar = {
            if (isSelectionMode) {
                val allText = selectedMessages.all { it.type == com.vaultchat.app.domain.model.MessageType.TEXT }
                val selectedAlbum = remember(selectedMessageIds, timelineItems) {
                    if (selectedMessageIds.size <= 1) null
                    else timelineItems.firstOrNull { ti ->
                        ti is ChatTimelineItem.Album && ti.messages.map { it.id }.toSet() == selectedMessageIds
                    } as? ChatTimelineItem.Album
                }
                val replyTarget = when {
                    selectedMessages.size == 1 -> selectedMessages.first()
                    selectedAlbum != null -> selectedAlbum.messages.first()
                    else -> null
                }
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = { selectedMessageIds = emptySet() }) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "Cancel selection",
                                tint = Color.White
                            )
                        }
                    },
                    title = {
                        Text(
                            text = selectedMessages.size.toString(),
                            fontSize = 19.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White
                        )
                    },
                    actions = {
                        if (replyTarget != null) {
                            IconButton(
                                onClick = {
                                    viewModel.onReplyToMessage(replyTarget)
                                    selectedMessageIds = emptySet()
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.Reply,
                                    contentDescription = "Reply",
                                    tint = Color.White
                                )
                            }
                        }
                        if (selectedMessages.size == 1) {
                            val single = selectedMessages.first()
                            IconButton(
                                onClick = {
                                    viewModel.onInspectMessage(single)
                                    selectedMessageIds = emptySet()
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Info,
                                    contentDescription = "Encryption info",
                                    tint = Color.White
                                )
                            }
                        }
                        if (allText) {
                            IconButton(
                                onClick = {
                                    val copied = selectedMessages.joinToString("\n") {
                                        com.vaultchat.app.domain.model.ReplyCodec.stripHeader(it.content)
                                    }
                                    coroutineScope.launch {
                                        clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("VaultChat", copied)))
                                    }
                                    selectedMessageIds = emptySet()
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentCopy,
                                    contentDescription = "Copy selected",
                                    tint = Color.White
                                )
                            }
                        }
                        IconButton(onClick = { showForwardSheet = true }) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.Reply,
                                contentDescription = "Forward selected",
                                tint = Color.White,
                                modifier = Modifier.graphicsLayer { scaleX = -1f }
                            )
                        }
                        IconButton(onClick = { showMultiDeleteDialog = true }) {
                            Icon(
                                imageVector = Icons.Rounded.Delete,
                                contentDescription = "Delete selected",
                                tint = Color.White
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = colors.topBarContainer)
                )
            } else {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                            tint = Color.White
                        )
                    }
                },
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { viewModel.onOpenSecuritySheet() }
                    ) {
                        AvatarBadge(
                            initials = peer?.initials ?: "?",
                            colorHex = peer?.avatarColorHex ?: 0xFF008069,
                            size = 36.dp,
                            isOnline = peer?.isOnline ?: false,
                            showOnlineDot = false
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = peer?.shownName ?: "VaultChat",
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Icon(
                                    imageVector = Icons.Rounded.Lock,
                                    contentDescription = "Verified encryption",
                                    tint = Color(0xFFA7F3D0),
                                    modifier = Modifier.size(13.dp)
                                )
                            }
                            Text(
                                text = when {
                                    peer?.isTyping == true -> "is typing..."
                                    peer?.isOnline == true -> "online"
                                    peer != null -> formatLastSeen(peer.lastSeenAt)
                                    else -> "end-to-end encrypted"
                                },
                                fontSize = 12.sp,
                                maxLines = 1,
                                softWrap = false,
                                color = if (peer?.isTyping == true) {
                                    Color(0xFFA7F3D0)
                                } else {
                                    Color.White.copy(alpha = 0.85f)
                                },
                                modifier = Modifier.basicMarquee(
                                    iterations = Int.MAX_VALUE,
                                    repeatDelayMillis = 2000,
                                    initialDelayMillis = 1200,
                                    velocity = 32.dp
                                )
                            )
                        }
                    }
                },
                actions = {
                    IconButton(
                        onClick = { requestAndStartCall(isVideo = true) },
                        modifier = Modifier.size(40.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Videocam,
                            contentDescription = "Encrypted video call",
                            tint = Color.White
                        )
                    }
                    IconButton(
                        onClick = { requestAndStartCall(isVideo = false) },
                        modifier = Modifier.size(40.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Call,
                            contentDescription = "Encrypted voice call",
                            tint = Color.White
                        )
                    }
                    Box {
                        IconButton(
                            onClick = { menuExpanded = true },
                            modifier = Modifier.size(40.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.MoreVert,
                                contentDescription = "More options",
                                tint = Color.White
                            )
                        }
                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false }
                        ) {
                            viewModel.getInviteLink()?.let { link ->
                                DropdownMenuItem(
                                    text = { Text("Share invite link") },
                                    onClick = {
                                        menuExpanded = false
                                        com.vaultchat.app.ui.home.shareInviteLink(context, link)
                                    }
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("Verify security code") },
                                onClick = {
                                    menuExpanded = false
                                    viewModel.onOpenSecuritySheet()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(if (state.chat?.isMuted == true) "Unmute notifications" else "Mute notifications") },
                                onClick = {
                                    menuExpanded = false
                                    viewModel.onToggleMute()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Sync pending files") },
                                onClick = {
                                    menuExpanded = false
                                    viewModel.onSyncPendingFiles()
                                }
                            )
                            if (activeRoom != null && activeRoom.isGroup && activeRoom.isCreator) {
                                DropdownMenuItem(
                                    text = { Text("Manage group (${activeRoom.members.size}/12)") },
                                    onClick = {
                                        menuExpanded = false
                                        showGroupManage = true
                                    }
                                )
                            }
                            if (activeRoom != null && !activeRoom.isGroup) {
                                DropdownMenuItem(
                                    text = { Text("Disappearing messages") },
                                    onClick = {
                                        menuExpanded = false
                                        showDisappearingSheet = true
                                    }
                                )
                            }
                            if (activeRoom == null || !activeRoom.isGroup) {
                                DropdownMenuItem(
                                    text = { Text("Clear chat") },
                                    onClick = {
                                        menuExpanded = false
                                        viewModel.onClearChat()
                                    }
                                )
                            }
                            if (activeRoom == null || activeRoom.isPermanentContact) {
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = if (viewModel.isPeerBlocked()) "Unblock user" else "Block user",
                                            color = Color(0xFFD93025)
                                        )
                                    },
                                    onClick = {
                                        menuExpanded = false
                                        viewModel.onToggleBlockPeer()
                                    }
                                )
                            }
                            if (activeRoom != null && activeRoom.isCreator && (activeRoom.isGroup || activeRoom.isPrivateInvite)) {
                                DropdownMenuItem(
                                    text = { Text(if (activeRoom.isGroup) "Terminate group room" else "Delete room") },
                                    onClick = {
                                        menuExpanded = false
                                        viewModel.onTerminateRoom(onNavigateBack)
                                    }
                                )
                            }
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = colors.topBarContainer)
            )
            }
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
    ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .background(colors.chatWallpaper)
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(top = 8.dp, bottom = 8.dp)
                ) {
                    item(key = "e2ee_notice") {
                        EncryptionNoticePill(
                            onClick = { viewModel.onOpenSecuritySheet() }
                        )
                    }

                    if (state.hasLoadedMessages && state.messages.isEmpty()) {
                        item(key = "cleared_placeholder") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 48.dp, horizontal = 32.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Surface(
                                    color = colors.receivedBubble.copy(alpha = 0.9f),
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Text(
                                        text = "No messages in this conversation.\nSend a message to start a fresh PFS ratchet session.",
                                        fontSize = 13.sp,
                                        color = colors.textSecondary,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                                    )
                                }
                            }
                        }
                    }

                    itemsIndexed(
                        items = timelineItems,
                        key = { _, item ->
                            when (item) {
                                is ChatTimelineItem.Single -> item.message.id
                                is ChatTimelineItem.Album -> "album_${item.messages.first().id}"
                            }
                        },
                        contentType = { _, item ->
                            when (item) {
                                is ChatTimelineItem.Single -> if (item.message.isDeleted) "deleted" else item.message.type.name
                                is ChatTimelineItem.Album -> "album"
                            }
                        }
                    ) { index, item ->
                        val itemTimestamp = when (item) {
                            is ChatTimelineItem.Single -> item.message.timestamp
                            is ChatTimelineItem.Album -> item.messages.first().timestamp
                        }
                        val prevTimestamp = if (index > 0) {
                            when (val prev = timelineItems[index - 1]) {
                                is ChatTimelineItem.Single -> prev.message.timestamp
                                is ChatTimelineItem.Album -> prev.messages.first().timestamp
                            }
                        } else 0L
                        val showDateHeader = index == 0 || !isSameDay(prevTimestamp, itemTimestamp)
                        if (showDateHeader) {
                            DateSeparatorPill(timestampMs = itemTimestamp)
                        }

                        when (item) {
                            is ChatTimelineItem.Album -> {
                                val albumIds = remember(item.messages) { item.messages.map { it.id }.toSet() }
                                val albumSelected = albumIds.all { it in selectedMessageIds } || highlightedMessageId in albumIds
                                MediaAlbumBubble(
                                    messages = item.messages,
                                    thumbnailProvider = { path -> viewModel.getCachedThumbnail(path) },
                                    thumbnailLoader = { path -> viewModel.loadOrDecodeThumbnail(path) },
                                    videoThumbnailLoader = { path -> viewModel.loadOrExtractVideoThumbnail(context.cacheDir, path) },
                                    isSelected = albumSelected,
                                    isSelectionMode = isSelectionMode,
                                    onAlbumClick = { activeAlbumAnchorId = item.messages.first().id },
                                    onAlbumLongClick = {
                                        selectedMessageIds = if (albumSelected) {
                                            selectedMessageIds - albumIds
                                        } else {
                                            selectedMessageIds + albumIds
                                        }
                                    }
                                )
                            }

                            is ChatTimelineItem.Single -> {
                                val message = item.message
                                MessageBubble(
                                    message = message,
                                    thumbnailProvider = { path -> viewModel.getCachedThumbnail(path) },
                                    thumbnailLoader = { path -> viewModel.loadOrDecodeThumbnail(path) },
                                    singlePhotoProvider = { path -> viewModel.getCachedSinglePhoto(path) },
                                    singlePhotoLoader = { path -> viewModel.loadOrDecodeSinglePhoto(path) },
                                    videoThumbnailLoader = { path -> viewModel.loadOrExtractVideoThumbnail(context.cacheDir, path) },
                                    rawMediaLoader = { path ->
                                        viewModel.awaitTransitionSettled()
                                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                            viewModel.loadDecryptedMedia(path)
                                        }
                                    },
                                    onImageClick = { path -> viewModel.onOpenFullscreenImage(path) },
                                    onOpenMediaClick = { targetMsg ->
                                        val path = targetMsg.mediaPath ?: return@MessageBubble
                                        coroutineScope.launch {
                                            val exported = viewModel.exportDecryptedToTempFile(
                                                cacheDir = context.cacheDir,
                                                mediaFileName = path,
                                                displayName = targetMsg.originalFileName
                                            ) ?: return@launch
                                            if (targetMsg.type == com.vaultchat.app.domain.model.MessageType.VIDEO &&
                                                isSupportedVideoFormat(targetMsg.originalFileName ?: path, targetMsg.mediaMimeType)
                                            ) {
                                                activeVideoPlayback = exported to (targetMsg.originalFileName?.ifBlank { null } ?: "Video")
                                            } else {
                                                runCatching {
                                                    val uri = FileProvider.getUriForFile(
                                                        context,
                                                        "${context.packageName}.fileprovider",
                                                        exported
                                                    )
                                                    val intent = Intent(Intent.ACTION_VIEW).apply {
                                                        setDataAndType(uri, targetMsg.mediaMimeType ?: "*/*")
                                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                    }
                                                    context.startActivity(Intent.createChooser(intent, "Open encrypted file"))
                                                }
                                            }
                                        }
                                    },
                                    onReceiveOrResumeClick = { tid -> viewModel.onReceiveOrResumeFile(tid) },
                                    onRequestResendClick = { tid -> viewModel.onRequestResendFile(tid) },
                                    onResendClick = { targetMsg ->
                                        if (isSelectionMode) toggleMessageSelection(targetMsg)
                                        else viewModel.onResendMessage(targetMsg)
                                    },
                                    onBubbleClick = {
                                        if (isSelectionMode) toggleMessageSelection(message)
                                    },
                                    onBubbleLongClick = { toggleMessageSelection(message) },
                                    isSelected = message.id in selectedMessageIds || message.id == highlightedMessageId,
                                    isSelectionMode = isSelectionMode,
                                    onSwipeReply = { targetMsg -> viewModel.onReplyToMessage(targetMsg) },
                                    onQuoteClick = { quotedId ->
                                        val targetIdx = timelineItems.indexOfFirst { ti ->
                                            when (ti) {
                                                is ChatTimelineItem.Single -> ti.message.id == quotedId
                                                is ChatTimelineItem.Album -> ti.messages.any { it.id == quotedId }
                                            }
                                        }
                                        if (targetIdx >= 0) {
                                            coroutineScope.launch {
                                                listState.animateScrollToItem(targetIdx + 1)
                                            }
                                        }
                                    }
                                )
                            }
                        }
                    }

                    if (peer?.isTyping == true) {
                        item(key = "typing_bubble") {
                            Box(modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) {
                                TypingIndicatorBubble(senderName = peer.displayName)
                            }
                        }
                    }
                }

                val lockReason = when {
                    activeRoom?.isTerminated == true -> "This room was terminated"
                    activeRoom?.isRemoved == true -> "You were removed from this room"
                    activeRoom?.isExpired == true -> "This group room has expired"
                    activeRoom?.canSendMessages == false -> "Only the room creator can send messages"
                    else -> null
                }
                if (lockReason != null) {
                    Surface(
                        color = colors.receivedBubble,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = lockReason,
                            color = colors.textSecondary,
                            fontSize = 13.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(vertical = 14.dp, horizontal = 16.dp)
                        )
                    }
                } else {
                    val activeReplyQuote = remember(state.replyingTo, peer?.shownName, timelineItems) {
                        state.replyingTo?.let { target ->
                            val base = com.vaultchat.app.domain.model.ReplyCodec.buildQuote(target, peer?.shownName.orEmpty())
                            val owningAlbum = timelineItems.firstOrNull { ti ->
                                ti is ChatTimelineItem.Album && ti.messages.any { it.id == target.id }
                            } as? ChatTimelineItem.Album
                            if (owningAlbum != null) {
                                val count = owningAlbum.messages.size
                                val allPhotos = owningAlbum.messages.all { it.type == com.vaultchat.app.domain.model.MessageType.IMAGE }
                                val allVideos = owningAlbum.messages.all { it.type == com.vaultchat.app.domain.model.MessageType.VIDEO }
                                val label = when {
                                    allPhotos -> "$count photos"
                                    allVideos -> "$count videos"
                                    else -> "$count media items"
                                }
                                base.copy(snippet = label)
                            } else {
                                base
                            }
                        }
                    }
                    ChatInputBar(
                    inputText = state.inputText,
                    isRecording = state.isRecordingVoice,
                    recordingElapsedMs = state.recordingElapsedMs,
                    replyQuote = activeReplyQuote,
                    onCancelReply = viewModel::onCancelReply,
                    onInputChange = viewModel::onInputChanged,
                    onSendText = viewModel::onSendText,
                    onAttachClick = { viewModel.onShowAttachmentSheet(true) },
                    onCameraClick = ::openCameraFlow,
                    onStartRecording = ::startVoiceNoteFlow,
                    onCancelRecording = {
                        voiceRecorderHolder.value?.stopAndDiscard()
                        viewModel.onCancelVoiceRecording()
                    },
                    onFinishAndSendRecording = {
                        val recorded = voiceRecorderHolder.value?.stopAndCapture()
                        if (recorded != null) {
                            viewModel.onSendVoiceNote(
                                recorded.audioBytes,
                                recorded.durationMs,
                                recorded.waveformSamples
                            )
                        } else {
                            viewModel.onCancelVoiceRecording()
                            coroutineScope.launch {
                                snackbarHostState.showSnackbar("Recording too short or microphone unavailable")
                            }
                        }
                    }
                )
                }
            }
        }
    }

    if (state.isAttachmentSheetVisible) {
        AttachmentSheet(
            onPickGallery = {
                viewModel.onShowAttachmentSheet(false)
                galleryPickerLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
            },
            onPickVideo = {
                viewModel.onShowAttachmentSheet(false)
                videoPickerLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                )
            },
            onPickDocument = {
                viewModel.onShowAttachmentSheet(false)
                documentPickerLauncher.launch(arrayOf("*/*"))
            },
            onDismiss = { viewModel.onShowAttachmentSheet(false) }
        )
    }

    if (state.isSecuritySheetVisible && state.sessionInfo != null) {
        SecurityVerificationSheet(
            sessionInfo = state.sessionInfo!!,
            onToggleVerified = viewModel::onToggleVerified,
            onDismiss = viewModel::onDismissSecuritySheet
        )
    }

    state.inspectedMessage?.let { msg ->
        MessageCryptoInfoDialog(
            message = msg,
            onDismiss = { viewModel.onInspectMessage(null) }
        )
    }

    if (showMultiDeleteDialog && selectedMessages.isNotEmpty()) {
        val count = selectedMessages.size
        val canDeleteForEveryone = selectedMessages.all { it.isOutgoing && !it.isDeleted }
        Dialog(onDismissRequest = { showMultiDeleteDialog = false }) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = colors.receivedBubble,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
            ) {
                Column(
                    modifier = Modifier.padding(start = 20.dp, end = 12.dp, top = 16.dp, bottom = 8.dp)
                ) {
                    Text(
                        text = if (count == 1) "Delete message?" else "Delete $count messages?",
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = colors.textPrimary,
                        modifier = Modifier.padding(bottom = 10.dp)
                    )
                    if (canDeleteForEveryone) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    val targets = selectedMessages
                                    showMultiDeleteDialog = false
                                    selectedMessageIds = emptySet()
                                    viewModel.onDeleteMessagesForEveryone(targets)
                                }
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                            contentAlignment = Alignment.CenterEnd
                        ) {
                            Text(
                                text = "Delete for everyone",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.accentGreen
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                val targets = selectedMessages
                                showMultiDeleteDialog = false
                                selectedMessageIds = emptySet()
                                viewModel.onDeleteMessagesForMe(targets)
                            }
                            .padding(horizontal = 8.dp, vertical = 10.dp),
                        contentAlignment = Alignment.CenterEnd
                    ) {
                        Text(
                            text = "Delete for me",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.accentGreen
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showMultiDeleteDialog = false }
                            .padding(horizontal = 8.dp, vertical = 10.dp),
                        contentAlignment = Alignment.CenterEnd
                    ) {
                        Text(
                            text = "Cancel",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.accentGreen
                        )
                    }
                }
            }
        }
    }

    if (showForwardSheet && selectedMessages.isNotEmpty()) {
        ModalBottomSheet(onDismissRequest = { showForwardSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp)
            ) {
                Text(
                    text = if (selectedMessages.size == 1) "Forward to..." else "Forward ${selectedMessages.size} items to...",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp)
                )
                Spacer(modifier = Modifier.height(6.dp))
                if (availableChats.isEmpty()) {
                    Text(
                        text = "No contacts or groups available.",
                        fontSize = 13.5.sp,
                        color = colors.textSecondary,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 16.dp)
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        items(availableChats.size, key = { availableChats[it].id }) { idx ->
                            val targetChat = availableChats[idx]
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        val targets = selectedMessages
                                        showForwardSheet = false
                                        selectedMessageIds = emptySet()
                                        viewModel.onForwardMessages(targetChat.id, context.cacheDir, targets)
                                    }
                                    .padding(horizontal = 6.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                AvatarBadge(
                                    initials = targetChat.peerUser.initials,
                                    colorHex = targetChat.peerUser.avatarColorHex,
                                    size = 42.dp,
                                    isOnline = targetChat.peerUser.isOnline,
                                    showOnlineDot = false
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = targetChat.peerUser.shownName,
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = colors.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (targetChat.peerUser.username.isNotBlank()) {
                                        Text(
                                            text = "@${targetChat.peerUser.username}",
                                            fontSize = 12.sp,
                                            color = colors.textSecondary,
                                            maxLines = 1
                                        )
                                    }
                                }
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.Reply,
                                    contentDescription = "Forward",
                                    tint = colors.accentGreen,
                                    modifier = Modifier
                                        .size(20.dp)
                                        .graphicsLayer { scaleX = -1f }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    activeAlbumAnchorId?.let { anchorId ->
        val albumMsgs = remember(timelineItems, anchorId) {
            timelineItems.filterIsInstance<ChatTimelineItem.Album>()
                .firstOrNull { it.messages.any { m -> m.id == anchorId } }
                ?.messages
        }
        if (albumMsgs != null) {
            val albumTitle = if (albumMsgs.first().isOutgoing) "You" else (peer?.shownName ?: "Media")
            MediaAlbumViewerDialog(
                messages = albumMsgs,
                title = albumTitle,
                thumbnailProvider = { path -> viewModel.getCachedThumbnail(path) },
                thumbnailLoader = { path -> viewModel.loadOrDecodeThumbnail(path) },
                videoThumbnailLoader = { path -> viewModel.loadOrExtractVideoThumbnail(context.cacheDir, path) },
                loadFullImageBytes = { path ->
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        viewModel.loadDecryptedMedia(path)
                    }
                },
                exportDecryptedVideo = { cacheDir, path, name ->
                    viewModel.exportDecryptedToTempFile(cacheDir, path, name)
                },
                onReceiveOrResumeClick = { tid -> viewModel.onReceiveOrResumeFile(tid) },
                onRequestResendClick = { tid -> viewModel.onRequestResendFile(tid) },
                onResendMessage = { msg -> viewModel.onResendMessage(msg) },
                onDismiss = { activeAlbumAnchorId = null }
            )
        } else {
            activeAlbumAnchorId = null
        }
    }

    longPressedMessage?.let { targetMsg ->
        MessageActionsSheet(
            message = targetMsg,
            onResend = {
                longPressedMessage = null
                viewModel.onResendMessage(targetMsg)
            },
            onCopy = {
                val copied = com.vaultchat.app.domain.model.ReplyCodec.stripHeader(targetMsg.content)
                coroutineScope.launch {
                    clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("VaultChat", copied)))
                }
                longPressedMessage = null
            },
            onInspect = {
                longPressedMessage = null
                viewModel.onInspectMessage(targetMsg)
            },
            onDeleteForMe = {
                longPressedMessage = null
                viewModel.onDeleteMessageForMe(targetMsg)
            },
            onDeleteForEveryone = {
                longPressedMessage = null
                viewModel.onDeleteMessageForEveryone(targetMsg)
            },
            onDismiss = { longPressedMessage = null }
        )
    }

    state.fullscreenImageBytes?.let { bytes ->
        ZoomableFullscreenPhotoDialog(
            bytes = bytes,
            onDismiss = viewModel::onCloseFullscreenImage
        )
    }

    activeVideoPlayback?.let { (videoFile, videoTitle) ->
        VideoPlayerDialog(
            videoFile = videoFile,
            title = videoTitle,
            onDismiss = { activeVideoPlayback = null }
        )
    }

    if (showChatCamera) {
        ChatCameraDialog(
            onSendImages = { images -> viewModel.onSendImages(images) },
            onDismiss = { showChatCamera = false }
        )
    }

    if (showGroupManage && activeRoom != null && activeRoom.isGroup) {
        GroupManageSheet(
            room = activeRoom,
            onToggleCanSend = { sid, canSend ->
                viewModel.onToggleMemberCanSend(sid, canSend)
                roomRefreshKey++
            },
            onRemoveMember = { sid ->
                viewModel.onRemoveGroupMember(sid)
                roomRefreshKey++
            },
            onTerminateRoom = {
                showGroupManage = false
                viewModel.onTerminateRoom(onNavigateBack)
            },
            onDismiss = { showGroupManage = false }
        )
    }

    if (showDisappearingSheet && activeRoom != null && !activeRoom.isGroup) {
        DisappearingMessagesSheet(
            currentDurationMs = activeRoom.messageExpiryMs,
            onSelect = { ms ->
                showDisappearingSheet = false
                viewModel.onSetPrivateMessageExpiry(ms)
                roomRefreshKey++
            },
            onDismiss = { showDisappearingSheet = false }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MessageActionsSheet(
    message: Message,
    onResend: () -> Unit,
    onCopy: () -> Unit,
    onInspect: () -> Unit,
    onDeleteForMe: () -> Unit,
    onDeleteForEveryone: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = VaultChatThemeTokens.colors
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (message.isOutgoing && message.status == com.vaultchat.app.domain.model.MessageStatus.FAILED && !message.isDeleted) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onResend)
                        .padding(vertical = 12.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        tint = androidx.compose.material3.MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                    Text("Resend", fontSize = 15.sp, color = colors.textPrimary)
                }
            }
            if (!message.isDeleted && message.type == com.vaultchat.app.domain.model.MessageType.TEXT) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onCopy)
                        .padding(vertical = 12.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = null,
                        tint = colors.textPrimary,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                    Text("Copy", fontSize = 15.sp, color = colors.textPrimary)
                }
            }
            if (!message.isDeleted) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onInspect)
                        .padding(vertical = 12.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Info,
                        contentDescription = null,
                        tint = colors.textPrimary,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                    Text("Encryption info", fontSize = 15.sp, color = colors.textPrimary)
                }
            }
            if (message.isOutgoing && !message.isDeleted) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onDeleteForEveryone)
                        .padding(vertical = 12.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteForever,
                        contentDescription = null,
                        tint = Color(0xFFD93025),
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                    Text("Delete for everyone", fontSize = 15.sp, color = Color(0xFFD93025))
                }
            }
            if (!message.isDeleted) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onDeleteForMe)
                        .padding(vertical = 12.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Delete,
                        contentDescription = null,
                        tint = Color(0xFFD93025),
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                    Text("Delete for me", fontSize = 15.sp, color = Color(0xFFD93025))
                }
            }
        }
    }
}

@Composable
private fun ZoomableFullscreenPhotoDialog(
    bytes: ByteArray,
    onDismiss: () -> Unit
) {
    var scale by remember(bytes) { mutableFloatStateOf(1f) }
    var offset by remember(bytes) { mutableStateOf(Offset.Zero) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .pointerInput(bytes) {
                    detectTapGestures(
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
                .pointerInput(bytes) {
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
            val isGif = remember(bytes) { isAnimatedImageBytes(bytes) }
            if (isGif) {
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
            } else {
                val bitmap = remember(bytes) {
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                }
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = "Fullscreen decrypted photo",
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
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(20.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Close",
                    tint = Color.White
                )
            }
        }
    }
}

@Composable
private fun EncryptionNoticePill(onClick: () -> Unit) {
    val colors = VaultChatThemeTokens.colors
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            color = colors.encryptionBannerBg,
            shape = RoundedCornerShape(10.dp),
            shadowElevation = 0.5.dp,
            modifier = Modifier.clickable(onClick = onClick)
        ) {
            val inlineContent = remember(colors.encryptionBannerText) {
                mapOf(
                    "lock" to InlineTextContent(
                        Placeholder(
                            width = 13.sp,
                            height = 13.sp,
                            placeholderVerticalAlign = PlaceholderVerticalAlign.Center
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = null,
                            tint = colors.encryptionBannerText,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                )
            }
            val bannerText = remember {
                buildAnnotatedString {
                    appendInlineContent("lock", "[lock]")
                    append(" Messages are end-to-end encrypted with AES-256-GCM & ECDH/RSA PFS. Tap to verify.")
                }
            }
            Text(
                text = bannerText,
                inlineContent = inlineContent,
                fontSize = 11.5.sp,
                lineHeight = 16.sp,
                color = colors.encryptionBannerText,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
            )
        }
    }
}

@Composable
private fun DateSeparatorPill(timestampMs: Long) {
    val colors = VaultChatThemeTokens.colors
    val label = remember(timestampMs) {
        val now = Calendar.getInstance()
        val target = Calendar.getInstance().apply { timeInMillis = timestampMs }
        when {
            now.get(Calendar.YEAR) == target.get(Calendar.YEAR) &&
                now.get(Calendar.DAY_OF_YEAR) == target.get(Calendar.DAY_OF_YEAR) -> "TODAY"
            now.get(Calendar.YEAR) == target.get(Calendar.YEAR) &&
                now.get(Calendar.DAY_OF_YEAR) - target.get(Calendar.DAY_OF_YEAR) == 1 -> "YESTERDAY"
            else -> SimpleDateFormat("dd MMM yyyy", Locale.getDefault()).format(Date(timestampMs)).uppercase()
        }
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            color = colors.receivedBubble.copy(alpha = 0.92f),
            shape = RoundedCornerShape(8.dp),
            shadowElevation = 0.5.dp
        ) {
            Text(
                text = label,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = colors.textSecondary,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
            )
        }
    }
}

@Composable
private fun ChatDoodleWallpaper(modifier: Modifier = Modifier) {
    val strokeColor = VaultChatThemeTokens.colors.textSecondary.copy(alpha = 0.055f)
    Box(
        modifier = modifier
            .graphicsLayer { }
            .drawWithCache {
                val stepX = 96.dp.toPx()
                val stepY = 96.dp.toPx()
                val circleStroke = Stroke(width = 1.4.dp.toPx())
                val rectStroke = Stroke(width = 1.2.dp.toPx())
                val radius = 12.dp.toPx()
                val rectOffsetX = 28.dp.toPx()
                val rectOffsetY = 16.dp.toPx()
                val rectSize = androidx.compose.ui.geometry.Size(18.dp.toPx(), 14.dp.toPx())
                onDrawBehind {
                    var row = 0
                    var y = 24.dp.toPx()
                    while (y < size.height + stepY) {
                        var x = if (row % 2 == 0) 20.dp.toPx() else 64.dp.toPx()
                        while (x < size.width + stepX) {
                            drawCircle(
                                color = strokeColor,
                                radius = radius,
                                center = Offset(x, y),
                                style = circleStroke
                            )
                            drawRect(
                                color = strokeColor,
                                topLeft = Offset(x + rectOffsetX, y - rectOffsetY),
                                size = rectSize,
                                style = rectStroke
                            )
                            x += stepX
                        }
                        y += stepY
                        row += 1
                    }
                }
            }
    )
}

@Composable
private fun MessageCryptoInfoDialog(
    message: Message,
    onDismiss: () -> Unit
) {
    val colors = VaultChatThemeTokens.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = null,
                    tint = colors.accentGreen,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Encryption Metadata", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Cipher: AES-256-GCM (128-bit auth tag)", fontSize = 13.sp)
                Text("Key Exchange: ${message.keyExchangeMode}", fontSize = 12.sp, color = colors.textSecondary)
                Text("DH Ratchet Step: ${message.dhRatchetStep}", fontSize = 13.sp)
                Text("Chain Message Index: ${message.ratchetIndex}", fontSize = 13.sp)
                Text(
                    text = "Wire IV (96-bit): ${message.ivPreviewHex}",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = "Status: ${message.status.name} • Local DB holds Keystore-sealed ciphertext only.",
                    fontSize = 11.5.sp,
                    color = colors.textSecondary
                )
                if (message.transferId != null) {
                    Text(
                        text = "P2P State: ${message.transferState.name} (delivered=${message.isFileDelivered})",
                        fontSize = 11.5.sp,
                        color = colors.textSecondary
                    )
                    Text(
                        text = "File: ${message.originalFileName ?: "-"} (${formatFileSize(message.fileSizeBytes)})",
                        fontSize = 11.5.sp,
                        color = colors.textSecondary
                    )
                    if (!message.sha256Hex.isNullOrBlank()) {
                        Text(
                            text = "SHA-256: ${message.sha256Hex.take(24)}...",
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = colors.textSecondary
                        )
                    }
                    Text(
                        text = "Chunks: ${message.lastVerifiedChunk}/${message.totalChunks}",
                        fontSize = 11.5.sp,
                        color = colors.textSecondary
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close", color = colors.topBarContainer)
            }
        }
    )
}

private fun isSameDay(a: Long, b: Long): Boolean {
    val c1 = Calendar.getInstance().apply { timeInMillis = a }
    val c2 = Calendar.getInstance().apply { timeInMillis = b }
    return c1.get(Calendar.YEAR) == c2.get(Calendar.YEAR) &&
        c1.get(Calendar.DAY_OF_YEAR) == c2.get(Calendar.DAY_OF_YEAR)
}

private fun formatLastSeen(lastSeenAt: Long): String {
    val now = System.currentTimeMillis()
    val twelveHoursMs = 12L * 3600_000L
    if (lastSeenAt <= 0L || now - lastSeenAt > twelveHoursMs) {
        return "last seen more than 12h ago"
    }
    val diffMs = (now - lastSeenAt).coerceAtLeast(0L)
    if (diffMs < 60_000L) {
        return "last seen just now"
    }
    val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(lastSeenAt))
    val calNow = Calendar.getInstance().apply { timeInMillis = now }
    val calThen = Calendar.getInstance().apply { timeInMillis = lastSeenAt }
    val sameDay = calNow.get(Calendar.YEAR) == calThen.get(Calendar.YEAR) &&
        calNow.get(Calendar.DAY_OF_YEAR) == calThen.get(Calendar.DAY_OF_YEAR)
    return if (sameDay) {
        "last seen today at $timeStr"
    } else {
        "last seen yesterday at $timeStr"
    }
}

private fun resolveDisplayName(context: android.content.Context, uri: Uri): String? {
    return runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()
}

private fun createSampleEncryptedImageBytes(): ByteArray {
    val width = 640
    val height = 400
    val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = AndroidCanvas(bmp)
    canvas.drawColor(0xFF075E54.toInt())
    val accent = Paint().apply {
        color = 0xFF25D366.toInt()
        isAntiAlias = true
    }
    canvas.drawCircle(width / 2f, height / 2f - 20f, 92f, accent)
    val textPaint = Paint().apply {
        color = 0xFFFFFFFF.toInt()
        textSize = 36f
        textAlign = Paint.Align.CENTER
        isAntiAlias = true
    }
    canvas.drawText("AES-256-GCM", width / 2f, height / 2f - 8f, textPaint)
    textPaint.textSize = 24f
    canvas.drawText("Encrypted End-to-End Media", width / 2f, height - 48f, textPaint)
    val out = ByteArrayOutputStream()
    bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
    bmp.recycle()
    return out.toByteArray()
}
