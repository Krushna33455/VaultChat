package com.vaultchat.app.domain.repository

import com.vaultchat.app.core.crypto.PublicPreKeyBundle
import com.vaultchat.app.domain.model.User
import kotlinx.coroutines.flow.Flow

interface UserRepository {
    fun observeContacts(): Flow<List<User>>
    fun observeUser(userId: String): Flow<User?>
    suspend fun getUserById(userId: String): User?
    suspend fun getPreKeyBundle(userId: String): PublicPreKeyBundle
    suspend fun setUserVerified(userId: String, verified: Boolean)
    suspend fun setTypingStatus(userId: String, isTyping: Boolean)
    suspend fun setPresence(userId: String, isOnline: Boolean, lastSeenAt: Long)
}
