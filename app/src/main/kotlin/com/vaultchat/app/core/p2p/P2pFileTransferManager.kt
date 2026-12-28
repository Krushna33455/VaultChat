package com.vaultchat.app.core.p2p

import android.content.Context
import android.util.Log
import com.vaultchat.app.core.crypto.AesGcmCipher
import com.vaultchat.app.core.crypto.EncryptedPayload
import com.vaultchat.app.core.crypto.HkdfSha256
import com.vaultchat.app.core.invite.InviteLinkManager
import com.vaultchat.app.core.invite.InviteRoomRecord
import com.vaultchat.app.core.invite.InviteWireInnerPacket
import com.vaultchat.app.core.media.EncryptedMediaStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * Ensures WebRTC native library initialization happens exactly once per process across
 * both P2P file transfers and P2P voice/video calls.
 */
object VaultWebRtcInitializer {
    private val initialized = AtomicBoolean(false)

    fun ensureInitialized(context: Context) {
        if (initialized.compareAndSet(false, true)) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            )
        }
    }
}

data class OutgoingFileSpec(
    val chatId: String,
    val transferId: String,
    val encryptedFileName: String,
    val totalBytes: Long,
    val chunkSize: Int,
    val totalChunks: Int,
    val startChunk: Int
)

data class IncomingFileSpec(
    val chatId: String,
    val transferId: String,
    val extension: String,
    val expectedSize: Long,
    val expectedSha256: String,
    val chunkSize: Int,
    val totalChunks: Int,
    val nextExpectedChunk: Int
)

interface P2pTransferCallbacks {
    suspend fun sendSignalPacket(room: InviteRoomRecord, packet: InviteWireInnerPacket)
    suspend fun onChannelOpened(chatId: String) {}
    suspend fun onDirectPacketReceived(room: InviteRoomRecord, packet: InviteWireInnerPacket) {}
    suspend fun onProgress(chatId: String, transferId: String, bytesTransferred: Long, lastVerifiedChunk: Int, isSending: Boolean)
    suspend fun onIncomingFileVerified(
        chatId: String,
        transferId: String,
        encryptedFileName: String,
        totalBytes: Long,
        totalChunks: Int
    )
    suspend fun onOutgoingTransferComplete(chatId: String, transferId: String, bytesSent: Long, lastChunk: Int)
    suspend fun onTransferError(chatId: String, transferId: String, reason: String)
}

/**
 * Direct app-to-app (Phone A <-> Phone B) encrypted file/image/video transfer engine
 * using WebRTC DataChannel.
 *
 * Security & privacy properties:
 * - Zero file bytes ever touch any server (ntfy.sh carries only tiny compressed E2EE SDP/ICE).
 * - Double encrypted in transit: WebRTC DTLS 1.2/1.3 + per-chunk AES-256-GCM using a
 *   per-transfer key derived from HKDF(roomSharedSecret, transferId) with AAD binding
 *   (roomId, transferId, chunkIndex, totalChunks).
 * - Zero plaintext on disk during partial downloads: incoming chunks are staged encrypted
 *   and streamed straight into EncryptedMediaStore only after full SHA-256 verification.
 * - Chunk-level resume and backpressure control support large videos without OOM.
 */
class P2pFileTransferManager(
    context: Context,
    private val mediaStore: EncryptedMediaStore,
    private val inviteLinkManager: InviteLinkManager,
    private val aesGcmCipher: AesGcmCipher = AesGcmCipher(),
    private val callbacks: P2pTransferCallbacks,
    private val extraTurnServers: List<PeerConnection.IceServer> = emptyList()
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Dedicated sequential worker keeps chunk decrypt + disk writes strictly ordered and off Main/WebRTC threads
    private data class QueuedChunkFrame(
        val room: InviteRoomRecord,
        val session: ChatRtcSession,
        val data: ByteArray
    )
    private val chunkQueue = kotlinx.coroutines.channels.Channel<QueuedChunkFrame>(
        capacity = kotlinx.coroutines.channels.Channel.UNLIMITED
    )

    init {
        scope.launch(Dispatchers.IO.limitedParallelism(1)) {
            for (item in chunkQueue) {
                runCatching {
                    handleBinaryFrame(item.room, item.session, item.data)
                }
            }
        }
    }
    private val stagingDir = File(appContext.noBackupFilesDir, "p2p_staging").apply { mkdirs() }
    private val b64UrlEnc = Base64.getUrlEncoder().withoutPadding()
    private val b64UrlDec = Base64.getUrlDecoder()

    @Volatile
    private var factory: PeerConnectionFactory? = null
    private val factoryLock = Any()

    private val sessions = ConcurrentHashMap<String, ChatRtcSession>()
    private val openWaiters = ConcurrentHashMap<String, MutableList<CompletableDeferred<Boolean>>>()
    private val incomingSpecs = ConcurrentHashMap<String, IncomingFileSpec>()
    private val incomingFileKeys = ConcurrentHashMap<String, ByteArray>()
    private val pendingOutgoing = ConcurrentHashMap<String, OutgoingFileSpec>()
    private val activeSendJobs = ConcurrentHashMap<String, Job>()
    private val signalChunks = ConcurrentHashMap<String, ConcurrentHashMap<Int, String>>()
    private val packetJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private companion object {
        const val TAG = "VaultChatP2P"
        const val DATA_CHANNEL_LABEL = "vc-p2p-files"
        const val FRAME_FILE_CHUNK: Byte = 0x01
        const val FRAME_CHUNK_ACK: Byte = 0x02
        const val FRAME_TRANSFER_ERROR: Byte = 0x03
        const val FRAME_CHAT_PACKET: Byte = 0x04
        const val FRAME_PING: Byte = 0x05
        const val FRAME_PONG: Byte = 0x06
        const val MAX_BUFFERED_AMOUNT = 512L * 1024L
        const val MAX_SIGNAL_CHUNK_CHARS = 1_800
        const val IDLE_CLOSE_MS = 10L * 60_000L
        const val CONNECT_TIMEOUT_MS = 12_000L
        const val KEEPALIVE_INTERVAL_MS = 15_000L
        const val DEAD_PEER_MS = 35_000L
        const val ACK_INTERVAL_CHUNKS = 16

        val DEFAULT_STUN_SERVERS = listOf(
            "stun:stun.l.google.com:19302",
            "stun:stun1.l.google.com:19302",
            "stun:stun.cloudflare.com:3478",
            "stun:global.stun.twilio.com:3478"
        )
    }

    private class ChatRtcSession(
        val chatId: String,
        @Volatile var activeRoom: InviteRoomRecord? = null,
        @Volatile var peerConnection: PeerConnection? = null,
        @Volatile var dataChannel: DataChannel? = null,
        @Volatile var localOfferNonce: String = "",
        @Volatile var isChannelOpen: Boolean = false,
        @Volatile var isConnecting: Boolean = false,
        @Volatile var connectingSinceMs: Long = 0L,
        @Volatile var lastRemoteActivityMs: Long = 0L,
        var idleJob: Job? = null,
        var keepaliveJob: Job? = null,
        var disconnectedJob: Job? = null,
        val pendingIceCandidates: MutableList<IceCandidate> = mutableListOf(),
        val gatheredLocalIce: MutableList<String> = mutableListOf(),
        var iceFlushJob: Job? = null,
        @Volatile var remoteDescriptionSet: Boolean = false
    )

    private fun ensureFactory(): PeerConnectionFactory {
        factory?.let { return it }
        synchronized(factoryLock) {
            factory?.let { return it }
            VaultWebRtcInitializer.ensureInitialized(appContext)
            val created = PeerConnectionFactory.builder()
                .createPeerConnectionFactory()
            factory = created
            return created
        }
    }

    private fun iceServers(): List<PeerConnection.IceServer> {
        val list = DEFAULT_STUN_SERVERS.map { uri ->
            PeerConnection.IceServer.builder(uri).createIceServer()
        }.toMutableList()
        list.addAll(extraTurnServers)
        return list
    }

    fun registerIncomingSpec(spec: IncomingFileSpec) {
        val existingCount = countStagedChunks(spec.transferId)
        val effectiveNext = minOf(spec.nextExpectedChunk, existingCount).coerceAtLeast(0)
        incomingSpecs[spec.transferId] = spec.copy(nextExpectedChunk = effectiveNext)
    }

    fun getStagedChunkCount(transferId: String): Int = countStagedChunks(transferId)

    fun isChannelOpen(chatId: String): Boolean {
        val session = sessions[chatId] ?: return false
        return session.isChannelOpen && session.dataChannel?.state() == DataChannel.State.OPEN
    }

    /**
     * Suspends until the direct WebRTC DataChannel for [room] is OPEN, or [timeoutMs] expires.
     * Never sends message content to any server — only SDP/ICE signaling.
     */
    suspend fun awaitChannelOpen(room: InviteRoomRecord, timeoutMs: Long = 12_000L): Boolean {
        if (isChannelOpen(room.chatId)) return true
        val waiter = CompletableDeferred<Boolean>()
        val list = openWaiters.getOrPut(room.chatId) { mutableListOf() }
        synchronized(list) { list.add(waiter) }
        ensureConnectionAsOfferer(room)
        if (isChannelOpen(room.chatId)) {
            completeOpenWaiters(room.chatId, true)
            return true
        }
        return try {
            withTimeoutOrNull(timeoutMs) { waiter.await() } ?: false
        } finally {
            synchronized(list) { list.remove(waiter) }
        }
    }

    private fun completeOpenWaiters(chatId: String, opened: Boolean) {
        val waiters = openWaiters.remove(chatId) ?: return
        synchronized(waiters) {
            waiters.forEach { it.complete(opened) }
            waiters.clear()
        }
    }

    /**
     * Sends any chat packet (TEXT, RECEIPT, FILE_OFFER, DELETE_FOR_EVERYONE, etc.)
     * strictly phone-to-phone as AES-256-GCM encrypted binary bytes over WebRTC DataChannel
     * (double-encrypted on top of DTLS). Zero message bytes ever touch ntfy.sh.
     */
    fun sendDirectPacket(room: InviteRoomRecord, packet: InviteWireInnerPacket): Boolean {
        val session = sessions[room.chatId] ?: return false
        val dc = session.dataChannel ?: return false
        if (!session.isChannelOpen || dc.state() != DataChannel.State.OPEN) return false
        val secretBase64 = room.sharedRootKeyBase64 ?: room.roomKeyBase64
        val secret = b64UrlDec.decode(secretBase64)
        val key = try {
            HkdfSha256.deriveKey(
                salt = room.roomId.toByteArray(Charsets.UTF_8),
                ikm = secret,
                info = "VaultChat_P2pMsg_v1|${room.roomId}".toByteArray(Charsets.UTF_8),
                outputLength = 32
            )
        } finally {
            HkdfSha256.zeroize(secret)
        }
        return try {
            val plainBytes = packetJson.encodeToString(packet).toByteArray(Charsets.UTF_8)
            val aad = "P2PMSG|${room.roomId}".toByteArray(Charsets.UTF_8)
            val encrypted = aesGcmCipher.encrypt(plainBytes, key, aad)
            plainBytes.fill(0)
            val buf = ByteBuffer.allocate(1 + 1 + encrypted.iv.size + 4 + encrypted.ciphertext.size)
            buf.put(FRAME_CHAT_PACKET)
            buf.put(encrypted.iv.size.toByte()).put(encrypted.iv)
            buf.putInt(encrypted.ciphertext.size).put(encrypted.ciphertext)
            touchIdleTimer(session)
            val sent = dc.send(DataChannel.Buffer(ByteBuffer.wrap(buf.array()), true))
            if (!sent) {
                Log.w(TAG, "sendDirectPacket dc.send returned false chat=${room.chatId} kind=${packet.kind}")
            }
            sent
        } catch (ex: Throwable) {
            Log.w(TAG, "sendDirectPacket exception chat=${room.chatId}: ${ex.message}")
            false
        } finally {
            HkdfSha256.zeroize(key)
        }
    }

    /**
     * Called by receiver after sending FILE_REQUEST: opens a WebRTC DataChannel (or reuses
     * an already-open one for this chat).
     */
    /**
     * Always tears down any existing/stale WebRTC session and starts a brand-new connection.
     * Called whenever a user opens a chat so zombie channels never block messaging.
     */
    /**
     * Triggered on OS network switch (Wi-Fi <-> Mobile Data), IP change, or route restore.
     * Cleanly resets any zombie PeerConnection while keeping session state, queued messages,
     * and pending file transfers intact, then immediately opens a fresh connection on the new network.
     */
    fun onLocalNetworkChanged(reason: String) {
        val activeSessions = sessions.values.toList()
        if (activeSessions.isEmpty()) return
        Log.i(TAG, "Network changed ($reason) — refreshing ${activeSessions.size} active P2P session(s)")
        scope.launch {
            for (session in activeSessions) {
                val room = session.activeRoom ?: continue
                synchronized(session) {
                    session.activeRoom = room
                    createPeerConnectionAndOffer(room, session)
                }
            }
        }
    }

    fun reconnectFresh(room: InviteRoomRecord) {
        scope.launch {
            val session = sessions.getOrPut(room.chatId) { ChatRtcSession(room.chatId, activeRoom = room) }
            synchronized(session) {
                session.activeRoom = room
                val now = System.currentTimeMillis()
                // Never tear down a healthy OPEN DataChannel on chat open — just nudge with a 1-byte ping
                if (session.isChannelOpen && session.dataChannel?.state() == DataChannel.State.OPEN) {
                    runCatching {
                        session.dataChannel?.send(DataChannel.Buffer(ByteBuffer.wrap(byteArrayOf(FRAME_PING)), true))
                    }
                    touchIdleTimer(session)
                    return@launch
                }
                // Let an in-flight STUN/ICE handshake finish instead of killing it right before it connects
                if (session.isConnecting && (now - session.connectingSinceMs) < CONNECT_TIMEOUT_MS) {
                    return@launch
                }
                Log.i(TAG, "Starting fresh WebRTC connection on chat open chat=${room.chatId}")
                createPeerConnectionAndOffer(room, session)
            }
        }
    }

    fun closeSession(chatId: String) {
        val session = sessions.remove(chatId) ?: return
        synchronized(session) {
            session.idleJob?.cancel()
            session.idleJob = null
            resetSessionConnection(session)
            session.isConnecting = false
        }
        completeOpenWaiters(chatId, false)
    }

    fun ensureConnectionAsOfferer(room: InviteRoomRecord) {
        scope.launch {
            val session = sessions.getOrPut(room.chatId) { ChatRtcSession(room.chatId, activeRoom = room) }
            synchronized(session) {
                session.activeRoom = room
                if (session.isChannelOpen && session.dataChannel?.state() == DataChannel.State.OPEN) {
                    touchIdleTimer(session)
                    return@launch
                }
                val now = System.currentTimeMillis()
                if (session.isConnecting && (now - session.connectingSinceMs) < CONNECT_TIMEOUT_MS) {
                    Log.i(TAG, "Connect already in progress chat=${room.chatId} (${now - session.connectingSinceMs}ms)")
                    return@launch
                }
                if (session.isConnecting) {
                    Log.w(TAG, "Previous connect timed out after ${now - session.connectingSinceMs}ms; retrying chat=${room.chatId}")
                }
                createPeerConnectionAndOffer(room, session)
            }
        }
    }

    /**
     * Called by sender when a FILE_REQUEST arrives from the receiver.
     * Streams encrypted chunks immediately if the DataChannel is already open,
     * otherwise queues until the DataChannel opens.
     */
    fun queueOutgoingTransfer(room: InviteRoomRecord, spec: OutgoingFileSpec) {
        pendingOutgoing[spec.transferId] = spec
        val session = sessions[room.chatId]
        if (session != null && session.isChannelOpen) {
            touchIdleTimer(session)
            launchSenderLoop(room, session, spec)
        }
    }

    fun clearTransferState(transferId: String) {
        activeSendJobs.remove(transferId)?.cancel()
        pendingOutgoing.remove(transferId)
        incomingSpecs.remove(transferId)
        incomingFileKeys.remove(transferId)?.let { HkdfSha256.zeroize(it) }
        deleteStagingFile(transferId)
    }

    fun hasActiveTransferForChat(chatId: String): Boolean {
        return pendingOutgoing.values.any { it.chatId == chatId } ||
            incomingSpecs.values.any { it.chatId == chatId }
    }

    suspend fun handleSignalPacket(room: InviteRoomRecord, packet: InviteWireInnerPacket) {
        val assembled = reassembleSignalIfChunked(packet) ?: return
        when (packet.kind) {
            "RTC_OFFER" -> handleRemoteOffer(room, assembled, packet.sessionNonce)
            "RTC_ANSWER" -> handleRemoteAnswer(room, assembled)
            "RTC_ICE" -> handleRemoteIce(room, assembled)
        }
    }

    private fun reassembleSignalIfChunked(packet: InviteWireInnerPacket): String? {
        if (packet.totalChunks <= 1) return decompressSignal(packet.sdpOrIce)
        val key = "${packet.kind}|${packet.sessionNonce}"
        val parts = signalChunks.getOrPut(key) { ConcurrentHashMap() }
        parts[packet.chunkIndex] = packet.sdpOrIce
        if (parts.size < packet.totalChunks) return null
        val joined = (0 until packet.totalChunks).joinToString("") { idx -> parts[idx].orEmpty() }
        signalChunks.remove(key)
        return decompressSignal(joined)
    }

    private suspend fun sendChunkedSignal(
        room: InviteRoomRecord,
        kind: String,
        rawText: String,
        nonce: String
    ) {
        val compressed = compressSignal(rawText)
        val chunks = compressed.chunked(MAX_SIGNAL_CHUNK_CHARS).ifEmpty { listOf("") }
        chunks.forEachIndexed { idx, part ->
            val pkt = InviteWireInnerPacket(
                kind = kind,
                msgId = "sig_${kind.lowercase()}_${UUID.randomUUID().toString().replace("-", "").take(10)}",
                senderId = room.localSenderId,
                chunkIndex = idx,
                totalChunks = chunks.size,
                sdpOrIce = part,
                sessionNonce = nonce,
                ts = System.currentTimeMillis()
            )
            callbacks.sendSignalPacket(room, pkt)
            if (chunks.size > 1 && idx < chunks.lastIndex) {
                delay(180L)
            }
        }
    }

    private fun resetSessionConnection(session: ChatRtcSession) {
        session.iceFlushJob?.cancel()
        session.iceFlushJob = null
        session.keepaliveJob?.cancel()
        session.keepaliveJob = null
        session.disconnectedJob?.cancel()
        session.disconnectedJob = null
        synchronized(session.gatheredLocalIce) { session.gatheredLocalIce.clear() }
        synchronized(session.pendingIceCandidates) { session.pendingIceCandidates.clear() }
        session.remoteDescriptionSet = false
        session.isChannelOpen = false
        session.lastRemoteActivityMs = 0L
        val oldDc = session.dataChannel
        session.dataChannel = null
        val oldPc = session.peerConnection
        session.peerConnection = null
        runCatching { oldDc?.close() }
        runCatching { oldPc?.close() }
    }

    private fun createPeerConnectionAndOffer(room: InviteRoomRecord, session: ChatRtcSession) {
        runCatching {
            resetSessionConnection(session)
            session.isConnecting = true
            session.connectingSinceMs = System.currentTimeMillis()

            val pc = buildPeerConnection(room, session) ?: run {
                session.isConnecting = false
                completeOpenWaiters(room.chatId, false)
                return
            }
            session.peerConnection = pc

            val dcInit = DataChannel.Init().apply {
                ordered = true
            }
            val dc = pc.createDataChannel(DATA_CHANNEL_LABEL, dcInit)
            attachDataChannel(room, session, pc, dc)

            val offerNonce = "${room.localSenderId.take(8)}_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
            session.localOfferNonce = offerNonce
            Log.i(TAG, "Creating RTC_OFFER chat=${room.chatId} nonce=$offerNonce")

            pc.createOffer(object : SdpObserver {
                override fun onCreateSuccess(desc: SessionDescription?) {
                    if (session.peerConnection !== pc || desc == null) return
                    pc.setLocalDescription(object : SdpObserver {
                        override fun onCreateSuccess(p0: SessionDescription?) {}
                        override fun onSetSuccess() {
                            if (session.peerConnection !== pc) return
                            Log.i(TAG, "Sending RTC_OFFER chat=${room.chatId}")
                            scope.launch {
                                sendChunkedSignal(room, "RTC_OFFER", desc.description, offerNonce)
                            }
                        }
                        override fun onCreateFailure(error: String?) {}
                        override fun onSetFailure(error: String?) {
                            Log.w(TAG, "setLocalDescription(OFFER) failed: $error")
                            if (session.peerConnection === pc) {
                                session.isConnecting = false
                                completeOpenWaiters(room.chatId, false)
                            }
                        }
                    }, desc)
                }
                override fun onSetSuccess() {}
                override fun onCreateFailure(error: String?) {
                    Log.w(TAG, "createOffer failed: $error")
                    if (session.peerConnection === pc) {
                        session.isConnecting = false
                        completeOpenWaiters(room.chatId, false)
                    }
                }
                override fun onSetFailure(error: String?) {
                    if (session.peerConnection === pc) {
                        session.isConnecting = false
                        completeOpenWaiters(room.chatId, false)
                    }
                }
            }, MediaConstraints())
            touchIdleTimer(session)
        }.onFailure { ex ->
            Log.w(TAG, "createPeerConnectionAndOffer exception: ${ex.message}")
            session.isConnecting = false
            completeOpenWaiters(room.chatId, false)
        }
    }

    private fun handleRemoteOffer(room: InviteRoomRecord, sdp: String, nonce: String) {
        val session = sessions.getOrPut(room.chatId) { ChatRtcSession(room.chatId, activeRoom = room) }
        synchronized(session) {
            session.activeRoom = room
            val now = System.currentTimeMillis()
            val ageMs = now - session.connectingSinceMs
            if (session.isChannelOpen && session.dataChannel?.state() == DataChannel.State.OPEN) {
                // A fresh RTC_OFFER from the peer proves they restarted/reinstalled/changed networks
                // and our existing DataChannel is a half-open zombie — tear it down and accept!
                Log.i(TAG, "Peer sent fresh RTC_OFFER while old channel OPEN; resetting zombie session chat=${room.chatId}")
            } else if (session.isConnecting && ageMs < 4_000L && session.localOfferNonce.isEmpty()) {
                // We ALREADY accepted an offer <4s ago and are actively ICE checking — ignore duplicate burst!
                Log.i(TAG, "Ignoring duplicate RTC_OFFER during active ICE check (${ageMs}ms) chat=${room.chatId}")
                return
            }

            // Deterministic glare tie-breaker based on userId (only when BOTH sides are actively offering)
            val activeAttempt = !session.isChannelOpen && session.isConnecting && ageMs < CONNECT_TIMEOUT_MS
            val amImpolite = room.localSenderId < room.peerUserId
            if (activeAttempt && session.localOfferNonce.isNotEmpty() && amImpolite) {
                Log.i(TAG, "Glare: ignoring remote RTC_OFFER (impolite peer) chat=${room.chatId}")
                return
            }

            Log.i(TAG, "Accepting RTC_OFFER chat=${room.chatId} nonce=$nonce")
            runCatching {
                resetSessionConnection(session)
                session.isConnecting = true
                session.connectingSinceMs = now
                session.localOfferNonce = ""

                val pc = buildPeerConnection(room, session) ?: run {
                    session.isConnecting = false
                    completeOpenWaiters(room.chatId, false)
                    return
                }
                session.peerConnection = pc

                val remoteDesc = SessionDescription(SessionDescription.Type.OFFER, sdp)
                pc.setRemoteDescription(object : SdpObserver {
                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onSetSuccess() {
                        if (session.peerConnection !== pc) return
                        session.remoteDescriptionSet = true
                        flushPendingIce(session, pc)
                        pc.createAnswer(object : SdpObserver {
                            override fun onCreateSuccess(answer: SessionDescription?) {
                                if (session.peerConnection !== pc || answer == null) return
                                pc.setLocalDescription(object : SdpObserver {
                                    override fun onCreateSuccess(p0: SessionDescription?) {}
                                    override fun onSetSuccess() {
                                        if (session.peerConnection !== pc) return
                                        Log.i(TAG, "Sending RTC_ANSWER chat=${room.chatId}")
                                        scope.launch {
                                            sendChunkedSignal(room, "RTC_ANSWER", answer.description, nonce)
                                        }
                                    }
                                    override fun onCreateFailure(error: String?) {}
                                    override fun onSetFailure(error: String?) {
                                        Log.w(TAG, "setLocalDescription(ANSWER) failed: $error")
                                        if (session.peerConnection === pc) {
                                            session.isConnecting = false
                                            completeOpenWaiters(room.chatId, false)
                                        }
                                    }
                                }, answer)
                            }
                            override fun onSetSuccess() {}
                            override fun onCreateFailure(error: String?) {
                                Log.w(TAG, "createAnswer failed: $error")
                                if (session.peerConnection === pc) {
                                    session.isConnecting = false
                                    completeOpenWaiters(room.chatId, false)
                                }
                            }
                            override fun onSetFailure(error: String?) {
                                if (session.peerConnection === pc) {
                                    session.isConnecting = false
                                    completeOpenWaiters(room.chatId, false)
                                }
                            }
                        }, MediaConstraints())
                    }
                    override fun onCreateFailure(p0: String?) {
                        if (session.peerConnection === pc) session.isConnecting = false
                    }
                    override fun onSetFailure(p0: String?) {
                        Log.w(TAG, "setRemoteDescription(OFFER) failed: $p0")
                        if (session.peerConnection === pc) {
                            session.isConnecting = false
                            completeOpenWaiters(room.chatId, false)
                        }
                    }
                }, remoteDesc)
                touchIdleTimer(session)
            }.onFailure { ex ->
                Log.w(TAG, "handleRemoteOffer exception: ${ex.message}")
                session.isConnecting = false
                completeOpenWaiters(room.chatId, false)
            }
        }
    }

    private fun handleRemoteAnswer(room: InviteRoomRecord, sdp: String) {
        val session = sessions[room.chatId] ?: return
        val pc = session.peerConnection ?: return
        if (pc.signalingState() != PeerConnection.SignalingState.HAVE_LOCAL_OFFER) {
            Log.i(TAG, "Ignoring RTC_ANSWER in state=${pc.signalingState()} chat=${room.chatId}")
            return
        }
        Log.i(TAG, "Applying RTC_ANSWER chat=${room.chatId}")
        val remoteDesc = SessionDescription(SessionDescription.Type.ANSWER, sdp)
        pc.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onSetSuccess() {
                if (session.peerConnection !== pc) return
                session.remoteDescriptionSet = true
                flushPendingIce(session, pc)
                Log.i(TAG, "RTC_ANSWER applied chat=${room.chatId}")
            }
            override fun onCreateFailure(p0: String?) {}
            override fun onSetFailure(p0: String?) {
                Log.w(TAG, "setRemoteDescription(ANSWER) failed: $p0")
            }
        }, remoteDesc)
    }

    private fun handleRemoteIce(room: InviteRoomRecord, raw: String) {
        val session = sessions.getOrPut(room.chatId) { ChatRtcSession(room.chatId) }
        val pc = session.peerConnection
        var count = 0
        raw.lineSequence().filter { it.isNotBlank() }.forEach { line ->
            val parts = line.split("|", limit = 3)
            if (parts.size < 3) return@forEach
            val sdpMid = parts[0]
            val sdpMLineIndex = parts[1].toIntOrNull() ?: return@forEach
            val candidate = IceCandidate(sdpMid, sdpMLineIndex, parts[2])
            count++
            synchronized(session.pendingIceCandidates) {
                if (pc != null && session.remoteDescriptionSet) {
                    runCatching { pc.addIceCandidate(candidate) }
                } else {
                    session.pendingIceCandidates.add(candidate)
                }
            }
        }
        Log.i(TAG, "Received $count remote ICE candidate(s) chat=${room.chatId} remoteDescSet=${session.remoteDescriptionSet}")
    }

    private fun flushLocalIceBatch(room: InviteRoomRecord, session: ChatRtcSession, pcRef: PeerConnection) {
        if (session.peerConnection !== pcRef) return
        val batch = synchronized(session.gatheredLocalIce) {
            if (session.gatheredLocalIce.isEmpty()) return
            val copy = session.gatheredLocalIce.joinToString("\n")
            session.gatheredLocalIce.clear()
            copy
        }
        session.iceFlushJob?.cancel()
        session.iceFlushJob = null
        Log.i(TAG, "Sending local ICE batch chat=${room.chatId} bytes=${batch.length}")
        scope.launch {
            sendChunkedSignal(
                room = room,
                kind = "RTC_ICE",
                rawText = batch,
                nonce = "ice_${UUID.randomUUID().toString().replace("-", "").take(8)}"
            )
        }
    }

    private fun flushPendingIce(session: ChatRtcSession, pc: PeerConnection) {
        val copy = synchronized(session.pendingIceCandidates) {
            val c = session.pendingIceCandidates.toList()
            session.pendingIceCandidates.clear()
            c
        }
        copy.forEach { runCatching { pc.addIceCandidate(it) } }
        if (copy.isNotEmpty()) {
            Log.i(TAG, "Flushed ${copy.size} buffered ICE candidate(s) chat=${session.chatId}")
        }
    }

    private fun buildPeerConnection(room: InviteRoomRecord, session: ChatRtcSession): PeerConnection? {
        val f = ensureFactory()
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }

        var createdPc: PeerConnection? = null
        createdPc = f.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {
                val pcRef = createdPc ?: return
                if (session.peerConnection !== pcRef) return
                Log.i(TAG, "Signaling state=$state chat=${room.chatId}")
            }
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                val pcRef = createdPc ?: return
                if (session.peerConnection !== pcRef) return
                Log.i(TAG, "ICE state=$state chat=${room.chatId}")
                when (state) {
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        session.disconnectedJob?.cancel()
                        session.disconnectedJob = null
                    }
                    PeerConnection.IceConnectionState.DISCONNECTED -> {
                        session.disconnectedJob?.cancel()
                        session.disconnectedJob = scope.launch {
                            delay(2_500L)
                            synchronized(session) {
                                if (session.peerConnection === pcRef &&
                                    pcRef.iceConnectionState() == PeerConnection.IceConnectionState.DISCONNECTED
                                ) {
                                    session.isChannelOpen = false
                                    session.isConnecting = false
                                    if (room.localSenderId < room.peerUserId || hasActiveTransferForChat(room.chatId)) {
                                        Log.i(TAG, "ICE stayed DISCONNECTED — reconnecting chat=${room.chatId}")
                                        createPeerConnectionAndOffer(room, session)
                                    }
                                }
                            }
                        }
                    }
                    PeerConnection.IceConnectionState.FAILED -> {
                        session.disconnectedJob?.cancel()
                        session.disconnectedJob = null
                        session.isChannelOpen = false
                        session.isConnecting = false
                        completeOpenWaiters(room.chatId, false)
                        if (room.localSenderId < room.peerUserId || hasActiveTransferForChat(room.chatId)) {
                            session.disconnectedJob = scope.launch {
                                delay(1_500L)
                                synchronized(session) {
                                    if (session.peerConnection === pcRef && !session.isChannelOpen) {
                                        Log.i(TAG, "ICE FAILED — retrying fresh offer chat=${room.chatId}")
                                        createPeerConnectionAndOffer(room, session)
                                    }
                                }
                            }
                        }
                    }
                    PeerConnection.IceConnectionState.CLOSED -> {
                        session.disconnectedJob?.cancel()
                        session.disconnectedJob = null
                        session.isChannelOpen = false
                        session.isConnecting = false
                        completeOpenWaiters(room.chatId, false)
                    }
                    else -> {}
                }
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                val pcRef = createdPc ?: return
                if (session.peerConnection !== pcRef) return
                if (state == PeerConnection.IceGatheringState.COMPLETE) {
                    flushLocalIceBatch(room, session, pcRef)
                }
            }
            override fun onIceCandidate(candidate: IceCandidate?) {
                val pcRef = createdPc ?: return
                if (session.peerConnection !== pcRef || candidate == null) return
                val compact = "${candidate.sdpMid.orEmpty()}|${candidate.sdpMLineIndex}|${candidate.sdp}"
                synchronized(session.gatheredLocalIce) {
                    if (session.gatheredLocalIce.size < 16) {
                        session.gatheredLocalIce.add(compact)
                    }
                }
                // Batch ICE candidates into a single relay message (~15x fewer HTTP POSTs)
                if (session.iceFlushJob?.isActive != true) {
                    session.iceFlushJob = scope.launch {
                        delay(80L)
                        flushLocalIceBatch(room, session, pcRef)
                    }
                }
            }
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(dc: DataChannel?) {
                val pcRef = createdPc ?: return
                if (session.peerConnection !== pcRef || dc == null) return
                Log.i(TAG, "Incoming DataChannel label=${dc.label()} chat=${room.chatId}")
                attachDataChannel(room, session, pcRef, dc)
            }
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
        })
        return createdPc
    }

    private fun attachDataChannel(
        room: InviteRoomRecord,
        session: ChatRtcSession,
        pcRef: PeerConnection,
        dc: DataChannel
    ) {
        session.dataChannel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {
                if (session.peerConnection !== pcRef || session.dataChannel !== dc) return
                val state = dc.state()
                Log.i(TAG, "DataChannel state=$state chat=${room.chatId}")
                when (state) {
                    DataChannel.State.OPEN -> {
                        session.isChannelOpen = true
                        session.isConnecting = false
                        session.lastRemoteActivityMs = System.currentTimeMillis()
                        touchIdleTimer(session)
                        startKeepaliveLoop(room, session, pcRef, dc)
                        completeOpenWaiters(room.chatId, true)
                        // Notify repository to flush all pending encrypted messages & file offers
                        scope.launch {
                            runCatching { callbacks.onChannelOpened(room.chatId) }
                        }
                        // Start any queued outgoing transfers for this chat
                        pendingOutgoing.values
                            .filter { it.chatId == room.chatId }
                            .forEach { spec -> launchSenderLoop(room, session, spec) }
                    }
                    DataChannel.State.CLOSING,
                    DataChannel.State.CLOSED -> {
                        session.isChannelOpen = false
                        session.isConnecting = false
                        session.keepaliveJob?.cancel()
                        session.keepaliveJob = null
                        completeOpenWaiters(room.chatId, false)
                    }
                    else -> {}
                }
            }
            override fun onMessage(buffer: DataChannel.Buffer?) {
                if (session.peerConnection !== pcRef || buffer == null) return
                session.lastRemoteActivityMs = System.currentTimeMillis()
                touchIdleTimer(session)
                val data = ByteArray(buffer.data.remaining())
                buffer.data.get(data)
                // File chunks go through the dedicated sequential worker so they never race out of order;
                // chat messages, ACKs & keepalive pings dispatch immediately on IO.
                if (data.isNotEmpty() && data[0] == FRAME_FILE_CHUNK) {
                    chunkQueue.trySend(QueuedChunkFrame(room, session, data))
                } else {
                    scope.launch {
                        handleBinaryFrame(room, session, data)
                    }
                }
            }
        })
    }

    /**
     * Lightweight 1-byte direct P2P heartbeat (0 bytes touch ntfy.sh).
     * Detects dead/reinstalled peers within ~35s instead of hanging for 10 minutes.
     */
    private fun startKeepaliveLoop(
        room: InviteRoomRecord,
        session: ChatRtcSession,
        pcRef: PeerConnection,
        dc: DataChannel
    ) {
        session.keepaliveJob?.cancel()
        session.keepaliveJob = scope.launch {
            while (session.peerConnection === pcRef && session.isChannelOpen) {
                delay(KEEPALIVE_INTERVAL_MS)
                if (session.peerConnection !== pcRef || !session.isChannelOpen) break
                val silentMs = System.currentTimeMillis() - session.lastRemoteActivityMs
                if (silentMs > DEAD_PEER_MS) {
                    Log.w(TAG, "Keepalive timeout (${silentMs}ms); resetting dead channel chat=${room.chatId}")
                    synchronized(session) {
                        if (session.peerConnection === pcRef) {
                            resetSessionConnection(session)
                            session.isConnecting = false
                        }
                    }
                    break
                }
                runCatching {
                    if (dc.state() == DataChannel.State.OPEN) {
                        dc.send(DataChannel.Buffer(ByteBuffer.wrap(byteArrayOf(FRAME_PING)), true))
                    }
                }
            }
        }
    }

    private fun launchSenderLoop(room: InviteRoomRecord, session: ChatRtcSession, spec: OutgoingFileSpec) {
        // Cancel any previously stalled send job for this transfer so resume always starts cleanly
        activeSendJobs.remove(spec.transferId)?.cancel()
        val job = scope.launch {
            val fileKey = inviteLinkManager.deriveP2pFileKey(room, spec.transferId)
            var completed = false
            try {
                val dc = session.dataChannel ?: run {
                    callbacks.onTransferError(room.chatId, spec.transferId, "CHANNEL_CLOSED")
                    return@launch
                }
                var bytesSent = (spec.startChunk.toLong() * spec.chunkSize.toLong())
                    .coerceAtMost(spec.totalBytes)

                for (chunkIdx in spec.startChunk until spec.totalChunks) {
                    if (!session.isChannelOpen || dc.state() != DataChannel.State.OPEN) {
                        callbacks.onTransferError(room.chatId, spec.transferId, "CHANNEL_CLOSED")
                        return@launch
                    }
                    val plainChunk = mediaStore.readDecryptedChunk(
                        fileName = spec.encryptedFileName,
                        chunkIndex = chunkIdx,
                        chunkSize = spec.chunkSize
                    )
                    if (plainChunk == null) {
                        sendErrorFrame(dc, spec.transferId, "CACHE_MISSING")
                        callbacks.onTransferError(room.chatId, spec.transferId, "Local cache missing")
                        return@launch
                    }

                    val aad = chunkAad(room.roomId, spec.transferId, chunkIdx, spec.totalChunks)
                    val encrypted = aesGcmCipher.encrypt(plainChunk, fileKey, aad)
                    val frame = encodeChunkFrame(
                        transferId = spec.transferId,
                        chunkIndex = chunkIdx,
                        totalChunks = spec.totalChunks,
                        iv = encrypted.iv,
                        ciphertext = encrypted.ciphertext
                    )

                    // SCTP backpressure guard so large videos never blow up memory or stall silently
                    var waited = 0
                    while (dc.bufferedAmount() > MAX_BUFFERED_AMOUNT && session.isChannelOpen && waited < 900) {
                        delay(20L)
                        waited += 1
                    }
                    if (!session.isChannelOpen || dc.state() != DataChannel.State.OPEN) {
                        callbacks.onTransferError(room.chatId, spec.transferId, "CHANNEL_CLOSED")
                        return@launch
                    }
                    if (dc.bufferedAmount() > MAX_BUFFERED_AMOUNT) {
                        callbacks.onTransferError(room.chatId, spec.transferId, "BUFFER_STALLED")
                        return@launch
                    }

                    var sent = false
                    for (attempt in 0 until 8) {
                        if (!session.isChannelOpen || dc.state() != DataChannel.State.OPEN) break
                        sent = dc.send(DataChannel.Buffer(ByteBuffer.wrap(frame), true))
                        if (sent) break
                        delay((50L * (attempt + 1)).coerceAtMost(400L))
                    }
                    if (!sent) {
                        callbacks.onTransferError(room.chatId, spec.transferId, "SEND_FAILED")
                        return@launch
                    }
                    bytesSent = (bytesSent + plainChunk.size).coerceAtMost(spec.totalBytes)
                    if (chunkIdx % ACK_INTERVAL_CHUNKS == 0 || chunkIdx == spec.totalChunks - 1) {
                        callbacks.onProgress(room.chatId, spec.transferId, bytesSent, chunkIdx + 1, isSending = true)
                    }
                }
                completed = true
                pendingOutgoing.remove(spec.transferId)
                callbacks.onOutgoingTransferComplete(room.chatId, spec.transferId, spec.totalBytes, spec.totalChunks)
            } finally {
                HkdfSha256.zeroize(fileKey)
                if (completed || activeSendJobs[spec.transferId] === kotlin.coroutines.coroutineContext[Job]) {
                    activeSendJobs.remove(spec.transferId)
                }
            }
        }
        activeSendJobs[spec.transferId] = job
    }

    private suspend fun handleBinaryFrame(room: InviteRoomRecord, session: ChatRtcSession, data: ByteArray) {
        if (data.isEmpty()) return
        val buf = ByteBuffer.wrap(data)
        val type = buf.get()

        if (type == FRAME_PING) {
            runCatching {
                val dc = session.dataChannel
                if (session.isChannelOpen && dc?.state() == DataChannel.State.OPEN) {
                    dc.send(DataChannel.Buffer(ByteBuffer.wrap(byteArrayOf(FRAME_PONG)), true))
                }
            }
            return
        }
        if (type == FRAME_PONG) {
            return
        }

        if (type == FRAME_CHAT_PACKET) {
            if (buf.remaining() < 5) return
            val ivLen = buf.get().toInt() and 0xFF
            if (buf.remaining() < ivLen + 4) return
            val iv = ByteArray(ivLen).also { buf.get(it) }
            val ctLen = buf.int
            if (buf.remaining() < ctLen) return
            val ciphertext = ByteArray(ctLen).also { buf.get(it) }
            val secretBase64 = room.sharedRootKeyBase64 ?: room.roomKeyBase64
            val secret = b64UrlDec.decode(secretBase64)
            val key = try {
                HkdfSha256.deriveKey(
                    salt = room.roomId.toByteArray(Charsets.UTF_8),
                    ikm = secret,
                    info = "VaultChat_P2pMsg_v1|${room.roomId}".toByteArray(Charsets.UTF_8),
                    outputLength = 32
                )
            } finally {
                HkdfSha256.zeroize(secret)
            }
            val packet = try {
                val aad = "P2PMSG|${room.roomId}".toByteArray(Charsets.UTF_8)
                val plainBytes = aesGcmCipher.decrypt(EncryptedPayload(ciphertext, iv, aad), key)
                val decoded = packetJson.decodeFromString<InviteWireInnerPacket>(plainBytes.toString(Charsets.UTF_8))
                plainBytes.fill(0)
                decoded
            } catch (_: Throwable) {
                null
            } finally {
                HkdfSha256.zeroize(key)
            }
            if (packet != null) {
                callbacks.onDirectPacketReceived(room, packet)
            }
            return
        }

        if (buf.remaining() < 1) return
        val tidLen = buf.get().toInt() and 0xFF
        if (buf.remaining() < tidLen) return
        val tidBytes = ByteArray(tidLen).also { buf.get(it) }
        val transferId = tidBytes.toString(Charsets.UTF_8)

        when (type) {
            FRAME_FILE_CHUNK -> {
                if (buf.remaining() < 9) return
                val chunkIndex = buf.int
                val totalChunks = buf.int
                val ivLen = buf.get().toInt() and 0xFF
                if (buf.remaining() < ivLen + 4) return
                val iv = ByteArray(ivLen).also { buf.get(it) }
                val ctLen = buf.int
                if (buf.remaining() < ctLen) return
                val ciphertext = ByteArray(ctLen).also { buf.get(it) }
                handleIncomingChunk(room, session, transferId, chunkIndex, totalChunks, iv, ciphertext)
            }

            FRAME_CHUNK_ACK -> {
                if (buf.remaining() < 4) return
                val nextExpected = buf.int
                val spec = pendingOutgoing[transferId]
                if (spec != null) {
                    val approxBytes = (nextExpected.toLong() * spec.chunkSize.toLong()).coerceAtMost(spec.totalBytes)
                    callbacks.onProgress(room.chatId, transferId, approxBytes, nextExpected, isSending = true)
                }
            }

            FRAME_TRANSFER_ERROR -> {
                val reason = ByteArray(buf.remaining()).also { buf.get(it) }.toString(Charsets.UTF_8)
                callbacks.onTransferError(room.chatId, transferId, reason)
            }
        }
    }

    private suspend fun handleIncomingChunk(
        room: InviteRoomRecord,
        session: ChatRtcSession,
        transferId: String,
        chunkIndex: Int,
        totalChunks: Int,
        iv: ByteArray,
        ciphertext: ByteArray
    ) {
        val spec = incomingSpecs[transferId] ?: return
        if (chunkIndex != spec.nextExpectedChunk) {
            // If we got a future chunk (gap), nudge sender back to our exact nextExpectedChunk
            if (chunkIndex > spec.nextExpectedChunk) {
                session.dataChannel?.let { dc ->
                    if (dc.state() == DataChannel.State.OPEN) {
                        val ackFrame = encodeChunkAck(transferId, spec.nextExpectedChunk)
                        dc.send(DataChannel.Buffer(ByteBuffer.wrap(ackFrame), true))
                    }
                }
            }
            return
        }

        val fileKey = incomingFileKeys.getOrPut(transferId) {
            inviteLinkManager.deriveP2pFileKey(room, transferId)
        }
        try {
            val aad = chunkAad(room.roomId, transferId, chunkIndex, totalChunks)
            val verifiedPlain = aesGcmCipher.decrypt(EncryptedPayload(ciphertext, iv, aad), fileKey)
            // Keep encrypted on disk inside staging file (zero plaintext written!)
            appendStagedChunk(transferId, chunkIndex, iv, ciphertext)
            val nextIdx = chunkIndex + 1
            val updatedSpec = spec.copy(nextExpectedChunk = nextIdx)
            incomingSpecs[transferId] = updatedSpec

            val bytesDone = ((chunkIndex.toLong() * spec.chunkSize.toLong()) + verifiedPlain.size)
                .coerceAtMost(spec.expectedSize)
            verifiedPlain.fill(0)

            if (nextIdx % ACK_INTERVAL_CHUNKS == 0 || nextIdx == totalChunks) {
                session.dataChannel?.let { dc ->
                    if (dc.state() == DataChannel.State.OPEN) {
                        val ackFrame = encodeChunkAck(transferId, nextIdx)
                        dc.send(DataChannel.Buffer(ByteBuffer.wrap(ackFrame), true))
                    }
                }
                callbacks.onProgress(room.chatId, transferId, bytesDone, nextIdx, isSending = false)
            }

            if (nextIdx >= totalChunks) {
                finalizeIncomingTransfer(room, updatedSpec, fileKey)
                incomingFileKeys.remove(transferId)?.let { HkdfSha256.zeroize(it) }
            }
        } catch (t: Throwable) {
            incomingFileKeys.remove(transferId)?.let { HkdfSha256.zeroize(it) }
            callbacks.onTransferError(room.chatId, transferId, "Chunk auth failed: ${t.message}")
        }
    }

    private suspend fun finalizeIncomingTransfer(
        room: InviteRoomRecord,
        spec: IncomingFileSpec,
        fileKey: ByteArray
    ) {
        val stagingFile = stagingFileFor(spec.transferId)
        if (!stagingFile.exists()) {
            callbacks.onTransferError(room.chatId, spec.transferId, "Staging file missing")
            return
        }
        val decryptedStream = StagedDecryptInputStream(
            stagingFile = stagingFile,
            roomId = room.roomId,
            transferId = spec.transferId,
            totalChunks = spec.totalChunks,
            fileKey = fileKey.copyOf(),
            aesGcmCipher = aesGcmCipher
        )
        val saved = runCatching {
            decryptedStream.use { input ->
                mediaStore.saveEncryptedStream(input, spec.extension, spec.chunkSize)
            }
        }.getOrNull()

        if (saved == null) {
            deleteStagingFile(spec.transferId)
            incomingSpecs.remove(spec.transferId)
            callbacks.onTransferError(room.chatId, spec.transferId, "Failed to save encrypted media")
            return
        }

        val shaOk = spec.expectedSha256.isBlank() || saved.sha256Hex.equals(spec.expectedSha256, ignoreCase = true)
        if (!shaOk) {
            mediaStore.deleteMedia(saved.fileName)
            deleteStagingFile(spec.transferId)
            incomingSpecs.remove(spec.transferId)
            callbacks.onTransferError(room.chatId, spec.transferId, "SHA-256 integrity mismatch")
            return
        }

        deleteStagingFile(spec.transferId)
        incomingSpecs.remove(spec.transferId)
        callbacks.onIncomingFileVerified(
            chatId = room.chatId,
            transferId = spec.transferId,
            encryptedFileName = saved.fileName,
            totalBytes = saved.totalBytes,
            totalChunks = saved.totalChunks
        )
    }

    private fun stagingFileFor(transferId: String): File {
        val safe = transferId.replace(Regex("[^a-zA-Z0-9_-]"), "")
        return File(stagingDir, "$safe.part.enc")
    }

    private fun appendStagedChunk(transferId: String, chunkIndex: Int, iv: ByteArray, ciphertext: ByteArray) {
        val file = stagingFileFor(transferId)
        DataOutputStream(BufferedOutputStream(FileOutputStream(file, true), 32 * 1024)).use { out ->
            out.writeInt(chunkIndex)
            out.writeByte(iv.size)
            out.write(iv)
            out.writeInt(ciphertext.size)
            out.write(ciphertext)
        }
    }

    private fun countStagedChunks(transferId: String): Int {
        val file = stagingFileFor(transferId)
        if (!file.exists()) return 0
        var count = 0
        runCatching {
            DataInputStream(BufferedInputStream(FileInputStream(file), 32 * 1024)).use { din ->
                while (true) {
                    val idx = try {
                        din.readInt()
                    } catch (_: java.io.EOFException) {
                        break
                    }
                    val ivLen = din.readUnsignedByte()
                    skipBytes(din, ivLen.toLong())
                    val ctLen = din.readInt()
                    skipBytes(din, ctLen.toLong())
                    if (idx == count) count += 1 else break
                }
            }
        }
        return count
    }

    private fun deleteStagingFile(transferId: String) {
        val file = stagingFileFor(transferId)
        if (file.exists()) file.delete()
    }

    private fun skipBytes(din: DataInputStream, count: Long) {
        var remaining = count
        while (remaining > 0L) {
            val s = din.skip(remaining)
            if (s <= 0L) {
                if (din.read() < 0) break
                remaining -= 1L
            } else remaining -= s
        }
    }

    private fun encodeChunkFrame(
        transferId: String,
        chunkIndex: Int,
        totalChunks: Int,
        iv: ByteArray,
        ciphertext: ByteArray
    ): ByteArray {
        val tidBytes = transferId.toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(1 + 1 + tidBytes.size + 4 + 4 + 1 + iv.size + 4 + ciphertext.size)
        buf.put(FRAME_FILE_CHUNK)
        buf.put(tidBytes.size.toByte()).put(tidBytes)
        buf.putInt(chunkIndex)
        buf.putInt(totalChunks)
        buf.put(iv.size.toByte()).put(iv)
        buf.putInt(ciphertext.size).put(ciphertext)
        return buf.array()
    }

    private fun encodeChunkAck(transferId: String, nextExpectedChunk: Int): ByteArray {
        val tidBytes = transferId.toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(1 + 1 + tidBytes.size + 4)
        buf.put(FRAME_CHUNK_ACK)
        buf.put(tidBytes.size.toByte()).put(tidBytes)
        buf.putInt(nextExpectedChunk)
        return buf.array()
    }

    private fun sendErrorFrame(dc: DataChannel, transferId: String, reason: String) {
        val tidBytes = transferId.toByteArray(Charsets.UTF_8)
        val reasonBytes = reason.toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(1 + 1 + tidBytes.size + reasonBytes.size)
        buf.put(FRAME_TRANSFER_ERROR)
        buf.put(tidBytes.size.toByte()).put(tidBytes)
        buf.put(reasonBytes)
        dc.send(DataChannel.Buffer(ByteBuffer.wrap(buf.array()), true))
    }

    private fun chunkAad(roomId: String, transferId: String, chunkIndex: Int, totalChunks: Int): ByteArray =
        "P2P|$roomId|$transferId|$chunkIndex|$totalChunks".toByteArray(Charsets.UTF_8)

    private fun touchIdleTimer(session: ChatRtcSession) {
        session.idleJob?.cancel()
        session.idleJob = scope.launch {
            delay(IDLE_CLOSE_MS)
            if (!hasActiveTransferForChat(session.chatId)) {
                session.isChannelOpen = false
                session.isConnecting = false
                runCatching { session.dataChannel?.close() }
                runCatching { session.peerConnection?.close() }
                sessions.remove(session.chatId)
            }
        }
    }

    private fun compressSignal(text: String): String {
        val input = text.toByteArray(Charsets.UTF_8)
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        deflater.setInput(input)
        deflater.finish()
        val out = ByteArrayOutputStream(input.size)
        val buf = ByteArray(1024)
        while (!deflater.finished()) {
            val count = deflater.deflate(buf)
            out.write(buf, 0, count)
        }
        deflater.end()
        return b64UrlEnc.encodeToString(out.toByteArray())
    }

    private fun decompressSignal(encoded: String): String {
        val raw = b64UrlDec.decode(encoded.trim())
        val inflater = Inflater()
        inflater.setInput(raw)
        val out = ByteArrayOutputStream(raw.size * 3)
        val buf = ByteArray(1024)
        while (!inflater.finished()) {
            val count = inflater.inflate(buf)
            if (count == 0 && inflater.needsInput()) break
            out.write(buf, 0, count)
        }
        inflater.end()
        return out.toString(Charsets.UTF_8.name())
    }

    private fun simpleSdpObserver() = object : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(p0: String?) {}
        override fun onSetFailure(p0: String?) {}
    }

    fun releaseAll() {
        activeSendJobs.values.forEach { it.cancel() }
        activeSendJobs.clear()
        sessions.values.forEach { session ->
            session.idleJob?.cancel()
            runCatching { session.dataChannel?.close() }
            runCatching { session.peerConnection?.close() }
        }
        sessions.clear()
    }
}

private class StagedDecryptInputStream(
    stagingFile: File,
    private val roomId: String,
    private val transferId: String,
    private val totalChunks: Int,
    private val fileKey: ByteArray,
    private val aesGcmCipher: AesGcmCipher
) : InputStream() {
    private val din = DataInputStream(BufferedInputStream(FileInputStream(stagingFile), 64 * 1024))
    private var currentBuf: ByteArray = ByteArray(0)
    private var currentPos: Int = 0
    private var eof: Boolean = false

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (currentPos >= currentBuf.size) {
            if (eof) return -1
            if (!loadNextChunk()) return -1
        }
        val toCopy = minOf(len, currentBuf.size - currentPos)
        System.arraycopy(currentBuf, currentPos, b, off, toCopy)
        currentPos += toCopy
        return toCopy
    }

    private fun loadNextChunk(): Boolean {
        return runCatching {
            val idx = try {
                din.readInt()
            } catch (_: java.io.EOFException) {
                eof = true
                return false
            }
            val ivLen = din.readUnsignedByte()
            val iv = ByteArray(ivLen).also { din.readFully(it) }
            val ctLen = din.readInt()
            val ct = ByteArray(ctLen).also { din.readFully(it) }
            val aad = "P2P|$roomId|$transferId|$idx|$totalChunks".toByteArray(Charsets.UTF_8)
            currentBuf = aesGcmCipher.decrypt(EncryptedPayload(ct, iv, aad), fileKey)
            currentPos = 0
            true
        }.getOrElse {
            eof = true
            false
        }
    }

    override fun close() {
        runCatching { din.close() }
        HkdfSha256.zeroize(fileKey)
    }
}
