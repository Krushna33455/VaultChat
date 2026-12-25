package com.vaultchat.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.vaultchat.app.data.local.entity.LocalIdentityEntity
import com.vaultchat.app.data.local.entity.RatchetSessionEntity
import com.vaultchat.app.data.local.entity.SkippedKeyEntity

@Dao
interface CryptoSessionDao {
    @Query("SELECT * FROM local_identity LIMIT 1")
    suspend fun getLocalIdentity(): LocalIdentityEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertLocalIdentity(identity: LocalIdentityEntity)

    @Query("SELECT * FROM ratchet_sessions WHERE chatId = :chatId LIMIT 1")
    suspend fun getSession(chatId: String): RatchetSessionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSession(session: RatchetSessionEntity)

    @Query("SELECT * FROM skipped_message_keys WHERE chatId = :chatId")
    suspend fun getSkippedKeysForChat(chatId: String): List<SkippedKeyEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSkippedKeys(keys: List<SkippedKeyEntity>)

    @Query("DELETE FROM skipped_message_keys WHERE chatId = :chatId")
    suspend fun deleteSkippedKeysForChat(chatId: String)

    @Query("DELETE FROM skipped_message_keys WHERE chatId = :chatId AND ephemeralPubBase64 = :ephemeralPubBase64 AND messageNumber = :messageNumber")
    suspend fun deleteSkippedKey(chatId: String, ephemeralPubBase64: String, messageNumber: Int)
}
