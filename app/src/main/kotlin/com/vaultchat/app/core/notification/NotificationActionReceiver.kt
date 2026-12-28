package com.vaultchat.app.core.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import com.vaultchat.app.VaultChatApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Handles inline "Mark as read" and encrypted "Quick Reply" actions from the notification shade.
 */
class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val chatId = intent.getStringExtra(VaultChatNotifier.EXTRA_CHAT_ID) ?: return
        val app = context.applicationContext as? VaultChatApplication ?: return
        val pendingResult = goAsync()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (intent.action) {
                    VaultChatNotifier.ACTION_MARK_READ -> {
                        app.container.chatRepository.markChatRead(chatId)
                        app.container.notifier.cancelChatNotification(chatId)
                    }
                    VaultChatNotifier.ACTION_QUICK_REPLY -> {
                        val replyText = RemoteInput.getResultsFromIntent(intent)
                            ?.getCharSequence(VaultChatNotifier.EXTRA_REPLY_KEY)
                            ?.toString()
                            ?.trim()
                        if (!replyText.isNullOrEmpty()) {
                            app.container.chatRepository.sendTextMessage(chatId, replyText)
                            app.container.chatRepository.markChatRead(chatId)
                            app.container.notifier.cancelChatNotification(chatId)
                        }
                    }
                    VaultChatNotifier.ACTION_DECLINE_CALL -> {
                        app.container.chatRepository.callManager?.declineIncomingCall()
                        app.container.notifier.cancelCallNotification()
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
