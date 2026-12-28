package com.vaultchat.app.ui.chat

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FlashAuto
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.FlipCameraAndroid
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors

const val MAX_CAMERA_MULTI_SELECT = 10

/**
 * Full-screen WhatsApp-style camera screen with:
 * - High-resolution CameraX capture (`CAPTURE_MODE_MAXIMIZE_QUALITY`) with flash & front/back flip
 * - Horizontal recent-photos strip + expandable 3-column `Recents` grid
 * - Multi-select up to 10 photos (camera screen only) with numbered green badges & HD toggle (ON by default)
 * - Fallback system `PickMultipleVisualMedia(10)` button when storage permission isn't granted
 */
@Composable
fun ChatCameraDialog(
    onSendImages: (List<Pair<ByteArray, String>>) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val mediaPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.READ_MEDIA_IMAGES
    } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
    }

    var hasMediaPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, mediaPermission) == PackageManager.PERMISSION_GRANTED
        )
    }
    var recentPhotos by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var extraAlbumUris by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var selectedUris by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var showRecentsGrid by remember { mutableStateOf(false) }
    var hdEnabled by remember { mutableStateOf(false) }
    var lensFacing by remember { mutableIntStateOf(CameraSelector.LENS_FACING_BACK) }
    var flashMode by remember { mutableIntStateOf(ImageCapture.FLASH_MODE_OFF) }
    var isCapturing by remember { mutableStateOf(false) }
    var isSending by remember { mutableStateOf(false) }
    var capturedPhotoFile by remember { mutableStateOf<File?>(null) }

    val imageCaptureRef = remember { mutableStateOf<ImageCapture?>(null) }
    val captureExecutor = remember { Executors.newSingleThreadExecutor() }

    DisposableEffect(Unit) {
        onDispose {
            captureExecutor.shutdown()
            runCatching { capturedPhotoFile?.delete() }
        }
    }

    val mediaPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasMediaPermission = granted
    }

    val systemMultiPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(MAX_CAMERA_MULTI_SELECT)
    ) { uris ->
        if (uris.isNotEmpty()) {
            val newExtras = uris.filter { it !in recentPhotos && it !in extraAlbumUris }
            if (newExtras.isNotEmpty()) extraAlbumUris = extraAlbumUris + newExtras
            val merged = (selectedUris + uris).distinct().take(MAX_CAMERA_MULTI_SELECT)
            selectedUris = merged
            showRecentsGrid = true
        }
    }

    LaunchedEffect(Unit) {
        if (!hasMediaPermission) {
            mediaPermissionLauncher.launch(mediaPermission)
        }
    }

    LaunchedEffect(hasMediaPermission) {
        if (hasMediaPermission) {
            recentPhotos = withContext(Dispatchers.IO) { queryRecentImages(context, limit = 120) }
        }
    }

    LaunchedEffect(flashMode) {
        imageCaptureRef.value?.flashMode = flashMode
    }

    fun toggleSelection(uri: Uri) {
        if (uri in selectedUris) {
            selectedUris = selectedUris - uri
        } else if (selectedUris.size >= MAX_CAMERA_MULTI_SELECT) {
            Toast.makeText(context, "Max $MAX_CAMERA_MULTI_SELECT photos at a time", Toast.LENGTH_SHORT).show()
        } else {
            selectedUris = selectedUris + uri
        }
    }

    fun sendSelected() {
        if (selectedUris.isEmpty() || isSending) return
        val targets = selectedUris.take(MAX_CAMERA_MULTI_SELECT)
        isSending = true
        scope.launch {
            val encoded = withContext(Dispatchers.IO) {
                targets.mapNotNull { uri ->
                    encodeMediaItemForSend(context, uri, hd = hdEnabled)
                }
            }
            if (encoded.isNotEmpty()) {
                onSendImages(encoded)
                onDismiss()
            } else {
                isSending = false
                Toast.makeText(context, "Unable to read selected photos", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun discardCapturedPhoto() {
        val file = capturedPhotoFile
        capturedPhotoFile = null
        if (file != null) {
            scope.launch(Dispatchers.IO) {
                runCatching { file.delete() }
            }
        }
    }

    fun confirmCapturedPhoto() {
        val file = capturedPhotoFile ?: return
        if (isSending) return
        isSending = true
        scope.launch {
            val bytes = withContext(Dispatchers.IO) {
                try {
                    encodeHighQualityFileBytes(file, hd = hdEnabled)
                } finally {
                    runCatching { file.delete() }
                }
            }
            capturedPhotoFile = null
            if (bytes != null) {
                onSendImages(listOf(bytes to "image/jpeg"))
                onDismiss()
            } else {
                isSending = false
                Toast.makeText(context, "Failed to process photo", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun captureHighResPhoto() {
        val capture = imageCaptureRef.value ?: return
        if (isCapturing || isSending || capturedPhotoFile != null) return
        isCapturing = true
        val dir = File(context.cacheDir, "captures").apply { mkdirs() }
        val outFile = File(dir, "vc_cam_${System.currentTimeMillis()}.jpg")
        val outputOptions = ImageCapture.OutputFileOptions.Builder(outFile).build()
        capture.takePicture(
            outputOptions,
            captureExecutor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    scope.launch {
                        isCapturing = false
                        if (outFile.exists() && outFile.length() > 0L) {
                            capturedPhotoFile?.let { prev ->
                                withContext(Dispatchers.IO) { runCatching { prev.delete() } }
                            }
                            capturedPhotoFile = outFile
                        } else {
                            runCatching { outFile.delete() }
                            Toast.makeText(context, "Failed to capture photo", Toast.LENGTH_SHORT).show()
                        }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    runCatching { outFile.delete() }
                    scope.launch {
                        isCapturing = false
                        Toast.makeText(context, "Capture failed", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )
    }

    Dialog(
        onDismissRequest = {
            if (!isSending) {
                when {
                    capturedPhotoFile != null -> discardCapturedPhoto()
                    showRecentsGrid -> showRecentsGrid = false
                    else -> onDismiss()
                }
            }
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect {
            dialogWindow?.setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        BackHandler(enabled = !isSending) {
            when {
                capturedPhotoFile != null -> discardCapturedPhoto()
                showRecentsGrid -> showRecentsGrid = false
                else -> onDismiss()
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .pointerInput(showRecentsGrid, capturedPhotoFile) {
                    if (showRecentsGrid || capturedPhotoFile != null) return@pointerInput
                    var totalDrag = 0f
                    detectVerticalDragGestures(
                        onDragStart = { totalDrag = 0f },
                        onVerticalDrag = { _, dragAmount ->
                            totalDrag += dragAmount
                            if (totalDrag < -18f) {
                                totalDrag = 0f
                                showRecentsGrid = true
                            }
                        }
                    )
                }
        ) {
            // Keep CameraX preview mounted underneath so opening/closing Recents is instant & flicker-free
            run {
                // Full-screen CameraX preview (COMPATIBLE mode avoids SurfaceView BufferQueue glitches)
                val previewViewRef = remember { mutableStateOf<PreviewView?>(null) }
                val cameraProviderRef = remember { mutableStateOf<ProcessCameraProvider?>(null) }
                val isCameraDisposed = remember { mutableStateOf(false) }

                DisposableEffect(Unit) {
                    isCameraDisposed.value = false
                    onDispose {
                        isCameraDisposed.value = true
                        imageCaptureRef.value = null
                        runCatching { cameraProviderRef.value?.unbindAll() }
                        cameraProviderRef.value = null
                    }
                }

                AndroidView(
                    factory = { ctx ->
                        PreviewView(ctx).apply {
                            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                            scaleType = PreviewView.ScaleType.FILL_CENTER
                            previewViewRef.value = this
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
                LaunchedEffect(lensFacing, previewViewRef.value) {
                    val previewView = previewViewRef.value ?: return@LaunchedEffect
                    val providerFuture = ProcessCameraProvider.getInstance(context)
                    providerFuture.addListener({
                        runCatching {
                            val provider = providerFuture.get()
                            cameraProviderRef.value = provider
                            if (isCameraDisposed.value) {
                                provider.unbindAll()
                                return@addListener
                            }
                            val preview = Preview.Builder().build().also {
                                it.setSurfaceProvider(previewView.surfaceProvider)
                            }
                            val capture = ImageCapture.Builder()
                                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                                .setFlashMode(flashMode)
                                .build()
                            val selector = CameraSelector.Builder()
                                .requireLensFacing(lensFacing)
                                .build()
                            provider.unbindAll()
                            provider.bindToLifecycle(lifecycleOwner, selector, preview, capture)
                            imageCaptureRef.value = capture
                        }
                    }, ContextCompat.getMainExecutor(context))
                }

                // Top controls (Close, HD badge, Flash)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Close camera",
                            tint = Color.White
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        HdBadge(enabled = hdEnabled, onClick = { hdEnabled = !hdEnabled })
                        Spacer(modifier = Modifier.width(6.dp))
                        IconButton(
                            onClick = {
                                flashMode = when (flashMode) {
                                    ImageCapture.FLASH_MODE_OFF -> ImageCapture.FLASH_MODE_AUTO
                                    ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_ON
                                    else -> ImageCapture.FLASH_MODE_OFF
                                }
                            }
                        ) {
                            Icon(
                                imageVector = when (flashMode) {
                                    ImageCapture.FLASH_MODE_ON -> Icons.Rounded.FlashOn
                                    ImageCapture.FLASH_MODE_AUTO -> Icons.Rounded.FlashAuto
                                    else -> Icons.Rounded.FlashOff
                                },
                                contentDescription = "Flash",
                                tint = Color.White
                            )
                        }
                    }
                }

                // Bottom recent-photos strip + shutter controls
                val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .padding(bottom = maxOf(bottomInset + 32.dp, 58.dp))
                        .pointerInput(Unit) {
                            var totalDrag = 0f
                            detectVerticalDragGestures(
                                onDragStart = { totalDrag = 0f },
                                onVerticalDrag = { _, dragAmount ->
                                    totalDrag += dragAmount
                                    if (totalDrag < -18f) {
                                        totalDrag = 0f
                                        showRecentsGrid = true
                                    }
                                }
                            )
                        },
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (recentPhotos.isNotEmpty()) {
                        // Generous drag-up handle (drag upward anywhere on handle, strip, or preview)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(34.dp)
                                .padding(bottom = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .width(42.dp)
                                    .height(4.dp)
                                    .clip(RoundedCornerShape(2.dp))
                                    .background(Color.White.copy(alpha = 0.85f))
                            )
                        }
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 16.dp)
                        ) {
                            items(recentPhotos.take(20), key = { it.toString() }) { uri ->
                                val orderIdx = selectedUris.indexOf(uri)
                                SelectablePhotoTile(
                                    uri = uri,
                                    selectionOrder = if (orderIdx >= 0) orderIdx + 1 else null,
                                    onClick = { toggleSelection(uri) },
                                    modifier = Modifier.size(72.dp)
                                )
                            }
                        }
                    } else {
                        IconButton(
                            onClick = { showRecentsGrid = true },
                            modifier = Modifier.padding(bottom = 10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.KeyboardArrowUp,
                                contentDescription = "Open gallery",
                                tint = Color.White.copy(alpha = 0.85f)
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(76.dp)
                            .padding(horizontal = 24.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Left: Gallery / Recents grid button
                        Surface(
                            shape = CircleShape,
                            color = Color.Black.copy(alpha = 0.45f),
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .clickable {
                                    if (!hasMediaPermission) {
                                        systemMultiPicker.launch(
                                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                        )
                                    } else {
                                        showRecentsGrid = true
                                    }
                                }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Outlined.PhotoLibrary,
                                    contentDescription = "Open recents",
                                    tint = Color.White,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }

                        if (selectedUris.isEmpty()) {
                            // Center: Capture shutter button (hidden while photos are selected)
                            Box(
                                modifier = Modifier
                                    .size(76.dp)
                                    .clip(CircleShape)
                                    .border(4.dp, Color.White, CircleShape)
                                    .padding(6.dp)
                                    .clip(CircleShape)
                                    .background(Color.White)
                                    .clickable(enabled = !isCapturing) { captureHighResPhoto() },
                                contentAlignment = Alignment.Center
                            ) {
                                if (isCapturing) {
                                    CircularProgressIndicator(
                                        color = Color(0xFF00A884),
                                        strokeWidth = 2.5.dp,
                                        modifier = Modifier.size(28.dp)
                                    )
                                }
                            }

                            // Right: Flip camera button (hidden while photos are selected)
                            Surface(
                                shape = CircleShape,
                                color = Color.Black.copy(alpha = 0.45f),
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .clickable {
                                        lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                                            CameraSelector.LENS_FACING_FRONT
                                        } else {
                                            CameraSelector.LENS_FACING_BACK
                                        }
                                    }
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Rounded.FlipCameraAndroid,
                                        contentDescription = "Flip camera",
                                        tint = Color.White,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                            }
                        } else {
                            // Bottom-right: Arrow-only Send button with compact count badge
                            Box(contentAlignment = Alignment.Center) {
                                Surface(
                                    shape = CircleShape,
                                    color = Color(0xFF00A884),
                                    shadowElevation = 6.dp,
                                    modifier = Modifier
                                        .size(52.dp)
                                        .clip(CircleShape)
                                        .clickable(enabled = !isSending) { sendSelected() }
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Rounded.Send,
                                            contentDescription = "Send selected",
                                            tint = Color(0xFF0B141A),
                                            modifier = Modifier.size(24.dp)
                                        )
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .size(20.dp)
                                        .clip(CircleShape)
                                        .background(Color.White),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = selectedUris.size.toString(),
                                        color = Color(0xFF0B141A),
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 11.sp
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Smooth WhatsApp-style slide-up Recents 3-column multi-select grid (max 10 photos)
            AnimatedVisibility(
                visible = showRecentsGrid,
                enter = slideInVertically(
                    animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing),
                    initialOffsetY = { it }
                ) + fadeIn(animationSpec = tween(180)),
                exit = slideOutVertically(
                    animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
                    targetOffsetY = { it }
                ) + fadeOut(animationSpec = tween(140)),
                modifier = Modifier.fillMaxSize()
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF0B141A))
                        .statusBarsPadding()
                        .navigationBarsPadding()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .pointerInput(Unit) {
                                var totalDrag = 0f
                                detectVerticalDragGestures(
                                    onDragStart = { totalDrag = 0f },
                                    onVerticalDrag = { _, dragAmount ->
                                        totalDrag += dragAmount
                                        if (totalDrag > 48f) {
                                            totalDrag = 0f
                                            showRecentsGrid = false
                                        }
                                    }
                                )
                            }
                            .padding(horizontal = 6.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = { showRecentsGrid = false }) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Back to camera",
                                tint = Color.White
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Recents",
                                color = Color.White,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "${selectedUris.size}/$MAX_CAMERA_MULTI_SELECT selected",
                                color = Color.White.copy(alpha = 0.7f),
                                fontSize = 12.sp
                            )
                        }
                        HdBadge(enabled = hdEnabled, onClick = { hdEnabled = !hdEnabled })
                        TextButton(
                            onClick = {
                                systemMultiPicker.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                )
                            }
                        ) {
                            Text("Albums", color = Color(0xFF00D49F), fontSize = 13.sp)
                        }
                    }

                    // Keep grid order stable — never jump selected photos to top or trigger reloads
                    val displayedUris = remember(recentPhotos, extraAlbumUris) {
                        (recentPhotos + extraAlbumUris).distinct()
                    }
                    if (displayedUris.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = "No recent photos visible.\nTap Albums to select up to $MAX_CAMERA_MULTI_SELECT photos.",
                                    color = Color.White.copy(alpha = 0.75f),
                                    textAlign = TextAlign.Center,
                                    fontSize = 14.sp
                                )
                            }
                        }
                    } else {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(3),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                            contentPadding = PaddingValues(3.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            items(displayedUris, key = { it.toString() }) { uri ->
                                val orderIdx = selectedUris.indexOf(uri)
                                SelectablePhotoTile(
                                    uri = uri,
                                    selectionOrder = if (orderIdx >= 0) orderIdx + 1 else null,
                                    onClick = { toggleSelection(uri) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .aspectRatio(1f)
                                )
                            }
                        }
                    }
                }

                if (selectedUris.isNotEmpty()) {
                    val recentsBottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                    Surface(
                        shape = RoundedCornerShape(28.dp),
                        color = Color(0xFF00A884),
                        shadowElevation = 6.dp,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 20.dp, bottom = maxOf(recentsBottomInset + 28.dp, 46.dp))
                            .height(52.dp)
                            .clip(RoundedCornerShape(28.dp))
                            .clickable(enabled = !isSending) { sendSelected() }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 20.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.Send,
                                contentDescription = "Send photos",
                                tint = Color(0xFF0B141A),
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = "Send ${selectedUris.size}",
                                color = Color(0xFF0B141A),
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp
                            )
                        }
                    }
                }
                }
            }

            // WhatsApp-style full-screen capture confirmation preview (Retake / HD / Send)
            AnimatedVisibility(
                visible = capturedPhotoFile != null,
                enter = fadeIn(animationSpec = tween(160)),
                exit = fadeOut(animationSpec = tween(140)),
                modifier = Modifier.fillMaxSize()
            ) {
                val previewFile = capturedPhotoFile
                val previewBottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black)
                ) {
                    if (previewFile != null) {
                        AsyncImage(
                            model = remember(previewFile) {
                                ImageRequest.Builder(context)
                                    .data(previewFile)
                                    .crossfade(false)
                                    .build()
                            },
                            contentDescription = "Captured photo preview",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize()
                        )
                    }

                    // Top bar: Discard/Retake & HD quality toggle
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.TopCenter)
                            .background(Color.Black.copy(alpha = 0.35f))
                            .statusBarsPadding()
                            .padding(horizontal = 8.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = { if (!isSending) discardCapturedPhoto() }
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Retake photo",
                                tint = Color.White
                            )
                        }
                        HdBadge(enabled = hdEnabled, onClick = { hdEnabled = !hdEnabled })
                    }

                    // Bottom confirmation bar: Retake pill (left) + circular green Send button (right)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.BottomCenter)
                            .background(Color.Black.copy(alpha = 0.42f))
                            .padding(
                                start = 20.dp,
                                end = 20.dp,
                                top = 14.dp,
                                bottom = maxOf(previewBottomInset + 20.dp, 32.dp)
                            ),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            shape = RoundedCornerShape(24.dp),
                            color = Color.White.copy(alpha = 0.16f),
                            modifier = Modifier
                                .clip(RoundedCornerShape(24.dp))
                                .clickable(enabled = !isSending) { discardCapturedPhoto() }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = "Retake",
                                    color = Color.White,
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 14.sp
                                )
                            }
                        }

                        Surface(
                            shape = CircleShape,
                            color = Color(0xFF00A884),
                            shadowElevation = 6.dp,
                            modifier = Modifier
                                .size(56.dp)
                                .clip(CircleShape)
                                .clickable(enabled = !isSending) { confirmCapturedPhoto() }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.Send,
                                    contentDescription = "Send photo",
                                    tint = Color(0xFF0B141A),
                                    modifier = Modifier.size(26.dp)
                                )
                            }
                        }
                    }
                }
            }

            if (isSending) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.55f)),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = Color(0xFF00D49F), strokeWidth = 3.dp)
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = if (selectedUris.size > 1) {
                                "Encrypting ${selectedUris.size} photo(s)..."
                            } else {
                                "Encrypting photo..."
                            },
                            color = Color.White,
                            fontSize = 14.sp
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HdBadge(
    enabled: Boolean,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = if (enabled) Color(0xFF00A884) else Color.Transparent,
        modifier = Modifier
            .border(
                width = 1.5.dp,
                color = if (enabled) Color(0xFF00A884) else Color.White.copy(alpha = 0.8f),
                shape = RoundedCornerShape(6.dp)
            )
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
    ) {
        Text(
            text = "HD",
            color = if (enabled) Color(0xFF0B141A) else Color.White,
            fontWeight = FontWeight.Bold,
            fontSize = 11.sp,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

@Composable
private fun SelectablePhotoTile(
    uri: Uri,
    selectionOrder: Int?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val isSelected = selectionOrder != null
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(4.dp))
            .border(
                width = if (isSelected) 2.5.dp else 0.dp,
                color = if (isSelected) Color(0xFF00D49F) else Color.Transparent,
                shape = RoundedCornerShape(4.dp)
            )
            .clickable(onClick = onClick)
    ) {
        AsyncImage(
            model = remember(uri) {
                ImageRequest.Builder(context)
                    .data(uri)
                    .size(320)
                    .crossfade(false)
                    .build()
            },
            contentDescription = "Photo",
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )
        if (isSelected) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.25f))
            )
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF00D49F))
                    .border(1.5.dp, Color.White, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = selectionOrder.toString(),
                    color = Color(0xFF0B141A),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.22f))
                    .border(1.5.dp, Color.White.copy(alpha = 0.85f), CircleShape)
            )
        }
    }
}

private fun queryRecentImages(context: Context, limit: Int): List<Uri> {
    val result = mutableListOf<Uri>()
    val projection = arrayOf(MediaStore.Images.Media._ID)
    val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"
    runCatching {
        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            sortOrder
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            while (cursor.moveToNext() && result.size < limit) {
                val id = cursor.getLong(idCol)
                result.add(ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id))
            }
        }
    }
    return result
}

internal fun encodeMediaItemForSend(context: Context, uri: Uri, hd: Boolean = true): Pair<ByteArray, String>? {
    val mime = context.contentResolver.getType(uri)?.lowercase().orEmpty()
    if (mime == "image/gif") {
        val raw = runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
        if (raw != null && raw.isNotEmpty()) return raw to "image/gif"
    }
    // Sniff header bytes so animated GIFs and animated WebPs are ALWAYS sent raw (never flattened to JPEG)
    val sniffedMime = runCatching {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            val hdr = ByteArray(128)
            val n = stream.read(hdr)
            if (n <= 0) return@use null
            val slice = if (n < hdr.size) hdr.copyOf(n) else hdr
            when {
                isGifBytes(slice) -> "image/gif"
                isAnimatedWebpBytes(slice) -> "image/webp"
                else -> null
            }
        }
    }.getOrNull()
    if (sniffedMime != null) {
        val raw = runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
        if (raw != null && raw.isNotEmpty()) return raw to sniffedMime
    }
    return encodeHighQualityImageBytes(context, uri, hd = hd)?.let { it to "image/jpeg" }
}

internal fun encodeHighQualityImageBytes(context: Context, uri: Uri, hd: Boolean = false): ByteArray? {
    // WhatsApp-balanced quality: crisp on phones, ~10x smaller for instant E2EE transfer & loading
    val maxDim = if (hd) 2048 else 1600
    val quality = if (hd) 88 else 82
    return runCatching {
        val orientation = context.contentResolver.openInputStream(uri)?.use { stream ->
            runCatching { ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
                .getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return@runCatching context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }

        val sample = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, opts)
        } ?: return@runCatching null

        encodeRotatedScaledJpeg(decoded, orientation, maxDim, quality)
    }.getOrNull()
}

private fun encodeHighQualityFileBytes(file: File, hd: Boolean = false): ByteArray? {
    val maxDim = if (hd) 2048 else 1600
    val quality = if (hd) 88 else 82
    return runCatching {
        val orientation = runCatching {
            ExifInterface(file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching file.readBytes()

        val sample = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return@runCatching null
        encodeRotatedScaledJpeg(decoded, orientation, maxDim, quality)
    }.getOrNull()
}

private fun encodeRotatedScaledJpeg(source: Bitmap, orientation: Int, maxDim: Int, quality: Int): ByteArray {
    val matrix = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
    }
    val rotated = if (!matrix.isIdentity) {
        Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true).also {
            if (it !== source) source.recycle()
        }
    } else source

    val longest = maxOf(rotated.width, rotated.height)
    val finalBmp = if (longest > maxDim) {
        val ratio = maxDim.toFloat() / longest.toFloat()
        Bitmap.createScaledBitmap(
            rotated,
            (rotated.width * ratio).toInt().coerceAtLeast(1),
            (rotated.height * ratio).toInt().coerceAtLeast(1),
            true
        ).also { if (it !== rotated) rotated.recycle() }
    } else rotated

    return try {
        ByteArrayOutputStream().use { out ->
            finalBmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
            out.toByteArray()
        }
    } finally {
        finalBmp.recycle()
    }
}

private fun computeInSampleSize(width: Int, height: Int, maxDim: Int): Int {
    var sample = 1
    while (maxOf(width / sample, height / sample) > maxDim * 2) {
        sample *= 2
    }
    return sample
}
