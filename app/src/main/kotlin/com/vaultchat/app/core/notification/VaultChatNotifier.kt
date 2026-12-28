package com.vaultchat.app.core.notification

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import com.vaultchat.app.MainActivity
import com.vaultchat.app.R

interface MessageAlertNotifier {
    fun notifyIncomingMessage(
        chatId: String,
        senderName: String,
        previewText: String,
        timestamp: Long,
        unreadCount: Int,
        isMuted: Boolean
    )

    fun cancelChatNotification(chatId: String)

    fun notifyIncomingCall(
        chatId: String,
        callerName: String,
        isVideo: Boolean
    ) {}

    fun cancelCallNotification() {}

    fun notifyMissedCall(
        chatId: String,
        callerName: String,
        isVideo: Boolean,
        timestamp: Long = System.currentTimeMillis()
    ) {}
}

/**
 * Posts WhatsApp-style private MessagingStyle notifications with Mark Read / Quick Reply
 * actions and triggers system-level vibration alerts by default (even when the screen is off).
 */
class VaultChatNotifier(
    private val context: Context
) : MessageAlertNotifier {

    companion object {
        const val EXTRA_CHAT_ID = "extra_chat_id"
        const val EXTRA_REPLY_KEY = "extra_reply_text"
        const val ACTION_MARK_READ = "com.vaultchat.app.ACTION_MARK_READ"
        const val ACTION_QUICK_REPLY = "com.vaultchat.app.ACTION_QUICK_REPLY"
        const val ACTION_OPEN_CALL = "com.vaultchat.app.ACTION_OPEN_CALL"
        const val ACTION_ANSWER_CALL = "com.vaultchat.app.ACTION_ANSWER_CALL"
        const val ACTION_DECLINE_CALL = "com.vaultchat.app.ACTION_DECLINE_CALL"
        private const val CALL_NOTIFICATION_ID = 900100

        /** Updated by MainActivity and VaultChatNavHost so open chats vibrate mildly with no notification. */
        @Volatile
        var isAppInForeground: Boolean = false
        @Volatile
        var activeChatId: String? = null
    }

    override fun notifyIncomingMessage(
        chatId: String,
        senderName: String,
        previewText: String,
        timestamp: Long,
        unreadCount: Int,
        isMuted: Boolean
    ) {
        if (isMuted) return

        // If this exact chat window is open in foreground: mild single vibration ONLY, no notification.
        if (isAppInForeground && activeChatId == chatId) {
            triggerMildForegroundVibration()
            return
        }

        // Ensure channel exists with vibration enabled by default (channel itself vibrates ONCE — no duplicate manual buzz).
        NotificationChannels.createAll(context)

        val hasPostPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        if (!hasPostPermission) return

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_CHAT_ID, chatId)
        }
        val openPendingIntent = PendingIntent.getActivity(
            context,
            chatId.hashCode(),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val markReadIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = ACTION_MARK_READ
            putExtra(EXTRA_CHAT_ID, chatId)
        }
        val markReadPendingIntent = PendingIntent.getBroadcast(
            context,
            ("read_$chatId").hashCode(),
            markReadIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val remoteInput = RemoteInput.Builder(EXTRA_REPLY_KEY)
            .setLabel("Reply (End-to-end encrypted)")
            .build()
        val replyIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = ACTION_QUICK_REPLY
            putExtra(EXTRA_CHAT_ID, chatId)
        }
        val replyPendingIntent = PendingIntent.getBroadcast(
            context,
            ("reply_$chatId").hashCode(),
            replyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )

        val senderPerson = Person.Builder().setName(senderName).build()
        val messagingStyle = NotificationCompat.MessagingStyle(
            Person.Builder().setName("You").build()
        )
            .addMessage(previewText, timestamp, senderPerson)

        // Public version hides decrypted content on lock screen for privacy
        val publicNotification = NotificationCompat.Builder(context, NotificationChannels.CHANNEL_MESSAGES_ID)
            .setSmallIcon(R.drawable.ic_vault_notification_v2)
            .setContentTitle("VaultChat")
            .setContentText("New encrypted message")
            .setColor(ContextCompat.getColor(context, R.color.vault_teal_primary))
            .build()

        val notification = NotificationCompat.Builder(context, NotificationChannels.CHANNEL_MESSAGES_ID)
            .setSmallIcon(R.drawable.ic_vault_notification_v2)
            .setColor(ContextCompat.getColor(context, R.color.vault_teal_primary))
            .setStyle(messagingStyle)
            .setContentTitle(senderName)
            .setContentText(previewText)
            .setNumber(unreadCount)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification)
            .setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION))
            .setVibrate(NotificationChannels.DEFAULT_VIBRATION_PATTERN)
            .setDefaults(NotificationCompat.DEFAULT_LIGHTS)
            .setAutoCancel(true)
            .setContentIntent(openPendingIntent)
            .addAction(0, "Mark as read", markReadPendingIntent)
            .addAction(
                NotificationCompat.Action.Builder(
                    0,
                    "Reply",
                    replyPendingIntent
                ).addRemoteInput(remoteInput).build()
            )
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(chatId.hashCode(), notification)
        }
    }

    override fun cancelChatNotification(chatId: String) {
        NotificationManagerCompat.from(context).cancel(chatId.hashCode())
    }

    override fun notifyIncomingCall(
        chatId: String,
        callerName: String,
        isVideo: Boolean
    ) {
        // When app is already visible, the full-screen CallScreen overlay handles everything cleanly
        if (isAppInForeground) return
        NotificationChannels.createAll(context)
        val hasPostPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        if (!hasPostPermission) return

        val displayCaller = callerName.ifBlank { "VaultChat user" }
        val callLabel = if (isVideo) "Incoming encrypted video call" else "Incoming encrypted voice call"
        val activityFlags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_SINGLE_TOP or
            Intent.FLAG_ACTIVITY_CLEAR_TOP

        val openIntent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_OPEN_CALL
            flags = activityFlags
            putExtra(EXTRA_CHAT_ID, chatId)
        }
        val openPendingIntent = PendingIntent.getActivity(
            context,
            CALL_NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val fullScreenIntent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_OPEN_CALL
            flags = activityFlags
            putExtra(EXTRA_CHAT_ID, chatId)
        }
        val fullScreenPendingIntent = PendingIntent.getActivity(
            context,
            CALL_NOTIFICATION_ID + 1,
            fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val answerIntent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_ANSWER_CALL
            flags = activityFlags
            putExtra(EXTRA_CHAT_ID, chatId)
        }
        val answerPendingIntent = PendingIntent.getActivity(
            context,
            CALL_NOTIFICATION_ID + 2,
            answerIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val declineIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = ACTION_DECLINE_CALL
            putExtra(EXTRA_CHAT_ID, chatId)
        }
        val declinePendingIntent = PendingIntent.getBroadcast(
            context,
            CALL_NOTIFICATION_ID + 3,
            declineIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val callerPerson = Person.Builder()
            .setName(displayCaller)
            .setImportant(true)
            .build()

        val callStyle = NotificationCompat.CallStyle.forIncomingCall(
            callerPerson,
            declinePendingIntent,
            answerPendingIntent
        )
            .setIsVideo(isVideo)
            .setAnswerButtonColorHint(0xFF00A884.toInt())
            .setDeclineButtonColorHint(0xFFE53935.toInt())

        val publicNotification = NotificationCompat.Builder(
            context,
            NotificationChannels.CHANNEL_INCOMING_CALLS_ID
        )
            .setSmallIcon(R.drawable.ic_vault_notification_v2)
            .setContentTitle("VaultChat")
            .setContentText(callLabel)
            .setColor(ContextCompat.getColor(context, R.color.vault_teal_primary))
            .build()

        val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
        val isSilent = am?.ringerMode == android.media.AudioManager.RINGER_MODE_SILENT
        val notification = NotificationCompat.Builder(
            context,
            NotificationChannels.CHANNEL_INCOMING_CALLS_ID
        )
            .setSmallIcon(R.drawable.ic_vault_notification_v2)
            .setColor(ContextCompat.getColor(context, R.color.vault_teal_primary))
            .setContentTitle(displayCaller)
            .setContentText(callLabel)
            .setStyle(callStyle)
            .addPerson(callerPerson)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification)
            .setSilent(isSilent)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setTimeoutAfter(45_000L)
            .setContentIntent(openPendingIntent)
            .setFullScreenIntent(fullScreenPendingIntent, true)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(CALL_NOTIFICATION_ID, notification)
        }.onFailure { err ->
            Log.w("VaultChatNotifier", "Failed to post incoming call HUN: ${err.message}")
        }
    }

    override fun cancelCallNotification() {
        runCatching {
            NotificationManagerCompat.from(context).cancel(CALL_NOTIFICATION_ID)
        }
    }

    override fun notifyMissedCall(
        chatId: String,
        callerName: String,
        isVideo: Boolean,
        timestamp: Long
    ) {
        NotificationChannels.createAll(context)
        val hasPostPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        if (!hasPostPermission) return

        val missedId = ("missed_$chatId").hashCode()
        val label = if (isVideo) "Missed video call" else "Missed voice call"

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_CHAT_ID, chatId)
        }
        val openPendingIntent = PendingIntent.getActivity(
            context,
            missedId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val missedAccentColor = 0xFFE53935.toInt()
        val publicNotification = NotificationCompat.Builder(context, NotificationChannels.CHANNEL_CALLS_ID)
            .setSmallIcon(R.drawable.ic_missed_call)
            .setContentTitle("VaultChat")
            .setContentText(label)
            .setColor(missedAccentColor)
            .build()

        val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
        val isSilent = am?.ringerMode == android.media.AudioManager.RINGER_MODE_SILENT
        val notification = NotificationCompat.Builder(context, NotificationChannels.CHANNEL_CALLS_ID)
            .setSmallIcon(R.drawable.ic_missed_call)
            .setColor(missedAccentColor)
            .setContentTitle(callerName)
            .setContentText(label)
            .setWhen(timestamp)
            .setShowWhen(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification)
            .setSilent(isSilent)
            .setAutoCancel(true)
            .setContentIntent(openPendingIntent)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(missedId, notification)
        }
    }

    /**
     * Gentle single vibration when a message arrives inside the currently open chat window.
     */
    private fun triggerMildForegroundVibration() {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                manager?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator?.hasVibrator() == true) {
                val effect = VibrationEffect.createOneShot(130L, 210)
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    vibrator.vibrate(effect)
                } else {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(effect, attrs)
                }
            }
        }
    }
}
