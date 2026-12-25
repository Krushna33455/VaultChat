package com.vaultchat.app.data.repository

import com.vaultchat.app.core.crypto.PublicPreKeyBundle
import com.vaultchat.app.data.local.dao.UserDao
import com.vaultchat.app.data.mapper.toDomain
import com.vaultchat.app.domain.model.User
import com.vaultchat.app.domain.repository.UserRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.Base64

class UserRepositoryImpl(
    private val userDao: UserDao
) : UserRepository {

    override fun observeContacts(): Flow<List<User>> =
        userDao.observeAllUsers().map { list -> list.map { it.toDomain() } }

    override fun observeUser(userId: String): Flow<User?> =
        userDao.observeUser(userId).map { it?.toDomain() }

    override suspend fun getUserById(userId: String): User? =
        userDao.getUserById(userId)?.toDomain()

    override suspend fun getPreKeyBundle(userId: String): PublicPreKeyBundle {
        val user = userDao.getUserById(userId)
            ?: error("Contact $userId not found")
        val decoder = Base64.getDecoder()
        return PublicPreKeyBundle(
            userId = user.id,
            ecIdentityPublicKey = decoder.decode(user.ecIdentityPublicKeyBase64),
            rsaPublicKey = decoder.decode(user.rsaPublicKeyBase64),
            signedPreKeyId = user.signedPreKeyId,
            signedPreKeyPublic = decoder.decode(user.signedPreKeyPublicBase64),
            signedPreKeySignature = decoder.decode(user.signedPreKeySignatureBase64)
        )
    }

    override suspend fun setUserVerified(userId: String, verified: Boolean) {
        userDao.setVerified(userId, verified)
    }

    override suspend fun setTypingStatus(userId: String, isTyping: Boolean) {
        userDao.setTypingStatus(userId, isTyping)
    }

    override suspend fun setPresence(userId: String, isOnline: Boolean, lastSeenAt: Long) {
        userDao.setPresence(userId, isOnline, lastSeenAt)
    }
}
