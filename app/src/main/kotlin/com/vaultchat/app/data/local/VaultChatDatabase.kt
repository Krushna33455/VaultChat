package com.vaultchat.app.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import com.vaultchat.app.data.local.dao.ChatDao
import com.vaultchat.app.data.local.dao.CryptoSessionDao
import com.vaultchat.app.data.local.dao.MessageDao
import com.vaultchat.app.data.local.dao.UserDao
import com.vaultchat.app.data.local.entity.ChatEntity
import com.vaultchat.app.data.local.entity.LocalIdentityEntity
import com.vaultchat.app.data.local.entity.MessageEntity
import com.vaultchat.app.data.local.entity.RatchetSessionEntity
import com.vaultchat.app.data.local.entity.SkippedKeyEntity
import com.vaultchat.app.data.local.entity.UserEntity

@Database(
    entities = [
        UserEntity::class,
        ChatEntity::class,
        MessageEntity::class,
        RatchetSessionEntity::class,
        SkippedKeyEntity::class,
        LocalIdentityEntity::class
    ],
    version = 1,
    exportSchema = true
)
abstract class VaultChatDatabase : RoomDatabase() {
    abstract fun userDao(): UserDao
    abstract fun chatDao(): ChatDao
    abstract fun messageDao(): MessageDao
    abstract fun cryptoSessionDao(): CryptoSessionDao

    companion object {
        const val DATABASE_NAME = "vaultchat_encrypted.db"

        fun create(context: Context): VaultChatDatabase {
            return Room.databaseBuilder(
                context.applicationContext,
                VaultChatDatabase::class.java,
                DATABASE_NAME
            )
                .fallbackToDestructiveMigration()
                .build()
        }
    }
}
