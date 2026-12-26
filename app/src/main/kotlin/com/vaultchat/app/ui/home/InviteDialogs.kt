package com.vaultchat.app.ui.home

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultchat.app.core.invite.InviteRoomRecord
import com.vaultchat.app.ui.theme.VaultChatThemeTokens

@Composable
fun CreateInviteDialog(
    generatedLink: String?,
    generatedChatId: String?,
    onCreate: (yourName: String, chatTitle: String, roomType: String, expiryDurationMs: Long) -> Unit,
    onOpenChat: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = VaultChatThemeTokens.colors
    val context = LocalContext.current
    var yourName by remember { mutableStateOf("") }
    var chatTitle by remember { mutableStateOf("") }
    var roomType by remember { mutableStateOf(InviteRoomRecord.ROOM_TYPE_PRIVATE) }
    var expiryMs by remember { mutableLongStateOf(24L * 3600_000L) }
    var copied by remember { mutableStateOf(false) }

    val isGroup = roomType == InviteRoomRecord.ROOM_TYPE_GROUP
    val expiryOptions = listOf(
        "12h" to 12L * 3600_000L,
        "24h" to 24L * 3600_000L,
        "7d" to 7L * 24L * 3600_000L,
        "30d" to 30L * 24L * 3600_000L
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.background,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = null,
                    tint = colors.accentGreen,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (generatedLink == null) "Create Encrypted Room" else "Room Link Ready",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        },
        text = {
            if (generatedLink == null) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val roomChipColors = FilterChipDefaults.filterChipColors(
                        containerColor = colors.chipInactive,
                        selectedContainerColor = colors.chipActive,
                        labelColor = colors.textSecondary,
                        selectedLabelColor = MaterialTheme.colorScheme.primary
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = !isGroup,
                            onClick = { roomType = InviteRoomRecord.ROOM_TYPE_PRIVATE },
                            label = {
                                Text(
                                    text = "Private",
                                    fontWeight = if (!isGroup) FontWeight.SemiBold else FontWeight.Normal,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            },
                            shape = RoundedCornerShape(20.dp),
                            border = null,
                            colors = roomChipColors,
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = isGroup,
                            onClick = { roomType = InviteRoomRecord.ROOM_TYPE_GROUP },
                            label = {
                                Text(
                                    text = "Group",
                                    fontWeight = if (isGroup) FontWeight.SemiBold else FontWeight.Normal,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            },
                            shape = RoundedCornerShape(20.dp),
                            border = null,
                            colors = roomChipColors,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Text(
                        text = if (isGroup) {
                            "Anonymous group (up to 12 people). Expires automatically; creator controls permissions, removal & termination."
                        } else {
                            "Confidential 2-person room with no room expiry. Both can clear chat & change disappearing message timer; only creator can delete room."
                        },
                        fontSize = 12.sp,
                        color = colors.textSecondary
                    )
                    OutlinedTextField(
                        value = yourName,
                        onValueChange = { yourName = it },
                        label = { Text("Anonymous username") },
                        placeholder = { Text("e.g. Ghost") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = chatTitle,
                        onValueChange = { chatTitle = it },
                        label = { Text(if (isGroup) "Group name" else "Chat room name") },
                        placeholder = {
                            Text(if (isGroup) "Encrypted Group" else "Private Encrypted Chat")
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (isGroup) {
                        Text(
                            text = "Group Expiry",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.textPrimary
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            expiryOptions.forEach { (label, ms) ->
                                FilterChip(
                                    selected = expiryMs == ms,
                                    onClick = { expiryMs = ms },
                                    label = {
                                        Text(
                                            text = label,
                                            fontSize = 11.5.sp,
                                            fontWeight = if (expiryMs == ms) FontWeight.SemiBold else FontWeight.Normal
                                        )
                                    },
                                    shape = RoundedCornerShape(20.dp),
                                    border = null,
                                    colors = roomChipColors
                                )
                            }
                        }
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Send this encrypted link to User 2. Secret key stays inside the #fragment and never touches any server.",
                        fontSize = 12.5.sp,
                        color = colors.textSecondary
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(colors.chipInactive)
                            .padding(12.dp)
                    ) {
                        Text(
                            text = generatedLink,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = colors.textPrimary,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                copyToClipboard(context, generatedLink)
                                copied = true
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ContentCopy,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(if (copied) "Copied" else "Copy")
                        }
                        Button(
                            onClick = { shareInviteLink(context, generatedLink) },
                            colors = ButtonDefaults.buttonColors(containerColor = colors.topBarContainer),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Share,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Share", color = Color.White)
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (generatedLink == null) {
                Button(
                    onClick = {
                        onCreate(
                            yourName.trim().ifEmpty { "Creator" },
                            chatTitle.trim(),
                            roomType,
                            if (isGroup) expiryMs else 0L
                        )
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                ) {
                    Text("Generate Link", color = Color.White)
                }
            } else {
                Button(
                    onClick = {
                        generatedChatId?.let(onOpenChat)
                        onDismiss()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accentGreen)
                ) {
                    Text("Open Chat", color = Color.White)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Close", color = colors.textSecondary)
            }
        }
    )
}

@Composable
fun JoinInviteDialog(
    initialLink: String,
    errorMessage: String?,
    onJoin: (link: String, yourName: String) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = VaultChatThemeTokens.colors
    val context = LocalContext.current
    var yourName by remember { mutableStateOf("User 2") }
    var inviteLink by remember(initialLink) { mutableStateOf(initialLink) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.background,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Rounded.Link,
                    contentDescription = null,
                    tint = colors.topBarContainer,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Join Encrypted Chat", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Paste the vaultchat://invite#... link sent by User 1 to complete the ECDH key exchange and connect securely.",
                    fontSize = 12.5.sp,
                    color = colors.textSecondary
                )
                OutlinedTextField(
                    value = yourName,
                    onValueChange = { yourName = it },
                    label = { Text("Anonymous username") },
                    placeholder = { Text("e.g. Shadow") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = inviteLink,
                    onValueChange = { inviteLink = it },
                    label = { Text("Invite link") },
                    placeholder = { Text("vaultchat://invite#...") },
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedButton(
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val pasted = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                        if (pasted.isNotBlank()) inviteLink = pasted.trim()
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentPaste,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Paste from Clipboard")
                }
                if (!errorMessage.isNullOrBlank()) {
                    Text(
                        text = errorMessage,
                        fontSize = 12.sp,
                        color = Color(0xFFD93025)
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onJoin(inviteLink, yourName) },
                enabled = inviteLink.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = colors.topBarContainer)
            ) {
                Text("Join Secure Chat", color = Color.White)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = colors.textSecondary)
            }
        }
    )
}

fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    cm?.setPrimaryClip(ClipData.newPlainText("VaultChat Invite Link", text))
}

fun shareInviteLink(context: Context, inviteLink: String) {
    val sendIntent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(
            Intent.EXTRA_TEXT,
            "Join my end-to-end encrypted VaultChat (only we hold the keys):\n$inviteLink"
        )
    }
    context.startActivity(Intent.createChooser(sendIntent, "Share VaultChat Invite Link"))
}
