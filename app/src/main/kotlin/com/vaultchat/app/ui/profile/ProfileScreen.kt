package com.vaultchat.app.ui.profile

import android.content.Intent
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.vaultchat.app.core.crypto.IdentitySeedManager
import com.vaultchat.app.domain.repository.ChatRepository
import com.vaultchat.app.ui.home.copyToClipboard
import com.vaultchat.app.ui.theme.VaultChatThemeTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

@Composable
fun ProfileScreen(
    chatRepository: ChatRepository,
    onNavigateBack: () -> Unit
) {
    val colors = VaultChatThemeTokens.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var profile by remember { mutableStateOf(chatRepository.getOwnerProfile()) }
    LaunchedEffect(Unit) {
        profile = chatRepository.getOwnerProfile()
    }
    val fullName = profile?.fullName.orEmpty().ifBlank { "Vault User" }
    val username = profile?.username.orEmpty()

    var showEditDialog by remember { mutableStateOf(false) }
    var showBlockedDialog by remember { mutableStateOf(false) }
    var blockedUsers by remember { mutableStateOf(chatRepository.getBlockedUsers()) }
    var showRecoverySection by remember { mutableStateOf(false) }
    var showPhrase by remember { mutableStateOf(false) }
    var showRestoreDialog by remember { mutableStateOf(false) }
    var showExportDialog by remember { mutableStateOf(false) }
    var showImportPassDialog by remember { mutableStateOf(false) }
    var pendingExportPass by remember { mutableStateOf("") }
    var pendingImportBytes by remember { mutableStateOf<ByteArray?>(null) }

    val contactLink = remember(profile) {
        chatRepository.getOwnerContactLink().orEmpty()
    }
    val rawQrBitmap = remember(contactLink) {
        if (contactLink.isNotBlank()) IdentitySeedManager.generateQrBitmap(contactLink, 720) else null
    }
    val qrBitmap = remember(rawQrBitmap) { rawQrBitmap?.asImageBitmap() }

    fun shareQrImage() {
        val bmp = rawQrBitmap ?: return
        scope.launch {
            val qrUri = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(context.cacheDir, "captures").apply { mkdirs() }
                    val outFile = File(dir, "vaultchat_profile_qr.png")
                    FileOutputStream(outFile).use { fos ->
                        bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
                    }
                    FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.fileprovider",
                        outFile
                    )
                }.getOrNull()
            }
            if (qrUri != null) {
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "image/png"
                    putExtra(Intent.EXTRA_STREAM, qrUri)
                    putExtra(
                        Intent.EXTRA_TEXT,
                        "Scan me on VaultChat to add me as a contact:\nvaultchat://scan"
                    )
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(share, "Share QR"))
            } else {
                snackbarHostState.showSnackbar("Failed to share QR")
            }
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null && pendingExportPass.length >= 4) {
            scope.launch {
                runCatching {
                    val bytes = chatRepository.exportEncryptedBackup(pendingExportPass)
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    }
                    pendingExportPass = ""
                    snackbarHostState.showSnackbar("Backup saved")
                }.onFailure {
                    snackbarHostState.showSnackbar("Backup failed")
                }
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val bytes = withContext(Dispatchers.IO) {
                    runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
                }
                if (bytes != null) {
                    pendingImportBytes = bytes
                    showImportPassDialog = true
                }
            }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Telegram-style floating top bar with circular back button
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(top = 8.dp),
                horizontalArrangement = Arrangement.Start,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = CircleShape,
                    color = colors.chipInactive,
                    modifier = Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onNavigateBack)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                            tint = colors.textPrimary,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Centered Avatar + Name + @username (Telegram style)
            val initials = remember(fullName, username) {
                fullName.ifBlank { username }
                    .trim()
                    .split(Regex("\\s+"))
                    .filter { it.isNotEmpty() }
                    .take(2)
                    .joinToString("") { it.first().uppercase() }
                    .ifEmpty { "VC" }
            }
            Box(
                modifier = Modifier
                    .size(96.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = initials,
                    fontSize = 34.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            Text(
                text = fullName,
                fontSize = 23.sp,
                fontWeight = FontWeight.Bold,
                color = colors.textPrimary,
                textAlign = TextAlign.Center
            )
            if (username.isNotBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "@$username",
                    fontSize = 14.sp,
                    color = colors.textSecondary,
                    textAlign = TextAlign.Center
                )
            }

            Spacer(modifier = Modifier.height(20.dp))

            // Telegram-style 3 rounded pill action tiles
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                ProfileActionTile(
                    icon = Icons.Rounded.Edit,
                    label = "Edit Info",
                    containerColor = colors.chipInactive,
                    contentColor = colors.textPrimary,
                    onClick = { showEditDialog = true },
                    modifier = Modifier.weight(1f)
                )
                ProfileActionTile(
                    icon = Icons.Rounded.Share,
                    label = "Share QR",
                    containerColor = colors.chipInactive,
                    contentColor = colors.textPrimary,
                    onClick = { shareQrImage() },
                    modifier = Modifier.weight(1f)
                )
                ProfileActionTile(
                    icon = Icons.Rounded.Key,
                    label = "Recovery",
                    containerColor = if (showRecoverySection) colors.chipActive else colors.chipInactive,
                    contentColor = if (showRecoverySection) MaterialTheme.colorScheme.primary else colors.textPrimary,
                    onClick = { showRecoverySection = !showRecoverySection },
                    modifier = Modifier.weight(1f)
                )
            }

            Spacer(modifier = Modifier.height(26.dp))

            // Clean, compact, crisp QR card (compact v2 QR = large clear dots like PhonePe/Instagram)
            if (qrBitmap != null) {
                Surface(
                    color = Color.White,
                    shape = RoundedCornerShape(20.dp),
                    shadowElevation = 2.dp,
                    modifier = Modifier
                        .size(230.dp)
                        .aspectRatio(1f)
                ) {
                    Image(
                        bitmap = qrBitmap,
                        contentDescription = "Profile QR Code",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(14.dp)
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                Text(
                    text = "Scan me",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.textSecondary,
                    textAlign = TextAlign.Center
                )
            }

            Spacer(modifier = Modifier.height(18.dp))

            // Blocked Users entry row (shows saved name + hidden userId/hashId until revealed)
            Surface(
                color = colors.chipInactive,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .clickable {
                        blockedUsers = chatRepository.getBlockedUsers()
                        showBlockedDialog = true
                    }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.Block,
                            contentDescription = null,
                            tint = Color(0xFFD93025),
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = "Blocked Users",
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.textPrimary
                        )
                    }
                    Text(
                        text = blockedUsers.size.toString(),
                        fontSize = 13.sp,
                        color = colors.textSecondary
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Hidden Recovery & Backup dropdown section (toggled by Recovery pill)
            AnimatedVisibility(visible = showRecoverySection) {
                Surface(
                    color = colors.chipInactive,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 24.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Surface(
                            color = colors.encryptionBannerBg,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = "12-Word Recovery Phrase",
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 13.5.sp,
                                        color = colors.encryptionBannerText
                                    )
                                    IconButton(
                                        onClick = { showPhrase = !showPhrase },
                                        modifier = Modifier.size(28.dp)
                                    ) {
                                        Icon(
                                            imageVector = if (showPhrase) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                            contentDescription = "Toggle phrase",
                                            tint = colors.encryptionBannerText,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = if (showPhrase) {
                                        profile?.recoveryPhrase.orEmpty()
                                    } else {
                                        "•••• •••• •••• •••• •••• •••• •••• •••• •••• •••• •••• ••••"
                                    },
                                    fontSize = 12.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = colors.textPrimary
                                )
                                if (showPhrase) {
                                    Spacer(modifier = Modifier.height(8.dp))
                                    OutlinedButton(
                                        onClick = {
                                            profile?.recoveryPhrase?.let { copyToClipboard(context, it) }
                                            scope.launch { snackbarHostState.showSnackbar("Recovery phrase copied") }
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Icon(Icons.Rounded.ContentCopy, null, modifier = Modifier.size(15.dp))
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Copy Phrase")
                                    }
                                }
                            }
                        }

                        OutlinedButton(
                            onClick = { showRestoreDialog = true },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Rounded.Restore, null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Restore Account")
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { showExportDialog = true },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.Upload, null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Export", fontSize = 12.sp)
                            }
                            OutlinedButton(
                                onClick = { importLauncher.launch(arrayOf("*/*")) },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.Download, null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Import", fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
        }
    }

    // Blocked Users Dialog: clean chat-list rows (avatar, name, @username only; hash kept internally)
    if (showBlockedDialog) {
        var pendingUnblock by remember { mutableStateOf<com.vaultchat.app.core.crypto.BlockedUserRecord?>(null) }
        AlertDialog(
            onDismissRequest = { showBlockedDialog = false },
            containerColor = MaterialTheme.colorScheme.background,
            title = { Text("Blocked Users", fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                if (blockedUsers.isEmpty()) {
                    Text(
                        text = "No blocked users.",
                        fontSize = 13.5.sp,
                        color = colors.textSecondary
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        blockedUsers.forEach { entry ->
                            val displayName = entry.savedName.ifBlank { "Vault User" }
                            val entryInitials = displayName
                                .trim()
                                .split(Regex("\\s+"))
                                .filter { it.isNotEmpty() }
                                .take(2)
                                .joinToString("") { it.first().uppercase() }
                                .ifEmpty { "VC" }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable { pendingUnblock = entry }
                                    .padding(horizontal = 8.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(44.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.primary),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = entryInitials,
                                        color = Color.White,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 15.sp
                                    )
                                }
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = displayName,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 15.sp,
                                        color = colors.textPrimary,
                                        maxLines = 1
                                    )
                                    if (entry.username.isNotBlank()) {
                                        Text(
                                            text = "@${entry.username}",
                                            fontSize = 13.sp,
                                            color = colors.textSecondary,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showBlockedDialog = false }) { Text("Close") }
            }
        )

        pendingUnblock?.let { target ->
            val targetName = target.savedName.ifBlank { "Vault User" }
            val targetLabel = if (target.username.isNotBlank()) "$targetName (@${target.username})" else targetName
            AlertDialog(
                onDismissRequest = { pendingUnblock = null },
                containerColor = MaterialTheme.colorScheme.background,
                title = { Text("Unblock user?", fontSize = 17.sp, fontWeight = FontWeight.SemiBold) },
                text = {
                    Text(
                        text = "Do you want to unblock $targetLabel?",
                        fontSize = 13.5.sp,
                        color = colors.textSecondary
                    )
                },
                confirmButton = {
                    Button(
                        onClick = {
                            scope.launch {
                                chatRepository.unblockUser(target.userId)
                                blockedUsers = chatRepository.getBlockedUsers()
                                pendingUnblock = null
                                snackbarHostState.showSnackbar("Unblocked $targetName")
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                    ) { Text("Unblock", color = Color.White) }
                },
                dismissButton = {
                    TextButton(onClick = { pendingUnblock = null }) { Text("Cancel") }
                }
            )
        }
    }

    // Edit Profile Dialog (opened via "Edit Info" pill button)
    if (showEditDialog) {
        var draftName by remember(showEditDialog, profile) { mutableStateOf(profile?.fullName.orEmpty().ifBlank { "Vault User" }) }
        var draftUser by remember(showEditDialog, profile) { mutableStateOf(profile?.username.orEmpty().removePrefix("@")) }
        AlertDialog(
            onDismissRequest = { showEditDialog = false },
            containerColor = MaterialTheme.colorScheme.background,
            title = { Text("Edit Profile", fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = draftName,
                        onValueChange = { draftName = it },
                        label = { Text("Full name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = draftUser,
                        onValueChange = { draftUser = it.removePrefix("@") },
                        label = { Text("Username") },
                        prefix = { Text("@") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        scope.launch {
                            profile = chatRepository.updateOwnerProfile(draftName, draftUser)
                            showEditDialog = false
                            snackbarHostState.showSnackbar("Profile saved")
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                ) { Text("Save", color = Color.White) }
            },
            dismissButton = {
                TextButton(onClick = { showEditDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showRestoreDialog) {
        var phraseInput by remember { mutableStateOf("") }
        var err by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { showRestoreDialog = false },
            containerColor = MaterialTheme.colorScheme.background,
            title = { Text("Restore Account") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Enter your 12 recovery words separated by spaces.",
                        fontSize = 12.5.sp,
                        color = colors.textSecondary
                    )
                    OutlinedTextField(
                        value = phraseInput,
                        onValueChange = { phraseInput = it; err = null },
                        placeholder = { Text("word1 word2 ... word12") },
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth()
                    )
                    err?.let { Text(it, color = Color(0xFFD93025), fontSize = 12.sp) }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        scope.launch {
                            runCatching {
                                chatRepository.restoreAccountFromPhrase(phraseInput)
                            }.onSuccess { restored ->
                                profile = restored
                                showRestoreDialog = false
                                snackbarHostState.showSnackbar("Account restored")
                            }.onFailure { err = it.message }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                ) { Text("Restore", color = Color.White) }
            },
            dismissButton = {
                TextButton(onClick = { showRestoreDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showExportDialog) {
        var pass by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showExportDialog = false },
            containerColor = MaterialTheme.colorScheme.background,
            title = { Text("Save Backup") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Set a password (min 4 chars) to protect your backup.",
                        fontSize = 12.5.sp,
                        color = colors.textSecondary
                    )
                    OutlinedTextField(
                        value = pass,
                        onValueChange = { pass = it },
                        label = { Text("Password") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = pass.length >= 4,
                    onClick = {
                        pendingExportPass = pass
                        showExportDialog = false
                        exportLauncher.launch("vaultchat_backup.vcbackup")
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                ) { Text("Choose Location", color = Color.White) }
            },
            dismissButton = {
                TextButton(onClick = { showExportDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showImportPassDialog) {
        var pass by remember { mutableStateOf("") }
        var err by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { showImportPassDialog = false; pendingImportBytes = null },
            containerColor = MaterialTheme.colorScheme.background,
            title = { Text("Restore Backup") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = pass,
                        onValueChange = { pass = it; err = null },
                        label = { Text("Password") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    err?.let { Text(it, color = Color(0xFFD93025), fontSize = 12.sp) }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val bytes = pendingImportBytes ?: return@Button
                        scope.launch {
                            runCatching {
                                chatRepository.importEncryptedBackup(bytes, pass)
                            }.onSuccess { restored ->
                                profile = restored
                                pendingImportBytes = null
                                showImportPassDialog = false
                                snackbarHostState.showSnackbar("Backup restored")
                            }.onFailure { err = it.message }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                ) { Text("Restore", color = Color.White) }
            },
            dismissButton = {
                TextButton(onClick = { showImportPassDialog = false; pendingImportBytes = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun ProfileActionTile(
    icon: ImageVector,
    label: String,
    containerColor: Color,
    contentColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = containerColor,
        shape = RoundedCornerShape(16.dp),
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = contentColor,
                modifier = Modifier.size(22.dp)
            )
            Text(
                text = label,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                color = contentColor,
                maxLines = 1
            )
        }
    }
}
