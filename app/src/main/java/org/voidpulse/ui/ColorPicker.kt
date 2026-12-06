package org.voidpulse.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.voidpulse.ui.theme.VoidTheme
import org.voidpulse.ui.theme.rememberShape

/**
 * HSV colour picker for the accent.
 *
 * The desktop uses Qt's non-native QColorDialog (settings_popup.py:617) so the
 * accent can be anything, and repaints live as the picker moves. A fixed set of
 * swatches would be a downgrade, so this is a real picker: a saturation/value
 * field over a hue strip, updating the whole app as it is dragged.
 */
@Composable
fun AccentColorDialog(
    initial: Int,
    onPick: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val p = VoidTheme.palette
    val startHsv = remember {
        FloatArray(3).also { android.graphics.Color.colorToHSV(initial, it) }
    }
    var hue by remember { mutableFloatStateOf(startHsv[0]) }
    var sat by remember { mutableFloatStateOf(startHsv[1]) }
    var value by remember { mutableFloatStateOf(startHsv[2]) }

    val current = Color(android.graphics.Color.HSVToColor(floatArrayOf(hue, sat, value)))

    // Live: the app repaints as the finger moves, like the desktop picker.
    LaunchedEffect(hue, sat, value) { onPick(current.toArgb()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Accent rengi") },
        text = {
            Column {
                // Saturation across, value down -- the standard field.
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(180.dp)
                        .clip(rememberShape(12.dp))
                        .background(Color(android.graphics.Color.HSVToColor(
                            floatArrayOf(hue, 1f, 1f)
                        )))
                        .pointerInput(Unit) {
                            fun update(o: Offset) {
                                sat = (o.x / size.width).coerceIn(0f, 1f)
                                value = 1f - (o.y / size.height).coerceIn(0f, 1f)
                            }
                            detectTapGestures { update(it) }
                        }
                        .pointerInput(Unit) {
                            detectDragGestures { change, _ ->
                                sat = (change.position.x / size.width).coerceIn(0f, 1f)
                                value = 1f - (change.position.y / size.height).coerceIn(0f, 1f)
                            }
                        },
                ) {
                    Box(Modifier.matchParentSize().background(
                        Brush.horizontalGradient(listOf(Color.White, Color.Transparent))
                    ))
                    Box(Modifier.matchParentSize().background(
                        Brush.verticalGradient(listOf(Color.Transparent, Color.Black))
                    ))
                }

                Spacer(Modifier.height(12.dp))
                HueStrip(hue) { hue = it }

                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(34.dp).clip(rememberShape(17.dp)).background(current)
                            .border(1.dp, p.border, rememberShape(17.dp))
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "#%06X".format(current.toArgb() and 0xFFFFFF),
                        color = p.fg2, fontSize = 12.sp,
                    )
                    Spacer(Modifier.weight(1f))
                    PRESETS.forEach { argb ->
                        Box(
                            Modifier
                                .size(22.dp)
                                .padding(end = 4.dp)
                                .clip(rememberShape(11.dp))
                                .background(Color(argb))
                                .clickable {
                                    val h = FloatArray(3)
                                    android.graphics.Color.colorToHSV(argb, h)
                                    hue = h[0]; sat = h[1]; value = h[2]
                                },
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Tamam") } },
        dismissButton = {
            TextButton(onClick = { onPick(initial); onDismiss() }) { Text("Geri al") }
        },
    )
}

@Composable
private fun HueStrip(hue: Float, onHue: (Float) -> Unit) {
    val shape = rememberShape(9.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .height(18.dp)
            .clip(shape)
            .pointerInput(Unit) {
                detectTapGestures { onHue((it.x / size.width).coerceIn(0f, 1f) * 360f) }
            }
            .pointerInput(Unit) {
                detectDragGestures { change, _ ->
                    onHue((change.position.x / size.width).coerceIn(0f, 1f) * 360f)
                }
            },
    ) {
        Canvas(Modifier.matchParentSize()) {
            // Six stops is enough for a smooth sweep and avoids building a
            // 360-entry gradient on every recomposition.
            val stops = (0..6).map { Color(android.graphics.Color.HSVToColor(
                floatArrayOf(it * 60f, 1f, 1f)
            )) }
            drawRect(Brush.horizontalGradient(stops))
            val x = (hue / 360f) * size.width
            drawLine(Color.White, Offset(x, 0f), Offset(x, size.height), strokeWidth = 3f)
        }
    }
}

private val PRESETS = listOf(
    0xFFE03030.toInt(), 0xFFE0559B.toInt(), 0xFF9B59E0.toInt(),
    0xFF3D7BE0.toInt(), 0xFF17A2A2.toInt(), 0xFF3FA34D.toInt(),
)
