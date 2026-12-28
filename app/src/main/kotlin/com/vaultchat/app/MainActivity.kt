package com.vaultchat.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.vaultchat.app.core.call.CallPhase
import com.vaultchat.app.core.notification.MessageRelayService
import com.vaultchat.app.core.notification.VaultChatNotifier
import com.vaultchat.app.ui.navigation.VaultChatNavHost
import com.vaultchat.app.ui.theme.VaultChatTheme

class MainActivity : ComponentActivity() {

    private var deepLinkChatId by mutableStateOf<String?>(null)
    private var pendingInviteLink by mutableStateOf<String?>(null)
    private var autoAcceptCallToken by mutableIntStateOf(0)

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> /* Notification channel vibration remains enabled by default */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        runCatching {
            enableEdgeToEdge(
                statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
            )
        }
        super.onCreate(savedInstanceState)
        requestNotificationPermissionIfNeeded()
        handleIntent(intent)
        MessageRelayService.start(this)

        val container = (application as VaultChatApplication).container
        setContent {
            VaultChatTheme {
                VaultChatNavHost(
                    container = container,
                    initialChatId = deepLinkChatId,
                    incomingInviteLink = pendingInviteLink,
                    autoAcceptCallToken = autoAcceptCallToken,
                    onCallLockScreenChanged = { enable -> applyCallLockScreenFlags(enable) },
                    onInviteLinkConsumed = { pendingInviteLink = null }
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        MessageRelayService.start(this)
    }

    override fun onResume() {
        super.onResume()
        VaultChatNotifier.isAppInForeground = true
        (application as VaultChatApplication).container.chatRepository.setLocalPresenceOnline(true)
    }

    override fun onPause() {
        VaultChatNotifier.isAppInForeground = false
        (application as VaultChatApplication).container.chatRepository.setLocalPresenceOnline(false)
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val callManager = (application as VaultChatApplication).container.chatRepository.callManager
            if (callManager?.uiState?.value?.phase == CallPhase.INCOMING_RINGING) {
                callManager.silenceIncomingCall()
                // Consume key so only this call is silenced (system ring volume remains unchanged)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            VaultChatNotifier.ACTION_OPEN_CALL -> {
                applyCallLockScreenFlags(true)
                intent.action = null
                return
            }
            VaultChatNotifier.ACTION_ANSWER_CALL -> {
                applyCallLockScreenFlags(true)
                autoAcceptCallToken += 1
                intent.action = null
                return
            }
        }
        deepLinkChatId = intent.getStringExtra(VaultChatNotifier.EXTRA_CHAT_ID)
        val uriString = intent.data?.toString()
        if (!uriString.isNullOrBlank() &&
            (uriString.startsWith("vaultchat://invite#") ||
                uriString.startsWith("vaultchat://contact#") ||
                uriString.startsWith("vaultchat://scan"))
        ) {
            pendingInviteLink = uriString
        }
    }

    private fun applyCallLockScreenFlags(enable: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(enable)
            setTurnScreenOn(enable)
        } else {
            @Suppress("DEPRECATION")
            val flags = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            if (enable) window.addFlags(flags) else window.clearFlags(flags)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                val granted = ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        }
    }
}
