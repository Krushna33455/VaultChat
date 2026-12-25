package com.vaultchat.app.core.notification

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.vaultchat.app.VaultChatApplication
import com.vaultchat.app.data.remote.dto.EncryptedMessageEnvelopeDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

/**
 * Firebase Cloud Messaging service receiving zero-knowledge encrypted push payloads.
 * The FCM payload contains ONLY ciphertext and ratchet metadata; decryption happens
 * on-device inside [com.vaultchat.app.domain.repository.ChatRepository.processIncomingEnvelope].
 */
class VaultChatMessagingService : FirebaseMessagingService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        // Register refreshed FCM token with the authenticated VaultChat backend
        serviceScope.launch {
            val container = (application as? VaultChatApplication)?.container ?: return@launch
            runCatching {
                container.registerPushToken(token)
            }
        }
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        super.onMessageReceived(remoteMessage)
        val encryptedEnvelopeJson = remoteMessage.data["envelope"] ?: return
        val container = (application as? VaultChatApplication)?.container ?: return

        serviceScope.launch {
            runCatching {
                val envelope = json.decodeFromString<EncryptedMessageEnvelopeDto>(encryptedEnvelopeJson)
                container.chatRepository.processIncomingEnvelope(
                    envelope = envelope,
                    notifyUser = true
                )
            }
        }
    }
}
