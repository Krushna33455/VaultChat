package com.vaultchat.app.data.local.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "chats",
    foreignKeys = [
        ForeignKey(
            entity = UserEntity::class,
            parentColumns = ["id"],
            childColumns = ["peerUserId"],
            onDelete = ForeignKey.RESTRICT
        )
    ],
    indices = [Index("peerUserId")]
)
data class ChatEntity(
    @PrimaryKey val id: String,
    val peerUserId: String,
    /**
     * Last message preview sealed under AndroidKeyStore AES-256-GCM so SQLite holds no plaintext.
     * Cleared to empty ByteArrays when "Delete Chat" clears conversation history.
     */
    val encryptedPreviewCiphertext: ByteArray,
    val encryptedPreviewIv: ByteArray,
    val lastMessageTimestamp: Long,
    val lastMessageSenderId: String?,
    val lastMessageType: String?,
    val lastMessageStatus: String?,
    val unreadCount: Int,
    val isArchived: Boolean,
    val isMuted: Boolean,
    val isPinned: Boolean,
    val draftText: String
)
