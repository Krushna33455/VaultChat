package com.vaultchat.app.core.crypto

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class BlockedUserRecord(
    val userId: String,
    val hashId: String = "",
    val savedName: String = "Vault User",
    val username: String = "",
    val blockedAtMs: Long = System.currentTimeMillis()
)

/**
 * Stores blocked permanent contacts locally, sealed under MasterKeyProvider (no plaintext on disk).
 */
class BlockedUsersManager(
    private val storageFile: File,
    private val masterKeyProvider: MasterKeyProvider,
    private val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
) {
    private val lock = Any()
    private val blockedById = ConcurrentHashMap<String, BlockedUserRecord>()

    init {
        loadFromDisk()
    }

    fun isBlocked(userId: String): Boolean = userId.isNotBlank() && blockedById.containsKey(userId)

    fun getBlockedUsers(): List<BlockedUserRecord> =
        blockedById.values.sortedByDescending { it.blockedAtMs }

    fun blockUser(record: BlockedUserRecord) = synchronized(lock) {
        if (record.userId.isBlank()) return@synchronized
        blockedById[record.userId] = record
        persistToDisk()
    }

    fun unblockUser(userId: String) = synchronized(lock) {
        if (blockedById.remove(userId) != null) {
            persistToDisk()
        }
    }

    private fun persistToDisk() {
        runCatching {
            val raw = json.encodeToString(blockedById.values.toList()).toByteArray(Charsets.UTF_8)
            val sealed = masterKeyProvider.seal(raw)
            raw.fill(0)
            val buf = ByteBuffer.allocate(4 + sealed.iv.size + sealed.ciphertext.size)
            buf.putInt(sealed.iv.size).put(sealed.iv).put(sealed.ciphertext)
            storageFile.parentFile?.mkdirs()
            storageFile.writeBytes(buf.array())
        }
    }

    private fun loadFromDisk() {
        if (!storageFile.exists()) return
        runCatching {
            val bytes = storageFile.readBytes()
            val buf = ByteBuffer.wrap(bytes)
            val ivLen = buf.int
            val iv = ByteArray(ivLen).also { buf.get(it) }
            val ct = ByteArray(buf.remaining()).also { buf.get(it) }
            val raw = masterKeyProvider.unseal(SealedData(ct, iv))
            val list = json.decodeFromString<List<BlockedUserRecord>>(raw.toString(Charsets.UTF_8))
            raw.fill(0)
            blockedById.clear()
            list.forEach { blockedById[it.userId] = it }
        }
    }
}
