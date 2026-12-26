package com.vaultchat.app.ui.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material.icons.outlined.Unarchive
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultchat.app.domain.model.Chat
import com.vaultchat.app.ui.theme.VaultChatThemeTokens
import com.vaultchat.app.ui.theme.VaultDangerRed

/**
 * Clean long-press context menu for any conversation:
 * - Archive / Unarchive
 * - Mute / Unmute
 * - Edit contact name
 * - Delete Chat (above Block, with consent dialog)
 * - Block / Unblock User (last option, with consent dialog)
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatContextMenuSheet(
    chat: Chat,
    canDeleteChat: Boolean = true,
    deleteLabel: String = "Delete Chat",
    isBlocked: Boolean = false,
    onArchive: () -> Unit,
    onMute: () -> Unit,
    onEditContactName: () -> Unit = {},
    onToggleBlock: (() -> Unit)? = null,
    onDeleteChat: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = VaultChatThemeTokens.colors
    val peerName = chat.peerUser.shownName
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmBlock by remember { mutableStateOf(false) }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp, bottom = 24.dp)
        ) {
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
                    "Re-enable notifications and vibration alerts"
                } else {
                    "Silence notifications and vibration for this chat"
                },
                tint = colors.textPrimary,
                onClick = onMute
            )

            ContextActionRow(
                icon = Icons.Outlined.Edit,
                label = "Edit contact name",
                subtitle = "Set a local nickname for this contact",
                tint = colors.textPrimary,
                onClick = onEditContactName
            )

            if (canDeleteChat) {
                ContextActionRow(
                    icon = Icons.Outlined.DeleteOutline,
                    label = deleteLabel,
                    subtitle = "Delete chat history (user can message again unless blocked)",
                    tint = VaultDangerRed,
                    onClick = { confirmDelete = true }
                )
            }

            if (onToggleBlock != null) {
                ContextActionRow(
                    icon = Icons.Outlined.Block,
                    label = if (isBlocked) "Unblock User" else "Block User",
                    subtitle = if (isBlocked) {
                        "Allow this user to message and connect again"
                    } else {
                        "Stop messages and connection requests from this user"
                    },
                    tint = VaultDangerRed,
                    onClick = { confirmBlock = true }
                )
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            containerColor = MaterialTheme.colorScheme.background,
            title = { Text("$deleteLabel?", fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    text = "Are you sure you want to delete your chat with $peerName? This will remove all local messages and media.",
                    fontSize = 13.5.sp,
                    color = colors.textSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmDelete = false
                        onDeleteChat()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = VaultDangerRed)
                ) { Text(deleteLabel, color = Color.White) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("Cancel") }
            }
        )
    }

    if (confirmBlock && onToggleBlock != null) {
        AlertDialog(
            onDismissRequest = { confirmBlock = false },
            containerColor = MaterialTheme.colorScheme.background,
            title = {
                Text(
                    text = if (isBlocked) "Unblock $peerName?" else "Block $peerName?",
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Text(
                    text = if (isBlocked) {
                        "Do you want to unblock $peerName? They will be able to connect and send messages again."
                    } else {
                        "Are you sure you want to block $peerName? They won't be able to send messages or connect with you."
                    },
                    fontSize = 13.5.sp,
                    color = colors.textSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmBlock = false
                        onToggleBlock()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isBlocked) MaterialTheme.colorScheme.primary else VaultDangerRed
                    )
                ) { Text(if (isBlocked) "Unblock" else "Block", color = Color.White) }
            },
            dismissButton = {
                TextButton(onClick = { confirmBlock = false }) { Text("Cancel") }
            }
        )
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
