package com.vaultchat.app.domain.repository

import com.vaultchat.app.data.remote.dto.EncryptedMessageEnvelopeDto
import com.vaultchat.app.domain.model.Chat
import com.vaultchat.app.domain.model.Message
import com.vaultchat.app.domain.model.MessageStatus
import kotlinx.coroutines.flow.Flow

interface ChatRepository {
    fun observeChats(): Flow<List<Chat>>
    fun observeChat(chatId: String): Flow<Chat?>
    fun observeMessages(chatId: String): Flow<List<Message>>

    suspend fun getOrCreateChatWithUser(peerUserId: String): Chat

    suspend fun sendTextMessage(chatId: String, text: String): Message
    suspend fun sendImageMessage(
        chatId: String,
        imageBytes: ByteArray,
        mimeType: String,
        caption: String
    ): Message
    suspend fun sendVoiceNoteMessage(
        chatId: String,
        audioBytes: ByteArray,
        durationMs: Long,
        waveformSamples: List<Float>,
        mimeType: String = "audio/mp4"
    ): Message
    suspend fun sendVideoMessage(
        chatId: String,
        inputStreamProvider: () -> java.io.InputStream?,
        fileName: String,
        mimeType: String = "video/mp4",
        durationMs: Long = 0L,
        caption: String = ""
    ): Message
    suspend fun sendFileMessage(
        chatId: String,
        inputStreamProvider: () -> java.io.InputStream?,
        fileName: String,
        mimeType: String = "application/octet-stream",
        caption: String = ""
    ): Message

    suspend fun syncPendingFiles(chatId: String)
    suspend fun requestFileTransfer(chatId: String, transferId: String)
    suspend fun deleteLocalFileOnly(messageId: String)
    suspend fun deleteMessageForMe(messageId: String)
    suspend fun deleteMessageForEveryone(messageId: String)
    suspend fun requestResendFile(chatId: String, transferId: String)

    suspend fun processIncomingEnvelope(
        envelope: EncryptedMessageEnvelopeDto,
        notifyUser: Boolean = true
    ): Message

    suspend fun updateMessageStatus(messageId: String, status: MessageStatus)
    suspend fun markChatRead(chatId: String)
    suspend fun sendTypingIndicator(chatId: String, isTyping: Boolean)
    suspend fun updateDraft(chatId: String, draftText: String)

    /**
     * Context-menu "Archive" toggle.
     */
    suspend fun setChatArchived(chatId: String, archived: Boolean)

    /**
     * Context-menu "Mute" toggle (suppresses sound/vibration alerts for this chat).
     */
    suspend fun setChatMuted(chatId: String, muted: Boolean)

    /**
     * Context-menu "Delete Chat": immediately removes all local message history and encrypted
     * attachment files for [chatId] from both the database and UI, while preserving the
     * chat entry itself in the chat list.
     */
    suspend fun clearChatHistory(chatId: String)

    /**
     * Context-menu "Delete Chat": completely removes the chat row, all local messages,
     * encrypted media files, invite room record, and relay subscription.
     */
    suspend fun deleteChat(chatId: String)

    /**
     * Step 1 (User 1): Creates a new E2EE room and returns its shareable invite link.
     */
    suspend fun createInviteChat(yourName: String, chatTitle: String = ""): Pair<Chat, String>

    /**
     * Step 2 (User 2): Parses an invite link, completes ECDH key agreement, notifies User 1,
     * and opens the live encrypted chat.
     */
    suspend fun joinInviteChat(rawInviteLink: String, yourName: String): Chat

    fun getInviteLinkForChat(chatId: String): String?

    suspend fun simulateIncomingEncryptedMessage(chatId: String? = null)
    suspend fun ensureInitialized()

    /**
     * In-memory preloaded snapshots so ChatScreen renders peer header, messages, and
     * recently viewed photos on the very first frame of the slide transition.
     */
    fun getCachedChat(chatId: String): Chat? = null
    fun getCachedMessages(chatId: String): List<Message> = emptyList()
    fun getCachedMediaBytes(fileName: String): ByteArray? = null
    fun getCachedThumbnail(fileName: String): android.graphics.Bitmap? = null
    fun cacheThumbnail(fileName: String, bitmap: android.graphics.Bitmap) {}
    fun preloadAllChats() {}
    suspend fun prepareChatForOpen(chatId: String) {}
}
