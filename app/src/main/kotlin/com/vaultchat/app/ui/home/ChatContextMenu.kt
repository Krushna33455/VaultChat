package com.vaultchat.app.ui.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material.icons.outlined.Unarchive
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultchat.app.domain.model.Chat
import com.vaultchat.app.ui.components.AvatarBadge
import com.vaultchat.app.ui.theme.VaultChatThemeTokens
import com.vaultchat.app.ui.theme.VaultDangerRed

/**
 * Long-press context menu for any conversation in the main chat list:
 * - Archive / Unarchive
 * - Mute / Unmute
 * - Delete Chat (completely removes chat, message history, media, and invite relay subscription)
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatContextMenuSheet(
    chat: Chat,
    canDeleteChat: Boolean = true,
    deleteLabel: String = "Delete Chat",
    onArchive: () -> Unit,
    onMute: () -> Unit,
    onEditContactName: () -> Unit = {},
    onDeleteChat: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = VaultChatThemeTokens.colors
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 24.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                AvatarBadge(
                    initials = chat.peerUser.initials,
                    colorHex = chat.peerUser.avatarColorHex,
                    size = 42.dp,
                    isOnline = chat.peerUser.isOnline
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = chat.peerUser.shownName,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 16.sp,
                        color = colors.textPrimary
                    )
                    Text(
                        text = if (chat.peerUser.hashId.isNotBlank()) {
                            "ID #${chat.peerUser.hashId}"
                        } else {
                            "End-to-end encrypted conversation"
                        },
                        fontSize = 12.sp,
                        color = colors.textSecondary
                    )
                }
            }

            HorizontalDivider(color = colors.divider)
            Spacer(modifier = Modifier.height(6.dp))

            ContextActionRow(
                icon = if (chat.isArchived) Icons.Outlined.Unarchive else Icons.Outlined.Archive,
                label = if (chat.isArchived) "Unarchive" else "Archive",
                subtitle = if (chat.isArchived) {
                    "Move conversation back to main chat list"
                } else {
                    "Hide conversation from main list"
                },
                tint = colors.textPrimary,
                onClick = onArchive
            )

            ContextActionRow(
                icon = if (chat.isMuted) Icons.Outlined.NotificationsActive else Icons.Outlined.NotificationsOff,
                label = if (chat.isMuted) "Unmute" else "Mute",
                subtitle = if (chat.isMuted) {
                    "Re-enable push notifications and vibration alerts"
                } else {
                    "Silence notifications and vibration for this chat"
                },
                tint = colors.textPrimary,
                onClick = onMute
            )

            ContextActionRow(
                icon = Icons.Outlined.Edit,
                label = "Edit contact name",
                subtitle = "Set a local nickname linked to this user's ID",
                tint = colors.textPrimary,
                onClick = onEditContactName
            )

            if (canDeleteChat) {
                ContextActionRow(
                    icon = Icons.Outlined.DeleteOutline,
                    label = deleteLabel,
                    subtitle = "Permanently delete this room and its encrypted history",
                    tint = VaultDangerRed,
                    onClick = onDeleteChat
                )
            }
        }
    }
}

@Composable
private fun ContextActionRow(
    icon: ImageVector,
    label: String,
    subtitle: String,
    tint: Color,
    onClick: () -> Unit
) {
    val colors = VaultChatThemeTokens.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = tint,
            modifier = Modifier.size(24.dp)
        )
        Spacer(modifier = Modifier.width(16.dp))
        Column {
            Text(
                text = label,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium,
                color = tint
            )
            Text(
                text = subtitle,
                fontSize = 12.sp,
                color = colors.textSecondary
            )
        }
    }
}
