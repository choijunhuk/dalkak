package app.dalkak.ui.screens

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun CodeEditor(
    value: TextFieldValue,
    errorLines: Set<Int>,
    readOnly: Boolean,
    onValueChange: (TextFieldValue) -> Unit,
    focus: FocusRequester,
    onLineTops: (List<Float>) -> Unit,
) {
    val density = LocalDensity.current
    val codeStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 22.sp)
    val lineStarts = remember(value.text) {
        buildList {
            add(0)
            value.text.forEachIndexed { index, character -> if (character == '\n') add(index + 1) }
        }
    }
    var baselines by remember { mutableStateOf(emptyList<Float>()) }
    var layoutHeight by remember { mutableStateOf(0) }
    val gutterColor = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
    val errorColor = MaterialTheme.colorScheme.error.toArgb()
    val gutterHeight = maxOf(360.dp, with(density) { layoutHeight.toDp() })
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Canvas(Modifier.width(44.dp).height(gutterHeight)) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textAlign = Paint.Align.RIGHT
                typeface = Typeface.MONOSPACE
                textSize = with(density) { 14.sp.toPx() }
            }
            baselines.forEachIndexed { index, baseline ->
                paint.color = gutterColor
                drawContext.canvas.nativeCanvas.drawText((index + 1).toString(), size.width - 12.dp.toPx(), baseline, paint)
                if (index + 1 in errorLines) {
                    paint.color = errorColor
                    drawContext.canvas.nativeCanvas.drawCircle(size.width - 5.dp.toPx(), baseline - 5.dp.toPx(), 2.dp.toPx(), paint)
                }
            }
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            readOnly = readOnly,
            textStyle = codeStyle.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            modifier = Modifier.weight(1f).heightIn(min = 360.dp).focusRequester(focus),
            onTextLayout = { result ->
                val visualLines = lineStarts.map { result.getLineForOffset(it) }
                val newBaselines = visualLines.map(result::getLineBaseline)
                if (baselines != newBaselines) baselines = newBaselines
                val newTops = visualLines.map(result::getLineTop)
                onLineTops(newTops)
                if (layoutHeight != result.size.height) layoutHeight = result.size.height
            },
        )
    }
}
