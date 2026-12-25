package com.vaultchat.app.core.crypto

import java.util.Base64

data class KeyPairMaterial(
    val publicKeyBytes: ByteArray,
    val privateKeyBytes: ByteArray
) {
    fun clear() {
        privateKeyBytes.fill(0)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is KeyPairMaterial) return false
        return publicKeyBytes.contentEquals(other.publicKeyBytes) &&
            privateKeyBytes.contentEquals(other.privateKeyBytes)
    }

    override fun hashCode(): Int =
        31 * publicKeyBytes.contentHashCode() + privateKeyBytes.contentHashCode()
}

data class PreKeyRecord(
    val id: Int,
    val keyPair: KeyPairMaterial
)

data class LocalIdentityKeys(
    val userId: String,
    val ecIdentityKeyPair: KeyPairMaterial,
    val rsaIdentityKeyPair: KeyPairMaterial,
    val signedPreKeyId: Int,
    val signedPreKeyPair: KeyPairMaterial,
    val signedPreKeySignature: ByteArray,
    val oneTimePreKeys: List<PreKeyRecord>
)

data class PublicPreKeyBundle(
    val userId: String,
    val ecIdentityPublicKey: ByteArray,
    val rsaPublicKey: ByteArray,
    val signedPreKeyId: Int,
    val signedPreKeyPublic: ByteArray,
    val signedPreKeySignature: ByteArray,
    val oneTimePreKeyId: Int? = null,
    val oneTimePreKeyPublic: ByteArray? = null
)

data class EncryptedPayload(
    val ciphertext: ByteArray,
    val iv: ByteArray,
    val aad: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncryptedPayload) return false
        return ciphertext.contentEquals(other.ciphertext) &&
            iv.contentEquals(other.iv) &&
            aad.contentEquals(other.aad)
    }

    override fun hashCode(): Int {
        var result = ciphertext.contentHashCode()
        result = 31 * result + iv.contentHashCode()
        result = 31 * result + aad.contentHashCode()
        return result
    }
}

data class SealedData(
    val ciphertext: ByteArray,
    val iv: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SealedData) return false
        return ciphertext.contentEquals(other.ciphertext) && iv.contentEquals(other.iv)
    }

    override fun hashCode(): Int =
        31 * ciphertext.contentHashCode() + iv.contentHashCode()
}

data class RatchetHeader(
    val senderEphemeralPublicKey: ByteArray,
    val previousChainLength: Int,
    val messageNumber: Int,
    val dhRatchetStep: Int,
    val usedOneTimePreKeyId: Int? = null,
    val rsaWrappedSessionSalt: ByteArray? = null
) {
    fun ephemeralKeyBase64(): String =
        Base64.getEncoder().encodeToString(senderEphemeralPublicKey)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RatchetHeader) return false
        return senderEphemeralPublicKey.contentEquals(other.senderEphemeralPublicKey) &&
            previousChainLength == other.previousChainLength &&
            messageNumber == other.messageNumber &&
            dhRatchetStep == other.dhRatchetStep &&
            usedOneTimePreKeyId == other.usedOneTimePreKeyId &&
            (rsaWrappedSessionSalt?.contentEquals(other.rsaWrappedSessionSalt ?: ByteArray(0))
                ?: (other.rsaWrappedSessionSalt == null))
    }

    override fun hashCode(): Int {
        var result = senderEphemeralPublicKey.contentHashCode()
        result = 31 * result + previousChainLength
        result = 31 * result + messageNumber
        result = 31 * result + dhRatchetStep
        result = 31 * result + (usedOneTimePreKeyId ?: 0)
        result = 31 * result + (rsaWrappedSessionSalt?.contentHashCode() ?: 0)
        return result
    }
}

data class SkippedKeyId(
    val ephemeralPublicKeyBase64: String,
    val messageNumber: Int
)

data class RatchetSessionState(
    val chatId: String,
    val peerUserId: String,
    val rootKey: ByteArray,
    val sendingChainKey: ByteArray?,
    val receivingChainKey: ByteArray?,
    val localEphemeralPublicKey: ByteArray,
    val localEphemeralPrivateKey: ByteArray,
    val remoteEphemeralPublicKey: ByteArray?,
    val sendMessageNumber: Int = 0,
    val receiveMessageNumber: Int = 0,
    val previousSendCount: Int = 0,
    val dhRatchetStep: Int = 0,
    val keyExchangeMode: String = HYBRID_KEY_EXCHANGE_MODE,
    val pendingRsaWrappedSalt: ByteArray? = null,
    val pendingOneTimePreKeyId: Int? = null,
    val isInitiator: Boolean = false
) {
    companion object {
        const val HYBRID_KEY_EXCHANGE_MODE = "X3DH-ECDH-P256 + RSA-3072-OAEP + HKDF-SHA256"
    }
}

data class RatchetEncryptResult(
    val nextState: RatchetSessionState,
    val header: RatchetHeader,
    val payload: EncryptedPayload
)

data class RatchetDecryptResult(
    val nextState: RatchetSessionState,
    val nextSkippedKeys: Map<SkippedKeyId, ByteArray>,
    val plaintext: ByteArray,
    val consumedSkippedKey: SkippedKeyId? = null
)

data class X3dhInitiatorResult(
    val sharedRootKey: ByteArray,
    val ephemeralKeyPair: KeyPairMaterial,
    val rsaWrappedSessionSalt: ByteArray,
    val usedOneTimePreKeyId: Int?
)
