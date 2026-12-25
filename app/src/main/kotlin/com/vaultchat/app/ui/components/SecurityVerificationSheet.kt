package com.vaultchat.app.ui.components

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
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultchat.app.domain.model.EncryptionSessionInfo
import com.vaultchat.app.ui.theme.VaultChatThemeTokens

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SecurityVerificationSheet(
    sessionInfo: EncryptionSessionInfo,
    onToggleVerified: (Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = VaultChatThemeTokens.colors
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                imageVector = if (sessionInfo.isVerified) Icons.Rounded.VerifiedUser else Icons.Rounded.Lock,
                contentDescription = "Encryption status",
                tint = colors.accentGreen,
                modifier = Modifier.size(44.dp)
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "Verify Security Code",
                fontWeight = FontWeight.Bold,
                fontSize = 19.sp,
                color = colors.textPrimary
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Messages with ${sessionInfo.peerName} are secured with Perfect Forward Secrecy. Only your two devices hold the keys.",
                fontSize = 13.sp,
                color = colors.textSecondary,
                textAlign = TextAlign.Center
            )

            Spacer(modifier = Modifier.height(18.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(colors.chipInactive)
                    .padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "60-Digit Safety Number",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textSecondary
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = sessionInfo.safetyNumber,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                    lineHeight = 24.sp,
                    textAlign = TextAlign.Center,
                    color = colors.textPrimary
                )
            }

            Spacer(modifier = Modifier.height(14.dp))
            SecurityDetailRow("Cipher Suite", sessionInfo.cipherSuite)
            SecurityDetailRow("Key Exchange", sessionInfo.keyExchangeSuite)
            SecurityDetailRow("DH Ratchet Step", sessionInfo.dhRatchetStep.toString())
            SecurityDetailRow("Peer EC Key ID", sessionInfo.peerEcFingerprintHex)
            SecurityDetailRow("Peer RSA Key ID", sessionInfo.peerRsaFingerprintHex)
            SecurityDetailRow("Local Key ID", sessionInfo.localFingerprintHex)

            Spacer(modifier = Modifier.height(18.dp))
            Button(
                onClick = { onToggleVerified(!sessionInfo.isVerified) },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = colors.topBarContainer)
            ) {
                Icon(
                    imageVector = Icons.Rounded.VerifiedUser,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (sessionInfo.isVerified) "Mark as Unverified" else "Mark Safety Number Verified",
                    color = Color.White
                )
            }
        }
    }
}

@Composable
private fun SecurityDetailRow(label: String, value: String) {
    val colors = VaultChatThemeTokens.colors
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(text = label, fontSize = 12.sp, color = colors.textSecondary)
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = value,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                fontFamily = if (value.contains(":")) FontFamily.Monospace else FontFamily.SansSerif,
                color = colors.textPrimary,
                textAlign = TextAlign.End
            )
        }
        HorizontalDivider(color = colors.divider)
    }
}
