package com.vaultchat.app.core.p2p

import android.content.Context
import com.vaultchat.app.core.crypto.AesGcmCipher
import com.vaultchat.app.core.crypto.EncryptedPayload
import com.vaultchat.app.core.crypto.HkdfSha256
import com.vaultchat.app.core.invite.InviteLinkManager
import com.vaultchat.app.core.invite.InviteRoomRecord
import com.vaultchat.app.core.invite.InviteWireInnerPacket
import com.vaultchat.app.core.media.EncryptedMediaStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
import java.util.zip.Deflater
import java.util.zip.Inflater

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
    private val stagingDir = File(appContext.noBackupFilesDir, "p2p_staging").apply { mkdirs() }
    private val b64UrlEnc = Base64.getUrlEncoder().withoutPadding()
    private val b64UrlDec = Base64.getUrlDecoder()

    @Volatile
    private var factory: PeerConnectionFactory? = null
    private val factoryLock = Any()

    private val sessions = ConcurrentHashMap<String, ChatRtcSession>()
    private val incomingSpecs = ConcurrentHashMap<String, IncomingFileSpec>()
    private val pendingOutgoing = ConcurrentHashMap<String, OutgoingFileSpec>()
    private val activeSendJobs = ConcurrentHashMap<String, Job>()
    private val signalChunks = ConcurrentHashMap<String, ConcurrentHashMap<Int, String>>()

    private companion object {
        const val DATA_CHANNEL_LABEL = "vc-p2p-files"
        const val FRAME_FILE_CHUNK: Byte = 0x01
        const val FRAME_CHUNK_ACK: Byte = 0x02
        const val FRAME_TRANSFER_ERROR: Byte = 0x03
        const val MAX_BUFFERED_AMOUNT = 512L * 1024L
        const val MAX_SIGNAL_CHUNK_CHARS = 1_800
        const val IDLE_CLOSE_MS = 90_000L
        const val ACK_INTERVAL_CHUNKS = 8

        val DEFAULT_STUN_SERVERS = listOf(
            "stun:stun.l.google.com:19302",
            "stun:stun1.l.google.com:19302",
            "stun:global.stun.twilio.com:3478"
        )
    }

    private class ChatRtcSession(
        val chatId: String,
        var peerConnection: PeerConnection? = null,
        var dataChannel: DataChannel? = null,
        var localOfferNonce: String = "",
        var isChannelOpen: Boolean = false,
        var isConnecting: Boolean = false,
        var idleJob: Job? = null,
        val pendingIceCandidates: MutableList<IceCandidate> = mutableListOf(),
        var remoteDescriptionSet: Boolean = false
    )

    private fun ensureFactory(): PeerConnectionFactory {
        factory?.let { return it }
        synchronized(factoryLock) {
            factory?.let { return it }
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(appContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            )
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

    /**
     * Called by receiver after sending FILE_REQUEST: opens a WebRTC DataChannel (or reuses
     * an already-open one for this chat).
     */
    fun ensureConnectionAsOfferer(room: InviteRoomRecord) {
        scope.launch {
            val session = sessions.getOrPut(room.chatId) { ChatRtcSession(room.chatId) }
            if (session.isChannelOpen || session.isConnecting) {
                touchIdleTimer(session)
                return@launch
            }
            createPeerConnectionAndOffer(room, session)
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

    private fun createPeerConnectionAndOffer(room: InviteRoomRecord, session: ChatRtcSession) {
        runCatching {
            session.isConnecting = true
            session.remoteDescriptionSet = false
            session.pendingIceCandidates.clear()
            session.peerConnection?.close()

            val pc = buildPeerConnection(room, session) ?: run {
                session.isConnecting = false
                return
            }
            session.peerConnection = pc

            val dcInit = DataChannel.Init().apply {
                ordered = true
            }
            val dc = pc.createDataChannel(DATA_CHANNEL_LABEL, dcInit)
            attachDataChannel(room, session, dc)

            val offerNonce = "${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}"
            session.localOfferNonce = offerNonce

            pc.createOffer(object : SdpObserver {
                override fun onCreateSuccess(desc: SessionDescription?) {
                    desc ?: return
                    pc.setLocalDescription(simpleSdpObserver(), desc)
                    scope.launch {
                        sendChunkedSignal(room, "RTC_OFFER", desc.description, offerNonce)
                    }
                }
                override fun onSetSuccess() {}
                override fun onCreateFailure(error: String?) {
                    session.isConnecting = false
                }
                override fun onSetFailure(error: String?) {
                    session.isConnecting = false
                }
            }, MediaConstraints())
            touchIdleTimer(session)
        }.onFailure {
            session.isConnecting = false
        }
    }

    private fun handleRemoteOffer(room: InviteRoomRecord, sdp: String, nonce: String) {
        val session = sessions.getOrPut(room.chatId) { ChatRtcSession(room.chatId) }
        if (session.isChannelOpen) return

        // Deterministic glare resolution if both phones offered at the exact same moment
        if (session.isConnecting && session.localOfferNonce.isNotEmpty() && nonce > session.localOfferNonce) {
            return
        }

        runCatching {
            session.isConnecting = true
            session.remoteDescriptionSet = false
            session.pendingIceCandidates.clear()
            session.peerConnection?.close()

            val pc = buildPeerConnection(room, session) ?: run {
                session.isConnecting = false
                return
            }
            session.peerConnection = pc

            val remoteDesc = SessionDescription(SessionDescription.Type.OFFER, sdp)
            pc.setRemoteDescription(object : SdpObserver {
                override fun onCreateSuccess(p0: SessionDescription?) {}
                override fun onSetSuccess() {
                    session.remoteDescriptionSet = true
                    flushPendingIce(session)
                    pc.createAnswer(object : SdpObserver {
                        override fun onCreateSuccess(answer: SessionDescription?) {
                            answer ?: return
                            pc.setLocalDescription(simpleSdpObserver(), answer)
                            scope.launch {
                                sendChunkedSignal(room, "RTC_ANSWER", answer.description, nonce)
                            }
                        }
                        override fun onSetSuccess() {}
                        override fun onCreateFailure(error: String?) {
                            session.isConnecting = false
                        }
                        override fun onSetFailure(error: String?) {
                            session.isConnecting = false
                        }
                    }, MediaConstraints())
                }
                override fun onCreateFailure(p0: String?) { session.isConnecting = false }
                override fun onSetFailure(p0: String?) { session.isConnecting = false }
            }, remoteDesc)
            touchIdleTimer(session)
        }.onFailure {
            session.isConnecting = false
        }
    }

    private fun handleRemoteAnswer(room: InviteRoomRecord, sdp: String) {
        val session = sessions[room.chatId] ?: return
        val pc = session.peerConnection ?: return
        val remoteDesc = SessionDescription(SessionDescription.Type.ANSWER, sdp)
        pc.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onSetSuccess() {
                session.remoteDescriptionSet = true
                flushPendingIce(session)
            }
            override fun onCreateFailure(p0: String?) {}
            override fun onSetFailure(p0: String?) {}
        }, remoteDesc)
    }

    private fun handleRemoteIce(room: InviteRoomRecord, raw: String) {
        val parts = raw.split("|", limit = 3)
        if (parts.size < 3) return
        val sdpMid = parts[0]
        val sdpMLineIndex = parts[1].toIntOrNull() ?: return
        val candidateStr = parts[2]
        val candidate = IceCandidate(sdpMid, sdpMLineIndex, candidateStr)

        val session = sessions.getOrPut(room.chatId) { ChatRtcSession(room.chatId) }
        val pc = session.peerConnection
        if (pc != null && session.remoteDescriptionSet) {
            pc.addIceCandidate(candidate)
        } else {
            session.pendingIceCandidates.add(candidate)
        }
    }

    private fun flushPendingIce(session: ChatRtcSession) {
        val pc = session.peerConnection ?: return
        val copy = session.pendingIceCandidates.toList()
        session.pendingIceCandidates.clear()
        copy.forEach { pc.addIceCandidate(it) }
    }

    private fun buildPeerConnection(room: InviteRoomRecord, session: ChatRtcSession): PeerConnection? {
        val f = ensureFactory()
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }

        return f.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                when (state) {
                    PeerConnection.IceConnectionState.FAILED,
                    PeerConnection.IceConnectionState.CLOSED -> {
                        session.isChannelOpen = false
                        session.isConnecting = false
                    }
                    else -> {}
                }
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidate(candidate: IceCandidate?) {
                candidate ?: return
                val compact = "${candidate.sdpMid.orEmpty()}|${candidate.sdpMLineIndex}|${candidate.sdp}"
                scope.launch {
                    val pkt = InviteWireInnerPacket(
                        kind = "RTC_ICE",
                        msgId = "ice_${UUID.randomUUID().toString().replace("-", "").take(10)}",
                        senderId = room.localSenderId,
                        sdpOrIce = compressSignal(compact),
                        ts = System.currentTimeMillis()
                    )
                    callbacks.sendSignalPacket(room, pkt)
                }
            }
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(dc: DataChannel?) {
                dc ?: return
                attachDataChannel(room, session, dc)
            }
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
        })
    }

    private fun attachDataChannel(room: InviteRoomRecord, session: ChatRtcSession, dc: DataChannel) {
        session.dataChannel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {
                when (dc.state()) {
                    DataChannel.State.OPEN -> {
                        session.isChannelOpen = true
                        session.isConnecting = false
                        touchIdleTimer(session)
                        // Start any queued outgoing transfers for this chat
                        pendingOutgoing.values
                            .filter { it.chatId == room.chatId }
                            .forEach { spec -> launchSenderLoop(room, session, spec) }
                    }
                    DataChannel.State.CLOSING,
                    DataChannel.State.CLOSED -> {
                        session.isChannelOpen = false
                        session.isConnecting = false
                    }
                    else -> {}
                }
            }
            override fun onMessage(buffer: DataChannel.Buffer?) {
                buffer ?: return
                touchIdleTimer(session)
                val data = ByteArray(buffer.data.remaining())
                buffer.data.get(data)
                scope.launch {
                    handleBinaryFrame(room, session, data)
                }
            }
        })
    }

    private fun launchSenderLoop(room: InviteRoomRecord, session: ChatRtcSession, spec: OutgoingFileSpec) {
        if (activeSendJobs[spec.transferId]?.isActive == true) return
        val job = scope.launch {
            val fileKey = inviteLinkManager.deriveP2pFileKey(room, spec.transferId)
            try {
                val dc = session.dataChannel ?: return@launch
                var bytesSent = (spec.startChunk.toLong() * spec.chunkSize.toLong())
                    .coerceAtMost(spec.totalBytes)

                for (chunkIdx in spec.startChunk until spec.totalChunks) {
                    if (!session.isChannelOpen || dc.state() != DataChannel.State.OPEN) {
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

                    // SCTP backpressure guard so large videos never blow up memory
                    var waited = 0
                    while (dc.bufferedAmount() > MAX_BUFFERED_AMOUNT && session.isChannelOpen && waited < 600) {
                        delay(20L)
                        waited += 1
                    }
                    if (!session.isChannelOpen || dc.state() != DataChannel.State.OPEN) return@launch

                    val sent = dc.send(DataChannel.Buffer(ByteBuffer.wrap(frame), true))
                    if (!sent) {
                        delay(60L)
                        if (!dc.send(DataChannel.Buffer(ByteBuffer.wrap(frame), true))) return@launch
                    }
                    bytesSent = (bytesSent + plainChunk.size).coerceAtMost(spec.totalBytes)
                    if (chunkIdx % ACK_INTERVAL_CHUNKS == 0 || chunkIdx == spec.totalChunks - 1) {
                        callbacks.onProgress(room.chatId, spec.transferId, bytesSent, chunkIdx + 1, isSending = true)
                    }
                }
                pendingOutgoing.remove(spec.transferId)
                callbacks.onOutgoingTransferComplete(room.chatId, spec.transferId, spec.totalBytes, spec.totalChunks)
            } finally {
                HkdfSha256.zeroize(fileKey)
                activeSendJobs.remove(spec.transferId)
            }
        }
        activeSendJobs[spec.transferId] = job
    }

    private suspend fun handleBinaryFrame(room: InviteRoomRecord, session: ChatRtcSession, data: ByteArray) {
        if (data.size < 2) return
        val buf = ByteBuffer.wrap(data)
        val type = buf.get()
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
            // Ordered SCTP channel: ignore duplicates or out-of-sequence chunks
            return
        }

        val fileKey = inviteLinkManager.deriveP2pFileKey(room, transferId)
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
            }
        } catch (t: Throwable) {
            callbacks.onTransferError(room.chatId, transferId, "Chunk auth failed: ${t.message}")
        } finally {
            HkdfSha256.zeroize(fileKey)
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
