package com.vaultchat.app.ui.chat

import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.widget.ImageView
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer

fun isGifMedia(mimeType: String?, fileName: String?): Boolean {
    if (mimeType?.contains("gif", ignoreCase = true) == true) return true
    val lower = fileName?.removeSuffix(".enc")?.lowercase().orEmpty()
    return lower.endsWith(".gif")
}

fun isPossiblyAnimatedMedia(mimeType: String?, fileName: String?): Boolean {
    if (isGifMedia(mimeType, fileName)) return true
    if (mimeType?.contains("webp", ignoreCase = true) == true) return true
    val lower = fileName?.removeSuffix(".enc")?.lowercase().orEmpty()
    return lower.endsWith(".webp")
}

fun isGifBytes(bytes: ByteArray): Boolean {
    if (bytes.size < 6) return false
    return bytes[0] == 'G'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == '8'.code.toByte() &&
        (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
        bytes[5] == 'a'.code.toByte()
}

/**
 * Detects animated WebP containers (RIFF....WEBP with VP8X animation flag 0x02 or an ANIM chunk).
 */
fun isAnimatedWebpBytes(bytes: ByteArray): Boolean {
    if (bytes.size < 21) return false
    val isRiffWebp = bytes[0] == 'R'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() &&
        bytes[9] == 'E'.code.toByte() &&
        bytes[10] == 'B'.code.toByte() &&
        bytes[11] == 'P'.code.toByte()
    if (!isRiffWebp) return false
    // Check VP8X extended chunk animation flag (bit 1 of flags byte at offset 20)
    val isVp8x = bytes[12] == 'V'.code.toByte() &&
        bytes[13] == 'P'.code.toByte() &&
        bytes[14] == '8'.code.toByte() &&
        bytes[15] == 'X'.code.toByte()
    if (isVp8x && (bytes[20].toInt() and 0x02) != 0) return true
    // Fallback scan first 128 bytes for ANIM chunk tag
    val limit = minOf(bytes.size - 4, 128)
    for (i in 12..limit) {
        if (bytes[i] == 'A'.code.toByte() &&
            bytes[i + 1] == 'N'.code.toByte() &&
            bytes[i + 2] == 'I'.code.toByte() &&
            bytes[i + 3] == 'M'.code.toByte()
        ) {
            return true
        }
    }
    return false
}

fun isAnimatedImageBytes(bytes: ByteArray): Boolean =
    isGifBytes(bytes) || isAnimatedWebpBytes(bytes)

/**
 * Renders animated GIF & animated WebP bytes natively using Android ImageDecoder +
 * AnimatedImageDrawable (API 28+), with zero extra Gradle dependencies and graceful
 * static Bitmap fallback on API 26–27.
 */
@Composable
fun AnimatedGifImage(
    bytes: ByteArray,
    scaleType: ImageView.ScaleType = ImageView.ScaleType.CENTER_CROP,
    contentDescription: String = "GIF",
    modifier: Modifier = Modifier
) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val drawable by produceState<Drawable?>(initialValue = null, bytes) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
                    ImageDecoder.decodeDrawable(source)
                }.getOrNull()
            }
        }

        DisposableEffect(drawable) {
            val anim = drawable as? AnimatedImageDrawable
            anim?.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
            anim?.start()
            onDispose {
                runCatching { anim?.stop() }
            }
        }

        val current = drawable
        if (current != null) {
            AndroidView(
                factory = { ctx ->
                    ImageView(ctx).apply {
                        this.scaleType = scaleType
                        this.contentDescription = contentDescription
                        adjustViewBounds = false
                    }
                },
                update = { iv ->
                    iv.scaleType = scaleType
                    if (iv.drawable !== current) {
                        iv.setImageDrawable(current)
                    }
                    (current as? AnimatedImageDrawable)?.let { if (!it.isRunning) it.start() }
                },
                modifier = modifier
            )
            return
        }
    }

    val fallbackBmp = remember(bytes) {
        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()
    }
    if (fallbackBmp != null) {
        Image(
            bitmap = fallbackBmp,
            contentDescription = contentDescription,
            contentScale = if (scaleType == ImageView.ScaleType.FIT_CENTER) {
                ContentScale.Fit
            } else {
                ContentScale.Crop
            },
            modifier = modifier.fillMaxSize()
        )
    }
}
