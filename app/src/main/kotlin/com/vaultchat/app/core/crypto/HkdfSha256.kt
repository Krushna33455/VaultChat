package com.vaultchat.app.core.crypto

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * RFC 5869 HKDF-SHA256 and symmetric KDF chain helpers for the VaultChat Double Ratchet.
 */
object HkdfSha256 {
    private const val HMAC_ALGORITHM = "HmacSHA256"
    private const val HASH_LEN = 32
    private val ROOT_INFO = "VaultChat_RootRatchet_v1".toByteArray(Charsets.UTF_8)
    private val MESSAGE_KEY_BYTE = byteArrayOf(0x01)
    private val CHAIN_KEY_BYTE = byteArrayOf(0x02)

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(key, HMAC_ALGORITHM))
        return mac.doFinal(data)
    }

    fun extract(salt: ByteArray?, ikm: ByteArray): ByteArray {
        val effectiveSalt = if (salt == null || salt.isEmpty()) ByteArray(HASH_LEN) else salt
        return hmacSha256(effectiveSalt, ikm)
    }

    fun expand(prk: ByteArray, info: ByteArray, outputLength: Int): ByteArray {
        require(outputLength in 1..(255 * HASH_LEN)) {
            "HKDF outputLength out of valid range: $outputLength"
        }
        val blocks = (outputLength + HASH_LEN - 1) / HASH_LEN
        val result = ByteArray(outputLength)
        var previousBlock = ByteArray(0)
        var offset = 0

        for (counter in 1..blocks) {
            val mac = Mac.getInstance(HMAC_ALGORITHM)
            mac.init(SecretKeySpec(prk, HMAC_ALGORITHM))
            if (previousBlock.isNotEmpty()) mac.update(previousBlock)
            if (info.isNotEmpty()) mac.update(info)
            mac.update(counter.toByte())
            previousBlock = mac.doFinal()
            val copyLen = minOf(HASH_LEN, outputLength - offset)
            System.arraycopy(previousBlock, 0, result, offset, copyLen)
            offset += copyLen
        }
        zeroize(previousBlock)
        return result
    }

    fun deriveKey(salt: ByteArray?, ikm: ByteArray, info: ByteArray, outputLength: Int = 32): ByteArray {
        val prk = extract(salt, ikm)
        return try {
            expand(prk, info, outputLength)
        } finally {
            zeroize(prk)
        }
    }

    /**
     * Advances the root key with a fresh ECDH shared secret, producing (newRootKey, newChainKey).
     */
    fun kdfRootKey(rootKey: ByteArray, dhOutput: ByteArray): Pair<ByteArray, ByteArray> {
        val derived = deriveKey(salt = rootKey, ikm = dhOutput, info = ROOT_INFO, outputLength = 64)
        return try {
            val newRootKey = derived.copyOfRange(0, 32)
            val newChainKey = derived.copyOfRange(32, 64)
            newRootKey to newChainKey
        } finally {
            zeroize(derived)
        }
    }

    /**
     * Advances a symmetric chain key, producing (nextChainKey, ephemeralMessageKey).
     * Each message gets a unique 256-bit key; callers must zeroize old keys immediately.
     */
    fun kdfChainKey(chainKey: ByteArray): Pair<ByteArray, ByteArray> {
        val messageKey = hmacSha256(chainKey, MESSAGE_KEY_BYTE)
        val nextChainKey = hmacSha256(chainKey, CHAIN_KEY_BYTE)
        return nextChainKey to messageKey
    }

    /**
     * Overwrites sensitive key material arrays in memory after use.
     */
    fun zeroize(vararg arrays: ByteArray?) {
        arrays.forEach { it?.fill(0) }
    }
}
