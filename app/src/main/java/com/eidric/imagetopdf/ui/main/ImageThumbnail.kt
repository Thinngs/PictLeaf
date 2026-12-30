package com.eidric.imagetopdf.ui.main

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.eidric.imagetopdf.pdf.ImagePreprocessor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.math.max
import kotlin.math.roundToInt

private const val THUMBNAIL_MAX_SIZE_PX = 512
private val thumbnailDecodes = Semaphore(3)
private const val TAG = "ImageThumbnail"

/**
 * Loads a downscaled thumbnail for a content [Uri] off the main thread.
 *
 * Platform decoding is used instead of an image-loading library so the project
 * stays dependency-light. [ImageDecoder] (API 28+) applies EXIF orientation for
 * us; API 26–27 reuse the export path for all eight EXIF orientations.
 */
@Composable
internal fun ImageThumbnail(
    uri: Uri,
    contentDescription: String?,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var bitmap by remember(uri) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(uri) {
        bitmap = withContext(Dispatchers.IO) {
            thumbnailDecodes.withPermit {
                decodeThumbnail(context, uri, THUMBNAIL_MAX_SIZE_PX)?.asImageBitmap()
            }
        }
    }

    Box(modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant)) {
        val image = bitmap
        if (image != null) {
            Image(
                bitmap = image,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            PhotoGlyph(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(40.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
            )
        }
    }
}

private fun decodeThumbnail(context: Context, uri: Uri, maxSize: Int): Bitmap? =
    try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            decodeWithImageDecoder(context, uri, maxSize)
        } else {
            decodeLegacyThumbnail(context, uri, maxSize)
        }
    } catch (_: OutOfMemoryError) {
        Log.w(TAG, "Insufficient memory for thumbnail")
        null
    } catch (e: Exception) {
        // Permission loss, corrupt files and unsupported formats are all
        // expected here; log and fall back to the placeholder.
        Log.w(TAG, "Thumbnail decode failed: ${e.javaClass.simpleName}")
        null
    }

@RequiresApi(Build.VERSION_CODES.P)
private fun decodeWithImageDecoder(context: Context, uri: Uri, maxSize: Int): Bitmap {
    val source = ImageDecoder.createSource(context.contentResolver, uri)
    return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val width = info.size.width
        val height = info.size.height
        if (width > 0 && height > 0) {
            val scale = maxSize.toFloat() / max(width, height)
            if (scale < 1f) {
                decoder.setTargetSize(
                    (width * scale).roundToInt().coerceAtLeast(1),
                    (height * scale).roundToInt().coerceAtLeast(1)
                )
            }
        }
    }
}

internal fun decodeLegacyThumbnail(context: Context, uri: Uri, maxSize: Int): Bitmap =
    ImagePreprocessor(context, maxSize).process(uri).bitmap
