package com.vaultchat.app.di

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.vaultchat.app.ui.chat.ChatViewModel
import com.vaultchat.app.ui.home.HomeViewModel

object VaultChatViewModelFactory {

    fun forHome(container: AppContainer): ViewModelProvider.Factory =
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return HomeViewModel(
                    chatRepository = container.chatRepository,
                    userRepository = container.userRepository,
                    observeChatsUseCase = container.observeChatsUseCase,
                    deleteChatHistoryUseCase = container.deleteChatHistoryUseCase,
                    toggleArchiveChatUseCase = container.toggleArchiveChatUseCase,
                    toggleMuteChatUseCase = container.toggleMuteChatUseCase
                ) as T
            }
        }

    fun forChat(container: AppContainer, chatId: String): ViewModelProvider.Factory =
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return ChatViewModel(
                    chatId = chatId,
                    chatRepository = container.chatRepository,
                    userRepository = container.userRepository,
                    encryptionRepository = container.encryptionRepository,
                    mediaStore = container.mediaStore,
                    observeMessagesUseCase = container.observeMessagesUseCase,
                    sendMessageUseCase = container.sendMessageUseCase,
                    markChatReadUseCase = container.markChatReadUseCase,
                    toggleMuteChatUseCase = container.toggleMuteChatUseCase,
                    deleteChatHistoryUseCase = container.deleteChatHistoryUseCase
                ) as T
            }
        }
}
