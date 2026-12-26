package com.vaultchat.app.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vaultchat.app.domain.model.Chat
import com.vaultchat.app.domain.repository.ChatRepository
import com.vaultchat.app.domain.repository.UserRepository
import com.vaultchat.app.domain.usecase.DeleteChatHistoryUseCase
import com.vaultchat.app.domain.usecase.ObserveChatsUseCase
import com.vaultchat.app.domain.usecase.ToggleArchiveChatUseCase
import com.vaultchat.app.domain.usecase.ToggleMuteChatUseCase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class HomeViewModel(
    private val chatRepository: ChatRepository,
    private val userRepository: UserRepository,
    observeChatsUseCase: ObserveChatsUseCase,
    private val deleteChatHistoryUseCase: DeleteChatHistoryUseCase,
    private val toggleArchiveChatUseCase: ToggleArchiveChatUseCase,
    private val toggleMuteChatUseCase: ToggleMuteChatUseCase
) : ViewModel() {

    private val isLoading = MutableStateFlow(true)
    private val searchQuery = MutableStateFlow("")
    private val isSearchActive = MutableStateFlow(false)
    private val selectedFilter = MutableStateFlow(ChatFilter.ALL)
    private val contextMenuChatId = MutableStateFlow<String?>(null)
    private val isContactPickerVisible = MutableStateFlow(false)
    private val snackbarMessage = MutableStateFlow<String?>(null)

    private val isCreateInviteVisible = MutableStateFlow(false)
    private val generatedInviteLink = MutableStateFlow<String?>(null)
    private val generatedInviteChatId = MutableStateFlow<String?>(null)
    private val isJoinInviteVisible = MutableStateFlow(false)
    private val pendingInviteLinkInput = MutableStateFlow("")
    private val inviteError = MutableStateFlow<String?>(null)

    private data class UiControls(
        val loading: Boolean,
        val query: String,
        val searchActive: Boolean,
        val filter: ChatFilter,
        val menuChatId: String?,
        val pickerVisible: Boolean,
        val snackbar: String?
    )

    private data class InviteControls(
        val showCreate: Boolean,
        val generatedLink: String?,
        val generatedChatId: String?,
        val showJoin: Boolean,
        val pendingInput: String,
        val error: String?
    )

    private val uiControls = combine(
        combine(isLoading, searchQuery, isSearchActive, selectedFilter) { l, q, sa, f ->
            arrayOf<Any?>(l, q, sa, f)
        },
        combine(contextMenuChatId, isContactPickerVisible, snackbarMessage) { m, p, s ->
            Triple(m, p, s)
        }
    ) { first, second ->
        UiControls(
            loading = first[0] as Boolean,
            query = first[1] as String,
            searchActive = first[2] as Boolean,
            filter = first[3] as ChatFilter,
            menuChatId = second.first,
            pickerVisible = second.second,
            snackbar = second.third
        )
    }

    private val inviteControls = combine(
        combine(isCreateInviteVisible, generatedInviteLink, generatedInviteChatId) { s, l, c ->
            Triple(s, l, c)
        },
        combine(isJoinInviteVisible, pendingInviteLinkInput, inviteError) { j, p, e ->
            Triple(j, p, e)
        }
    ) { a, b ->
        InviteControls(
            showCreate = a.first,
            generatedLink = a.second,
            generatedChatId = a.third,
            showJoin = b.first,
            pendingInput = b.second,
            error = b.third
        )
    }

    val uiState: StateFlow<HomeUiState> = combine(
        observeChatsUseCase(),
        userRepository.observeContacts(),
        uiControls,
        inviteControls
    ) { allChats, contacts, ctrl, inv ->
        val archivedCount = allChats.count { it.isArchived }
        val filtered = allChats.filter { chat ->
            val matchesFilter = when (ctrl.filter) {
                ChatFilter.ALL -> !chat.isArchived
                ChatFilter.UNREAD -> !chat.isArchived && chat.unreadCount > 0
                ChatFilter.ARCHIVED -> chat.isArchived
            }
            val matchesQuery = ctrl.query.isBlank() ||
                chat.peerUser.displayName.contains(ctrl.query, ignoreCase = true) ||
                chat.lastMessagePreview.contains(ctrl.query, ignoreCase = true)
            matchesFilter && matchesQuery
        }
        val menuChat = ctrl.menuChatId?.let { id -> allChats.find { it.id == id } }

        HomeUiState(
            isLoading = ctrl.loading && allChats.isEmpty(),
            chats = filtered,
            contacts = contacts,
            archivedCount = archivedCount,
            searchQuery = ctrl.query,
            isSearchActive = ctrl.searchActive,
            selectedFilter = ctrl.filter,
            contextMenuChat = menuChat,
            isContactPickerVisible = ctrl.pickerVisible,
            isCreateInviteVisible = inv.showCreate,
            generatedInviteLink = inv.generatedLink,
            generatedInviteChatId = inv.generatedChatId,
            isJoinInviteVisible = inv.showJoin,
            pendingInviteLinkInput = inv.pendingInput,
            inviteError = inv.error,
            snackbarMessage = ctrl.snackbar
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = HomeUiState()
    )

    init {
        viewModelScope.launch {
            runCatching { chatRepository.ensureInitialized() }
                .onFailure { snackbarMessage.value = "Init warning: ${it.message}" }
            isLoading.value = false
        }
    }

    fun onSearchToggle(active: Boolean) {
        isSearchActive.value = active
        if (!active) searchQuery.value = ""
    }

    fun onSearchQueryChange(query: String) {
        searchQuery.value = query
    }

    fun onFilterSelected(filter: ChatFilter) {
        selectedFilter.value = filter
    }

    fun onChatLongPress(chat: Chat) {
        contextMenuChatId.value = chat.id
    }

    fun onDismissContextMenu() {
        contextMenuChatId.value = null
    }

    fun onToggleArchive(chat: Chat) {
        contextMenuChatId.value = null
        viewModelScope.launch {
            val next = !chat.isArchived
            toggleArchiveChatUseCase(chat.id, next)
            snackbarMessage.value = if (next) {
                "${chat.peerUser.displayName} archived"
            } else {
                "${chat.peerUser.displayName} moved to Chats"
            }
        }
    }

    fun onToggleMute(chat: Chat) {
        contextMenuChatId.value = null
        viewModelScope.launch {
            val next = !chat.isMuted
            toggleMuteChatUseCase(chat.id, next)
            snackbarMessage.value = if (next) {
                "Notifications muted for ${chat.peerUser.displayName}"
            } else {
                "Notifications & vibration unmuted for ${chat.peerUser.displayName}"
            }
        }
    }

    fun onDeleteChat(chat: Chat) {
        contextMenuChatId.value = null
        viewModelScope.launch {
            val room = chatRepository.getInviteRoom(chat.id)
            if (room != null && room.isCreator && (room.isGroup || room.isPrivateInvite)) {
                chatRepository.terminateRoom(chat.id)
                snackbarMessage.value = "Room terminated"
            } else {
                chatRepository.deleteChat(chat.id)
                snackbarMessage.value = "Deleted chat with ${chat.peerUser.shownName}"
            }
        }
    }

    fun getInviteRoom(chatId: String) = chatRepository.getInviteRoom(chatId)
    fun getOwnerProfile() = chatRepository.getOwnerProfile()
    fun isUserBlocked(userId: String) = chatRepository.isUserBlocked(userId)

    fun onToggleBlockUser(chat: Chat) {
        contextMenuChatId.value = null
        viewModelScope.launch {
            val peer = chat.peerUser
            if (chatRepository.isUserBlocked(peer.id)) {
                chatRepository.unblockUser(peer.id)
                snackbarMessage.value = "Unblocked ${peer.shownName}"
            } else {
                chatRepository.blockUser(
                    userId = peer.id,
                    hashId = peer.hashId,
                    savedName = peer.shownName,
                    username = peer.username
                )
                snackbarMessage.value = "Blocked ${peer.shownName}"
            }
        }
    }

    fun onUpdateContactCustomName(userId: String, customName: String) {
        viewModelScope.launch {
            chatRepository.updateContactCustomName(userId, customName)
            snackbarMessage.value = "Contact name updated"
        }
    }

    fun lookupExistingContact(rawLink: String): Pair<String?, String?> =
        chatRepository.lookupExistingContact(rawLink)

    fun onAddPermanentContact(rawLink: String, customName: String, onAdded: (String) -> Unit, onError: (String) -> Unit) {
        viewModelScope.launch {
            runCatching {
                chatRepository.addPermanentContactFromLink(rawLink, customName)
                    ?: error("Permanent contacts unavailable")
            }.onSuccess { chat ->
                snackbarMessage.value = "Added ${chat.peerUser.shownName}"
                onAdded(chat.id)
            }.onFailure {
                onError(it.message ?: "Invalid contact QR code")
            }
        }
    }

    fun onShowContactPicker(visible: Boolean) {
        isContactPickerVisible.value = visible
    }

    fun onStartChatWithUser(peerUserId: String, onReady: (String) -> Unit) {
        isContactPickerVisible.value = false
        viewModelScope.launch {
            val chat = chatRepository.getOrCreateChatWithUser(peerUserId)
            onReady(chat.id)
        }
    }

    fun onOpenCreateInvite() {
        generatedInviteLink.value = null
        generatedInviteChatId.value = null
        inviteError.value = null
        isCreateInviteVisible.value = true
    }

    fun onDismissCreateInvite() {
        isCreateInviteVisible.value = false
    }

    fun onCreateInvite(yourName: String, chatTitle: String, roomType: String, expiryDurationMs: Long) {
        viewModelScope.launch {
            runCatching {
                chatRepository.createInviteChat(yourName, chatTitle, roomType, expiryDurationMs)
            }.onSuccess { (chat, link) ->
                generatedInviteChatId.value = chat.id
                generatedInviteLink.value = link
            }.onFailure {
                snackbarMessage.value = "Failed to generate invite: ${it.message}"
            }
        }
    }

    fun onOpenJoinInvite(prefilledLink: String = "") {
        pendingInviteLinkInput.value = prefilledLink
        inviteError.value = null
        isJoinInviteVisible.value = true
    }

    fun onDismissJoinInvite() {
        isJoinInviteVisible.value = false
        inviteError.value = null
    }

    fun onJoinInvite(rawLink: String, yourName: String, onJoined: (String) -> Unit) {
        viewModelScope.launch {
            runCatching {
                chatRepository.joinInviteChat(rawLink, yourName)
            }.onSuccess { chat ->
                isJoinInviteVisible.value = false
                pendingInviteLinkInput.value = ""
                inviteError.value = null
                snackbarMessage.value = "Connected securely with ${chat.peerUser.displayName}"
                onJoined(chat.id)
            }.onFailure {
                inviteError.value = it.message ?: "Invalid invite link"
            }
        }
    }

    fun onSimulateIncomingPush() {
        viewModelScope.launch {
            runCatching {
                chatRepository.simulateIncomingEncryptedMessage()
                snackbarMessage.value = "Incoming encrypted message received"
            }
        }
    }

    fun onSnackbarDismissed() {
        snackbarMessage.value = null
    }
}
