package com.vaultchat.app.core.crypto

import java.security.MessageDigest

/**
 * Generates a deterministic 60-digit safety verification number (12 groups of 5 digits)
 * from both parties' EC P-256 and RSA-3072 identity public keys.
 */
object SafetyNumberGenerator {
    fun generate(
        localUserId: String,
        localEcPublicKey: ByteArray,
        localRsaPublicKey: ByteArray,
        peerUserId: String,
        peerEcPublicKey: ByteArray,
        peerRsaPublicKey: ByteArray
    ): String {
        val leftHash = identityDigest(localUserId, localEcPublicKey, localRsaPublicKey)
        val rightHash = identityDigest(peerUserId, peerEcPublicKey, peerRsaPublicKey)

        val ordered = if (compareBytes(leftHash, rightHash) <= 0) {
            leftHash to rightHash
        } else {
            rightHash to leftHash
        }

        val combined = formatThirtyDigits(ordered.first) + formatThirtyDigits(ordered.second)
        return combined.chunked(5).joinToString(" ")
    }

    private fun identityDigest(
        userId: String,
        ecPublicKey: ByteArray,
        rsaPublicKey: ByteArray
    ): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(userId.toByteArray(Charsets.UTF_8))
        digest.update(ecPublicKey)
        digest.update(rsaPublicKey)
        var current = digest.digest()
        repeat(64) {
            val round = MessageDigest.getInstance("SHA-256")
            round.update(current)
            round.update(ecPublicKey)
            current = round.digest()
        }
        return current
    }

    private fun formatThirtyDigits(hash: ByteArray): String {
        val builder = StringBuilder(30)
        for (i in 0 until 6) {
            val offset = i * 5
            var value = 0L
            for (j in 0 until 5) {
                value = (value shl 8) or (hash[(offset + j) % hash.size].toLong() and 0xFFL)
            }
            val group = (value % 100_000L).toString().padStart(5, '0')
            builder.append(group)
        }
        return builder.toString()
    }

    private fun compareBytes(a: ByteArray, b: ByteArray): Int {
        val min = minOf(a.size, b.size)
        for (i in 0 until min) {
            val cmp = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (cmp != 0) return cmp
        }
        return a.size - b.size
    }

    fun shortHexFingerprint(publicKey: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(publicKey)
        return digest.take(8).joinToString(":") { "%02X".format(it) }
    }
}
