package com.vaultchat.app.domain.model

enum class MessageType {
    TEXT,
    IMAGE,
    VIDEO,
    VOICE_NOTE,
    FILE,
    SYSTEM
}

enum class MessageStatus {
    SENDING,
    SENT,
    DELIVERED,
    READ,
    FAILED
}

enum class FileTransferState {
    NONE,
    PENDING,
    WAITING_FOR_PEER,
    TRANSFERRING,
    DELIVERED,
    FAILED,
    DELETED_LOCAL,
    CACHE_EXPIRED
}

data class Message(
    val id: String,
    val chatId: String,
    val senderId: String,
    val recipientId: String,
    val content: String,
    val type: MessageType,
    val status: MessageStatus,
    val timestamp: Long,
    val isOutgoing: Boolean,
    val mediaPath: String? = null,
    val mediaMimeType: String? = null,
    val mediaDurationMs: Long = 0L,
    val waveformSamples: List<Float> = emptyList(),
    val ivPreviewHex: String = "",
    val ratchetIndex: Int = 0,
    val dhRatchetStep: Int = 0,
    val keyExchangeMode: String = "X3DH-ECDH-P256 + RSA-3072-OAEP + HKDF-SHA256",
    // Direct P2P file transfer metadata
    val transferId: String? = null,
    val originalFileName: String? = null,
    val fileSizeBytes: Long = 0L,
    val sha256Hex: String? = null,
    val isFileDelivered: Boolean = false,
    val transferState: FileTransferState = FileTransferState.NONE,
    val bytesTransferred: Long = 0L,
    val lastVerifiedChunk: Int = 0,
    val totalChunks: Int = 0,
    // WhatsApp-style deletion state
    val isDeleted: Boolean = false,
    val deletedByPeer: Boolean = false,
    // Disappearing messages & group sender attribution
    val expiresAtMs: Long = 0L,
    val isSystemMessage: Boolean = false,
    val senderDisplayName: String = ""
)
