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
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultchat.app.ui.theme.VaultChatThemeTokens

@Composable
fun CreateInviteDialog(
    generatedLink: String?,
    generatedChatId: String?,
    onCreate: (yourName: String, chatTitle: String) -> Unit,
    onOpenChat: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = VaultChatThemeTokens.colors
    val context = LocalContext.current
    var yourName by remember { mutableStateOf("User 1") }
    var chatTitle by remember { mutableStateOf("") }
    var copied by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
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
                    text = if (generatedLink == null) "Create Encrypted Invite" else "Invite Link Ready",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        },
        text = {
            if (generatedLink == null) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Generates a one-time ECDH P-256 + AES-256-GCM invite link. Send it to User 2 — only the two of you can read messages.",
                        fontSize = 13.sp,
                        color = colors.textSecondary
                    )
                    OutlinedTextField(
                        value = yourName,
                        onValueChange = { yourName = it },
                        label = { Text("Your display name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = chatTitle,
                        onValueChange = { chatTitle = it },
                        label = { Text("Chat label (optional)") },
                        placeholder = { Text("e.g. Private Chat") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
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
                    onClick = { onCreate(yourName, chatTitle) },
                    colors = ButtonDefaults.buttonColors(containerColor = colors.topBarContainer)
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
                    label = { Text("Your display name") },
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
