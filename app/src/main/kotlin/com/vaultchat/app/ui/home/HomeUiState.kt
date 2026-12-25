package com.vaultchat.app.ui.home

import com.vaultchat.app.domain.model.Chat
import com.vaultchat.app.domain.model.User

enum class ChatFilter {
    ALL,
    UNREAD,
    ARCHIVED
}

data class HomeUiState(
    val isLoading: Boolean = true,
    val chats: List<Chat> = emptyList(),
    val contacts: List<User> = emptyList(),
    val archivedCount: Int = 0,
    val searchQuery: String = "",
    val isSearchActive: Boolean = false,
    val selectedFilter: ChatFilter = ChatFilter.ALL,
    val contextMenuChat: Chat? = null,
    val isContactPickerVisible: Boolean = false,
    val isCreateInviteVisible: Boolean = false,
    val generatedInviteLink: String? = null,
    val generatedInviteChatId: String? = null,
    val isJoinInviteVisible: Boolean = false,
    val pendingInviteLinkInput: String = "",
    val inviteError: String? = null,
    val snackbarMessage: String? = null
)
