package com.vaultchat.app.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.PersonRemove
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultchat.app.core.invite.InviteRoomRecord
import com.vaultchat.app.ui.theme.VaultChatThemeTokens
import com.vaultchat.app.ui.theme.VaultDangerRed
import java.text.SimpleDateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupManageSheet(
    room: InviteRoomRecord,
    onToggleCanSend: (senderId: String, canSend: Boolean) -> Unit,
    onRemoveMember: (senderId: String) -> Unit,
    onTerminateRoom: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = VaultChatThemeTokens.colors
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Group Room (${room.members.size}/${InviteRoomRecord.MAX_GROUP_MEMBERS})",
                fontWeight = FontWeight.SemiBold,
                fontSize = 17.sp,
                color = colors.textPrimary
            )
            if (room.expiresAtMs > 0L) {
                val locale = LocalLocale.current.platformLocale
                val expLabel = SimpleDateFormat("dd MMM HH:mm", locale).format(Date(room.expiresAtMs))
                Text(
                    text = "Expires: $expLabel",
                    fontSize = 12.sp,
                    color = colors.textSecondary
                )
            }
            HorizontalDivider(color = colors.divider)
            room.members.forEach { member ->
                val isSelf = member.senderId == room.localSenderId
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isSelf) "${member.displayName} (Creator)" else member.displayName,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.textPrimary
                        )
                        if (!isSelf) {
                            Text(
                                text = if (member.canSendMessages) "Can send messages" else "Read-only",
                                fontSize = 11.5.sp,
                                color = colors.textSecondary
                            )
                        }
                    }
                    if (!isSelf && room.isCreator) {
                        Switch(
                            checked = member.canSendMessages,
                            onCheckedChange = { onToggleCanSend(member.senderId, it) }
                        )
                        IconButton(onClick = { onRemoveMember(member.senderId) }) {
                            Icon(
                                imageVector = Icons.Rounded.PersonRemove,
                                contentDescription = "Remove member",
                                tint = VaultDangerRed,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }
            if (room.isCreator) {
                Spacer(modifier = Modifier.height(6.dp))
                Button(
                    onClick = onTerminateRoom,
                    colors = ButtonDefaults.buttonColors(containerColor = VaultDangerRed),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Rounded.DeleteForever, null, tint = Color.White, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Terminate Group Room", color = Color.White)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DisappearingMessagesSheet(
    currentDurationMs: Long,
    onSelect: (Long) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = VaultChatThemeTokens.colors
    val options = listOf(
        "Off" to 0L,
        "12 hours" to 12L * 3600_000L,
        "24 hours (1 day)" to 24L * 3600_000L,
        "7 days" to 7L * 24L * 3600_000L
    )
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Timer, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Disappearing Messages",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 17.sp,
                    color = colors.textPrimary
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "New messages in this private room will auto-delete after the selected duration. Both users are notified on change.",
                fontSize = 12.sp,
                color = colors.textSecondary
            )
            Spacer(modifier = Modifier.height(10.dp))
            options.forEach { (label, ms) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelect(ms) }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        selected = currentDurationMs == ms,
                        onClick = { onSelect(ms) }
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(label, fontSize = 15.sp, color = colors.textPrimary)
                }
            }
        }
    }
}
