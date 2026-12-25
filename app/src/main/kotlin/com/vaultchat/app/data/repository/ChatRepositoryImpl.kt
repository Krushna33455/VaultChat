package com.vaultchat.app.data.repository

import androidx.room.withTransaction
import com.vaultchat.app.core.crypto.RatchetSessionState
import com.vaultchat.app.core.invite.InviteLinkManager
import com.vaultchat.app.core.invite.InviteWireInnerPacket
import com.vaultchat.app.core.media.EncryptedMediaStore
import com.vaultchat.app.core.notification.MessageAlertNotifier
import com.vaultchat.app.data.local.VaultChatDatabase
import com.vaultchat.app.data.local.dao.ChatDao
import com.vaultchat.app.data.local.dao.MessageDao
import com.vaultchat.app.data.local.dao.UserDao
import com.vaultchat.app.data.local.entity.ChatEntity
import com.vaultchat.app.data.local.entity.MessageEntity
import com.vaultchat.app.data.local.entity.UserEntity
import com.vaultchat.app.data.mapper.toDomain
import com.vaultchat.app.data.remote.DemoLoopbackTransport
import com.vaultchat.app.data.remote.InviteRelayClient
import com.vaultchat.app.data.remote.MessageTransport
import com.vaultchat.app.data.remote.RelayIncomingFrame
import com.vaultchat.app.data.remote.SocketEvent
import com.vaultchat.app.data.remote.dto.DecryptedContentPayloadDto
import com.vaultchat.app.data.remote.dto.EncryptedMessageEnvelopeDto
import com.vaultchat.app.data.remote.dto.ReceiptAckDto
import com.vaultchat.app.data.seed.DemoDataSeeder
import com.vaultchat.app.domain.model.Chat
import com.vaultchat.app.domain.model.Message
import com.vaultchat.app.domain.model.MessageStatus
import com.vaultchat.app.domain.model.MessageType
import com.vaultchat.app.domain.repository.ChatRepository
import com.vaultchat.app.domain.repository.EncryptionRepository
import com.vaultchat.app.domain.repository.UserRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Single source of truth for chats and encrypted messages — supports BOTH:
 * 1) Real-time 2-phone Invite-Link E2EE chats over an opaque zero-knowledge relay (`InviteLinkManager` + `InviteRelayClient`).
 * 2) Built-in local demo / backend Double Ratchet X3DH conversations.
 */
class ChatRepositoryImpl(
    private val database: VaultChatDatabase,
    private val chatDao: ChatDao,
    private val messageDao: MessageDao,
    private val userDao: UserDao,
    private val encryptionRepository: EncryptionRepository,
    private val userRepository: UserRepository,
    private val mediaStore: EncryptedMediaStore,
    private val transport: MessageTransport,
    private val notifier: MessageAlertNotifier,
    private val demoSeeder: DemoDataSeeder? = null,
    private val inviteLinkManager: InviteLinkManager? = null,
    private val inviteRelayClient: InviteRelayClient? = null
) : ChatRepository {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initMutex = Mutex()
    private var initialized = false
    private val processedInviteMsgIds = ConcurrentHashMap.newKeySet<String>()

    init {
        scope.launch {
            transport.events.collect { event ->
                when (event) {
                    is SocketEvent.EncryptedMessageReceived -> {
                        runCatching { processIncomingEnvelope(event.envelope, notifyUser = true) }
                    }
                    is SocketEvent.ReceiptReceived -> {
                        val status = runCatching { MessageStatus.valueOf(event.receipt.status) }
                            .getOrNull() ?: return@collect
                        updateMessageStatus(event.receipt.messageId, status)
                    }
                    is SocketEvent.TypingChanged -> {
                        userRepository.setTypingStatus(event.event.userId, event.event.isTyping)
                    }
                    is SocketEvent.PresenceChanged -> {
                        userRepository.setPresence(
                            userId = event.userId,
                            isOnline = event.isOnline,
                            lastSeenAt = event.lastSeenAt
                        )
                    }
                }
            }
        }

        inviteRelayClient?.let { relay ->
            scope.launch {
                relay.incoming.collect { frame ->
                    runCatching { handleIncomingInviteFrame(frame) }
                }
            }
        }
    }

    override suspend fun ensureInitialized() = initMutex.withLock {
        if (initialized) return@withLock
        // Subscribe to all persisted invite rooms immediately so offline messages arrive fast
        inviteLinkManager?.getAllRooms()?.forEach { room ->
            inviteRelayClient?.ensureSubscribed(room.topic)
        }
        runCatching {
            val localIdentity = encryptionRepository.getOrCreateLocalIdentity()
            val localBundle = encryptionRepository.getLocalPublicPreKeyBundle()
            (transport as? DemoLoopbackTransport)?.registerLocalPublicBundle(localBundle)
            demoSeeder?.seedIfNeeded(localIdentity, transport as? DemoLoopbackTransport)
            transport.connect(localIdentity.userId)
        }
        initialized = true
    }

    override fun observeChats(): Flow<List<Chat>> =
        chatDao.observeChatsWithPeers().map { rows ->
            rows.map { row ->
                val preview = unsealPreview(
                    row.chat.encryptedPreviewCiphertext,
                    row.chat.encryptedPreviewIv
                )
                row.toDomain(
                    decryptedPreview = preview,
                    messageCount = if (preview.isNotEmpty() || row.chat.lastMessageType != null) 1 else 0
                )
            }
        }

    override fun observeChat(chatId: String): Flow<Chat?> =
        chatDao.observeChatWithPeer(chatId).map { row ->
            row?.let {
                val preview = unsealPreview(
                    it.chat.encryptedPreviewCiphertext,
                    it.chat.encryptedPreviewIv
                )
                it.toDomain(
                    decryptedPreview = preview,
                    messageCount = messageDao.countMessagesForChat(chatId)
                )
            }
        }

    override fun observeMessages(chatId: String): Flow<List<Message>> =
        messageDao.observeMessagesByChat(chatId).map { entities ->
            entities.map { entity ->
                val plaintext = runCatching {
                    encryptionRepository.unsealFromStorage(
                        entity.sealedContentCiphertext,
                        entity.sealedContentIv
                    ).toString(Charsets.UTF_8)
                }.getOrDefault("[Unable to decrypt]")

                val mediaFile = entity.encryptedMediaFileName?.let { mediaStore.resolveFile(it)?.name }
                entity.toDomain(
                    decryptedContent = plaintext,
                    resolvedMediaPath = mediaFile
                )
            }
        }

    override suspend fun getOrCreateChatWithUser(peerUserId: String): Chat {
        val existing = chatDao.getChatByPeerId(peerUserId)
        if (existing != null) {
            val peer = userDao.getUserById(peerUserId) ?: error("User $peerUserId not found")
            val preview = unsealPreview(existing.encryptedPreviewCiphertext, existing.encryptedPreviewIv)
            return Chat(
                id = existing.id,
                peerUser = peer.toDomain(),
                lastMessagePreview = preview,
                lastMessageTimestamp = existing.lastMessageTimestamp,
                lastMessageSenderId = existing.lastMessageSenderId,
                lastMessageType = existing.lastMessageType?.let { MessageType.valueOf(it) },
                lastMessageStatus = existing.lastMessageStatus?.let { MessageStatus.valueOf(it) },
                unreadCount = existing.unreadCount,
                isArchived = existing.isArchived,
                isMuted = existing.isMuted,
                isPinned = existing.isPinned,
                draftText = existing.draftText
            )
        }

        val chatId = "chat_${peerUserId}"
        val entity = ChatEntity(
            id = chatId,
            peerUserId = peerUserId,
            encryptedPreviewCiphertext = ByteArray(0),
            encryptedPreviewIv = ByteArray(0),
            lastMessageTimestamp = System.currentTimeMillis(),
            lastMessageSenderId = null,
            lastMessageType = null,
            lastMessageStatus = null,
            unreadCount = 0,
            isArchived = false,
            isMuted = false,
            isPinned = false,
            draftText = ""
        )
        chatDao.upsertChat(entity)
        val peer = userDao.getUserById(peerUserId) ?: error("User $peerUserId not found")
        return Chat(
            id = chatId,
            peerUser = peer.toDomain(),
            lastMessagePreview = "",
            lastMessageTimestamp = entity.lastMessageTimestamp,
            lastMessageSenderId = null,
            lastMessageType = null,
            lastMessageStatus = null,
            unreadCount = 0
        )
    }

    override suspend fun createInviteChat(yourName: String, chatTitle: String): Pair<Chat, String> {
        val manager = inviteLinkManager ?: error("Invite link manager unavailable")
        val generated = manager.createInviteRoom(creatorDisplayName = yourName, chatTitle = chatTitle)
        val room = generated.room
        val now = System.currentTimeMillis()
        val peerEntity = UserEntity(
            id = room.peerUserId,
            displayName = room.peerDisplayName,
            phoneNumber = "Invite Room",
            about = "Waiting for peer to open invite link...",
            avatarColorHex = 0xFF00A884,
            isOnline = false,
            isTyping = false,
            lastSeenAt = now,
            ecIdentityPublicKeyBase64 = room.localEcPubBase64,
            rsaPublicKeyBase64 = "",
            signedPreKeyId = 1,
            signedPreKeyPublicBase64 = room.localEcPubBase64,
            signedPreKeySignatureBase64 = "",
            safetyNumber = computeRoomSafetyCode(room.roomId, room.roomKeyBase64),
            isVerified = false
        )
        val preview = "Invite link created — waiting for peer to join"
        val (prevCt, prevIv) = encryptionRepository.sealForStorage(preview.toByteArray(Charsets.UTF_8))
        val chatEntity = ChatEntity(
            id = room.chatId,
            peerUserId = room.peerUserId,
            encryptedPreviewCiphertext = prevCt,
            encryptedPreviewIv = prevIv,
            lastMessageTimestamp = now,
            lastMessageSenderId = null,
            lastMessageType = null,
            lastMessageStatus = null,
            unreadCount = 0,
            isArchived = false,
            isMuted = false,
            isPinned = true,
            draftText = ""
        )
        database.withTransaction {
            userDao.upsertUser(peerEntity)
            chatDao.upsertChat(chatEntity)
        }
        inviteRelayClient?.ensureSubscribed(room.topic)
        return Chat(
            id = room.chatId,
            peerUser = peerEntity.toDomain(),
            lastMessagePreview = preview,
            lastMessageTimestamp = now,
            lastMessageSenderId = null,
            lastMessageType = null,
            lastMessageStatus = null,
            unreadCount = 0,
            isPinned = true
        ) to generated.inviteLink
    }

    override suspend fun joinInviteChat(rawInviteLink: String, yourName: String): Chat {
        val manager = inviteLinkManager ?: error("Invite link manager unavailable")
        val (room, encryptedJoinPacket) = manager.joinFromInviteLink(rawInviteLink, yourName)
        val now = System.currentTimeMillis()
        val peerEntity = UserEntity(
            id = room.peerUserId,
            displayName = room.peerDisplayName,
            phoneNumber = "Invite Link • E2EE",
            about = "Connected via ECDH P-256 + AES-256-GCM",
            avatarColorHex = 0xFF008069,
            isOnline = true,
            isTyping = false,
            lastSeenAt = now,
            ecIdentityPublicKeyBase64 = room.peerEcPubBase64.orEmpty(),
            rsaPublicKeyBase64 = "",
            signedPreKeyId = 1,
            signedPreKeyPublicBase64 = room.peerEcPubBase64.orEmpty(),
            signedPreKeySignatureBase64 = "",
            safetyNumber = computeRoomSafetyCode(room.roomId, room.roomKeyBase64),
            isVerified = true
        )
        val preview = "Connected securely via invite link"
        val (prevCt, prevIv) = encryptionRepository.sealForStorage(preview.toByteArray(Charsets.UTF_8))
        val existingChat = chatDao.getChatById(room.chatId)
        val chatEntity = existingChat ?: ChatEntity(
            id = room.chatId,
            peerUserId = room.peerUserId,
            encryptedPreviewCiphertext = prevCt,
            encryptedPreviewIv = prevIv,
            lastMessageTimestamp = now,
            lastMessageSenderId = null,
            lastMessageType = null,
            lastMessageStatus = null,
            unreadCount = 0,
            isArchived = false,
            isMuted = false,
            isPinned = true,
            draftText = ""
        )
        database.withTransaction {
            userDao.upsertUser(peerEntity)
            chatDao.upsertChat(chatEntity)
        }
        inviteRelayClient?.ensureSubscribed(room.topic)
        scope.launch {
            inviteRelayClient?.publish(room.topic, encryptedJoinPacket)
        }
        return Chat(
            id = room.chatId,
            peerUser = peerEntity.toDomain(),
            lastMessagePreview = preview,
            lastMessageTimestamp = chatEntity.lastMessageTimestamp,
            lastMessageSenderId = chatEntity.lastMessageSenderId,
            lastMessageType = null,
            lastMessageStatus = null,
            unreadCount = chatEntity.unreadCount,
            isPinned = chatEntity.isPinned
        )
    }

    override fun getInviteLinkForChat(chatId: String): String? =
        inviteLinkManager?.getRoomByChatId(chatId)?.inviteLink

    private suspend fun handleIncomingInviteFrame(frame: RelayIncomingFrame) {
        val manager = inviteLinkManager ?: return
        val room = manager.getRoomByTopic(frame.topic) ?: return
        val packet = manager.decryptWirePacket(room, frame.opaquePayload) ?: return

        // Ignore our own echoed frames from the relay
        if (packet.senderId == room.localSenderId) return
        if (!processedInviteMsgIds.add(packet.msgId)) return

        when (packet.kind) {
            "JOIN_ACCEPT" -> {
                val paired = manager.acceptPeerJoin(room, packet) ?: return
                val existingUser = userDao.getUserById(paired.peerUserId)
                if (existingUser != null) {
                    userDao.upsertUser(
                        existingUser.copy(
                            displayName = paired.peerDisplayName,
                            about = "Connected via ECDH P-256 + AES-256-GCM",
                            isOnline = true,
                            lastSeenAt = System.currentTimeMillis(),
                            ecIdentityPublicKeyBase64 = paired.peerEcPubBase64.orEmpty(),
                            isVerified = true
                        )
                    )
                }
                val notice = "${paired.peerDisplayName} joined securely! You can now chat."
                val (prevCt, prevIv) = encryptionRepository.sealForStorage(notice.toByteArray(Charsets.UTF_8))
                chatDao.updateLastMessage(
                    chatId = paired.chatId,
                    ciphertext = prevCt,
                    iv = prevIv,
                    timestamp = packet.ts,
                    senderId = paired.peerUserId,
                    type = MessageType.TEXT.name,
                    status = MessageStatus.DELIVERED.name,
                    unreadCount = 1
                )
                val chat = chatDao.getChatById(paired.chatId)
                notifier.notifyIncomingMessage(
                    chatId = paired.chatId,
                    senderName = paired.peerDisplayName,
                    previewText = notice,
                    timestamp = packet.ts,
                    unreadCount = 1,
                    isMuted = chat?.isMuted ?: false
                )
            }

            "TEXT" -> {
                if (messageDao.getMessageById(packet.msgId) != null) return
                val activeRoom = manager.getRoomByChatId(room.chatId) ?: room
                val (sealedContent, contentIv) = encryptionRepository.sealForStorage(
                    packet.body.toByteArray(Charsets.UTF_8)
                )
                val (sealedPreview, previewIv) = encryptionRepository.sealForStorage(
                    packet.body.toByteArray(Charsets.UTF_8)
                )
                val entity = MessageEntity(
                    id = packet.msgId,
                    chatId = activeRoom.chatId,
                    senderId = activeRoom.peerUserId,
                    recipientId = EncryptionRepository.LOCAL_USER_ID,
                    sealedContentCiphertext = sealedContent,
                    sealedContentIv = contentIv,
                    type = MessageType.TEXT.name,
                    status = MessageStatus.DELIVERED.name,
                    timestamp = packet.ts,
                    isOutgoing = false,
                    encryptedMediaFileName = null,
                    mediaMimeType = null,
                    mediaDurationMs = 0L,
                    waveformCsv = "",
                    wireIvHexPrefix = frame.opaquePayload.take(16).uppercase(),
                    ratchetIndex = packet.seq,
                    dhRatchetStep = if (activeRoom.isPeerLinked) 1 else 0,
                    keyExchangeMode = "InviteLink-ECDH-P256 + HKDF-SHA256 + AES-256-GCM"
                )
                val chat = chatDao.getChatById(activeRoom.chatId)
                val nextUnread = (chat?.unreadCount ?: 0) + 1
                database.withTransaction {
                    messageDao.upsertMessage(entity)
                    chatDao.updateLastMessage(
                        chatId = activeRoom.chatId,
                        ciphertext = sealedPreview,
                        iv = previewIv,
                        timestamp = packet.ts,
                        senderId = activeRoom.peerUserId,
                        type = MessageType.TEXT.name,
                        status = MessageStatus.DELIVERED.name,
                        unreadCount = nextUnread
                    )
                }
                val senderName = packet.senderName.ifBlank { activeRoom.peerDisplayName }
                notifier.notifyIncomingMessage(
                    chatId = activeRoom.chatId,
                    senderName = senderName,
                    previewText = packet.body,
                    timestamp = packet.ts,
                    unreadCount = nextUnread,
                    isMuted = chat?.isMuted ?: false
                )
                // Send encrypted DELIVERED double-tick receipt back to sender
                scope.launch {
                    val receiptPacket = InviteWireInnerPacket(
                        kind = "RECEIPT",
                        msgId = "rcpt_del_${packet.msgId}",
                        senderId = activeRoom.localSenderId,
                        receiptTargetMsgId = packet.msgId,
                        receiptStatus = MessageStatus.DELIVERED.name,
                        ts = System.currentTimeMillis()
                    )
                    val blob = manager.encryptWirePacket(activeRoom, receiptPacket)
                    inviteRelayClient?.publish(activeRoom.topic, blob)
                }
            }

            "TYPING" -> {
                processedInviteMsgIds.remove(packet.msgId)
                userRepository.setTypingStatus(room.peerUserId, packet.isTyping)
            }

            "RECEIPT" -> {
                val status = runCatching { MessageStatus.valueOf(packet.receiptStatus) }.getOrNull() ?: return
                if (packet.receiptTargetMsgId.isNotBlank()) {
                    updateMessageStatus(packet.receiptTargetMsgId, status)
                }
            }
        }
    }

    override suspend fun sendTextMessage(chatId: String, text: String): Message {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty()) { "Message text cannot be blank" }

        // Route Invite-Link rooms over the live zero-knowledge WSS/HTTPS relay
        val inviteManager = inviteLinkManager
        if (inviteManager != null && inviteManager.isInviteChat(chatId)) {
            return sendInviteTextMessage(inviteManager, chatId, trimmed)
        }

        return sendEncryptedPayload(
            chatId = chatId,
            type = MessageType.TEXT,
            displayContent = trimmed,
            previewLabel = trimmed,
            wirePayload = DecryptedContentPayloadDto(body = trimmed),
            encryptedMediaFileName = null,
            mediaMimeType = null,
            mediaDurationMs = 0L,
            waveformSamples = emptyList()
        )
    }

    private suspend fun sendInviteTextMessage(
        manager: InviteLinkManager,
        chatId: String,
        text: String
    ): Message {
        val (room, seq) = manager.nextSequence(chatId) ?: error("Invite room not found")
        val msgId = "imsg_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val timestamp = System.currentTimeMillis()
        val senderId = EncryptionRepository.LOCAL_USER_ID

        val wirePacket = InviteWireInnerPacket(
            kind = "TEXT",
            msgId = msgId,
            senderId = room.localSenderId,
            senderName = room.localDisplayName,
            body = text,
            seq = seq,
            ts = timestamp
        )
        val opaqueBlob = manager.encryptWirePacket(room, wirePacket)
        processedInviteMsgIds.add(msgId)

        val (sealedContent, contentIv) = encryptionRepository.sealForStorage(text.toByteArray(Charsets.UTF_8))
        val (sealedPreview, previewIv) = encryptionRepository.sealForStorage(text.toByteArray(Charsets.UTF_8))

        val entity = MessageEntity(
            id = msgId,
            chatId = chatId,
            senderId = senderId,
            recipientId = room.peerUserId,
            sealedContentCiphertext = sealedContent,
            sealedContentIv = contentIv,
            type = MessageType.TEXT.name,
            status = MessageStatus.SENDING.name,
            timestamp = timestamp,
            isOutgoing = true,
            encryptedMediaFileName = null,
            mediaMimeType = null,
            mediaDurationMs = 0L,
            waveformCsv = "",
            wireIvHexPrefix = opaqueBlob.take(16).uppercase(),
            ratchetIndex = seq,
            dhRatchetStep = if (room.isPeerLinked) 1 else 0,
            keyExchangeMode = "InviteLink-ECDH-P256 + HKDF-SHA256 + AES-256-GCM"
        )

        database.withTransaction {
            messageDao.upsertMessage(entity)
            chatDao.updateLastMessage(
                chatId = chatId,
                ciphertext = sealedPreview,
                iv = previewIv,
                timestamp = timestamp,
                senderId = senderId,
                type = MessageType.TEXT.name,
                status = MessageStatus.SENDING.name,
                unreadCount = 0
            )
            chatDao.updateDraft(chatId, "")
        }

        val ok = inviteRelayClient?.publish(room.topic, opaqueBlob) ?: false
        val finalStatus = if (ok) MessageStatus.SENT else MessageStatus.FAILED
        updateMessageStatus(msgId, finalStatus)
        return entity.toDomain(text, null).copy(status = finalStatus)
    }

    override suspend fun sendImageMessage(
        chatId: String,
        imageBytes: ByteArray,
        mimeType: String,
        caption: String
    ): Message {
        if (inviteLinkManager?.isInviteChat(chatId) == true) {
            val label = caption.trim().ifEmpty { "Encrypted photo (saved locally; relay supports text)" }
            return sendInviteTextMessage(inviteLinkManager, chatId, label)
        }
        val ext = when {
            mimeType.contains("png", ignoreCase = true) -> "png"
            mimeType.contains("webp", ignoreCase = true) -> "webp"
            else -> "jpg"
        }
        val mediaFileName = mediaStore.saveEncryptedMedia(imageBytes, ext)
        val label = caption.trim().ifEmpty { "Photo" }
        val wirePayload = DecryptedContentPayloadDto(
            body = caption.trim(),
            mediaMimeType = mimeType,
            inlineMediaBase64 = if (imageBytes.size <= 180_000) {
                Base64.getEncoder().encodeToString(imageBytes)
            } else {
                null
            }
        )
        return sendEncryptedPayload(
            chatId = chatId,
            type = MessageType.IMAGE,
            displayContent = caption.trim(),
            previewLabel = "Photo${if (caption.isNotBlank()) ": $label" else ""}",
            wirePayload = wirePayload,
            encryptedMediaFileName = mediaFileName,
            mediaMimeType = mimeType,
            mediaDurationMs = 0L,
            waveformSamples = emptyList()
        )
    }

    override suspend fun sendVoiceNoteMessage(
        chatId: String,
        audioBytes: ByteArray,
        durationMs: Long,
        waveformSamples: List<Float>,
        mimeType: String
    ): Message {
        val durationSec = (durationMs / 1000L).coerceAtLeast(1L)
        val formattedDuration = "%d:%02d".format(durationSec / 60, durationSec % 60)
        if (inviteLinkManager?.isInviteChat(chatId) == true) {
            return sendInviteTextMessage(inviteLinkManager, chatId, "Voice message ($formattedDuration)")
        }
        val mediaFileName = mediaStore.saveEncryptedMedia(audioBytes, "m4a")
        val wirePayload = DecryptedContentPayloadDto(
            body = "Voice message ($formattedDuration)",
            mediaMimeType = mimeType,
            mediaDurationMs = durationMs,
            waveformSamples = waveformSamples,
            inlineMediaBase64 = if (audioBytes.size <= 250_000) {
                Base64.getEncoder().encodeToString(audioBytes)
            } else {
                null
            }
        )
        return sendEncryptedPayload(
            chatId = chatId,
            type = MessageType.VOICE_NOTE,
            displayContent = "Voice message ($formattedDuration)",
            previewLabel = "Voice message ($formattedDuration)",
            wirePayload = wirePayload,
            encryptedMediaFileName = mediaFileName,
            mediaMimeType = mimeType,
            mediaDurationMs = durationMs,
            waveformSamples = waveformSamples
        )
    }

    private suspend fun sendEncryptedPayload(
        chatId: String,
        type: MessageType,
        displayContent: String,
        previewLabel: String,
        wirePayload: DecryptedContentPayloadDto,
        encryptedMediaFileName: String?,
        mediaMimeType: String?,
        mediaDurationMs: Long,
        waveformSamples: List<Float>
    ): Message {
        val chat = chatDao.getChatById(chatId) ?: error("Chat $chatId not found")
        val peerBundle = userRepository.getPreKeyBundle(chat.peerUserId)
        val messageId = "msg_${UUID.randomUUID()}"
        val timestamp = System.currentTimeMillis()
        val senderId = EncryptionRepository.LOCAL_USER_ID

        val envelope = encryptionRepository.encryptOutgoingMessage(
            chatId = chatId,
            messageId = messageId,
            recipientId = chat.peerUserId,
            recipientBundle = peerBundle,
            type = type,
            payload = wirePayload,
            timestamp = timestamp
        )

        val ivHexPrefix = Base64.getDecoder().decode(envelope.ivBase64)
            .joinToString("") { "%02X".format(it) }

        val (sealedContent, contentIv) = encryptionRepository.sealForStorage(
            displayContent.toByteArray(Charsets.UTF_8)
        )
        val (sealedPreview, previewIv) = encryptionRepository.sealForStorage(
            previewLabel.toByteArray(Charsets.UTF_8)
        )

        val entity = MessageEntity(
            id = messageId,
            chatId = chatId,
            senderId = senderId,
            recipientId = chat.peerUserId,
            sealedContentCiphertext = sealedContent,
            sealedContentIv = contentIv,
            type = type.name,
            status = MessageStatus.SENDING.name,
            timestamp = timestamp,
            isOutgoing = true,
            encryptedMediaFileName = encryptedMediaFileName,
            mediaMimeType = mediaMimeType,
            mediaDurationMs = mediaDurationMs,
            waveformCsv = waveformSamples.joinToString(",") { "%.2f".format(it) },
            wireIvHexPrefix = ivHexPrefix,
            ratchetIndex = envelope.messageNumber,
            dhRatchetStep = envelope.dhRatchetStep,
            keyExchangeMode = RatchetSessionState.HYBRID_KEY_EXCHANGE_MODE
        )

        database.withTransaction {
            messageDao.upsertMessage(entity)
            chatDao.updateLastMessage(
                chatId = chatId,
                ciphertext = sealedPreview,
                iv = previewIv,
                timestamp = timestamp,
                senderId = senderId,
                type = type.name,
                status = MessageStatus.SENDING.name,
                unreadCount = 0
            )
            chatDao.updateDraft(chatId, "")
        }

        val sent = transport.sendEncryptedEnvelope(envelope)
        val finalStatus = if (sent) MessageStatus.SENT else MessageStatus.FAILED
        updateMessageStatus(messageId, finalStatus)

        return entity.toDomain(displayContent, encryptedMediaFileName).copy(status = finalStatus)
    }

    override suspend fun processIncomingEnvelope(
        envelope: EncryptedMessageEnvelopeDto,
        notifyUser: Boolean
    ): Message {
        val decrypted = encryptionRepository.decryptIncomingEnvelope(envelope)
        val type = runCatching { MessageType.valueOf(envelope.messageType) }.getOrDefault(MessageType.TEXT)

        val savedMediaName = decrypted.inlineMediaBase64?.let { b64 ->
            val rawBytes = Base64.getDecoder().decode(b64)
            val ext = if (type == MessageType.VOICE_NOTE) "m4a" else "jpg"
            mediaStore.saveEncryptedMedia(rawBytes, ext)
        }

        val previewLabel = when (type) {
            MessageType.IMAGE -> "Photo${if (decrypted.body.isNotBlank()) ": ${decrypted.body}" else ""}"
            MessageType.VOICE_NOTE -> decrypted.body.ifBlank { "Voice message" }
            MessageType.TEXT -> decrypted.body
        }

        val (sealedContent, contentIv) = encryptionRepository.sealForStorage(
            decrypted.body.toByteArray(Charsets.UTF_8)
        )
        val (sealedPreview, previewIv) = encryptionRepository.sealForStorage(
            previewLabel.toByteArray(Charsets.UTF_8)
        )

        val ivHexPrefix = Base64.getDecoder().decode(envelope.ivBase64)
            .joinToString("") { "%02X".format(it) }

        val entity = MessageEntity(
            id = envelope.messageId,
            chatId = envelope.chatId,
            senderId = envelope.senderId,
            recipientId = envelope.recipientId,
            sealedContentCiphertext = sealedContent,
            sealedContentIv = contentIv,
            type = type.name,
            status = MessageStatus.DELIVERED.name,
            timestamp = envelope.timestamp,
            isOutgoing = false,
            encryptedMediaFileName = savedMediaName,
            mediaMimeType = decrypted.mediaMimeType,
            mediaDurationMs = decrypted.mediaDurationMs,
            waveformCsv = decrypted.waveformSamples.joinToString(",") { "%.2f".format(it) },
            wireIvHexPrefix = ivHexPrefix,
            ratchetIndex = envelope.messageNumber,
            dhRatchetStep = envelope.dhRatchetStep,
            keyExchangeMode = RatchetSessionState.HYBRID_KEY_EXCHANGE_MODE
        )

        val chat = chatDao.getChatById(envelope.chatId)
        val nextUnread = (chat?.unreadCount ?: 0) + 1

        database.withTransaction {
            messageDao.upsertMessage(entity)
            chatDao.updateLastMessage(
                chatId = envelope.chatId,
                ciphertext = sealedPreview,
                iv = previewIv,
                timestamp = envelope.timestamp,
                senderId = envelope.senderId,
                type = type.name,
                status = MessageStatus.DELIVERED.name,
                unreadCount = nextUnread
            )
        }

        if (notifyUser) {
            val senderName = userDao.getUserById(envelope.senderId)?.displayName ?: "VaultChat Contact"
            val isMuted = chat?.isMuted ?: false
            notifier.notifyIncomingMessage(
                chatId = envelope.chatId,
                senderName = senderName,
                previewText = previewLabel,
                timestamp = envelope.timestamp,
                unreadCount = nextUnread,
                isMuted = isMuted
            )
        }

        transport.sendReceipt(
            ReceiptAckDto(
                chatId = envelope.chatId,
                messageId = envelope.messageId,
                status = MessageStatus.DELIVERED.name,
                timestamp = System.currentTimeMillis()
            )
        )

        return entity.toDomain(decrypted.body, savedMediaName)
    }

    override suspend fun updateMessageStatus(messageId: String, status: MessageStatus) {
        val message = messageDao.getMessageById(messageId) ?: return
        val current = runCatching { MessageStatus.valueOf(message.status) }.getOrNull()
        if (current == MessageStatus.READ && status != MessageStatus.READ) return

        database.withTransaction {
            messageDao.updateMessageStatus(messageId, status.name)
            if (message.isOutgoing) {
                chatDao.updateLastMessageStatusForSender(
                    chatId = message.chatId,
                    senderId = message.senderId,
                    status = status.name
                )
            }
        }
    }

    override suspend fun markChatRead(chatId: String) {
        val unreadIncoming = messageDao.getMessagesByChat(chatId)
            .filter { !it.isOutgoing && it.status != MessageStatus.READ.name }
        database.withTransaction {
            chatDao.resetUnreadCount(chatId)
            messageDao.markIncomingMessagesRead(chatId)
        }
        notifier.cancelChatNotification(chatId)

        val manager = inviteLinkManager
        val room = manager?.getRoomByChatId(chatId)
        if (manager != null && room != null && unreadIncoming.isNotEmpty()) {
            scope.launch {
                unreadIncoming.takeLast(5).forEach { msg ->
                    val rcpt = InviteWireInnerPacket(
                        kind = "RECEIPT",
                        msgId = "rcpt_read_${msg.id}",
                        senderId = room.localSenderId,
                        receiptTargetMsgId = msg.id,
                        receiptStatus = MessageStatus.READ.name,
                        ts = System.currentTimeMillis()
                    )
                    val blob = manager.encryptWirePacket(room, rcpt)
                    inviteRelayClient?.publish(room.topic, blob)
                }
            }
        }
    }

    override suspend fun sendTypingIndicator(chatId: String, isTyping: Boolean) {
        val manager = inviteLinkManager
        val room = manager?.getRoomByChatId(chatId)
        if (manager != null && room != null) {
            scope.launch {
                val packet = InviteWireInnerPacket(
                    kind = "TYPING",
                    msgId = "typ_${room.localSenderId}_${System.currentTimeMillis()}",
                    senderId = room.localSenderId,
                    isTyping = isTyping,
                    ts = System.currentTimeMillis()
                )
                val blob = manager.encryptWirePacket(room, packet)
                inviteRelayClient?.publish(room.topic, blob)
            }
            return
        }
        transport.sendTyping(chatId, EncryptionRepository.LOCAL_USER_ID, isTyping)
    }

    override suspend fun updateDraft(chatId: String, draftText: String) {
        chatDao.updateDraft(chatId, draftText)
    }

    override suspend fun setChatArchived(chatId: String, archived: Boolean) {
        chatDao.setArchived(chatId, archived)
    }

    override suspend fun setChatMuted(chatId: String, muted: Boolean) {
        chatDao.setMuted(chatId, muted)
        if (muted) notifier.cancelChatNotification(chatId)
    }

    override suspend fun clearChatHistory(chatId: String) {
        val mediaFilesToDelete = messageDao.getMediaFileNamesForChat(chatId)
        database.withTransaction {
            messageDao.deleteMessagesByChatId(chatId)
            chatDao.clearChatContentKeepRow(chatId)
        }
        encryptionRepository.clearSkippedKeys(chatId)
        mediaStore.deleteAllMedia(mediaFilesToDelete)
        notifier.cancelChatNotification(chatId)
    }

    override suspend fun simulateIncomingEncryptedMessage(chatId: String?) {
        val loopback = transport as? DemoLoopbackTransport ?: return
        val targetChat = if (chatId != null) {
            chatDao.getChatById(chatId)
        } else {
            chatDao.getChatById("chat_elena") ?: chatDao.getChatByPeerId("user_elena")
        } ?: return
        loopback.emitSimulatedIncoming(
            chatId = targetChat.id,
            peerUserId = targetChat.peerUserId
        )
    }

    private fun computeRoomSafetyCode(roomId: String, roomKeyBase64: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$roomId|$roomKeyBase64".toByteArray(Charsets.UTF_8))
        val digits = buildString {
            for (i in 0 until 12) {
                val b0 = digest[(i * 2) % digest.size].toInt() and 0xFF
                val b1 = digest[(i * 2 + 1) % digest.size].toInt() and 0xFF
                val num = ((b0 shl 8) or b1) % 100_000
                append(num.toString().padStart(5, '0'))
                if (i < 11) append(' ')
            }
        }
        return digits
    }

    private fun unsealPreview(ciphertext: ByteArray, iv: ByteArray): String {
        if (ciphertext.isEmpty() || iv.isEmpty()) return ""
        return runCatching {
            encryptionRepository.unsealFromStorage(ciphertext, iv).toString(Charsets.UTF_8)
        }.getOrDefault("")
    }
}
