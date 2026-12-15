package app.tellyho.player

import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

@Composable internal fun Modifier.fireTvFocus(): Modifier {
    if (!BuildConfig.IS_FIRE_TV) return this
    var focused by remember { mutableStateOf(false) }
    return focusProperties { canFocus = true }.onFocusChanged { focused = it.isFocused }
        .border(2.dp, if (focused) Mint else Color.Transparent, RoundedCornerShape(6.dp))
}
