package com.vaultchat.app.data.repository

import com.vaultchat.app.core.crypto.AesGcmCipher
import com.vaultchat.app.core.crypto.DoubleRatchetEngine
import com.vaultchat.app.core.crypto.EncryptedPayload
import com.vaultchat.app.core.crypto.KeyExchangeManager
import com.vaultchat.app.core.crypto.KeyPairMaterial
import com.vaultchat.app.core.crypto.LocalIdentityKeys
import com.vaultchat.app.core.crypto.MasterKeyProvider
import com.vaultchat.app.core.crypto.PreKeyRecord
import com.vaultchat.app.core.crypto.PublicPreKeyBundle
import com.vaultchat.app.core.crypto.RatchetHeader
import com.vaultchat.app.core.crypto.RatchetSessionState
import com.vaultchat.app.core.crypto.SafetyNumberGenerator
import com.vaultchat.app.core.crypto.SealedData
import com.vaultchat.app.core.crypto.SkippedKeyId
import com.vaultchat.app.data.local.dao.CryptoSessionDao
import com.vaultchat.app.data.local.dao.UserDao
import com.vaultchat.app.data.local.entity.LocalIdentityEntity
import com.vaultchat.app.data.local.entity.RatchetSessionEntity
import com.vaultchat.app.data.local.entity.SkippedKeyEntity
import com.vaultchat.app.data.remote.dto.DecryptedContentPayloadDto
import com.vaultchat.app.data.remote.dto.EncryptedMessageEnvelopeDto
import com.vaultchat.app.domain.model.EncryptionSessionInfo
import com.vaultchat.app.domain.model.MessageType
import com.vaultchat.app.domain.repository.EncryptionRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Base64

@Serializable
private data class SerializedKeyPair(val pub: String, val priv: String)

@Serializable
private data class SerializedPreKey(val id: Int, val pair: SerializedKeyPair)

@Serializable
private data class SerializedIdentity(
    val userId: String,
    val ecIdentity: SerializedKeyPair,
    val rsaIdentity: SerializedKeyPair,
    val signedPreKeyId: Int,
    val signedPreKey: SerializedKeyPair,
    val signedPreKeySignature: String,
    val oneTimePreKeys: List<SerializedPreKey>
)

@Serializable
private data class SerializedRatchetState(
    val chatId: String,
    val peerUserId: String,
    val rootKey: String,
    val sendingChainKey: String?,
    val receivingChainKey: String?,
    val localEphemeralPublicKey: String,
    val localEphemeralPrivateKey: String,
    val remoteEphemeralPublicKey: String?,
    val sendMessageNumber: Int,
    val receiveMessageNumber: Int,
    val previousSendCount: Int,
    val dhRatchetStep: Int,
    val keyExchangeMode: String,
    val pendingRsaWrappedSalt: String?,
    val pendingOneTimePreKeyId: Int?,
    val isInitiator: Boolean
)

/**
 * Orchestrates device-side AES-256-GCM encryption, hybrid X3DH (ECDH P-256 + RSA-3072-OAEP)
 * handshake, Double Ratchet PFS rotation, and AndroidKeyStore-sealed persistence of key state.
 */
class EncryptionRepositoryImpl(
    private val cryptoSessionDao: CryptoSessionDao,
    private val userDao: UserDao,
    private val masterKeyProvider: MasterKeyProvider,
    private val keyExchangeManager: KeyExchangeManager = KeyExchangeManager(),
    private val doubleRatchetEngine: DoubleRatchetEngine = DoubleRatchetEngine(keyExchangeManager, AesGcmCipher()),
    private val json: Json = Json { ignoreUnknownKeys = true }
) : EncryptionRepository {

    private val mutex = Mutex()
    private var cachedIdentity: LocalIdentityKeys? = null

    override suspend fun getOrCreateLocalIdentity(userId: String): LocalIdentityKeys = mutex.withLock {
        cachedIdentity?.let { return@withLock it }
        withContext(Dispatchers.Default) {
            val existing = cryptoSessionDao.getLocalIdentity()
            if (existing != null) {
                val decoded = deserializeIdentity(
                    masterKeyProvider.unseal(
                        SealedData(existing.sealedIdentityCiphertext, existing.sealedIdentityIv)
                    )
                )
                cachedIdentity = decoded
                return@withContext decoded
            }

            val generated = keyExchangeManager.generateLocalIdentity(userId, oneTimePreKeyCount = 8)
            val sealed = masterKeyProvider.seal(serializeIdentity(generated))
            cryptoSessionDao.upsertLocalIdentity(
                LocalIdentityEntity(
                    userId = generated.userId,
                    sealedIdentityCiphertext = sealed.ciphertext,
                    sealedIdentityIv = sealed.iv,
                    createdAt = System.currentTimeMillis()
                )
            )
            cachedIdentity = generated
            generated
        }
    }

    override suspend fun getLocalPublicPreKeyBundle(): PublicPreKeyBundle {
        val identity = getOrCreateLocalIdentity()
        return keyExchangeManager.toPublicPreKeyBundle(identity, consumeOneTimeKey = false)
    }

    override suspend fun encryptOutgoingMessage(
        chatId: String,
        messageId: String,
        recipientId: String,
        recipientBundle: PublicPreKeyBundle,
        type: MessageType,
        payload: DecryptedContentPayloadDto,
        timestamp: Long
    ): EncryptedMessageEnvelopeDto = mutex.withLock {
        val localIdentity = cachedIdentity ?: loadOrCreateIdentityUnlocked()
        val session = loadSessionUnlocked(chatId) ?: run {
            val handshake = keyExchangeManager.performInitiatorHandshake(localIdentity, recipientBundle)
            doubleRatchetEngine.initInitiatorSession(
                chatId = chatId,
                peerUserId = recipientId,
                sharedRootKey = handshake.sharedRootKey,
                initiatorEphemeralKeyPair = handshake.ephemeralKeyPair,
                responderSignedPreKeyPublic = recipientBundle.signedPreKeyPublic,
                rsaWrappedSessionSalt = handshake.rsaWrappedSessionSalt,
                usedOneTimePreKeyId = handshake.usedOneTimePreKeyId
            )
        }

        val plaintextBytes = json.encodeToString(payload).toByteArray(Charsets.UTF_8)
        val result = try {
            doubleRatchetEngine.encryptMessage(
                state = session,
                plaintext = plaintextBytes,
                messageId = messageId,
                senderId = localIdentity.userId,
                recipientId = recipientId,
                timestamp = timestamp
            )
        } finally {
            plaintextBytes.fill(0)
        }

        saveSessionUnlocked(result.nextState)

        EncryptedMessageEnvelopeDto(
            messageId = messageId,
            chatId = chatId,
            senderId = localIdentity.userId,
            recipientId = recipientId,
            timestamp = timestamp,
            messageType = type.name,
            ciphertextBase64 = encodeB64(result.payload.ciphertext),
            ivBase64 = encodeB64(result.payload.iv),
            aadBase64 = encodeB64(result.payload.aad),
            senderIdentityEcPublicKeyBase64 = encodeB64(localIdentity.ecIdentityKeyPair.publicKeyBytes),
            senderEphemeralPublicKeyBase64 = encodeB64(result.header.senderEphemeralPublicKey),
            previousChainLength = result.header.previousChainLength,
            messageNumber = result.header.messageNumber,
            dhRatchetStep = result.header.dhRatchetStep,
            usedOneTimePreKeyId = result.header.usedOneTimePreKeyId,
            rsaWrappedSessionSaltBase64 = result.header.rsaWrappedSessionSalt?.let(::encodeB64)
        )
    }

    override suspend fun decryptIncomingEnvelope(
        envelope: EncryptedMessageEnvelopeDto
    ): DecryptedContentPayloadDto = mutex.withLock {
        val localIdentity = cachedIdentity ?: loadOrCreateIdentityUnlocked()
        val header = RatchetHeader(
            senderEphemeralPublicKey = decodeB64(envelope.senderEphemeralPublicKeyBase64),
            previousChainLength = envelope.previousChainLength,
            messageNumber = envelope.messageNumber,
            dhRatchetStep = envelope.dhRatchetStep,
            usedOneTimePreKeyId = envelope.usedOneTimePreKeyId,
            rsaWrappedSessionSalt = envelope.rsaWrappedSessionSaltBase64?.let(::decodeB64)
        )

        val session = loadSessionUnlocked(envelope.chatId) ?: run {
            val wrappedSalt = header.rsaWrappedSessionSalt
                ?: throw SecurityException("Missing RSA-3072 wrapped session salt for initial X3DH handshake")
            val sharedRoot = keyExchangeManager.performResponderHandshake(
                localIdentity = localIdentity,
                senderIdentityEcPublicKey = decodeB64(envelope.senderIdentityEcPublicKeyBase64),
                senderEphemeralEcPublicKey = header.senderEphemeralPublicKey,
                rsaWrappedSessionSalt = wrappedSalt,
                usedOneTimePreKeyId = header.usedOneTimePreKeyId
            )
            doubleRatchetEngine.initResponderSession(
                chatId = envelope.chatId,
                peerUserId = envelope.senderId,
                sharedRootKey = sharedRoot,
                responderSignedPreKeyPair = localIdentity.signedPreKeyPair
            )
        }

        val skippedKeys = loadSkippedKeysUnlocked(envelope.chatId)
        val payload = EncryptedPayload(
            ciphertext = decodeB64(envelope.ciphertextBase64),
            iv = decodeB64(envelope.ivBase64),
            aad = decodeB64(envelope.aadBase64)
        )

        val result = doubleRatchetEngine.decryptMessage(
            state = session,
            skippedKeys = skippedKeys,
            header = header,
            payload = payload
        )

        saveSessionUnlocked(result.nextState)
        persistSkippedKeysDiff(envelope.chatId, skippedKeys.keys, result.nextSkippedKeys)

        val plaintextJson = result.plaintext.toString(Charsets.UTF_8)
        result.plaintext.fill(0)
        json.decodeFromString(plaintextJson)
    }

    override suspend fun getSessionInfo(
        chatId: String,
        peerUserId: String,
        peerName: String
    ): EncryptionSessionInfo = mutex.withLock {
        val local = cachedIdentity ?: loadOrCreateIdentityUnlocked()
        val peer = userDao.getUserById(peerUserId)
        val session = loadSessionUnlocked(chatId)
        val peerEc = peer?.ecIdentityPublicKeyBase64?.takeIf { it.isNotEmpty() }?.let(::decodeB64)
            ?: ByteArray(0)
        val peerRsa = peer?.rsaPublicKeyBase64?.takeIf { it.isNotEmpty() }?.let(::decodeB64)
            ?: ByteArray(0)

        val safetyNumber = peer?.safetyNumber?.ifEmpty {
            SafetyNumberGenerator.generate(
                localUserId = local.userId,
                localEcPublicKey = local.ecIdentityKeyPair.publicKeyBytes,
                localRsaPublicKey = local.rsaIdentityKeyPair.publicKeyBytes,
                peerUserId = peerUserId,
                peerEcPublicKey = peerEc,
                peerRsaPublicKey = peerRsa
            )
        } ?: "Pending key exchange"

        EncryptionSessionInfo(
            chatId = chatId,
            peerName = peerName,
            safetyNumber = safetyNumber,
            localFingerprintHex = SafetyNumberGenerator.shortHexFingerprint(local.ecIdentityKeyPair.publicKeyBytes),
            peerEcFingerprintHex = if (peerEc.isNotEmpty()) SafetyNumberGenerator.shortHexFingerprint(peerEc) else "Pending",
            peerRsaFingerprintHex = if (peerRsa.isNotEmpty()) SafetyNumberGenerator.shortHexFingerprint(peerRsa) else "Pending",
            dhRatchetStep = session?.dhRatchetStep ?: 0,
            messagesSentInChain = session?.sendMessageNumber ?: 0,
            messagesReceivedInChain = session?.receiveMessageNumber ?: 0,
            isVerified = peer?.isVerified ?: false
        )
    }

    override suspend fun clearSkippedKeys(chatId: String) = mutex.withLock {
        cryptoSessionDao.deleteSkippedKeysForChat(chatId)
    }

    override fun sealForStorage(bytes: ByteArray): Pair<ByteArray, ByteArray> {
        val sealed = masterKeyProvider.seal(bytes)
        return sealed.ciphertext to sealed.iv
    }

    override fun unsealFromStorage(ciphertext: ByteArray, iv: ByteArray): ByteArray {
        if (ciphertext.isEmpty() || iv.isEmpty()) return ByteArray(0)
        return masterKeyProvider.unseal(SealedData(ciphertext, iv))
    }

    private suspend fun loadOrCreateIdentityUnlocked(): LocalIdentityKeys {
        val existing = cryptoSessionDao.getLocalIdentity()
        if (existing != null) {
            return deserializeIdentity(
                masterKeyProvider.unseal(SealedData(existing.sealedIdentityCiphertext, existing.sealedIdentityIv))
            ).also { cachedIdentity = it }
        }
        val generated = withContext(Dispatchers.Default) {
            keyExchangeManager.generateLocalIdentity(EncryptionRepository.LOCAL_USER_ID, oneTimePreKeyCount = 8)
        }
        val sealed = masterKeyProvider.seal(serializeIdentity(generated))
        cryptoSessionDao.upsertLocalIdentity(
            LocalIdentityEntity(
                userId = generated.userId,
                sealedIdentityCiphertext = sealed.ciphertext,
                sealedIdentityIv = sealed.iv,
                createdAt = System.currentTimeMillis()
            )
        )
        cachedIdentity = generated
        return generated
    }

    private suspend fun loadSessionUnlocked(chatId: String): RatchetSessionState? {
        val entity = cryptoSessionDao.getSession(chatId) ?: return null
        val bytes = masterKeyProvider.unseal(SealedData(entity.sealedStateCiphertext, entity.sealedStateIv))
        val serialized = json.decodeFromString<SerializedRatchetState>(bytes.toString(Charsets.UTF_8))
        return RatchetSessionState(
            chatId = serialized.chatId,
            peerUserId = serialized.peerUserId,
            rootKey = decodeB64(serialized.rootKey),
            sendingChainKey = serialized.sendingChainKey?.let(::decodeB64),
            receivingChainKey = serialized.receivingChainKey?.let(::decodeB64),
            localEphemeralPublicKey = decodeB64(serialized.localEphemeralPublicKey),
            localEphemeralPrivateKey = decodeB64(serialized.localEphemeralPrivateKey),
            remoteEphemeralPublicKey = serialized.remoteEphemeralPublicKey?.let(::decodeB64),
            sendMessageNumber = serialized.sendMessageNumber,
            receiveMessageNumber = serialized.receiveMessageNumber,
            previousSendCount = serialized.previousSendCount,
            dhRatchetStep = serialized.dhRatchetStep,
            keyExchangeMode = serialized.keyExchangeMode,
            pendingRsaWrappedSalt = serialized.pendingRsaWrappedSalt?.let(::decodeB64),
            pendingOneTimePreKeyId = serialized.pendingOneTimePreKeyId,
            isInitiator = serialized.isInitiator
        )
    }

    private suspend fun saveSessionUnlocked(state: RatchetSessionState) {
        val serialized = SerializedRatchetState(
            chatId = state.chatId,
            peerUserId = state.peerUserId,
            rootKey = encodeB64(state.rootKey),
            sendingChainKey = state.sendingChainKey?.let(::encodeB64),
            receivingChainKey = state.receivingChainKey?.let(::encodeB64),
            localEphemeralPublicKey = encodeB64(state.localEphemeralPublicKey),
            localEphemeralPrivateKey = encodeB64(state.localEphemeralPrivateKey),
            remoteEphemeralPublicKey = state.remoteEphemeralPublicKey?.let(::encodeB64),
            sendMessageNumber = state.sendMessageNumber,
            receiveMessageNumber = state.receiveMessageNumber,
            previousSendCount = state.previousSendCount,
            dhRatchetStep = state.dhRatchetStep,
            keyExchangeMode = state.keyExchangeMode,
            pendingRsaWrappedSalt = state.pendingRsaWrappedSalt?.let(::encodeB64),
            pendingOneTimePreKeyId = state.pendingOneTimePreKeyId,
            isInitiator = state.isInitiator
        )
        val raw = json.encodeToString(serialized).toByteArray(Charsets.UTF_8)
        val sealed = masterKeyProvider.seal(raw)
        raw.fill(0)
        cryptoSessionDao.upsertSession(
            RatchetSessionEntity(
                chatId = state.chatId,
                peerUserId = state.peerUserId,
                sealedStateCiphertext = sealed.ciphertext,
                sealedStateIv = sealed.iv,
                dhRatchetStep = state.dhRatchetStep,
                sendMessageNumber = state.sendMessageNumber,
                receiveMessageNumber = state.receiveMessageNumber,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    private suspend fun loadSkippedKeysUnlocked(chatId: String): Map<SkippedKeyId, ByteArray> {
        return cryptoSessionDao.getSkippedKeysForChat(chatId).associate { entity ->
            val key = masterKeyProvider.unseal(SealedData(entity.sealedKeyCiphertext, entity.sealedKeyIv))
            SkippedKeyId(entity.ephemeralPubBase64, entity.messageNumber) to key
        }
    }

    private suspend fun persistSkippedKeysDiff(
        chatId: String,
        previousKeys: Set<SkippedKeyId>,
        nextKeys: Map<SkippedKeyId, ByteArray>
    ) {
        val removed = previousKeys - nextKeys.keys
        removed.forEach { id ->
            cryptoSessionDao.deleteSkippedKey(chatId, id.ephemeralPublicKeyBase64, id.messageNumber)
        }
        val added = nextKeys.filterKeys { it !in previousKeys }
        if (added.isNotEmpty()) {
            val now = System.currentTimeMillis()
            val entities = added.map { (id, keyBytes) ->
                val sealed = masterKeyProvider.seal(keyBytes)
                SkippedKeyEntity(
                    chatId = chatId,
                    ephemeralPubBase64 = id.ephemeralPublicKeyBase64,
                    messageNumber = id.messageNumber,
                    sealedKeyCiphertext = sealed.ciphertext,
                    sealedKeyIv = sealed.iv,
                    createdAt = now
                )
            }
            cryptoSessionDao.upsertSkippedKeys(entities)
        }
    }

    private fun serializeIdentity(identity: LocalIdentityKeys): ByteArray {
        val dto = SerializedIdentity(
            userId = identity.userId,
            ecIdentity = SerializedKeyPair(
                encodeB64(identity.ecIdentityKeyPair.publicKeyBytes),
                encodeB64(identity.ecIdentityKeyPair.privateKeyBytes)
            ),
            rsaIdentity = SerializedKeyPair(
                encodeB64(identity.rsaIdentityKeyPair.publicKeyBytes),
                encodeB64(identity.rsaIdentityKeyPair.privateKeyBytes)
            ),
            signedPreKeyId = identity.signedPreKeyId,
            signedPreKey = SerializedKeyPair(
                encodeB64(identity.signedPreKeyPair.publicKeyBytes),
                encodeB64(identity.signedPreKeyPair.privateKeyBytes)
            ),
            signedPreKeySignature = encodeB64(identity.signedPreKeySignature),
            oneTimePreKeys = identity.oneTimePreKeys.map { record ->
                SerializedPreKey(
                    id = record.id,
                    pair = SerializedKeyPair(
                        encodeB64(record.keyPair.publicKeyBytes),
                        encodeB64(record.keyPair.privateKeyBytes)
                    )
                )
            }
        )
        return json.encodeToString(dto).toByteArray(Charsets.UTF_8)
    }

    private fun deserializeIdentity(bytes: ByteArray): LocalIdentityKeys {
        val dto = json.decodeFromString<SerializedIdentity>(bytes.toString(Charsets.UTF_8))
        return LocalIdentityKeys(
            userId = dto.userId,
            ecIdentityKeyPair = KeyPairMaterial(decodeB64(dto.ecIdentity.pub), decodeB64(dto.ecIdentity.priv)),
            rsaIdentityKeyPair = KeyPairMaterial(decodeB64(dto.rsaIdentity.pub), decodeB64(dto.rsaIdentity.priv)),
            signedPreKeyId = dto.signedPreKeyId,
            signedPreKeyPair = KeyPairMaterial(decodeB64(dto.signedPreKey.pub), decodeB64(dto.signedPreKey.priv)),
            signedPreKeySignature = decodeB64(dto.signedPreKeySignature),
            oneTimePreKeys = dto.oneTimePreKeys.map { record ->
                PreKeyRecord(
                    id = record.id,
                    keyPair = KeyPairMaterial(decodeB64(record.pair.pub), decodeB64(record.pair.priv))
                )
            }
        )
    }

    private fun encodeB64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    private fun decodeB64(value: String): ByteArray {
        val cleaned = value.trim()
        if (cleaned.isEmpty()) return ByteArray(0)
        return runCatching {
            val isUrlSafe = cleaned.contains('_') || cleaned.contains('-')
            if (isUrlSafe) {
                Base64.getUrlDecoder().decode(cleaned)
            } else {
                Base64.getDecoder().decode(cleaned)
            }
        }.recoverCatching {
            val normalized = cleaned.replace('-', '+').replace('_', '/')
            val padded = normalized.padEnd((normalized.length + 3) / 4 * 4, '=')
            Base64.getDecoder().decode(padded)
        }.getOrDefault(ByteArray(0))
    }
}
