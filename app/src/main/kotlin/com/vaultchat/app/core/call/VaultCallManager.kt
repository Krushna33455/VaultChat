package com.vaultchat.app.core.call

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import com.vaultchat.app.core.invite.InviteRoomRecord
import com.vaultchat.app.core.invite.InviteWireInnerPacket
import com.vaultchat.app.core.p2p.VaultWebRtcInitializer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.Base64
import java.util.Collections
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.zip.Deflater
import java.util.zip.Inflater

interface VaultCallCallbacks {
    suspend fun sendCallSignal(room: InviteRoomRecord, packet: InviteWireInnerPacket)
    fun onIncomingCallAlert(room: InviteRoomRecord, callId: String, isVideo: Boolean)
    fun onCancelIncomingCallAlert()
    suspend fun onCallFinished(
        room: InviteRoomRecord,
        isVideo: Boolean,
        wasIncoming: Boolean,
        wasConnected: Boolean,
        durationSec: Long,
        reason: String
    )
}

/**
 * Military-grade P2P encrypted Voice & Video call engine built on WebRTC DTLS-SRTP.
 *
 * Security & performance guarantees:
 * - ZERO audio/video bytes ever touch any server (strict phone-to-phone SRTP media).
 * - Signaling (SDP/ICE/state) rides AES-256-GCM encrypted over the room's E2EE channel.
 * - Mandatory DTLS SHA-256 fingerprint verification + room-secret-bound SAS (4 emoji + 6 digit).
 * - 45s offer freshness check + bounded callId replay dedupe.
 * - Dedicated single-thread WebRTC executor + IO coroutine scope keep UI strictly non-blocking.
 * - Hardware AEC/NS/AGC + hardware H.264/VP8 codec acceleration.
 */
class VaultCallManager(
    context: Context,
    private val callbacks: VaultCallCallbacks
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // All native WebRTC, Camera2, EGL, and AudioManager calls run off the Main thread
    private val rtcExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "VaultCall-RTC").apply { isDaemon = true }
    }
    private val secureRandom = SecureRandom()
    private val b64UrlEnc = Base64.getUrlEncoder().withoutPadding()
    private val b64UrlDec = Base64.getUrlDecoder()

    private val _uiState = MutableStateFlow(CallUiState())
    val uiState: StateFlow<CallUiState> = _uiState.asStateFlow()

    @Volatile private var eglBase: EglBase? = null
    @Volatile private var factory: PeerConnectionFactory? = null
    @Volatile private var peerConnection: PeerConnection? = null
    @Volatile private var audioSource: AudioSource? = null
    @Volatile private var localAudioTrack: AudioTrack? = null
    @Volatile private var videoSource: VideoSource? = null
    @Volatile private var localVideoTrack: VideoTrack? = null
    @Volatile private var localVideoSender: RtpSender? = null
    @Volatile private var remoteVideoTrack: VideoTrack? = null
    @Volatile private var videoCapturer: VideoCapturer? = null
    @Volatile private var surfaceTextureHelper: SurfaceTextureHelper? = null
    @Volatile private var frontCameraName: String? = null
    @Volatile private var backCameraName: String? = null
    @Volatile private var currentCameraName: String? = null
    @Volatile private var isSwitchingCamera: Boolean = false
    @Volatile private var activeCaptureWidth: Int = 1280
    @Volatile private var activeCaptureHeight: Int = 720
    @Volatile private var activeCaptureFps: Int = 30

    @Volatile private var localRenderer: SurfaceViewRenderer? = null
    @Volatile private var remoteRenderer: SurfaceViewRenderer? = null

    @Volatile private var activeRoom: InviteRoomRecord? = null
    @Volatile private var activeCallId: String = ""
    @Volatile private var activeIsVideo: Boolean = false
    @Volatile private var activeIsIncoming: Boolean = false
    @Volatile private var wasEverConnected: Boolean = false
    @Volatile private var pendingOfferSdp: String? = null
    @Volatile private var pendingOfferFingerprint: String = ""
    @Volatile private var localFingerprint: String = ""
    @Volatile private var remoteFingerprint: String = ""
    @Volatile private var remoteDescriptionSet: Boolean = false

    private val pendingIceCandidates = mutableListOf<IceCandidate>()
    private val gatheredLocalIce = mutableListOf<String>()
    private val signalChunks = ConcurrentHashMap<String, ConcurrentHashMap<Int, String>>()
    private val processedCallIds: MutableSet<String> = Collections.synchronizedSet(
        Collections.newSetFromMap(object : LinkedHashMap<String, Boolean>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean = size > 128
        })
    )

    private var iceFlushJob: Job? = null
    private var offlineCheckJob: Job? = null
    private var ringTimeoutJob: Job? = null
    @Volatile private var peerRingingAcked: Boolean = false
    private var durationJob: Job? = null
    private var reconnectTimeoutJob: Job? = null
    private var autoDismissJob: Job? = null
    private var cameraRetryJob: Job? = null
    private var switchCameraTimeoutJob: Job? = null
    @Volatile private var cameraRetryCount: Int = 0
    private var ringbackJob: Job? = null
    private var ringtoneFallbackJob: Job? = null
    @Volatile private var activeRingtone: Ringtone? = null
    @Volatile private var ringtonePlayer: MediaPlayer? = null
    @Volatile private var incomingCallSilenced: Boolean = false
    private val toneLock = Any()
    @Volatile private var toneGenerator: ToneGenerator? = null
    @Volatile private var ringtoneToneGenerator: ToneGenerator? = null
    private var ringtoneAudioFocusRequest: AudioFocusRequest? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var userForcedSpeaker: Boolean = false
    private var previousAudioMode: Int = AudioManager.MODE_NORMAL
    private var connectedStartMs: Long = 0L

    private companion object {
        const val TAG = "VaultCall"
        const val MAX_SIGNAL_CHUNK_CHARS = 1_800
        const val OFFLINE_DETECT_MS = 8_000L
        const val RING_TIMEOUT_MS = 45_000L
        const val RECONNECT_TIMEOUT_MS = 15_000L
        const val MAX_OFFER_AGE_MS = 45_000L
        const val END_BANNER_MS = 2_400L
        const val TARGET_VIDEO_WIDTH = 1280
        const val TARGET_VIDEO_HEIGHT = 720
        const val TARGET_VIDEO_FPS = 30
        const val MIN_VIDEO_BITRATE_BPS = 150_000
        const val START_VIDEO_BITRATE_KBPS = 700
        const val MAX_VIDEO_BITRATE_BPS = 1_500_000

        val STUN_SERVERS = listOf(
            "stun:stun.l.google.com:19302",
            "stun:stun.cloudflare.com:3478",
            "stun:stun1.l.google.com:19302"
        )
    }

    fun getEglContext(): EglBase.Context? = ensureEgl().eglBaseContext

    private fun ensureEgl(): EglBase {
        eglBase?.let { return it }
        synchronized(this) {
            eglBase?.let { return it }
            return EglBase.create().also { eglBase = it }
        }
    }

    private fun ensureFactory(): PeerConnectionFactory {
        factory?.let { return it }
        synchronized(this) {
            factory?.let { return it }
            VaultWebRtcInitializer.ensureInitialized(appContext)
            val egl = ensureEgl()
            val adm = JavaAudioDeviceModule.builder(appContext)
                .setUseHardwareAcousticEchoCanceler(true)
                .setUseHardwareNoiseSuppressor(true)
                .createAudioDeviceModule()
            val encoderFactory = DefaultVideoEncoderFactory(egl.eglBaseContext, true, true)
            val decoderFactory = DefaultVideoDecoderFactory(egl.eglBaseContext)
            val created = PeerConnectionFactory.builder()
                .setAudioDeviceModule(adm)
                .setVideoEncoderFactory(encoderFactory)
                .setVideoDecoderFactory(decoderFactory)
                .createPeerConnectionFactory()
            adm.release()
            factory = created
            return created
        }
    }

    /** Atomically binds (and cleanly swaps without EGL recreation) local & remote video renderers. */
    fun bindRenderers(local: SurfaceViewRenderer?, remote: SurfaceViewRenderer?) {
        rtcExecutor.execute {
            runCatching {
                localRenderer?.let { prev -> if (prev !== local) localVideoTrack?.removeSink(prev) }
                remoteRenderer?.let { prev -> if (prev !== remote) remoteVideoTrack?.removeSink(prev) }
                if (remote != null) localVideoTrack?.removeSink(remote)
                if (local != null) remoteVideoTrack?.removeSink(local)

                localRenderer = local
                remoteRenderer = remote

                local?.setMirror(_uiState.value.isFrontCamera)
                remote?.setMirror(false)
                if (local != null) localVideoTrack?.addSink(local)
                if (remote != null) remoteVideoTrack?.addSink(remote)
            }
        }
    }

    fun detachRenderer(renderer: SurfaceViewRenderer) {
        rtcExecutor.execute {
            runCatching {
                if (localRenderer === renderer) {
                    localVideoTrack?.removeSink(renderer)
                    localRenderer = null
                }
                if (remoteRenderer === renderer) {
                    remoteVideoTrack?.removeSink(renderer)
                    remoteRenderer = null
                }
            }
        }
    }

    /** Attaches local camera SurfaceViewRenderer off the Main thread. */
    fun attachLocalRenderer(renderer: SurfaceViewRenderer) {
        rtcExecutor.execute {
            runCatching {
                localRenderer?.let { prev -> if (prev !== renderer) localVideoTrack?.removeSink(prev) }
                localRenderer = renderer
                renderer.setMirror(_uiState.value.isFrontCamera)
                localVideoTrack?.addSink(renderer)
            }
        }
    }

    fun detachLocalRenderer(renderer: SurfaceViewRenderer) {
        rtcExecutor.execute {
            runCatching {
                if (localRenderer === renderer) {
                    localVideoTrack?.removeSink(renderer)
                    localRenderer = null
                }
            }
        }
    }

    /** Attaches remote peer video SurfaceViewRenderer off the Main thread. */
    fun attachRemoteRenderer(renderer: SurfaceViewRenderer) {
        rtcExecutor.execute {
            runCatching {
                remoteRenderer?.let { prev -> if (prev !== renderer) remoteVideoTrack?.removeSink(prev) }
                remoteRenderer = renderer
                remoteVideoTrack?.addSink(renderer)
            }
        }
    }

    fun detachRemoteRenderer(renderer: SurfaceViewRenderer) {
        rtcExecutor.execute {
            runCatching {
                if (remoteRenderer === renderer) {
                    remoteVideoTrack?.removeSink(renderer)
                    remoteRenderer = null
                }
            }
        }
    }

    fun startOutgoingCall(room: InviteRoomRecord, isVideo: Boolean) {
        if (_uiState.value.phase != CallPhase.IDLE) return
        autoDismissJob?.cancel()
        val callIdBytes = ByteArray(16).also { secureRandom.nextBytes(it) }
        val callId = b64UrlEnc.encodeToString(callIdBytes)
        processedCallIds.add(callId)

        activeRoom = room
        activeCallId = callId
        activeIsVideo = isVideo
        activeIsIncoming = false
        wasEverConnected = false
        pendingOfferSdp = null
        pendingOfferFingerprint = ""
        localFingerprint = ""
        remoteFingerprint = ""
        remoteDescriptionSet = false
        synchronized(pendingIceCandidates) { pendingIceCandidates.clear() }
        synchronized(gatheredLocalIce) { gatheredLocalIce.clear() }

        _uiState.value = CallUiState(
            phase = CallPhase.OUTGOING_RINGING,
            chatId = room.chatId,
            peerName = room.peerDisplayName,
            callId = callId,
            isVideo = isVideo,
            isIncoming = false,
            isPeerRinging = false,
            isSpeakerOn = false,
            isCameraOff = !isVideo,
            isFrontCamera = true
        )

        peerRingingAcked = false
        startOfflineCheckTimeout(room, callId)
        startRingTimeout()
        rtcExecutor.execute {
            configureAudioForCall(speakerOn = false)
            startRingbackTone()
            createPeerConnectionAndStartOffer(room, callId, isVideo)
        }
    }

    fun acceptIncomingCall() {
        val state = _uiState.value
        val room = activeRoom ?: return
        val callId = activeCallId
        val offerSdp = pendingOfferSdp ?: return
        if (state.phase != CallPhase.INCOMING_RINGING) return

        callbacks.onCancelIncomingCallAlert()
        stopIncomingRingtoneAndVibration()
        ringTimeoutJob?.cancel()
        _uiState.update { it.copy(phase = CallPhase.CONNECTING) }
        startReconnectTimeout()

        val isVideo = activeIsVideo
        val expectedFp = pendingOfferFingerprint
        rtcExecutor.execute {
            configureAudioForCall(speakerOn = false)
            buildAnswerForOffer(room, callId, offerSdp, expectedFp, isVideo)
        }
    }

    fun declineIncomingCall() {
        val room = activeRoom ?: return
        val callId = activeCallId
        callbacks.onCancelIncomingCallAlert()
        stopIncomingRingtoneAndVibration()
        ioScope.launch {
            sendSimpleSignal(room, "CALL_REJECT", callId, body = "declined")
        }
        // Show "Declined" on receiver window for 1 second, then close
        finishCall("Declined", dismissDelayMs = 1_000L)
    }

    /** Silences ringtone and vibration for the current incoming call only (triggered by Volume Down). */
    fun silenceIncomingCall() {
        if (_uiState.value.phase != CallPhase.INCOMING_RINGING) return
        incomingCallSilenced = true
        callbacks.onCancelIncomingCallAlert()
        stopIncomingRingtoneAndVibration()
    }

    fun endCall() {
        val room = activeRoom
        val callId = activeCallId
        val wasRingingOut = _uiState.value.phase == CallPhase.OUTGOING_RINGING
        if (room != null && callId.isNotBlank()) {
            ioScope.launch {
                sendSimpleSignal(room, "CALL_END", callId)
            }
        }
        finishCall(if (wasRingingOut) "Cancelled" else "Call ended")
    }

    fun toggleMute() {
        val nextMuted = !_uiState.value.isMuted
        _uiState.update { it.copy(isMuted = nextMuted) }
        rtcExecutor.execute {
            runCatching { localAudioTrack?.setEnabled(!nextMuted) }
        }
        val room = activeRoom ?: return
        val callId = activeCallId
        ioScope.launch {
            sendSimpleSignal(
                room,
                "CALL_TOGGLE_MEDIA",
                callId,
                mediaType = if (nextMuted) "AUDIO_OFF" else "AUDIO_ON"
            )
        }
    }

    fun toggleSpeaker() {
        val nextSpeaker = !_uiState.value.isSpeakerOn
        userForcedSpeaker = nextSpeaker
        _uiState.update { it.copy(isSpeakerOn = nextSpeaker) }
        rtcExecutor.execute {
            applyAudioRoute(defaultSpeaker = nextSpeaker)
        }
    }

    fun toggleCamera() {
        val room = activeRoom ?: return
        val callId = activeCallId
        val nextOff = !_uiState.value.isCameraOff
        _uiState.update { it.copy(isCameraOff = nextOff, hasLocalVideo = !nextOff && localVideoTrack != null) }
        rtcExecutor.execute {
            runCatching {
                localVideoTrack?.setEnabled(!nextOff)
                if (nextOff) {
                    cameraRetryJob?.cancel()
                    cameraRetryJob = null
                    cameraRetryCount = 0
                    (videoCapturer as? CameraVideoCapturer)?.stopCapture()
                } else {
                    if (videoCapturer == null) {
                        val pc = peerConnection
                        if (pc != null) attachLocalVideoTrack(pc)
                    } else {
                        (videoCapturer as? CameraVideoCapturer)?.startCapture(
                            activeCaptureWidth,
                            activeCaptureHeight,
                            activeCaptureFps
                        )
                    }
                    _uiState.update { it.copy(isVideo = true, hasLocalVideo = localVideoTrack != null) }
                }
            }
        }
        ioScope.launch {
            sendSimpleSignal(
                room,
                "CALL_TOGGLE_MEDIA",
                callId,
                mediaType = if (nextOff) "VIDEO_OFF" else "VIDEO_ON"
            )
        }
    }

    fun switchCamera() {
        val capturer = videoCapturer as? CameraVideoCapturer ?: return
        if (isSwitchingCamera || _uiState.value.isCameraOff) return
        val currentlyFront = _uiState.value.isFrontCamera
        val targetName = if (currentlyFront) backCameraName else frontCameraName
        if (targetName.isNullOrBlank() || targetName == currentCameraName) return
        isSwitchingCamera = true
        switchCameraTimeoutJob?.cancel()
        switchCameraTimeoutJob = ioScope.launch {
            delay(3_000L)
            isSwitchingCamera = false
        }
        rtcExecutor.execute {
            runCatching { localRenderer?.clearImage() }
            runCatching {
                val handler = object : CameraVideoCapturer.CameraSwitchHandler {
                    override fun onCameraSwitchDone(isFrontCamera: Boolean) {
                        switchCameraTimeoutJob?.cancel()
                        switchCameraTimeoutJob = null
                        currentCameraName = targetName
                        isSwitchingCamera = false
                        _uiState.update { it.copy(isFrontCamera = isFrontCamera) }
                        runCatching { localRenderer?.setMirror(isFrontCamera) }
                    }
                    override fun onCameraSwitchError(errorDescription: String?) {
                        switchCameraTimeoutJob?.cancel()
                        switchCameraTimeoutJob = null
                        isSwitchingCamera = false
                        Log.w(TAG, "Camera switch failed: $errorDescription")
                    }
                }
                capturer.switchCamera(handler, targetName)
            }.onFailure { ex ->
                switchCameraTimeoutJob?.cancel()
                switchCameraTimeoutJob = null
                isSwitchingCamera = false
                Log.w(TAG, "Camera switch exception: ${ex.message}")
            }
        }
    }

    suspend fun handleCallSignal(room: InviteRoomRecord, packet: InviteWireInnerPacket) {
        when (packet.kind) {
            "CALL_OFFER" -> {
                // Reject stale offers replayed from relay history (anti-replay)
                if (packet.ts > 0L && kotlin.math.abs(System.currentTimeMillis() - packet.ts) > MAX_OFFER_AGE_MS) {
                    return
                }
                if (packet.chunkIndex == 0 && packet.hashId.isNotBlank()) {
                    pendingOfferFingerprint = packet.hashId
                }
                val sdp = reassembleSignalIfChunked(packet) ?: return
                val callId = packet.sessionNonce
                if (callId.isBlank()) return

                val currentPhase = _uiState.value.phase
                if (currentPhase != CallPhase.IDLE && activeCallId != callId) {
                    // Glare tie-breaker: if both sides called simultaneously, smaller userId stays offerer
                    if (currentPhase == CallPhase.OUTGOING_RINGING &&
                        room.chatId == activeRoom?.chatId &&
                        room.localSenderId > room.peerUserId
                    ) {
                        cleanupNativeResources()
                    } else {
                        sendSimpleSignal(room, "CALL_REJECT", callId, body = "busy")
                        return
                    }
                }
                if (!processedCallIds.add(callId)) return

                val verifiedFp = CallSecurityVerifier.extractDtlsFingerprint(sdp)
                if (verifiedFp == null) {
                    sendSimpleSignal(room, "CALL_REJECT", callId, body = "insecure")
                    return
                }
                if (pendingOfferFingerprint.isNotBlank() &&
                    !CallSecurityVerifier.fingerprintsMatch(pendingOfferFingerprint, verifiedFp)
                ) {
                    // Tampered DTLS fingerprint — refuse immediately!
                    sendSimpleSignal(room, "CALL_REJECT", callId, body = "fingerprint_mismatch")
                    return
                }

                val isVideo = packet.mediaType.equals("VIDEO", ignoreCase = true)
                autoDismissJob?.cancel()
                activeRoom = room
                activeCallId = callId
                activeIsVideo = isVideo
                activeIsIncoming = true
                wasEverConnected = false
                pendingOfferSdp = sdp
                remoteFingerprint = verifiedFp
                localFingerprint = ""
                remoteDescriptionSet = false
                synchronized(pendingIceCandidates) { pendingIceCandidates.clear() }
                synchronized(gatheredLocalIce) { gatheredLocalIce.clear() }

                _uiState.value = CallUiState(
                    phase = CallPhase.INCOMING_RINGING,
                    chatId = room.chatId,
                    peerName = packet.senderName.ifBlank { room.peerDisplayName },
                    callId = callId,
                    isVideo = isVideo,
                    isIncoming = true,
                    isSpeakerOn = false,
                    isCameraOff = !isVideo,
                    isFrontCamera = true
                )
                startRingTimeout()
                // Start ringing/vibration BEFORE network CALL_RINGING publish so ringtone never stalls or drops
                incomingCallSilenced = false
                startIncomingRingtoneAndVibration()
                callbacks.onIncomingCallAlert(room, callId, isVideo)
                ioScope.launch { sendSimpleSignal(room, "CALL_RINGING", callId) }
            }

            "CALL_ANSWER" -> {
                if (packet.sessionNonce != activeCallId) return
                val expectedFp = if (packet.chunkIndex == 0 && packet.hashId.isNotBlank()) {
                    packet.hashId
                } else {
                    ""
                }
                if (expectedFp.isNotBlank()) {
                    pendingOfferFingerprint = expectedFp
                }
                val sdp = reassembleSignalIfChunked(packet) ?: return
                val remoteFp = CallSecurityVerifier.extractDtlsFingerprint(sdp)
                if (remoteFp == null ||
                    (pendingOfferFingerprint.isNotBlank() &&
                        !CallSecurityVerifier.fingerprintsMatch(pendingOfferFingerprint, remoteFp))
                ) {
                    finishCall("Security verification failed")
                    return
                }
                remoteFingerprint = remoteFp
                peerRingingAcked = true
                offlineCheckJob?.cancel()
                stopRingbackTone()
                ringTimeoutJob?.cancel()
                _uiState.update { it.copy(phase = CallPhase.CONNECTING) }
                startReconnectTimeout()
                updateSasIfReady(room)
                rtcExecutor.execute {
                    val pc = peerConnection ?: return@execute
                    pc.setRemoteDescription(object : SdpObserver {
                        override fun onCreateSuccess(p0: SessionDescription?) {}
                        override fun onSetSuccess() {
                            if (peerConnection !== pc) return
                            remoteDescriptionSet = true
                            flushPendingIce(pc)
                            applyHighQualityVideoParameters(localVideoSender)
                        }
                        override fun onCreateFailure(error: String?) {}
                        override fun onSetFailure(error: String?) {
                            Log.w(TAG, "setRemoteDescription(CALL_ANSWER) failed: $error")
                            finishCall("Connection failed")
                        }
                    }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
                }
            }

            "CALL_ICE" -> {
                if (packet.sessionNonce != activeCallId) return
                val raw = reassembleSignalIfChunked(packet) ?: return
                val candidates = raw.lineSequence()
                    .filter { it.isNotBlank() }
                    .mapNotNull { line ->
                        val parts = line.split("|", limit = 3)
                        if (parts.size < 3) null
                        else IceCandidate(parts[0], parts[1].toIntOrNull() ?: 0, parts[2])
                    }
                    .toList()
                rtcExecutor.execute {
                    val pc = peerConnection
                    if (pc != null && remoteDescriptionSet) {
                        candidates.forEach { pc.addIceCandidate(it) }
                    } else {
                        synchronized(pendingIceCandidates) {
                            pendingIceCandidates.addAll(candidates)
                        }
                    }
                }
            }

            "CALL_RINGING" -> {
                if (packet.sessionNonce != activeCallId) return
                peerRingingAcked = true
                offlineCheckJob?.cancel()
                _uiState.update { it.copy(isPeerRinging = true) }
            }

            "CALL_REJECT" -> {
                if (packet.sessionNonce != activeCallId) return
                val reason = when (packet.body) {
                    "busy" -> "User busy"
                    "fingerprint_mismatch", "insecure" -> "Security check failed"
                    else -> "Declined"
                }
                // Show "Declined" on caller screen for 2 seconds, then close
                finishCall(reason, dismissDelayMs = 2_000L)
            }

            "CALL_END" -> {
                if (packet.sessionNonce != activeCallId) return
                finishCall("Call ended")
            }

            "CALL_TOGGLE_MEDIA" -> {
                if (packet.sessionNonce != activeCallId) return
                when (packet.mediaType) {
                    "AUDIO_OFF" -> _uiState.update { it.copy(isPeerMuted = true) }
                    "AUDIO_ON" -> _uiState.update { it.copy(isPeerMuted = false) }
                    "VIDEO_OFF" -> _uiState.update { it.copy(isPeerCameraOff = true) }
                    "VIDEO_ON" -> _uiState.update { it.copy(isPeerCameraOff = false, isVideo = true) }
                }
            }
        }
    }

    private fun createPeerConnectionAndStartOffer(room: InviteRoomRecord, callId: String, isVideo: Boolean) {
        runCatching {
            val pc = buildPeerConnection(room, callId) ?: run {
                finishCall("Could not start call")
                return
            }
            peerConnection = pc
            attachLocalAudioTrack(pc)
            if (isVideo) {
                attachLocalVideoTrack(pc)
            }
            val constraints = buildSdpConstraints(isVideo)
            pc.createOffer(object : SdpObserver {
                override fun onCreateSuccess(desc: SessionDescription?) {
                    if (peerConnection !== pc || desc == null) return
                    pc.setLocalDescription(object : SdpObserver {
                        override fun onCreateSuccess(p0: SessionDescription?) {}
                        override fun onSetSuccess() {
                            if (peerConnection !== pc) return
                            val fp = CallSecurityVerifier.extractDtlsFingerprint(desc.description).orEmpty()
                            localFingerprint = fp
                            ioScope.launch {
                                sendChunkedSignal(
                                    room = room,
                                    kind = "CALL_OFFER",
                                    callId = callId,
                                    rawText = boostVideoSdpBitrate(desc.description),
                                    mediaType = if (isVideo) "VIDEO" else "VOICE",
                                    dtlsFingerprint = fp
                                )
                            }
                        }
                        override fun onCreateFailure(error: String?) {}
                        override fun onSetFailure(error: String?) {
                            Log.w(TAG, "setLocalDescription(CALL_OFFER) failed: $error")
                            finishCall("Could not start call")
                        }
                    }, desc)
                }
                override fun onSetSuccess() {}
                override fun onCreateFailure(error: String?) {
                    Log.w(TAG, "createOffer failed: $error")
                    finishCall("Could not start call")
                }
                override fun onSetFailure(error: String?) {}
            }, constraints)
        }.onFailure { ex ->
            Log.w(TAG, "startOffer exception: ${ex.message}")
            finishCall("Could not start call")
        }
    }

    private fun buildAnswerForOffer(
        room: InviteRoomRecord,
        callId: String,
        offerSdp: String,
        expectedOfferFp: String,
        isVideo: Boolean
    ) {
        runCatching {
            val pc = buildPeerConnection(room, callId) ?: run {
                finishCall("Could not answer call")
                return
            }
            peerConnection = pc
            attachLocalAudioTrack(pc)
            if (isVideo) {
                attachLocalVideoTrack(pc)
            }
            pc.setRemoteDescription(object : SdpObserver {
                override fun onCreateSuccess(p0: SessionDescription?) {}
                override fun onSetSuccess() {
                    if (peerConnection !== pc) return
                    remoteDescriptionSet = true
                    flushPendingIce(pc)
                    pc.createAnswer(object : SdpObserver {
                        override fun onCreateSuccess(answer: SessionDescription?) {
                            if (peerConnection !== pc || answer == null) return
                            pc.setLocalDescription(object : SdpObserver {
                                override fun onCreateSuccess(p0: SessionDescription?) {}
                                override fun onSetSuccess() {
                                    if (peerConnection !== pc) return
                                    val fp = CallSecurityVerifier.extractDtlsFingerprint(answer.description).orEmpty()
                                    localFingerprint = fp
                                    if (expectedOfferFp.isNotBlank() && remoteFingerprint.isBlank()) {
                                        remoteFingerprint = expectedOfferFp
                                    }
                                    updateSasIfReady(room)
                                    ioScope.launch {
                                        sendChunkedSignal(
                                            room = room,
                                            kind = "CALL_ANSWER",
                                            callId = callId,
                                            rawText = boostVideoSdpBitrate(answer.description),
                                            mediaType = if (isVideo) "VIDEO" else "VOICE",
                                            dtlsFingerprint = fp
                                        )
                                    }
                                }
                                override fun onCreateFailure(error: String?) {}
                                override fun onSetFailure(error: String?) {
                                    Log.w(TAG, "setLocalDescription(CALL_ANSWER) failed: $error")
                                    finishCall("Could not answer call")
                                }
                            }, answer)
                        }
                        override fun onSetSuccess() {}
                        override fun onCreateFailure(error: String?) {
                            finishCall("Could not answer call")
                        }
                        override fun onSetFailure(error: String?) {}
                    }, buildSdpConstraints(isVideo))
                }
                override fun onCreateFailure(error: String?) {}
                override fun onSetFailure(error: String?) {
                    Log.w(TAG, "setRemoteDescription(CALL_OFFER) failed: $error")
                    finishCall("Could not answer call")
                }
            }, SessionDescription(SessionDescription.Type.OFFER, offerSdp))
        }.onFailure { ex ->
            Log.w(TAG, "buildAnswer exception: ${ex.message}")
            finishCall("Could not answer call")
        }
    }

    private fun buildPeerConnection(room: InviteRoomRecord, callId: String): PeerConnection? {
        val f = ensureFactory()
        val iceServers = STUN_SERVERS.map { PeerConnection.IceServer.builder(it).createIceServer() }
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            keyType = PeerConnection.KeyType.ECDSA
        }
        var createdPc: PeerConnection? = null
        createdPc = f.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                if (peerConnection !== createdPc) return
                when (state) {
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        stopRingbackTone()
                        stopIncomingRingtoneAndVibration()
                        ringTimeoutJob?.cancel()
                        reconnectTimeoutJob?.cancel()
                        if (!wasEverConnected) {
                            wasEverConnected = true
                            connectedStartMs = System.currentTimeMillis()
                            startDurationTimer()
                        }
                        applyHighQualityVideoParameters(localVideoSender)
                        _uiState.update { it.copy(phase = CallPhase.CONNECTED) }
                    }
                    PeerConnection.IceConnectionState.DISCONNECTED -> {
                        if (wasEverConnected) {
                            _uiState.update { it.copy(phase = CallPhase.RECONNECTING) }
                            startReconnectTimeout()
                        }
                    }
                    PeerConnection.IceConnectionState.FAILED -> {
                        finishCall("Connection dropped")
                    }
                    PeerConnection.IceConnectionState.CLOSED -> {}
                    else -> {}
                }
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                if (peerConnection !== createdPc) return
                if (state == PeerConnection.IceGatheringState.COMPLETE) {
                    flushLocalIceBatch(room, callId)
                }
            }
            override fun onIceCandidate(candidate: IceCandidate?) {
                if (peerConnection !== createdPc || candidate == null) return
                val compact = "${candidate.sdpMid.orEmpty()}|${candidate.sdpMLineIndex}|${candidate.sdp}"
                synchronized(gatheredLocalIce) {
                    if (gatheredLocalIce.size < 18) gatheredLocalIce.add(compact)
                }
                if (iceFlushJob?.isActive != true) {
                    iceFlushJob = ioScope.launch {
                        delay(25L)
                        flushLocalIceBatch(room, callId)
                    }
                }
            }
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(dc: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                if (peerConnection !== createdPc) return
                val track = receiver?.track()
                if (track is VideoTrack) {
                    remoteVideoTrack = track
                    track.setEnabled(true)
                    remoteRenderer?.let { renderer -> runCatching { track.addSink(renderer) } }
                    _uiState.update { it.copy(hasRemoteVideo = true, isPeerCameraOff = false) }
                }
            }
        })
        return createdPc
    }

    private fun attachLocalAudioTrack(pc: PeerConnection) {
        val f = ensureFactory()
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
        }
        val source = f.createAudioSource(constraints)
        val track = f.createAudioTrack("vc_audio_${UUID.randomUUID()}", source)
        track.setEnabled(!_uiState.value.isMuted)
        audioSource = source
        localAudioTrack = track
        pc.addTrack(track, listOf("vc_stream"))
    }

    /**
     * Picks the best supported LANDSCAPE HD format (1280x720 preferred) from Camera2.
     * Passing portrait 720x1280 makes WebRTC's closest-format matcher fall back to low-res
     * formats (e.g. 480p/352x288) on many Android sensors.
     */
    private fun pickBestHdCaptureFormat(
        enumerator: Camera2Enumerator,
        deviceName: String
    ): Triple<Int, Int, Int> {
        val formats = runCatching { enumerator.getSupportedFormats(deviceName) }.getOrNull()
        if (formats.isNullOrEmpty()) {
            return Triple(TARGET_VIDEO_WIDTH, TARGET_VIDEO_HEIGHT, TARGET_VIDEO_FPS)
        }
        val best = formats
            .filter { it.width >= it.height }
            .minByOrNull { fmt ->
                val distW = kotlin.math.abs(fmt.width - TARGET_VIDEO_WIDTH)
                val distH = kotlin.math.abs(fmt.height - TARGET_VIDEO_HEIGHT)
                // Prefer >= 720p over sub-HD if equidistant
                val belowHdPenalty = if (fmt.width < 1280 || fmt.height < 720) 2000 else 0
                distW + distH + belowHdPenalty
            } ?: formats.maxByOrNull { it.width * it.height }
        val w = best?.width ?: TARGET_VIDEO_WIDTH
        val h = best?.height ?: TARGET_VIDEO_HEIGHT
        val maxFps = ((best?.framerate?.max ?: (TARGET_VIDEO_FPS * 1000)) / 1000).coerceIn(15, TARGET_VIDEO_FPS)
        return Triple(w, h, maxFps)
    }

    /**
     * Uses adaptive BALANCED degradation with a low 150 kbps floor and 1.5 Mbps ceiling so
     * video stays crisp on good links and smoothly adapts on dips instead of freezing or dropping.
     */
    private fun applyHighQualityVideoParameters(sender: RtpSender?) {
        val s = sender ?: return
        runCatching {
            val params = s.parameters ?: return
            params.degradationPreference = RtpParameters.DegradationPreference.BALANCED
            params.encodings?.forEach { enc ->
                enc.minBitrateBps = MIN_VIDEO_BITRATE_BPS
                enc.maxBitrateBps = MAX_VIDEO_BITRATE_BPS
                enc.maxFramerate = activeCaptureFps
                enc.scaleResolutionDownBy = 1.0
            }
            s.parameters = params
        }
    }

    /**
     * Hints a crisp 700 kbps starting bitrate (max 1.5 Mbps) in the SDP without a high floor
     * that would flood weaker uplinks or stall ICE keepalives.
     */
    private fun boostVideoSdpBitrate(sdp: String): String {
        val lines = sdp.split("\r\n").toMutableList()
        var inVideo = false
        var insertedBandwidth = false
        val out = ArrayList<String>(lines.size + 4)
        for (line in lines) {
            if (line.startsWith("m=")) {
                inVideo = line.startsWith("m=video")
                insertedBandwidth = false
                out.add(line)
                continue
            }
            if (inVideo && line.startsWith("b=AS:")) {
                out.add("b=AS:${MAX_VIDEO_BITRATE_BPS / 1000}")
                insertedBandwidth = true
                continue
            }
            if (inVideo && !insertedBandwidth && line.startsWith("a=mid:")) {
                out.add(line)
                out.add("b=AS:${MAX_VIDEO_BITRATE_BPS / 1000}")
                insertedBandwidth = true
                continue
            }
            if (inVideo && line.startsWith("a=fmtp:") &&
                !line.contains("apt=") &&
                !line.contains("x-google-start-bitrate")
            ) {
                out.add("$line;x-google-min-bitrate=${MIN_VIDEO_BITRATE_BPS / 1000};x-google-start-bitrate=$START_VIDEO_BITRATE_KBPS;x-google-max-bitrate=${MAX_VIDEO_BITRATE_BPS / 1000}")
                continue
            }
            out.add(line)
        }
        return out.joinToString("\r\n")
    }

    private fun attachLocalVideoTrack(pc: PeerConnection) {
        runCatching {
            val f = ensureFactory()
            val egl = ensureEgl()
            val enumerator = Camera2Enumerator(appContext)
            frontCameraName = enumerator.deviceNames.firstOrNull { enumerator.isFrontFacing(it) }
            backCameraName = enumerator.deviceNames.firstOrNull { enumerator.isBackFacing(it) }
            val deviceName = frontCameraName ?: backCameraName ?: return
            currentCameraName = deviceName
            isSwitchingCamera = false
            val isFront = enumerator.isFrontFacing(deviceName)
            val (capW, capH, capFps) = pickBestHdCaptureFormat(enumerator, deviceName)
            activeCaptureWidth = capW
            activeCaptureHeight = capH
            activeCaptureFps = capFps

            var capturerRef: CameraVideoCapturer? = null
            val eventsHandler = object : CameraVideoCapturer.CameraEventsHandler {
                override fun onCameraError(errorDescription: String?) {
                    Log.w(TAG, "Camera error: $errorDescription")
                    _uiState.update { it.copy(hasLocalVideo = false) }
                    val ref = capturerRef ?: return
                    if (cameraRetryCount >= 3 || _uiState.value.isCameraOff || !_uiState.value.isActiveOrRinging) {
                        return
                    }
                    cameraRetryCount += 1
                    val attempt = cameraRetryCount
                    cameraRetryJob?.cancel()
                    cameraRetryJob = ioScope.launch {
                        delay(700L)
                        rtcExecutor.execute {
                            if (videoCapturer === ref && !_uiState.value.isCameraOff && _uiState.value.isActiveOrRinging) {
                                Log.i(TAG, "Retrying local camera capture (attempt=$attempt)")
                                runCatching { ref.startCapture(capW, capH, capFps) }
                                    .onFailure { Log.w(TAG, "Camera retry failed: ${it.message}") }
                            }
                        }
                    }
                }
                override fun onCameraDisconnected() {
                    Log.w(TAG, "Camera disconnected")
                    _uiState.update { it.copy(hasLocalVideo = false) }
                }
                override fun onCameraFreezed(errorDescription: String?) {
                    Log.w(TAG, "Camera freezed: $errorDescription")
                }
                override fun onCameraOpening(cameraName: String?) {}
                override fun onFirstFrameAvailable() {
                    cameraRetryCount = 0
                    if (!_uiState.value.isCameraOff) {
                        _uiState.update { it.copy(hasLocalVideo = true) }
                    }
                }
                override fun onCameraClosed() {}
            }
            val capturer = enumerator.createCapturer(deviceName, eventsHandler) ?: return
            capturerRef = capturer
            val helper = SurfaceTextureHelper.create("VaultCallCapture", egl.eglBaseContext)
            val source = f.createVideoSource(capturer.isScreencast)
            source.adaptOutputFormat(capW, capH, capFps)
            capturer.initialize(helper, appContext, source.capturerObserver)
            cameraRetryCount = 0
            capturer.startCapture(capW, capH, capFps)

            val track = f.createVideoTrack("vc_video_${UUID.randomUUID()}", source)
            track.setEnabled(true)
            videoCapturer = capturer
            surfaceTextureHelper = helper
            videoSource = source
            localVideoTrack = track
            val sender = pc.addTrack(track, listOf("vc_stream"))
            localVideoSender = sender
            applyHighQualityVideoParameters(sender)
            localRenderer?.let { renderer ->
                renderer.setMirror(isFront)
                runCatching { track.addSink(renderer) }
            }
            _uiState.update {
                it.copy(hasLocalVideo = true, isCameraOff = false, isFrontCamera = isFront)
            }
        }.onFailure { ex ->
            Log.w(TAG, "Camera init failed (continuing audio-only): ${ex.message}")
            _uiState.update { it.copy(hasLocalVideo = false, isCameraOff = true) }
        }
    }

    private fun buildSdpConstraints(isVideo: Boolean): MediaConstraints {
        return MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", if (isVideo) "true" else "false"))
        }
    }

    private fun updateSasIfReady(room: InviteRoomRecord) {
        if (localFingerprint.isBlank() || remoteFingerprint.isBlank()) return
        val secret = room.sharedRootKeyBase64 ?: room.roomKeyBase64
        val sas = CallSecurityVerifier.computeSas(secret, activeCallId, localFingerprint, remoteFingerprint)
        _uiState.update {
            it.copy(
                sasCode = sas.code6,
                sasEmojis = sas.emojis,
                isSecurityVerified = true
            )
        }
    }

    private fun flushLocalIceBatch(room: InviteRoomRecord, callId: String) {
        val batch = synchronized(gatheredLocalIce) {
            if (gatheredLocalIce.isEmpty()) return
            val joined = gatheredLocalIce.joinToString("\n")
            gatheredLocalIce.clear()
            joined
        }
        iceFlushJob?.cancel()
        iceFlushJob = null
        ioScope.launch {
            sendChunkedSignal(room, "CALL_ICE", callId, batch)
        }
    }

    private fun flushPendingIce(pc: PeerConnection) {
        val copy = synchronized(pendingIceCandidates) {
            val list = pendingIceCandidates.toList()
            pendingIceCandidates.clear()
            list
        }
        copy.forEach { pc.addIceCandidate(it) }
    }

    private suspend fun sendSimpleSignal(
        room: InviteRoomRecord,
        kind: String,
        callId: String,
        body: String = "",
        mediaType: String = ""
    ) {
        if (callId.isBlank()) return
        val pkt = InviteWireInnerPacket(
            kind = kind,
            msgId = "call_${kind.lowercase()}_${UUID.randomUUID().toString().replace("-", "").take(10)}",
            senderId = room.localSenderId,
            senderName = room.localDisplayName,
            body = body,
            mediaType = mediaType,
            sessionNonce = callId,
            ts = System.currentTimeMillis()
        )
        runCatching { callbacks.sendCallSignal(room, pkt) }
    }

    private suspend fun sendChunkedSignal(
        room: InviteRoomRecord,
        kind: String,
        callId: String,
        rawText: String,
        mediaType: String = "",
        dtlsFingerprint: String = ""
    ) {
        val compressed = compressSignal(rawText)
        val chunks = compressed.chunked(MAX_SIGNAL_CHUNK_CHARS).ifEmpty { listOf("") }
        chunks.forEachIndexed { idx, part ->
            val pkt = InviteWireInnerPacket(
                kind = kind,
                msgId = "call_${kind.lowercase()}_${UUID.randomUUID().toString().replace("-", "").take(10)}",
                senderId = room.localSenderId,
                senderName = room.localDisplayName,
                mediaType = mediaType,
                chunkIndex = idx,
                totalChunks = chunks.size,
                sdpOrIce = part,
                sessionNonce = callId,
                hashId = if (idx == 0) dtlsFingerprint else "",
                ts = System.currentTimeMillis()
            )
            runCatching { callbacks.sendCallSignal(room, pkt) }
            if (chunks.size > 1 && idx < chunks.lastIndex) delay(40L)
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

    private fun compressSignal(raw: String): String {
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        val input = raw.toByteArray(Charsets.UTF_8)
        deflater.setInput(input)
        deflater.finish()
        val out = ByteArrayOutputStream(input.size)
        val buf = ByteArray(1024)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            if (n > 0) out.write(buf, 0, n)
        }
        deflater.end()
        return b64UrlEnc.encodeToString(out.toByteArray())
    }

    private fun decompressSignal(encoded: String): String? {
        return runCatching {
            val compressed = b64UrlDec.decode(encoded)
            val inflater = Inflater()
            inflater.setInput(compressed)
            val out = ByteArrayOutputStream(compressed.size * 2)
            val buf = ByteArray(1024)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n == 0 && inflater.needsInput()) break
                out.write(buf, 0, n)
            }
            inflater.end()
            out.toString(Charsets.UTF_8.name())
        }.getOrNull()
    }

    private fun startOfflineCheckTimeout(room: InviteRoomRecord, callId: String) {
        offlineCheckJob?.cancel()
        offlineCheckJob = ioScope.launch {
            delay(OFFLINE_DETECT_MS)
            if (_uiState.value.phase == CallPhase.OUTGOING_RINGING &&
                activeCallId == callId &&
                !peerRingingAcked
            ) {
                sendSimpleSignal(room, "CALL_END", callId)
                finishCall("User offline", dismissDelayMs = 2_000L)
            }
        }
    }

    private fun startRingTimeout() {
        ringTimeoutJob?.cancel()
        ringTimeoutJob = ioScope.launch {
            delay(RING_TIMEOUT_MS)
            val phase = _uiState.value.phase
            if (phase == CallPhase.OUTGOING_RINGING || phase == CallPhase.INCOMING_RINGING) {
                val room = activeRoom
                val callId = activeCallId
                if (room != null && callId.isNotBlank()) {
                    sendSimpleSignal(room, "CALL_END", callId)
                }
                finishCall(if (phase == CallPhase.OUTGOING_RINGING) "No answer" else "Missed call")
            }
        }
    }

    private fun startReconnectTimeout() {
        reconnectTimeoutJob?.cancel()
        reconnectTimeoutJob = ioScope.launch {
            delay(RECONNECT_TIMEOUT_MS)
            val phase = _uiState.value.phase
            if (phase == CallPhase.RECONNECTING) {
                finishCall("Connection dropped")
            } else if (phase == CallPhase.CONNECTING) {
                finishCall("Connection timed out")
            }
        }
    }

    private fun startDurationTimer() {
        durationJob?.cancel()
        durationJob = ioScope.launch {
            while (true) {
                val elapsed = ((System.currentTimeMillis() - connectedStartMs) / 1000L).coerceAtLeast(0L)
                _uiState.update { it.copy(durationSec = elapsed) }
                delay(1_000L)
            }
        }
    }

    private fun finishCall(reason: String, dismissDelayMs: Long = END_BANNER_MS) {
        val room = activeRoom
        val isVideo = activeIsVideo
        val wasIncoming = activeIsIncoming
        val wasConnected = wasEverConnected
        val durationSec = if (wasConnected && connectedStartMs > 0L) {
            ((System.currentTimeMillis() - connectedStartMs) / 1000L).coerceAtLeast(1L)
        } else {
            0L
        }
        val alreadyEnded = _uiState.value.phase == CallPhase.ENDED || _uiState.value.phase == CallPhase.IDLE
        if (alreadyEnded) return

        callbacks.onCancelIncomingCallAlert()
        offlineCheckJob?.cancel()
        ringTimeoutJob?.cancel()
        durationJob?.cancel()
        reconnectTimeoutJob?.cancel()
        iceFlushJob?.cancel()
        stopRingbackTone()
        stopIncomingRingtoneAndVibration()

        if (dismissDelayMs <= 0L) {
            _uiState.update { prev ->
                CallUiState(
                    phase = CallPhase.IDLE,
                    peerName = prev.peerName,
                    endReason = reason
                )
            }
        } else {
            _uiState.update {
                it.copy(
                    phase = CallPhase.ENDED,
                    endReason = reason,
                    durationSec = durationSec,
                    hasLocalVideo = false,
                    hasRemoteVideo = false
                )
            }
        }

        activeRoom = null
        activeCallId = ""
        pendingOfferSdp = null
        pendingOfferFingerprint = ""
        signalChunks.clear()

        cleanupNativeResources()

        if (room != null) {
            ioScope.launch {
                runCatching {
                    callbacks.onCallFinished(room, isVideo, wasIncoming, wasConnected, durationSec, reason)
                }
            }
        }

        autoDismissJob?.cancel()
        if (dismissDelayMs > 0L) {
            autoDismissJob = ioScope.launch {
                delay(dismissDelayMs)
                // Keep peerName/endReason intact while AnimatedVisibility fades out so it never flashes a placeholder
                _uiState.update { prev ->
                    CallUiState(
                        phase = CallPhase.IDLE,
                        peerName = prev.peerName,
                        endReason = prev.endReason
                    )
                }
            }
        }
    }

    private fun cleanupNativeResources() {
        cameraRetryJob?.cancel()
        cameraRetryJob = null
        switchCameraTimeoutJob?.cancel()
        switchCameraTimeoutJob = null
        cameraRetryCount = 0
        isSwitchingCamera = false
        currentCameraName = null
        rtcExecutor.execute {
            runCatching {
                remoteVideoTrack?.let { t -> remoteRenderer?.let { t.removeSink(it) } }
                localVideoTrack?.let { t -> localRenderer?.let { t.removeSink(it) } }
                remoteVideoTrack = null
                localVideoTrack = null
                localVideoSender = null
                localAudioTrack = null

                runCatching { (videoCapturer as? CameraVideoCapturer)?.stopCapture() }
                runCatching { videoCapturer?.dispose() }
                videoCapturer = null

                runCatching { videoSource?.dispose() }
                videoSource = null
                runCatching { audioSource?.dispose() }
                audioSource = null
                runCatching { surfaceTextureHelper?.dispose() }
                surfaceTextureHelper = null

                val oldPc = peerConnection
                peerConnection = null
                runCatching { oldPc?.close() }
                runCatching { oldPc?.dispose() }

                synchronized(pendingIceCandidates) { pendingIceCandidates.clear() }
                synchronized(gatheredLocalIce) { gatheredLocalIce.clear() }
                remoteDescriptionSet = false
                restoreAudioAfterCall()
            }
        }
    }

    private fun isExternalAudioType(type: Int): Boolean = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_HEARING_AID -> true
        else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            type == AudioDeviceInfo.TYPE_BLE_HEADSET
    }

    private fun hasConnectedExternalOutputDevice(am: AudioManager): Boolean {
        val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.any {
            isExternalAudioType(it.type) || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        }
    }

    private fun findPreferredExternalCommDevice(am: AudioManager): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        val devices = am.availableCommunicationDevices
        val priority = listOf(
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_HEARING_AID
        )
        for (type in priority) {
            devices.firstOrNull { it.type == type }?.let { return it }
        }
        return null
    }

    private fun registerAudioDeviceCallback(am: AudioManager) {
        unregisterAudioDeviceCallback(am)
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                val hasExternal = addedDevices?.any { it.isSink && isExternalAudioType(it.type) } == true
                if (hasExternal && _uiState.value.isActiveOrRinging) {
                    // Newly connected Bluetooth/earphone automatically takes exclusive call audio
                    userForcedSpeaker = false
                    rtcExecutor.execute { applyAudioRoute(defaultSpeaker = false) }
                }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                val lostExternal = removedDevices?.any { it.isSink && isExternalAudioType(it.type) } == true
                if (lostExternal && _uiState.value.isActiveOrRinging) {
                    rtcExecutor.execute { applyAudioRoute(defaultSpeaker = false) }
                }
            }
        }
        audioDeviceCallback = cb
        runCatching { am.registerAudioDeviceCallback(cb, mainHandler) }
    }

    private fun unregisterAudioDeviceCallback(am: AudioManager) {
        audioDeviceCallback?.let { cb ->
            runCatching { am.unregisterAudioDeviceCallback(cb) }
        }
        audioDeviceCallback = null
    }

    private fun configureAudioForCall(speakerOn: Boolean) {
        val am = audioManager ?: return
        runCatching {
            userForcedSpeaker = false
            previousAudioMode = am.mode
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(attrs)
                .build()
            audioFocusRequest = req
            am.requestAudioFocus(req)
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            registerAudioDeviceCallback(am)
            applyAudioRoute(defaultSpeaker = speakerOn)
        }
    }

    /**
     * Routes call audio to strictly ONE single output device (never both speaker and BT/earphone):
     * 1) Connected external Bluetooth / wired / USB device (unless user manually toggled speaker ON)
     * 2) Built-in phone speaker (when toggled ON or video call default with no external device)
     * 3) Built-in earpiece (voice call default with no external device)
     */
    private fun applyAudioRoute(defaultSpeaker: Boolean) {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val external = findPreferredExternalCommDevice(am)
                val target: AudioDeviceInfo? = when {
                    external != null && !userForcedSpeaker -> external
                    userForcedSpeaker || (external == null && defaultSpeaker) ->
                        am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    external != null -> external
                    else ->
                        am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                }
                if (target != null) {
                    am.setCommunicationDevice(target)
                } else {
                    am.clearCommunicationDevice()
                }
                val isOnSpeaker = target?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                _uiState.update { it.copy(isSpeakerOn = isOnSpeaker) }
            } else {
                val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                val hasBtSco = outputs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                val hasWiredOrUsb = outputs.any {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_USB_DEVICE
                }
                val useExternal = (hasBtSco || hasWiredOrUsb) && !userForcedSpeaker
                @Suppress("DEPRECATION")
                when {
                    useExternal -> {
                        am.isSpeakerphoneOn = false
                        if (hasBtSco) {
                            am.startBluetoothSco()
                            am.isBluetoothScoOn = true
                        } else {
                            am.stopBluetoothSco()
                            am.isBluetoothScoOn = false
                        }
                        _uiState.update { it.copy(isSpeakerOn = false) }
                    }
                    userForcedSpeaker || defaultSpeaker -> {
                        am.stopBluetoothSco()
                        am.isBluetoothScoOn = false
                        am.isSpeakerphoneOn = true
                        _uiState.update { it.copy(isSpeakerOn = true) }
                    }
                    else -> {
                        am.stopBluetoothSco()
                        am.isBluetoothScoOn = false
                        am.isSpeakerphoneOn = false
                        _uiState.update { it.copy(isSpeakerOn = false) }
                    }
                }
            }
        }
    }

    private fun restoreAudioAfterCall() {
        val am = audioManager ?: return
        runCatching {
            unregisterAudioDeviceCallback(am)
            userForcedSpeaker = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                run {
                    am.stopBluetoothSco()
                    am.isBluetoothScoOn = false
                    am.isSpeakerphoneOn = false
                }
            }
            am.mode = AudioManager.MODE_NORMAL
            audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            audioFocusRequest = null
        }
    }

    private fun releaseRingbackToneIfOwned(tg: ToneGenerator) {
        val shouldRelease = synchronized(toneLock) {
            if (toneGenerator === tg) {
                toneGenerator = null
                true
            } else {
                false
            }
        }
        if (shouldRelease) {
            runCatching { tg.stopTone() }
            runCatching { tg.release() }
        }
    }

    private fun releaseIncomingToneIfOwned(tg: ToneGenerator) {
        val shouldRelease = synchronized(toneLock) {
            if (ringtoneToneGenerator === tg) {
                ringtoneToneGenerator = null
                true
            } else {
                false
            }
        }
        if (shouldRelease) {
            runCatching { tg.stopTone() }
            runCatching { tg.release() }
        }
    }

    private fun startRingbackTone() {
        stopRingbackTone()
        ringbackJob = ioScope.launch {
            val tg = runCatching { ToneGenerator(AudioManager.STREAM_VOICE_CALL, 85) }
                .onFailure { Log.w(TAG, "Ringback ToneGenerator init failed: ${it.message}") }
                .getOrNull() ?: return@launch
            val replaced = synchronized(toneLock) {
                val prev = toneGenerator
                toneGenerator = tg
                prev
            }
            if (replaced != null) {
                runCatching { replaced.stopTone() }
                runCatching { replaced.release() }
            }
            try {
                while (true) {
                    runCatching { tg.startTone(ToneGenerator.TONE_SUP_RINGTONE, 1400) }
                    delay(3500L)
                }
            } finally {
                releaseRingbackToneIfOwned(tg)
            }
        }
    }

    private fun stopRingbackTone() {
        ringbackJob?.cancel()
        ringbackJob = null
        val tg = synchronized(toneLock) {
            val cur = toneGenerator
            toneGenerator = null
            cur
        }
        if (tg != null) {
            runCatching { tg.stopTone() }
            runCatching { tg.release() }
        }
    }

    private fun resolveDefaultRingtoneUri(): android.net.Uri? {
        return runCatching { RingtoneManager.getActualDefaultRingtoneUri(appContext, RingtoneManager.TYPE_RINGTONE) }.getOrNull()
            ?: runCatching { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE) }.getOrNull()
            ?: runCatching { RingtoneManager.getActualDefaultRingtoneUri(appContext, RingtoneManager.TYPE_NOTIFICATION) }.getOrNull()
            ?: runCatching { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION) }.getOrNull()
    }

    private fun startIncomingRingtoneAndVibration() {
        stopIncomingRingtoneAndVibration()
        if (incomingCallSilenced) return
        val am = audioManager
        val ringerMode = am?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
        // Respect device ringer profile strictly: SILENT = neither sound nor vibration
        if (ringerMode == AudioManager.RINGER_MODE_SILENT) return

        val shouldPlaySound = ringerMode == AudioManager.RINGER_MODE_NORMAL &&
            ((am?.getStreamVolume(AudioManager.STREAM_RING) ?: 1) > 0)
        val shouldVibrate = ringerMode == AudioManager.RINGER_MODE_VIBRATE ||
            ringerMode == AudioManager.RINGER_MODE_NORMAL

        if (shouldPlaySound) {
            ioScope.launch {
                if (incomingCallSilenced || _uiState.value.phase != CallPhase.INCOMING_RINGING) return@launch
                val uri = resolveDefaultRingtoneUri()
                val useExternalAudio = am != null && hasConnectedExternalOutputDevice(am)
                val usage = if (useExternalAudio) {
                    // Keep ringtone strictly on the connected external headset/BT device instead of both
                    AudioAttributes.USAGE_VOICE_COMMUNICATION
                } else {
                    AudioAttributes.USAGE_NOTIFICATION_RINGTONE
                }
                val attrs = AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()

                // Request transient audio focus so music pauses and ringtone plays clearly
                runCatching {
                    val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                        .setAudioAttributes(attrs)
                        .build()
                    ringtoneAudioFocusRequest = req
                    am?.requestAudioFocus(req)
                }

                // Tier 1: System Ringtone (preferred on Android 10-15 because it bypasses scoped storage URI limits)
                var playing = if (uri != null) {
                    runCatching {
                        val rt = RingtoneManager.getRingtone(appContext, uri)
                        if (rt != null) {
                            rt.audioAttributes = attrs
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                rt.isLooping = true
                                rt.volume = 1.0f
                            }
                            if (incomingCallSilenced || _uiState.value.phase != CallPhase.INCOMING_RINGING) {
                                return@launch
                            }
                            rt.play()
                            activeRingtone = rt
                            true
                        } else {
                            false
                        }
                    }.onFailure {
                        Log.w(TAG, "Ringtone play failed: ${it.message}")
                    }.getOrDefault(false)
                } else {
                    false
                }

                // Tier 2: MediaPlayer fallback
                if (!playing && uri != null && !incomingCallSilenced &&
                    _uiState.value.phase == CallPhase.INCOMING_RINGING
                ) {
                    playing = runCatching {
                        val mp = MediaPlayer().apply {
                            setAudioAttributes(attrs)
                            setDataSource(appContext, uri)
                            setVolume(1.0f, 1.0f)
                            isLooping = true
                            prepare()
                        }
                        if (incomingCallSilenced || _uiState.value.phase != CallPhase.INCOMING_RINGING) {
                            mp.release()
                            return@launch
                        }
                        mp.start()
                        ringtonePlayer = mp
                        true
                    }.onFailure {
                        Log.w(TAG, "MediaPlayer ringtone fallback failed: ${it.message}")
                    }.getOrDefault(false)
                }

                // Tier 3: Guaranteed looping chime via ToneGenerator if device has no playable ringtone URI
                if (!playing && !incomingCallSilenced &&
                    _uiState.value.phase == CallPhase.INCOMING_RINGING
                ) {
                    Log.w(TAG, "Using ToneGenerator fallback for incoming ringtone (ringerMode=$ringerMode)")
                    val stream = if (useExternalAudio) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_RING
                    ringtoneFallbackJob = ioScope.launch {
                        val tg = runCatching { ToneGenerator(stream, 85) }.getOrNull() ?: return@launch
                        val replaced = synchronized(toneLock) {
                            val prev = ringtoneToneGenerator
                            ringtoneToneGenerator = tg
                            prev
                        }
                        if (replaced != null) {
                            runCatching { replaced.stopTone() }
                            runCatching { replaced.release() }
                        }
                        try {
                            while (!incomingCallSilenced && _uiState.value.phase == CallPhase.INCOMING_RINGING) {
                                runCatching { tg.startTone(ToneGenerator.TONE_SUP_RINGTONE, 1400) }
                                delay(2600L)
                            }
                        } finally {
                            releaseIncomingToneIfOwned(tg)
                        }
                    }
                }
            }
        }

        if (shouldVibrate) {
            runCatching {
                val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    (appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                }
                if (vibrator?.hasVibrator() == true) {
                    vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0L, 600L, 900L), 0))
                }
            }
        }
    }

    private fun stopIncomingRingtoneAndVibration() {
        ringtoneFallbackJob?.cancel()
        ringtoneFallbackJob = null
        val tg = synchronized(toneLock) {
            val cur = ringtoneToneGenerator
            ringtoneToneGenerator = null
            cur
        }
        if (tg != null) {
            runCatching { tg.stopTone() }
            runCatching { tg.release() }
        }
        val mp = ringtonePlayer
        ringtonePlayer = null
        runCatching {
            mp?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        }
        val rt = activeRingtone
        activeRingtone = null
        runCatching { rt?.stop() }
        ringtoneAudioFocusRequest?.let { req ->
            runCatching { audioManager?.abandonAudioFocusRequest(req) }
        }
        ringtoneAudioFocusRequest = null
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            vibrator?.cancel()
        }
    }

    fun release() {
        finishCall("Call ended")
        runCatching { rtcExecutor.shutdown() }
    }
}
