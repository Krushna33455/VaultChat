package com.vaultchat.app.data.remote.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Public pre-key bundle uploaded to the server so peers can initiate
 * X3DH (ECDH P-256) + RSA-3072-OAEP key exchange without sharing private keys.
 */
@Serializable
data class PreKeyBundleDto(
    @SerialName("user_id") val userId: String,
    @SerialName("ec_identity_pub") val ecIdentityPublicKeyBase64: String,
    @SerialName("rsa_pub") val rsaPublicKeyBase64: String,
    @SerialName("signed_pre_key_id") val signedPreKeyId: Int,
    @SerialName("signed_pre_key_pub") val signedPreKeyPublicBase64: String,
    @SerialName("signed_pre_key_sig") val signedPreKeySignatureBase64: String,
    @SerialName("one_time_pre_key_id") val oneTimePreKeyId: Int? = null,
    @SerialName("one_time_pre_key_pub") val oneTimePreKeyPublicBase64: String? = null
)

/**
 * Zero-knowledge wire envelope transmitted over Retrofit/WebSocket/FCM.
 * Contains strictly AES-256-GCM ciphertext, IV, canonical AAD metadata, and ratchet header.
 * Plaintext message content NEVER leaves the sender device.
 */
@Serializable
data class EncryptedMessageEnvelopeDto(
    @SerialName("message_id") val messageId: String,
    @SerialName("chat_id") val chatId: String,
    @SerialName("sender_id") val senderId: String,
    @SerialName("recipient_id") val recipientId: String,
    @SerialName("timestamp") val timestamp: Long,
    @SerialName("message_type") val messageType: String,
    @SerialName("ciphertext") val ciphertextBase64: String,
    @SerialName("iv") val ivBase64: String,
    @SerialName("aad") val aadBase64: String,
    @SerialName("sender_identity_ec_pub") val senderIdentityEcPublicKeyBase64: String,
    @SerialName("sender_ephemeral_ec_pub") val senderEphemeralPublicKeyBase64: String,
    @SerialName("prev_chain_len") val previousChainLength: Int,
    @SerialName("msg_num") val messageNumber: Int,
    @SerialName("dh_step") val dhRatchetStep: Int,
    @SerialName("used_opk_id") val usedOneTimePreKeyId: Int? = null,
    @SerialName("rsa_wrapped_salt") val rsaWrappedSessionSaltBase64: String? = null,
    @SerialName("encrypted_media_url") val encryptedMediaUrl: String? = null
)

/**
 * Decrypted inside the device enclave from EncryptedMessageEnvelopeDto.ciphertextBase64.
 */
@Serializable
data class DecryptedContentPayloadDto(
    val body: String,
    val mediaMimeType: String? = null,
    val mediaDurationMs: Long = 0L,
    val waveformSamples: List<Float> = emptyList(),
    val inlineMediaBase64: String? = null
)

@Serializable
data class ReceiptAckDto(
    @SerialName("chat_id") val chatId: String,
    @SerialName("message_id") val messageId: String,
    @SerialName("status") val status: String,
    @SerialName("timestamp") val timestamp: Long
)

@Serializable
data class TypingEventDto(
    @SerialName("chat_id") val chatId: String,
    @SerialName("user_id") val userId: String,
    @SerialName("is_typing") val isTyping: Boolean
)

@Serializable
data class PushTokenRequestDto(
    @SerialName("user_id") val userId: String,
    @SerialName("fcm_token") val fcmToken: String
)

@Serializable
data class ServerAckDto(
    val accepted: Boolean,
    val messageId: String? = null,
    val serverTimestamp: Long = System.currentTimeMillis()
)

@Serializable
data class SocketFrameDto(
    val event: String, // MESSAGE | RECEIPT | TYPING | PRESENCE | PING
    val message: EncryptedMessageEnvelopeDto? = null,
    val receipt: ReceiptAckDto? = null,
    val typing: TypingEventDto? = null,
    val userId: String? = null,
    val isOnline: Boolean? = null,
    val lastSeenAt: Long? = null
)
