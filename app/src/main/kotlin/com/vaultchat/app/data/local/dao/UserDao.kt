package com.vaultchat.app.data.local.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import com.vaultchat.app.data.local.entity.UserEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface UserDao {
    @Query("SELECT * FROM users ORDER BY displayName ASC")
    fun observeAllUsers(): Flow<List<UserEntity>>

    @Query("SELECT * FROM users WHERE id = :userId LIMIT 1")
    fun observeUser(userId: String): Flow<UserEntity?>

    @Query("SELECT * FROM users WHERE id = :userId LIMIT 1")
    suspend fun getUserById(userId: String): UserEntity?

    @Query("SELECT * FROM users")
    suspend fun getAllUsers(): List<UserEntity>

    @Upsert
    suspend fun upsertUser(user: UserEntity)

    @Upsert
    suspend fun upsertUsers(users: List<UserEntity>)

    @Query("UPDATE users SET isTyping = :isTyping WHERE id = :userId")
    suspend fun setTypingStatus(userId: String, isTyping: Boolean)

    @Query("UPDATE users SET isOnline = :isOnline, lastSeenAt = :lastSeenAt WHERE id = :userId")
    suspend fun setPresence(userId: String, isOnline: Boolean, lastSeenAt: Long)

    @Query("UPDATE users SET isVerified = :isVerified WHERE id = :userId")
    suspend fun setVerified(userId: String, isVerified: Boolean)

    @Query("UPDATE users SET customName = :customName WHERE id = :userId")
    suspend fun updateCustomName(userId: String, customName: String)

    @Query("SELECT * FROM users WHERE isPermanentContact = 1")
    suspend fun getPermanentContacts(): List<UserEntity>
}
