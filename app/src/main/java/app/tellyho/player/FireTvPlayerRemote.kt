package app.tellyho.player

import android.view.KeyEvent
import android.view.ViewConfiguration
import androidx.compose.runtime.*

internal enum class FireTvPlayerPanel { Video, Recent, Browser, Options, Versions }

internal val Int.isSelectButton: Boolean
    get() = this == KeyEvent.KEYCODE_DPAD_CENTER || this == KeyEvent.KEYCODE_ENTER || this == KeyEvent.KEYCODE_NUMPAD_ENTER

internal val KeyEvent.held: Boolean
    get() = isLongPress || eventTime - downTime >= ViewConfiguration.getLongPressTimeout()

internal fun List<Channel>.neighbours(index: Int, count: Int = 8): List<Channel> {
    val start = (index - count / 2).coerceIn(0, (size - count).coerceAtLeast(0))
    return subList(start, minOf(size, start + count))
}

/** A surfing gesture owns one snapshot of the group. Repeats never prepare a stream. */
internal class FireTvPlayerRemote(private val currentId: String) {
    var panel by mutableStateOf(FireTvPlayerPanel.Video)
    var notice by mutableStateOf("")
    var preview by mutableStateOf<Channel?>(null)
        private set
    private var button: Int? = null
    private var heldSelect = false
    private var lastStep = 0L
    private var index = -1
    private var lineup = emptyList<Channel>()
    private var group = ""

    fun cancel() {
        button = null
        heldSelect = false
        lineup = emptyList()
        preview = null
    }

    fun key(event: KeyEvent, videoFocused: Boolean, data: FireTvPlayerData, action: (FireTvAction) -> Unit,
            tune: (Channel) -> Unit): Boolean {
        val code = event.keyCode
        if (!code.isSelectButton && code != KeyEvent.KEYCODE_MENU && code !in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT) return false
        val down = event.action == KeyEvent.ACTION_DOWN
        if (button != code || down && event.repeatCount == 0) {
            if (!down || event.repeatCount != 0 || code != KeyEvent.KEYCODE_MENU && (panel != FireTvPlayerPanel.Video || !videoFocused)) return false
            cancel()
            button = code
            notice = ""
        }
        if (event.isCanceled) {
            cancel()
            return true
        }
        val assigned = data.preferences.action(code)
        if (assigned == FireTvAction.ChannelUp || assigned == FireTvAction.ChannelDown) {
            if (down && event.repeatCount == 0) {
                group = data.selectedGroup
                if (!data.loading) lineup = data.channels
                index = lineup.indexOfFirst { it.id == currentId }
                lastStep = event.eventTime
                step(assigned)
            } else if (down && event.held && event.eventTime - lastStep >= data.preferences.scrollSpeed.repeatMillis) {
                lastStep = event.eventTime
                step(assigned)
            } else if (!down) {
                val target = preview
                cancel()
                if (target == null) notice = if (data.loading) "Loading channels…" else "No channels in this group"
                else if (target.id != currentId && group == data.selectedGroup && !data.loading) {
                    data.channels.firstOrNull { it.id == target.id && it.available }?.let(tune)
                }
            }
            return true
        }
        if (code.isSelectButton && event.held && !heldSelect) {
            heldSelect = true
            action(data.preferences.action(code, held = true))
        }
        if (!down) {
            val activated = heldSelect
            cancel()
            if (!activated) action(assigned)
        }
        return true
    }

    private fun step(action: FireTvAction) {
        if (lineup.isEmpty()) return
        val delta = if (action == FireTvAction.ChannelUp) 1 else -1
        if (index == -1 && delta == -1) index = 0
        repeat(lineup.size) {
            index = (index + delta + lineup.size) % lineup.size
            val candidate = lineup[index]
            if (candidate.available && candidate.type == "live") {
                preview = candidate
                return
            }
        }
    }
}
