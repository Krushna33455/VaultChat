package com.vaultchat.app.data.local.dao

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Query
import androidx.room.Relation
import androidx.room.Transaction
import androidx.room.Upsert
import com.vaultchat.app.data.local.entity.ChatEntity
import com.vaultchat.app.data.local.entity.UserEntity
import kotlinx.coroutines.flow.Flow

data class ChatWithPeer(
    @Embedded val chat: ChatEntity,
    @Relation(
        parentColumn = "peerUserId",
        entityColumn = "id"
    )
    val peer: UserEntity
)

@Dao
interface ChatDao {
    @Transaction
    @Query("SELECT * FROM chats ORDER BY isPinned DESC, lastMessageTimestamp DESC")
    fun observeChatsWithPeers(): Flow<List<ChatWithPeer>>

    @Transaction
    @Query("SELECT * FROM chats WHERE id = :chatId LIMIT 1")
    fun observeChatWithPeer(chatId: String): Flow<ChatWithPeer?>

    @Query("SELECT * FROM chats WHERE id = :chatId LIMIT 1")
    suspend fun getChatById(chatId: String): ChatEntity?

    @Query("SELECT * FROM chats WHERE peerUserId = :peerUserId LIMIT 1")
    suspend fun getChatByPeerId(peerUserId: String): ChatEntity?

    @Query("SELECT COUNT(*) FROM chats")
    suspend fun countChats(): Int

    @Upsert
    suspend fun upsertChat(chat: ChatEntity)

    @Upsert
    suspend fun upsertChats(chats: List<ChatEntity>)

    @Query("UPDATE chats SET isArchived = :archived WHERE id = :chatId")
    suspend fun setArchived(chatId: String, archived: Boolean)

    @Query("UPDATE chats SET isMuted = :muted WHERE id = :chatId")
    suspend fun setMuted(chatId: String, muted: Boolean)

    @Query("UPDATE chats SET isPinned = :pinned WHERE id = :chatId")
    suspend fun setPinned(chatId: String, pinned: Boolean)

    @Query("UPDATE chats SET unreadCount = 0 WHERE id = :chatId")
    suspend fun resetUnreadCount(chatId: String)

    @Query("UPDATE chats SET draftText = :draftText WHERE id = :chatId")
    suspend fun updateDraft(chatId: String, draftText: String)

    @Query(
        """
        UPDATE chats
        SET encryptedPreviewCiphertext = :ciphertext,
            encryptedPreviewIv = :iv,
            lastMessageTimestamp = :timestamp,
            lastMessageSenderId = :senderId,
            lastMessageType = :type,
            lastMessageStatus = :status,
            unreadCount = :unreadCount
        WHERE id = :chatId
        """
    )
    suspend fun updateLastMessage(
        chatId: String,
        ciphertext: ByteArray,
        iv: ByteArray,
        timestamp: Long,
        senderId: String,
        type: String,
        status: String,
        unreadCount: Int
    )

    @Query(
        """
        UPDATE chats SET lastMessageStatus = :status
        WHERE id = :chatId AND lastMessageSenderId = :senderId
          AND NOT (lastMessageStatus = 'READ' AND :status != 'READ')
          AND NOT (lastMessageStatus = 'DELIVERED' AND :status IN ('SENDING', 'SENT', 'FAILED'))
          AND NOT (lastMessageStatus = 'SENT' AND :status IN ('SENDING', 'FAILED'))
        """
    )
    suspend fun updateLastMessageStatusForSender(chatId: String, senderId: String, status: String)

    @Query("DELETE FROM chats WHERE id = :chatId")
    suspend fun deleteChatById(chatId: String): Int

    /**
     * Clears the chat preview and metadata while preserving the chat row itself.
     * Paired with MessageDao.deleteMessagesByChatId inside a Room transaction for "Delete Chat".
     */
    @Query(
        """
        UPDATE chats
        SET encryptedPreviewCiphertext = X'',
            encryptedPreviewIv = X'',
            lastMessageSenderId = NULL,
            lastMessageType = NULL,
            lastMessageStatus = NULL,
            unreadCount = 0,
            draftText = ''
        WHERE id = :chatId
        """
    )
    suspend fun clearChatContentKeepRow(chatId: String)
}
