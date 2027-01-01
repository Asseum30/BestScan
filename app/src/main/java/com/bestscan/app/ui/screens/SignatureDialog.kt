package com.bestscan.app.ui.screens

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint as AndroidPaint
import android.graphics.Path as AndroidPath
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.bestscan.app.i18n.LocalAppStrings

private data class SignatureStroke(
    val points: List<Offset>,
    val color: Color
)

@Composable
fun SignatureDialog(
    onDismiss: () -> Unit,
    onSignatureConfirmed: (Bitmap) -> Unit
) {
    val s = LocalAppStrings.current
    val strokes = remember { mutableStateListOf<SignatureStroke>() }
    var currentPoints by remember { mutableStateOf<List<Offset>>(emptyList()) }
    var selectedColor by remember { mutableStateOf(Color(0xFF0F172A)) }
    var canvasSize by remember { mutableStateOf(IntSize(600, 300)) }

    val inkColors = listOf(
        Color(0xFF0F172A),
        Color(0xFF1D4ED8),
        Color(0xFFB91C1C)
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(s.signatureTitle) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = s.signatureSubtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(s.penColor, style = MaterialTheme.typography.labelMedium)
                    inkColors.forEach { color ->
                        val isSelected = selectedColor == color
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(color)
                                .border(
                                    width = if (isSelected) 3.dp else 1.dp,
                                    color = if (isSelected) MaterialTheme.colorScheme.primary else Color.LightGray,
                                    shape = CircleShape
                                )
                                .clickable { selectedColor = color }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(200.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White)
                        .border(1.5.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
                        .onSizeChanged { canvasSize = it }
                ) {
                    Canvas(
                        modifier = Modifier
                            .matchParentSize()
                            .pointerInput(selectedColor) {
                                detectDragGestures(
                                    onDragStart = { offset -> currentPoints = listOf(offset) },
                                    onDrag = { change, _ ->
                                        change.consume()
                                        currentPoints = currentPoints + change.position
                                    },
                                    onDragEnd = {
                                        if (currentPoints.isNotEmpty()) {
                                            strokes.add(SignatureStroke(currentPoints, selectedColor))
                                            currentPoints = emptyList()
                                        }
                                    },
                                    onDragCancel = { currentPoints = emptyList() }
                                )
                            }
                    ) {
                        val allToDraw = strokes + if (currentPoints.isNotEmpty()) {
                            listOf(SignatureStroke(currentPoints, selectedColor))
                        } else {
                            emptyList()
                        }

                        allToDraw.forEach { stroke ->
                            if (stroke.points.size == 1) {
                                drawCircle(color = stroke.color, radius = 4f, center = stroke.points.first())
                            } else if (stroke.points.size > 1) {
                                val path = Path().apply {
                                    moveTo(stroke.points.first().x, stroke.points.first().y)
                                    for (i in 1 until stroke.points.size) {
                                        lineTo(stroke.points[i].x, stroke.points[i].y)
                                    }
                                }
                                drawPath(
                                    path = path,
                                    color = stroke.color,
                                    style = Stroke(width = 8f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                                )
                            }
                        }
                    }

                    if (strokes.isEmpty() && currentPoints.isEmpty()) {
                        Text(
                            text = s.signHere,
                            color = Color.LightGray,
                            modifier = Modifier.align(Alignment.Center)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    OutlinedButton(
                        onClick = {
                            strokes.clear()
                            currentPoints = emptyList()
                        },
                        enabled = strokes.isNotEmpty()
                    ) {
                        Text(s.clearPad)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val width = canvasSize.width.coerceAtLeast(400)
                    val height = canvasSize.height.coerceAtLeast(200)
                    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    val canvas = AndroidCanvas(bitmap)
                    canvas.drawColor(android.graphics.Color.TRANSPARENT)

                    strokes.forEach { stroke ->
                        val paint = AndroidPaint().apply {
                            color = stroke.color.toArgb()
                            style = AndroidPaint.Style.STROKE
                            strokeWidth = 10f
                            strokeCap = AndroidPaint.Cap.ROUND
                            strokeJoin = AndroidPaint.Join.ROUND
                            isAntiAlias = true
                        }
                        if (stroke.points.size == 1) {
                            paint.style = AndroidPaint.Style.FILL
                            canvas.drawCircle(stroke.points[0].x, stroke.points[0].y, 5f, paint)
                        } else if (stroke.points.size > 1) {
                            val path = AndroidPath().apply {
                                moveTo(stroke.points[0].x, stroke.points[0].y)
                                for (i in 1 until stroke.points.size) {
                                    lineTo(stroke.points[i].x, stroke.points[i].y)
                                }
                            }
                            canvas.drawPath(path, paint)
                        }
                    }
                    onSignatureConfirmed(bitmap)
                },
                enabled = strokes.isNotEmpty()
            ) {
                Text(s.applySignature)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(s.cancel) }
        }
    )
}
