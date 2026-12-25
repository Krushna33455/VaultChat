package com.vaultchat.app.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Persists Double Ratchet state sealed under the hardware-backed AndroidKeyStore master key.
 * Old chain keys and ephemeral message keys are deleted/zeroized as soon as they ratchet forward.
 */
@Entity(tableName = "ratchet_sessions")
data class RatchetSessionEntity(
    @PrimaryKey val chatId: String,
    val peerUserId: String,
    val sealedStateCiphertext: ByteArray,
    val sealedStateIv: ByteArray,
    val dhRatchetStep: Int,
    val sendMessageNumber: Int,
    val receiveMessageNumber: Int,
    val updatedAt: Long
)

@Entity(tableName = "skipped_message_keys", primaryKeys = ["chatId", "ephemeralPubBase64", "messageNumber"])
data class SkippedKeyEntity(
    val chatId: String,
    val ephemeralPubBase64: String,
    val messageNumber: Int,
    val sealedKeyCiphertext: ByteArray,
    val sealedKeyIv: ByteArray,
    val createdAt: Long
)

@Entity(tableName = "local_identity")
data class LocalIdentityEntity(
    @PrimaryKey val userId: String,
    val sealedIdentityCiphertext: ByteArray,
    val sealedIdentityIv: ByteArray,
    val createdAt: Long
)
