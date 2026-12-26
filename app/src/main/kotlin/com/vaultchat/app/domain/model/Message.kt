package com.vaultchat.app.domain.model

enum class MessageType {
    TEXT,
    IMAGE,
    VIDEO,
    VOICE_NOTE,
    FILE,
    SYSTEM
}

enum class MessageStatus {
    SENDING,
    SENT,
    DELIVERED,
    READ,
    FAILED
}

enum class FileTransferState {
    NONE,
    PENDING,
    WAITING_FOR_PEER,
    TRANSFERRING,
    DELIVERED,
    FAILED,
    DELETED_LOCAL,
    CACHE_EXPIRED
}

data class Message(
    val id: String,
    val chatId: String,
    val senderId: String,
    val recipientId: String,
    val content: String,
    val type: MessageType,
    val status: MessageStatus,
    val timestamp: Long,
    val isOutgoing: Boolean,
    val mediaPath: String? = null,
    val mediaMimeType: String? = null,
    val mediaDurationMs: Long = 0L,
    val waveformSamples: List<Float> = emptyList(),
    val ivPreviewHex: String = "",
    val ratchetIndex: Int = 0,
    val dhRatchetStep: Int = 0,
    val keyExchangeMode: String = "X3DH-ECDH-P256 + RSA-3072-OAEP + HKDF-SHA256",
    // Direct P2P file transfer metadata
    val transferId: String? = null,
    val originalFileName: String? = null,
    val fileSizeBytes: Long = 0L,
    val sha256Hex: String? = null,
    val isFileDelivered: Boolean = false,
    val transferState: FileTransferState = FileTransferState.NONE,
    val bytesTransferred: Long = 0L,
    val lastVerifiedChunk: Int = 0,
    val totalChunks: Int = 0,
    // WhatsApp-style deletion state
    val isDeleted: Boolean = false,
    val deletedByPeer: Boolean = false,
    // Disappearing messages & group sender attribution
    val expiresAtMs: Long = 0L,
    val isSystemMessage: Boolean = false,
    val senderDisplayName: String = ""
)

data class ReplyQuote(
    val messageId: String,
    val authorName: String,
    val snippet: String,
    val isSelf: Boolean = false
)

/**
 * Encodes/decodes WhatsApp-style quoted reply metadata inside the existing E2EE message body
 * (zero server exposure, zero Room schema migration, backwards compatible with plain text).
 */
object ReplyCodec {
    private const val PREFIX = "\u200B[[VCREPLY|"
    private const val SUFFIX = "]]\n"

    fun snippetFor(message: Message): String {
        if (message.isDeleted) return ""
        return when (message.type) {
            MessageType.IMAGE -> "Photo"
            MessageType.VIDEO -> "Video"
            MessageType.VOICE_NOTE -> "Voice note"
            MessageType.FILE -> message.originalFileName?.ifBlank { null } ?: "File"
            MessageType.TEXT -> parse(message.content).second
            MessageType.SYSTEM -> ""
        }.replace("|", " ").replace("\n", " ").trim().take(90)
    }

    fun buildQuote(target: Message, fallbackPeerName: String): ReplyQuote {
        val author = when {
            target.isOutgoing -> "You"
            target.senderDisplayName.isNotBlank() -> target.senderDisplayName
            fallbackPeerName.isNotBlank() -> fallbackPeerName
            else -> "Contact"
        }
        return ReplyQuote(
            messageId = target.id,
            authorName = author.replace("|", " ").replace("\n", " ").trim().take(32),
            snippet = snippetFor(target),
            isSelf = target.isOutgoing
        )
    }

    fun encode(quote: ReplyQuote, body: String): String {
        val safeId = quote.messageId.replace("|", "").replace("\n", "").take(64)
        val safeAuthor = quote.authorName.replace("|", " ").replace("\n", " ").trim().take(32)
        val safeSnippet = quote.snippet.replace("|", " ").replace("\n", " ").trim().take(90)
        val selfFlag = if (quote.isSelf) "1" else "0"
        return "$PREFIX$safeId|$safeAuthor|$safeSnippet|$selfFlag$SUFFIX$body"
    }

    fun parse(raw: String): Pair<ReplyQuote?, String> {
        if (!raw.startsWith(PREFIX)) return null to raw
        val endIdx = raw.indexOf(SUFFIX, startIndex = PREFIX.length)
        if (endIdx < 0) return null to raw
        val header = raw.substring(PREFIX.length, endIdx)
        val body = raw.substring(endIdx + SUFFIX.length)
        val parts = header.split("|")
        if (parts.size < 3) return null to raw
        val quote = ReplyQuote(
            messageId = parts[0],
            authorName = parts[1].ifBlank { "Contact" },
            snippet = parts[2],
            isSelf = parts.getOrNull(3) == "1"
        )
        return quote to body
    }

    fun stripHeader(raw: String): String = parse(raw).second
}
