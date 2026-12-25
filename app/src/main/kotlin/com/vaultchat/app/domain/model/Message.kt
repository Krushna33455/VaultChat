package com.vaultchat.app.domain.model

enum class MessageType {
    TEXT,
    IMAGE,
    VOICE_NOTE
}

enum class MessageStatus {
    SENDING,
    SENT,
    DELIVERED,
    READ,
    FAILED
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
    val keyExchangeMode: String = "X3DH-ECDH-P256 + RSA-3072-OAEP + HKDF-SHA256"
)
