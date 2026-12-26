package com.vaultchat.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.vaultchat.app.data.local.entity.MessageEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface MessageDao {
    @Query("SELECT * FROM messages WHERE chatId = :chatId ORDER BY timestamp ASC")
    fun observeMessagesByChat(chatId: String): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE chatId = :chatId ORDER BY timestamp ASC")
    suspend fun getMessagesByChat(chatId: String): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE id = :messageId LIMIT 1")
    suspend fun getMessageById(messageId: String): MessageEntity?

    @Query("SELECT * FROM messages WHERE transferId = :transferId LIMIT 1")
    suspend fun getMessageByTransferId(transferId: String): MessageEntity?

    @Query("SELECT * FROM messages WHERE chatId = :chatId AND isOutgoing = 1 AND transferId IS NOT NULL AND isFileDelivered = 0 ORDER BY timestamp ASC")
    suspend fun getPendingOutgoingFilesForChat(chatId: String): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE chatId = :chatId AND isOutgoing = 0 AND transferId IS NOT NULL AND isFileDelivered = 0 AND transferState NOT IN ('DELETED_LOCAL', 'CACHE_EXPIRED') ORDER BY timestamp ASC")
    suspend fun getPendingIncomingFilesForChat(chatId: String): List<MessageEntity>

    @Query("SELECT encryptedMediaFileName FROM messages WHERE chatId = :chatId AND encryptedMediaFileName IS NOT NULL")
    suspend fun getMediaFileNamesForChat(chatId: String): List<String>

    @Query("SELECT COUNT(*) FROM messages WHERE chatId = :chatId")
    suspend fun countMessagesForChat(chatId: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMessage(message: MessageEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMessages(messages: List<MessageEntity>)

    @Query("UPDATE messages SET status = :status WHERE id = :messageId")
    suspend fun updateMessageStatus(messageId: String, status: String)

    @Query("UPDATE messages SET status = :status WHERE chatId = :chatId AND isOutgoing = 1 AND status != 'READ'")
    suspend fun markOutgoingMessagesStatus(chatId: String, status: String)

    @Query("UPDATE messages SET status = 'READ' WHERE chatId = :chatId AND isOutgoing = 0 AND status != 'READ' AND (transferId IS NULL OR isFileDelivered = 1)")
    suspend fun markIncomingMessagesRead(chatId: String)

    @Query("UPDATE messages SET transferState = :state, bytesTransferred = :bytesTransferred, lastVerifiedChunk = :lastVerifiedChunk WHERE transferId = :transferId")
    suspend fun updateFileTransferProgress(
        transferId: String,
        state: String,
        bytesTransferred: Long,
        lastVerifiedChunk: Int
    )

    @Query("UPDATE messages SET transferState = :state WHERE transferId = :transferId")
    suspend fun updateFileTransferState(transferId: String, state: String)

    @Query("UPDATE messages SET isFileDelivered = 1, transferState = 'DELIVERED', status = CASE WHEN status = 'READ' THEN 'READ' ELSE 'DELIVERED' END, encryptedMediaFileName = COALESCE(:mediaFileName, encryptedMediaFileName), bytesTransferred = :bytesTransferred, lastVerifiedChunk = :lastVerifiedChunk WHERE transferId = :transferId")
    suspend fun markFileDelivered(
        transferId: String,
        mediaFileName: String?,
        bytesTransferred: Long,
        lastVerifiedChunk: Int
    )

    @Query("UPDATE messages SET encryptedMediaFileName = NULL, transferState = 'DELETED_LOCAL', isFileDelivered = 0, bytesTransferred = 0, lastVerifiedChunk = 0 WHERE id = :messageId")
    suspend fun markLocalFileDeleted(messageId: String)

    @Query(
        """
        UPDATE messages
        SET sealedContentCiphertext = :ciphertext,
            sealedContentIv = :iv,
            encryptedMediaFileName = NULL,
            isDeleted = 1,
            deletedByPeer = :deletedByPeer,
            isFileDelivered = 0,
            transferState = 'NONE',
            bytesTransferred = 0,
            lastVerifiedChunk = 0
        WHERE id = :messageId
        """
    )
    suspend fun markMessageDeleted(
        messageId: String,
        ciphertext: ByteArray,
        iv: ByteArray,
        deletedByPeer: Boolean
    )

    @Query("SELECT * FROM messages WHERE chatId = :chatId ORDER BY timestamp DESC LIMIT 1")
    suspend fun getLatestMessageForChat(chatId: String): MessageEntity?

    @Query("SELECT * FROM messages WHERE expiresAtMs > 0 AND expiresAtMs <= :nowMs")
    suspend fun getExpiredMessages(nowMs: Long): List<MessageEntity>

    @Query("DELETE FROM messages WHERE expiresAtMs > 0 AND expiresAtMs <= :nowMs")
    suspend fun deleteExpiredMessages(nowMs: Long): Int

    @Query("DELETE FROM messages WHERE chatId = :chatId")
    suspend fun deleteMessagesByChatId(chatId: String): Int
}
