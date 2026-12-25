package com.vaultchat.app.core.crypto

import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Authenticated AES-256-GCM cipher using a fresh 96-bit CSPRNG IV per operation
 * and a 128-bit authentication tag bound to canonical Associated Data (AAD).
 */
class AesGcmCipher(
    private val secureRandom: SecureRandom = SecureRandom()
) {
    companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_ALGORITHM = "AES"
        const val KEY_SIZE_BYTES = 32 // 256-bit key
        const val IV_SIZE_BYTES = 12  // 96-bit nonce (NIST SP 800-38D recommendation)
        const val TAG_LENGTH_BITS = 128
    }

    fun encrypt(plaintext: ByteArray, key: ByteArray, aad: ByteArray = ByteArray(0)): EncryptedPayload {
        require(key.size == KEY_SIZE_BYTES) {
            "AES-256-GCM requires a 32-byte key, received ${key.size} bytes"
        }
        val iv = ByteArray(IV_SIZE_BYTES)
        secureRandom.nextBytes(iv)

        val cipher = Cipher.getInstance(TRANSFORMATION)
        val keySpec = SecretKeySpec(key, KEY_ALGORITHM)
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(TAG_LENGTH_BITS, iv))
        if (aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        val ciphertext = cipher.doFinal(plaintext)
        return EncryptedPayload(
            ciphertext = ciphertext,
            iv = iv,
            aad = aad.copyOf()
        )
    }

    fun decrypt(payload: EncryptedPayload, key: ByteArray): ByteArray {
        require(key.size == KEY_SIZE_BYTES) {
            "AES-256-GCM requires a 32-byte key, received ${key.size} bytes"
        }
        require(payload.iv.size == IV_SIZE_BYTES) {
            "Invalid GCM IV size: ${payload.iv.size}"
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val keySpec = SecretKeySpec(key, KEY_ALGORITHM)
        cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(TAG_LENGTH_BITS, payload.iv))
        if (payload.aad.isNotEmpty()) {
            cipher.updateAAD(payload.aad)
        }
        return cipher.doFinal(payload.ciphertext)
    }

    fun encryptAtRest(plaintext: ByteArray, key: ByteArray): SealedData {
        val payload = encrypt(plaintext, key)
        return SealedData(ciphertext = payload.ciphertext, iv = payload.iv)
    }

    fun decryptAtRest(sealed: SealedData, key: ByteArray): ByteArray {
        return decrypt(EncryptedPayload(sealed.ciphertext, sealed.iv, ByteArray(0)), key)
    }

    /**
     * Length-prefixed Associated Authenticated Data binding ciphertext to message identity
     * and ratchet header so relay servers cannot swap recipients, chats, or ratchet indices.
     */
    fun buildMessageAad(
        chatId: String,
        messageId: String,
        senderId: String,
        recipientId: String,
        timestamp: Long,
        header: RatchetHeader
    ): ByteArray {
        val fields = listOf(
            chatId.toByteArray(Charsets.UTF_8),
            messageId.toByteArray(Charsets.UTF_8),
            senderId.toByteArray(Charsets.UTF_8),
            recipientId.toByteArray(Charsets.UTF_8),
            ByteBuffer.allocate(8).putLong(timestamp).array(),
            header.senderEphemeralPublicKey,
            ByteBuffer.allocate(4).putInt(header.previousChainLength).array(),
            ByteBuffer.allocate(4).putInt(header.messageNumber).array(),
            ByteBuffer.allocate(4).putInt(header.dhRatchetStep).array()
        )
        val totalSize = fields.sumOf { 4 + it.size }
        val buffer = ByteBuffer.allocate(totalSize)
        fields.forEach { field ->
            buffer.putInt(field.size)
            buffer.put(field)
        }
        return buffer.array()
    }
}
