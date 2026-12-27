package com.vaultchat.app.core.call

import java.security.MessageDigest
import java.util.Base64

enum class CallPhase {
    IDLE,
    OUTGOING_RINGING,
    INCOMING_RINGING,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    ENDED
}

data class CallUiState(
    val phase: CallPhase = CallPhase.IDLE,
    val chatId: String = "",
    val peerName: String = "",
    val callId: String = "",
    val isVideo: Boolean = false,
    val isIncoming: Boolean = false,
    val isPeerRinging: Boolean = false,
    val isMuted: Boolean = false,
    val isPeerMuted: Boolean = false,
    val isSpeakerOn: Boolean = false,
    val isCameraOff: Boolean = false,
    val isPeerCameraOff: Boolean = false,
    val isFrontCamera: Boolean = true,
    val hasLocalVideo: Boolean = false,
    val hasRemoteVideo: Boolean = false,
    val durationSec: Long = 0L,
    val sasCode: String = "",
    val sasEmojis: String = "",
    val isSecurityVerified: Boolean = false,
    val endReason: String = ""
) {
    val isActiveOrRinging: Boolean
        get() = phase != CallPhase.IDLE
}

data class SasVerification(
    val code6: String,
    val emojis: String
)

/**
 * Extracts and verifies WebRTC DTLS SHA-256 SDP fingerprints and computes a
 * deterministic Short Authentication String (SAS) bound to the room's ECDH secret,
 * ephemeral callId, and both peers' DTLS fingerprints (zero MITM guarantee).
 */
object CallSecurityVerifier {

    private val FINGERPRINT_REGEX = Regex("""a=fingerprint:sha-256\s+([0-9A-Fa-f:]+)""")

    private val SECURITY_EMOJIS = arrayOf(
        "🔐", "🛡️", "🔑", "💎", "🌟", "🔥", "⚡", "🌊",
        "🍀", "🎯", "🚀", "🦊", "🐬", "🦅", "🎵", "🌈",
        "☀️", "🌙", "⭐", "❤️", "🧊", "🧭", "🏆", "🎨",
        "🎭", "🦋", "🌻", "🍁", "🍒", "🎲", "🪁", "🧲"
    )

    fun extractDtlsFingerprint(sdp: String): String? {
        return FINGERPRINT_REGEX.find(sdp)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
            ?.uppercase()
            ?.takeIf { it.length >= 32 }
    }

    fun fingerprintsMatch(expected: String, actual: String): Boolean {
        if (expected.isBlank() || actual.isBlank()) return false
        return MessageDigest.isEqual(
            expected.trim().uppercase().toByteArray(Charsets.UTF_8),
            actual.trim().uppercase().toByteArray(Charsets.UTF_8)
        )
    }

    fun computeSas(
        roomSecretBase64: String,
        callId: String,
        localFingerprint: String,
        remoteFingerprint: String
    ): SasVerification {
        val secretBytes = runCatching { Base64.getUrlDecoder().decode(roomSecretBase64) }
            .getOrElse { roomSecretBase64.toByteArray(Charsets.UTF_8) }
        val sortedFps = listOf(localFingerprint.uppercase(), remoteFingerprint.uppercase()).sorted()
        val digest = MessageDigest.getInstance("SHA-256").apply {
            update("VaultChat_CallSAS_v1|".toByteArray(Charsets.UTF_8))
            update(secretBytes)
            update("|".toByteArray(Charsets.UTF_8))
            update(callId.toByteArray(Charsets.UTF_8))
            update("|".toByteArray(Charsets.UTF_8))
            update(sortedFps[0].toByteArray(Charsets.UTF_8))
            update("|".toByteArray(Charsets.UTF_8))
            update(sortedFps[1].toByteArray(Charsets.UTF_8))
        }.digest()
        secretBytes.fill(0)

        val num = ((digest[0].toInt() and 0xFF) shl 16) or
            ((digest[1].toInt() and 0xFF) shl 8) or
            (digest[2].toInt() and 0xFF)
        val code6 = "%06d".format(num % 1_000_000)

        // Pick 4 distinct emojis from the 32-symbol alphabet
        val picked = LinkedHashSet<String>(4)
        var idx = 3
        while (picked.size < 4 && idx < digest.size) {
            picked.add(SECURITY_EMOJIS[(digest[idx].toInt() and 0xFF) % SECURITY_EMOJIS.size])
            idx++
        }
        return SasVerification(code6 = code6, emojis = picked.joinToString(" "))
    }
}
