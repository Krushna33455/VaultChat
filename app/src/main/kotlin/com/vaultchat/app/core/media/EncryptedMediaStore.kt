package com.vaultchat.app.core.media

import com.vaultchat.app.core.crypto.AesGcmCipher
import com.vaultchat.app.core.crypto.EncryptedPayload
import com.vaultchat.app.core.crypto.HkdfSha256
import com.vaultchat.app.core.crypto.MasterKeyProvider
import com.vaultchat.app.core.crypto.SealedData
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

data class EncryptedStreamResult(
    val fileName: String,
    val totalBytes: Long,
    val sha256Hex: String,
    val totalChunks: Int
)

interface EncryptedMediaStore {
    fun saveEncryptedMedia(bytes: ByteArray, extension: String): String
    fun saveEncryptedStream(input: InputStream, extension: String, chunkSize: Int = DEFAULT_CHUNK_SIZE): EncryptedStreamResult
    fun readDecryptedMedia(fileName: String): ByteArray?
    fun readDecryptedChunk(fileName: String, chunkIndex: Int, chunkSize: Int = DEFAULT_CHUNK_SIZE): ByteArray?
    fun writeDecryptedToFile(fileName: String, targetFile: File): Boolean
    fun computePlaintextSha256(fileName: String): String?
    fun getPlaintextSize(fileName: String): Long
    fun exists(fileName: String): Boolean
    fun deleteMedia(fileName: String)
    fun deleteAllMedia(fileNames: List<String>)
    fun resolveFile(fileName: String): File?

    companion object {
        const val DEFAULT_CHUNK_SIZE = 48 * 1024 // 48 KB plaintext chunks (safe for WebRTC SCTP)
    }
}

/**
 * Stores images, videos, voice notes, and arbitrary files on disk encrypted with the device
 * MasterKeyProvider (AndroidKeyStore AES-256-GCM).
 *
 * Supports two on-disk formats seamlessly:
 * 1) Legacy single-blob format (for small thumbnails/demo files):
 *    [ivLen(4)][iv][ciphertext]
 * 2) Streamed chunk format ("VCS1") for videos and large files (zero OOM, 100x faster):
 *    ["VCS1"(4)][totalBytes(8)][chunkSize(4)][totalChunks(4)][sealedDekIvLen(1)][sealedDekIv]
 *    [sealedDekCtLen(4)][sealedDekCt] followed by sequential encrypted chunks:
 *    [ivLen(1)][iv][ctLen(4)][ciphertext]
 */
class AndroidEncryptedMediaStore(
    baseDir: File,
    private val masterKeyProvider: MasterKeyProvider
) : EncryptedMediaStore {

    private val mediaDir = File(baseDir, "encrypted_media").apply { mkdirs() }
    private val aesGcmCipher = AesGcmCipher()
    private val secureRandom = SecureRandom()

    private companion object {
        val MAGIC_STREAM = byteArrayOf('V'.code.toByte(), 'C'.code.toByte(), 'S'.code.toByte(), '1'.code.toByte())
        const val MAX_LEGACY_READ_BYTES = 16 * 1024 * 1024
    }

    override fun saveEncryptedMedia(bytes: ByteArray, extension: String): String {
        val safeExt = sanitizeExt(extension)
        val fileName = "vc_${UUID.randomUUID()}.$safeExt.enc"
        val sealed = masterKeyProvider.seal(bytes)
        val out = ByteBuffer.allocate(4 + sealed.iv.size + sealed.ciphertext.size)
        out.putInt(sealed.iv.size)
        out.put(sealed.iv)
        out.put(sealed.ciphertext)
        File(mediaDir, fileName).writeBytes(out.array())
        return fileName
    }

    override fun saveEncryptedStream(
        input: InputStream,
        extension: String,
        chunkSize: Int
    ): EncryptedStreamResult {
        val safeExt = sanitizeExt(extension)
        val fileName = "vc_${UUID.randomUUID()}.$safeExt.enc"
        val targetFile = File(mediaDir, fileName)
        val tempFile = File(mediaDir, "$fileName.tmp")
        val dek = ByteArray(32).also { secureRandom.nextBytes(it) }
        val sealedDek = masterKeyProvider.seal(dek)
        val digest = MessageDigest.getInstance("SHA-256")
        var totalBytes = 0L
        var chunkIndex = 0
        val buffer = ByteArray(chunkSize)

        try {
            DataOutputStream(BufferedOutputStream(FileOutputStream(tempFile), 64 * 1024)).use { out ->
                out.write(MAGIC_STREAM)
                out.writeLong(0L) // placeholder for totalBytes
                out.writeInt(chunkSize)
                out.writeInt(0) // placeholder for totalChunks
                out.writeByte(sealedDek.iv.size)
                out.write(sealedDek.iv)
                out.writeInt(sealedDek.ciphertext.size)
                out.write(sealedDek.ciphertext)

                BufferedInputStream(input, 64 * 1024).use { bis ->
                    while (true) {
                        val readCount = readFullyUpTo(bis, buffer)
                        if (readCount <= 0) break
                        val chunkPlain = if (readCount == buffer.size) buffer else buffer.copyOf(readCount)
                        digest.update(chunkPlain)
                        val aad = chunkAad(chunkIndex, chunkSize)
                        val enc = aesGcmCipher.encrypt(chunkPlain, dek, aad)
                        out.writeByte(enc.iv.size)
                        out.write(enc.iv)
                        out.writeInt(enc.ciphertext.size)
                        out.write(enc.ciphertext)
                        totalBytes += readCount
                        chunkIndex += 1
                    }
                }
            }
            // Patch totalBytes and totalChunks in header
            RandomAccessFile(tempFile, "rw").use { raf ->
                raf.seek(4L)
                raf.writeLong(totalBytes)
                raf.seek(16L)
                raf.writeInt(chunkIndex)
            }
            if (targetFile.exists()) targetFile.delete()
            check(tempFile.renameTo(targetFile)) { "Failed to finalize encrypted stream file" }
            val shaHex = digest.digest().joinToString("") { "%02x".format(it) }
            return EncryptedStreamResult(
                fileName = fileName,
                totalBytes = totalBytes,
                sha256Hex = shaHex,
                totalChunks = chunkIndex.coerceAtLeast(1)
            )
        } catch (t: Throwable) {
            tempFile.delete()
            targetFile.delete()
            throw t
        } finally {
            HkdfSha256.zeroize(dek)
        }
    }

    override fun readDecryptedMedia(fileName: String): ByteArray? {
        val file = resolveFile(fileName) ?: return null
        if (!file.exists()) return null
        return if (isStreamFormat(file)) {
            if (getPlaintextSize(fileName) > MAX_LEGACY_READ_BYTES) return null
            val out = ByteArrayOutputStream()
            if (streamChunksTo(file) { out.write(it) }) out.toByteArray() else null
        } else {
            runCatching {
                val raw = file.readBytes()
                val buffer = ByteBuffer.wrap(raw)
                val ivLen = buffer.int
                val iv = ByteArray(ivLen).also { buffer.get(it) }
                val ciphertext = ByteArray(buffer.remaining()).also { buffer.get(it) }
                masterKeyProvider.unseal(SealedData(ciphertext, iv))
            }.getOrNull()
        }
    }

    override fun readDecryptedChunk(fileName: String, chunkIndex: Int, chunkSize: Int): ByteArray? {
        val file = resolveFile(fileName) ?: return null
        if (!file.exists() || chunkIndex < 0) return null
        if (!isStreamFormat(file)) {
            val all = readDecryptedMedia(fileName) ?: return null
            val start = chunkIndex * chunkSize
            if (start >= all.size) return null
            val end = (start + chunkSize).coerceAtMost(all.size)
            return all.copyOfRange(start, end)
        }
        return runCatching {
            DataInputStream(BufferedInputStream(FileInputStream(file), 64 * 1024)).use { din ->
                val header = readStreamHeader(din) ?: return null
                var idx = 0
                while (idx < header.totalChunks) {
                    val ivLen = din.readUnsignedByte()
                    val iv = ByteArray(ivLen).also { din.readFully(it) }
                    val ctLen = din.readInt()
                    if (idx == chunkIndex) {
                        val ct = ByteArray(ctLen).also { din.readFully(it) }
                        return try {
                            aesGcmCipher.decrypt(EncryptedPayload(ct, iv, chunkAad(idx, header.chunkSize)), header.dek)
                        } finally {
                            HkdfSha256.zeroize(header.dek)
                        }
                    } else {
                        skipFully(din, ctLen.toLong())
                    }
                    idx += 1
                }
                HkdfSha256.zeroize(header.dek)
                null
            }
        }.getOrNull()
    }

    override fun writeDecryptedToFile(fileName: String, targetFile: File): Boolean {
        val file = resolveFile(fileName) ?: return false
        if (!file.exists()) return false
        return runCatching {
            targetFile.parentFile?.mkdirs()
            BufferedOutputStream(FileOutputStream(targetFile), 64 * 1024).use { bos ->
                if (isStreamFormat(file)) {
                    if (!streamChunksTo(file) { bos.write(it) }) return false
                } else {
                    val bytes = readDecryptedMedia(fileName) ?: return false
                    bos.write(bytes)
                }
            }
            true
        }.getOrDefault(false)
    }

    override fun computePlaintextSha256(fileName: String): String? {
        val file = resolveFile(fileName) ?: return null
        if (!file.exists()) return null
        val digest = MessageDigest.getInstance("SHA-256")
        return if (isStreamFormat(file)) {
            if (streamChunksTo(file) { digest.update(it) }) {
                digest.digest().joinToString("") { "%02x".format(it) }
            } else {
                null
            }
        } else {
            val bytes = readDecryptedMedia(fileName) ?: return null
            digest.digest(bytes).joinToString("") { "%02x".format(it) }
        }
    }

    override fun getPlaintextSize(fileName: String): Long {
        val file = resolveFile(fileName) ?: return 0L
        if (!file.exists()) return 0L
        if (!isStreamFormat(file)) {
            return readDecryptedMedia(fileName)?.size?.toLong() ?: 0L
        }
        return runCatching {
            DataInputStream(FileInputStream(file)).use { din ->
                val magic = ByteArray(4).also { din.readFully(it) }
                if (!magic.contentEquals(MAGIC_STREAM)) return 0L
                din.readLong()
            }
        }.getOrDefault(0L)
    }

    override fun exists(fileName: String): Boolean {
        val file = resolveFile(fileName) ?: return false
        return file.exists() && file.length() > 0L
    }

    override fun deleteMedia(fileName: String) {
        val file = resolveFile(fileName) ?: return
        if (file.exists()) {
            // Overwrite header/ciphertext prefix before unlinking for defense-in-depth
            runCatching {
                val len = file.length().coerceAtMost(256 * 1024).toInt()
                if (len > 0) {
                    RandomAccessFile(file, "rw").use { raf ->
                        raf.seek(0L)
                        raf.write(ByteArray(len))
                    }
                }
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

    private fun isStreamFormat(file: File): Boolean {
        if (file.length() < 20L) return false
        return runCatching {
            FileInputStream(file).use { fis ->
                val magic = ByteArray(4)
                fis.read(magic) == 4 && magic.contentEquals(MAGIC_STREAM)
            }
        }.getOrDefault(false)
    }

    private data class StreamHeader(
        val totalBytes: Long,
        val chunkSize: Int,
        val totalChunks: Int,
        val dek: ByteArray
    )

    private fun readStreamHeader(din: DataInputStream): StreamHeader? {
        val magic = ByteArray(4).also { din.readFully(it) }
        if (!magic.contentEquals(MAGIC_STREAM)) return null
        val totalBytes = din.readLong()
        val chunkSize = din.readInt()
        val totalChunks = din.readInt()
        val dekIvLen = din.readUnsignedByte()
        val dekIv = ByteArray(dekIvLen).also { din.readFully(it) }
        val dekCtLen = din.readInt()
        val dekCt = ByteArray(dekCtLen).also { din.readFully(it) }
        val dek = masterKeyProvider.unseal(SealedData(dekCt, dekIv))
        return StreamHeader(totalBytes, chunkSize, totalChunks, dek)
    }

    private fun streamChunksTo(file: File, consumer: (ByteArray) -> Unit): Boolean {
        return runCatching {
            DataInputStream(BufferedInputStream(FileInputStream(file), 64 * 1024)).use { din ->
                val header = readStreamHeader(din) ?: return false
                try {
                    for (idx in 0 until header.totalChunks) {
                        val ivLen = din.readUnsignedByte()
                        val iv = ByteArray(ivLen).also { din.readFully(it) }
                        val ctLen = din.readInt()
                        val ct = ByteArray(ctLen).also { din.readFully(it) }
                        val plain = aesGcmCipher.decrypt(
                            EncryptedPayload(ct, iv, chunkAad(idx, header.chunkSize)),
                            header.dek
                        )
                        consumer(plain)
                    }
                } finally {
                    HkdfSha256.zeroize(header.dek)
                }
            }
            true
        }.getOrDefault(false)
    }

    private fun readFullyUpTo(input: InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val n = input.read(buffer, total, buffer.size - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private fun skipFully(din: DataInputStream, count: Long) {
        var remaining = count
        while (remaining > 0L) {
            val skipped = din.skip(remaining)
            if (skipped <= 0L) {
                if (din.read() < 0) break
                remaining -= 1L
            } else {
                remaining -= skipped
            }
        }
    }

    private fun chunkAad(chunkIndex: Int, chunkSize: Int): ByteArray =
        "VCS1|$chunkIndex|$chunkSize".toByteArray(Charsets.UTF_8)

    private fun sanitizeExt(extension: String): String =
        extension.lowercase().replace(Regex("[^a-z0-9]"), "").ifEmpty { "bin" }
}
