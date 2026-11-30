package com.runerback.comfyuiapi.ui.components

import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun rememberVideoThumbnail(uri: Uri): State<ImageBitmap?> {
    val context = LocalContext.current
    return produceState<ImageBitmap?>(null, uri) {
        value = withContext(Dispatchers.IO) {
            extractVideoFrame { setDataSource(context, uri) }
        }
    }
}

@Composable
fun rememberVideoThumbnail(filePath: String): State<ImageBitmap?> {
    return produceState<ImageBitmap?>(null, filePath) {
        value = withContext(Dispatchers.IO) {
            extractVideoFrame { setDataSource(filePath) }
        }
    }
}

private fun extractVideoFrame(setSource: MediaMetadataRetriever.() -> Unit): ImageBitmap? {
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setSource()
        retriever.getFrameAtTime(0)?.asImageBitmap()
    } catch (e: Exception) {
        LogBuffer.add("videoThumbnail: failed to extract frame: ${e.message}")
        null
    } finally {
        try {
            retriever.release()
        } catch (_: Exception) {
        }
    }
}
