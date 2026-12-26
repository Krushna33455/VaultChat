package com.vaultchat.app.data.seed

import com.vaultchat.app.core.crypto.KeyExchangeManager
import com.vaultchat.app.core.crypto.KeyPairMaterial
import com.vaultchat.app.core.crypto.LocalIdentityKeys
import com.vaultchat.app.core.crypto.PreKeyRecord
import com.vaultchat.app.core.crypto.SafetyNumberGenerator
import com.vaultchat.app.core.media.EncryptedMediaStore
import com.vaultchat.app.data.local.dao.ChatDao
import com.vaultchat.app.data.local.dao.MessageDao
import com.vaultchat.app.data.local.dao.UserDao
import com.vaultchat.app.data.local.entity.ChatEntity
import com.vaultchat.app.data.local.entity.MessageEntity
import com.vaultchat.app.data.local.entity.UserEntity
import com.vaultchat.app.data.remote.DemoLoopbackTransport
import com.vaultchat.app.domain.model.MessageStatus
import com.vaultchat.app.domain.model.MessageType
import com.vaultchat.app.domain.repository.EncryptionRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.ByteBuffer
import java.util.Base64

@Serializable
private data class DemoKeyPairDto(val pub: String, val priv: String)

@Serializable
private data class DemoPreKeyDto(val id: Int, val pair: DemoKeyPairDto)

@Serializable
private data class DemoPeerIdentityDto(
    val userId: String,
    val ecIdentity: DemoKeyPairDto,
    val rsaIdentity: DemoKeyPairDto,
    val signedPreKeyId: Int,
    val signedPreKey: DemoKeyPairDto,
    val signedPreKeySignature: String,
    val oneTimePreKeys: List<DemoPreKeyDto>
)

private data class SeedContact(
    val id: String,
    val chatId: String,
    val displayName: String,
    val phoneNumber: String,
    val about: String,
    val avatarColorHex: Long,
    val isOnline: Boolean,
    val isPinned: Boolean = false,
    val isMuted: Boolean = false,
    val isArchived: Boolean = false,
    val isVerified: Boolean = false,
    val unreadCount: Int = 0
)

/**
 * Populates initial realistic WhatsApp-style conversations with genuine per-contact
 * EC P-256 + RSA-3072 identities and Keystore-sealed message history on first launch.
 */
class DemoDataSeeder(
    private val userDao: UserDao,
    private val chatDao: ChatDao,
    private val messageDao: MessageDao,
    private val encryptionRepository: EncryptionRepository,
    private val mediaStore: EncryptedMediaStore,
    private val keyExchangeManager: KeyExchangeManager = KeyExchangeManager(),
    private val peerCacheFile: File? = null
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val contacts = listOf(
        SeedContact(
            id = "user_elena",
            chatId = "chat_elena",
            displayName = "Elena Vance",
            phoneNumber = "+1 415 555 0142",
            about = "Security engineer | Zero trust",
            avatarColorHex = 0xFF008069,
            isOnline = true,
            isPinned = true,
            isVerified = true,
            unreadCount = 2
        ),
        SeedContact(
            id = "user_aarav",
            chatId = "chat_aarav",
            displayName = "Aarav Mehta",
            phoneNumber = "+91 98201 55410",
            about = "Building mobile cryptography",
            avatarColorHex = 0xFF1F6FEB,
            isOnline = true,
            unreadCount = 1
        ),
        SeedContact(
            id = "user_priya",
            chatId = "chat_priya",
            displayName = "Priya Nair",
            phoneNumber = "+91 99002 18422",
            about = "Coffee & systems architecture",
            avatarColorHex = 0xFFD97706,
            isOnline = false,
            isMuted = true
        ),
        SeedContact(
            id = "user_marcus",
            chatId = "chat_marcus",
            displayName = "Marcus Chen",
            phoneNumber = "+1 650 555 0198",
            about = "Available",
            avatarColorHex = 0xFF7C3AED,
            isOnline = false
        ),
        SeedContact(
            id = "user_maya",
            chatId = "chat_maya",
            displayName = "Maya Kapoor",
            phoneNumber = "+91 98450 22319",
            about = "Product Design",
            avatarColorHex = 0xFFDB2777,
            isOnline = true,
            isArchived = true
        )
    )

    suspend fun seedIfNeeded(
        localIdentity: LocalIdentityKeys,
        loopbackTransport: DemoLoopbackTransport?
    ) = withContext(Dispatchers.Default) {
        val existingChats = chatDao.countChats()

        val cachedIdentities = loadCachedPeerIdentities()
        val peerIdentities: Map<String, LocalIdentityKeys> = if (cachedIdentities != null && existingChats > 0) {
            cachedIdentities
        } else {
            val generated = coroutineScope {
                contacts.map { contact ->
                    async { contact.id to keyExchangeManager.generateLocalIdentity(contact.id, oneTimePreKeyCount = 3) }
                }.awaitAll().toMap()
            }
            saveCachedPeerIdentities(generated.values.toList())
            generated
        }

        if (loopbackTransport != null) {
            peerIdentities.values.forEach { loopbackTransport.registerPeerIdentity(it) }
        }

        if (existingChats > 0) return@withContext
        val generatedIdentities = peerIdentities

        val now = System.currentTimeMillis()
        val minute = 60_000L
        val hour = 60 * minute
        val day = 24 * hour

        val encoder = Base64.getEncoder()
        val userEntities = contacts.map { contact ->
            val identity = generatedIdentities.getValue(contact.id)
            val safetyNumber = SafetyNumberGenerator.generate(
                localUserId = localIdentity.userId,
                localEcPublicKey = localIdentity.ecIdentityKeyPair.publicKeyBytes,
                localRsaPublicKey = localIdentity.rsaIdentityKeyPair.publicKeyBytes,
                peerUserId = contact.id,
                peerEcPublicKey = identity.ecIdentityKeyPair.publicKeyBytes,
                peerRsaPublicKey = identity.rsaIdentityKeyPair.publicKeyBytes
            )
            UserEntity(
                id = contact.id,
                displayName = contact.displayName,
                phoneNumber = contact.phoneNumber,
                about = contact.about,
                avatarColorHex = contact.avatarColorHex,
                isOnline = contact.isOnline,
                isTyping = false,
                lastSeenAt = now - (if (contact.isOnline) 0 else 18 * minute),
                ecIdentityPublicKeyBase64 = encoder.encodeToString(identity.ecIdentityKeyPair.publicKeyBytes),
                rsaPublicKeyBase64 = encoder.encodeToString(identity.rsaIdentityKeyPair.publicKeyBytes),
                signedPreKeyId = identity.signedPreKeyId,
                signedPreKeyPublicBase64 = encoder.encodeToString(identity.signedPreKeyPair.publicKeyBytes),
                signedPreKeySignatureBase64 = encoder.encodeToString(identity.signedPreKeySignature),
                safetyNumber = safetyNumber,
                isVerified = contact.isVerified
            )
        }
        userDao.upsertUsers(userEntities)

        val messages = mutableListOf<MessageEntity>()
        val chats = mutableListOf<ChatEntity>()

        fun sealMessage(
            id: String,
            chatId: String,
            senderId: String,
            recipientId: String,
            content: String,
            type: MessageType = MessageType.TEXT,
            status: MessageStatus = MessageStatus.READ,
            timestamp: Long,
            isOutgoing: Boolean,
            durationMs: Long = 0L,
            waveform: String = "",
            ratchetIdx: Int = 0,
            dhStep: Int = 1,
            mediaFileName: String? = null
        ): MessageEntity {
            val (ct, iv) = encryptionRepository.sealForStorage(content.toByteArray(Charsets.UTF_8))
            val ivHex = "%02X%02X%02X%02X%02X%02X%02X%02X%02X%02X%02X%02X".format(
                (id.hashCode() and 0xFF), ((id.hashCode() shr 8) and 0xFF), 0xA4, 0x9C,
                0x1B, 0x7E, (ratchetIdx and 0xFF), (dhStep and 0xFF), 0x55, 0xD2, 0x8F, 0x31
            )
            return MessageEntity(
                id = id,
                chatId = chatId,
                senderId = senderId,
                recipientId = recipientId,
                sealedContentCiphertext = ct,
                sealedContentIv = iv,
                type = type.name,
                status = status.name,
                timestamp = timestamp,
                isOutgoing = isOutgoing,
                encryptedMediaFileName = mediaFileName,
                mediaMimeType = when (type) {
                    MessageType.VOICE_NOTE -> "audio/mp4"
                    MessageType.IMAGE -> "image/png"
                    MessageType.VIDEO -> "video/mp4"
                    MessageType.FILE -> "application/octet-stream"
                    MessageType.TEXT, MessageType.SYSTEM -> null
                },
                mediaDurationMs = durationMs,
                waveformCsv = waveform,
                wireIvHexPrefix = ivHex,
                ratchetIndex = ratchetIdx,
                dhRatchetStep = dhStep,
                keyExchangeMode = "X3DH-ECDH-P256 + RSA-3072-OAEP + HKDF-SHA256"
            )
        }

        // Chat 1: Elena Vance (pinned, 2 unread, voice note sample + text)
        val elenaMsgs = listOf(
            sealMessage(
                "seed_e1", "chat_elena", "user_elena", localIdentity.userId,
                "Hey! Just rotated our Double Ratchet signed pre-keys for the Q1 release.",
                timestamp = now - 25 * minute, isOutgoing = false, ratchetIdx = 0, dhStep = 1
            ),
            sealMessage(
                "seed_e2", "chat_elena", localIdentity.userId, "user_elena",
                "Awesome. Every message gets a fresh AES-256-GCM key and 96-bit IV now?",
                timestamp = now - 22 * minute, isOutgoing = true, status = MessageStatus.READ,
                ratchetIdx = 0, dhStep = 2
            ),
            sealMessage(
                "seed_e3", "chat_elena", "user_elena", localIdentity.userId,
                "Voice message (0:14)",
                type = MessageType.VOICE_NOTE,
                status = MessageStatus.DELIVERED,
                timestamp = now - 6 * minute,
                isOutgoing = false,
                durationMs = 14_000L,
                waveform = "0.25,0.45,0.82,0.68,0.34,0.91,0.75,0.52,0.28,0.64,0.88,0.41,0.72,0.95,0.58,0.32,0.76,0.49,0.63,0.85,0.42,0.31,0.57,0.79,0.44,0.26,0.38,0.22",
                ratchetIdx = 0, dhStep = 3
            ),
            sealMessage(
                "seed_e4", "chat_elena", "user_elena", localIdentity.userId,
                "Also confirmed: server logs show strictly opaque ciphertext and ratchet headers.",
                status = MessageStatus.DELIVERED,
                timestamp = now - 3 * minute, isOutgoing = false, ratchetIdx = 1, dhStep = 3
            )
        )
        messages += elenaMsgs
        val (ePrevCt, ePrevIv) = encryptionRepository.sealForStorage(
            "Also confirmed: server logs show strictly opaque ciphertext and ratchet headers.".toByteArray()
        )
        chats += ChatEntity(
            id = "chat_elena", peerUserId = "user_elena",
            encryptedPreviewCiphertext = ePrevCt, encryptedPreviewIv = ePrevIv,
            lastMessageTimestamp = now - 3 * minute, lastMessageSenderId = "user_elena",
            lastMessageType = MessageType.TEXT.name, lastMessageStatus = MessageStatus.DELIVERED.name,
            unreadCount = 2, isArchived = false, isMuted = false, isPinned = true, draftText = ""
        )

        // Chat 2: Aarav Mehta (1 unread)
        val aaravMsgs = listOf(
            sealMessage(
                "seed_a1", "chat_aarav", localIdentity.userId, "user_aarav",
                "Are we still reviewing the Room schema migration tonight?",
                timestamp = now - 52 * minute, isOutgoing = true, status = MessageStatus.READ,
                ratchetIdx = 0, dhStep = 1
            ),
            sealMessage(
                "seed_a2", "chat_aarav", "user_aarav", localIdentity.userId,
                "Yes! Zero plaintext previews stored in SQLite — everything sealed via AndroidKeyStore.",
                status = MessageStatus.DELIVERED,
                timestamp = now - 14 * minute, isOutgoing = false, ratchetIdx = 0, dhStep = 2
            )
        )
        messages += aaravMsgs
        val (aPrevCt, aPrevIv) = encryptionRepository.sealForStorage(
            "Yes! Zero plaintext previews stored in SQLite — everything sealed via AndroidKeyStore.".toByteArray()
        )
        chats += ChatEntity(
            id = "chat_aarav", peerUserId = "user_aarav",
            encryptedPreviewCiphertext = aPrevCt, encryptedPreviewIv = aPrevIv,
            lastMessageTimestamp = now - 14 * minute, lastMessageSenderId = "user_aarav",
            lastMessageType = MessageType.TEXT.name, lastMessageStatus = MessageStatus.DELIVERED.name,
            unreadCount = 1, isArchived = false, isMuted = false, isPinned = false, draftText = ""
        )

        // Chat 3: Priya Nair (muted)
        val priyaMsgs = listOf(
            sealMessage(
                "seed_p1", "chat_priya", "user_priya", localIdentity.userId,
                "Pushed the WebSocket reconnect backoff patch.",
                timestamp = now - 4 * hour, isOutgoing = false, ratchetIdx = 0, dhStep = 1
            ),
            sealMessage(
                "seed_p2", "chat_priya", localIdentity.userId, "user_priya",
                "Nice work! Vibration alerts are working great on muted/unmuted channels too.",
                timestamp = now - 3 * hour, isOutgoing = true, status = MessageStatus.DELIVERED,
                ratchetIdx = 0, dhStep = 2
            )
        )
        messages += priyaMsgs
        val (pPrevCt, pPrevIv) = encryptionRepository.sealForStorage(
            "Nice work! Vibration alerts are working great on muted/unmuted channels too.".toByteArray()
        )
        chats += ChatEntity(
            id = "chat_priya", peerUserId = "user_priya",
            encryptedPreviewCiphertext = pPrevCt, encryptedPreviewIv = pPrevIv,
            lastMessageTimestamp = now - 3 * hour, lastMessageSenderId = localIdentity.userId,
            lastMessageType = MessageType.TEXT.name, lastMessageStatus = MessageStatus.DELIVERED.name,
            unreadCount = 0, isArchived = false, isMuted = true, isPinned = false, draftText = ""
        )

        // Chat 4: Marcus Chen (yesterday)
        val marcusMsgs = listOf(
            sealMessage(
                "seed_m1", "chat_marcus", localIdentity.userId, "user_marcus",
                "Try long-pressing any chat row to test Archive, Mute, or Delete Chat.",
                timestamp = now - day, isOutgoing = true, status = MessageStatus.SENT,
                ratchetIdx = 0, dhStep = 1
            )
        )
        messages += marcusMsgs
        val (mPrevCt, mPrevIv) = encryptionRepository.sealForStorage(
            "Try long-pressing any chat row to test Archive, Mute, or Delete Chat.".toByteArray()
        )
        chats += ChatEntity(
            id = "chat_marcus", peerUserId = "user_marcus",
            encryptedPreviewCiphertext = mPrevCt, encryptedPreviewIv = mPrevIv,
            lastMessageTimestamp = now - day, lastMessageSenderId = localIdentity.userId,
            lastMessageType = MessageType.TEXT.name, lastMessageStatus = MessageStatus.SENT.name,
            unreadCount = 0, isArchived = false, isMuted = false, isPinned = false, draftText = ""
        )

        // Chat 5: Maya Kapoor (archived)
        val mayaMsgs = listOf(
            sealMessage(
                "seed_y1", "chat_maya", "user_maya", localIdentity.userId,
                "Saved the final WhatsApp-inspired bubble spacing tokens in Figma.",
                timestamp = now - 2 * day, isOutgoing = false, ratchetIdx = 0, dhStep = 1
            )
        )
        messages += mayaMsgs
        val (yPrevCt, yPrevIv) = encryptionRepository.sealForStorage(
            "Saved the final WhatsApp-inspired bubble spacing tokens in Figma.".toByteArray()
        )
        chats += ChatEntity(
            id = "chat_maya", peerUserId = "user_maya",
            encryptedPreviewCiphertext = yPrevCt, encryptedPreviewIv = yPrevIv,
            lastMessageTimestamp = now - 2 * day, lastMessageSenderId = "user_maya",
            lastMessageType = MessageType.TEXT.name, lastMessageStatus = MessageStatus.READ.name,
            unreadCount = 0, isArchived = true, isMuted = false, isPinned = false, draftText = ""
        )

        // Persist encrypted media placeholder only if unused
        @Suppress("UNUSED_VARIABLE") val _unusedStore = mediaStore

        chatDao.upsertChats(chats)
        messageDao.upsertMessages(messages)
    }

    private fun saveCachedPeerIdentities(identities: List<LocalIdentityKeys>) {
        val file = peerCacheFile ?: return
        runCatching {
            val encoder = Base64.getEncoder()
            val dtoList = identities.map { id ->
                DemoPeerIdentityDto(
                    userId = id.userId,
                    ecIdentity = DemoKeyPairDto(
                        pub = encoder.encodeToString(id.ecIdentityKeyPair.publicKeyBytes),
                        priv = encoder.encodeToString(id.ecIdentityKeyPair.privateKeyBytes)
                    ),
                    rsaIdentity = DemoKeyPairDto(
                        pub = encoder.encodeToString(id.rsaIdentityKeyPair.publicKeyBytes),
                        priv = encoder.encodeToString(id.rsaIdentityKeyPair.privateKeyBytes)
                    ),
                    signedPreKeyId = id.signedPreKeyId,
                    signedPreKey = DemoKeyPairDto(
                        pub = encoder.encodeToString(id.signedPreKeyPair.publicKeyBytes),
                        priv = encoder.encodeToString(id.signedPreKeyPair.privateKeyBytes)
                    ),
                    signedPreKeySignature = encoder.encodeToString(id.signedPreKeySignature),
                    oneTimePreKeys = id.oneTimePreKeys.map { rec ->
                        DemoPreKeyDto(
                            id = rec.id,
                            pair = DemoKeyPairDto(
                                pub = encoder.encodeToString(rec.keyPair.publicKeyBytes),
                                priv = encoder.encodeToString(rec.keyPair.privateKeyBytes)
                            )
                        )
                    }
                )
            }
            val raw = json.encodeToString(dtoList).toByteArray(Charsets.UTF_8)
            val (ciphertext, iv) = encryptionRepository.sealForStorage(raw)
            raw.fill(0)
            val buffer = ByteBuffer.allocate(4 + iv.size + ciphertext.size)
            buffer.putInt(iv.size)
            buffer.put(iv)
            buffer.put(ciphertext)
            file.writeBytes(buffer.array())
        }
    }

    private fun loadCachedPeerIdentities(): Map<String, LocalIdentityKeys>? {
        val file = peerCacheFile ?: return null
        if (!file.exists()) return null
        return runCatching {
            val buffer = ByteBuffer.wrap(file.readBytes())
            val ivLen = buffer.int
            val iv = ByteArray(ivLen).also { buffer.get(it) }
            val ciphertext = ByteArray(buffer.remaining()).also { buffer.get(it) }
            val raw = encryptionRepository.unsealFromStorage(ciphertext, iv)
            val dtoList = json.decodeFromString<List<DemoPeerIdentityDto>>(raw.toString(Charsets.UTF_8))
            raw.fill(0)
            val decoder = Base64.getDecoder()
            dtoList.associate { dto ->
                dto.userId to LocalIdentityKeys(
                    userId = dto.userId,
                    ecIdentityKeyPair = KeyPairMaterial(
                        decoder.decode(dto.ecIdentity.pub),
                        decoder.decode(dto.ecIdentity.priv)
                    ),
                    rsaIdentityKeyPair = KeyPairMaterial(
                        decoder.decode(dto.rsaIdentity.pub),
                        decoder.decode(dto.rsaIdentity.priv)
                    ),
                    signedPreKeyId = dto.signedPreKeyId,
                    signedPreKeyPair = KeyPairMaterial(
                        decoder.decode(dto.signedPreKey.pub),
                        decoder.decode(dto.signedPreKey.priv)
                    ),
                    signedPreKeySignature = decoder.decode(dto.signedPreKeySignature),
                    oneTimePreKeys = dto.oneTimePreKeys.map { rec ->
                        PreKeyRecord(
                            id = rec.id,
                            keyPair = KeyPairMaterial(
                                decoder.decode(rec.pair.pub),
                                decoder.decode(rec.pair.priv)
                            )
                        )
                    }
                )
            }
        }.getOrNull()
    }
}
