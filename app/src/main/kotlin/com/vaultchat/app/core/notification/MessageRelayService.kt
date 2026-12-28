package com.vaultchat.app.core.notification

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.vaultchat.app.MainActivity
import com.vaultchat.app.R
import com.vaultchat.app.VaultChatApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Persistent foreground service that keeps VaultChat's encrypted WebSocket relay connected
 * in the background so incoming messages, receipts, delete commands, and P2P file offers
 * arrive even when the app UI is closed or the screen is off — without requiring FCM.
 *
 * Uses `remoteMessaging` foreground service type on Android 14+ (no short dataSync timeout).
 */
class MessageRelayService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watchdogJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        NotificationChannels.createAll(this)
        // Clear any cached legacy notification instance so SystemUI renders the updated icon immediately
        runCatching { NotificationManagerCompat.from(this).cancel(LEGACY_NOTIFICATION_ID) }
        promoteToForeground()
        acquireBriefWakeLock()
        startRelayAndWatchdog()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        promoteToForeground()
        startRelayAndWatchdog()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        watchdogJob?.cancel()
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    private fun promoteToForeground() {
        val notification = buildSilentStatusNotification()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
        } else {
            0
        }
        runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
        }
    }

    private fun startRelayAndWatchdog() {
        if (watchdogJob?.isActive == true) return
        val app = application as? VaultChatApplication ?: return
        val container = app.container

        watchdogJob = scope.launch {
            runCatching { container.chatRepository.ensureInitialized() }
            while (isActive) {
                runCatching {
                    val ownerInbox = container.identitySeedManager.getOrCreateProfile().inboxTopic
                    container.inviteRelayClient.ensureSubscribed(ownerInbox, subscribePresence = false)
                    val rooms = container.inviteLinkManager.getAllRooms()
                    rooms.forEach { room ->
                        if (!room.isTerminated && !room.isRemoved) {
                            container.inviteRelayClient.ensureSubscribed(room.topic)
                        }
                    }
                    container.inviteRelayClient.ensureAllAlive()
                    container.chatRepository.purgeExpiredMessagesAndRooms()
                }
                delay(WATCHDOG_INTERVAL_MS)
            }
        }
    }

    private fun buildSilentStatusNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, NotificationChannels.CHANNEL_RELAY_ID)
            .setSmallIcon(R.drawable.ic_vault_notification_v2)
            .setColor(ContextCompat.getColor(this, R.color.vault_teal_primary))
            .setContentTitle("VaultChat active")
            .setContentText("Listening for end-to-end encrypted messages")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setContentIntent(pendingIntent)
            .build()
    }

    private fun acquireBriefWakeLock() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vaultchat:relay_init").apply {
                setReferenceCounted(false)
                acquire(5_000L)
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    companion object {
        private const val LEGACY_NOTIFICATION_ID = 4201
        private const val NOTIFICATION_ID = 4202
        private const val WATCHDOG_INTERVAL_MS = 30_000L

        fun start(context: Context) {
            runCatching {
                val intent = Intent(context.applicationContext, MessageRelayService::class.java)
                ContextCompat.startForegroundService(context.applicationContext, intent)
            }
        }
    }
}
