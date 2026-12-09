package com.runerback.imagehelper.ui.viewmodel

import android.content.Context
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.runerback.imagehelper.model.SignatureStroke
import com.runerback.imagehelper.util.LogManager
import com.runerback.imagehelper.util.SignatureExporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

data class SignatureState(
    val strokes: List<SignatureStroke> = emptyList(),
    val inProgressPath: List<Offset> = emptyList(),
    val currentStrokeWidth: Float = 6f,
    val undoStack: List<List<SignatureStroke>> = emptyList(),
    val redoStack: List<List<SignatureStroke>> = emptyList(),
    val exporting: Boolean = false,
    /** one-shot user-visible message; cleared via consumeExportMessage */
    val exportMessage: String? = null
)

class SignatureViewModel : ViewModel() {

    companion object {
        private const val TAG = "SignatureViewModel"
    }

    private val _state = MutableStateFlow(SignatureState())
    val state: StateFlow<SignatureState> = _state.asStateFlow()

    /** last measured canvas size in screen px, used to clamp export bounds */
    private var canvasSize: IntSize = IntSize.Zero

    init {
        LogManager.d(TAG, "init")
    }

    fun onCanvasSize(size: IntSize) {
        if (size.width > 0 && size.height > 0) canvasSize = size
    }

    fun setStrokeWidth(width: Float) {
        _state.update { it.copy(currentStrokeWidth = width) }
    }

    fun addPathPoints(points: List<Offset>) {
        if (points.isEmpty()) return
        _state.update { state ->
            // collapse consecutive near-identical samples: a tap would
            // otherwise become a zero-length segment that renders as nothing
            val path = state.inProgressPath.toMutableList()
            points.forEach { p ->
                val last = path.lastOrNull()
                if (last == null || (last - p).getDistanceSquared() > 1f) {
                    path.add(p)
                }
            }
            state.copy(inProgressPath = path)
        }
    }

    fun finishPath() {
        try {
            val snapshot = _state.value
            if (snapshot.inProgressPath.isEmpty()) return
            val stroke = SignatureStroke(
                id = UUID.randomUUID().toString(),
                points = snapshot.inProgressPath,
                strokeWidth = snapshot.currentStrokeWidth
            )
            _state.update { state ->
                state.copy(
                    strokes = state.strokes + stroke,
                    inProgressPath = emptyList(),
                    undoStack = state.undoStack + listOf(state.strokes),
                    redoStack = emptyList()
                )
            }
        } catch (e: Exception) {
            LogManager.e(TAG, "finishPath failed", e)
        }
    }

    fun undo() {
        try {
            _state.update { state ->
                if (state.undoStack.isEmpty()) return@update state
                val previous = state.undoStack.last()
                state.copy(
                    strokes = previous,
                    inProgressPath = emptyList(),
                    undoStack = state.undoStack.dropLast(1),
                    redoStack = listOf(state.strokes) + state.redoStack
                )
            }
        } catch (e: Exception) {
            LogManager.e(TAG, "undo failed", e)
        }
    }

    fun redo() {
        try {
            _state.update { state ->
                if (state.redoStack.isEmpty()) return@update state
                val next = state.redoStack.first()
                state.copy(
                    strokes = next,
                    inProgressPath = emptyList(),
                    undoStack = state.undoStack + listOf(state.strokes),
                    redoStack = state.redoStack.drop(1)
                )
            }
        } catch (e: Exception) {
            LogManager.e(TAG, "redo failed", e)
        }
    }

    fun clear() {
        try {
            _state.update { state ->
                if (state.strokes.isEmpty()) return@update state
                state.copy(
                    strokes = emptyList(),
                    inProgressPath = emptyList(),
                    undoStack = state.undoStack + listOf(state.strokes),
                    redoStack = emptyList()
                )
            }
        } catch (e: Exception) {
            LogManager.e(TAG, "clear failed", e)
        }
    }

    fun export(context: Context, output: Uri) {
        val snapshot = _state.value
        if (snapshot.strokes.isEmpty() || snapshot.exporting) return
        val size = canvasSize
        if (size == IntSize.Zero) {
            LogManager.w(TAG, "export: canvas size unknown")
            _state.update { it.copy(exportMessage = "Export failed: canvas not ready") }
            return
        }
        _state.update { it.copy(exporting = true, exportMessage = null) }
        viewModelScope.launch(Dispatchers.IO) {
            val result = SignatureExporter.export(
                context = context,
                output = output,
                strokes = snapshot.strokes,
                canvasSize = size
            )
            _state.update {
                it.copy(
                    exporting = false,
                    exportMessage = result.fold(
                        onSuccess = { "Signature saved" },
                        onFailure = { e -> "Export failed: ${e.message}" }
                    )
                )
            }
        }
    }

    fun consumeExportMessage() {
        _state.update { it.copy(exportMessage = null) }
    }
}
