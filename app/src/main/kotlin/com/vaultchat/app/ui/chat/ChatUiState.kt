package com.vaultchat.app.ui.chat

import com.vaultchat.app.domain.model.Chat
import com.vaultchat.app.domain.model.EncryptionSessionInfo
import com.vaultchat.app.domain.model.Message

data class ChatUiState(
    val chat: Chat? = null,
    val messages: List<Message> = emptyList(),
    val hasLoadedMessages: Boolean = false,
    val inputText: String = "",
    val isRecordingVoice: Boolean = false,
    val recordingElapsedMs: Long = 0L,
    val isAttachmentSheetVisible: Boolean = false,
    val sessionInfo: EncryptionSessionInfo? = null,
    val isSecuritySheetVisible: Boolean = false,
    val inspectedMessage: Message? = null,
    val replyingTo: Message? = null,
    val fullscreenImageBytes: ByteArray? = null,
    val snackbarMessage: String? = null
)
