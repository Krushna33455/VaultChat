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
data class RoomMember(
    val senderId: String,
    val displayName: String,
    val ecPubBase64: String = "",
    val canSendMessages: Boolean = true,
    val joinedAtMs: Long = System.currentTimeMillis()
)

@Serializable
data class InviteLinkPayload(
    val v: Int = 1,
    val r: String, // roomId (base64url)
    val k: String, // 256-bit roomMasterKey (base64url)
    val p: String, // creator ECDH P-256 X.509 public key (base64url)
    val n: String, // creator display name
    val t: String = "P", // "P" = private (2 users), "G" = group (up to 12 users)
    val exp: Long = 0L // group room expiry epoch ms (0 = no room expiry for private)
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
    val createdAt: Long = System.currentTimeMillis(),
    // Room mode & lifecycle
    val roomType: String = ROOM_TYPE_PRIVATE, // PRIVATE | GROUP | PERMANENT
    val expiresAtMs: Long = 0L, // Group expiry (12h, 24h, 7d, 30d); 0 for PRIVATE/PERMANENT
    val messageExpiryMs: Long = 0L, // Private disappearing msg duration (0=off, 12h, 24h, 7d)
    val isTerminated: Boolean = false,
    val isRemoved: Boolean = false,
    val canSendMessages: Boolean = true,
    val members: List<RoomMember> = emptyList()
) {
    val isGroup: Boolean get() = roomType == ROOM_TYPE_GROUP
    val isPrivateInvite: Boolean get() = roomType == ROOM_TYPE_PRIVATE
    val isPermanentContact: Boolean get() = roomType == ROOM_TYPE_PERMANENT
    val isExpired: Boolean get() = expiresAtMs > 0L && System.currentTimeMillis() >= expiresAtMs

    companion object {
        const val ROOM_TYPE_PRIVATE = "PRIVATE"
        const val ROOM_TYPE_GROUP = "GROUP"
        const val ROOM_TYPE_PERMANENT = "PERMANENT"
        const val MAX_GROUP_MEMBERS = 12
    }
}

@Serializable
data class InviteWireInnerPacket(
    val kind: String, // JOIN_ACCEPT | TEXT | TYPING | RECEIPT | FILE_OFFER | SYNC_PENDING | FILE_REQUEST | FILE_ACK | FILE_RESEND_REQUEST | FILE_CACHE_EXPIRED | DELETE_FOR_EVERYONE | RTC_OFFER | RTC_ANSWER | RTC_ICE | CONTACT_HELLO | GROUP_FULL | MEMBER_PERMISSION | MEMBER_REMOVED | ROOM_TERMINATED | MSG_EXPIRY_CHANGED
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
    val sessionNonce: String = "",
    // Room governance, group permissions, disappearing msgs, & permanent contact hello
    val targetSenderId: String = "",
    val canSend: Boolean = true,
    val expiresAtMs: Long = 0L,
    val username: String = "",
    val userId: String = "",
    val hashId: String = ""
)

data class GeneratedInvite(
    val room: InviteRoomRecord,
    val inviteLink: String
)

/**
 * Creates, parses, persists (MasterKeyProvider-sealed), and encrypts/decrypts packets
 * for:
 * - Anonymous 2-person Private invite rooms (no room expiry, disappearing msg timer, creator-only delete)
 * - Anonymous Group invite rooms (max 12 members, 12h/24h/7d/30d expiry, creator controls permissions/removal/terminate)
 * - Permanent QR-scanned Contact DM rooms (deterministic pairwise ECDH room topic & root key)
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
        private val PERM_ROOT_INFO = "VaultChat_PermanentDm_v1".toByteArray(Charsets.UTF_8)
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
     * Step 1 (Creator): Create either a PRIVATE (2-user, no expiry) or GROUP (up to 12 users, expiring) room.
     */
    fun createInviteRoom(
        creatorDisplayName: String,
        chatTitle: String = "",
        roomType: String = InviteRoomRecord.ROOM_TYPE_PRIVATE,
        expiryDurationMs: Long = 0L
    ): GeneratedInvite = synchronized(lock) {
        val isGroup = roomType == InviteRoomRecord.ROOM_TYPE_GROUP
        val roomIdBytes = ByteArray(16).also { secureRandom.nextBytes(it) }
        val roomKeyBytes = ByteArray(32).also { secureRandom.nextBytes(it) }
        val roomId = b64UrlEnc.encodeToString(roomIdBytes)
        val roomKeyB64 = b64UrlEnc.encodeToString(roomKeyBytes)
        val topic = deriveOpaqueTopic(roomId, roomKeyB64)
        val localEc = keyExchangeManager.generateEcKeyPair()
        val localEcPubB64 = b64UrlEnc.encodeToString(localEc.publicKeyBytes)
        val localEcPrivB64 = b64UrlEnc.encodeToString(localEc.privateKeyBytes)
        val cleanName = creatorDisplayName.trim().ifEmpty { "Creator" }
        val defaultTitle = if (isGroup) "Encrypted Group" else "Private Encrypted Chat"
        val pendingPeerLabel = chatTitle.trim().ifEmpty { defaultTitle }
        val expiresAt = if (isGroup && expiryDurationMs > 0L) {
            System.currentTimeMillis() + expiryDurationMs
        } else {
            0L
        }

        val payload = InviteLinkPayload(
            v = 1,
            r = roomId,
            k = roomKeyB64,
            p = localEcPubB64,
            n = cleanName,
            t = if (isGroup) "G" else "P",
            exp = expiresAt
        )
        val encodedPayload = b64UrlEnc.encodeToString(json.encodeToString(payload).toByteArray(Charsets.UTF_8))
        val inviteLink = "$INVITE_PREFIX$encodedPayload"

        val chatId = "invite_${topic.removePrefix("vc_").take(16)}"
        val peerUserId = "peer_$chatId"
        val creatorSenderId = "dev_${UUID.randomUUID().toString().take(8)}"
        val groupRootKeyB64 = if (isGroup) {
            val gk = HkdfSha256.deriveKey(
                salt = roomId.toByteArray(Charsets.UTF_8),
                ikm = roomKeyBytes,
                info = ROOT_INFO,
                outputLength = 32
            )
            b64UrlEnc.encodeToString(gk).also { HkdfSha256.zeroize(gk) }
        } else {
            null
        }
        val room = InviteRoomRecord(
            chatId = chatId,
            roomId = roomId,
            topic = topic,
            roomKeyBase64 = roomKeyB64,
            localSenderId = creatorSenderId,
            localDisplayName = cleanName,
            localEcPubBase64 = localEcPubB64,
            localEcPrivBase64 = localEcPrivB64,
            peerDisplayName = pendingPeerLabel,
            peerEcPubBase64 = null,
            peerUserId = peerUserId,
            isCreator = true,
            isPeerLinked = isGroup,
            sharedRootKeyBase64 = groupRootKeyB64,
            inviteLink = inviteLink,
            roomType = if (isGroup) InviteRoomRecord.ROOM_TYPE_GROUP else InviteRoomRecord.ROOM_TYPE_PRIVATE,
            expiresAtMs = expiresAt,
            members = if (isGroup) {
                listOf(RoomMember(creatorSenderId, cleanName, localEcPubB64, canSendMessages = true))
            } else emptyList()
        )
        roomsByChatId[room.chatId] = room
        roomsByTopic[room.topic] = room
        persistToDisk()
        GeneratedInvite(room = room, inviteLink = inviteLink)
    }

    /**
     * Step 2 (Joiner): Parse a PRIVATE or GROUP invite link with an anonymous username.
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

        val isGroup = payload.t == "G"
        if (isGroup && payload.exp > 0L && System.currentTimeMillis() >= payload.exp) {
            throw IllegalArgumentException("This group invite has expired.")
        }

        val roomKeyBytes = b64UrlDec.decode(payload.k)
        require(roomKeyBytes.size == 32) { "Invalid room key length" }
        val creatorPubBytes = b64UrlDec.decode(payload.p)
        val topic = deriveOpaqueTopic(payload.r, payload.k)
        val chatId = "invite_${topic.removePrefix("vc_").take(16)}"

        val existing = roomsByChatId[chatId]
        val room = if (existing != null) {
            existing
        } else {
            val localEc = keyExchangeManager.generateEcKeyPair()
            val rootKey = if (isGroup) {
                HkdfSha256.deriveKey(
                    salt = payload.r.toByteArray(Charsets.UTF_8),
                    ikm = roomKeyBytes,
                    info = ROOT_INFO,
                    outputLength = 32
                )
            } else {
                val ecdhSecret = keyExchangeManager.computeEcdhSharedSecret(
                    localPrivateKeyBytes = localEc.privateKeyBytes,
                    remotePublicKeyBytes = creatorPubBytes
                )
                HkdfSha256.deriveKey(salt = roomKeyBytes, ikm = ecdhSecret, info = ROOT_INFO, outputLength = 32)
                    .also { HkdfSha256.zeroize(ecdhSecret) }
            }
            val cleanName = joinerDisplayName.trim().ifEmpty { "Anon" }
            val senderId = "dev_${UUID.randomUUID().toString().take(8)}"
            val created = InviteRoomRecord(
                chatId = chatId,
                roomId = payload.r,
                topic = topic,
                roomKeyBase64 = payload.k,
                localSenderId = senderId,
                localDisplayName = cleanName,
                localEcPubBase64 = b64UrlEnc.encodeToString(localEc.publicKeyBytes),
                localEcPrivBase64 = b64UrlEnc.encodeToString(localEc.privateKeyBytes),
                peerDisplayName = if (isGroup) "Encrypted Group" else payload.n.ifBlank { "Peer" },
                peerEcPubBase64 = payload.p,
                peerUserId = "peer_$chatId",
                isCreator = false,
                isPeerLinked = true,
                sharedRootKeyBase64 = b64UrlEnc.encodeToString(rootKey),
                inviteLink = link,
                roomType = if (isGroup) InviteRoomRecord.ROOM_TYPE_GROUP else InviteRoomRecord.ROOM_TYPE_PRIVATE,
                expiresAtMs = if (isGroup) payload.exp else 0L,
                members = if (isGroup) {
                    listOf(RoomMember(senderId, cleanName, b64UrlEnc.encodeToString(localEc.publicKeyBytes), true))
                } else emptyList()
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
        val encryptedBlob = encryptWirePacket(room, joinPacket, useHandshakeKey = !isGroup)
        room to encryptedBlob
    }

    /**
     * Registers or returns a deterministic pairwise DM room between two permanent seed-based contacts.
     * Both phones compute the exact same opaque topic and root key via ECDH(privA, pubB).
     */
    fun getOrCreatePermanentContactRoom(
        localUserId: String,
        localDisplayName: String,
        localEcPubBase64: String,
        localEcPrivBase64: String,
        peerUserId: String,
        peerDisplayName: String,
        peerEcPubBase64: String
    ): InviteRoomRecord = synchronized(lock) {
        val localPriv = b64UrlDec.decode(localEcPrivBase64)
        val peerPub = b64UrlDec.decode(peerEcPubBase64)
        val ecdhSecret = keyExchangeManager.computeEcdhSharedSecret(localPriv, peerPub)
        val pairSalt = listOf(localUserId, peerUserId).sorted().joinToString("|").toByteArray(Charsets.UTF_8)
        val rootKey = HkdfSha256.deriveKey(salt = pairSalt, ikm = ecdhSecret, info = PERM_ROOT_INFO, outputLength = 32)
        val roomIdHash = MessageDigest.getInstance("SHA-256").digest(pairSalt + ecdhSecret)
        HkdfSha256.zeroize(localPriv, ecdhSecret)

        val roomId = b64UrlEnc.encodeToString(roomIdHash.copyOf(16))
        val topicHex = roomIdHash.copyOf(10).joinToString("") { "%02x".format(it) }
        val topic = "vc_dm_$topicHex"
        val chatId = "perm_$topicHex"
        val rootKeyB64 = b64UrlEnc.encodeToString(rootKey)
        HkdfSha256.zeroize(rootKey)

        roomsByChatId[chatId]?.let { existing ->
            val refreshed = existing.copy(
                localDisplayName = localDisplayName,
                peerDisplayName = peerDisplayName.ifBlank { existing.peerDisplayName }
            )
            roomsByChatId[chatId] = refreshed
            roomsByTopic[topic] = refreshed
            persistToDisk()
            return@synchronized refreshed
        }

        val created = InviteRoomRecord(
            chatId = chatId,
            roomId = roomId,
            topic = topic,
            roomKeyBase64 = rootKeyB64,
            localSenderId = localUserId,
            localDisplayName = localDisplayName,
            localEcPubBase64 = localEcPubBase64,
            localEcPrivBase64 = localEcPrivBase64,
            peerDisplayName = peerDisplayName,
            peerEcPubBase64 = peerEcPubBase64,
            peerUserId = peerUserId,
            isCreator = localUserId < peerUserId,
            isPeerLinked = true,
            sharedRootKeyBase64 = rootKeyB64,
            inviteLink = "",
            roomType = InviteRoomRecord.ROOM_TYPE_PERMANENT
        )
        roomsByChatId[chatId] = created
        roomsByTopic[topic] = created
        persistToDisk()
        created
    }

    /**
     * Completes pairing on creator's side when a JOIN_ACCEPT arrives.
     * - PRIVATE: enforces first-join peer lock (2 people max).
     * - GROUP: adds member up to MAX_GROUP_MEMBERS (12); returns null with groupFull handled by caller.
     */
    fun acceptPeerJoin(room: InviteRoomRecord, packet: InviteWireInnerPacket): InviteRoomRecord? = synchronized(lock) {
        val current = roomsByChatId[room.chatId] ?: return@synchronized null
        if (current.isGroup) {
            if (current.isTerminated || current.isExpired) return@synchronized null
            val existingMember = current.members.find { it.senderId == packet.senderId }
            if (existingMember != null) return@synchronized current
            if (current.members.size >= InviteRoomRecord.MAX_GROUP_MEMBERS) return@synchronized null
            val updated = current.copy(
                members = current.members + RoomMember(
                    senderId = packet.senderId,
                    displayName = packet.senderName.ifBlank { "Member" },
                    ecPubBase64 = packet.senderEcPub,
                    canSendMessages = true
                )
            )
            roomsByChatId[updated.chatId] = updated
            roomsByTopic[updated.topic] = updated
            persistToDisk()
            return@synchronized updated
        }

        if (current.isPeerLinked && current.peerEcPubBase64 != packet.senderEcPub) {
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

    fun setMemberCanSend(chatId: String, targetSenderId: String, canSend: Boolean): InviteRoomRecord? = synchronized(lock) {
        val current = roomsByChatId[chatId] ?: return@synchronized null
        val updated = if (targetSenderId == current.localSenderId) {
            current.copy(canSendMessages = canSend)
        } else {
            current.copy(
                members = current.members.map { m ->
                    if (m.senderId == targetSenderId) m.copy(canSendMessages = canSend) else m
                }
            )
        }
        roomsByChatId[chatId] = updated
        roomsByTopic[updated.topic] = updated
        persistToDisk()
        updated
    }

    fun removeGroupMember(chatId: String, targetSenderId: String): InviteRoomRecord? = synchronized(lock) {
        val current = roomsByChatId[chatId] ?: return@synchronized null
        val updated = if (targetSenderId == current.localSenderId) {
            current.copy(isRemoved = true, canSendMessages = false)
        } else {
            current.copy(members = current.members.filterNot { it.senderId == targetSenderId })
        }
        roomsByChatId[chatId] = updated
        roomsByTopic[updated.topic] = updated
        persistToDisk()
        updated
    }

    fun markRoomTerminated(chatId: String): InviteRoomRecord? = synchronized(lock) {
        val current = roomsByChatId[chatId] ?: return@synchronized null
        val updated = current.copy(isTerminated = true, canSendMessages = false)
        roomsByChatId[chatId] = updated
        roomsByTopic[updated.topic] = updated
        persistToDisk()
        updated
    }

    fun setMessageExpiryDuration(chatId: String, durationMs: Long): InviteRoomRecord? = synchronized(lock) {
        val current = roomsByChatId[chatId] ?: return@synchronized null
        val updated = current.copy(messageExpiryMs = durationMs.coerceAtLeast(0L))
        roomsByChatId[chatId] = updated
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

    /**
     * Encrypts a CONTACT_HELLO packet addressed to a peer's public permanent inbox topic
     * using ECDH(senderPriv, recipientPub) + HKDF so ONLY the recipient can decrypt it.
     */
    fun encryptForInbox(
        senderEcPrivBase64: String,
        recipientEcPubBase64: String,
        recipientUserId: String,
        packet: InviteWireInnerPacket
    ): String {
        val priv = b64UrlDec.decode(senderEcPrivBase64)
        val pub = b64UrlDec.decode(recipientEcPubBase64)
        val ecdh = keyExchangeManager.computeEcdhSharedSecret(priv, pub)
        val key = HkdfSha256.deriveKey(
            salt = recipientUserId.toByteArray(Charsets.UTF_8),
            ikm = ecdh,
            info = "VaultChat_InboxHello_v1".toByteArray(Charsets.UTF_8),
            outputLength = 32
        )
        HkdfSha256.zeroize(priv, ecdh)
        val aad = "INBOX|${packet.msgId}|${packet.senderId}".toByteArray(Charsets.UTF_8)
        val plaintext = json.encodeToString(packet).toByteArray(Charsets.UTF_8)
        val encrypted = try {
            aesGcmCipher.encrypt(plaintext, key, aad)
        } finally {
            HkdfSha256.zeroize(key, plaintext)
        }
        val senderPubBytes = b64UrlDec.decode(packet.senderEcPub)
        val msgIdBytes = packet.msgId.toByteArray(Charsets.UTF_8)
        val senderIdBytes = packet.senderId.toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(
            1 + 2 + senderPubBytes.size + 1 + msgIdBytes.size + 1 + senderIdBytes.size +
                1 + encrypted.iv.size + encrypted.ciphertext.size
        )
        buf.put(0x03.toByte()) // Inbox envelope marker
        buf.putShort(senderPubBytes.size.toShort()).put(senderPubBytes)
        buf.put(msgIdBytes.size.toByte()).put(msgIdBytes)
        buf.put(senderIdBytes.size.toByte()).put(senderIdBytes)
        buf.put(encrypted.iv.size.toByte()).put(encrypted.iv)
        buf.put(encrypted.ciphertext)
        return b64UrlEnc.encodeToString(buf.array())
    }

    fun decryptFromInbox(
        recipientUserId: String,
        recipientEcPrivBase64: String,
        opaqueBase64: String
    ): InviteWireInnerPacket? = runCatching {
        val raw = b64UrlDec.decode(opaqueBase64.trim())
        val buf = ByteBuffer.wrap(raw)
        if (buf.get() != 0x03.toByte()) return null
        val spLen = buf.short.toInt() and 0xFFFF
        val senderPubBytes = ByteArray(spLen).also { buf.get(it) }
        val msgId = readLenPrefixedString(buf)
        val senderId = readLenPrefixedString(buf)
        val ivLen = buf.get().toInt() and 0xFF
        val iv = ByteArray(ivLen).also { buf.get(it) }
        val ct = ByteArray(buf.remaining()).also { buf.get(it) }

        val priv = b64UrlDec.decode(recipientEcPrivBase64)
        val ecdh = keyExchangeManager.computeEcdhSharedSecret(priv, senderPubBytes)
        val key = HkdfSha256.deriveKey(
            salt = recipientUserId.toByteArray(Charsets.UTF_8),
            ikm = ecdh,
            info = "VaultChat_InboxHello_v1".toByteArray(Charsets.UTF_8),
            outputLength = 32
        )
        HkdfSha256.zeroize(priv, ecdh)
        val aad = "INBOX|$msgId|$senderId".toByteArray(Charsets.UTF_8)
        val plaintext = try {
            aesGcmCipher.decrypt(EncryptedPayload(ct, iv, aad), key)
        } finally {
            HkdfSha256.zeroize(key)
        }
        val decoded = json.decodeFromString<InviteWireInnerPacket>(plaintext.toString(Charsets.UTF_8))
        plaintext.fill(0)
        decoded
    }.getOrNull()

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
