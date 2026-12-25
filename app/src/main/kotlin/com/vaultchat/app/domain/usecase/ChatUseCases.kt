package com.vaultchat.app.domain.usecase

import com.vaultchat.app.domain.model.Chat
import com.vaultchat.app.domain.model.Message
import com.vaultchat.app.domain.repository.ChatRepository
import kotlinx.coroutines.flow.Flow

class ObserveChatsUseCase(private val chatRepository: ChatRepository) {
    operator fun invoke(): Flow<List<Chat>> = chatRepository.observeChats()
}

class ObserveMessagesUseCase(private val chatRepository: ChatRepository) {
    operator fun invoke(chatId: String): Flow<List<Message>> = chatRepository.observeMessages(chatId)
}

class SendMessageUseCase(private val chatRepository: ChatRepository) {
    suspend fun sendText(chatId: String, text: String): Message =
        chatRepository.sendTextMessage(chatId, text)

    suspend fun sendImage(chatId: String, imageBytes: ByteArray, mimeType: String, caption: String): Message =
        chatRepository.sendImageMessage(chatId, imageBytes, mimeType, caption)

    suspend fun sendVoiceNote(
        chatId: String,
        audioBytes: ByteArray,
        durationMs: Long,
        waveformSamples: List<Float>,
        mimeType: String = "audio/mp4"
    ): Message = chatRepository.sendVoiceNoteMessage(chatId, audioBytes, durationMs, waveformSamples, mimeType)

    suspend fun sendVideo(
        chatId: String,
        inputStreamProvider: () -> java.io.InputStream?,
        fileName: String,
        mimeType: String = "video/mp4",
        durationMs: Long = 0L,
        caption: String = ""
    ): Message = chatRepository.sendVideoMessage(chatId, inputStreamProvider, fileName, mimeType, durationMs, caption)

    suspend fun sendFile(
        chatId: String,
        inputStreamProvider: () -> java.io.InputStream?,
        fileName: String,
        mimeType: String = "application/octet-stream",
        caption: String = ""
    ): Message = chatRepository.sendFileMessage(chatId, inputStreamProvider, fileName, mimeType, caption)
}

/**
 * Clears all local messages and encrypted media attachments for a chat while keeping the
 * chat entry intact in the conversation list.
 */
class DeleteChatHistoryUseCase(private val chatRepository: ChatRepository) {
    suspend operator fun invoke(chatId: String) = chatRepository.clearChatHistory(chatId)
}

class ToggleArchiveChatUseCase(private val chatRepository: ChatRepository) {
    suspend operator fun invoke(chatId: String, archived: Boolean) =
        chatRepository.setChatArchived(chatId, archived)
}

class ToggleMuteChatUseCase(private val chatRepository: ChatRepository) {
    suspend operator fun invoke(chatId: String, muted: Boolean) =
        chatRepository.setChatMuted(chatId, muted)
}

class MarkChatReadUseCase(private val chatRepository: ChatRepository) {
    suspend operator fun invoke(chatId: String) = chatRepository.markChatRead(chatId)
}
