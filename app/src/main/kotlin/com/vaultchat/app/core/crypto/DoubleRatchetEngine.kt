package com.vaultchat.app.core.crypto

import java.util.Base64

/**
 * Signal-inspired Double Ratchet engine providing Perfect Forward Secrecy (PFS) and
 * Post-Compromise Security (PCS) via per-message symmetric KDF ratcheting and
 * ephemeral ECDH P-256 DH ratcheting.
 *
 * State transitions are immutable-copy-then-commit so failed/tampered GCM tags never
 * corrupt or advance the active session state.
 */
class DoubleRatchetEngine(
    private val keyExchangeManager: KeyExchangeManager = KeyExchangeManager(),
    private val aesGcmCipher: AesGcmCipher = AesGcmCipher()
) {
    companion object {
        const val MAX_SKIP = 100
        const val MAX_SKIPPED_KEY_CACHE = 256
    }

    fun initInitiatorSession(
        chatId: String,
        peerUserId: String,
        sharedRootKey: ByteArray,
        initiatorEphemeralKeyPair: KeyPairMaterial,
        responderSignedPreKeyPublic: ByteArray,
        rsaWrappedSessionSalt: ByteArray,
        usedOneTimePreKeyId: Int?
    ): RatchetSessionState {
        val dhSecret = keyExchangeManager.computeEcdhSharedSecret(
            localPrivateKeyBytes = initiatorEphemeralKeyPair.privateKeyBytes,
            remotePublicKeyBytes = responderSignedPreKeyPublic
        )
        val (newRootKey, sendingChainKey) = HkdfSha256.kdfRootKey(sharedRootKey, dhSecret)
        HkdfSha256.zeroize(dhSecret)

        return RatchetSessionState(
            chatId = chatId,
            peerUserId = peerUserId,
            rootKey = newRootKey,
            sendingChainKey = sendingChainKey,
            receivingChainKey = null,
            localEphemeralPublicKey = initiatorEphemeralKeyPair.publicKeyBytes.copyOf(),
            localEphemeralPrivateKey = initiatorEphemeralKeyPair.privateKeyBytes.copyOf(),
            remoteEphemeralPublicKey = responderSignedPreKeyPublic.copyOf(),
            sendMessageNumber = 0,
            receiveMessageNumber = 0,
            previousSendCount = 0,
            dhRatchetStep = 1,
            pendingRsaWrappedSalt = rsaWrappedSessionSalt.copyOf(),
            pendingOneTimePreKeyId = usedOneTimePreKeyId,
            isInitiator = true
        )
    }

    fun initResponderSession(
        chatId: String,
        peerUserId: String,
        sharedRootKey: ByteArray,
        responderSignedPreKeyPair: KeyPairMaterial
    ): RatchetSessionState {
        return RatchetSessionState(
            chatId = chatId,
            peerUserId = peerUserId,
            rootKey = sharedRootKey.copyOf(),
            sendingChainKey = null,
            receivingChainKey = null,
            localEphemeralPublicKey = responderSignedPreKeyPair.publicKeyBytes.copyOf(),
            localEphemeralPrivateKey = responderSignedPreKeyPair.privateKeyBytes.copyOf(),
            remoteEphemeralPublicKey = null,
            sendMessageNumber = 0,
            receiveMessageNumber = 0,
            previousSendCount = 0,
            dhRatchetStep = 0,
            isInitiator = false
        )
    }

    fun encryptMessage(
        state: RatchetSessionState,
        plaintext: ByteArray,
        messageId: String,
        senderId: String,
        recipientId: String,
        timestamp: Long
    ): RatchetEncryptResult {
        val currentSendingChain = state.sendingChainKey
            ?: error("Sending chain key not initialized for chat ${state.chatId}")

        val (nextChainKey, messageKey) = HkdfSha256.kdfChainKey(currentSendingChain)
        val header = RatchetHeader(
            senderEphemeralPublicKey = state.localEphemeralPublicKey.copyOf(),
            previousChainLength = state.previousSendCount,
            messageNumber = state.sendMessageNumber,
            dhRatchetStep = state.dhRatchetStep,
            usedOneTimePreKeyId = state.pendingOneTimePreKeyId,
            rsaWrappedSessionSalt = state.pendingRsaWrappedSalt?.copyOf()
        )
        val aad = aesGcmCipher.buildMessageAad(
            chatId = state.chatId,
            messageId = messageId,
            senderId = senderId,
            recipientId = recipientId,
            timestamp = timestamp,
            header = header
        )

        val payload = try {
            aesGcmCipher.encrypt(plaintext, messageKey, aad)
        } finally {
            HkdfSha256.zeroize(messageKey)
        }

        val updatedState = state.copy(
            sendingChainKey = nextChainKey,
            sendMessageNumber = state.sendMessageNumber + 1,
            // Only attach X3DH RSA bootstrap metadata on the very first outgoing packet
            pendingRsaWrappedSalt = null,
            pendingOneTimePreKeyId = null
        )

        return RatchetEncryptResult(
            nextState = updatedState,
            header = header,
            payload = payload
        )
    }

    fun decryptMessage(
        state: RatchetSessionState,
        skippedKeys: Map<SkippedKeyId, ByteArray>,
        header: RatchetHeader,
        payload: EncryptedPayload
    ): RatchetDecryptResult {
        val skippedId = SkippedKeyId(header.ephemeralKeyBase64(), header.messageNumber)
        val cachedKey = skippedKeys[skippedId]
        if (cachedKey != null) {
            val plaintext = aesGcmCipher.decrypt(payload, cachedKey)
            val remainingSkipped = skippedKeys.toMutableMap().apply { remove(skippedId) }
            HkdfSha256.zeroize(cachedKey)
            return RatchetDecryptResult(
                nextState = state,
                nextSkippedKeys = remainingSkipped,
                plaintext = plaintext,
                consumedSkippedKey = skippedId
            )
        }

        var workingRootKey = state.rootKey.copyOf()
        var workingSendingChain = state.sendingChainKey?.copyOf()
        var workingReceivingChain = state.receivingChainKey?.copyOf()
        var workingLocalPub = state.localEphemeralPublicKey.copyOf()
        var workingLocalPriv = state.localEphemeralPrivateKey.copyOf()
        var workingRemotePub = state.remoteEphemeralPublicKey?.copyOf()
        var workingSendN = state.sendMessageNumber
        var workingRecvN = state.receiveMessageNumber
        var workingPrevSend = state.previousSendCount
        var workingDhStep = state.dhRatchetStep
        val workingSkipped = skippedKeys.mapValues { it.value.copyOf() }.toMutableMap()

        val remoteChanged = workingRemotePub == null ||
            !header.senderEphemeralPublicKey.contentEquals(workingRemotePub)

        if (remoteChanged) {
            // Preserve keys for any delayed packets from the previous receiving chain
            if (workingReceivingChain != null && workingRemotePub != null) {
                workingReceivingChain = skipMessageKeys(
                    chainKey = workingReceivingChain,
                    remotePubKey = workingRemotePub,
                    fromIndex = workingRecvN,
                    untilIndex = header.previousChainLength,
                    skippedMap = workingSkipped
                )
            }

            // DH ratchet step 1: derive new receiving chain with sender's fresh ephemeral key
            workingPrevSend = workingSendN
            workingSendN = 0
            workingRecvN = 0
            workingRemotePub = header.senderEphemeralPublicKey.copyOf()

            val dhRecv = keyExchangeManager.computeEcdhSharedSecret(workingLocalPriv, workingRemotePub)
            val (rootAfterRecv, nextRecvChain) = HkdfSha256.kdfRootKey(workingRootKey, dhRecv)
            HkdfSha256.zeroize(dhRecv)
            workingRootKey = rootAfterRecv
            workingReceivingChain = nextRecvChain

            // DH ratchet step 2: rotate our own ephemeral keypair for post-compromise security
            val freshLocalEphemeral = keyExchangeManager.generateEcKeyPair()
            val dhSend = keyExchangeManager.computeEcdhSharedSecret(
                freshLocalEphemeral.privateKeyBytes,
                workingRemotePub
            )
            val (rootAfterSend, nextSendChain) = HkdfSha256.kdfRootKey(workingRootKey, dhSend)
            HkdfSha256.zeroize(dhSend)

            workingRootKey = rootAfterSend
            workingSendingChain = nextSendChain
            workingLocalPub = freshLocalEphemeral.publicKeyBytes
            workingLocalPriv = freshLocalEphemeral.privateKeyBytes
            workingDhStep += 1
        }

        val recvChain = workingReceivingChain
            ?: throw SecurityException("Receiving chain key unavailable for chat ${state.chatId}")

        val alignedRecvChain = skipMessageKeys(
            chainKey = recvChain,
            remotePubKey = workingRemotePub!!,
            fromIndex = workingRecvN,
            untilIndex = header.messageNumber,
            skippedMap = workingSkipped
        )

        val (finalRecvChain, messageKey) = HkdfSha256.kdfChainKey(alignedRecvChain)
        val plaintext = try {
            // Will throw AEADBadTagException if ciphertext, IV, or AAD was tampered with
            aesGcmCipher.decrypt(payload, messageKey)
        } finally {
            HkdfSha256.zeroize(messageKey)
        }

        trimSkippedKeyCache(workingSkipped)

        // Commit state updates only after authenticated decryption succeeds
        val nextState = state.copy(
            rootKey = workingRootKey,
            sendingChainKey = workingSendingChain,
            receivingChainKey = finalRecvChain,
            localEphemeralPublicKey = workingLocalPub,
            localEphemeralPrivateKey = workingLocalPriv,
            remoteEphemeralPublicKey = workingRemotePub,
            sendMessageNumber = workingSendN,
            receiveMessageNumber = header.messageNumber + 1,
            previousSendCount = workingPrevSend,
            dhRatchetStep = workingDhStep
        )

        return RatchetDecryptResult(
            nextState = nextState,
            nextSkippedKeys = workingSkipped,
            plaintext = plaintext
        )
    }

    private fun skipMessageKeys(
        chainKey: ByteArray,
        remotePubKey: ByteArray,
        fromIndex: Int,
        untilIndex: Int,
        skippedMap: MutableMap<SkippedKeyId, ByteArray>
    ): ByteArray {
        if (untilIndex < fromIndex) {
            throw SecurityException("Message number $untilIndex precedes chain cursor $fromIndex")
        }
        val gap = untilIndex - fromIndex
        if (gap > MAX_SKIP) {
            throw SecurityException("Refusing to skip $gap messages (limit $MAX_SKIP)")
        }
        var current = chainKey
        val pubBase64 = Base64.getEncoder().encodeToString(remotePubKey)
        for (index in fromIndex until untilIndex) {
            val (nextChain, mk) = HkdfSha256.kdfChainKey(current)
            skippedMap[SkippedKeyId(pubBase64, index)] = mk
            current = nextChain
        }
        return current
    }

    private fun trimSkippedKeyCache(cache: MutableMap<SkippedKeyId, ByteArray>) {
        val iterator = cache.entries.iterator()
        while (cache.size > MAX_SKIPPED_KEY_CACHE && iterator.hasNext()) {
            val entry = iterator.next()
            HkdfSha256.zeroize(entry.value)
            iterator.remove()
        }
    }
}
