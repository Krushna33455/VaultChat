package com.vaultchat.app.ui.home

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.rounded.AddLink
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vaultchat.app.domain.model.Chat
import com.vaultchat.app.domain.model.MessageType
import com.vaultchat.app.domain.model.User
import com.vaultchat.app.domain.repository.EncryptionRepository
import com.vaultchat.app.ui.components.AvatarBadge
import com.vaultchat.app.ui.components.ReceiptTicks
import com.vaultchat.app.ui.theme.VaultChatThemeTokens
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    viewModel: HomeViewModel,
    incomingInviteLink: String? = null,
    onInviteLinkConsumed: () -> Unit = {},
    isForeground: Boolean = true,
    onOpenProfile: () -> Unit = {},
    onOpenChat: (String) -> Unit,
    onOpenChatAtMessage: (String, String) -> Unit = { chatId, _ -> onOpenChat(chatId) }
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = VaultChatThemeTokens.colors
    val snackbarHostState = remember { SnackbarHostState() }
    var overflowExpanded by remember { mutableStateOf(false) }
    var showRoomSheet by remember { mutableStateOf(false) }
    var showAddContactQr by remember { mutableStateOf(false) }
    var pendingContactLink by remember { mutableStateOf("") }
    var contactQrError by remember { mutableStateOf<String?>(null) }
    var renameTarget by remember { mutableStateOf<Chat?>(null) }
    val ownerProfile = remember(isForeground) { viewModel.getOwnerProfile() }

    // Return to the All chats home state before allowing Back to exit the app
    val hasNonHomeState = overflowExpanded ||
        showRoomSheet ||
        showAddContactQr ||
        renameTarget != null ||
        state.contextMenuChat != null ||
        state.isContactPickerVisible ||
        state.isCreateInviteVisible ||
        state.isJoinInviteVisible ||
        state.isSearchActive ||
        state.selectedFilter != ChatFilter.ALL
    BackHandler(enabled = isForeground && hasNonHomeState) {
        when {
            overflowExpanded -> overflowExpanded = false
            showRoomSheet -> showRoomSheet = false
            showAddContactQr -> { showAddContactQr = false; contactQrError = null }
            renameTarget != null -> renameTarget = null
            state.contextMenuChat != null -> viewModel.onDismissContextMenu()
            state.isContactPickerVisible -> viewModel.onShowContactPicker(false)
            state.isCreateInviteVisible -> viewModel.onDismissCreateInvite()
            state.isJoinInviteVisible -> viewModel.onDismissJoinInvite()
            state.isSearchActive -> viewModel.onSearchToggle(false)
            state.selectedFilter != ChatFilter.ALL -> viewModel.onFilterSelected(ChatFilter.ALL)
        }
    }

    LaunchedEffect(incomingInviteLink) {
        if (!incomingInviteLink.isNullOrBlank()) {
            when {
                incomingInviteLink.startsWith("vaultchat://scan") -> {
                    pendingContactLink = ""
                    contactQrError = null
                    showAddContactQr = true
                }
                incomingInviteLink.startsWith("vaultchat://contact#") -> {
                    pendingContactLink = incomingInviteLink
                    contactQrError = null
                    showAddContactQr = true
                }
                else -> viewModel.onOpenJoinInvite(incomingInviteLink)
            }
            onInviteLinkConsumed()
        }
    }

    LaunchedEffect(state.snackbarMessage) {
        val message = state.snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        viewModel.onSnackbarDismissed()
    }

    Scaffold(
        topBar = {
            if (state.isSearchActive) {
                SearchTopBar(
                    query = state.searchQuery,
                    onQueryChange = viewModel::onSearchQueryChange,
                    onClose = { viewModel.onSearchToggle(false) }
                )
            } else {
                TopAppBar(
                    title = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.clickable(onClick = onOpenProfile)
                        ) {
                            AvatarBadge(
                                initials = ownerProfile?.initials ?: "VC",
                                colorHex = 0xFF00A884,
                                size = 34.dp,
                                showOnlineDot = false
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = ownerProfile?.fullName?.ifBlank { "VaultChat" } ?: "VaultChat",
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 18.sp,
                                        color = Color.White,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Spacer(modifier = Modifier.width(5.dp))
                                    Icon(
                                        imageVector = Icons.Rounded.Lock,
                                        contentDescription = "End-to-end encrypted",
                                        tint = colors.accentGreen,
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                                Text(
                                    text = if (!ownerProfile?.username.isNullOrBlank()) {
                                        "@${ownerProfile?.username}"
                                    } else {
                                        "#${ownerProfile?.hashId.orEmpty().ifBlank { "Profile & QR" }}"
                                    },
                                    fontSize = 11.sp,
                                    color = Color.White.copy(alpha = 0.8f),
                                    maxLines = 1
                                )
                            }
                        }
                    },
                    actions = {
                        IconButton(
                            onClick = {
                                pendingContactLink = ""
                                contactQrError = null
                                showAddContactQr = true
                            }
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.CameraAlt,
                                contentDescription = "Scan contact QR",
                                tint = Color.White
                            )
                        }
                        IconButton(onClick = { viewModel.onSearchToggle(true) }) {
                            Icon(
                                imageVector = Icons.Outlined.Search,
                                contentDescription = "Search chats",
                                tint = Color.White
                            )
                        }
                        Box {
                            IconButton(onClick = { overflowExpanded = true }) {
                                Icon(
                                    imageVector = Icons.Rounded.MoreVert,
                                    contentDescription = "More options",
                                    tint = Color.White
                                )
                            }
                            DropdownMenu(
                                expanded = overflowExpanded,
                                onDismissRequest = { overflowExpanded = false }
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Add contact (Scan QR)") },
                                    onClick = {
                                        overflowExpanded = false
                                        pendingContactLink = ""
                                        contactQrError = null
                                        showAddContactQr = true
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("My Profile & QR Code") },
                                    onClick = {
                                        overflowExpanded = false
                                        onOpenProfile()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("New encrypted chat") },
                                    onClick = {
                                        overflowExpanded = false
                                        viewModel.onShowContactPicker(true)
                                    }
                                )
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = colors.topBarContainer)
                )
            }
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { showRoomSheet = true },
                containerColor = colors.accentGreen,
                contentColor = Color.White,
                shape = RoundedCornerShape(16.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.AddLink,
                    contentDescription = "Create or join room"
                )
            }
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            // WhatsApp-style filter chip bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ChatFilterChip(
                    label = "All",
                    selected = state.selectedFilter == ChatFilter.ALL,
                    onClick = { viewModel.onFilterSelected(ChatFilter.ALL) }
                )
                ChatFilterChip(
                    label = "Unread",
                    selected = state.selectedFilter == ChatFilter.UNREAD,
                    onClick = { viewModel.onFilterSelected(ChatFilter.UNREAD) }
                )
                ChatFilterChip(
                    label = if (state.archivedCount > 0) "Archived (${state.archivedCount})" else "Archived",
                    selected = state.selectedFilter == ChatFilter.ARCHIVED,
                    onClick = { viewModel.onFilterSelected(ChatFilter.ARCHIVED) }
                )
            }

            if (state.isLoading) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = colors.topBarContainer)
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "Initializing ECDH P-256 & RSA-3072 keys...",
                            fontSize = 13.sp,
                            color = colors.textSecondary
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 88.dp)
                ) {
                    if (state.selectedFilter == ChatFilter.ALL && state.archivedCount > 0 && state.searchQuery.isBlank()) {
                        item(key = "archived_banner") {
                            ArchivedBannerRow(
                                count = state.archivedCount,
                                onClick = { viewModel.onFilterSelected(ChatFilter.ARCHIVED) }
                            )
                        }
                    }

                    if (state.searchQuery.isNotBlank()) {
                        val hasAny = state.matchedContacts.isNotEmpty() ||
                            state.chats.isNotEmpty() ||
                            state.matchedMessages.isNotEmpty() ||
                            state.matchedFiles.isNotEmpty()
                        if (!hasAny) {
                            item(key = "search_empty") {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 64.dp, horizontal = 32.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "No results found for \"${state.searchQuery}\"",
                                        color = colors.textSecondary,
                                        fontSize = 14.sp
                                    )
                                }
                            }
                        } else {
                            if (state.matchedContacts.isNotEmpty()) {
                                item(key = "hdr_contacts") {
                                    SearchSectionHeader("Contacts")
                                }
                                items(state.matchedContacts, key = { "c_${it.id}" }) { user ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                viewModel.onStartChatWithUser(user.id) { cid ->
                                                    onOpenChat(cid)
                                                }
                                            }
                                            .padding(horizontal = 16.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        AvatarBadge(
                                            initials = user.initials,
                                            colorHex = user.avatarColorHex,
                                            size = 42.dp,
                                            isOnline = user.isOnline,
                                            showOnlineDot = false
                                        )
                                        Spacer(modifier = Modifier.width(12.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = user.shownName,
                                                fontWeight = FontWeight.SemiBold,
                                                fontSize = 15.sp,
                                                color = colors.textPrimary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            if (user.username.isNotBlank()) {
                                                Text(
                                                    text = "@${user.username}",
                                                    fontSize = 12.5.sp,
                                                    color = colors.textSecondary,
                                                    maxLines = 1
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            if (state.chats.isNotEmpty()) {
                                item(key = "hdr_chats") {
                                    SearchSectionHeader("Chats")
                                }
                                items(state.chats, key = { "ch_${it.id}" }) { chat ->
                                    ChatListRow(
                                        chat = chat,
                                        isSelected = state.contextMenuChat?.id == chat.id,
                                        onClick = { onOpenChat(chat.id) },
                                        onLongClick = { viewModel.onChatLongPress(chat) }
                                    )
                                }
                            }
                            if (state.matchedMessages.isNotEmpty()) {
                                item(key = "hdr_messages") {
                                    SearchSectionHeader("Messages")
                                }
                                items(state.matchedMessages, key = { "m_${it.message.id}" }) { hit ->
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { onOpenChatAtMessage(hit.message.chatId, hit.message.id) }
                                            .padding(horizontal = 16.dp, vertical = 10.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Text(
                                                text = hit.chatName,
                                                fontWeight = FontWeight.SemiBold,
                                                fontSize = 14.5.sp,
                                                color = colors.textPrimary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            Text(
                                                text = formatChatTimestamp(hit.message.timestamp),
                                                fontSize = 11.5.sp,
                                                color = colors.textSecondary
                                            )
                                        }
                                        Text(
                                            text = hit.message.content,
                                            fontSize = 13.sp,
                                            color = colors.textSecondary,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                            if (state.matchedFiles.isNotEmpty()) {
                                item(key = "hdr_files") {
                                    SearchSectionHeader("Files & Media")
                                }
                                items(state.matchedFiles, key = { "f_${it.message.id}" }) { hit ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { onOpenChatAtMessage(hit.message.chatId, hit.message.id) }
                                            .padding(horizontal = 16.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = when (hit.message.type) {
                                                MessageType.IMAGE -> Icons.Outlined.PhotoCamera
                                                MessageType.VIDEO -> Icons.Outlined.Videocam
                                                MessageType.VOICE_NOTE -> Icons.Outlined.Mic
                                                else -> Icons.Outlined.AttachFile
                                            },
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Spacer(modifier = Modifier.width(12.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = hit.message.originalFileName?.ifBlank { null }
                                                    ?: hit.message.content.ifBlank { hit.message.type.name.lowercase() },
                                                fontWeight = FontWeight.Medium,
                                                fontSize = 14.sp,
                                                color = colors.textPrimary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = hit.chatName,
                                                fontSize = 12.sp,
                                                color = colors.textSecondary
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } else if (state.chats.isEmpty()) {
                        item(key = "empty_state") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 64.dp, horizontal = 32.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = when (state.selectedFilter) {
                                        ChatFilter.ARCHIVED -> "No archived conversations."
                                        ChatFilter.UNREAD -> "You're all caught up — no unread chats."
                                        ChatFilter.ALL -> "No conversations match your search."
                                    },
                                    color = colors.textSecondary,
                                    fontSize = 14.sp
                                )
                            }
                        }
                    } else {
                        items(state.chats, key = { it.id }) { chat ->
                            ChatListRow(
                                chat = chat,
                                isSelected = state.contextMenuChat?.id == chat.id,
                                onClick = { onOpenChat(chat.id) },
                                onLongClick = { viewModel.onChatLongPress(chat) }
                            )
                        }
                    }

                    item(key = "e2ee_footer") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 20.dp, horizontal = 16.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Lock,
                                contentDescription = null,
                                tint = colors.textSecondary,
                                modifier = Modifier.size(13.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Your personal messages are end-to-end encrypted",
                                fontSize = 12.sp,
                                color = colors.textSecondary
                            )
                        }
                    }
                }
            }
        }
    }

    state.contextMenuChat?.let { targetChat ->
        val room = viewModel.getInviteRoom(targetChat.id)
        val canDelete = room == null || room.isPermanentContact || room.isCreator
        val deleteLabel = when {
            room?.isGroup == true -> "Terminate Group"
            room?.isPrivateInvite == true -> "Delete Room"
            else -> "Delete Chat"
        }
        ChatContextMenuSheet(
            chat = targetChat,
            canDeleteChat = canDelete,
            deleteLabel = deleteLabel,
            isBlocked = viewModel.isUserBlocked(targetChat.peerUser.id),
            onArchive = { viewModel.onToggleArchive(targetChat) },
            onMute = { viewModel.onToggleMute(targetChat) },
            onEditContactName = {
                viewModel.onDismissContextMenu()
                renameTarget = targetChat
            },
            onToggleBlock = if (room == null || room.isPermanentContact) {
                { viewModel.onToggleBlockUser(targetChat) }
            } else null,
            onDeleteChat = { viewModel.onDeleteChat(targetChat) },
            onDismiss = viewModel::onDismissContextMenu
        )
    }

    renameTarget?.let { target ->
        var alias by remember(target.id) { mutableStateOf(target.peerUser.customName.ifBlank { target.peerUser.displayName }) }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Edit contact name") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (target.peerUser.hashId.isNotBlank()) {
                        Text(
                            text = "Linked locally to ID #${target.peerUser.hashId}",
                            fontSize = 12.sp,
                            color = colors.textSecondary
                        )
                    }
                    androidx.compose.material3.OutlinedTextField(
                        value = alias,
                        onValueChange = { alias = it },
                        label = { Text("Custom name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.onUpdateContactCustomName(target.peerUser.id, alias)
                    renameTarget = null
                }) { Text("Save") }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { renameTarget = null }) { Text("Cancel") }
            }
        )
    }

    if (showAddContactQr) {
        AddContactQrDialog(
            initialLink = pendingContactLink,
            errorMessage = contactQrError,
            lookupExistingContact = viewModel::lookupExistingContact,
            onAddContact = { link, customName ->
                viewModel.onAddPermanentContact(
                    rawLink = link,
                    customName = customName,
                    onAdded = { chatId ->
                        showAddContactQr = false
                        pendingContactLink = ""
                        contactQrError = null
                        onOpenChat(chatId)
                    },
                    onError = { err -> contactQrError = err }
                )
            },
            onDismiss = {
                showAddContactQr = false
                contactQrError = null
            }
        )
    }

    if (state.isContactPickerVisible) {
        ContactPickerSheet(
            contacts = state.contacts,
            onSelect = { user ->
                viewModel.onStartChatWithUser(user.id) { chatId ->
                    onOpenChat(chatId)
                }
            },
            onDismiss = { viewModel.onShowContactPicker(false) }
        )
    }

    if (showRoomSheet) {
        ModalBottomSheet(onDismissRequest = { showRoomSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Encrypted Rooms",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp,
                    color = colors.textPrimary,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(colors.chipInactive)
                        .clickable {
                            showRoomSheet = false
                            viewModel.onOpenCreateInvite()
                        }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(colors.topBarContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AddLink,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(14.dp))
                    Column {
                        Text(
                            text = "Create Room",
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp,
                            color = colors.textPrimary
                        )
                        Text(
                            text = "Start a private or group encrypted room",
                            fontSize = 12.5.sp,
                            color = colors.textSecondary
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(colors.chipInactive)
                        .clickable {
                            showRoomSheet = false
                            viewModel.onOpenJoinInvite()
                        }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(colors.accentGreen),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Link,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(14.dp))
                    Column {
                        Text(
                            text = "Join Room via Link",
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp,
                            color = colors.textPrimary
                        )
                        Text(
                            text = "Paste or open an encrypted room invite",
                            fontSize = 12.5.sp,
                            color = colors.textSecondary
                        )
                    }
                }
            }
        }
    }

    if (state.isCreateInviteVisible) {
        CreateInviteDialog(
            generatedLink = state.generatedInviteLink,
            generatedChatId = state.generatedInviteChatId,
            onCreate = viewModel::onCreateInvite,
            onOpenChat = onOpenChat,
            onDismiss = viewModel::onDismissCreateInvite
        )
    }

    if (state.isJoinInviteVisible) {
        JoinInviteDialog(
            initialLink = state.pendingInviteLinkInput,
            errorMessage = state.inviteError,
            onJoin = { link, yourName ->
                viewModel.onJoinInvite(link, yourName, onOpenChat)
            },
            onDismiss = viewModel::onDismissJoinInvite
        )
    }
}

@Composable
private fun SearchTopBar(
    query: String,
    onQueryChange: (String) -> Unit,
    onClose: () -> Unit
) {
    val colors = VaultChatThemeTokens.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.topBarContainer)
            .statusBarsPadding()
            .height(64.dp)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onClose) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = "Close search",
                tint = Color.White
            )
        }
        TextField(
            value = query,
            onValueChange = onQueryChange,
            placeholder = { Text("Search encrypted chats...", color = Color.White.copy(alpha = 0.7f)) },
            singleLine = true,
            colors = TextFieldDefaults.colors(
                focusedContainerColor = Color.Transparent,
                unfocusedContainerColor = Color.Transparent,
                focusedTextColor = Color.White,
                unfocusedTextColor = Color.White,
                cursorColor = Color.White,
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent
            ),
            modifier = Modifier.weight(1f)
        )
        if (query.isNotEmpty()) {
            IconButton(onClick = { onQueryChange("") }) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = "Clear search",
                    tint = Color.White
                )
            }
        }
    }
}

@Composable
private fun ChatFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val colors = VaultChatThemeTokens.colors
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = {
            Text(
                text = label,
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            )
        },
        shape = RoundedCornerShape(20.dp),
        border = null,
        colors = FilterChipDefaults.filterChipColors(
            containerColor = colors.chipInactive,
            selectedContainerColor = colors.chipActive,
            labelColor = colors.textSecondary,
            selectedLabelColor = MaterialTheme.colorScheme.primary
        )
    )
}

@Composable
private fun ArchivedBannerRow(count: Int, onClick: () -> Unit) {
    val colors = VaultChatThemeTokens.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Outlined.Archive,
            contentDescription = "Archived chats",
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(22.dp)
        )
        Spacer(modifier = Modifier.width(22.dp))
        Text(
            text = "Archived",
            fontWeight = FontWeight.SemiBold,
            fontSize = 15.sp,
            color = colors.textPrimary,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = count.toString(),
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.primary
        )
    }
    HorizontalDivider(color = colors.divider, modifier = Modifier.padding(start = 74.dp))
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatListRow(
    chat: Chat,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val colors = VaultChatThemeTokens.colors
    val rowBg = if (isSelected) colors.selectedRow else Color.Transparent

    Column(modifier = Modifier.fillMaxWidth().background(rowBg)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
                .padding(horizontal = 16.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AvatarBadge(
                initials = chat.peerUser.initials,
                colorHex = chat.peerUser.avatarColorHex,
                size = 52.dp,
                isOnline = chat.peerUser.isOnline,
                showOnlineDot = false
            )
            Spacer(modifier = Modifier.width(14.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = chat.peerUser.shownName,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 16.sp,
                        color = colors.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = formatChatTimestamp(chat.lastMessageTimestamp),
                        fontSize = 12.sp,
                        color = if (chat.unreadCount > 0) colors.accentGreen else colors.textSecondary,
                        fontWeight = if (chat.unreadCount > 0) FontWeight.SemiBold else FontWeight.Normal
                    )
                }

                Spacer(modifier = Modifier.height(3.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (chat.peerUser.isTyping) {
                        Text(
                            text = "is typing...",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.accentGreen,
                            modifier = Modifier.weight(1f)
                        )
                    } else if (!chat.hasMessages) {
                        Text(
                            text = "No messages yet",
                            fontSize = 14.sp,
                            fontStyle = FontStyle.Italic,
                            color = colors.textSecondary,
                            modifier = Modifier.weight(1f)
                        )
                    } else {
                        if (chat.lastMessageSenderId == EncryptionRepository.LOCAL_USER_ID &&
                            chat.lastMessageStatus != null
                        ) {
                            ReceiptTicks(status = chat.lastMessageStatus, size = 16.dp)
                            Spacer(modifier = Modifier.width(4.dp))
                        }
                        if (chat.lastMessageType == MessageType.IMAGE) {
                            Icon(
                                imageVector = Icons.Outlined.PhotoCamera,
                                contentDescription = null,
                                tint = colors.textSecondary,
                                modifier = Modifier.size(15.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                        } else if (chat.lastMessageType == MessageType.VIDEO) {
                            Icon(
                                imageVector = Icons.Outlined.Videocam,
                                contentDescription = null,
                                tint = colors.textSecondary,
                                modifier = Modifier.size(15.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                        } else if (chat.lastMessageType == MessageType.FILE) {
                            Icon(
                                imageVector = Icons.Outlined.AttachFile,
                                contentDescription = null,
                                tint = colors.textSecondary,
                                modifier = Modifier.size(15.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                        } else if (chat.lastMessageType == MessageType.VOICE_NOTE) {
                            Icon(
                                imageVector = Icons.Outlined.Mic,
                                contentDescription = null,
                                tint = colors.accentGreen,
                                modifier = Modifier.size(15.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                        }
                        val isDeletedPreview = chat.lastMessagePreview == "You deleted this message" ||
                            chat.lastMessagePreview == "This message was deleted"
                        Text(
                            text = chat.lastMessagePreview,
                            fontSize = 14.sp,
                            fontStyle = if (isDeletedPreview) androidx.compose.ui.text.font.FontStyle.Italic else androidx.compose.ui.text.font.FontStyle.Normal,
                            color = colors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    Spacer(modifier = Modifier.width(6.dp))

                    if (chat.isPinned) {
                        Icon(
                            imageVector = Icons.Outlined.PushPin,
                            contentDescription = "Pinned",
                            tint = colors.textSecondary,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                    }
                    if (chat.isMuted) {
                        Icon(
                            imageVector = Icons.Outlined.NotificationsOff,
                            contentDescription = "Muted",
                            tint = colors.textSecondary,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                    }
                    if (chat.unreadCount > 0) {
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(if (chat.isMuted) colors.textSecondary else colors.accentGreen)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = chat.unreadCount.toString(),
                                color = Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }
        HorizontalDivider(
            color = colors.divider,
            thickness = 0.6.dp,
            modifier = Modifier.padding(start = 82.dp)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ContactPickerSheet(
    contacts: List<User>,
    onSelect: (User) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = VaultChatThemeTokens.colors
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 24.dp)
        ) {
            Text(
                text = "Start Encrypted Chat",
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp,
                color = colors.textPrimary,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp)
            )
            HorizontalDivider(color = colors.divider)
            contacts.forEach { user ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelect(user) }
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AvatarBadge(
                        initials = user.initials,
                        colorHex = user.avatarColorHex,
                        size = 44.dp,
                        isOnline = user.isOnline,
                        showOnlineDot = false
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(
                            text = user.displayName,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp,
                            color = colors.textPrimary
                        )
                        Text(
                            text = user.about,
                            fontSize = 13.sp,
                            color = colors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchSectionHeader(title: String) {
    val colors = VaultChatThemeTokens.colors
    Text(
        text = title,
        fontSize = 12.5.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 4.dp)
    )
}

private fun formatChatTimestamp(timestampMs: Long): String {
    if (timestampMs <= 0L) return ""
    val now = Calendar.getInstance()
    val then = Calendar.getInstance().apply { timeInMillis = timestampMs }
    return when {
        now.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
            now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR) ->
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(timestampMs))
        now.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
            now.get(Calendar.DAY_OF_YEAR) - then.get(Calendar.DAY_OF_YEAR) == 1 ->
            "Yesterday"
        else ->
            SimpleDateFormat("dd/MM/yy", Locale.getDefault()).format(Date(timestampMs))
    }
}
