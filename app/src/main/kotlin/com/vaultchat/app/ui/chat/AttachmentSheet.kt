package com.vaultchat.app.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultchat.app.ui.theme.VaultChatThemeTokens

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AttachmentSheet(
    onPickCamera: () -> Unit,
    onPickGallery: () -> Unit,
    onPickVideo: () -> Unit,
    onPickDocument: () -> Unit,
    onSendVoiceNoteQuick: () -> Unit,
    onSendSampleEncryptedPhoto: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = VaultChatThemeTokens.colors
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp)
        ) {
            Text(
                text = "Share Encrypted Media",
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp,
                color = colors.textPrimary
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Sent directly app-to-app with AES-256-GCM + WebRTC DTLS. Zero server file storage.",
                fontSize = 12.sp,
                color = colors.textSecondary
            )
            Spacer(modifier = Modifier.height(20.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                AttachmentOption(
                    icon = Icons.Rounded.CameraAlt,
                    label = "Camera",
                    bgColor = Color(0xFFE91E63),
                    onClick = onPickCamera
                )
                AttachmentOption(
                    icon = Icons.Rounded.Image,
                    label = "Gallery",
                    bgColor = Color(0xFF9C27B0),
                    onClick = onPickGallery
                )
                AttachmentOption(
                    icon = Icons.Rounded.Videocam,
                    label = "Video",
                    bgColor = Color(0xFF1E88E5),
                    onClick = onPickVideo
                )
            }
            Spacer(modifier = Modifier.height(18.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                AttachmentOption(
                    icon = Icons.Rounded.AttachFile,
                    label = "File",
                    bgColor = Color(0xFF5E35B1),
                    onClick = onPickDocument
                )
                AttachmentOption(
                    icon = Icons.Rounded.Mic,
                    label = "Voice Note",
                    bgColor = Color(0xFFFF6D00),
                    onClick = onSendVoiceNoteQuick
                )
                AttachmentOption(
                    icon = Icons.Rounded.Lock,
                    label = "Demo Photo",
                    bgColor = Color(0xFF008069),
                    onClick = onSendSampleEncryptedPhoto
                )
            }
        }
    }
}

@Composable
private fun AttachmentOption(
    icon: ImageVector,
    label: String,
    bgColor: Color,
    onClick: () -> Unit
) {
    val colors = VaultChatThemeTokens.colors
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .padding(6.dp)
    ) {
        Box(
            modifier = Modifier
                .size(54.dp)
                .clip(CircleShape)
                .background(bgColor),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = Color.White,
                modifier = Modifier.size(26.dp)
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = label,
            fontSize = 12.sp,
            color = colors.textPrimary
        )
    }
}
