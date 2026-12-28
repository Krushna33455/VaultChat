package com.vaultchat.app.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.vaultchat.app.core.call.VaultCallCallbacks
import com.vaultchat.app.core.call.VaultCallManager
import com.vaultchat.app.core.crypto.AesGcmCipher
import com.vaultchat.app.core.crypto.BackupContactEntry
import com.vaultchat.app.core.crypto.BlockedUserRecord
import com.vaultchat.app.core.crypto.BlockedUsersManager
import com.vaultchat.app.core.crypto.IdentitySeedManager
import com.vaultchat.app.core.crypto.OwnerProfileRecord
import com.vaultchat.app.core.crypto.RatchetSessionState
import com.vaultchat.app.core.invite.InviteLinkManager
import com.vaultchat.app.core.invite.InviteRoomRecord
import com.vaultchat.app.core.invite.InviteWireInnerPacket
import com.vaultchat.app.core.media.EncryptedMediaStore
import com.vaultchat.app.core.notification.MessageAlertNotifier
import com.vaultchat.app.core.p2p.IncomingFileSpec
import com.vaultchat.app.core.p2p.OutgoingFileSpec
import com.vaultchat.app.core.p2p.P2pFileTransferManager
import com.vaultchat.app.core.p2p.P2pTransferCallbacks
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
import com.vaultchat.app.domain.model.FileTransferState
import com.vaultchat.app.domain.model.Message
import com.vaultchat.app.domain.model.MessageStatus
import com.vaultchat.app.domain.model.MessageType
import com.vaultchat.app.domain.repository.ChatRepository
import com.vaultchat.app.domain.repository.EncryptionRepository
import com.vaultchat.app.domain.repository.UserRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Single source of truth for chats and encrypted messages — supports BOTH:
 * 1) Real-time 2-phone Invite-Link E2EE chats over an opaque zero-knowledge relay (`InviteLinkManager` + `InviteRelayClient`)
 *    plus direct app-to-app WebRTC DataChannel file/image/video/voice transfer (`P2pFileTransferManager`).
 * 2) Built-in local demo / backend Double Ratchet X3DH conversations.
 */
class ChatRepositoryImpl(
    private val appContext: Context? = null,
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
    private val inviteRelayClient: InviteRelayClient? = null,
    private val aesGcmCipher: AesGcmCipher = AesGcmCipher(),
    private val identitySeedManager: IdentitySeedManager? = null,
    private val blockedUsersManager: BlockedUsersManager? = null
) : ChatRepository {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initMutex = Mutex()
    private var initialized = false
    private val processedInviteMsgIds = ConcurrentHashMap.newKeySet<String>()
    private val lastSyncByChatMs = ConcurrentHashMap<String, Long>()
    private val lastProgressDbWriteMs = ConcurrentHashMap<String, Long>()
    private val lastPresencePingByChatMs = ConcurrentHashMap<String, Long>()
    private val lastPresenceAckByChatMs = ConcurrentHashMap<String, Long>()
    private val lastLiveReachableByChatMs = ConcurrentHashMap<String, Long>()
    private val lastKnownOfflineTsByPeer = ConcurrentHashMap<String, Long>()
    private val reachabilityProbeJobs = ConcurrentHashMap<String, Job>()
    private val connectionErrorsByChatId = ConcurrentHashMap<String, String>()
    // Queued READ receipts so blue ticks are never dropped if DataChannel isn't open when user opens the chat
    private val pendingReadReceiptsByChat = ConcurrentHashMap<String, java.util.concurrent.CopyOnWriteArraySet<String>>()
    // Buffers ultra-fast DELIVERED/READ receipts that beat the sender's initial Room insert
    private val earlyReceiptsByMsgId = ConcurrentHashMap<String, MessageStatus>()
    private val lastTypingSentMs = ConcurrentHashMap<String, Long>()

    // Per-message plaintext & media-existence cache validated by AES-GCM IV so status/tick updates
    // never re-decrypt all N messages or call File.exists() on every Room emission (1000-3000ms -> ~1ms!)
    private class CachedMessageDecode(
        val iv: ByteArray,
        val isDeleted: Boolean,
        val mediaFileName: String?,
        val plaintext: String,
        val resolvedMediaPath: String?
    )
    private val decodedMessageCache = ConcurrentHashMap<String, CachedMessageDecode>()

    private class CachedPreviewDecode(
        val iv: ByteArray,
        val preview: String
    )
    private val decodedPreviewCache = ConcurrentHashMap<String, CachedPreviewDecode>()

    override val callManager: VaultCallManager? = if (appContext != null && inviteLinkManager != null) {
        VaultCallManager(
            context = appContext,
            callbacks = object : VaultCallCallbacks {
                override suspend fun sendCallSignal(room: InviteRoomRecord, packet: InviteWireInnerPacket) {
                    // Use direct P2P DataChannel if already open; otherwise E2EE MQTT-over-WSS signaling only (0 media bytes!)
                    if (p2pManager?.sendDirectPacket(room, packet) != true) {
                        val blob = inviteLinkManager.encryptWirePacket(room, packet)
                        inviteRelayClient?.publish(room.topic, blob)
                    }
                }

                override fun onIncomingCallAlert(room: InviteRoomRecord, callId: String, isVideo: Boolean) {
                    notifier.notifyIncomingCall(
                        chatId = room.chatId,
                        callerName = room.peerDisplayName,
                        isVideo = isVideo
                    )
                }

                override fun onCancelIncomingCallAlert() {
                    notifier.cancelCallNotification()
                }

                override suspend fun onCallFinished(
                    room: InviteRoomRecord,
                    isVideo: Boolean,
                    wasIncoming: Boolean,
                    wasConnected: Boolean,
                    durationSec: Long,
                    reason: String
                ) {
                    val label = if (isVideo) "Video call" else "Voice call"
                    val now = System.currentTimeMillis()
                    val summary = if (wasConnected && durationSec > 0L) {
                        val mins = durationSec / 60L
                        val secs = durationSec % 60L
                        "$label • %d:%02d".format(mins, secs)
                    } else {
                        "$label • No answer"
                    }
                    insertCallLogMessage(
                        chatId = room.chatId,
                        text = summary,
                        isOutgoing = !wasIncoming,
                        senderId = if (!wasIncoming) EncryptionRepository.LOCAL_USER_ID else room.peerUserId,
                        recipientId = if (!wasIncoming) room.peerUserId else EncryptionRepository.LOCAL_USER_ID,
                        timestamp = now
                    )
                    if (wasIncoming && !wasConnected && reason.contains("Missed", ignoreCase = true)) {
                        notifier.notifyMissedCall(room.chatId, room.peerDisplayName, isVideo, now)
                    }
                    if (!wasIncoming && !wasConnected &&
                        (reason == "User offline" || reason == "No answer" || reason == "Cancelled")
                    ) {
                        queueAndSendMissedCall(room, isVideo, now)
                    }
                }
            }
        )
    } else {
        null
    }
    private data class PendingDeleteEntry(
        val chatId: String,
        val msgId: String,
        val transferId: String,
        val ts: Long
    )
    private val pendingDeleteLock = Any()
    private val pendingDeletes = ConcurrentHashMap<String, PendingDeleteEntry>()
    private val pendingDeletesFile: java.io.File? = appContext?.noBackupFilesDir?.let {
        java.io.File(it, "pending_deletes.enc")
    }
    @Volatile
    private var pendingDeletesLoaded = false

    private data class PendingMissedCallEntry(
        val chatId: String,
        val callId: String,
        val isVideo: Boolean,
        val ts: Long
    )
    private val pendingMissedCallLock = Any()
    private val pendingMissedCalls = ConcurrentHashMap<String, PendingMissedCallEntry>()
    private val processedMissedCallIds = ConcurrentHashMap.newKeySet<String>()
    private val pendingMissedCallsFile: java.io.File? = appContext?.noBackupFilesDir?.let {
        java.io.File(it, "pending_missed_calls.enc")
    }
    @Volatile
    private var pendingMissedCallsLoaded = false

    private fun ensurePendingMissedCallsLoaded() {
        if (pendingMissedCallsLoaded) return
        synchronized(pendingMissedCallLock) {
            if (pendingMissedCallsLoaded) return
            pendingMissedCallsLoaded = true
            val file = pendingMissedCallsFile ?: return
            if (!file.exists()) return
            runCatching {
                val raw = file.readBytes()
                if (raw.size <= 4) return
                val din = java.io.DataInputStream(java.io.ByteArrayInputStream(raw))
                val ivLen = din.readInt()
                val iv = ByteArray(ivLen).also { din.readFully(it) }
                val ctLen = din.readInt()
                val ct = ByteArray(ctLen).also { din.readFully(it) }
                val text = encryptionRepository.unsealFromStorage(ct, iv).toString(Charsets.UTF_8)
                text.lineSequence().filter { it.isNotBlank() }.forEach { line ->
                    val parts = line.split("|", limit = 4)
                    if (parts.size == 4) {
                        val ts = parts[3].toLongOrNull() ?: return@forEach
                        val entry = PendingMissedCallEntry(
                            chatId = parts[0],
                            callId = parts[1],
                            isVideo = parts[2] == "1",
                            ts = ts
                        )
                        pendingMissedCalls[entry.callId] = entry
                    }
                }
            }
        }
    }

    private fun persistPendingMissedCalls() {
        val file = pendingMissedCallsFile ?: return
        synchronized(pendingMissedCallLock) {
            runCatching {
                val payload = pendingMissedCalls.values.joinToString("\n") { e ->
                    "${e.chatId}|${e.callId}|${if (e.isVideo) "1" else "0"}|${e.ts}"
                }
                if (payload.isEmpty()) {
                    file.delete()
                    return@runCatching
                }
                val (ct, iv) = encryptionRepository.sealForStorage(payload.toByteArray(Charsets.UTF_8))
                val baos = java.io.ByteArrayOutputStream()
                val dout = java.io.DataOutputStream(baos)
                dout.writeInt(iv.size); dout.write(iv)
                dout.writeInt(ct.size); dout.write(ct)
                dout.flush()
                file.writeBytes(baos.toByteArray())
            }
        }
    }

    private suspend fun queueAndSendMissedCall(room: InviteRoomRecord, isVideo: Boolean, ts: Long) {
        ensurePendingMissedCallsLoaded()
        val callId = "mc_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val entry = PendingMissedCallEntry(room.chatId, callId, isVideo, ts)
        pendingMissedCalls[callId] = entry
        persistPendingMissedCalls()
        val pkt = InviteWireInnerPacket(
            kind = "CALL_MISSED",
            msgId = "cm_$callId",
            senderId = room.localSenderId,
            senderName = room.localDisplayName,
            mediaType = if (isVideo) "VIDEO" else "VOICE",
            sessionNonce = callId,
            ts = ts
        )
        sendStatusPacketFast(room, pkt)
    }

    private suspend fun flushPendingMissedCalls(room: InviteRoomRecord) {
        ensurePendingMissedCallsLoaded()
        val cutoff = System.currentTimeMillis() - 7L * 24L * 3600_000L
        var dirty = false
        for (entry in pendingMissedCalls.values.filter { it.chatId == room.chatId }) {
            if (entry.ts < cutoff) {
                pendingMissedCalls.remove(entry.callId)
                dirty = true
                continue
            }
            val pkt = InviteWireInnerPacket(
                kind = "CALL_MISSED",
                msgId = "cm_${entry.callId}_${System.currentTimeMillis()}",
                senderId = room.localSenderId,
                senderName = room.localDisplayName,
                mediaType = if (entry.isVideo) "VIDEO" else "VOICE",
                sessionNonce = entry.callId,
                ts = entry.ts
            )
            sendStatusPacketFast(room, pkt)
        }
        if (dirty) persistPendingMissedCalls()
    }

    private suspend fun handleIncomingMissedCall(room: InviteRoomRecord, packet: InviteWireInnerPacket) {
        val callId = packet.sessionNonce.ifBlank { packet.msgId }
        if (processedMissedCallIds.add(callId)) {
            val isVideo = packet.mediaType.equals("VIDEO", ignoreCase = true)
            val label = if (isVideo) "Video call • No answer" else "Voice call • No answer"
            val ts = if (packet.ts > 0L) packet.ts else System.currentTimeMillis()
            insertCallLogMessage(
                chatId = room.chatId,
                text = label,
                isOutgoing = false,
                senderId = room.peerUserId,
                recipientId = EncryptionRepository.LOCAL_USER_ID,
                timestamp = ts
            )
            val callerName = packet.senderName.ifBlank { room.peerDisplayName }
            notifier.notifyMissedCall(room.chatId, callerName, isVideo, ts)
        }
        val ack = InviteWireInnerPacket(
            kind = "CALL_MISSED_ACK",
            msgId = "cma_$callId",
            senderId = room.localSenderId,
            sessionNonce = callId,
            ts = System.currentTimeMillis()
        )
        sendStatusPacketFast(room, ack)
    }

    private fun ensurePendingDeletesLoaded() {
        if (pendingDeletesLoaded) return
        synchronized(pendingDeleteLock) {
            if (pendingDeletesLoaded) return
            pendingDeletesLoaded = true
            val file = pendingDeletesFile ?: return
            if (!file.exists()) return
            runCatching {
                val raw = file.readBytes()
                if (raw.size <= 4) return
                val din = java.io.DataInputStream(java.io.ByteArrayInputStream(raw))
                val ivLen = din.readInt()
                val iv = ByteArray(ivLen).also { din.readFully(it) }
                val ct = ByteArray(raw.size - 4 - ivLen).also { din.readFully(it) }
                val plain = encryptionRepository.unsealFromStorage(ct, iv)
                val pin = java.io.DataInputStream(java.io.ByteArrayInputStream(plain))
                val count = pin.readInt()
                val cutoff = System.currentTimeMillis() - 30L * 24L * 3600_000L
                repeat(count) {
                    val chatId = pin.readUTF()
                    val msgId = pin.readUTF()
                    val transferId = pin.readUTF()
                    val ts = pin.readLong()
                    if (ts >= cutoff) {
                        pendingDeletes["$chatId|$msgId"] = PendingDeleteEntry(chatId, msgId, transferId, ts)
                    }
                }
            }
        }
    }

    private fun persistPendingDeletes() {
        val file = pendingDeletesFile ?: return
        synchronized(pendingDeleteLock) {
            runCatching {
                val entries = pendingDeletes.values.toList()
                if (entries.isEmpty()) {
                    file.delete()
                    return
                }
                val bout = java.io.ByteArrayOutputStream()
                val pout = java.io.DataOutputStream(bout)
                pout.writeInt(entries.size)
                for (e in entries) {
                    pout.writeUTF(e.chatId)
                    pout.writeUTF(e.msgId)
                    pout.writeUTF(e.transferId)
                    pout.writeLong(e.ts)
                }
                val (ct, iv) = encryptionRepository.sealForStorage(bout.toByteArray())
                val out = java.io.ByteArrayOutputStream()
                val dout = java.io.DataOutputStream(out)
                dout.writeInt(iv.size)
                dout.write(iv)
                dout.write(ct)
                file.parentFile?.mkdirs()
                file.writeBytes(out.toByteArray())
            }
        }
    }

    private fun enqueuePendingDelete(chatId: String, msgId: String, transferId: String, ts: Long) {
        ensurePendingDeletesLoaded()
        pendingDeletes["$chatId|$msgId"] = PendingDeleteEntry(chatId, msgId, transferId, ts)
        persistPendingDeletes()
    }

    private fun clearPendingDelete(chatId: String, msgId: String) {
        ensurePendingDeletesLoaded()
        if (pendingDeletes.remove("$chatId|$msgId") != null) {
            persistPendingDeletes()
        }
    }
    // In-memory decrypted snapshot cache for instant zero-flash WhatsApp-style chat opening
    private val cachedChatsById = ConcurrentHashMap<String, Chat>()
    private val cachedMessagesByChatId = ConcurrentHashMap<String, List<Message>>()
    private val cachedMediaBytes = object : android.util.LruCache<String, ByteArray>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size
    }
    // Pre-decoded, downsampled thumbnails (max 720px) so photo bubbles render in 0ms during slide animation
    private val cachedThumbnails = object : android.util.LruCache<String, android.graphics.Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: android.graphics.Bitmap): Int = value.byteCount
    }

    private val p2pManager: P2pFileTransferManager? = if (appContext != null && inviteLinkManager != null) {
        P2pFileTransferManager(
            context = appContext,
            mediaStore = mediaStore,
            inviteLinkManager = inviteLinkManager,
            aesGcmCipher = aesGcmCipher,
            callbacks = object : P2pTransferCallbacks {
                override suspend fun sendSignalPacket(room: InviteRoomRecord, packet: InviteWireInnerPacket) {
                    val blob = inviteLinkManager.encryptWirePacket(room, packet)
                    inviteRelayClient?.publish(room.topic, blob)
                }

                override suspend fun onChannelOpened(chatId: String) {
                    val room = inviteLinkManager.getRoomByChatId(chatId) ?: return
                    android.util.Log.i("VaultChatP2P", "DataChannel OPEN chat=$chatId peer=${room.peerDisplayName}")
                    // Do NOT unconditionally mark peer online here: background MessageRelayService can open
                    // a DataChannel for message delivery even while the peer's app is closed.
                    flushPendingOutgoingPackets(room)
                }

                override suspend fun onDirectPacketReceived(room: InviteRoomRecord, packet: InviteWireInnerPacket) {
                    if (packet.senderId == room.localSenderId) return
                    handleVerifiedRoomPacket(room, packet, "P2P")
                }

                override suspend fun onProgress(
                    chatId: String,
                    transferId: String,
                    bytesTransferred: Long,
                    lastVerifiedChunk: Int,
                    isSending: Boolean
                ) {
                    // Throttle SQLite progress writes so Room doesn't churn during fast video transfers
                    val now = System.currentTimeMillis()
                    val prev = lastProgressDbWriteMs[transferId] ?: 0L
                    if (now - prev < 800L) return
                    lastProgressDbWriteMs[transferId] = now
                    messageDao.updateFileTransferProgress(
                        transferId = transferId,
                        state = FileTransferState.TRANSFERRING.name,
                        bytesTransferred = bytesTransferred,
                        lastVerifiedChunk = lastVerifiedChunk
                    )
                }

                override suspend fun onIncomingFileVerified(
                    chatId: String,
                    transferId: String,
                    encryptedFileName: String,
                    totalBytes: Long,
                    totalChunks: Int
                ) {
                    lastProgressDbWriteMs.remove(transferId)
                    val existing = messageDao.getMessageByTransferId(transferId)
                    messageDao.markFileDelivered(
                        transferId = transferId,
                        mediaFileName = encryptedFileName,
                        bytesTransferred = totalBytes,
                        lastVerifiedChunk = totalChunks
                    )
                    if (existing != null) {
                        val room = inviteLinkManager.getRoomByChatId(chatId)
                        if (room != null) {
                            val ack = InviteWireInnerPacket(
                                kind = "FILE_ACK",
                                msgId = "fack_${transferId}_${System.currentTimeMillis()}",
                                senderId = room.localSenderId,
                                transferId = transferId,
                                fileSize = totalBytes,
                                ts = System.currentTimeMillis()
                            )
                            p2pManager?.sendDirectPacket(room, ack)
                        }
                    }
                }

                override suspend fun onOutgoingTransferComplete(
                    chatId: String,
                    transferId: String,
                    bytesSent: Long,
                    lastChunk: Int
                ) {
                    lastProgressDbWriteMs.remove(transferId)
                    // Keep isFileDelivered = false until receiver verifies SHA-256 and returns FILE_ACK!
                    messageDao.updateFileTransferProgress(
                        transferId = transferId,
                        state = FileTransferState.WAITING_FOR_PEER.name,
                        bytesTransferred = bytesSent,
                        lastVerifiedChunk = lastChunk
                    )
                }

                override suspend fun onTransferError(chatId: String, transferId: String, reason: String) {
                    lastProgressDbWriteMs.remove(transferId)
                    val state = if (reason.contains("CACHE_MISSING", ignoreCase = true)) {
                        FileTransferState.CACHE_EXPIRED.name
                    } else {
                        FileTransferState.FAILED.name
                    }
                    messageDao.updateFileTransferState(transferId, state)
                }
            }
        )
    } else {
        null
    }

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
            appContext?.let { relay.attachNetworkMonitor(it) }
            scope.launch {
                relay.incoming.collect { frame ->
                    runCatching { handleIncomingInviteFrame(frame) }
                        .onFailure { ex ->
                            android.util.Log.e(
                                "VaultChatRelay",
                                "Failed handling frame topic=${frame.topic}: ${ex.message}",
                                ex
                            )
                        }
                }
            }
            scope.launch {
                relay.networkChanged.collect { reason ->
                    p2pManager?.onLocalNetworkChanged(reason)
                }
            }
            scope.launch {
                relay.topicConnected.collect { topic ->
                    val room = inviteLinkManager?.getRoomByTopic(topic) ?: return@collect
                    if (com.vaultchat.app.core.notification.VaultChatNotifier.isAppInForeground) {
                        // Share ONLY connection status (never messages or files!) via MQTT-WSS
                        sendPresencePing(room)
                    }
                }
            }
        }
    }

    override suspend fun ensureInitialized() = initMutex.withLock {
        if (initialized) return@withLock
        // Load persisted custom relay URL (if configured) before opening topic sockets
        runCatching {
            val savedUrl = appContext?.let { java.io.File(it.noBackupFilesDir, "relay_url.txt") }
                ?.takeIf { it.exists() }
                ?.readText()
                ?.trim()
            if (!savedUrl.isNullOrBlank()) {
                inviteRelayClient?.updateServerUrl(savedUrl)
            }
        }
        // Subscribe to owner's permanent public inbox + all active invite/permanent DM rooms
        identitySeedManager?.let { seedMgr ->
            runCatching {
                val owner = seedMgr.getOrCreateProfile()
                inviteRelayClient?.ensureSubscribed(owner.inboxTopic, subscribePresence = false)
            }
        }
        inviteLinkManager?.getAllRooms()?.forEach { room ->
            if (!room.isTerminated && !room.isRemoved) {
                inviteRelayClient?.ensureSubscribed(room.topic)
            }
        }
        runCatching { purgeExpiredMessagesAndRooms() }
        // Convert any orphaned SENDING messages from a killed/restarted session to FAILED so they show Resend
        runCatching {
            inviteLinkManager?.getAllRooms()?.forEach { room ->
                messageDao.getMessagesByChat(room.chatId)
                    .filter { it.isOutgoing && !it.isDeleted && it.status == MessageStatus.SENDING.name }
                    .forEach { updateMessageStatus(it.id, MessageStatus.FAILED) }
            }
        }
        runCatching {
            val localIdentity = encryptionRepository.getOrCreateLocalIdentity()
            val localBundle = encryptionRepository.getLocalPublicPreKeyBundle()
            (transport as? DemoLoopbackTransport)?.registerLocalPublicBundle(localBundle)
            demoSeeder?.seedIfNeeded(localIdentity, transport as? DemoLoopbackTransport)
            transport.connect(localIdentity.userId)
        }
        initialized = true
        preloadAllChats()
    }

    override fun getCachedChat(chatId: String): Chat? = cachedChatsById[chatId]

    override fun getCachedMessages(chatId: String): List<Message> =
        cachedMessagesByChatId[chatId].orEmpty()

    override fun getCachedMediaBytes(fileName: String): ByteArray? =
        cachedMediaBytes.get(fileName)

    override fun getCachedThumbnail(fileName: String): android.graphics.Bitmap? =
        cachedThumbnails.get(fileName)

    override fun cacheThumbnail(fileName: String, bitmap: android.graphics.Bitmap) {
        if (!bitmap.isRecycled) {
            cachedThumbnails.put(fileName, bitmap)
        }
    }

    override fun preloadAllChats() {
        scope.launch {
            runCatching {
                val chatIds = cachedChatsById.keys.toList()
                chatIds.forEach { chatId ->
                    prepareChatForOpenInternal(chatId, probePresence = false)
                }
            }
        }
    }

    /**
     * Ultra-fast pre-load executed BEFORE starting the slide transition:
     * - Decrypts ONLY the last 30 messages in parallel (<15ms even with 15+ photos).
     * - Immediately probes live peer reachability (foreground online vs retained last-seen).
     * - Defers heavy WebRTC reconnect & disk thumbnail decoding until AFTER the slide glide lands.
     */
    override suspend fun prepareChatForOpen(chatId: String): Unit =
        prepareChatForOpenInternal(chatId, probePresence = true)

    private suspend fun prepareChatForOpenInternal(
        chatId: String,
        probePresence: Boolean
    ): Unit = withContext(Dispatchers.IO) {
        runCatching {
            val chatRow = chatDao.getChatById(chatId)
            inviteLinkManager?.getRoomByChatId(chatId)?.let { room ->
                if (!room.isTerminated && !room.isRemoved && !room.isExpired &&
                    blockedUsersManager?.isBlocked(room.peerUserId) != true
                ) {
                    if (probePresence) {
                        startReachabilityProbe(room)
                    }
                    // Defer heavy WebRTC teardown/reconnect until AFTER the 280ms slide glide finishes
                    scope.launch(Dispatchers.IO) {
                        kotlinx.coroutines.delay(360L)
                        p2pManager?.reconnectFresh(room)
                    }
                }
            }
            if (chatRow != null && !cachedChatsById.containsKey(chatId)) {
                val peer = userDao.getUserById(chatRow.peerUserId)
                if (peer != null) {
                    val preview = unsealPreview(
                        chatRow.encryptedPreviewCiphertext,
                        chatRow.encryptedPreviewIv
                    )
                    cachedChatsById[chatId] = Chat(
                        id = chatRow.id,
                        peerUser = peer.toDomain(),
                        lastMessagePreview = preview,
                        lastMessageTimestamp = chatRow.lastMessageTimestamp,
                        lastMessageSenderId = chatRow.lastMessageSenderId,
                        lastMessageType = chatRow.lastMessageType?.let {
                            runCatching { MessageType.valueOf(it) }.getOrNull()
                        },
                        lastMessageStatus = chatRow.lastMessageStatus?.let {
                            runCatching { MessageStatus.valueOf(it) }.getOrNull()
                        },
                        unreadCount = chatRow.unreadCount,
                        isArchived = chatRow.isArchived,
                        isMuted = chatRow.isMuted,
                        isPinned = chatRow.isPinned,
                        draftText = chatRow.draftText
                    )
                }
            }

            // Load only the latest 30 messages for instant Frame 1; full history loads after slide completes
            val recentEntities = messageDao.getMessagesByChat(chatId).takeLast(30)
            val mapped = coroutineScope {
                recentEntities.map { entity ->
                    async(Dispatchers.Default) { mapMessageEntity(entity) }
                }.awaitAll()
            }
            cachedMessagesByChatId[chatId] = mapped

            // Defer tiny thumbnail pre-warm (280px RGB_565) so slide animation gets 100% CPU/GPU
            val imagePaths = mapped.asReversed()
                .filter { it.type == MessageType.IMAGE && !it.isDeleted && it.mediaPath != null }
                .take(8)
                .mapNotNull { it.mediaPath }
                .filter { cachedThumbnails.get(it) == null }

            if (imagePaths.isNotEmpty()) {
                scope.launch(Dispatchers.IO) {
                    kotlinx.coroutines.delay(320L)
                    imagePaths.map { fileName ->
                        async(Dispatchers.IO) {
                            if (cachedThumbnails.get(fileName) != null) return@async
                            val bytes = cachedMediaBytes.get(fileName)
                                ?: mediaStore.readDecryptedMedia(fileName)?.also {
                                    if (it.size <= 2 * 1024 * 1024) cachedMediaBytes.put(fileName, it)
                                } ?: return@async
                            decodeSampledThumbnail(bytes, 280)?.let { bmp ->
                                cachedThumbnails.put(fileName, bmp)
                            }
                        }
                    }.awaitAll()
                }
            }
        }
    }

    private fun prewarmRecentImages(messages: List<Message>) {
        messages.asReversed()
            .filter { it.type == MessageType.IMAGE && !it.isDeleted && it.mediaPath != null }
            .take(8)
            .forEach { msg ->
                val fileName = msg.mediaPath ?: return@forEach
                if (cachedThumbnails.get(fileName) != null) return@forEach
                val bytes = cachedMediaBytes.get(fileName) ?: mediaStore.readDecryptedMedia(fileName)?.also {
                    if (it.size <= 2 * 1024 * 1024) cachedMediaBytes.put(fileName, it)
                } ?: return@forEach
                decodeSampledThumbnail(bytes, 280)?.let { bmp ->
                    cachedThumbnails.put(fileName, bmp)
                }
            }
    }

    private fun decodeSampledThumbnail(bytes: ByteArray, maxDimPx: Int): android.graphics.Bitmap? {
        return runCatching {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / sample > maxDimPx || bounds.outHeight / sample > maxDimPx) {
                sample *= 2
            }
            val opts = android.graphics.BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
            }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        }.getOrNull()
    }

    private fun mapMessageEntity(entity: MessageEntity): Message {
        val cached = decodedMessageCache[entity.id]
        if (cached != null &&
            cached.isDeleted == entity.isDeleted &&
            cached.mediaFileName == entity.encryptedMediaFileName &&
            cached.iv.contentEquals(entity.sealedContentIv)
        ) {
            return entity.toDomain(
                decryptedContent = cached.plaintext,
                resolvedMediaPath = cached.resolvedMediaPath
            )
        }

        val plaintext = runCatching {
            encryptionRepository.unsealFromStorage(
                entity.sealedContentCiphertext,
                entity.sealedContentIv
            ).toString(Charsets.UTF_8)
        }.getOrDefault("[Unable to decrypt]")

        val mediaFile = if (entity.isDeleted) {
            null
        } else {
            entity.encryptedMediaFileName?.takeIf { mediaStore.exists(it) }
        }
        decodedMessageCache[entity.id] = CachedMessageDecode(
            iv = entity.sealedContentIv.copyOf(),
            isDeleted = entity.isDeleted,
            mediaFileName = entity.encryptedMediaFileName,
            plaintext = plaintext,
            resolvedMediaPath = mediaFile
        )
        return entity.toDomain(
            decryptedContent = plaintext,
            resolvedMediaPath = mediaFile
        )
    }

    override fun observeChats(): Flow<List<Chat>> =
        chatDao.observeChatsWithPeers().map { rows ->
            val mapped = rows.map { row ->
                val preview = unsealPreview(
                    row.chat.encryptedPreviewCiphertext,
                    row.chat.encryptedPreviewIv
                )
                row.toDomain(
                    decryptedPreview = preview,
                    messageCount = if (preview.isNotEmpty() || row.chat.lastMessageType != null) 1 else 0
                )
            }
            mapped.forEach { chat ->
                val isNew = !cachedChatsById.containsKey(chat.id)
                cachedChatsById[chat.id] = chat
                if (isNew) {
                    scope.launch {
                        runCatching {
                            val msgs = messageDao.getMessagesByChat(chat.id).map(::mapMessageEntity)
                            cachedMessagesByChatId[chat.id] = msgs
                            prewarmRecentImages(msgs)
                        }
                    }
                }
            }
            mapped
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
                ).also { chat -> cachedChatsById[chat.id] = chat }
            }
        }.flowOn(Dispatchers.IO)

    override fun observeMessages(chatId: String): Flow<List<Message>> =
        messageDao.observeMessagesByChat(chatId).map { entities ->
            entities.map(::mapMessageEntity).also { list ->
                cachedMessagesByChatId[chatId] = list
            }
        }.flowOn(Dispatchers.IO)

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

    override suspend fun createInviteChat(
        yourName: String,
        chatTitle: String,
        roomType: String,
        expiryDurationMs: Long
    ): Pair<Chat, String> {
        val manager = inviteLinkManager ?: error("Invite link manager unavailable")
        val generated = manager.createInviteRoom(
            creatorDisplayName = yourName,
            chatTitle = chatTitle,
            roomType = roomType,
            expiryDurationMs = expiryDurationMs
        )
        val room = generated.room
        val now = System.currentTimeMillis()
        val roomLabel = if (room.isGroup) "Encrypted Group (max 12)" else "Private Invite Room"
        val peerEntity = UserEntity(
            id = room.peerUserId,
            displayName = room.peerDisplayName,
            phoneNumber = roomLabel,
            about = if (room.isGroup) "Anonymous group room • creator managed" else "Waiting for peer to open invite link...",
            avatarColorHex = if (room.isGroup) 0xFF5E35B1 else 0xFF00A884,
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
        val preview = if (room.isGroup) "Group created • share link to add up to 12 members" else "Invite link created — waiting for peer to join"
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

    override fun getInviteRoom(chatId: String): InviteRoomRecord? =
        inviteLinkManager?.getRoomByChatId(chatId)

    // --- Permanent identity, QR contacts, backup/restore & custom local names ---

    override fun getOwnerProfile(): OwnerProfileRecord? = identitySeedManager?.getOrCreateProfile()

    override fun getOwnerContactLink(): String? = identitySeedManager?.buildContactLink()

    override suspend fun updateOwnerProfile(fullName: String, username: String): OwnerProfileRecord? =
        withContext(Dispatchers.IO) {
            identitySeedManager?.updateProfileNames(fullName, username)
        }

    override suspend fun addPermanentContactFromLink(rawLink: String, customName: String): Chat? =
        withContext(Dispatchers.IO) {
            val seedMgr = identitySeedManager ?: return@withContext null
            val manager = inviteLinkManager ?: return@withContext null
            val owner = seedMgr.getOrCreateProfile()
            val card = seedMgr.parseContactLink(rawLink)
            require(card.id != owner.userId) { "You cannot add yourself as a contact" }
            require(blockedUsersManager?.isBlocked(card.id) != true) {
                "You blocked this user. Unblock them to connect."
            }
            connectionErrorsByChatId.remove(card.id)

            val room = manager.getOrCreatePermanentContactRoom(
                localUserId = owner.userId,
                localDisplayName = owner.fullName,
                localEcPubBase64 = owner.ecPubBase64,
                localEcPrivBase64 = owner.ecPrivBase64,
                peerUserId = card.id,
                peerDisplayName = card.n.ifBlank { card.u.ifBlank { "Vault User" } },
                peerEcPubBase64 = card.p
            )
            val peerInbox = IdentitySeedManager.deriveInboxTopic(card.id, card.p)
            val existingUser = userDao.getUserById(card.id)
            val now = System.currentTimeMillis()
            val peerEntity = (existingUser ?: UserEntity(
                id = card.id,
                displayName = card.n.ifBlank { card.u.ifBlank { "Vault User" } },
                phoneNumber = if (card.u.isNotBlank()) "@${card.u}" else "ID: ${card.h}",
                about = "Permanent E2EE contact • #${card.h}",
                avatarColorHex = 0xFF008069,
                isOnline = false,
                isTyping = false,
                lastSeenAt = now,
                ecIdentityPublicKeyBase64 = card.p,
                rsaPublicKeyBase64 = "",
                signedPreKeyId = 1,
                signedPreKeyPublicBase64 = card.p,
                signedPreKeySignatureBase64 = "",
                safetyNumber = computeRoomSafetyCode(room.roomId, room.roomKeyBase64),
                isVerified = true,
                username = card.u,
                hashId = card.h,
                customName = customName.trim(),
                inboxTopic = peerInbox,
                isPermanentContact = true
            )).copy(
                displayName = card.n.ifBlank { existingUser?.displayName ?: "Vault User" },
                username = card.u.ifBlank { existingUser?.username.orEmpty() },
                hashId = card.h.ifBlank { existingUser?.hashId.orEmpty() },
                customName = customName.trim().ifEmpty { existingUser?.customName.orEmpty() },
                inboxTopic = peerInbox,
                isPermanentContact = true,
                ecIdentityPublicKeyBase64 = card.p
            )
            val existingChat = chatDao.getChatById(room.chatId)
            val preview = "Connected permanently via QR • #${card.h}"
            val (prevCt, prevIv) = encryptionRepository.sealForStorage(preview.toByteArray(Charsets.UTF_8))
            val chatEntity = existingChat ?: ChatEntity(
                id = room.chatId,
                peerUserId = peerEntity.id,
                encryptedPreviewCiphertext = prevCt,
                encryptedPreviewIv = prevIv,
                lastMessageTimestamp = now,
                lastMessageSenderId = null,
                lastMessageType = null,
                lastMessageStatus = null,
                unreadCount = 0,
                isArchived = false,
                isMuted = false,
                isPinned = false,
                draftText = ""
            )
            database.withTransaction {
                userDao.upsertUser(peerEntity)
                chatDao.upsertChat(chatEntity)
            }
            inviteRelayClient?.ensureSubscribed(room.topic)

            // Only notify the peer with CONTACT_HELLO when this contact/chat is actually new
            // (prevents duplicate "added you securely" notifications when opening an existing chat).
            if (existingChat == null) {
                val helloPacket = InviteWireInnerPacket(
                    kind = "CONTACT_HELLO",
                    msgId = "hello_${owner.userId.take(12)}_${now}",
                    senderId = owner.userId,
                    senderName = owner.fullName,
                    senderEcPub = owner.ecPubBase64,
                    username = owner.username,
                    userId = owner.userId,
                    hashId = owner.hashId,
                    ts = now
                )
                val inboxBlob = manager.encryptForInbox(
                    senderEcPrivBase64 = owner.ecPrivBase64,
                    recipientEcPubBase64 = card.p,
                    recipientUserId = card.id,
                    packet = helloPacket
                )
                scope.launch { inviteRelayClient?.publish(peerInbox, inboxBlob) }
            }

            Chat(
                id = room.chatId,
                peerUser = peerEntity.toDomain(),
                lastMessagePreview = preview,
                lastMessageTimestamp = chatEntity.lastMessageTimestamp,
                lastMessageSenderId = chatEntity.lastMessageSenderId,
                lastMessageType = null,
                lastMessageStatus = null,
                unreadCount = chatEntity.unreadCount
            ).also { cachedChatsById[it.id] = it }
        }

    override fun lookupExistingContact(rawLink: String): Pair<String?, String?> {
        val seedMgr = identitySeedManager ?: return null to null
        return runCatching {
            val card = seedMgr.parseContactLink(rawLink)
            val existingPeer = cachedChatsById.values.firstOrNull { it.peerUser.id == card.id }?.peerUser
            val existingName = existingPeer?.let { it.customName.ifBlank { it.displayName } }
            val qrProfileName = card.n.ifBlank { card.u }.ifBlank { null }
            existingName to qrProfileName
        }.getOrDefault(null to null)
    }

    override fun getRelayServerUrl(): String =
        inviteRelayClient?.getHttpBaseUrl() ?: InviteRelayClient.DEFAULT_HTTP_URL

    override fun updateRelayServerUrl(url: String) {
        val clean = url.trim().trimEnd('/').ifEmpty { InviteRelayClient.DEFAULT_HTTP_URL }
        val normalized = if (clean.startsWith("http://") || clean.startsWith("https://")) {
            clean
        } else {
            "https://$clean"
        }
        runCatching {
            appContext?.let { ctx ->
                val file = java.io.File(ctx.noBackupFilesDir, "relay_url.txt")
                if (normalized == InviteRelayClient.DEFAULT_HTTP_URL) {
                    file.delete()
                } else {
                    file.writeText(normalized)
                }
            }
        }
        inviteRelayClient?.updateServerUrl(normalized)
    }

    override fun getLastRelayError(): String? = inviteRelayClient?.lastPublishError

    override fun isUserBlocked(userId: String): Boolean =
        blockedUsersManager?.isBlocked(userId) == true

    override fun getBlockedUsers(): List<BlockedUserRecord> =
        blockedUsersManager?.getBlockedUsers().orEmpty()

    override suspend fun blockUser(userId: String, hashId: String, savedName: String, username: String) =
        withContext(Dispatchers.IO) {
            val existing = userDao.getUserById(userId)
            blockedUsersManager?.blockUser(
                BlockedUserRecord(
                    userId = userId,
                    hashId = hashId.ifBlank { existing?.hashId.orEmpty() },
                    savedName = savedName.ifBlank { existing?.customName?.ifBlank { existing.displayName } ?: "Vault User" },
                    username = username.ifBlank { existing?.username.orEmpty() }
                )
            )
            // Mark any existing room offline immediately
            userDao.setPresence(userId, false, System.currentTimeMillis())
        }

    override suspend fun unblockUser(userId: String) = withContext(Dispatchers.IO) {
        blockedUsersManager?.unblockUser(userId)
        connectionErrorsByChatId.clear()
    }

    override fun getLastConnectionError(chatId: String): String? = connectionErrorsByChatId[chatId]

    override suspend fun searchLocalMessages(query: String): List<Message> = withContext(Dispatchers.IO) {
        val needle = query.trim().lowercase()
        if (needle.length < 2) return@withContext emptyList()
        val results = mutableListOf<Message>()
        val chats = cachedChatsById.values.toList()
            .ifEmpty { chatDao.getChatById("").let { emptyList() } }
        val chatIds = if (chats.isNotEmpty()) {
            chats.map { it.id }
        } else {
            inviteLinkManager?.getAllRooms()?.map { it.chatId }.orEmpty()
        }
        val allChatIds = (chatIds + cachedMessagesByChatId.keys).distinct()
        for (cid in allChatIds) {
            val msgs = cachedMessagesByChatId[cid]
                ?: messageDao.getMessagesByChat(cid).map { mapMessageEntity(it) }
                    .also { cachedMessagesByChatId[cid] = it }
            for (m in msgs) {
                if (m.isDeleted || m.isSystemMessage) continue
                val textMatch = m.content.lowercase().contains(needle)
                val fileMatch = m.originalFileName?.lowercase()?.contains(needle) == true
                val typeMatch = when (m.type) {
                    MessageType.IMAGE -> needle == "photo" || needle == "image" || needle == "pic"
                    MessageType.VIDEO -> needle == "video"
                    MessageType.VOICE_NOTE -> needle == "voice" || needle == "audio"
                    MessageType.FILE -> needle == "file" || needle == "doc" || needle == "document"
                    else -> false
                }
                if (textMatch || fileMatch || typeMatch) {
                    results.add(m)
                    if (results.size >= 40) return@withContext results.sortedByDescending { it.timestamp }
                }
            }
        }
        results.sortedByDescending { it.timestamp }
    }

    override suspend fun updateContactCustomName(userId: String, customName: String) {
        withContext(Dispatchers.IO) {
            userDao.updateCustomName(userId, customName.trim())
            cachedChatsById.values.filter { it.peerUser.id == userId }.forEach { chat ->
                cachedChatsById[chat.id] = chat.copy(peerUser = chat.peerUser.copy(customName = customName.trim()))
            }
        }
    }

    override suspend fun restoreAccountFromPhrase(phrase: String): OwnerProfileRecord? =
        withContext(Dispatchers.IO) {
            val seedMgr = identitySeedManager ?: return@withContext null
            val restored = seedMgr.restoreFromPhrase(phrase)
            inviteRelayClient?.ensureSubscribed(restored.inboxTopic, subscribePresence = false)
            restored
        }

    override suspend fun exportEncryptedBackup(passphrase: String): ByteArray =
        withContext(Dispatchers.IO) {
            val seedMgr = identitySeedManager ?: error("Identity manager unavailable")
            val contacts = userDao.getPermanentContacts().map { u ->
                BackupContactEntry(
                    userId = u.id,
                    hashId = u.hashId,
                    displayName = u.displayName,
                    customName = u.customName,
                    username = u.username,
                    ecPubBase64 = u.ecIdentityPublicKeyBase64,
                    inboxTopic = u.inboxTopic
                )
            }
            seedMgr.exportEncryptedBackup(passphrase, contacts)
        }

    override suspend fun importEncryptedBackup(bytes: ByteArray, passphrase: String): OwnerProfileRecord? =
        withContext(Dispatchers.IO) {
            val seedMgr = identitySeedManager ?: return@withContext null
            val manager = inviteLinkManager ?: return@withContext null
            val (profile, contacts) = seedMgr.importEncryptedBackup(bytes, passphrase)
            inviteRelayClient?.ensureSubscribed(profile.inboxTopic, subscribePresence = false)
            contacts.forEach { c ->
                val link = seedMgr.buildContactLink(
                    OwnerProfileRecord(
                        fullName = c.displayName,
                        username = c.username,
                        userId = c.userId,
                        hashId = c.hashId,
                        ecPubBase64 = c.ecPubBase64,
                        ecPrivBase64 = "",
                        inboxTopic = c.inboxTopic,
                        seedHex = "",
                        recoveryPhrase = ""
                    )
                )
                runCatching { addPermanentContactFromLink(link, c.customName) }
            }
            profile
        }

    // --- Room governance (Group creator controls + Private disappearing messages) ---

    override suspend fun setGroupMemberCanSend(chatId: String, memberSenderId: String, canSend: Boolean) {
        val manager = inviteLinkManager ?: return
        val room = manager.getRoomByChatId(chatId) ?: return
        if (!room.isGroup || !room.isCreator) return
        val updated = manager.setMemberCanSend(chatId, memberSenderId, canSend) ?: return
        val pkt = InviteWireInnerPacket(
            kind = "MEMBER_PERMISSION",
            msgId = "mperm_${memberSenderId}_${System.currentTimeMillis()}",
            senderId = updated.localSenderId,
            senderName = updated.localDisplayName,
            targetSenderId = memberSenderId,
            canSend = canSend,
            ts = System.currentTimeMillis()
        )
        p2pManager?.sendDirectPacket(updated, pkt)
        val targetName = updated.members.find { it.senderId == memberSenderId }?.displayName ?: "Member"
        val notice = if (canSend) "$targetName can send messages again" else "$targetName is now read-only"
        insertSystemMessage(chatId, notice)
    }

    override suspend fun removeGroupMember(chatId: String, memberSenderId: String) {
        val manager = inviteLinkManager ?: return
        val room = manager.getRoomByChatId(chatId) ?: return
        if (!room.isGroup || !room.isCreator) return
        val targetName = room.members.find { it.senderId == memberSenderId }?.displayName ?: "Member"
        val updated = manager.removeGroupMember(chatId, memberSenderId) ?: return
        val pkt = InviteWireInnerPacket(
            kind = "MEMBER_REMOVED",
            msgId = "mrem_${memberSenderId}_${System.currentTimeMillis()}",
            senderId = updated.localSenderId,
            senderName = updated.localDisplayName,
            targetSenderId = memberSenderId,
            ts = System.currentTimeMillis()
        )
        p2pManager?.sendDirectPacket(updated, pkt)
        insertSystemMessage(chatId, "$targetName was removed from the group")
    }

    override suspend fun terminateRoom(chatId: String) {
        val manager = inviteLinkManager ?: return
        val room = manager.getRoomByChatId(chatId) ?: return
        if (!room.isCreator) return
        val pkt = InviteWireInnerPacket(
            kind = "ROOM_TERMINATED",
            msgId = "term_${room.roomId}_${System.currentTimeMillis()}",
            senderId = room.localSenderId,
            senderName = room.localDisplayName,
            ts = System.currentTimeMillis()
        )
        p2pManager?.sendDirectPacket(room, pkt)
        deleteChat(chatId)
    }

    override suspend fun setPrivateMessageExpiry(chatId: String, durationMs: Long) {
        val manager = inviteLinkManager ?: return
        val room = manager.getRoomByChatId(chatId) ?: return
        if (room.isGroup) return
        val updated = manager.setMessageExpiryDuration(chatId, durationMs) ?: return
        val pkt = InviteWireInnerPacket(
            kind = "MSG_EXPIRY_CHANGED",
            msgId = "mexp_${System.currentTimeMillis()}",
            senderId = updated.localSenderId,
            senderName = updated.localDisplayName,
            durationMs = durationMs,
            ts = System.currentTimeMillis()
        )
        p2pManager?.sendDirectPacket(updated, pkt)
        val notice = "${updated.localDisplayName} changed disappearing messages to ${formatExpiryLabel(durationMs)}"
        insertSystemMessage(chatId, notice)
    }

    override suspend fun purgeExpiredMessagesAndRooms() {
        val now = System.currentTimeMillis()
        // 1) Purge disappeared private messages & their encrypted media files
        val expiredMsgs = messageDao.getExpiredMessages(now)
        if (expiredMsgs.isNotEmpty()) {
            val files = expiredMsgs.mapNotNull { it.encryptedMediaFileName }
            files.forEach {
                cachedMediaBytes.remove(it)
                cachedThumbnails.remove(it)
            }
            expiredMsgs.mapNotNull { it.transferId }.forEach { p2pManager?.clearTransferState(it) }
            messageDao.deleteExpiredMessages(now)
            mediaStore.deleteAllMedia(files)
        }
        // 2) Purge media & lock expired GROUP rooms
        inviteLinkManager?.getAllRooms()?.forEach { room ->
            if (room.isGroup && room.isExpired && !room.isTerminated) {
                val msgs = messageDao.getMessagesByChat(room.chatId)
                val files = msgs.mapNotNull { it.encryptedMediaFileName }
                files.forEach {
                    cachedMediaBytes.remove(it)
                    cachedThumbnails.remove(it)
                }
                msgs.mapNotNull { it.transferId }.forEach { p2pManager?.clearTransferState(it) }
                mediaStore.deleteAllMedia(files)
                inviteLinkManager.markRoomTerminated(room.chatId)
                inviteRelayClient?.unsubscribe(room.topic)
                insertSystemMessage(room.chatId, "This group room has expired and all files were removed")
            }
        }
    }

    private suspend fun insertCallLogMessage(
        chatId: String,
        text: String,
        isOutgoing: Boolean,
        senderId: String,
        recipientId: String,
        timestamp: Long = System.currentTimeMillis()
    ) {
        val msgId = "call_${UUID.randomUUID().toString().replace("-", "").take(14)}"
        val (sealedCt, sealedIv) = encryptionRepository.sealForStorage(text.toByteArray(Charsets.UTF_8))
        val entity = MessageEntity(
            id = msgId,
            chatId = chatId,
            senderId = senderId,
            recipientId = recipientId,
            sealedContentCiphertext = sealedCt,
            sealedContentIv = sealedIv,
            type = MessageType.SYSTEM.name,
            status = MessageStatus.DELIVERED.name,
            timestamp = timestamp,
            isOutgoing = isOutgoing,
            encryptedMediaFileName = null,
            mediaMimeType = null,
            mediaDurationMs = 0L,
            waveformCsv = "",
            wireIvHexPrefix = "",
            ratchetIndex = 0,
            dhRatchetStep = 0,
            keyExchangeMode = "P2P DTLS-SRTP",
            isSystemMessage = true
        )
        val chat = chatDao.getChatById(chatId)
        database.withTransaction {
            messageDao.upsertMessage(entity)
            chatDao.updateLastMessage(
                chatId = chatId,
                ciphertext = sealedCt,
                iv = sealedIv,
                timestamp = timestamp,
                senderId = senderId,
                type = MessageType.SYSTEM.name,
                status = MessageStatus.DELIVERED.name,
                unreadCount = chat?.unreadCount ?: 0
            )
        }
    }

    private suspend fun insertSystemMessage(chatId: String, text: String, timestamp: Long = System.currentTimeMillis()) {
        val msgId = "sys_${UUID.randomUUID().toString().replace("-", "").take(14)}"
        val (sealedCt, sealedIv) = encryptionRepository.sealForStorage(text.toByteArray(Charsets.UTF_8))
        val entity = MessageEntity(
            id = msgId,
            chatId = chatId,
            senderId = "system",
            recipientId = EncryptionRepository.LOCAL_USER_ID,
            sealedContentCiphertext = sealedCt,
            sealedContentIv = sealedIv,
            type = MessageType.SYSTEM.name,
            status = MessageStatus.DELIVERED.name,
            timestamp = timestamp,
            isOutgoing = false,
            encryptedMediaFileName = null,
            mediaMimeType = null,
            mediaDurationMs = 0L,
            waveformCsv = "",
            wireIvHexPrefix = "",
            ratchetIndex = 0,
            dhRatchetStep = 0,
            keyExchangeMode = "System",
            isSystemMessage = true
        )
        val chat = chatDao.getChatById(chatId)
        database.withTransaction {
            messageDao.upsertMessage(entity)
            chatDao.updateLastMessage(
                chatId = chatId,
                ciphertext = sealedCt,
                iv = sealedIv,
                timestamp = timestamp,
                senderId = "system",
                type = MessageType.SYSTEM.name,
                status = MessageStatus.DELIVERED.name,
                unreadCount = chat?.unreadCount ?: 0
            )
        }
    }

    private fun formatExpiryLabel(durationMs: Long): String = when {
        durationMs <= 0L -> "Off"
        durationMs <= 12L * 3600_000L -> "12h"
        durationMs <= 24L * 3600_000L -> "24h"
        durationMs <= 7L * 24L * 3600_000L -> "7d"
        else -> "30d"
    }

    private suspend fun handleIncomingInviteFrame(frame: RelayIncomingFrame) {
        val manager = inviteLinkManager ?: return
        val seedMgr = identitySeedManager
        // Route permanent contact packets arriving on owner's public inbox topic
        if (seedMgr != null) {
            val owner = seedMgr.getOrCreateProfile()
            if (frame.topic == owner.inboxTopic) {
                val hello = manager.decryptFromInbox(owner.userId, owner.ecPrivBase64, frame.opaquePayload) ?: return
                if (hello.senderId == owner.userId || !processedInviteMsgIds.add(hello.msgId)) return
                if (hello.kind == "CONTACT_HELLO" && hello.userId.isNotBlank() && hello.senderEcPub.isNotBlank()) {
                    handleIncomingContactHello(owner, hello, notifyAsNewContact = true)
                } else if (hello.kind == "PEER_WAKE" && hello.userId.isNotBlank() && hello.senderEcPub.isNotBlank()) {
                    // Silent wake ping when peer sends a message after we deleted the chat (no "added you" notification!)
                    handleIncomingContactHello(owner, hello, notifyAsNewContact = false)
                } else if (hello.kind == "CONNECTION_DENIED" && hello.userId.isNotBlank()) {
                    val roomForPeer = manager.getAllRooms().firstOrNull { it.peerUserId == hello.userId }
                    if (roomForPeer != null) {
                        connectionErrorsByChatId[roomForPeer.chatId] = "You can't connect to this user"
                        userDao.setPresence(roomForPeer.peerUserId, false, System.currentTimeMillis())
                    }
                }
                return
            }
        }
        val room = manager.getRoomByTopic(frame.topic) ?: return
        if (blockedUsersManager?.isBlocked(room.peerUserId) == true) {
            // Silently ignore all frames from blocked users
            return
        }
        val packet = manager.decryptWirePacket(room, frame.opaquePayload) ?: return

        // Ignore our own echoed frames from the relay
        if (packet.senderId == room.localSenderId) return
        if (!processedInviteMsgIds.add(packet.msgId)) return

        // Skip stale ephemeral signaling/status packets replayed from relay history
        val isCallSignal = packet.kind == "CALL_OFFER" ||
            packet.kind == "CALL_ANSWER" ||
            packet.kind == "CALL_ICE" ||
            packet.kind == "CALL_RINGING" ||
            packet.kind == "CALL_REJECT" ||
            packet.kind == "CALL_END" ||
            packet.kind == "CALL_TOGGLE_MEDIA"
        val isEphemeral = isCallSignal ||
            packet.kind == "PEER_ONLINE" ||
            packet.kind == "PEER_ONLINE_ACK" ||
            packet.kind == "PEER_OFFLINE" ||
            packet.kind == "SYNC_PENDING" ||
            packet.kind == "RTC_OFFER" ||
            packet.kind == "RTC_ANSWER" ||
            packet.kind == "RTC_ICE" ||
            packet.kind == "TYPING" ||
            packet.kind == "FILE_REQUEST" ||
            packet.kind == "FILE_RESEND_REQUEST"
        if (isEphemeral && !frame.isRetained && !frame.isPresence && frame.serverTimeSec > 0L) {
            val ageSec = (System.currentTimeMillis() / 1000L) - frame.serverTimeSec
            val maxAge = if (packet.kind == "CALL_OFFER") 45L else 120L
            if (ageSec > maxAge) {
                processedInviteMsgIds.remove(packet.msgId)
                return
            }
        }

        // MQTT-WSS carries ONLY connection-status, receipts & WebRTC signaling (plus initial pairing).
        // Zero messages, zero files, zero audio/video ever touch any server.
        when (packet.kind) {
            "JOIN_ACCEPT", "RTC_OFFER", "RTC_ANSWER", "RTC_ICE" -> {
                handleVerifiedRoomPacket(room, packet, frame.opaquePayload.take(16).uppercase())
            }

            "RECEIPT" -> {
                val status = runCatching { MessageStatus.valueOf(packet.receiptStatus) }.getOrNull() ?: return
                if (status == MessageStatus.READ) {
                    markPeerLiveReachable(room)
                }
                if (packet.receiptTargetMsgId.isNotBlank()) {
                    updateMessageStatus(packet.receiptTargetMsgId, status)
                }
            }

            "TYPING" -> {
                processedInviteMsgIds.remove(packet.msgId)
                if (packet.isTyping) {
                    markPeerLiveReachable(room)
                }
                userRepository.setTypingStatus(room.peerUserId, packet.isTyping)
            }

            "CALL_OFFER", "CALL_ANSWER", "CALL_ICE", "CALL_RINGING",
            "CALL_REJECT", "CALL_END", "CALL_TOGGLE_MEDIA" -> {
                if (!room.isGroup && !room.isTerminated && !room.isRemoved && !room.isExpired) {
                    callManager?.handleCallSignal(room, packet)
                }
            }

            "CALL_MISSED" -> {
                if (!room.isGroup && !room.isTerminated && !room.isRemoved && !room.isExpired) {
                    handleIncomingMissedCall(room, packet)
                }
            }

            "CALL_MISSED_ACK" -> {
                if (packet.sessionNonce.isNotBlank()) {
                    ensurePendingMissedCallsLoaded()
                    if (pendingMissedCalls.remove(packet.sessionNonce) != null) {
                        persistPendingMissedCalls()
                    }
                }
            }

            "PEER_ONLINE" -> {
                processedInviteMsgIds.remove(packet.msgId)
                val now = System.currentTimeMillis()
                if (frame.isRetained) {
                    // Do NOT blindly trust a retained PEER_ONLINE as currently online (peer may have been
                    // force-killed before onPause ran). Store its timestamp only as a <=12h fallback.
                    val cleanTs = sanitizeLastSeen(packet.ts, now)
                    if (cleanTs > 0L && cleanTs > (lastKnownOfflineTsByPeer[room.peerUserId] ?: 0L)) {
                        lastKnownOfflineTsByPeer[room.peerUserId] = cleanTs
                    }
                    if (com.vaultchat.app.core.notification.VaultChatNotifier.activeChatId == room.chatId) {
                        sendPresencePing(room)
                    }
                    return
                }
                android.util.Log.i("VaultChatP2P", "PEER_ONLINE received chat=${room.chatId}")
                markPeerLiveReachable(room, now)
                if (com.vaultchat.app.core.notification.VaultChatNotifier.isAppInForeground) {
                    sendPresenceAck(room)
                }
                scope.launch { flushPendingMissedCalls(room) }
                val rtc = p2pManager ?: return
                if (rtc.isChannelOpen(room.chatId)) {
                    flushPendingOutgoingPackets(room)
                } else if (room.localSenderId < room.peerUserId) {
                    // Single deterministic offerer (smaller userId) avoids simultaneous double-offer glare
                    rtc.ensureConnectionAsOfferer(room)
                }
            }

            "PEER_ONLINE_ACK" -> {
                processedInviteMsgIds.remove(packet.msgId)
                markPeerLiveReachable(room)
                scope.launch { flushPendingMissedCalls(room) }
                val rtc = p2pManager ?: return
                if (rtc.isChannelOpen(room.chatId)) {
                    flushPendingOutgoingPackets(room)
                }
            }

            "PEER_OFFLINE" -> {
                processedInviteMsgIds.remove(packet.msgId)
                val now = System.currentTimeMillis()
                val lastLive = lastLiveReachableByChatMs[room.chatId] ?: 0L
                // Ignore a stale retained offline timestamp older than a newer live online event
                if (frame.isRetained && packet.ts > 0L && lastLive > packet.ts) {
                    return
                }
                userDao.setTypingStatus(room.peerUserId, false)
                lastLiveReachableByChatMs.remove(room.chatId)
                val cleanTs = sanitizeLastSeen(packet.ts, now)
                if (cleanTs > 0L) {
                    lastKnownOfflineTsByPeer[room.peerUserId] = cleanTs
                } else {
                    lastKnownOfflineTsByPeer.remove(room.peerUserId)
                }
                userDao.setPresence(room.peerUserId, false, cleanTs)
            }

            "CONNECTION_DENIED" -> {
                processedInviteMsgIds.remove(packet.msgId)
                connectionErrorsByChatId[room.chatId] = "You can't connect to this user"
                userDao.setPresence(room.peerUserId, false, System.currentTimeMillis())
            }

            else -> {
                // Ignore any legacy message/file packets from ntfy.sh — all content is direct P2P only.
                processedInviteMsgIds.remove(packet.msgId)
            }
        }
    }

    override fun setLocalPresenceOnline(isOnline: Boolean) {
        val manager = inviteLinkManager ?: return
        val relay = inviteRelayClient ?: return
        val now = System.currentTimeMillis()
        scope.launch {
            val rooms = manager.getAllRooms()
            for (room in rooms) {
                if (room.isTerminated || room.isRemoved || room.isExpired) continue
                if (blockedUsersManager?.isBlocked(room.peerUserId) == true) continue
                val kind = if (isOnline) "PEER_ONLINE" else "PEER_OFFLINE"
                val pkt = InviteWireInnerPacket(
                    kind = kind,
                    msgId = "${if (isOnline) "on" else "off"}_${room.localSenderId.take(8)}_$now",
                    senderId = room.localSenderId,
                    ts = now
                )
                val blob = manager.encryptWirePacket(room, pkt)
                // Always persist ONLY our encrypted presence timestamp on our own retained sub-topic
                // (`<roomTopic>/p/<localSenderId>`) so peers opening our chat later see last-seen time.
                relay.publish("${room.topic}/p/${room.localSenderId}", blob, retain = true)
                // Also notify currently online peers immediately via DataChannel + live room topic.
                val sentDirect = p2pManager?.sendDirectPacket(room, pkt) == true
                if (!sentDirect || !isOnline) {
                    relay.publish(room.topic, blob, retain = false)
                }
            }
        }
    }

    private fun sanitizeLastSeen(ts: Long, now: Long = System.currentTimeMillis()): Long {
        if (ts <= 0L) return 0L
        // Reject wildly future clocks (>5m ahead) and enforce the 12-hour client retention window.
        if (ts - now > 5L * 60_000L) return 0L
        val age = now - ts
        if (age > PRESENCE_TTL_MS) return 0L
        return minOf(ts, now)
    }

    private suspend fun markPeerLiveReachable(room: InviteRoomRecord, now: Long = System.currentTimeMillis()) {
        lastLiveReachableByChatMs[room.chatId] = now
        userDao.setPresence(room.peerUserId, true, now)
    }

    private fun sendPresenceAck(room: InviteRoomRecord) {
        val now = System.currentTimeMillis()
        val prev = lastPresenceAckByChatMs[room.chatId] ?: 0L
        if (now - prev < 500L) return
        lastPresenceAckByChatMs[room.chatId] = now
        val ack = InviteWireInnerPacket(
            kind = "PEER_ONLINE_ACK",
            msgId = "onack_${room.localSenderId.take(8)}_$now",
            senderId = room.localSenderId,
            ts = now
        )
        scope.launch { sendStatusPacketFast(room, ack) }
    }

    private fun startReachabilityProbe(room: InviteRoomRecord) {
        val probeStartMs = System.currentTimeMillis()
        inviteRelayClient?.ensureSubscribed(room.topic)
        reachabilityProbeJobs.remove(room.chatId)?.cancel()
        reachabilityProbeJobs[room.chatId] = scope.launch {
            val lastLive = lastLiveReachableByChatMs[room.chatId] ?: 0L
            val isFreshlyVerified = probeStartMs - lastLive <= LIVE_REACHABLE_FRESH_MS
            if (!isFreshlyVerified) {
                val cachedUser = userDao.getUserById(room.peerUserId)
                val cachedOfflineTs = lastKnownOfflineTsByPeer[room.peerUserId]
                    ?: if (cachedUser != null && !cachedUser.isOnline) cachedUser.lastSeenAt else 0L
                val cleanTs = sanitizeLastSeen(cachedOfflineTs, probeStartMs)
                userDao.setPresence(room.peerUserId, false, cleanTs)
            }
            sendPresencePing(room, force = true)
            delay(REACHABILITY_PROBE_TIMEOUT_MS)
            val updatedLive = lastLiveReachableByChatMs[room.chatId] ?: 0L
            if (updatedLive < probeStartMs) {
                val currentUser = userDao.getUserById(room.peerUserId)
                if (currentUser?.isOnline == true) {
                    val fallbackTs = sanitizeLastSeen(
                        lastKnownOfflineTsByPeer[room.peerUserId] ?: 0L,
                        System.currentTimeMillis()
                    )
                    userDao.setPresence(room.peerUserId, false, fallbackTs)
                }
            }
        }
    }

    /**
     * Fast status/receipt sender (strictly metadata only — zero message/file bytes ever leave P2P):
     * prefers direct WebRTC DataChannel (1-5ms) and immediately falls back to persistent MQTT-over-WSS (~50ms).
     */
    private suspend fun sendStatusPacketFast(room: InviteRoomRecord, packet: InviteWireInnerPacket): Boolean {
        if (p2pManager?.sendDirectPacket(room, packet) == true) return true
        val manager = inviteLinkManager ?: return false
        val relay = inviteRelayClient ?: return false
        return runCatching {
            val blob = manager.encryptWirePacket(room, packet)
            relay.publish(room.topic, blob)
        }.getOrDefault(false)
    }

    private suspend fun sendPresencePing(room: InviteRoomRecord, force: Boolean = false) {
        val manager = inviteLinkManager ?: return
        if (room.isTerminated || room.isRemoved || room.isExpired) return
        val now = System.currentTimeMillis()
        val prev = lastPresencePingByChatMs[room.chatId] ?: 0L
        if (!force && now - prev < 800L) return
        lastPresencePingByChatMs[room.chatId] = now
        val ping = InviteWireInnerPacket(
            kind = "PEER_ONLINE",
            msgId = "on_${room.localSenderId}_$now",
            senderId = room.localSenderId,
            ts = now
        )
        android.util.Log.i("VaultChatP2P", "Sending PEER_ONLINE ping chat=${room.chatId} force=$force")
        val sentDirect = p2pManager?.sendDirectPacket(room, ping) == true
        val blob = manager.encryptWirePacket(room, ping)
        if (!sentDirect || force) {
            scope.launch { inviteRelayClient?.publish(room.topic, blob, retain = false) }
        }
        // For permanent contacts, also send an encrypted status wake ping to their permanent inbox
        // so if they deleted this chat earlier, they silently restore it and receive our real message text.
        if (room.isPermanentContact && !room.peerEcPubBase64.isNullOrBlank()) {
            val owner = identitySeedManager?.getOrCreateProfile()
            if (owner != null) {
                val peerInbox = IdentitySeedManager.deriveInboxTopic(room.peerUserId, room.peerEcPubBase64)
                val wakePacket = InviteWireInnerPacket(
                    kind = "PEER_WAKE",
                    msgId = "wake_${owner.userId.take(12)}_$now",
                    senderId = owner.userId,
                    senderName = owner.fullName,
                    senderEcPub = owner.ecPubBase64,
                    username = owner.username,
                    userId = owner.userId,
                    hashId = owner.hashId,
                    ts = now
                )
                val wakeBlob = manager.encryptForInbox(
                    senderEcPrivBase64 = owner.ecPrivBase64,
                    recipientEcPubBase64 = room.peerEcPubBase64,
                    recipientUserId = room.peerUserId,
                    packet = wakePacket
                )
                scope.launch { inviteRelayClient?.publish(peerInbox, wakeBlob) }
            }
        }
    }

    private suspend fun hasPendingOutgoingData(chatId: String): Boolean {
        ensurePendingDeletesLoaded()
        if (pendingDeletes.values.any { it.chatId == chatId }) return true
        ensurePendingMissedCallsLoaded()
        if (pendingMissedCalls.values.any { it.chatId == chatId }) return true
        if (pendingReadReceiptsByChat[chatId]?.isNotEmpty() == true) return true
        val pendingTexts = messageDao.getMessagesByChat(chatId).any {
            it.isOutgoing && !it.isDeleted && it.type == MessageType.TEXT.name &&
                (it.status == MessageStatus.FAILED.name || it.status == MessageStatus.SENDING.name)
        }
        if (pendingTexts) return true
        if (messageDao.getPendingOutgoingFilesForChat(chatId).isNotEmpty()) return true
        return messageDao.getPendingIncomingFilesForChat(chatId).isNotEmpty()
    }

    private suspend fun flushPendingOutgoingPackets(room: InviteRoomRecord) {
        val rtc = p2pManager ?: return
        if (!rtc.isChannelOpen(room.chatId)) return
        // 1) Flush all queued/offline encrypted TEXT messages stored locally on sender's phone
        val pendingTexts = messageDao.getMessagesByChat(room.chatId)
            .filter {
                it.isOutgoing && !it.isDeleted && it.type == MessageType.TEXT.name &&
                    (it.status == MessageStatus.FAILED.name || it.status == MessageStatus.SENDING.name)
            }
            .sortedBy { it.timestamp }
        for (entity in pendingTexts) {
            val plaintext = runCatching {
                encryptionRepository.unsealFromStorage(entity.sealedContentCiphertext, entity.sealedContentIv)
                    .toString(Charsets.UTF_8)
            }.getOrDefault("")
            val packet = InviteWireInnerPacket(
                kind = "TEXT",
                msgId = entity.id,
                senderId = room.localSenderId,
                senderName = room.localDisplayName,
                body = plaintext,
                seq = entity.ratchetIndex,
                ts = entity.timestamp
            )
            if (rtc.sendDirectPacket(room, packet)) {
                updateMessageStatus(entity.id, MessageStatus.SENT)
            }
        }
        // 2) Re-send pending outgoing encrypted media FILE_OFFERs directly over P2P
        val outgoingFiles = messageDao.getPendingOutgoingFilesForChat(room.chatId)
        for (entity in outgoingFiles) {
            val tid = entity.transferId ?: continue
            val mediaFile = entity.encryptedMediaFileName
            if (mediaFile != null && mediaStore.exists(mediaFile)) {
                if (publishFileOffer(room, entity)) {
                    updateMessageStatus(entity.id, MessageStatus.SENT)
                    messageDao.updateFileTransferState(tid, FileTransferState.WAITING_FOR_PEER.name)
                }
            } else {
                messageDao.updateFileTransferState(tid, FileTransferState.CACHE_EXPIRED.name)
            }
        }
        // 3) Request/resume any pending incoming files directly over P2P
        val incomingFiles = messageDao.getPendingIncomingFilesForChat(room.chatId)
        for (entity in incomingFiles) {
            val tid = entity.transferId ?: continue
            requestFileTransfer(room.chatId, tid)
        }
        // 4) Flush queued offline DELETE_FOR_EVERYONE commands (kept until DELETE_ACK returns)
        ensurePendingDeletesLoaded()
        val cutoff = System.currentTimeMillis() - 30L * 24L * 3600_000L
        val deletesForChat = pendingDeletes.values.filter { it.chatId == room.chatId }
        for (del in deletesForChat) {
            if (del.ts < cutoff) {
                clearPendingDelete(del.chatId, del.msgId)
                continue
            }
            val deletePacket = InviteWireInnerPacket(
                kind = "DELETE_FOR_EVERYONE",
                msgId = "del_${del.msgId}_${System.currentTimeMillis()}",
                senderId = room.localSenderId,
                receiptTargetMsgId = del.msgId,
                transferId = del.transferId,
                ts = del.ts
            )
            rtc.sendDirectPacket(room, deletePacket)
        }
        // 5) Flush any queued READ (blue tick) receipts that couldn't be sent when the chat was opened
        flushPendingReadReceipts(room)
        // 6) Flush any missed-call notifications queued while the peer was offline
        flushPendingMissedCalls(room)
    }

    private suspend fun flushPendingReadReceipts(room: InviteRoomRecord) {
        val pending = pendingReadReceiptsByChat[room.chatId] ?: return
        if (pending.isEmpty()) return
        val snapshot = pending.toList()
        for (msgId in snapshot) {
            val rcpt = InviteWireInnerPacket(
                kind = "RECEIPT",
                msgId = "rcpt_read_${msgId}_${System.currentTimeMillis()}",
                senderId = room.localSenderId,
                receiptTargetMsgId = msgId,
                receiptStatus = MessageStatus.READ.name,
                ts = System.currentTimeMillis()
            )
            if (sendStatusPacketFast(room, rcpt)) {
                pending.remove(msgId)
            } else {
                break
            }
        }
        if (pending.isEmpty()) {
            pendingReadReceiptsByChat.remove(room.chatId)
        }
    }

    private suspend fun handleVerifiedRoomPacket(
        room: InviteRoomRecord,
        packet: InviteWireInnerPacket,
        wirePreviewHex: String
    ) {
        val manager = inviteLinkManager ?: return
        when (packet.kind) {
            "JOIN_ACCEPT" -> {
                if (room.isGroup && room.isCreator && room.members.size >= InviteRoomRecord.MAX_GROUP_MEMBERS &&
                    room.members.none { it.senderId == packet.senderId }
                ) {
                    val fullPkt = InviteWireInnerPacket(
                        kind = "GROUP_FULL",
                        msgId = "gfull_${packet.senderId}",
                        senderId = room.localSenderId,
                        targetSenderId = packet.senderId,
                        ts = System.currentTimeMillis()
                    )
                    val blob = manager.encryptWirePacket(room, fullPkt)
                    inviteRelayClient?.publish(room.topic, blob)
                    return
                }
                val paired = manager.acceptPeerJoin(room, packet) ?: return
                if (paired.isGroup) {
                    insertSystemMessage(paired.chatId, "${packet.senderName.ifBlank { "Member" }} joined the group", packet.ts)
                } else {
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
            }

            "TEXT" -> {
                val activeRoom = manager.getRoomByChatId(room.chatId) ?: room
                val existingMsg = messageDao.getMessageById(packet.msgId)
                if (existingMsg != null) {
                    // Re-ACK DELIVERED in case an earlier receipt was dropped during reconnect
                    if (!existingMsg.isOutgoing) {
                        val dupReceipt = InviteWireInnerPacket(
                            kind = "RECEIPT",
                            msgId = "rcpt_del_${packet.msgId}",
                            senderId = activeRoom.localSenderId,
                            receiptTargetMsgId = packet.msgId,
                            receiptStatus = MessageStatus.DELIVERED.name,
                            ts = System.currentTimeMillis()
                        )
                        sendStatusPacketFast(activeRoom, dupReceipt)
                    }
                    return
                }
                val (sealedContent, contentIv) = encryptionRepository.sealForStorage(
                    packet.body.toByteArray(Charsets.UTF_8)
                )
                val cleanIncomingPreview = com.vaultchat.app.domain.model.ReplyCodec.stripHeader(packet.body)
                val (sealedPreview, previewIv) = encryptionRepository.sealForStorage(
                    cleanIncomingPreview.toByteArray(Charsets.UTF_8)
                )
                val isChatOpenNow = com.vaultchat.app.core.notification.VaultChatNotifier.isAppInForeground &&
                    com.vaultchat.app.core.notification.VaultChatNotifier.activeChatId == activeRoom.chatId
                val incomingStatus = if (isChatOpenNow) MessageStatus.READ else MessageStatus.DELIVERED
                val entity = MessageEntity(
                    id = packet.msgId,
                    chatId = activeRoom.chatId,
                    senderId = activeRoom.peerUserId,
                    recipientId = EncryptionRepository.LOCAL_USER_ID,
                    sealedContentCiphertext = sealedContent,
                    sealedContentIv = contentIv,
                    type = MessageType.TEXT.name,
                    status = incomingStatus.name,
                    timestamp = packet.ts,
                    isOutgoing = false,
                    encryptedMediaFileName = null,
                    mediaMimeType = null,
                    mediaDurationMs = 0L,
                    waveformCsv = "",
                    wireIvHexPrefix = wirePreviewHex,
                    ratchetIndex = packet.seq,
                    dhRatchetStep = if (activeRoom.isPeerLinked) 1 else 0,
                    keyExchangeMode = if (activeRoom.isGroup) "Group-HKDF-SHA256 + AES-256-GCM" else "InviteLink-ECDH-P256 + HKDF-SHA256 + AES-256-GCM",
                    expiresAtMs = if (!activeRoom.isGroup && activeRoom.messageExpiryMs > 0L) {
                        packet.ts + activeRoom.messageExpiryMs
                    } else 0L,
                    senderDisplayName = if (activeRoom.isGroup) packet.senderName else ""
                )
                // Guard against FK crash if peer previously deleted this chat locally
                ensureChatAndPeerExist(activeRoom, sealedPreview, previewIv, packet.ts)
                val chat = chatDao.getChatById(activeRoom.chatId)
                val nextUnread = if (isChatOpenNow) 0 else (chat?.unreadCount ?: 0) + 1
                database.withTransaction {
                    userDao.setTypingStatus(activeRoom.peerUserId, false)
                    messageDao.upsertMessage(entity)
                    chatDao.updateLastMessage(
                        chatId = activeRoom.chatId,
                        ciphertext = sealedPreview,
                        iv = previewIv,
                        timestamp = packet.ts,
                        senderId = activeRoom.peerUserId,
                        type = MessageType.TEXT.name,
                        status = incomingStatus.name,
                        unreadCount = nextUnread
                    )
                }
                // Send encrypted READ (if chat is open right now) or DELIVERED receipt instantaneously (<10ms!)
                val receiptPacket = InviteWireInnerPacket(
                    kind = "RECEIPT",
                    msgId = "rcpt_${if (isChatOpenNow) "read" else "del"}_${packet.msgId}",
                    senderId = activeRoom.localSenderId,
                    receiptTargetMsgId = packet.msgId,
                    receiptStatus = incomingStatus.name,
                    ts = System.currentTimeMillis()
                )
                scope.launch { sendStatusPacketFast(activeRoom, receiptPacket) }
                val senderName = packet.senderName.ifBlank { activeRoom.peerDisplayName }
                notifier.notifyIncomingMessage(
                    chatId = activeRoom.chatId,
                    senderName = senderName,
                    previewText = cleanIncomingPreview,
                    timestamp = packet.ts,
                    unreadCount = nextUnread,
                    isMuted = chat?.isMuted ?: false
                )
            }

            "TYPING" -> {
                processedInviteMsgIds.remove(packet.msgId)
                if (packet.isTyping) {
                    markPeerLiveReachable(room)
                }
                userRepository.setTypingStatus(room.peerUserId, packet.isTyping)
            }

            "RECEIPT" -> {
                val status = runCatching { MessageStatus.valueOf(packet.receiptStatus) }.getOrNull() ?: return
                if (status == MessageStatus.READ) {
                    markPeerLiveReachable(room)
                }
                if (packet.receiptTargetMsgId.isNotBlank()) {
                    updateMessageStatus(packet.receiptTargetMsgId, status)
                }
            }

            "PEER_ONLINE" -> {
                processedInviteMsgIds.remove(packet.msgId)
                markPeerLiveReachable(room)
                if (com.vaultchat.app.core.notification.VaultChatNotifier.isAppInForeground) {
                    sendPresenceAck(room)
                }
            }

            "PEER_ONLINE_ACK" -> {
                processedInviteMsgIds.remove(packet.msgId)
                markPeerLiveReachable(room)
            }

            "PEER_OFFLINE" -> {
                processedInviteMsgIds.remove(packet.msgId)
                val now = System.currentTimeMillis()
                userDao.setTypingStatus(room.peerUserId, false)
                lastLiveReachableByChatMs.remove(room.chatId)
                val cleanTs = sanitizeLastSeen(packet.ts, now)
                if (cleanTs > 0L) {
                    lastKnownOfflineTsByPeer[room.peerUserId] = cleanTs
                } else {
                    lastKnownOfflineTsByPeer.remove(room.peerUserId)
                }
                userDao.setPresence(room.peerUserId, false, cleanTs)
            }

            "FILE_OFFER" -> {
                processedInviteMsgIds.remove(packet.msgId)
                handleIncomingFileOffer(room, packet, wirePreviewHex)
            }

            "SYNC_PENDING" -> {
                processedInviteMsgIds.remove(packet.msgId)
                handleIncomingSyncPending(room)
            }

            "FILE_REQUEST" -> {
                processedInviteMsgIds.remove(packet.msgId)
                handleIncomingFileRequest(room, packet)
            }

            "FILE_ACK" -> {
                if (packet.transferId.isNotBlank()) {
                    val existing = messageDao.getMessageByTransferId(packet.transferId)
                    messageDao.markFileDelivered(
                        transferId = packet.transferId,
                        mediaFileName = null,
                        bytesTransferred = packet.fileSize.coerceAtLeast(existing?.fileSizeBytes ?: 0L),
                        lastVerifiedChunk = existing?.totalChunks ?: 0
                    )
                    if (existing != null && existing.isOutgoing) {
                        chatDao.updateLastMessageStatusForSender(
                            chatId = existing.chatId,
                            senderId = existing.senderId,
                            status = MessageStatus.DELIVERED.name
                        )
                    }
                }
            }

            "FILE_RESEND_REQUEST" -> {
                processedInviteMsgIds.remove(packet.msgId)
                handleIncomingFileResendRequest(room, packet)
            }

            "FILE_CACHE_EXPIRED" -> {
                if (packet.transferId.isNotBlank()) {
                    p2pManager?.clearTransferState(packet.transferId)
                    messageDao.updateFileTransferState(packet.transferId, FileTransferState.CACHE_EXPIRED.name)
                }
            }

            "RTC_OFFER", "RTC_ANSWER", "RTC_ICE" -> {
                processedInviteMsgIds.remove(packet.msgId)
                p2pManager?.handleSignalPacket(room, packet)
            }

            "CALL_OFFER", "CALL_ANSWER", "CALL_ICE", "CALL_RINGING",
            "CALL_REJECT", "CALL_END", "CALL_TOGGLE_MEDIA" -> {
                processedInviteMsgIds.remove(packet.msgId)
                if (!room.isGroup && !room.isTerminated && !room.isRemoved && !room.isExpired) {
                    callManager?.handleCallSignal(room, packet)
                }
            }

            "CALL_MISSED" -> {
                processedInviteMsgIds.remove(packet.msgId)
                if (!room.isGroup && !room.isTerminated && !room.isRemoved && !room.isExpired) {
                    handleIncomingMissedCall(room, packet)
                }
            }

            "CALL_MISSED_ACK" -> {
                processedInviteMsgIds.remove(packet.msgId)
                if (packet.sessionNonce.isNotBlank()) {
                    ensurePendingMissedCallsLoaded()
                    if (pendingMissedCalls.remove(packet.sessionNonce) != null) {
                        persistPendingMissedCalls()
                    }
                }
            }

            "DELETE_FOR_EVERYONE" -> {
                processedInviteMsgIds.remove(packet.msgId)
                handleIncomingDeleteForEveryone(room, packet)
            }

            "DELETE_ACK" -> {
                processedInviteMsgIds.remove(packet.msgId)
                if (packet.receiptTargetMsgId.isNotBlank()) {
                    clearPendingDelete(room.chatId, packet.receiptTargetMsgId)
                }
            }

            "GROUP_FULL" -> {
                if (packet.targetSenderId == room.localSenderId) {
                    manager.removeGroupMember(room.chatId, room.localSenderId)
                    insertSystemMessage(room.chatId, "Group is full (max 12 members)", packet.ts)
                }
            }

            "MEMBER_PERMISSION" -> {
                if (packet.targetSenderId == room.localSenderId) {
                    manager.setMemberCanSend(room.chatId, room.localSenderId, packet.canSend)
                    val notice = if (packet.canSend) "Creator allowed you to send messages" else "Creator disabled sending messages for you"
                    insertSystemMessage(room.chatId, notice, packet.ts)
                } else {
                    manager.setMemberCanSend(room.chatId, packet.targetSenderId, packet.canSend)
                }
            }

            "MEMBER_REMOVED" -> {
                if (packet.targetSenderId == room.localSenderId) {
                    manager.removeGroupMember(room.chatId, room.localSenderId)
                    insertSystemMessage(room.chatId, "You were removed from this group by the creator", packet.ts)
                } else {
                    manager.removeGroupMember(room.chatId, packet.targetSenderId)
                }
            }

            "ROOM_TERMINATED" -> {
                val msgs = messageDao.getMessagesByChat(room.chatId)
                val files = msgs.mapNotNull { it.encryptedMediaFileName }
                files.forEach {
                    cachedMediaBytes.remove(it)
                    cachedThumbnails.remove(it)
                }
                msgs.mapNotNull { it.transferId }.forEach { p2pManager?.clearTransferState(it) }
                mediaStore.deleteAllMedia(files)
                manager.markRoomTerminated(room.chatId)
                inviteRelayClient?.unsubscribe(room.topic)
                insertSystemMessage(room.chatId, "This room was terminated by the creator", packet.ts)
            }

            "MSG_EXPIRY_CHANGED" -> {
                manager.setMessageExpiryDuration(room.chatId, packet.durationMs)
                val who = packet.senderName.ifBlank { room.peerDisplayName }
                insertSystemMessage(
                    room.chatId,
                    "$who changed disappearing messages to ${formatExpiryLabel(packet.durationMs)}",
                    packet.ts
                )
            }
        }
    }

    private suspend fun ensureChatAndPeerExist(
        room: InviteRoomRecord,
        previewCt: ByteArray,
        previewIv: ByteArray,
        timestamp: Long
    ) {
        if (chatDao.getChatById(room.chatId) != null) return
        val existingUser = userDao.getUserById(room.peerUserId)
        val peerEntity = existingUser ?: UserEntity(
            id = room.peerUserId,
            displayName = room.peerDisplayName.ifBlank { "Vault User" },
            phoneNumber = if (room.isPermanentContact) "Permanent contact" else "Invite Room",
            about = "End-to-end encrypted contact",
            avatarColorHex = 0xFF008069,
            isOnline = true,
            isTyping = false,
            lastSeenAt = timestamp,
            ecIdentityPublicKeyBase64 = room.peerEcPubBase64.orEmpty(),
            rsaPublicKeyBase64 = "",
            signedPreKeyId = 1,
            signedPreKeyPublicBase64 = room.peerEcPubBase64.orEmpty(),
            signedPreKeySignatureBase64 = "",
            safetyNumber = computeRoomSafetyCode(room.roomId, room.roomKeyBase64),
            isVerified = true,
            isPermanentContact = room.isPermanentContact
        )
        val chatEntity = ChatEntity(
            id = room.chatId,
            peerUserId = peerEntity.id,
            encryptedPreviewCiphertext = previewCt,
            encryptedPreviewIv = previewIv,
            lastMessageTimestamp = timestamp,
            lastMessageSenderId = null,
            lastMessageType = null,
            lastMessageStatus = null,
            unreadCount = 0,
            isArchived = false,
            isMuted = false,
            isPinned = false,
            draftText = ""
        )
        database.withTransaction {
            userDao.upsertUser(peerEntity)
            chatDao.upsertChat(chatEntity)
        }
    }

    private suspend fun handleIncomingContactHello(
        owner: OwnerProfileRecord,
        hello: InviteWireInnerPacket,
        notifyAsNewContact: Boolean = true
    ) {
        val manager = inviteLinkManager ?: return
        val peerInbox = IdentitySeedManager.deriveInboxTopic(hello.userId, hello.senderEcPub)
        // If blocked, deny connection immediately without creating chat or notifying locally
        if (blockedUsersManager?.isBlocked(hello.userId) == true) {
            val deny = InviteWireInnerPacket(
                kind = "CONNECTION_DENIED",
                msgId = "deny_${owner.userId.take(12)}_${System.currentTimeMillis()}",
                senderId = owner.userId,
                senderEcPub = owner.ecPubBase64,
                userId = owner.userId,
                ts = System.currentTimeMillis()
            )
            val denyBlob = manager.encryptForInbox(
                senderEcPrivBase64 = owner.ecPrivBase64,
                recipientEcPubBase64 = hello.senderEcPub,
                recipientUserId = hello.userId,
                packet = deny
            )
            scope.launch { inviteRelayClient?.publish(peerInbox, denyBlob) }
            return
        }
        val room = manager.getOrCreatePermanentContactRoom(
            localUserId = owner.userId,
            localDisplayName = owner.fullName,
            localEcPubBase64 = owner.ecPubBase64,
            localEcPrivBase64 = owner.ecPrivBase64,
            peerUserId = hello.userId,
            peerDisplayName = hello.senderName.ifBlank { hello.username.ifBlank { "Vault User" } },
            peerEcPubBase64 = hello.senderEcPub
        )
        val existingUser = userDao.getUserById(hello.userId)
        val existingChat = chatDao.getChatById(room.chatId)
        val now = System.currentTimeMillis()
        val peerEntity = (existingUser ?: UserEntity(
            id = hello.userId,
            displayName = hello.senderName.ifBlank { hello.username.ifBlank { "Vault User" } },
            phoneNumber = if (hello.username.isNotBlank()) "@${hello.username}" else "ID: ${hello.hashId}",
            about = "Permanent E2EE contact • #${hello.hashId}",
            avatarColorHex = 0xFF008069,
            isOnline = !notifyAsNewContact,
            isTyping = false,
            lastSeenAt = now,
            ecIdentityPublicKeyBase64 = hello.senderEcPub,
            rsaPublicKeyBase64 = "",
            signedPreKeyId = 1,
            signedPreKeyPublicBase64 = hello.senderEcPub,
            signedPreKeySignatureBase64 = "",
            safetyNumber = computeRoomSafetyCode(room.roomId, room.roomKeyBase64),
            isVerified = true,
            username = hello.username,
            hashId = hello.hashId,
            customName = "",
            inboxTopic = peerInbox,
            isPermanentContact = true
        )).copy(
            displayName = hello.senderName.ifBlank { existingUser?.displayName ?: "Vault User" },
            username = hello.username.ifBlank { existingUser?.username.orEmpty() },
            hashId = hello.hashId.ifBlank { existingUser?.hashId.orEmpty() },
            inboxTopic = peerInbox,
            isPermanentContact = true
        )
        val preview = if (notifyAsNewContact) "${peerEntity.displayName} added you securely" else ""
        val (prevCt, prevIv) = encryptionRepository.sealForStorage(preview.toByteArray(Charsets.UTF_8))
        val chatEntity = existingChat ?: ChatEntity(
            id = room.chatId,
            peerUserId = peerEntity.id,
            encryptedPreviewCiphertext = prevCt,
            encryptedPreviewIv = prevIv,
            lastMessageTimestamp = now,
            lastMessageSenderId = null,
            lastMessageType = null,
            lastMessageStatus = null,
            unreadCount = if (notifyAsNewContact) 1 else 0,
            isArchived = false,
            isMuted = false,
            isPinned = false,
            draftText = ""
        )
        database.withTransaction {
            userDao.upsertUser(peerEntity)
            chatDao.upsertChat(chatEntity)
        }
        inviteRelayClient?.ensureSubscribed(room.topic)
        // If this was a silent wake ping after Delete Chat, connect P2P immediately so real message arrives!
        if (!notifyAsNewContact && room.localSenderId < room.peerUserId) {
            p2pManager?.ensureConnectionAsOfferer(room)
        } else if (!notifyAsNewContact) {
            sendPresencePing(room)
        }
        // Only show "added you securely" for genuinely brand-new CONTACT_HELLO (never duplicates or wakes!)
        if (notifyAsNewContact && existingChat == null) {
            notifier.notifyIncomingMessage(
                chatId = room.chatId,
                senderName = peerEntity.displayName,
                previewText = preview,
                timestamp = now,
                unreadCount = 1,
                isMuted = chatEntity.isMuted
            )
        }
    }

    private suspend fun handleIncomingDeleteForEveryone(room: InviteRoomRecord, packet: InviteWireInnerPacket) {
        val target = when {
            packet.receiptTargetMsgId.isNotBlank() -> messageDao.getMessageById(packet.receiptTargetMsgId)
            packet.transferId.isNotBlank() -> messageDao.getMessageByTransferId(packet.transferId)
            else -> null
        } ?: packet.transferId.takeIf { it.isNotBlank() }?.let { messageDao.getMessageByTransferId(it) }
        val ackTargetId = packet.receiptTargetMsgId.ifBlank { target?.id.orEmpty() }
        // Always ACK (idempotent) so the sender stops retrying once we've processed the delete
        if (ackTargetId.isNotBlank()) {
            val ackPacket = InviteWireInnerPacket(
                kind = "DELETE_ACK",
                msgId = "dack_${ackTargetId}_${System.currentTimeMillis()}",
                senderId = room.localSenderId,
                receiptTargetMsgId = ackTargetId,
                transferId = packet.transferId,
                ts = System.currentTimeMillis()
            )
            p2pManager?.sendDirectPacket(room, ackPacket)
        }
        if (target == null || target.isOutgoing) return
        applyLocalMessageDeletion(target, deletedByPeer = true)
    }

    private suspend fun applyLocalMessageDeletion(entity: MessageEntity, deletedByPeer: Boolean) {
        applyLocalMessagesDeletion(listOf(entity), deletedByPeer = deletedByPeer)
    }

    private suspend fun applyLocalMessagesDeletion(entities: List<MessageEntity>, deletedByPeer: Boolean) {
        if (entities.isEmpty()) return
        val label = if (deletedByPeer) "This message was deleted" else "You deleted this message"
        val (sealedCt, sealedIv) = encryptionRepository.sealForStorage(label.toByteArray(Charsets.UTF_8))

        // Capture files/transfers before clearing DB so UI updates in ONE instant transaction (<10ms)
        val mediaFilesToDelete = entities.mapNotNull { it.encryptedMediaFileName }
        val transferIdsToClear = entities.mapNotNull { it.transferId }
        val deletedIds = entities.map { it.id }.toSet()
        val affectedChatIds = entities.map { it.chatId }.distinct()

        // Evict in-memory caches immediately so old photos never flash back
        mediaFilesToDelete.forEach {
            cachedMediaBytes.remove(it)
            cachedThumbnails.remove(it)
        }

        // Single Room transaction = 1 UI recomposition for deleting 1 or 30 photos!
        database.withTransaction {
            for (entity in entities) {
                messageDao.markMessageDeleted(
                    messageId = entity.id,
                    ciphertext = sealedCt,
                    iv = sealedIv,
                    deletedByPeer = deletedByPeer
                )
            }
            for (chatId in affectedChatIds) {
                val latest = messageDao.getLatestMessageForChat(chatId)
                if (latest != null && latest.id in deletedIds) {
                    val chat = chatDao.getChatById(chatId)
                    chatDao.updateLastMessage(
                        chatId = chatId,
                        ciphertext = sealedCt,
                        iv = sealedIv,
                        timestamp = latest.timestamp,
                        senderId = latest.senderId,
                        type = MessageType.TEXT.name,
                        status = latest.status,
                        unreadCount = chat?.unreadCount ?: 0
                    )
                }
            }
        }

        // Zero-overwrite disk wipe & P2P cleanup happen asynchronously on background IO thread
        if (mediaFilesToDelete.isNotEmpty() || transferIdsToClear.isNotEmpty()) {
            scope.launch(Dispatchers.IO) {
                transferIdsToClear.forEach { runCatching { p2pManager?.clearTransferState(it) } }
                mediaFilesToDelete.forEach { runCatching { mediaStore.deleteMedia(it) } }
            }
        }
    }

    private suspend fun handleIncomingFileOffer(
        room: InviteRoomRecord,
        packet: InviteWireInnerPacket,
        opaquePayload: String
    ) {
        val activeRoom = inviteLinkManager?.getRoomByChatId(room.chatId) ?: room
        val tid = packet.transferId.ifBlank { return }
        val existing = messageDao.getMessageByTransferId(tid)
        val type = runCatching { MessageType.valueOf(packet.mediaType) }.getOrDefault(MessageType.FILE)
        val chunkSize = packet.chunkSize.takeIf { it > 0 } ?: EncryptedMediaStore.DEFAULT_CHUNK_SIZE
        val totalChunks = packet.totalChunks.coerceAtLeast(1)

        if (existing != null) {
            if (existing.isDeleted) return
            if (existing.isFileDelivered) {
                // Only re-ack recent offers so reopening the app doesn't spam ntfy.sh with old ACKs
                val nowSec = System.currentTimeMillis() / 1000L
                if (nowSec - (packet.ts / 1000L) <= 300L) {
                    sendFileAck(activeRoom, tid, existing.fileSizeBytes)
                }
                return
            }
            if (existing.transferState == FileTransferState.DELETED_LOCAL.name) {
                // User explicitly deleted this copy locally; do not auto-redownload unless they ask
                return
            }
            if (existing.transferState == FileTransferState.CACHE_EXPIRED.name) return
            requestFileTransfer(activeRoom.chatId, tid)
            return
        }

        val displayContent = packet.body.trim()
        val previewLabel = mediaPreviewLabel(type, packet.fileName, displayContent)
        val (sealedContent, contentIv) = encryptionRepository.sealForStorage(
            displayContent.toByteArray(Charsets.UTF_8)
        )
        val (sealedPreview, previewIv) = encryptionRepository.sealForStorage(
            previewLabel.toByteArray(Charsets.UTF_8)
        )
        val entity = MessageEntity(
            id = packet.msgId,
            chatId = activeRoom.chatId,
            senderId = activeRoom.peerUserId,
            recipientId = EncryptionRepository.LOCAL_USER_ID,
            sealedContentCiphertext = sealedContent,
            sealedContentIv = contentIv,
            type = type.name,
            status = MessageStatus.DELIVERED.name,
            timestamp = packet.ts,
            isOutgoing = false,
            encryptedMediaFileName = null,
            mediaMimeType = packet.mimeType.ifBlank { null },
            mediaDurationMs = packet.durationMs,
            waveformCsv = packet.waveformCsv,
            wireIvHexPrefix = opaquePayload.take(16).uppercase(),
            ratchetIndex = packet.seq,
            dhRatchetStep = if (activeRoom.isPeerLinked) 1 else 0,
            keyExchangeMode = if (activeRoom.isGroup) "Group-HKDF-SHA256 + AES-256-GCM" else "InviteLink-ECDH-P256 + WebRTC-DTLS + AES-256-GCM",
            transferId = tid,
            originalFileName = packet.fileName.ifBlank { "file" },
            fileSizeBytes = packet.fileSize,
            sha256Hex = packet.sha256.ifBlank { null },
            isFileDelivered = false,
            transferState = FileTransferState.PENDING.name,
            bytesTransferred = 0L,
            lastVerifiedChunk = 0,
            totalChunks = totalChunks,
            expiresAtMs = if (!activeRoom.isGroup && activeRoom.messageExpiryMs > 0L) packet.ts + activeRoom.messageExpiryMs else 0L,
            senderDisplayName = if (activeRoom.isGroup) packet.senderName else ""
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
                type = type.name,
                status = MessageStatus.SENT.name,
                unreadCount = nextUnread
            )
        }
        notifier.notifyIncomingMessage(
            chatId = activeRoom.chatId,
            senderName = packet.senderName.ifBlank { activeRoom.peerDisplayName },
            previewText = previewLabel,
            timestamp = packet.ts,
            unreadCount = nextUnread,
            isMuted = chat?.isMuted ?: false
        )
        // Auto-initiate direct P2P receive if we are online
        requestFileTransfer(activeRoom.chatId, tid)
    }

    private suspend fun handleIncomingSyncPending(room: InviteRoomRecord) {
        val manager = inviteLinkManager ?: return
        val activeRoom = manager.getRoomByChatId(room.chatId) ?: room
        val pendingOutgoing = messageDao.getPendingOutgoingFilesForChat(activeRoom.chatId)
        for (entity in pendingOutgoing) {
            if (entity.isDeleted) continue
            val tid = entity.transferId ?: continue
            val mediaFile = entity.encryptedMediaFileName
            if (mediaFile == null || !mediaStore.exists(mediaFile)) {
                messageDao.updateFileTransferState(tid, FileTransferState.CACHE_EXPIRED.name)
                sendFileCacheExpired(activeRoom, tid)
                continue
            }
            publishFileOffer(activeRoom, entity)
            delay(120L)
        }
    }

    private suspend fun handleIncomingFileRequest(room: InviteRoomRecord, packet: InviteWireInnerPacket) {
        val tid = packet.transferId.ifBlank { return }
        val entity = messageDao.getMessageByTransferId(tid) ?: return
        if (entity.isDeleted) {
            sendFileCacheExpired(room, tid)
            return
        }
        val mediaFile = entity.encryptedMediaFileName
        if (mediaFile == null || !mediaStore.exists(mediaFile)) {
            messageDao.updateFileTransferState(tid, FileTransferState.CACHE_EXPIRED.name)
            sendFileCacheExpired(room, tid)
            return
        }
        val chunkSize = EncryptedMediaStore.DEFAULT_CHUNK_SIZE
        val totalChunks = entity.totalChunks.coerceAtLeast(1)
        val startChunk = packet.chunkIndex.coerceIn(0, (totalChunks - 1).coerceAtLeast(0))
        messageDao.updateFileTransferState(tid, FileTransferState.TRANSFERRING.name)
        p2pManager?.queueOutgoingTransfer(
            room = room,
            spec = OutgoingFileSpec(
                chatId = room.chatId,
                transferId = tid,
                encryptedFileName = mediaFile,
                totalBytes = entity.fileSizeBytes,
                chunkSize = chunkSize,
                totalChunks = totalChunks,
                startChunk = startChunk
            )
        )
    }

    private suspend fun handleIncomingFileResendRequest(room: InviteRoomRecord, packet: InviteWireInnerPacket) {
        val tid = packet.transferId.ifBlank { return }
        val entity = messageDao.getMessageByTransferId(tid) ?: run {
            sendFileCacheExpired(room, tid)
            return
        }
        if (entity.isDeleted) {
            sendFileCacheExpired(room, tid)
            return
        }
        val mediaFile = entity.encryptedMediaFileName
        if (mediaFile == null || !mediaStore.exists(mediaFile)) {
            messageDao.updateFileTransferState(tid, FileTransferState.CACHE_EXPIRED.name)
            sendFileCacheExpired(room, tid)
            return
        }
        messageDao.updateFileTransferProgress(tid, FileTransferState.WAITING_FOR_PEER.name, 0L, 0)
        publishFileOffer(room, entity, isResend = true)
    }

    private suspend fun publishFileOffer(
        room: InviteRoomRecord,
        entity: MessageEntity,
        isResend: Boolean = false
    ): Boolean {
        val manager = inviteLinkManager ?: return false
        val tid = entity.transferId ?: return false
        val body = runCatching {
            encryptionRepository.unsealFromStorage(entity.sealedContentCiphertext, entity.sealedContentIv)
                .toString(Charsets.UTF_8)
        }.getOrDefault("")
        val offerMsgId = if (isResend) {
            "foff_rs_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        } else {
            entity.id
        }
        val packet = InviteWireInnerPacket(
            kind = "FILE_OFFER",
            msgId = offerMsgId,
            senderId = room.localSenderId,
            senderName = room.localDisplayName,
            body = body,
            seq = entity.ratchetIndex,
            ts = entity.timestamp,
            transferId = tid,
            mediaType = entity.type,
            fileName = entity.originalFileName.orEmpty(),
            mimeType = entity.mediaMimeType.orEmpty(),
            fileSize = entity.fileSizeBytes,
            sha256 = entity.sha256Hex.orEmpty(),
            chunkSize = EncryptedMediaStore.DEFAULT_CHUNK_SIZE,
            totalChunks = entity.totalChunks.coerceAtLeast(1),
            durationMs = entity.mediaDurationMs,
            waveformCsv = entity.waveformCsv
        )
        return p2pManager?.sendDirectPacket(room, packet) ?: false
    }

    private suspend fun sendFileAck(room: InviteRoomRecord, transferId: String, fileSize: Long) {
        val ack = InviteWireInnerPacket(
            kind = "FILE_ACK",
            msgId = "fack_${transferId}_${System.currentTimeMillis()}",
            senderId = room.localSenderId,
            transferId = transferId,
            fileSize = fileSize,
            ts = System.currentTimeMillis()
        )
        p2pManager?.sendDirectPacket(room, ack)
    }

    private suspend fun sendFileCacheExpired(room: InviteRoomRecord, transferId: String) {
        val expired = InviteWireInnerPacket(
            kind = "FILE_CACHE_EXPIRED",
            msgId = "fexp_${transferId}_${System.currentTimeMillis()}",
            senderId = room.localSenderId,
            transferId = transferId,
            ts = System.currentTimeMillis()
        )
        p2pManager?.sendDirectPacket(room, expired)
    }

    private fun mediaPreviewLabel(type: MessageType, fileName: String, caption: String): String {
        val cleanCap = caption.trim()
        return when (type) {
            MessageType.IMAGE -> if (cleanCap.isNotEmpty()) "Photo: $cleanCap" else "Photo"
            MessageType.VIDEO -> if (cleanCap.isNotEmpty()) "Video: $cleanCap" else "Video"
            MessageType.VOICE_NOTE -> cleanCap.ifEmpty { "Voice message" }
            MessageType.FILE -> if (fileName.isNotBlank()) "File: $fileName" else "File"
            MessageType.TEXT, MessageType.SYSTEM -> cleanCap
        }
    }

    private fun extensionFromMimeAndName(mimeType: String, fileName: String): String {
        val fromName = fileName.substringAfterLast('.', "").lowercase()
            .replace(Regex("[^a-z0-9]"), "")
        if (fromName.isNotEmpty() && fromName.length <= 8) return fromName
        return when {
            mimeType.contains("gif", ignoreCase = true) -> "gif"
            mimeType.contains("png", ignoreCase = true) -> "png"
            mimeType.contains("webp", ignoreCase = true) -> "webp"
            mimeType.contains("jpeg", ignoreCase = true) || mimeType.contains("jpg", ignoreCase = true) -> "jpg"
            mimeType.contains("mp4", ignoreCase = true) -> "mp4"
            mimeType.contains("webm", ignoreCase = true) -> "webm"
            mimeType.contains("pdf", ignoreCase = true) -> "pdf"
            mimeType.contains("audio", ignoreCase = true) -> "m4a"
            else -> "bin"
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
        check(blockedUsersManager?.isBlocked(room.peerUserId) != true) { "You blocked this user" }
        check(!room.isTerminated && !room.isRemoved && !room.isExpired) { "This room is closed" }
        check(room.canSendMessages) { "Only the room creator can send messages" }
        val msgId = "imsg_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val timestamp = System.currentTimeMillis()
        val expiresAt = if (!room.isGroup && room.messageExpiryMs > 0L) timestamp + room.messageExpiryMs else 0L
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
        processedInviteMsgIds.add(msgId)

        // Dispatch over open P2P DataChannel BEFORE DB insert so UI jumps straight to SENT (zero clock flash!)
        val rtc = p2pManager
        val sentImmediately = rtc?.sendDirectPacket(room, wirePacket) == true
        val baseStatus = if (sentImmediately) MessageStatus.SENT else MessageStatus.SENDING
        val earlyStatus = earlyReceiptsByMsgId.remove(msgId)
        val initialStatus = when {
            earlyStatus == MessageStatus.READ -> MessageStatus.READ
            earlyStatus == MessageStatus.DELIVERED -> MessageStatus.DELIVERED
            else -> baseStatus
        }

        val cleanOutgoingPreview = com.vaultchat.app.domain.model.ReplyCodec.stripHeader(text)
        val (sealedContent, contentIv) = encryptionRepository.sealForStorage(text.toByteArray(Charsets.UTF_8))
        val (sealedPreview, previewIv) = encryptionRepository.sealForStorage(cleanOutgoingPreview.toByteArray(Charsets.UTF_8))

        val entity = MessageEntity(
            id = msgId,
            chatId = chatId,
            senderId = senderId,
            recipientId = room.peerUserId,
            sealedContentCiphertext = sealedContent,
            sealedContentIv = contentIv,
            type = MessageType.TEXT.name,
            status = initialStatus.name,
            timestamp = timestamp,
            isOutgoing = true,
            encryptedMediaFileName = null,
            mediaMimeType = null,
            mediaDurationMs = 0L,
            waveformCsv = "",
            wireIvHexPrefix = msgId.takeLast(12).uppercase(),
            ratchetIndex = seq,
            dhRatchetStep = if (room.isPeerLinked) 1 else 0,
            keyExchangeMode = if (room.isGroup) "Group-HKDF-SHA256 + AES-256-GCM" else "InviteLink-ECDH-P256 + HKDF-SHA256 + AES-256-GCM",
            expiresAtMs = expiresAt,
            senderDisplayName = if (room.isGroup) room.localDisplayName else ""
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
                status = initialStatus.name,
                unreadCount = 0
            )
            chatDao.updateDraft(chatId, "")
        }

        if (sentImmediately) {
            // Re-check in case an ultra-fast DELIVERED/READ receipt landed during the DB transaction
            val lateEarly = earlyReceiptsByMsgId.remove(msgId)
            if (lateEarly != null) {
                updateMessageStatus(msgId, lateEarly)
            }
            return entity.toDomain(text, null).copy(status = lateEarly ?: initialStatus)
        }

        var ok = false
        try {
            ok = if (rtc != null) {
                // Share only connection status ping on MQTT-over-WSS & attempt direct P2P connect
                sendPresencePing(room, force = true)
                val connected = rtc.awaitChannelOpen(room, timeoutMs = 18_000L)
                connected && rtc.sendDirectPacket(room, wirePacket)
            } else {
                false
            }
        } finally {
            // Never leave a message permanently stuck on the clock icon (SENDING) if the screen closes/cancels
            val finalStatus = if (ok) MessageStatus.SENT else MessageStatus.FAILED
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                updateMessageStatus(msgId, finalStatus)
            }
        }
        val finalStatus = if (ok) MessageStatus.SENT else MessageStatus.FAILED
        return entity.toDomain(text, null).copy(status = finalStatus)
    }

    override suspend fun resendMessage(messageId: String): Message? = withContext(Dispatchers.IO) {
        val entity = messageDao.getMessageById(messageId) ?: return@withContext null
        if (!entity.isOutgoing || entity.isDeleted) return@withContext null
        val manager = inviteLinkManager ?: return@withContext null
        val room = manager.getRoomByChatId(entity.chatId) ?: return@withContext null
        check(!room.isTerminated && !room.isRemoved && !room.isExpired) { "This room is closed" }
        check(room.canSendMessages) { "Only the room creator can send messages" }

        val plaintext = runCatching {
            encryptionRepository.unsealFromStorage(entity.sealedContentCiphertext, entity.sealedContentIv)
                .toString(Charsets.UTF_8)
        }.getOrDefault("")

        // Immediately clear FAILED state so the red "User offline • Resend" hint disappears while retrying
        updateMessageStatus(entity.id, MessageStatus.SENDING)

        var ok = false
        try {
            val rtc = p2pManager
            val connected = rtc != null && (rtc.isChannelOpen(room.chatId) || run {
                sendPresencePing(room, force = true)
                rtc.awaitChannelOpen(room, timeoutMs = 18_000L)
            })
            ok = if (!connected || rtc == null) {
                false
            } else if (entity.type == MessageType.TEXT.name) {
                val packet = InviteWireInnerPacket(
                    kind = "TEXT",
                    msgId = entity.id,
                    senderId = room.localSenderId,
                    senderName = room.localDisplayName,
                    body = plaintext,
                    seq = entity.ratchetIndex,
                    ts = entity.timestamp
                )
                rtc.sendDirectPacket(room, packet)
            } else if (!entity.transferId.isNullOrBlank()) {
                publishFileOffer(room, entity)
            } else {
                false
            }
        } finally {
            val finalStatus = if (ok) MessageStatus.SENT else MessageStatus.FAILED
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                updateMessageStatus(entity.id, finalStatus)
            }
        }

        val finalStatus = if (ok) MessageStatus.SENT else MessageStatus.FAILED
        if (ok && !entity.transferId.isNullOrBlank()) {
            messageDao.updateFileTransferState(entity.transferId, FileTransferState.WAITING_FOR_PEER.name)
        }
        entity.toDomain(plaintext, entity.encryptedMediaFileName).copy(status = finalStatus)
    }

    override suspend fun sendImageMessage(
        chatId: String,
        imageBytes: ByteArray,
        mimeType: String,
        caption: String
    ): Message {
        val ext = extensionFromMimeAndName(mimeType, "")
        if (inviteLinkManager?.isInviteChat(chatId) == true) {
            return sendInviteMediaStream(
                manager = inviteLinkManager,
                chatId = chatId,
                type = MessageType.IMAGE,
                inputStreamProvider = { ByteArrayInputStream(imageBytes) },
                fileName = "photo_${System.currentTimeMillis()}.$ext",
                mimeType = mimeType,
                caption = caption,
                durationMs = 0L,
                waveformSamples = emptyList()
            )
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
            return sendInviteMediaStream(
                manager = inviteLinkManager,
                chatId = chatId,
                type = MessageType.VOICE_NOTE,
                inputStreamProvider = { ByteArrayInputStream(audioBytes) },
                fileName = "voice_${System.currentTimeMillis()}.m4a",
                mimeType = mimeType,
                caption = "Voice message ($formattedDuration)",
                durationMs = durationMs,
                waveformSamples = waveformSamples
            )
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

    override suspend fun sendVideoMessage(
        chatId: String,
        inputStreamProvider: () -> InputStream?,
        fileName: String,
        mimeType: String,
        durationMs: Long,
        caption: String
    ): Message {
        val cleanName = fileName.ifBlank { "video_${System.currentTimeMillis()}.mp4" }
        val inviteManager = inviteLinkManager
        if (inviteManager != null && inviteManager.isInviteChat(chatId)) {
            return sendInviteMediaStream(
                manager = inviteManager,
                chatId = chatId,
                type = MessageType.VIDEO,
                inputStreamProvider = inputStreamProvider,
                fileName = cleanName,
                mimeType = mimeType,
                caption = caption,
                durationMs = durationMs,
                waveformSamples = emptyList()
            )
        }
        val ext = extensionFromMimeAndName(mimeType, cleanName)
        val saved = withContext(Dispatchers.IO) {
            val stream = inputStreamProvider() ?: error("Unable to open video stream")
            stream.use { mediaStore.saveEncryptedStream(it, ext) }
        }
        return sendEncryptedPayload(
            chatId = chatId,
            type = MessageType.VIDEO,
            displayContent = caption.trim().ifEmpty { cleanName },
            previewLabel = mediaPreviewLabel(MessageType.VIDEO, cleanName, caption),
            wirePayload = DecryptedContentPayloadDto(body = caption.trim().ifEmpty { cleanName }, mediaMimeType = mimeType, mediaDurationMs = durationMs),
            encryptedMediaFileName = saved.fileName,
            mediaMimeType = mimeType,
            mediaDurationMs = durationMs,
            waveformSamples = emptyList()
        )
    }

    override suspend fun sendFileMessage(
        chatId: String,
        inputStreamProvider: () -> InputStream?,
        fileName: String,
        mimeType: String,
        caption: String
    ): Message {
        val cleanName = fileName.ifBlank { "document_${System.currentTimeMillis()}.bin" }
        val inviteManager = inviteLinkManager
        if (inviteManager != null && inviteManager.isInviteChat(chatId)) {
            return sendInviteMediaStream(
                manager = inviteManager,
                chatId = chatId,
                type = MessageType.FILE,
                inputStreamProvider = inputStreamProvider,
                fileName = cleanName,
                mimeType = mimeType,
                caption = caption,
                durationMs = 0L,
                waveformSamples = emptyList()
            )
        }
        val ext = extensionFromMimeAndName(mimeType, cleanName)
        val saved = withContext(Dispatchers.IO) {
            val stream = inputStreamProvider() ?: error("Unable to open file stream")
            stream.use { mediaStore.saveEncryptedStream(it, ext) }
        }
        return sendEncryptedPayload(
            chatId = chatId,
            type = MessageType.FILE,
            displayContent = caption.trim().ifEmpty { cleanName },
            previewLabel = mediaPreviewLabel(MessageType.FILE, cleanName, caption),
            wirePayload = DecryptedContentPayloadDto(body = caption.trim().ifEmpty { cleanName }, mediaMimeType = mimeType),
            encryptedMediaFileName = saved.fileName,
            mediaMimeType = mimeType,
            mediaDurationMs = 0L,
            waveformSamples = emptyList()
        )
    }

    private suspend fun sendInviteMediaStream(
        manager: InviteLinkManager,
        chatId: String,
        type: MessageType,
        inputStreamProvider: () -> InputStream?,
        fileName: String,
        mimeType: String,
        caption: String,
        durationMs: Long,
        waveformSamples: List<Float>
    ): Message {
        val (room, seq) = manager.nextSequence(chatId) ?: error("Invite room not found")
        check(blockedUsersManager?.isBlocked(room.peerUserId) != true) { "You blocked this user" }
        check(!room.isTerminated && !room.isRemoved && !room.isExpired) { "This room is closed" }
        check(room.canSendMessages) { "Only the room creator can send messages" }
        val ext = extensionFromMimeAndName(mimeType, fileName)
        val saved = withContext(Dispatchers.IO) {
            val input = inputStreamProvider() ?: error("Unable to read selected file")
            input.use { mediaStore.saveEncryptedStream(it, ext) }
        }
        val msgId = "imsg_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val transferId = "tr_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val timestamp = System.currentTimeMillis()
        val senderId = EncryptionRepository.LOCAL_USER_ID
        val displayContent = caption.trim()
        val previewLabel = mediaPreviewLabel(type, fileName, displayContent)

        val (sealedContent, contentIv) = encryptionRepository.sealForStorage(displayContent.toByteArray(Charsets.UTF_8))
        val (sealedPreview, previewIv) = encryptionRepository.sealForStorage(previewLabel.toByteArray(Charsets.UTF_8))

        val entity = MessageEntity(
            id = msgId,
            chatId = chatId,
            senderId = senderId,
            recipientId = room.peerUserId,
            sealedContentCiphertext = sealedContent,
            sealedContentIv = contentIv,
            type = type.name,
            status = MessageStatus.SENDING.name,
            timestamp = timestamp,
            isOutgoing = true,
            encryptedMediaFileName = saved.fileName,
            mediaMimeType = mimeType,
            mediaDurationMs = durationMs,
            waveformCsv = waveformSamples.joinToString(",") { "%.2f".format(it) },
            wireIvHexPrefix = saved.sha256Hex.take(16).uppercase(),
            ratchetIndex = seq,
            dhRatchetStep = if (room.isPeerLinked) 1 else 0,
            keyExchangeMode = if (room.isGroup) "Group-HKDF-SHA256 + AES-256-GCM" else "InviteLink-ECDH-P256 + WebRTC-DTLS + AES-256-GCM",
            transferId = transferId,
            originalFileName = fileName,
            fileSizeBytes = saved.totalBytes,
            sha256Hex = saved.sha256Hex,
            isFileDelivered = false,
            transferState = FileTransferState.PENDING.name,
            bytesTransferred = 0L,
            lastVerifiedChunk = 0,
            totalChunks = saved.totalChunks,
            expiresAtMs = if (!room.isGroup && room.messageExpiryMs > 0L) timestamp + room.messageExpiryMs else 0L,
            senderDisplayName = if (room.isGroup) room.localDisplayName else ""
        )

        processedInviteMsgIds.add(msgId)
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

        // Send FILE_OFFER strictly as encrypted binary over WebRTC DataChannel (zero bytes touch ntfy.sh)
        val rtc = p2pManager
        val offerPublished = if (rtc != null) {
            if (publishFileOffer(room, entity)) {
                true
            } else {
                sendPresencePing(room)
                val connected = rtc.awaitChannelOpen(room, timeoutMs = 18_000L)
                connected && publishFileOffer(room, entity)
            }
        } else {
            false
        }
        val finalMsgStatus = if (offerPublished) MessageStatus.SENT else MessageStatus.FAILED
        val nextTransferState = if (offerPublished) FileTransferState.WAITING_FOR_PEER.name else FileTransferState.PENDING.name
        updateMessageStatus(msgId, finalMsgStatus)
        messageDao.updateFileTransferState(transferId, nextTransferState)
        return entity.toDomain(displayContent, saved.fileName).copy(
            status = finalMsgStatus,
            transferState = FileTransferState.valueOf(nextTransferState)
        )
    }

    /**
     * Instant WhatsApp-style batch photo send:
     * 1) Immediately inserts ALL N placeholder MessageEntity rows (SENDING) in ONE Room transaction
     *    and pre-caches tiny 280px thumbnails in memory so the grouped album bubble appears in 1 frame.
     * 2) Sends FILE_OFFERs in the background on Dispatchers.IO so individual failures show Retry
     *    without blocking the chat UI or the rest of the album.
     */
    override suspend fun sendImagesBatch(
        chatId: String,
        images: List<Pair<ByteArray, String>>
    ): List<Message> = withContext(Dispatchers.IO) {
        if (images.isEmpty()) return@withContext emptyList()
        val manager = inviteLinkManager
        if (manager == null || !manager.isInviteChat(chatId)) {
            return@withContext images.map { (bytes, mime) -> sendImageMessage(chatId, bytes, mime, "") }
        }
        val baseRoom = manager.getRoomByChatId(chatId) ?: error("Invite room not found")
        check(blockedUsersManager?.isBlocked(baseRoom.peerUserId) != true) { "You blocked this user" }
        check(!baseRoom.isTerminated && !baseRoom.isRemoved && !baseRoom.isExpired) { "This room is closed" }
        check(baseRoom.canSendMessages) { "Only the room creator can send messages" }

        val senderId = EncryptionRepository.LOCAL_USER_ID
        val baseTs = System.currentTimeMillis()
        val (sealedEmpty, emptyIv) = encryptionRepository.sealForStorage(ByteArray(0))
        val (sealedPreview, previewIv) = encryptionRepository.sealForStorage("Photo".toByteArray(Charsets.UTF_8))

        // Encrypt & save files in parallel off Main thread + cache tiny 280px thumbnails once
        val prepared = coroutineScope {
            images.mapIndexed { idx, (bytes, mime) ->
                async(Dispatchers.IO) {
                    val (room, seq) = manager.nextSequence(chatId) ?: return@async null
                    val ext = extensionFromMimeAndName(mime, "")
                    val fileName = "img_${baseTs}_$idx.$ext"
                    val saved = bytes.inputStream().use { mediaStore.saveEncryptedStream(it, ext) }
                    decodeSampledThumbnail(bytes, 280)?.let { bmp ->
                        cachedThumbnails.put(saved.fileName, bmp)
                    }
                    val msgId = "imsg_${UUID.randomUUID().toString().replace("-", "").take(16)}"
                    val transferId = "tr_${UUID.randomUUID().toString().replace("-", "").take(16)}"
                    val ts = baseTs + idx
                    processedInviteMsgIds.add(msgId)
                    val entity = MessageEntity(
                        id = msgId,
                        chatId = chatId,
                        senderId = senderId,
                        recipientId = room.peerUserId,
                        sealedContentCiphertext = sealedEmpty,
                        sealedContentIv = emptyIv,
                        type = MessageType.IMAGE.name,
                        status = MessageStatus.SENDING.name,
                        timestamp = ts,
                        isOutgoing = true,
                        encryptedMediaFileName = saved.fileName,
                        mediaMimeType = mime,
                        mediaDurationMs = 0L,
                        waveformCsv = "",
                        wireIvHexPrefix = saved.sha256Hex.take(16).uppercase(),
                        ratchetIndex = seq,
                        dhRatchetStep = if (room.isPeerLinked) 1 else 0,
                        keyExchangeMode = if (room.isGroup) "Group-HKDF-SHA256 + AES-256-GCM" else "InviteLink-ECDH-P256 + WebRTC-DTLS + AES-256-GCM",
                        transferId = transferId,
                        originalFileName = fileName,
                        fileSizeBytes = saved.totalBytes,
                        sha256Hex = saved.sha256Hex,
                        isFileDelivered = false,
                        transferState = FileTransferState.PENDING.name,
                        bytesTransferred = 0L,
                        lastVerifiedChunk = 0,
                        totalChunks = saved.totalChunks,
                        expiresAtMs = if (!room.isGroup && room.messageExpiryMs > 0L) ts + room.messageExpiryMs else 0L,
                        senderDisplayName = if (room.isGroup) room.localDisplayName else ""
                    )
                    room to entity
                }
            }.awaitAll().filterNotNull()
        }

        if (prepared.isEmpty()) return@withContext emptyList()
        val entities = prepared.map { it.second }
        val lastEntity = entities.last()

        // Insert ALL album partitions in ONE single transaction so the full grouped bubble appears instantly
        database.withTransaction {
            messageDao.upsertMessages(entities)
            chatDao.updateLastMessage(
                chatId = chatId,
                ciphertext = sealedPreview,
                iv = previewIv,
                timestamp = lastEntity.timestamp,
                senderId = senderId,
                type = MessageType.IMAGE.name,
                status = MessageStatus.SENDING.name,
                unreadCount = 0
            )
            chatDao.updateDraft(chatId, "")
        }

        // Publish FILE_OFFERs in the background; per-image failures flip to FAILED with individual Retry marks
        scope.launch(Dispatchers.IO) {
            val room = manager.getRoomByChatId(chatId) ?: baseRoom
            val rtc = p2pManager
            val connected = rtc != null && (rtc.isChannelOpen(chatId) || run {
                sendPresencePing(room, force = true)
                rtc.awaitChannelOpen(room, timeoutMs = 18_000L)
            })
            for (entity in entities) {
                val tid = entity.transferId ?: continue
                val ok = connected && runCatching { publishFileOffer(room, entity) }.getOrDefault(false)
                val finalStatus = if (ok) MessageStatus.SENT else MessageStatus.FAILED
                val nextTransferState = if (ok) FileTransferState.WAITING_FOR_PEER.name else FileTransferState.PENDING.name
                updateMessageStatus(entity.id, finalStatus)
                messageDao.updateFileTransferState(tid, nextTransferState)
            }
        }

        entities.map { it.toDomain("", it.encryptedMediaFileName) }
    }

    override suspend fun syncPendingFiles(chatId: String) {
        syncPendingFilesInternal(chatId, broadcastEmptySync = false)
    }

    private suspend fun syncPendingFilesInternal(chatId: String, broadcastEmptySync: Boolean) {
        val manager = inviteLinkManager ?: return
        val room = manager.getRoomByChatId(chatId) ?: return
        val now = System.currentTimeMillis()
        val prev = lastSyncByChatMs[chatId] ?: 0L
        if (now - prev < 30_000L) return

        val outgoing = messageDao.getPendingOutgoingFilesForChat(chatId)
        val incoming = messageDao.getPendingIncomingFilesForChat(chatId)
        if (!broadcastEmptySync && outgoing.isEmpty() && incoming.isEmpty()) {
            return
        }
        lastSyncByChatMs[chatId] = now

        // 1) If DataChannel is open, flush everything directly; otherwise share only status ping
        val rtc = p2pManager
        if (rtc != null && rtc.isChannelOpen(chatId)) {
            flushPendingOutgoingPackets(room)
        } else {
            sendPresencePing(room, force = broadcastEmptySync)
            if (rtc != null && (broadcastEmptySync || outgoing.isNotEmpty() || incoming.isNotEmpty())) {
                rtc.ensureConnectionAsOfferer(room)
            }
        }
    }

    override suspend fun requestFileTransfer(chatId: String, transferId: String) {
        val manager = inviteLinkManager ?: return
        val room = manager.getRoomByChatId(chatId) ?: return
        val entity = messageDao.getMessageByTransferId(transferId) ?: return
        if (entity.isOutgoing || entity.isFileDelivered) return
        val rtc = p2pManager ?: return

        val startChunk = rtc.getStagedChunkCount(transferId)
        val ext = extensionFromMimeAndName(entity.mediaMimeType.orEmpty(), entity.originalFileName.orEmpty())
        rtc.registerIncomingSpec(
            IncomingFileSpec(
                chatId = chatId,
                transferId = transferId,
                extension = ext,
                expectedSize = entity.fileSizeBytes,
                expectedSha256 = entity.sha256Hex.orEmpty(),
                chunkSize = EncryptedMediaStore.DEFAULT_CHUNK_SIZE,
                totalChunks = entity.totalChunks.coerceAtLeast(1),
                nextExpectedChunk = startChunk
            )
        )
        messageDao.updateFileTransferProgress(
            transferId = transferId,
            state = FileTransferState.WAITING_FOR_PEER.name,
            bytesTransferred = (startChunk.toLong() * EncryptedMediaStore.DEFAULT_CHUNK_SIZE.toLong())
                .coerceAtMost(entity.fileSizeBytes),
            lastVerifiedChunk = startChunk
        )
        val req = InviteWireInnerPacket(
            kind = "FILE_REQUEST",
            msgId = "freq_${transferId}_${System.currentTimeMillis()}",
            senderId = room.localSenderId,
            transferId = transferId,
            chunkIndex = startChunk,
            ts = System.currentTimeMillis()
        )
        if (!rtc.sendDirectPacket(room, req)) {
            sendPresencePing(room)
            rtc.ensureConnectionAsOfferer(room)
        }
    }

    override suspend fun deleteLocalFileOnly(messageId: String) {
        val entity = messageDao.getMessageById(messageId) ?: return
        entity.encryptedMediaFileName?.let {
            mediaStore.deleteMedia(it)
            cachedMediaBytes.remove(it)
            cachedThumbnails.remove(it)
        }
        entity.transferId?.let { p2pManager?.clearTransferState(it) }
        messageDao.markLocalFileDeleted(messageId)
    }

    override suspend fun deleteMessageForMe(messageId: String) = withContext(Dispatchers.IO) {
        val entity = messageDao.getMessageById(messageId) ?: return@withContext
        applyLocalMessageDeletion(entity, deletedByPeer = false)
    }

    override suspend fun deleteMessagesForMe(messageIds: List<String>) = withContext(Dispatchers.IO) {
        if (messageIds.isEmpty()) return@withContext
        val entities = messageIds.mapNotNull { messageDao.getMessageById(it) }
        applyLocalMessagesDeletion(entities, deletedByPeer = false)
    }

    override suspend fun deleteMessageForEveryone(messageId: String) = withContext(Dispatchers.IO) {
        deleteMessagesForEveryone(listOf(messageId))
    }

    override suspend fun deleteMessagesForEveryone(messageIds: List<String>) = withContext(Dispatchers.IO) {
        if (messageIds.isEmpty()) return@withContext
        val entities = messageIds.mapNotNull { messageDao.getMessageById(it) }
        if (entities.isEmpty()) return@withContext

        // Instant single-transaction local replacement (media wipe runs in background)
        applyLocalMessagesDeletion(entities, deletedByPeer = false)

        val outgoing = entities.filter { it.isOutgoing }
        if (outgoing.isEmpty()) return@withContext
        val manager = inviteLinkManager ?: return@withContext

        // Persist pending deletes & transmit P2P commands completely off the UI thread
        scope.launch(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            ensurePendingDeletesLoaded()
            var anyQueued = false
            val byChat = outgoing.groupBy { it.chatId }
            for ((chatId, list) in byChat) {
                val room = manager.getRoomByChatId(chatId) ?: continue
                for (entity in list) {
                    pendingDeletes["${room.chatId}|${entity.id}"] = PendingDeleteEntry(
                        chatId = room.chatId,
                        msgId = entity.id,
                        transferId = entity.transferId.orEmpty(),
                        ts = now
                    )
                    anyQueued = true
                }
            }
            if (anyQueued) persistPendingDeletes()

            for ((chatId, list) in byChat) {
                val room = manager.getRoomByChatId(chatId) ?: continue
                var anyFailed = false
                for (entity in list) {
                    val deletePacket = InviteWireInnerPacket(
                        kind = "DELETE_FOR_EVERYONE",
                        msgId = "del_${entity.id}_$now",
                        senderId = room.localSenderId,
                        receiptTargetMsgId = entity.id,
                        transferId = entity.transferId.orEmpty(),
                        ts = now
                    )
                    if (p2pManager?.sendDirectPacket(room, deletePacket) != true) {
                        anyFailed = true
                    }
                }
                if (anyFailed) {
                    // Single presence ping per chat (not N pings!)
                    sendPresencePing(room, force = true)
                }
            }
        }
    }

    override suspend fun requestResendFile(chatId: String, transferId: String) {
        val manager = inviteLinkManager ?: return
        val room = manager.getRoomByChatId(chatId) ?: return
        p2pManager?.clearTransferState(transferId)
        messageDao.updateFileTransferProgress(
            transferId = transferId,
            state = FileTransferState.WAITING_FOR_PEER.name,
            bytesTransferred = 0L,
            lastVerifiedChunk = 0
        )
        val resend = InviteWireInnerPacket(
            kind = "FILE_RESEND_REQUEST",
            msgId = "fres_${transferId}_${System.currentTimeMillis()}",
            senderId = room.localSenderId,
            transferId = transferId,
            ts = System.currentTimeMillis()
        )
        if (p2pManager?.sendDirectPacket(room, resend) != true) {
            sendPresencePing(room, force = true)
            p2pManager?.ensureConnectionAsOfferer(room)
        }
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
            MessageType.VIDEO -> "Video${if (decrypted.body.isNotBlank()) ": ${decrypted.body}" else ""}"
            MessageType.VOICE_NOTE -> decrypted.body.ifBlank { "Voice message" }
            MessageType.FILE -> decrypted.body.ifBlank { "File" }
            MessageType.TEXT, MessageType.SYSTEM -> decrypted.body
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
        database.withTransaction {
            val message = messageDao.getMessageById(messageId)
            if (message == null) {
                // Buffer early DELIVERED/READ receipts that arrive before initial Room insert commits
                if (status == MessageStatus.DELIVERED || status == MessageStatus.READ) {
                    val prev = earlyReceiptsByMsgId[messageId]
                    if (prev != MessageStatus.READ) {
                        earlyReceiptsByMsgId[messageId] = status
                    }
                }
                return@withTransaction
            }
            // Never mark a video/file as DELIVERED (double tick) or READ (blue tick) until full local download is ACKed
            if (message.isOutgoing &&
                !message.transferId.isNullOrBlank() &&
                !message.isFileDelivered &&
                (status == MessageStatus.DELIVERED || status == MessageStatus.READ)
            ) {
                return@withTransaction
            }
            val current = runCatching { MessageStatus.valueOf(message.status) }.getOrNull()
            // Monotonic guard inside transaction so fast P2P DELIVERED/READ receipts can never be overwritten back to SENT
            if (current != null) {
                if (current == MessageStatus.READ && status != MessageStatus.READ) return@withTransaction
                if (current == MessageStatus.DELIVERED &&
                    status != MessageStatus.READ &&
                    status != MessageStatus.DELIVERED
                ) {
                    return@withTransaction
                }
                if (current == MessageStatus.SENT &&
                    (status == MessageStatus.SENDING || status == MessageStatus.FAILED)
                ) {
                    return@withTransaction
                }
            }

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
            .filter {
                !it.isOutgoing &&
                    !it.isSystemMessage &&
                    it.status != MessageStatus.READ.name &&
                    (it.transferId.isNullOrBlank() || it.isFileDelivered)
            }
        database.withTransaction {
            chatDao.resetUnreadCount(chatId)
            messageDao.markIncomingMessagesRead(chatId)
        }
        notifier.cancelChatNotification(chatId)

        val manager = inviteLinkManager
        val room = manager?.getRoomByChatId(chatId)
        if (manager != null && room != null && (unreadIncoming.isNotEmpty() || pendingReadReceiptsByChat[chatId]?.isNotEmpty() == true)) {
            if (unreadIncoming.isNotEmpty()) {
                val queue = pendingReadReceiptsByChat.getOrPut(chatId) {
                    java.util.concurrent.CopyOnWriteArraySet()
                }
                unreadIncoming.takeLast(50).forEach { queue.add(it.id) }
            }
            scope.launch {
                flushPendingReadReceipts(room)
                if (pendingReadReceiptsByChat[chatId]?.isNotEmpty() == true) {
                    // DataChannel not open yet — wake/reconnect peer so queued blue ticks deliver promptly
                    sendPresencePing(room)
                }
            }
        }
    }

    override suspend fun sendTypingIndicator(chatId: String, isTyping: Boolean) {
        val manager = inviteLinkManager
        val room = manager?.getRoomByChatId(chatId)
        if (manager != null && room != null) {
            if (room.isTerminated || room.isRemoved || room.isExpired) return
            if (blockedUsersManager?.isBlocked(room.peerUserId) == true) return
            val now = System.currentTimeMillis()
            if (isTyping) {
                val prev = lastTypingSentMs[chatId] ?: 0L
                if (now - prev < 1_500L) return
                lastTypingSentMs[chatId] = now
            } else {
                lastTypingSentMs.remove(chatId)
            }
            val typingPacket = InviteWireInnerPacket(
                kind = "TYPING",
                msgId = "typ_${room.localSenderId.take(6)}_$now",
                senderId = room.localSenderId,
                isTyping = isTyping,
                ts = now
            )
            sendStatusPacketFast(room, typingPacket)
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
        val messages = messageDao.getMessagesByChat(chatId)
        val mediaFilesToDelete = messages.mapNotNull { it.encryptedMediaFileName }
        mediaFilesToDelete.forEach {
            cachedMediaBytes.remove(it)
            cachedThumbnails.remove(it)
        }
        cachedMessagesByChatId.remove(chatId)
        messages.mapNotNull { it.transferId }.forEach { p2pManager?.clearTransferState(it) }
        database.withTransaction {
            messageDao.deleteMessagesByChatId(chatId)
            chatDao.clearChatContentKeepRow(chatId)
        }
        encryptionRepository.clearSkippedKeys(chatId)
        mediaStore.deleteAllMedia(mediaFilesToDelete)
        notifier.cancelChatNotification(chatId)
    }

    override suspend fun deleteChat(chatId: String) {
        val messages = messageDao.getMessagesByChat(chatId)
        val mediaFilesToDelete = messages.mapNotNull { it.encryptedMediaFileName }
        mediaFilesToDelete.forEach {
            cachedMediaBytes.remove(it)
            cachedThumbnails.remove(it)
        }
        cachedMessagesByChatId.remove(chatId)
        cachedChatsById.remove(chatId)
        messages.mapNotNull { it.transferId }.forEach { p2pManager?.clearTransferState(it) }
        val removedRoom = inviteLinkManager?.removeRoom(chatId)
        removedRoom?.let { inviteRelayClient?.unsubscribe(it.topic) }
        lastSyncByChatMs.remove(chatId)
        database.withTransaction {
            messageDao.deleteMessagesByChatId(chatId)
            chatDao.deleteChatById(chatId)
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
        val key = iv.contentHashCode().toString() + ":" + ciphertext.size
        val cached = decodedPreviewCache[key]
        if (cached != null && cached.iv.contentEquals(iv)) {
            return cached.preview
        }
        val decoded = runCatching {
            encryptionRepository.unsealFromStorage(ciphertext, iv).toString(Charsets.UTF_8)
        }.getOrDefault("")
        if (decodedPreviewCache.size > 200) decodedPreviewCache.clear()
        decodedPreviewCache[key] = CachedPreviewDecode(iv.copyOf(), decoded)
        return decoded
    }

    companion object {
        private const val PRESENCE_TTL_MS = 12L * 3600_000L
        private const val LIVE_REACHABLE_FRESH_MS = 8_000L
        private const val REACHABILITY_PROBE_TIMEOUT_MS = 2_500L
    }
}
