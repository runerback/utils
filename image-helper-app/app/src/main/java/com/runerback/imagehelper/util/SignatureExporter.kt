package com.runerback.imagehelper.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import com.runerback.imagehelper.model.SignatureStroke
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min

/**
 * Renders the signature strokes onto a transparent bitmap cropped to the
 * stroke bounds (plus [PADDING_PX]) at the same pixel size as on screen,
 * and writes it as a PNG into the stream behind [output].
 */
object SignatureExporter {

    private const val TAG = "SignatureExporter"

    private const val PADDING_PX = 24f

    suspend fun export(
        context: Context,
        output: Uri,
        strokes: List<SignatureStroke>,
        canvasSize: IntSize
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            require(strokes.isNotEmpty()) { "no strokes to export" }
            require(canvasSize.width > 0 && canvasSize.height > 0) { "invalid canvas size" }

            var left = Float.MAX_VALUE
            var top = Float.MAX_VALUE
            var right = -Float.MAX_VALUE
            var bottom = -Float.MAX_VALUE
            strokes.forEach { stroke ->
                val half = stroke.strokeWidth / 2
                stroke.points.forEach { p ->
                    left = min(left, p.x - half)
                    top = min(top, p.y - half)
                    right = max(right, p.x + half)
                    bottom = max(bottom, p.y + half)
                }
            }
            left = (left - PADDING_PX).coerceAtLeast(0f)
            top = (top - PADDING_PX).coerceAtLeast(0f)
            right = (right + PADDING_PX).coerceAtMost(canvasSize.width.toFloat())
            bottom = (bottom + PADDING_PX).coerceAtMost(canvasSize.height.toFloat())
            require(right > left && bottom > top) { "empty stroke bounds" }

            val outWidth = (right - left).toInt().coerceAtLeast(1)
            val outHeight = (bottom - top).toInt().coerceAtLeast(1)
            LogManager.i(TAG, "export start: ${strokes.size} strokes, ${outWidth}x$outHeight -> $output")

            val bitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.translate(-left, -top)

            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.BLACK
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.BLACK
                style = Paint.Style.FILL
            }
            strokes.forEach { stroke ->
                paint.strokeWidth = stroke.strokeWidth
                if (stroke.points.size == 1) {
                    // a zero-length path renders nothing; draw the round cap explicitly
                    val p = stroke.points[0]
                    canvas.drawCircle(p.x, p.y, stroke.strokeWidth / 2, fillPaint)
                } else {
                    canvas.drawPath(buildPath(stroke.points), paint)
                }
            }

            val stream = context.contentResolver.openOutputStream(output, "wt")
                ?: error("could not open output destination")
            stream.use {
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) {
                    error("could not encode PNG")
                }
            }
            bitmap.recycle()
        }.onFailure { LogManager.e(TAG, "export failed", it) }
            .onSuccess { LogManager.i(TAG, "exported ${strokes.size} strokes to $output") }
    }

    private fun buildPath(points: List<Offset>): Path {
        val path = Path()
        path.moveTo(points[0].x, points[0].y)
        for (i in 1 until points.size) {
            path.lineTo(points[i].x, points[i].y)
        }
        return path
    }
}
