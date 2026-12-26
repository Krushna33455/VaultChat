package com.vaultchat.app.data.mapper

import com.vaultchat.app.data.local.dao.ChatWithPeer
import com.vaultchat.app.data.local.entity.MessageEntity
import com.vaultchat.app.data.local.entity.UserEntity
import com.vaultchat.app.domain.model.Chat
import com.vaultchat.app.domain.model.FileTransferState
import com.vaultchat.app.domain.model.Message
import com.vaultchat.app.domain.model.MessageStatus
import com.vaultchat.app.domain.model.MessageType
import com.vaultchat.app.domain.model.User

fun UserEntity.toDomain(): User = User(
    id = id,
    displayName = displayName,
    phoneNumber = phoneNumber,
    about = about,
    avatarColorHex = avatarColorHex,
    isOnline = isOnline,
    isTyping = isTyping,
    lastSeenAt = lastSeenAt,
    ecIdentityPublicKeyBase64 = ecIdentityPublicKeyBase64,
    rsaPublicKeyBase64 = rsaPublicKeyBase64,
    signedPreKeyId = signedPreKeyId,
    signedPreKeyPublicBase64 = signedPreKeyPublicBase64,
    signedPreKeySignatureBase64 = signedPreKeySignatureBase64,
    safetyNumber = safetyNumber,
    isVerified = isVerified,
    username = username,
    hashId = hashId,
    customName = customName,
    inboxTopic = inboxTopic,
    isPermanentContact = isPermanentContact
)

fun User.toEntity(): UserEntity = UserEntity(
    id = id,
    displayName = displayName,
    phoneNumber = phoneNumber,
    about = about,
    avatarColorHex = avatarColorHex,
    isOnline = isOnline,
    isTyping = isTyping,
    lastSeenAt = lastSeenAt,
    ecIdentityPublicKeyBase64 = ecIdentityPublicKeyBase64,
    rsaPublicKeyBase64 = rsaPublicKeyBase64,
    signedPreKeyId = signedPreKeyId,
    signedPreKeyPublicBase64 = signedPreKeyPublicBase64,
    signedPreKeySignatureBase64 = signedPreKeySignatureBase64,
    safetyNumber = safetyNumber,
    isVerified = isVerified,
    username = username,
    hashId = hashId,
    customName = customName,
    inboxTopic = inboxTopic,
    isPermanentContact = isPermanentContact
)

fun ChatWithPeer.toDomain(
    decryptedPreview: String,
    messageCount: Int = if (decryptedPreview.isNotEmpty()) 1 else 0
): Chat = Chat(
    id = chat.id,
    peerUser = peer.toDomain(),
    lastMessagePreview = decryptedPreview,
    lastMessageTimestamp = chat.lastMessageTimestamp,
    lastMessageSenderId = chat.lastMessageSenderId,
    lastMessageType = chat.lastMessageType?.let { runCatching { MessageType.valueOf(it) }.getOrNull() },
    lastMessageStatus = chat.lastMessageStatus?.let { runCatching { MessageStatus.valueOf(it) }.getOrNull() },
    unreadCount = chat.unreadCount,
    isArchived = chat.isArchived,
    isMuted = chat.isMuted,
    isPinned = chat.isPinned,
    draftText = chat.draftText,
    messageCount = messageCount
)

fun MessageEntity.toDomain(
    decryptedContent: String,
    resolvedMediaPath: String?
): Message = Message(
    id = id,
    chatId = chatId,
    senderId = senderId,
    recipientId = recipientId,
    content = decryptedContent,
    type = runCatching { MessageType.valueOf(type) }.getOrDefault(MessageType.TEXT),
    status = runCatching { MessageStatus.valueOf(status) }.getOrDefault(MessageStatus.SENT),
    timestamp = timestamp,
    isOutgoing = isOutgoing,
    mediaPath = resolvedMediaPath,
    mediaMimeType = mediaMimeType,
    mediaDurationMs = mediaDurationMs,
    waveformSamples = waveformCsv
        .split(",")
        .mapNotNull { it.trim().toFloatOrNull() },
    ivPreviewHex = wireIvHexPrefix,
    ratchetIndex = ratchetIndex,
    dhRatchetStep = dhRatchetStep,
    keyExchangeMode = keyExchangeMode,
    transferId = transferId,
    originalFileName = originalFileName,
    fileSizeBytes = fileSizeBytes,
    sha256Hex = sha256Hex,
    isFileDelivered = isFileDelivered,
    transferState = runCatching { FileTransferState.valueOf(transferState) }
        .getOrDefault(FileTransferState.NONE),
    bytesTransferred = bytesTransferred,
    lastVerifiedChunk = lastVerifiedChunk,
    totalChunks = totalChunks,
    isDeleted = isDeleted,
    deletedByPeer = deletedByPeer,
    expiresAtMs = expiresAtMs,
    isSystemMessage = isSystemMessage,
    senderDisplayName = senderDisplayName
)
