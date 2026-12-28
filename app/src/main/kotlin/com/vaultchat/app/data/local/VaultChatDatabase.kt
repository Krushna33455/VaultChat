package com.vaultchat.app.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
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
    version = 4,
    exportSchema = true
)
abstract class VaultChatDatabase : RoomDatabase() {
    abstract fun userDao(): UserDao
    abstract fun chatDao(): ChatDao
    abstract fun messageDao(): MessageDao
    abstract fun cryptoSessionDao(): CryptoSessionDao

    companion object {
        const val DATABASE_NAME = "vaultchat_encrypted.db"

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN transferId TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE messages ADD COLUMN originalFileName TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE messages ADD COLUMN fileSizeBytes INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN sha256Hex TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE messages ADD COLUMN isFileDelivered INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN transferState TEXT NOT NULL DEFAULT 'NONE'")
                db.execSQL("ALTER TABLE messages ADD COLUMN bytesTransferred INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN lastVerifiedChunk INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN totalChunks INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN isDeleted INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN deletedByPeer INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE users ADD COLUMN username TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE users ADD COLUMN hashId TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE users ADD COLUMN customName TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE users ADD COLUMN inboxTopic TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE users ADD COLUMN isPermanentContact INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN expiresAtMs INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN isSystemMessage INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN senderDisplayName TEXT NOT NULL DEFAULT ''")
            }
        }

        fun create(context: Context): VaultChatDatabase {
            return Room.databaseBuilder(
                context.applicationContext,
                VaultChatDatabase::class.java,
                DATABASE_NAME
            )
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                .fallbackToDestructiveMigration(dropAllTables = true)
                .build()
        }
    }
}
