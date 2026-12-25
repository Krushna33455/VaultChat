package com.vaultchat.app.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.vaultchat.app.di.AppContainer
import com.vaultchat.app.di.VaultChatViewModelFactory
import com.vaultchat.app.ui.chat.ChatScreen
import com.vaultchat.app.ui.chat.ChatViewModel
import com.vaultchat.app.ui.home.HomeScreen
import com.vaultchat.app.ui.home.HomeViewModel

object VaultChatRoutes {
    const val HOME = "home"
    const val CHAT = "chat/{chatId}"

    fun chatRoute(chatId: String): String = "chat/$chatId"
}

@Composable
fun VaultChatNavHost(
    container: AppContainer,
    initialChatId: String? = null,
    incomingInviteLink: String? = null,
    onInviteLinkConsumed: () -> Unit = {}
) {
    val navController = rememberNavController()

    LaunchedEffect(initialChatId) {
        if (!initialChatId.isNullOrBlank()) {
            navController.navigate(VaultChatRoutes.chatRoute(initialChatId)) {
                launchSingleTop = true
            }
        }
    }

    NavHost(
        navController = navController,
        startDestination = VaultChatRoutes.HOME
    ) {
        composable(VaultChatRoutes.HOME) {
            val homeViewModel: HomeViewModel = viewModel(
                factory = VaultChatViewModelFactory.forHome(container)
            )
            HomeScreen(
                viewModel = homeViewModel,
                incomingInviteLink = incomingInviteLink,
                onInviteLinkConsumed = onInviteLinkConsumed,
                onOpenChat = { chatId ->
                    navController.navigate(VaultChatRoutes.chatRoute(chatId))
                }
            )
        }

        composable(
            route = VaultChatRoutes.CHAT,
            arguments = listOf(navArgument("chatId") { type = NavType.StringType })
        ) { backStackEntry ->
            val chatId = backStackEntry.arguments?.getString("chatId") ?: return@composable
            val chatViewModel: ChatViewModel = viewModel(
                key = "chat_vm_$chatId",
                factory = VaultChatViewModelFactory.forChat(container, chatId)
            )
            ChatScreen(
                viewModel = chatViewModel,
                onNavigateBack = { navController.popBackStack() }
            )
        }
    }
}
