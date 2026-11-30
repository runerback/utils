package com.runerback.comfyuiapi.ui.components

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

@Composable
fun UploadFieldEditor(
    label: String,
    mimeType: String,
    selectedUri: Uri?,
    onUriSelected: (Uri) -> Unit,
    modifier: Modifier = Modifier,
    headerAction: @Composable (() -> Unit)? = null
) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent(),
        onResult = { uri -> uri?.let(onUriSelected) }
    )
    val halfScreenWidth = (LocalConfiguration.current.screenWidthDp / 2).dp

    val bitmap = remember(selectedUri) {
        selectedUri?.let { uri ->
            try {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream)?.asImageBitmap()
                }
            } catch (e: Exception) {
                null
            }
        }
    }
    val videoThumbnail = if (bitmap == null && selectedUri != null && mimeType.startsWith("video/")) {
        rememberVideoThumbnail(selectedUri).value
    } else {
        null
    }
    val previewBitmap = bitmap ?: videoThumbnail

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            headerAction?.invoke()
        }
        Button(
            onClick = { launcher.launch(mimeType) },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Choose file")
        }
        if (selectedUri != null) {
            Text(
                text = selectedUri.lastPathSegment ?: selectedUri.toString(),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 4.dp)
            )
            if (previewBitmap != null) {
                Image(
                    bitmap = previewBitmap,
                    contentDescription = "Selected file",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .padding(top = 8.dp)
                        .widthIn(max = halfScreenWidth)
                        .align(Alignment.CenterHorizontally)
                )
            }
        }
    }
}
