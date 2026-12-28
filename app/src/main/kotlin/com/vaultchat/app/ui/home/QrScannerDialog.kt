package com.vaultchat.app.ui.home

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.FlashlightOff
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.vaultchat.app.ui.theme.VaultChatThemeTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Clean PhonePe-style full-screen QR scanner for adding permanent VaultChat contacts:
 * - Full-screen camera preview (TextureView COMPATIBLE mode avoids SurfaceView BufferQueue issues)
 * - Large centered rounded scan window with crisp corner brackets
 * - Strictly 2 buttons below: Upload QR (gallery) and Torch (flash)
 * - After scanning, checks for existing contact and asks ONLY for the contact name
 */
@Composable
fun AddContactQrDialog(
    initialLink: String = "",
    errorMessage: String? = null,
    lookupExistingContact: (rawLink: String) -> Pair<String?, String?> = { null to null },
    onAddContact: (link: String, customName: String) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = VaultChatThemeTokens.colors
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var scannedLink by remember(initialLink) { mutableStateOf(initialLink.takeIf { it.isNotBlank() }) }
    var contactName by remember { mutableStateOf("") }
    var isExistingContact by remember { mutableStateOf(false) }
    var scanError by remember { mutableStateOf<String?>(null) }
    var torchOn by remember { mutableStateOf(false) }
    var boundCamera by remember { mutableStateOf<Camera?>(null) }
    var hasCameraPerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    fun handleQrFound(raw: String) {
        val (existingName, qrProfileName) = lookupExistingContact(raw)
        isExistingContact = !existingName.isNullOrBlank()
        contactName = existingName?.ifBlank { null } ?: qrProfileName.orEmpty()
        scanError = null
        scannedLink = raw
        runCatching { boundCamera?.cameraControl?.enableTorch(false) }
        torchOn = false
    }

    LaunchedEffect(initialLink) {
        if (initialLink.isNotBlank()) {
            handleQrFound(initialLink)
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPerm = granted
    }

    val galleryQrLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val decoded = withContext(Dispatchers.IO) { decodeQrFromGalleryUri(context, uri) }
                if (!decoded.isNullOrBlank() && decoded.startsWith("vaultchat://contact#")) {
                    handleQrFound(decoded)
                } else {
                    scanError = "No valid VaultChat contact QR found in image."
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPerm && scannedLink == null) {
            permLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // Step 2: Clean name-only dialog once QR is scanned/imported
    val activeLink = scannedLink
    if (activeLink != null) {
        AlertDialog(
            onDismissRequest = onDismiss,
            containerColor = MaterialTheme.colorScheme.background,
            title = {
                Text(
                    text = if (isExistingContact) "Contact Already Exists" else "Save Contact",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (isExistingContact) {
                            "This user is already in your contacts. Update their local name or open the chat."
                        } else {
                            "QR verified. Enter a local name for this permanent contact."
                        },
                        fontSize = 12.5.sp,
                        color = colors.textSecondary
                    )
                    OutlinedTextField(
                        value = contactName,
                        onValueChange = { contactName = it },
                        label = { Text("Contact name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    val shownErr = scanError ?: errorMessage
                    if (!shownErr.isNullOrBlank()) {
                        Text(shownErr, fontSize = 12.sp, color = Color(0xFFD93025))
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = { onAddContact(activeLink, contactName.trim()) },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                ) {
                    Text(if (isExistingContact) "Open Chat" else "Add Contact", color = Color.White)
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = colors.textSecondary)
                }
            }
        )
        return
    }

    // Step 1: Full-screen PhonePe-style camera scanner
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
        ) {
            if (hasCameraPerm) {
                val executor = remember { Executors.newSingleThreadExecutor() }
                val qrHandled = remember { AtomicBoolean(false) }
                val reader = remember {
                    QRCodeReader().apply {
                        // Hints passed directly on decode()
                    }
                }
                val decodeHints = remember {
                    mapOf(
                        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                        DecodeHintType.TRY_HARDER to true
                    )
                }
                var cameraProviderRef by remember { mutableStateOf<ProcessCameraProvider?>(null) }
                val isScannerDisposed = remember { mutableStateOf(false) }

                DisposableEffect(Unit) {
                    isScannerDisposed.value = false
                    onDispose {
                        isScannerDisposed.value = true
                        runCatching { boundCamera?.cameraControl?.enableTorch(false) }
                        runCatching { cameraProviderRef?.unbindAll() }
                        cameraProviderRef = null
                        executor.shutdownNow()
                    }
                }

                AndroidView(
                    factory = { ctx ->
                        val previewView = PreviewView(ctx).apply {
                            // TextureView mode prevents BufferQueue abandoned / black preview on ColorOS/Oplus
                            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                            scaleType = PreviewView.ScaleType.FILL_CENTER
                        }
                        val future = ProcessCameraProvider.getInstance(ctx)
                        future.addListener({
                            val provider = runCatching { future.get() }.getOrNull() ?: return@addListener
                            cameraProviderRef = provider
                            if (isScannerDisposed.value) {
                                runCatching { provider.unbindAll() }
                                return@addListener
                            }
                            val resSelector = ResolutionSelector.Builder()
                                .setResolutionStrategy(
                                    ResolutionStrategy(
                                        Size(1280, 720),
                                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                                    )
                                )
                                .build()
                            val preview = Preview.Builder()
                                .setResolutionSelector(resSelector)
                                .build()
                                .also { it.surfaceProvider = previewView.surfaceProvider }

                            val analysis = ImageAnalysis.Builder()
                                .setResolutionSelector(resSelector)
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .build()

                            analysis.setAnalyzer(executor) { imageProxy ->
                                try {
                                    if (qrHandled.get()) return@setAnalyzer
                                    val plane = imageProxy.planes.firstOrNull() ?: return@setAnalyzer
                                    val buf = plane.buffer
                                    val bytes = ByteArray(buf.remaining())
                                    buf.get(bytes)
                                    val w = imageProxy.width
                                    val h = imageProxy.height
                                    // Scan full frame with TRY_HARDER on QR_CODE format only for fast/accurate reads
                                    val cropSize = (minOf(w, h) * 0.78f).toInt().coerceAtLeast(1)
                                    val left = ((w - cropSize) / 2).coerceAtLeast(0)
                                    val top = ((h - cropSize) / 2).coerceAtLeast(0)
                                    val source = PlanarYUVLuminanceSource(
                                        bytes, w, h, left, top, cropSize, cropSize, false
                                    )
                                    val bitmap = BinaryBitmap(HybridBinarizer(source))
                                    val result = runCatching { reader.decode(bitmap, decodeHints) }.getOrNull()
                                    val text = result?.text.orEmpty()
                                    if (text.startsWith("vaultchat://contact#") && qrHandled.compareAndSet(false, true)) {
                                        ContextCompat.getMainExecutor(ctx).execute {
                                            handleQrFound(text)
                                        }
                                    }
                                } finally {
                                    reader.reset()
                                    imageProxy.close()
                                }
                            }
                            runCatching {
                                provider.unbindAll()
                                boundCamera = provider.bindToLifecycle(
                                    lifecycleOwner,
                                    CameraSelector.DEFAULT_BACK_CAMERA,
                                    preview,
                                    analysis
                                )
                            }
                        }, ContextCompat.getMainExecutor(ctx))
                        previewView
                    },
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "Camera permission needed to scan QR",
                            color = Color.White,
                            fontSize = 15.sp
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Button(onClick = { permLauncher.launch(Manifest.permission.CAMERA) }) {
                            Text("Allow Camera")
                        }
                    }
                }
            }

            // Large PhonePe-style dimmed overlay with transparent scan cutout & crisp teal corner brackets
            val accent = MaterialTheme.colorScheme.primary
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
            ) {
                val frameSize = size.width * 0.72f
                val left = (size.width - frameSize) / 2f
                val top = (size.height - frameSize) / 2f - size.height * 0.06f
                val rect = Rect(left, top, left + frameSize, top + frameSize)
                val cornerRadius = 22.dp.toPx()

                drawRect(color = Color.Black.copy(alpha = 0.58f))
                drawRoundRect(
                    color = Color.Transparent,
                    topLeft = rect.topLeft,
                    size = rect.size,
                    cornerRadius = CornerRadius(cornerRadius, cornerRadius),
                    blendMode = BlendMode.Clear
                )

                val stroke = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round)
                val len = 34.dp.toPx()
                val r = cornerRadius
                val path = Path().apply {
                    // Top-left
                    moveTo(rect.left, rect.top + len)
                    lineTo(rect.left, rect.top + r)
                    quadraticTo(rect.left, rect.top, rect.left + r, rect.top)
                    lineTo(rect.left + len, rect.top)
                    // Top-right
                    moveTo(rect.right - len, rect.top)
                    lineTo(rect.right - r, rect.top)
                    quadraticTo(rect.right, rect.top, rect.right, rect.top + r)
                    lineTo(rect.right, rect.top + len)
                    // Bottom-left
                    moveTo(rect.left, rect.bottom - len)
                    lineTo(rect.left, rect.bottom - r)
                    quadraticTo(rect.left, rect.bottom, rect.left + r, rect.bottom)
                    lineTo(rect.left + len, rect.bottom)
                    // Bottom-right
                    moveTo(rect.right - len, rect.bottom)
                    lineTo(rect.right - r, rect.bottom)
                    quadraticTo(rect.right, rect.bottom, rect.right, rect.bottom - r)
                    lineTo(rect.right, rect.bottom - len)
                }
                drawPath(path, color = accent, style = stroke)
            }

            // Minimal top bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Close",
                        tint = Color.White
                    )
                }
                Column {
                    Text(
                        text = "Scan Contact QR",
                        color = Color.White,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "VaultChat • End-to-End Encrypted",
                        color = Color.White.copy(alpha = 0.78f),
                        fontSize = 12.sp
                    )
                }
            }

            // Bottom: Strictly 2 clean buttons (Upload QR + Torch) + optional error hint
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(bottom = 52.dp, start = 24.dp, end = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (!scanError.isNullOrBlank()) {
                    Text(
                        text = scanError.orEmpty(),
                        color = Color(0xFFFF8A80),
                        fontSize = 12.5.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(bottom = 16.dp)
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(56.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ScannerActionButton(
                        icon = Icons.Rounded.Image,
                        label = "Upload QR",
                        isActive = false,
                        onClick = {
                            galleryQrLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        }
                    )
                    ScannerActionButton(
                        icon = if (torchOn) Icons.Rounded.FlashlightOff else Icons.Rounded.FlashlightOn,
                        label = "Torch",
                        isActive = torchOn,
                        onClick = {
                            val next = !torchOn
                            val ok = runCatching {
                                boundCamera?.cameraControl?.enableTorch(next)
                                true
                            }.getOrDefault(false)
                            if (ok) torchOn = next
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun ScannerActionButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    isActive: Boolean,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(CircleShape)
                .background(
                    if (isActive) Color.White else Color.White.copy(alpha = 0.2f)
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (isActive) Color.Black else Color.White,
                modifier = Modifier.size(26.dp)
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = label,
            color = Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

private fun decodeQrFromGalleryUri(context: Context, uri: Uri): String? {
    return runCatching {
        val rawBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / sample > 1400 || bounds.outHeight / sample > 1400) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, opts) ?: return null
        try {
            val width = bmp.width
            val height = bmp.height
            val pixels = IntArray(width * height)
            bmp.getPixels(pixels, 0, width, 0, 0, width, height)
            val source = RGBLuminanceSource(width, height, pixels)
            val binary = BinaryBitmap(HybridBinarizer(source))
            val hints = mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true
            )
            QRCodeReader().decode(binary, hints).text
        } finally {
            bmp.recycle()
        }
    }.getOrNull()
}
