package com.vaultchat.app.data.remote

import com.vaultchat.app.core.crypto.AesGcmCipher
import com.vaultchat.app.core.crypto.DoubleRatchetEngine
import com.vaultchat.app.core.crypto.EncryptedPayload
import com.vaultchat.app.core.crypto.KeyExchangeManager
import com.vaultchat.app.core.crypto.LocalIdentityKeys
import com.vaultchat.app.core.crypto.PublicPreKeyBundle
import com.vaultchat.app.core.crypto.RatchetHeader
import com.vaultchat.app.core.crypto.RatchetSessionState
import com.vaultchat.app.core.crypto.SkippedKeyId
import com.vaultchat.app.data.remote.dto.DecryptedContentPayloadDto
import com.vaultchat.app.data.remote.dto.EncryptedMessageEnvelopeDto
import com.vaultchat.app.data.remote.dto.ReceiptAckDto
import com.vaultchat.app.data.remote.dto.TypingEventDto
import com.vaultchat.app.domain.model.MessageStatus
import com.vaultchat.app.domain.model.MessageType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * In-process zero-knowledge loopback relay for running VaultChat out-of-the-box without
 * a remote server. Each simulated peer owns its OWN independent EC P-256 + RSA-3072 keys
 * and Double Ratchet state, so every outgoing message and simulated reply goes through
 * real end-to-end encryption, GCM authentication, and PFS key rotation.
 */
class DemoLoopbackTransport(
    private val keyExchangeManager: KeyExchangeManager = KeyExchangeManager(),
    private val doubleRatchetEngine: DoubleRatchetEngine = DoubleRatchetEngine(keyExchangeManager, AesGcmCipher()),
    private val json: Json = Json { ignoreUnknownKeys = true }
) : MessageTransport {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()

    private val _events = MutableSharedFlow<SocketEvent>(extraBufferCapacity = 64)
    override val events: SharedFlow<SocketEvent> = _events.asSharedFlow()

    private val _isConnected = MutableStateFlow(true)
    override val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private val peerIdentities = ConcurrentHashMap<String, LocalIdentityKeys>()
    private val peerSessions = ConcurrentHashMap<String, RatchetSessionState>()
    private val peerSkippedKeys = ConcurrentHashMap<String, Map<SkippedKeyId, ByteArray>>()
    private var localPublicBundle: PublicPreKeyBundle? = null
    private var localUserId: String = "user_local_me"

    fun registerPeerIdentity(identity: LocalIdentityKeys) {
        peerIdentities[identity.userId] = identity
    }

    fun registerLocalPublicBundle(bundle: PublicPreKeyBundle) {
        localUserId = bundle.userId
        localPublicBundle = bundle
    }

    override fun connect(userId: String, authToken: String) {
        localUserId = userId
        _isConnected.value = true
    }

    override fun disconnect() {
        _isConnected.value = false
    }

    override suspend fun sendEncryptedEnvelope(envelope: EncryptedMessageEnvelopeDto): Boolean {
        val peerIdentity = peerIdentities[envelope.recipientId] ?: return true

        // 1. Emit immediate DELIVERED double-grey-tick receipt once relay delivers ciphertext
        scope.launch {
            delay(350)
            _events.emit(
                SocketEvent.ReceiptReceived(
                    ReceiptAckDto(
                        chatId = envelope.chatId,
                        messageId = envelope.messageId,
                        status = MessageStatus.DELIVERED.name,
                        timestamp = System.currentTimeMillis()
                    )
                )
            )

            // 2. Peer decrypts strictly with its own private keys + Double Ratchet
            val decryptedText = runCatching {
                decryptAsPeer(peerIdentity, envelope)
            }.getOrNull()

            // 3. Peer opens chat -> READ blue double-ticks + "is typing..." indicator
            delay(700)
            _events.emit(
                SocketEvent.ReceiptReceived(
                    ReceiptAckDto(
                        chatId = envelope.chatId,
                        messageId = envelope.messageId,
                        status = MessageStatus.READ.name,
                        timestamp = System.currentTimeMillis()
                    )
                )
            )

            _events.emit(
                SocketEvent.TypingChanged(
                    TypingEventDto(chatId = envelope.chatId, userId = peerIdentity.userId, isTyping = true)
                )
            )
            delay(1_400)
            _events.emit(
                SocketEvent.TypingChanged(
                    TypingEventDto(chatId = envelope.chatId, userId = peerIdentity.userId, isTyping = false)
                )
            )

            // 4. Peer crafts a real E2EE reply encrypted with rotated DH ephemeral key
            val replyText = buildSmartReply(envelope.messageType, decryptedText)
            val replyEnvelope = encryptFromPeer(peerIdentity, envelope.chatId, replyText)
            if (replyEnvelope != null) {
                _events.emit(SocketEvent.EncryptedMessageReceived(replyEnvelope))
            }
        }
        return true
    }

    override suspend fun sendTyping(chatId: String, userId: String, isTyping: Boolean) {
        // Real server broadcasts typing state to the peer over WebSocket.
    }

    override suspend fun sendReceipt(receipt: ReceiptAckDto) {
        // Real server relays read/delivered receipt back to the sender.
    }

    /**
     * Generates a genuine encrypted incoming message from a demo peer (used by the
     * "Simulate Encrypted Push" action so users can test notifications + vibration live).
     */
    suspend fun emitSimulatedIncoming(
        chatId: String,
        peerUserId: String,
        text: String? = null
    ): Boolean {
        val peerIdentity = peerIdentities[peerUserId] ?: return false
        val body = text ?: sampleIncomingPrompts.random()
        val envelope = encryptFromPeer(peerIdentity, chatId, body) ?: return false
        _events.emit(SocketEvent.EncryptedMessageReceived(envelope))
        return true
    }

    private suspend fun decryptAsPeer(
        peerIdentity: LocalIdentityKeys,
        envelope: EncryptedMessageEnvelopeDto
    ): String = mutex.withLock {
        val header = RatchetHeader(
            senderEphemeralPublicKey = decodeB64(envelope.senderEphemeralPublicKeyBase64),
            previousChainLength = envelope.previousChainLength,
            messageNumber = envelope.messageNumber,
            dhRatchetStep = envelope.dhRatchetStep,
            usedOneTimePreKeyId = envelope.usedOneTimePreKeyId,
            rsaWrappedSessionSalt = envelope.rsaWrappedSessionSaltBase64?.let(::decodeB64)
        )

        val session = peerSessions[envelope.chatId] ?: run {
            val wrappedSalt = header.rsaWrappedSessionSalt
                ?: error("Missing RSA wrapped salt on demo peer initial packet")
            val sharedRoot = keyExchangeManager.performResponderHandshake(
                localIdentity = peerIdentity,
                senderIdentityEcPublicKey = decodeB64(envelope.senderIdentityEcPublicKeyBase64),
                senderEphemeralEcPublicKey = header.senderEphemeralPublicKey,
                rsaWrappedSessionSalt = wrappedSalt,
                usedOneTimePreKeyId = header.usedOneTimePreKeyId
            )
            doubleRatchetEngine.initResponderSession(
                chatId = envelope.chatId,
                peerUserId = envelope.senderId,
                sharedRootKey = sharedRoot,
                responderSignedPreKeyPair = peerIdentity.signedPreKeyPair
            )
        }

        val payload = EncryptedPayload(
            ciphertext = decodeB64(envelope.ciphertextBase64),
            iv = decodeB64(envelope.ivBase64),
            aad = decodeB64(envelope.aadBase64)
        )
        val result = doubleRatchetEngine.decryptMessage(
            state = session,
            skippedKeys = peerSkippedKeys[envelope.chatId].orEmpty(),
            header = header,
            payload = payload
        )
        peerSessions[envelope.chatId] = result.nextState
        peerSkippedKeys[envelope.chatId] = result.nextSkippedKeys
        val dto = json.decodeFromString<DecryptedContentPayloadDto>(result.plaintext.toString(Charsets.UTF_8))
        result.plaintext.fill(0)
        dto.body
    }

    private suspend fun encryptFromPeer(
        peerIdentity: LocalIdentityKeys,
        chatId: String,
        body: String
    ): EncryptedMessageEnvelopeDto? = mutex.withLock {
        val localBundle = localPublicBundle ?: return@withLock null
        val session = peerSessions[chatId] ?: run {
            val handshake = keyExchangeManager.performInitiatorHandshake(peerIdentity, localBundle)
            doubleRatchetEngine.initInitiatorSession(
                chatId = chatId,
                peerUserId = localUserId,
                sharedRootKey = handshake.sharedRootKey,
                initiatorEphemeralKeyPair = handshake.ephemeralKeyPair,
                responderSignedPreKeyPublic = localBundle.signedPreKeyPublic,
                rsaWrappedSessionSalt = handshake.rsaWrappedSessionSalt,
                usedOneTimePreKeyId = handshake.usedOneTimePreKeyId
            )
        }

        val messageId = "msg_${UUID.randomUUID()}"
        val timestamp = System.currentTimeMillis()
        val plaintext = json.encodeToString(DecryptedContentPayloadDto(body = body))
            .toByteArray(Charsets.UTF_8)
        val result = doubleRatchetEngine.encryptMessage(
            state = session,
            plaintext = plaintext,
            messageId = messageId,
            senderId = peerIdentity.userId,
            recipientId = localUserId,
            timestamp = timestamp
        )
        plaintext.fill(0)
        peerSessions[chatId] = result.nextState

        EncryptedMessageEnvelopeDto(
            messageId = messageId,
            chatId = chatId,
            senderId = peerIdentity.userId,
            recipientId = localUserId,
            timestamp = timestamp,
            messageType = MessageType.TEXT.name,
            ciphertextBase64 = encodeB64(result.payload.ciphertext),
            ivBase64 = encodeB64(result.payload.iv),
            aadBase64 = encodeB64(result.payload.aad),
            senderIdentityEcPublicKeyBase64 = encodeB64(peerIdentity.ecIdentityKeyPair.publicKeyBytes),
            senderEphemeralPublicKeyBase64 = encodeB64(result.header.senderEphemeralPublicKey),
            previousChainLength = result.header.previousChainLength,
            messageNumber = result.header.messageNumber,
            dhRatchetStep = result.header.dhRatchetStep,
            usedOneTimePreKeyId = result.header.usedOneTimePreKeyId,
            rsaWrappedSessionSaltBase64 = result.header.rsaWrappedSessionSalt?.let(::encodeB64)
        )
    }

    private fun buildSmartReply(messageType: String, incomingText: String?): String {
        return when (messageType) {
            MessageType.IMAGE.name -> "Got your encrypted photo — verified the GCM tag locally!"
            MessageType.VOICE_NOTE.name -> "Heard your voice note loud and clear. Keys rotated cleanly."
            else -> when {
                incomingText == null -> "Received your encrypted message."
                incomingText.contains("key", ignoreCase = true) || incomingText.contains("encrypt", ignoreCase = true) ->
                    "Confirmed: Double Ratchet stepped forward and our previous chain key is wiped."
                incomingText.contains("meet", ignoreCase = true) || incomingText.contains("time", ignoreCase = true) ->
                    "Works for me! I'll ping you here once I'm on my way."
                incomingText.contains("hi", ignoreCase = true) || incomingText.contains("hello", ignoreCase = true) ->
                    "Hey! Everything here is AES-256-GCM encrypted with PFS."
                else -> "Received: \"$incomingText\" (decrypted on my device with fresh ratchet key)."
            }
        }
    }

    private fun encodeB64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    private fun decodeB64(value: String): ByteArray = Base64.getDecoder().decode(value)

    companion object {
        private val sampleIncomingPrompts = listOf(
            "Just verified our 60-digit safety number — everything matches!",
            "Sending this over a freshly rotated ephemeral ECDH key.",
            "Did the vibration notification come through on your device?",
            "Heads up, I uploaded the reviewed architecture deck."
        )
    }
}
