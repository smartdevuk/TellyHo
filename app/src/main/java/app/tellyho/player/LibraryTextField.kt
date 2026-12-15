package app.tellyho.player

import android.view.KeyEvent
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first

@Composable
internal fun LibraryTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: (@Composable () -> Unit)? = null,
    placeholder: (@Composable () -> Unit)? = null,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    supportingText: (@Composable () -> Unit)? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    singleLine: Boolean = true,
) {
    var editing by remember { mutableStateOf(false) }
    val interactions = remember { MutableInteractionSource() }
    val keyboard = LocalSoftwareKeyboardController.current
    val remote = if (BuildConfig.IS_FIRE_TV) {
        val focus = LocalFocusManager.current
        val field = remember { FocusRequester() }
        val ime = WindowInsets.ime
        val density = LocalDensity.current
        var focused by remember { mutableStateOf(false) }
        fun edit() {
            field.requestFocus()
            if (editing) keyboard?.show() else editing = true
        }
        LaunchedEffect(interactions) {
            interactions.interactions.collect { if (it is PressInteraction.Release) edit() }
        }
        LaunchedEffect(editing) {
            if (editing) {
                snapshotFlow { ime.getBottom(density) > 0 }.dropWhile { !it }.first { !it }
                editing = false
            }
        }
        Modifier.focusRequester(field).onFocusChanged {
            focused = it.isFocused
            if (!focused) editing = false
        }.onPreviewKeyEvent {
            if (!focused) return@onPreviewKeyEvent false
            val event = it.nativeKeyEvent
            val caretKey = event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
            if (editing && caretKey && ime.getBottom(density) > 0) return@onPreviewKeyEvent false
            val direction = when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> FocusDirection.Up
                KeyEvent.KEYCODE_DPAD_DOWN -> FocusDirection.Down
                KeyEvent.KEYCODE_DPAD_LEFT -> FocusDirection.Left
                KeyEvent.KEYCODE_DPAD_RIGHT -> FocusDirection.Right
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) edit()
                    return@onPreviewKeyEvent true
                }
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                    if (!editing) return@onPreviewKeyEvent false
                    if (event.action == KeyEvent.ACTION_UP) {
                        editing = false
                        keyboard?.hide()
                    }
                    return@onPreviewKeyEvent true
                }
                else -> return@onPreviewKeyEvent false
            }
            if (event.action == KeyEvent.ACTION_DOWN) focus.moveFocus(direction)
            true
        }.semantics { onClick { edit(); true } }
    } else Modifier

    OutlinedTextField(
        value = value, onValueChange = onValueChange, modifier = modifier.then(remote),
        label = label, placeholder = placeholder, leadingIcon = leadingIcon, trailingIcon = trailingIcon,
        supportingText = supportingText, visualTransformation = visualTransformation,
        keyboardOptions = if (BuildConfig.IS_FIRE_TV && singleLine && keyboardOptions.imeAction in listOf(ImeAction.Default, ImeAction.Unspecified)) {
            keyboardOptions.copy(imeAction = ImeAction.Done)
        } else keyboardOptions,
        singleLine = singleLine, interactionSource = interactions,
        shape = RoundedCornerShape(15.dp),
        readOnly = BuildConfig.IS_FIRE_TV && !editing,
        keyboardActions = if (BuildConfig.IS_FIRE_TV) KeyboardActions(onDone = { editing = false; keyboard?.hide() }) else KeyboardActions.Default,
    )
}
