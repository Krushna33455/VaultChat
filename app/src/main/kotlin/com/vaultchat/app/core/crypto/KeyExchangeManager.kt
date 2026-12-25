package com.vaultchat.app.core.crypto

import java.io.ByteArrayOutputStream
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement

/**
 * Hybrid RSA-3072 + ECC (ECDH P-256 / secp256r1) key exchange manager implementing
 * X3DH-style authenticated initial agreement with signed pre-key verification and
 * RSA-3072-OAEP-SHA256 session salt wrapping.
 */
class KeyExchangeManager(
    private val secureRandom: SecureRandom = SecureRandom()
) {
    companion object {
        const val EC_ALGORITHM = "EC"
        const val EC_CURVE = "secp256r1"
        const val EC_SIGN_ALGORITHM = "SHA256withECDSA"
        const val ECDH_ALGORITHM = "ECDH"
        const val RSA_ALGORITHM = "RSA"
        const val RSA_KEY_SIZE_BITS = 3072
        const val RSA_OAEP_TRANSFORMATION = "RSA/ECB/OAEPWithSHA-256AndMGF1Padding"
        private val X3DH_INFO = "VaultChat_X3DH_Hybrid_v1".toByteArray(Charsets.UTF_8)
        private val X3DH_PREFIX = ByteArray(32) { 0xFF.toByte() }
    }

    fun generateEcKeyPair(): KeyPairMaterial {
        val generator = KeyPairGenerator.getInstance(EC_ALGORITHM)
        generator.initialize(ECGenParameterSpec(EC_CURVE), secureRandom)
        val pair = generator.generateKeyPair()
        return KeyPairMaterial(
            publicKeyBytes = pair.public.encoded,
            privateKeyBytes = pair.private.encoded
        )
    }

    fun generateRsaKeyPair(): KeyPairMaterial {
        val generator = KeyPairGenerator.getInstance(RSA_ALGORITHM)
        generator.initialize(RSA_KEY_SIZE_BITS, secureRandom)
        val pair = generator.generateKeyPair()
        return KeyPairMaterial(
            publicKeyBytes = pair.public.encoded,
            privateKeyBytes = pair.private.encoded
        )
    }

    fun generateLocalIdentity(userId: String, oneTimePreKeyCount: Int = 5): LocalIdentityKeys {
        val ecIdentity = generateEcKeyPair()
        val rsaIdentity = generateRsaKeyPair()
        val signedPreKey = generateEcKeyPair()
        val signature = signEc(signedPreKey.publicKeyBytes, ecIdentity.privateKeyBytes)
        val oneTimePreKeys = (1..oneTimePreKeyCount).map { id ->
            PreKeyRecord(id = id, keyPair = generateEcKeyPair())
        }
        return LocalIdentityKeys(
            userId = userId,
            ecIdentityKeyPair = ecIdentity,
            rsaIdentityKeyPair = rsaIdentity,
            signedPreKeyId = 1,
            signedPreKeyPair = signedPreKey,
            signedPreKeySignature = signature,
            oneTimePreKeys = oneTimePreKeys
        )
    }

    fun toPublicPreKeyBundle(identity: LocalIdentityKeys, consumeOneTimeKey: Boolean = true): PublicPreKeyBundle {
        val opk = if (consumeOneTimeKey) identity.oneTimePreKeys.firstOrNull() else null
        return PublicPreKeyBundle(
            userId = identity.userId,
            ecIdentityPublicKey = identity.ecIdentityKeyPair.publicKeyBytes,
            rsaPublicKey = identity.rsaIdentityKeyPair.publicKeyBytes,
            signedPreKeyId = identity.signedPreKeyId,
            signedPreKeyPublic = identity.signedPreKeyPair.publicKeyBytes,
            signedPreKeySignature = identity.signedPreKeySignature,
            oneTimePreKeyId = opk?.id,
            oneTimePreKeyPublic = opk?.keyPair?.publicKeyBytes
        )
    }

    fun signEc(data: ByteArray, ecPrivateKeyBytes: ByteArray): ByteArray {
        val signature = Signature.getInstance(EC_SIGN_ALGORITHM)
        signature.initSign(decodeEcPrivateKey(ecPrivateKeyBytes), secureRandom)
        signature.update(data)
        return signature.sign()
    }

    fun verifyEcSignature(data: ByteArray, signatureBytes: ByteArray, ecPublicKeyBytes: ByteArray): Boolean {
        return runCatching {
            val signature = Signature.getInstance(EC_SIGN_ALGORITHM)
            signature.initVerify(decodeEcPublicKey(ecPublicKeyBytes))
            signature.update(data)
            signature.verify(signatureBytes)
        }.getOrDefault(false)
    }

    fun computeEcdhSharedSecret(localPrivateKeyBytes: ByteArray, remotePublicKeyBytes: ByteArray): ByteArray {
        val agreement = KeyAgreement.getInstance(ECDH_ALGORITHM)
        agreement.init(decodeEcPrivateKey(localPrivateKeyBytes))
        agreement.doPhase(decodeEcPublicKey(remotePublicKeyBytes), true)
        return agreement.generateSecret()
    }

    fun rsaWrapKey(secretBytes: ByteArray, rsaPublicKeyBytes: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(RSA_OAEP_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, decodeRsaPublicKey(rsaPublicKeyBytes), secureRandom)
        return cipher.doFinal(secretBytes)
    }

    fun rsaUnwrapKey(wrappedBytes: ByteArray, rsaPrivateKeyBytes: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(RSA_OAEP_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, decodeRsaPrivateKey(rsaPrivateKeyBytes))
        return cipher.doFinal(wrappedBytes)
    }

    /**
     * Initiator side of hybrid X3DH + RSA-3072 key agreement.
     * Verifies responder's signed pre-key signature before deriving the root key.
     */
    fun performInitiatorHandshake(
        localIdentity: LocalIdentityKeys,
        remoteBundle: PublicPreKeyBundle
    ): X3dhInitiatorResult {
        val validSignature = verifyEcSignature(
            data = remoteBundle.signedPreKeyPublic,
            signatureBytes = remoteBundle.signedPreKeySignature,
            ecPublicKeyBytes = remoteBundle.ecIdentityPublicKey
        )
        if (!validSignature) {
            throw SecurityException("Signed pre-key verification failed for user ${remoteBundle.userId}")
        }

        val ephemeralKeyPair = generateEcKeyPair()
        val sessionSalt = ByteArray(32).also { secureRandom.nextBytes(it) }
        val rsaWrappedSalt = rsaWrapKey(sessionSalt, remoteBundle.rsaPublicKey)

        val dh1 = computeEcdhSharedSecret(localIdentity.ecIdentityKeyPair.privateKeyBytes, remoteBundle.signedPreKeyPublic)
        val dh2 = computeEcdhSharedSecret(ephemeralKeyPair.privateKeyBytes, remoteBundle.ecIdentityPublicKey)
        val dh3 = computeEcdhSharedSecret(ephemeralKeyPair.privateKeyBytes, remoteBundle.signedPreKeyPublic)
        val dh4 = remoteBundle.oneTimePreKeyPublic?.let { opk ->
            computeEcdhSharedSecret(ephemeralKeyPair.privateKeyBytes, opk)
        }

        val ikm = concatKeyMaterial(dh1, dh2, dh3, dh4)
        return try {
            val rootKey = HkdfSha256.deriveKey(salt = sessionSalt, ikm = ikm, info = X3DH_INFO, outputLength = 32)
            X3dhInitiatorResult(
                sharedRootKey = rootKey,
                ephemeralKeyPair = ephemeralKeyPair,
                rsaWrappedSessionSalt = rsaWrappedSalt,
                usedOneTimePreKeyId = remoteBundle.oneTimePreKeyId
            )
        } finally {
            HkdfSha256.zeroize(dh1, dh2, dh3, dh4, ikm, sessionSalt)
        }
    }

    /**
     * Responder side of hybrid X3DH + RSA-3072 key agreement.
     */
    fun performResponderHandshake(
        localIdentity: LocalIdentityKeys,
        senderIdentityEcPublicKey: ByteArray,
        senderEphemeralEcPublicKey: ByteArray,
        rsaWrappedSessionSalt: ByteArray,
        usedOneTimePreKeyId: Int?
    ): ByteArray {
        val sessionSalt = rsaUnwrapKey(rsaWrappedSessionSalt, localIdentity.rsaIdentityKeyPair.privateKeyBytes)
        val dh1 = computeEcdhSharedSecret(localIdentity.signedPreKeyPair.privateKeyBytes, senderIdentityEcPublicKey)
        val dh2 = computeEcdhSharedSecret(localIdentity.ecIdentityKeyPair.privateKeyBytes, senderEphemeralEcPublicKey)
        val dh3 = computeEcdhSharedSecret(localIdentity.signedPreKeyPair.privateKeyBytes, senderEphemeralEcPublicKey)
        val dh4 = usedOneTimePreKeyId?.let { id ->
            val opk = localIdentity.oneTimePreKeys.firstOrNull { it.id == id }
                ?: throw SecurityException("One-time pre-key $id not found")
            computeEcdhSharedSecret(opk.keyPair.privateKeyBytes, senderEphemeralEcPublicKey)
        }

        val ikm = concatKeyMaterial(dh1, dh2, dh3, dh4)
        return try {
            HkdfSha256.deriveKey(salt = sessionSalt, ikm = ikm, info = X3DH_INFO, outputLength = 32)
        } finally {
            HkdfSha256.zeroize(dh1, dh2, dh3, dh4, ikm, sessionSalt)
        }
    }

    private fun concatKeyMaterial(
        dh1: ByteArray,
        dh2: ByteArray,
        dh3: ByteArray,
        dh4: ByteArray?
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(X3DH_PREFIX)
        out.write(dh1)
        out.write(dh2)
        out.write(dh3)
        if (dh4 != null) out.write(dh4)
        return out.toByteArray()
    }

    private fun decodeEcPublicKey(bytes: ByteArray): PublicKey =
        KeyFactory.getInstance(EC_ALGORITHM).generatePublic(X509EncodedKeySpec(bytes))

    private fun decodeEcPrivateKey(bytes: ByteArray): PrivateKey =
        KeyFactory.getInstance(EC_ALGORITHM).generatePrivate(PKCS8EncodedKeySpec(bytes))

    private fun decodeRsaPublicKey(bytes: ByteArray): PublicKey =
        KeyFactory.getInstance(RSA_ALGORITHM).generatePublic(X509EncodedKeySpec(bytes))

    private fun decodeRsaPrivateKey(bytes: ByteArray): PrivateKey =
        KeyFactory.getInstance(RSA_ALGORITHM).generatePrivate(PKCS8EncodedKeySpec(bytes))
}
