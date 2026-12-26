package com.vaultchat.app.domain.model

data class User(
    val id: String,
    val displayName: String,
    val phoneNumber: String,
    val about: String,
    val avatarColorHex: Long,
    val isOnline: Boolean = false,
    val isTyping: Boolean = false,
    val lastSeenAt: Long = 0L,
    val ecIdentityPublicKeyBase64: String = "",
    val rsaPublicKeyBase64: String = "",
    val signedPreKeyId: Int = 1,
    val signedPreKeyPublicBase64: String = "",
    val signedPreKeySignatureBase64: String = "",
    val safetyNumber: String = "",
    val isVerified: Boolean = false,
    val username: String = "",
    val hashId: String = "",
    val customName: String = "",
    val inboxTopic: String = "",
    val isPermanentContact: Boolean = false
) {
    val shownName: String
        get() = customName.trim().ifEmpty { displayName }

    val initials: String
        get() = shownName
            .trim()
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
            .take(2)
            .joinToString("") { it.first().uppercase() }
            .ifEmpty { "?" }
}
