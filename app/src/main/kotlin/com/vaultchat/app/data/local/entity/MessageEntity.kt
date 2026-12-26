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
    val keyExchangeMode: String,
    // Direct P2P file transfer state (never stores plaintext bytes or file keys)
    val transferId: String? = null,
    val originalFileName: String? = null,
    val fileSizeBytes: Long = 0L,
    val sha256Hex: String? = null,
    val isFileDelivered: Boolean = false,
    val transferState: String = "NONE",
    val bytesTransferred: Long = 0L,
    val lastVerifiedChunk: Int = 0,
    val totalChunks: Int = 0,
    // WhatsApp-style deletion tombstone flags
    val isDeleted: Boolean = false,
    val deletedByPeer: Boolean = false,
    // Disappearing messages & anonymous group sender label
    val expiresAtMs: Long = 0L,
    val isSystemMessage: Boolean = false,
    val senderDisplayName: String = ""
)
