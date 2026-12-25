package com.vaultchat.app.data.local.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "messages",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["id"],
            childColumns = ["chatId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("chatId"), Index("timestamp")]
)
data class MessageEntity(
    @PrimaryKey val id: String,
    val chatId: String,
    val senderId: String,
    val recipientId: String,
    /**
     * Zero plaintext at rest: content is sealed with AndroidKeyStore AES-256-GCM after
     * Double Ratchet decryption (or before wire encryption for outgoing messages).
     */
    val sealedContentCiphertext: ByteArray,
    val sealedContentIv: ByteArray,
    val type: String,
    val status: String,
    val timestamp: Long,
    val isOutgoing: Boolean,
    val encryptedMediaFileName: String?,
    val mediaMimeType: String?,
    val mediaDurationMs: Long,
    val waveformCsv: String,
    /**
     * Transport cryptographic metadata for auditability and security info inspection.
     * Ephemeral message keys are NEVER stored on disk (guaranteeing PFS).
     */
    val wireIvHexPrefix: String,
    val ratchetIndex: Int,
    val dhRatchetStep: Int,
    val keyExchangeMode: String
)
