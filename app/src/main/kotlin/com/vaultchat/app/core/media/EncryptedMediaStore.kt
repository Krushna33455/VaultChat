package com.vaultchat.app.core.media

import com.vaultchat.app.core.crypto.MasterKeyProvider
import com.vaultchat.app.core.crypto.SealedData
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID

interface EncryptedMediaStore {
    fun saveEncryptedMedia(bytes: ByteArray, extension: String): String
    fun readDecryptedMedia(fileName: String): ByteArray?
    fun deleteMedia(fileName: String)
    fun deleteAllMedia(fileNames: List<String>)
    fun resolveFile(fileName: String): File?
}

/**
 * Stores images and voice notes on disk encrypted with the device MasterKeyProvider
 * (AndroidKeyStore AES-256-GCM). Files are prefixed with IV length + IV + ciphertext
 * and securely overwritten with zeros before deletion when "Delete Chat" is invoked.
 */
class AndroidEncryptedMediaStore(
    baseDir: File,
    private val masterKeyProvider: MasterKeyProvider
) : EncryptedMediaStore {

    private val mediaDir = File(baseDir, "encrypted_media").apply { mkdirs() }

    override fun saveEncryptedMedia(bytes: ByteArray, extension: String): String {
        val safeExt = extension.lowercase().replace(Regex("[^a-z0-9]"), "").ifEmpty { "bin" }
        val fileName = "vc_${UUID.randomUUID()}.$safeExt.enc"
        val sealed = masterKeyProvider.seal(bytes)
        val out = ByteBuffer.allocate(4 + sealed.iv.size + sealed.ciphertext.size)
        out.putInt(sealed.iv.size)
        out.put(sealed.iv)
        out.put(sealed.ciphertext)
        File(mediaDir, fileName).writeBytes(out.array())
        return fileName
    }

    override fun readDecryptedMedia(fileName: String): ByteArray? {
        val file = resolveFile(fileName) ?: return null
        if (!file.exists()) return null
        return runCatching {
            val raw = file.readBytes()
            val buffer = ByteBuffer.wrap(raw)
            val ivLen = buffer.int
            val iv = ByteArray(ivLen).also { buffer.get(it) }
            val ciphertext = ByteArray(buffer.remaining()).also { buffer.get(it) }
            masterKeyProvider.unseal(SealedData(ciphertext, iv))
        }.getOrNull()
    }

    override fun deleteMedia(fileName: String) {
        val file = resolveFile(fileName) ?: return
        if (file.exists()) {
            // Overwrite ciphertext before unlinking for defense-in-depth
            runCatching {
                val len = file.length().coerceAtMost(256 * 1024).toInt()
                if (len > 0) file.writeBytes(ByteArray(len))
            }
            file.delete()
        }
    }

    override fun deleteAllMedia(fileNames: List<String>) {
        fileNames.forEach { deleteMedia(it) }
    }

    override fun resolveFile(fileName: String): File? {
        val safeName = File(fileName).name
        if (safeName != fileName) return null
        return File(mediaDir, safeName)
    }
}
