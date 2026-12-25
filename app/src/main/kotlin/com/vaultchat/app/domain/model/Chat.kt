package com.vaultchat.app.domain.model

data class Chat(
    val id: String,
    val peerUser: User,
    val lastMessagePreview: String,
    val lastMessageTimestamp: Long,
    val lastMessageSenderId: String?,
    val lastMessageType: MessageType?,
    val lastMessageStatus: MessageStatus?,
    val unreadCount: Int,
    val isArchived: Boolean = false,
    val isMuted: Boolean = false,
    val isPinned: Boolean = false,
    val draftText: String = "",
    val messageCount: Int = 0
) {
    val hasMessages: Boolean
        get() = lastMessagePreview.isNotEmpty() || messageCount > 0
}
