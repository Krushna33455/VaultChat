package com.vaultchat.app.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.rounded.Done
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.vaultchat.app.domain.model.MessageStatus
import com.vaultchat.app.ui.theme.VaultChatThemeTokens

/**
 * Authentic WhatsApp message delivery receipts:
 * clock (sending), single grey tick (sent), double grey tick (delivered),
 * double blue tick (read).
 */
@Composable
fun ReceiptTicks(
    status: MessageStatus,
    size: Dp = 16.dp,
    tintOverride: Color? = null,
    modifier: Modifier = Modifier
) {
    val colors = VaultChatThemeTokens.colors
    val icon = when (status) {
        MessageStatus.SENDING -> Icons.Outlined.Schedule
        MessageStatus.SENT -> Icons.Rounded.Done
        MessageStatus.DELIVERED -> Icons.Rounded.DoneAll
        MessageStatus.READ -> Icons.Rounded.DoneAll
        MessageStatus.FAILED -> Icons.Rounded.ErrorOutline
    }
    val tint = when {
        status == MessageStatus.READ -> colors.readTickBlue
        status == MessageStatus.FAILED -> Color(0xFFD93025)
        tintOverride != null -> tintOverride
        else -> colors.textSecondary
    }
    val description = when (status) {
        MessageStatus.SENDING -> "Sending"
        MessageStatus.SENT -> "Sent"
        MessageStatus.DELIVERED -> "Delivered"
        MessageStatus.READ -> "Read"
        MessageStatus.FAILED -> "Failed"
    }
    Icon(
        imageVector = icon,
        contentDescription = description,
        tint = tint,
        modifier = modifier.size(size)
    )
}
