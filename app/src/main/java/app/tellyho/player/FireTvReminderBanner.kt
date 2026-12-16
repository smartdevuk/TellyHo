package app.tellyho.player

import android.view.KeyEvent
import android.view.WindowManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import kotlinx.coroutines.delay

@Composable internal fun FireTvReminderBanner(reminder: ProgrammeReminder, watch: () -> Unit,
                                             dismiss: () -> Unit, seen: () -> Unit) {
    key(reminder.id) { ReminderPrompt(reminder, watch, dismiss, seen) }
}

@Composable private fun ReminderPrompt(reminder: ProgrammeReminder, watch: () -> Unit,
                                       dismiss: () -> Unit, seen: () -> Unit) {
    var finished by remember { mutableStateOf(false) }
    if (finished) return
    fun finish(action: () -> Unit) {
        if (finished) return
        finished = true
        action()
    }
    // The separate window keeps the guide or player focused behind the banner. Closing it
    // returns control to the same row without activating the video or chasing a focus request.
    Dialog(onDismissRequest = { finish(dismiss) }, properties = DialogProperties(usePlatformDefaultWidth = false,
        dismissOnClickOutside = false)) {
        val window = (LocalView.current.parent as DialogWindowProvider).window
        DisposableEffect(window) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            onDispose {}
        }
        val watchButton = remember { FocusRequester() }
        val dismissButton = remember { FocusRequester() }
        var watchFocused by remember { mutableStateOf(true) }
        var pressed by remember { mutableIntStateOf(0) }
        var seconds by remember { mutableIntStateOf(10) }
        val timeout by rememberUpdatedState(seen)
        LaunchedEffect(Unit) {
            watchButton.requestFocus()
            while (seconds > 0) {
                delay(1000)
                seconds--
            }
            finish(timeout)
        }
        fun navigate(event: KeyEvent): Boolean {
            val code = event.keyCode
            val down = event.action == KeyEvent.ACTION_DOWN
            val back = code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE
            if (event.isCanceled || event.repeatCount > 0) {
                pressed = 0
                return true
            }
            if (down) {
                pressed = code
                when (code) {
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP -> watchButton.requestFocus()
                    KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN -> dismissButton.requestFocus()
                }
            } else if (event.action == KeyEvent.ACTION_UP) {
                // A held Select or an orphaned key-up from before the reminder must never tune.
                val activate = pressed == code && !event.held
                pressed = 0
                if (activate && back) finish(dismiss)
                else if (activate && code.isSelectButton) finish(if (watchFocused) watch else dismiss)
            }
            return true
        }
        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(24.dp),
            contentAlignment = Alignment.BottomCenter) {
            Surface(Modifier.widthIn(max = 560.dp).fillMaxWidth().onPreviewKeyEvent { navigate(it.nativeKeyEvent) }
                .semantics { contentDescription = "Programme reminder" },
                color = Panel, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, Line), shadowElevation = 8.dp) {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(Icons.Outlined.NotificationsActive, null, tint = Mint, modifier = Modifier.size(15.dp))
                            Text(if (System.currentTimeMillis() < reminder.start) "Starting soon" else "Now showing",
                                color = Mint, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            Text("·  Closes in ${seconds}s", color = Muted, fontSize = 12.sp)
                        }
                        Text(reminder.title, fontWeight = FontWeight.Bold, fontSize = 16.sp, lineHeight = 19.sp,
                            maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(vertical = 3.dp))
                        Text("${reminder.channelName} · ${clock(reminder.start)}", color = Muted, fontSize = 12.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    @Composable fun action(label: String, focused: Boolean, target: FocusRequester, choose: () -> Unit) {
                        TextButton(onClick = { finish(choose) }, shape = RoundedCornerShape(8.dp),
                            colors = ButtonDefaults.textButtonColors(containerColor = if (focused) Mint else Tile,
                                contentColor = if (focused) Background else Foreground),
                            modifier = Modifier.focusRequester(target).onFocusChanged {
                                if (it.isFocused) watchFocused = target === watchButton
                            }.fireTvFocus()) {
                            Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    action("Watch", watchFocused, watchButton, watch)
                    action("Dismiss", !watchFocused, dismissButton, dismiss)
                }
            }
        }
    }
}
