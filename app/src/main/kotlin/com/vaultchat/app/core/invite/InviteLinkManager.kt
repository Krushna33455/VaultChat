package com.vaultchat.app.core.invite

import com.vaultchat.app.core.crypto.AesGcmCipher
import com.vaultchat.app.core.crypto.EncryptedPayload
import com.vaultchat.app.core.crypto.HkdfSha256
import com.vaultchat.app.core.crypto.KeyExchangeManager
import com.vaultchat.app.core.crypto.MasterKeyProvider
import com.vaultchat.app.core.crypto.SealedData
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class InviteLinkPayload(
    val v: Int = 1,
    val r: String, // roomId (base64url)
    val k: String, // 256-bit roomMasterKey (base64url)
    val p: String, // creator ECDH P-256 X.509 public key (base64url)
    val n: String  // creator display name
)

@Serializable
data class InviteRoomRecord(
    val chatId: String,
    val roomId: String,
    val topic: String,
    val roomKeyBase64: String,
    val localSenderId: String,
    val localDisplayName: String,
    val localEcPubBase64: String,
    val localEcPrivBase64: String,
    val peerDisplayName: String,
    val peerEcPubBase64: String? = null,
    val peerUserId: String,
    val isCreator: Boolean,
    val isPeerLinked: Boolean = false,
    val sharedRootKeyBase64: String? = null,
    val inviteLink: String,
    val sendCounter: Int = 0,
    val createdAt: Long = System.currentTimeMillis()
)

@Serializable
data class InviteWireInnerPacket(
    val kind: String, // JOIN_ACCEPT | TEXT | TYPING | RECEIPT | FILE_OFFER | SYNC_PENDING | FILE_REQUEST | FILE_ACK | FILE_RESEND_REQUEST | FILE_CACHE_EXPIRED | DELETE_FOR_EVERYONE | RTC_OFFER | RTC_ANSWER | RTC_ICE
    val msgId: String,
    val senderId: String,
    val senderName: String = "",
    val senderEcPub: String = "",
    val body: String = "",
    val isTyping: Boolean = false,
    val receiptTargetMsgId: String = "",
    val receiptStatus: String = "",
    val seq: Int = 0,
    val ts: Long = System.currentTimeMillis(),
    // P2P file transfer & WebRTC signaling metadata (never contains file bytes!)
    val transferId: String = "",
    val mediaType: String = "",
    val fileName: String = "",
    val mimeType: String = "",
    val fileSize: Long = 0L,
    val sha256: String = "",
    val chunkSize: Int = 0,
    val chunkIndex: Int = 0,
    val totalChunks: Int = 0,
    val durationMs: Long = 0L,
    val waveformCsv: String = "",
    val sdpOrIce: String = "",
    val sessionNonce: String = ""
)

data class GeneratedInvite(
    val room: InviteRoomRecord,
    val inviteLink: String
)

/**
 * Creates, parses, persists (MasterKeyProvider-sealed), and encrypts/decrypts packets
 * for 1-to-1 invite-link E2EE chats.
 *
 * Security model:
 * - Secret 256-bit roomKey lives strictly in the URL `#fragment` (never sent to HTTP servers).
 * - Relay topic is an opaque SHA-256 hash of (roomId, roomKey); servers never see roomId/names.
 * - Initial JOIN_ACCEPT is AES-256-GCM encrypted under HKDF(roomKey, "handshake").
 * - After BOTH users exchange ECDH P-256 public keys, all chat traffic is AES-256-GCM encrypted
 *   with unique per-message keys derived from HKDF(salt = roomKey, ikm = ECDH(privA, pubB)) +
 *   per-message (seq, msgId, senderId) KDF ratcheting + fresh 96-bit IV + authenticated AAD.
 * - First-join peer lock binds the room to User 2's EC public key so later link interceptors
 *   cannot hijack or decrypt the conversation.
 */
class InviteLinkManager(
    private val storageFile: File,
    private val masterKeyProvider: MasterKeyProvider,
    private val keyExchangeManager: KeyExchangeManager = KeyExchangeManager(),
    private val aesGcmCipher: AesGcmCipher = AesGcmCipher(),
    private val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
) {
    companion object {
        const val INVITE_PREFIX = "vaultchat://invite#"
        private val EXTRACT_REGEX = Regex("vaultchat://invite#[A-Za-z0-9_\\-=]+")
        private val HANDSHAKE_INFO = "VaultChat_InviteHandshake_v1".toByteArray(Charsets.UTF_8)
        private val ROOT_INFO = "VaultChat_InviteRoot_v1".toByteArray(Charsets.UTF_8)
        private val MSG_INFO_PREFIX = "VaultChat_InviteMsg_v1|".toByteArray(Charsets.UTF_8)
        private val P2P_FILE_INFO_PREFIX = "VaultChat_P2pFile_v1|".toByteArray(Charsets.UTF_8)
    }

    private val secureRandom = SecureRandom()
    private val b64UrlEnc = Base64.getUrlEncoder().withoutPadding()
    private val b64UrlDec = Base64.getUrlDecoder()
    private val roomsByChatId = ConcurrentHashMap<String, InviteRoomRecord>()
    private val roomsByTopic = ConcurrentHashMap<String, InviteRoomRecord>()
    private val lock = Any()

    init {
        loadFromDisk()
    }

    fun getAllRooms(): List<InviteRoomRecord> = roomsByChatId.values.toList()

    fun getRoomByChatId(chatId: String): InviteRoomRecord? = roomsByChatId[chatId]

    fun getRoomByTopic(topic: String): InviteRoomRecord? = roomsByTopic[topic]

    fun isInviteChat(chatId: String): Boolean = roomsByChatId.containsKey(chatId)

    fun removeRoom(chatId: String): InviteRoomRecord? = synchronized(lock) {
        val removed = roomsByChatId.remove(chatId) ?: return@synchronized null
        roomsByTopic.remove(removed.topic)
        persistToDisk()
        removed
    }

    fun extractInviteLink(rawText: String): String? {
        val trimmed = rawText.trim()
        return EXTRACT_REGEX.find(trimmed)?.value
            ?: if (trimmed.startsWith(INVITE_PREFIX)) trimmed else null
    }

    /**
     * Step 1 (User 1): Create a new private room and generate an invite link.
     */
    fun createInviteRoom(
        creatorDisplayName: String,
        chatTitle: String = ""
    ): GeneratedInvite = synchronized(lock) {
        val roomIdBytes = ByteArray(16).also { secureRandom.nextBytes(it) }
        val roomKeyBytes = ByteArray(32).also { secureRandom.nextBytes(it) }
        val roomId = b64UrlEnc.encodeToString(roomIdBytes)
        val roomKeyB64 = b64UrlEnc.encodeToString(roomKeyBytes)
        val topic = deriveOpaqueTopic(roomId, roomKeyB64)
        val localEc = keyExchangeManager.generateEcKeyPair()
        val localEcPubB64 = b64UrlEnc.encodeToString(localEc.publicKeyBytes)
        val localEcPrivB64 = b64UrlEnc.encodeToString(localEc.privateKeyBytes)
        val cleanName = creatorDisplayName.trim().ifEmpty { "User 1" }
        val pendingPeerLabel = chatTitle.trim().ifEmpty { "Encrypted Invite Chat" }

        val payload = InviteLinkPayload(
            v = 1,
            r = roomId,
            k = roomKeyB64,
            p = localEcPubB64,
            n = cleanName
        )
        val encodedPayload = b64UrlEnc.encodeToString(json.encodeToString(payload).toByteArray(Charsets.UTF_8))
        val inviteLink = "$INVITE_PREFIX$encodedPayload"

        val chatId = "invite_${topic.removePrefix("vc_").take(16)}"
        val peerUserId = "peer_$chatId"
        val room = InviteRoomRecord(
            chatId = chatId,
            roomId = roomId,
            topic = topic,
            roomKeyBase64 = roomKeyB64,
            localSenderId = "dev_${UUID.randomUUID().toString().take(8)}",
            localDisplayName = cleanName,
            localEcPubBase64 = localEcPubB64,
            localEcPrivBase64 = localEcPrivB64,
            peerDisplayName = pendingPeerLabel,
            peerEcPubBase64 = null,
            peerUserId = peerUserId,
            isCreator = true,
            isPeerLinked = false,
            sharedRootKeyBase64 = null,
            inviteLink = inviteLink
        )
        roomsByChatId[room.chatId] = room
        roomsByTopic[room.topic] = room
        persistToDisk()
        GeneratedInvite(room = room, inviteLink = inviteLink)
    }

    /**
     * Step 2 (User 2): Parse an invite link, compute ECDH shared root key with User 1,
     * and return both the persisted room record and the encrypted JOIN_ACCEPT packet to publish.
     */
    fun joinFromInviteLink(
        rawInput: String,
        joinerDisplayName: String
    ): Pair<InviteRoomRecord, String> = synchronized(lock) {
        val link = extractInviteLink(rawInput)
            ?: throw IllegalArgumentException("Invalid invite link. Paste a link starting with vaultchat://invite#")
        val fragment = link.removePrefix(INVITE_PREFIX)
        val payloadJson = b64UrlDec.decode(fragment).toString(Charsets.UTF_8)
        val payload = json.decodeFromString<InviteLinkPayload>(payloadJson)
        require(payload.v == 1) { "Unsupported invite version: ${payload.v}" }

        val roomKeyBytes = b64UrlDec.decode(payload.k)
        require(roomKeyBytes.size == 32) { "Invalid room key length" }
        val creatorPubBytes = b64UrlDec.decode(payload.p)
        val topic = deriveOpaqueTopic(payload.r, payload.k)
        val chatId = "invite_${topic.removePrefix("vc_").take(16)}"

        // If already joined this exact link, return existing room + re-broadcast JOIN_ACCEPT
        val existing = roomsByChatId[chatId]
        val room = if (existing != null) {
            existing
        } else {
            val localEc = keyExchangeManager.generateEcKeyPair()
            val ecdhSecret = keyExchangeManager.computeEcdhSharedSecret(
                localPrivateKeyBytes = localEc.privateKeyBytes,
                remotePublicKeyBytes = creatorPubBytes
            )
            val rootKey = HkdfSha256.deriveKey(salt = roomKeyBytes, ikm = ecdhSecret, info = ROOT_INFO, outputLength = 32)
            HkdfSha256.zeroize(ecdhSecret)

            val created = InviteRoomRecord(
                chatId = chatId,
                roomId = payload.r,
                topic = topic,
                roomKeyBase64 = payload.k,
                localSenderId = "dev_${UUID.randomUUID().toString().take(8)}",
                localDisplayName = joinerDisplayName.trim().ifEmpty { "User 2" },
                localEcPubBase64 = b64UrlEnc.encodeToString(localEc.publicKeyBytes),
                localEcPrivBase64 = b64UrlEnc.encodeToString(localEc.privateKeyBytes),
                peerDisplayName = payload.n.ifBlank { "Peer" },
                peerEcPubBase64 = payload.p,
                peerUserId = "peer_$chatId",
                isCreator = false,
                isPeerLinked = true,
                sharedRootKeyBase64 = b64UrlEnc.encodeToString(rootKey),
                inviteLink = link
            )
            HkdfSha256.zeroize(rootKey)
            roomsByChatId[created.chatId] = created
            roomsByTopic[created.topic] = created
            persistToDisk()
            created
        }

        val joinPacket = InviteWireInnerPacket(
            kind = "JOIN_ACCEPT",
            msgId = "join_${room.localSenderId}",
            senderId = room.localSenderId,
            senderName = room.localDisplayName,
            senderEcPub = room.localEcPubBase64,
            ts = System.currentTimeMillis()
        )
        val encryptedBlob = encryptWirePacket(room, joinPacket, useHandshakeKey = true)
        room to encryptedBlob
    }

    /**
     * Completes ECDH pairing on User 1's device when User 2's encrypted JOIN_ACCEPT arrives.
     * Enforces first-join peer lock so a 3rd party stealing the link cannot hijack the room.
     */
    fun acceptPeerJoin(room: InviteRoomRecord, packet: InviteWireInnerPacket): InviteRoomRecord? = synchronized(lock) {
        val current = roomsByChatId[room.chatId] ?: return@synchronized null
        if (current.isPeerLinked && current.peerEcPubBase64 != packet.senderEcPub) {
            // Reject any 3rd-party attempt to join an already-paired room
            return@synchronized null
        }
        if (current.isPeerLinked && current.peerEcPubBase64 == packet.senderEcPub) {
            return@synchronized current
        }

        val localPriv = b64UrlDec.decode(current.localEcPrivBase64)
        val peerPub = b64UrlDec.decode(packet.senderEcPub)
        val roomKey = b64UrlDec.decode(current.roomKeyBase64)
        val ecdhSecret = keyExchangeManager.computeEcdhSharedSecret(localPriv, peerPub)
        val rootKey = HkdfSha256.deriveKey(salt = roomKey, ikm = ecdhSecret, info = ROOT_INFO, outputLength = 32)
        HkdfSha256.zeroize(localPriv, roomKey, ecdhSecret)

        val updated = current.copy(
            peerDisplayName = packet.senderName.ifBlank { current.peerDisplayName },
            peerEcPubBase64 = packet.senderEcPub,
            isPeerLinked = true,
            sharedRootKeyBase64 = b64UrlEnc.encodeToString(rootKey)
        )
        HkdfSha256.zeroize(rootKey)
        roomsByChatId[updated.chatId] = updated
        roomsByTopic[updated.topic] = updated
        persistToDisk()
        updated
    }

    fun nextSequence(chatId: String): Pair<InviteRoomRecord, Int>? = synchronized(lock) {
        val current = roomsByChatId[chatId] ?: return@synchronized null
        val seq = current.sendCounter
        val updated = current.copy(sendCounter = seq + 1)
        roomsByChatId[chatId] = updated
        roomsByTopic[updated.topic] = updated
        persistToDisk()
        updated to seq
    }

    fun encryptWirePacket(
        room: InviteRoomRecord,
        packet: InviteWireInnerPacket,
        useHandshakeKey: Boolean = false
    ): String {
        val key = if (useHandshakeKey || room.sharedRootKeyBase64 == null) {
            deriveHandshakeKey(room.roomId, room.roomKeyBase64)
        } else {
            deriveMessageKey(room.sharedRootKeyBase64, packet.msgId, packet.senderId, packet.seq)
        }
        val aad = "${room.roomId}|${packet.kind}|${packet.msgId}|${packet.senderId}|${packet.seq}"
            .toByteArray(Charsets.UTF_8)
        val plaintext = json.encodeToString(packet).toByteArray(Charsets.UTF_8)
        val encrypted = try {
            aesGcmCipher.encrypt(plaintext, key, aad)
        } finally {
            HkdfSha256.zeroize(key, plaintext)
        }
        // Envelope wire format: prefix byte (0x01=handshake, 0x02=ecdh_pfs) | ivLen(1) | iv | ciphertext
        val modeByte = if (useHandshakeKey || room.sharedRootKeyBase64 == null) 0x01.toByte() else 0x02.toByte()
        val msgIdBytes = packet.msgId.toByteArray(Charsets.UTF_8)
        val senderIdBytes = packet.senderId.toByteArray(Charsets.UTF_8)
        val kindBytes = packet.kind.toByteArray(Charsets.UTF_8)
        val buffer = ByteBuffer.allocate(
            1 + 4 + 1 + msgIdBytes.size + 1 + senderIdBytes.size + 1 + kindBytes.size +
                1 + encrypted.iv.size + encrypted.ciphertext.size
        )
        buffer.put(modeByte)
        buffer.putInt(packet.seq)
        buffer.put(msgIdBytes.size.toByte()).put(msgIdBytes)
        buffer.put(senderIdBytes.size.toByte()).put(senderIdBytes)
        buffer.put(kindBytes.size.toByte()).put(kindBytes)
        buffer.put(encrypted.iv.size.toByte()).put(encrypted.iv)
        buffer.put(encrypted.ciphertext)
        return b64UrlEnc.encodeToString(buffer.array())
    }

    /**
     * Decrypts an opaque base64url relay packet strictly using this room's keys + AAD.
     * Returns null if authentication fails (tampered/wrong key/unpaired interceptor).
     */
    fun decryptWirePacket(room: InviteRoomRecord, opaqueBase64: String): InviteWireInnerPacket? {
        return runCatching {
            val raw = b64UrlDec.decode(opaqueBase64.trim())
            val buffer = ByteBuffer.wrap(raw)
            val modeByte = buffer.get()
            val seq = buffer.int
            val msgId = readLenPrefixedString(buffer)
            val senderId = readLenPrefixedString(buffer)
            val kind = readLenPrefixedString(buffer)
            val ivLen = buffer.get().toInt() and 0xFF
            val iv = ByteArray(ivLen).also { buffer.get(it) }
            val ciphertext = ByteArray(buffer.remaining()).also { buffer.get(it) }

            val key = if (modeByte == 0x01.toByte() || room.sharedRootKeyBase64 == null) {
                deriveHandshakeKey(room.roomId, room.roomKeyBase64)
            } else {
                deriveMessageKey(room.sharedRootKeyBase64, msgId, senderId, seq)
            }
            val aad = "${room.roomId}|$kind|$msgId|$senderId|$seq".toByteArray(Charsets.UTF_8)
            val plaintext = try {
                aesGcmCipher.decrypt(EncryptedPayload(ciphertext, iv, aad), key)
            } finally {
                HkdfSha256.zeroize(key)
            }
            val decoded = json.decodeFromString<InviteWireInnerPacket>(plaintext.toString(Charsets.UTF_8))
            plaintext.fill(0)
            decoded
        }.getOrNull()
    }

    private fun readLenPrefixedString(buffer: ByteBuffer): String {
        val len = buffer.get().toInt() and 0xFF
        val bytes = ByteArray(len).also { buffer.get(it) }
        return bytes.toString(Charsets.UTF_8)
    }

    private fun deriveHandshakeKey(roomId: String, roomKeyBase64: String): ByteArray {
        val roomKey = b64UrlDec.decode(roomKeyBase64)
        return try {
            HkdfSha256.deriveKey(
                salt = roomId.toByteArray(Charsets.UTF_8),
                ikm = roomKey,
                info = HANDSHAKE_INFO,
                outputLength = 32
            )
        } finally {
            HkdfSha256.zeroize(roomKey)
        }
    }

    private fun deriveMessageKey(
        sharedRootKeyBase64: String,
        msgId: String,
        senderId: String,
        seq: Int
    ): ByteArray {
        val root = b64UrlDec.decode(sharedRootKeyBase64)
        val info = MSG_INFO_PREFIX + "$senderId|$seq|$msgId".toByteArray(Charsets.UTF_8)
        return try {
            HkdfSha256.deriveKey(salt = null, ikm = root, info = info, outputLength = 32)
        } finally {
            HkdfSha256.zeroize(root)
        }
    }

    /**
     * Derives a dedicated 256-bit AES-GCM key strictly for encrypting/decrypting chunks
     * of a single direct P2P WebRTC file transfer (on top of WebRTC DTLS).
     */
    fun deriveP2pFileKey(room: InviteRoomRecord, transferId: String): ByteArray {
        val secretBase64 = room.sharedRootKeyBase64 ?: room.roomKeyBase64
        val secret = b64UrlDec.decode(secretBase64)
        val salt = transferId.toByteArray(Charsets.UTF_8)
        val info = P2P_FILE_INFO_PREFIX + room.roomId.toByteArray(Charsets.UTF_8)
        return try {
            HkdfSha256.deriveKey(salt = salt, ikm = secret, info = info, outputLength = 32)
        } finally {
            HkdfSha256.zeroize(secret)
        }
    }

    private fun deriveOpaqueTopic(roomId: String, roomKeyBase64: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("VaultChat_InviteTopic_v1|$roomId|$roomKeyBase64".toByteArray(Charsets.UTF_8))
        val hex = digest.take(16).joinToString("") { "%02x".format(it) }
        return "vc_$hex"
    }

    private fun persistToDisk() {
        runCatching {
            val raw = json.encodeToString(roomsByChatId.values.toList()).toByteArray(Charsets.UTF_8)
            val sealed = masterKeyProvider.seal(raw)
            raw.fill(0)
            val buffer = ByteBuffer.allocate(4 + sealed.iv.size + sealed.ciphertext.size)
            buffer.putInt(sealed.iv.size)
            buffer.put(sealed.iv)
            buffer.put(sealed.ciphertext)
            storageFile.parentFile?.mkdirs()
            storageFile.writeBytes(buffer.array())
        }
    }

    private fun loadFromDisk() {
        if (!storageFile.exists()) return
        runCatching {
            val buffer = ByteBuffer.wrap(storageFile.readBytes())
            val ivLen = buffer.int
            val iv = ByteArray(ivLen).also { buffer.get(it) }
            val ciphertext = ByteArray(buffer.remaining()).also { buffer.get(it) }
            val raw = masterKeyProvider.unseal(SealedData(ciphertext, iv))
            val list = json.decodeFromString<List<InviteRoomRecord>>(raw.toString(Charsets.UTF_8))
            raw.fill(0)
            list.forEach { room ->
                roomsByChatId[room.chatId] = room
                roomsByTopic[room.topic] = room
            }
        }
    }
}
