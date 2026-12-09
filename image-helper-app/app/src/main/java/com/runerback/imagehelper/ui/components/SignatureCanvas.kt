package com.runerback.imagehelper.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.runerback.imagehelper.model.SignatureStroke

@OptIn(ExperimentalComposeUiApi::class) // historical touch samples
@Composable
fun SignatureCanvas(
    strokes: List<SignatureStroke>,
    inProgressPath: List<Offset>,
    currentStrokeWidth: Float,
    onStrokePoints: (List<Offset>) -> Unit,
    onStrokeEnd: () -> Unit,
    onSizeChanged: (IntSize) -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .background(Color.White)
            .border(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged(onSizeChanged)
                .pointerInput(Unit) {
                    // raw touch recording: down point immediately, then every
                    // move sample (history replayed) until finger lifts;
                    // no gesture detection, no touch slop
                    awaitPointerEventScope {
                        while (true) {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            onStrokePoints(listOf(down.position))
                            val pointerId = down.id
                            while (true) {
                                val change = awaitPointerEvent().changes
                                    .firstOrNull { it.id == pointerId } ?: break
                                val points = change.historical.map { it.position } + change.position
                                onStrokePoints(points)
                                if (!change.pressed) break
                            }
                            onStrokeEnd()
                        }
                    }
                }
        ) {
            strokes.forEach { stroke ->
                drawStroke(stroke.points, stroke.strokeWidth)
            }
            if (inProgressPath.isNotEmpty()) {
                drawStroke(inProgressPath, currentStrokeWidth)
            }
        }
    }
}

private fun DrawScope.drawStroke(points: List<Offset>, strokeWidth: Float) {
    if (points.isEmpty()) return
    if (points.size == 1) {
        drawCircle(color = Color.Black, radius = strokeWidth / 2, center = points[0])
        return
    }
    val path = Path().apply {
        moveTo(points[0].x, points[0].y)
        for (i in 1 until points.size) {
            lineTo(points[i].x, points[i].y)
        }
    }
    drawPath(
        path = path,
        color = Color.Black,
        style = Stroke(
            width = strokeWidth,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round
        )
    )
}
