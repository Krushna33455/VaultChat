package com.vaultchat.app.domain.repository

import com.vaultchat.app.core.crypto.LocalIdentityKeys
import com.vaultchat.app.core.crypto.PublicPreKeyBundle
import com.vaultchat.app.data.remote.dto.DecryptedContentPayloadDto
import com.vaultchat.app.data.remote.dto.EncryptedMessageEnvelopeDto
import com.vaultchat.app.domain.model.EncryptionSessionInfo
import com.vaultchat.app.domain.model.MessageType

interface EncryptionRepository {
    suspend fun getOrCreateLocalIdentity(userId: String = LOCAL_USER_ID): LocalIdentityKeys
    suspend fun getLocalPublicPreKeyBundle(): PublicPreKeyBundle

    /**
     * Encrypts plaintext content on-device using Double Ratchet AES-256-GCM
     * (bootstrapping with X3DH ECDH P-256 + RSA-3072-OAEP on the first turn).
     */
    suspend fun encryptOutgoingMessage(
        chatId: String,
        messageId: String,
        recipientId: String,
        recipientBundle: PublicPreKeyBundle,
        type: MessageType,
        payload: DecryptedContentPayloadDto,
        timestamp: Long
    ): EncryptedMessageEnvelopeDto

    /**
     * Verifies GCM auth tag + AAD and decrypts an incoming zero-knowledge envelope,
     * rotating ratchet state only after authentication succeeds.
     */
    suspend fun decryptIncomingEnvelope(
        envelope: EncryptedMessageEnvelopeDto
    ): DecryptedContentPayloadDto

    suspend fun getSessionInfo(chatId: String, peerUserId: String, peerName: String): EncryptionSessionInfo

    suspend fun clearSkippedKeys(chatId: String)

    fun sealForStorage(bytes: ByteArray): Pair<ByteArray, ByteArray>
    fun unsealFromStorage(ciphertext: ByteArray, iv: ByteArray): ByteArray

    companion object {
        const val LOCAL_USER_ID = "user_local_me"
    }
}
