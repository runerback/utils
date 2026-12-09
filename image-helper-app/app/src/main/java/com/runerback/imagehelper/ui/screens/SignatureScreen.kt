package com.runerback.imagehelper.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Redo
import androidx.compose.material.icons.filled.Undo
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.runerback.imagehelper.ui.components.LogsDialog
import com.runerback.imagehelper.ui.components.SignatureCanvas
import com.runerback.imagehelper.ui.components.StrokeWidthSlider
import com.runerback.imagehelper.ui.viewmodel.SignatureViewModel

@Composable
fun SignatureScreen(viewModel: SignatureViewModel = viewModel()) {
    val state by viewModel.state.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    var showLogs by remember { mutableStateOf(false) }

    LaunchedEffect(state.exportMessage) {
        state.exportMessage?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.consumeExportMessage()
        }
    }

    val context = LocalContext.current
    val exportPng = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("image/png")
    ) { uri ->
        if (uri != null) viewModel.export(context, uri)
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(8.dp)
            ) {
                StrokeWidthSlider(
                    currentWidth = state.currentStrokeWidth,
                    onWidthChanged = { viewModel.setStrokeWidth(it) },
                    valueRange = 2f..24f
                )
            }
        }
    ) { padding ->
        if (showLogs) {
            LogsDialog(onDismiss = { showLogs = false })
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = { viewModel.undo() },
                    enabled = state.undoStack.isNotEmpty()
                ) {
                    Icon(Icons.Default.Undo, contentDescription = "Undo")
                }
                IconButton(
                    onClick = { viewModel.redo() },
                    enabled = state.redoStack.isNotEmpty()
                ) {
                    Icon(Icons.Default.Redo, contentDescription = "Redo")
                }
                IconButton(
                    onClick = { viewModel.clear() },
                    enabled = state.strokes.isNotEmpty()
                ) {
                    Icon(Icons.Default.Delete, contentDescription = "Clear")
                }
                IconButton(onClick = { showLogs = true }) {
                    Icon(Icons.Default.List, contentDescription = "Logs")
                }
                Spacer(modifier = Modifier.weight(1f))
                TextButton(
                    modifier = Modifier.padding(end = 8.dp),
                    enabled = state.strokes.isNotEmpty() && !state.exporting,
                    onClick = {
                        exportPng.launch("signature-${System.currentTimeMillis()}.png")
                    }
                ) {
                    Text("Export")
                }
            }

            SignatureCanvas(
                strokes = state.strokes,
                inProgressPath = state.inProgressPath,
                currentStrokeWidth = state.currentStrokeWidth,
                onStrokePoints = { viewModel.addPathPoints(it) },
                onStrokeEnd = { viewModel.finishPath() },
                onSizeChanged = { viewModel.onCanvasSize(it) },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(16.dp)
            )
        }
    }
}
