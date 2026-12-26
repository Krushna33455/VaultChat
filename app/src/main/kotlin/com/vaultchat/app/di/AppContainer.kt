package com.vaultchat.app.di

import android.content.Context
import com.vaultchat.app.BuildConfig
import com.vaultchat.app.core.crypto.AesGcmCipher
import com.vaultchat.app.core.crypto.AndroidKeystoreMasterKeyProvider
import com.vaultchat.app.core.crypto.BlockedUsersManager
import com.vaultchat.app.core.crypto.DoubleRatchetEngine
import com.vaultchat.app.core.crypto.IdentitySeedManager
import com.vaultchat.app.core.crypto.KeyExchangeManager
import com.vaultchat.app.core.crypto.MasterKeyProvider
import com.vaultchat.app.core.invite.InviteLinkManager
import com.vaultchat.app.core.media.AndroidEncryptedMediaStore
import com.vaultchat.app.core.media.EncryptedMediaStore
import com.vaultchat.app.core.notification.MessageAlertNotifier
import com.vaultchat.app.core.notification.VaultChatNotifier
import com.vaultchat.app.core.p2p.P2pFileTransferManager
import com.vaultchat.app.data.local.VaultChatDatabase
import com.vaultchat.app.data.remote.DemoLoopbackTransport
import com.vaultchat.app.data.remote.InviteRelayClient
import com.vaultchat.app.data.remote.MessageTransport
import com.vaultchat.app.data.remote.VaultChatApi
import com.vaultchat.app.data.remote.VaultChatWebSocketClient
import com.vaultchat.app.data.remote.dto.PushTokenRequestDto
import com.vaultchat.app.data.repository.ChatRepositoryImpl
import com.vaultchat.app.data.repository.EncryptionRepositoryImpl
import com.vaultchat.app.data.repository.UserRepositoryImpl
import com.vaultchat.app.data.seed.DemoDataSeeder
import com.vaultchat.app.domain.repository.ChatRepository
import com.vaultchat.app.domain.repository.EncryptionRepository
import com.vaultchat.app.domain.repository.UserRepository
import com.vaultchat.app.domain.usecase.DeleteChatHistoryUseCase
import com.vaultchat.app.domain.usecase.MarkChatReadUseCase
import com.vaultchat.app.domain.usecase.ObserveChatsUseCase
import com.vaultchat.app.domain.usecase.ObserveMessagesUseCase
import com.vaultchat.app.domain.usecase.SendMessageUseCase
import com.vaultchat.app.domain.usecase.ToggleArchiveChatUseCase
import com.vaultchat.app.domain.usecase.ToggleMuteChatUseCase
import kotlinx.serialization.json.Json
import java.io.File

class AppContainer(context: Context) {

    private val appContext = context.applicationContext

    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    // Pass appContext so KeyStore falls back cleanly to private noBackupFilesDir if TEE fails on A17
    val masterKeyProvider: MasterKeyProvider = AndroidKeystoreMasterKeyProvider(appContext)
    val keyExchangeManager: KeyExchangeManager = KeyExchangeManager()
    val aesGcmCipher: AesGcmCipher = AesGcmCipher()
    val doubleRatchetEngine: DoubleRatchetEngine = DoubleRatchetEngine(keyExchangeManager, aesGcmCipher)

    val database: VaultChatDatabase = VaultChatDatabase.create(appContext)
    val mediaStore: EncryptedMediaStore = AndroidEncryptedMediaStore(appContext.filesDir, masterKeyProvider)
    val notifier: MessageAlertNotifier = VaultChatNotifier(appContext)

    val identitySeedManager: IdentitySeedManager = IdentitySeedManager(
        storageFile = File(appContext.noBackupFilesDir, "owner_profile.enc"),
        masterKeyProvider = masterKeyProvider,
        aesGcmCipher = aesGcmCipher,
        json = json
    )
    val blockedUsersManager: BlockedUsersManager = BlockedUsersManager(
        storageFile = File(appContext.noBackupFilesDir, "blocked_users.enc"),
        masterKeyProvider = masterKeyProvider,
        json = json
    )
    val inviteLinkManager: InviteLinkManager = InviteLinkManager(
        storageFile = File(appContext.noBackupFilesDir, "invite_rooms.enc"),
        masterKeyProvider = masterKeyProvider,
        keyExchangeManager = keyExchangeManager,
        aesGcmCipher = aesGcmCipher,
        json = json
    )
    val inviteRelayClient: InviteRelayClient = InviteRelayClient(json = json)

    val api: VaultChatApi = VaultChatApi.create(BuildConfig.API_BASE_URL, json)

    val transport: MessageTransport = if (BuildConfig.USE_DEMO_RELAY) {
        DemoLoopbackTransport(keyExchangeManager, doubleRatchetEngine, json)
    } else {
        VaultChatWebSocketClient(BuildConfig.WS_BASE_URL, json)
    }

    val encryptionRepository: EncryptionRepository = EncryptionRepositoryImpl(
        cryptoSessionDao = database.cryptoSessionDao(),
        userDao = database.userDao(),
        masterKeyProvider = masterKeyProvider,
        keyExchangeManager = keyExchangeManager,
        doubleRatchetEngine = doubleRatchetEngine,
        json = json
    )

    val userRepository: UserRepository = UserRepositoryImpl(database.userDao())

    private val demoSeeder: DemoDataSeeder? = if (BuildConfig.USE_DEMO_RELAY) {
        DemoDataSeeder(
            userDao = database.userDao(),
            chatDao = database.chatDao(),
            messageDao = database.messageDao(),
            encryptionRepository = encryptionRepository,
            mediaStore = mediaStore,
            keyExchangeManager = keyExchangeManager,
            peerCacheFile = File(appContext.noBackupFilesDir, "demo_peers.enc")
        )
    } else {
        null
    }

    val chatRepository: ChatRepository = ChatRepositoryImpl(
        appContext = appContext,
        database = database,
        chatDao = database.chatDao(),
        messageDao = database.messageDao(),
        userDao = database.userDao(),
        encryptionRepository = encryptionRepository,
        userRepository = userRepository,
        mediaStore = mediaStore,
        transport = transport,
        notifier = notifier,
        demoSeeder = demoSeeder,
        inviteLinkManager = inviteLinkManager,
        inviteRelayClient = inviteRelayClient,
        aesGcmCipher = aesGcmCipher,
        identitySeedManager = identitySeedManager,
        blockedUsersManager = blockedUsersManager
    )

    val observeChatsUseCase = ObserveChatsUseCase(chatRepository)
    val observeMessagesUseCase = ObserveMessagesUseCase(chatRepository)
    val sendMessageUseCase = SendMessageUseCase(chatRepository)
    val deleteChatHistoryUseCase = DeleteChatHistoryUseCase(chatRepository)
    val toggleArchiveChatUseCase = ToggleArchiveChatUseCase(chatRepository)
    val toggleMuteChatUseCase = ToggleMuteChatUseCase(chatRepository)
    val markChatReadUseCase = MarkChatReadUseCase(chatRepository)

    suspend fun registerPushToken(token: String) {
        if (BuildConfig.USE_DEMO_RELAY) return
        api.registerPushToken(
            PushTokenRequestDto(
                userId = EncryptionRepository.LOCAL_USER_ID,
                fcmToken = token
            )
        )
    }
}
