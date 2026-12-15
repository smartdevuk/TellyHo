package app.tellyho.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

@Composable internal fun Modifier.fireTvFocus(): Modifier {
    if (!BuildConfig.IS_FIRE_TV) return this
    var focused by remember { mutableStateOf(false) }
    return focusProperties { canFocus = true }.onFocusChanged { focused = it.isFocused }.drawWithContent {
        drawContent()
        // Read focus at draw time so a D-pad move only repaints the old and new targets.
        if (!focused || size.minDimension <= 0f) return@drawWithContent
        val radius = minOf(7.dp.toPx(), size.minDimension / 2)
        drawRoundRect(Mint, cornerRadius = CornerRadius(radius), alpha = .12f)
        val thickness = minOf(2.5.dp.toPx(), size.minDimension / 2)
        val inset = thickness / 2
        val bounds = Size(size.width - thickness, size.height - thickness)
        val corner = CornerRadius(radius - inset)
        val origin = Offset(inset, inset)
        if (size.minDimension > thickness * 3) {
            drawRoundRect(Background, Offset(thickness, thickness), Size(size.width - thickness * 2, size.height - thickness * 2),
                CornerRadius(radius - thickness), alpha = .6f, style = Stroke(thickness))
        }
        drawRoundRect(Mint, origin, bounds, corner, style = Stroke(thickness))
    }
}
