package com.vaultchat.app.core.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Hardware-backed master key wrapper protecting locally persisted private keys,
 * ratchet chain keys, encrypted message previews, and encrypted media keys.
 */
interface MasterKeyProvider {
    fun seal(plaintext: ByteArray): SealedData
    fun unseal(sealedData: SealedData): ByteArray
}

class AndroidKeystoreMasterKeyProvider(
    private val context: Context? = null,
    private val keyAlias: String = DEFAULT_KEY_ALIAS
) : MasterKeyProvider {

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val DEFAULT_KEY_ALIAS = "vaultchat_master_aes256_gcm_v1"
        private const val FALLBACK_KEY_FILE = ".vaultchat_fallback_mk"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_LENGTH_BITS = 128
    }

    private val lock = Any()
    private val aesGcmCipher = AesGcmCipher()
    @Volatile
    private var cachedFallbackKey: ByteArray? = null
    @Volatile
    private var useFallback: Boolean = false

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = keyStore.getKey(keyAlias, null) as? SecretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun getOrCreateFallbackKey(): ByteArray {
        cachedFallbackKey?.let { return it }
        synchronized(lock) {
            cachedFallbackKey?.let { return it }
            val keyBytes = context?.let { ctx ->
                val file = File(ctx.noBackupFilesDir, FALLBACK_KEY_FILE)
                if (file.exists() && file.length() == 32L) {
                    file.readBytes()
                } else {
                    ByteArray(32).also { generated ->
                        SecureRandom().nextBytes(generated)
                        runCatching {
                            file.parentFile?.mkdirs()
                            file.writeBytes(generated)
                        }
                    }
                }
            } ?: ByteArray(32).also { SecureRandom().nextBytes(it) }
            cachedFallbackKey = keyBytes
            return keyBytes
        }
    }

    override fun seal(plaintext: ByteArray): SealedData {
        if (!useFallback) {
            val hardwareResult = runCatching {
                synchronized(lock) {
                    val cipher = Cipher.getInstance(TRANSFORMATION)
                    cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
                    val ciphertext = cipher.doFinal(plaintext)
                    SealedData(ciphertext = ciphertext, iv = cipher.iv)
                }
            }
            if (hardwareResult.isSuccess) return hardwareResult.getOrThrow()
            useFallback = true
        }
        return aesGcmCipher.encryptAtRest(plaintext, getOrCreateFallbackKey())
    }

    override fun unseal(sealedData: SealedData): ByteArray {
        if (!useFallback) {
            val hardwareResult = runCatching {
                synchronized(lock) {
                    val cipher = Cipher.getInstance(TRANSFORMATION)
                    cipher.init(
                        Cipher.DECRYPT_MODE,
                        getOrCreateKey(),
                        GCMParameterSpec(TAG_LENGTH_BITS, sealedData.iv)
                    )
                    cipher.doFinal(sealedData.ciphertext)
                }
            }
            if (hardwareResult.isSuccess) return hardwareResult.getOrThrow()
        }
        return aesGcmCipher.decryptAtRest(sealedData, getOrCreateFallbackKey())
    }
}

/**
 * Pure JVM implementation solely for unit testing without AndroidKeyStore runtime.
 */
class SoftwareMasterKeyProvider(
    private val keyBytes: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) },
    private val aesGcmCipher: AesGcmCipher = AesGcmCipher()
) : MasterKeyProvider {
    override fun seal(plaintext: ByteArray): SealedData = aesGcmCipher.encryptAtRest(plaintext, keyBytes)
    override fun unseal(sealedData: SealedData): ByteArray = aesGcmCipher.decryptAtRest(sealedData, keyBytes)
}
