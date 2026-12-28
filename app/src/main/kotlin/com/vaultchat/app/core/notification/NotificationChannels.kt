package com.vaultchat.app.core.notification

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.RingtoneManager
import androidx.core.app.NotificationCompat
import com.vaultchat.app.R

/**
 * Configures high-priority notification channels with system-level vibration enabled
 * by default so incoming encrypted messages alert users even when the screen is off.
 */
object NotificationChannels {
    const val CHANNEL_MESSAGES_ID = "vaultchat_messages"
    const val CHANNEL_CALLS_ID = "vaultchat_calls"
    const val CHANNEL_INCOMING_CALLS_ID = "vaultchat_incoming_calls_v2"
    const val CHANNEL_SECURITY_ID = "vaultchat_security"
    const val CHANNEL_RELAY_ID = "vaultchat_relay"

    /**
     * Distinct double-pulse WhatsApp-style vibration pattern: delay 0ms, buzz 250ms, pause 120ms, buzz 250ms.
     */
    val DEFAULT_VIBRATION_PATTERN = longArrayOf(0L, 250L, 120L, 250L)

    fun createAll(context: Context) {
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return

            val ringtoneUri = runCatching {
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            }.getOrNull()
            val audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            val messageChannel = NotificationChannel(
                CHANNEL_MESSAGES_ID,
                context.getString(R.string.notification_channel_messages_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.notification_channel_messages_description)
                enableVibration(true)
                vibrationPattern = DEFAULT_VIBRATION_PATTERN
                enableLights(true)
                lightColor = 0xFF25D366.toInt()
                if (ringtoneUri != null) {
                    setSound(ringtoneUri, audioAttributes)
                }
                lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE
                setShowBadge(true)
            }

            val securityChannel = NotificationChannel(
                CHANNEL_SECURITY_ID,
                context.getString(R.string.notification_channel_security_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = context.getString(R.string.notification_channel_security_description)
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 180L, 80L, 180L)
                lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
            }

            val relayChannel = NotificationChannel(
                CHANNEL_RELAY_ID,
                "Background Message Relay",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Keeps end-to-end encrypted messaging connected when the app is closed."
                setShowBadge(false)
                enableVibration(false)
                enableLights(false)
                setSound(null, null)
                lockscreenVisibility = NotificationCompat.VISIBILITY_SECRET
            }

            val callsChannel = NotificationChannel(
                CHANNEL_CALLS_ID,
                "Encrypted Calls",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Alerts for incoming direct P2P encrypted voice and video calls."
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 600L, 500L, 600L)
                enableLights(true)
                lightColor = 0xFF25D366.toInt()
                lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE
                setShowBadge(false)
            }

            val incomingCallsChannel = NotificationChannel(
                CHANNEL_INCOMING_CALLS_ID,
                "Incoming Calls",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Heads-up popup and full-screen alerts for incoming encrypted voice and video calls."
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 600L, 500L, 600L)
                enableLights(true)
                lightColor = 0xFF25D366.toInt()
                // VaultCallManager plays the looping ringtone respecting ring/vibrate/silent & Volume Down
                setSound(null, null)
                lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE
                setShowBadge(false)
            }

            manager.createNotificationChannel(messageChannel)
            manager.createNotificationChannel(callsChannel)
            manager.createNotificationChannel(incomingCallsChannel)
            manager.createNotificationChannel(securityChannel)
            manager.createNotificationChannel(relayChannel)
        }
    }
}
