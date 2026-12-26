package com.vaultchat.app.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "users")
data class UserEntity(
    @PrimaryKey val id: String,
    val displayName: String,
    val phoneNumber: String,
    val about: String,
    val avatarColorHex: Long,
    val isOnline: Boolean,
    val isTyping: Boolean,
    val lastSeenAt: Long,
    val ecIdentityPublicKeyBase64: String,
    val rsaPublicKeyBase64: String,
    val signedPreKeyId: Int,
    val signedPreKeyPublicBase64: String,
    val signedPreKeySignatureBase64: String,
    val safetyNumber: String,
    val isVerified: Boolean,
    val username: String = "",
    val hashId: String = "",
    val customName: String = "",
    val inboxTopic: String = "",
    val isPermanentContact: Boolean = false
)
