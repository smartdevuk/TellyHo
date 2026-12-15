package app.tellyho.player

import android.view.ViewConfiguration
import androidx.compose.foundation.focusable
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// A null time identifies the channel column. Timeline moves retain the same instant across rows.
internal data class GuidePosition(val channelId: String, val time: Long?, val programmeStart: Long? = null)

internal class FireTvGuideNavigation(private val scope: CoroutineScope, initial: GuidePosition?) {
    var pending by mutableStateOf(initial)
        private set
    private var focused: GuidePosition? = null
    private var owner: FocusRequester? = null
    private var pageBoundary: GuidePosition? = null
    private var leftPressedAt: Long? = null
    private var leftChannelId: String? = null
    private var leftTimer: Job? = null
    private var longLeftHandled = false
    private val parking = FocusRequester()

    fun parkFocus() = parking.requestFocus()

    fun parkingTarget(): Modifier = Modifier.focusRequester(parking).focusProperties { canFocus = pending != null }.focusable()

    fun resolve(programmes: List<Programme>, position: GuidePosition): Programme? {
        val time = position.time ?: return null
        return programmes.find { it.start == position.programmeStart } ?: programmes.firstOrNull { it.current(time) }
    }

    fun channelsChanged(channels: List<Channel>) {
        pending?.let { target -> if (channels.none { it.id == target.channelId }) pending = null }
        val boundary = pageBoundary ?: return
        val row = channels.indexOfFirst { it.id == boundary.channelId }
        val next = channels.getOrNull(row + 1)
        if (row < 0 || (pending ?: focused)?.channelId != boundary.channelId) {
            pageBoundary = null
        } else if (next != null) {
            pending = GuidePosition(next.id, boundary.time)
            pageBoundary = null
        }
    }

    fun key(event: KeyEvent, channels: List<Channel>, entryTime: Long, hasMore: Boolean,
            schedule: (Channel) -> List<Programme>, more: () -> Unit): Boolean {
        val position = pending ?: focused ?: return false
        if (event.key == Key.DirectionLeft) return left(event, position) {
            val channel = channels.find { it.id == position.channelId } ?: return@left
            val programmes = schedule(channel)
            val at = resolve(programmes, position)?.start ?: position.time ?: return@left
            programmes.lastOrNull { it.start < at }?.let {
                pending = GuidePosition(channel.id, it.start, it.start)
            }
        }
        if (event.type != KeyEventType.KeyDown) return false
        clearLeft()
        val row = channels.indexOfFirst { it.id == position.channelId }
        val channel = channels.getOrNull(row) ?: return false
        when (event.key) {
            Key.DirectionUp, Key.DirectionDown -> {
                val adjacent = row + if (event.key == Key.DirectionUp) -1 else 1
                if (adjacent < 0) {
                    pageBoundary = null
                    return false
                }
                val next = channels.getOrNull(adjacent)
                if (next != null) {
                    pageBoundary = null
                    pending = GuidePosition(next.id, position.time)
                } else if (hasMore && pageBoundary == null) {
                    pageBoundary = position
                    more()
                }
            }
            Key.DirectionRight -> {
                pageBoundary = null
                if (position.time == null) pending = GuidePosition(channel.id, entryTime)
                else {
                    val programmes = schedule(channel)
                    val at = resolve(programmes, position)?.start ?: position.time
                    programmes.firstOrNull { it.start > at }?.let {
                        pending = GuidePosition(channel.id, it.start, it.start)
                    }
                }
            }
            else -> {
                pageBoundary = null
                return false
            }
        }
        return true
    }

    private fun left(event: KeyEvent, position: GuidePosition, shortPress: () -> Unit): Boolean {
        val native = event.nativeKeyEvent
        val timeout = ViewConfiguration.getLongPressTimeout().toLong()
        if (event.type == KeyEventType.KeyDown && native.repeatCount == 0 && native.downTime != leftPressedAt) {
            clearLeft()
        }
        if (leftPressedAt == null) {
            if (position.time == null || event.type != KeyEventType.KeyDown) return false
            pageBoundary = null
            leftPressedAt = native.downTime
            leftChannelId = position.channelId
            leftTimer = scope.launch {
                delay(timeout)
                longLeft()
            }
        }
        if (native.isCanceled) {
            clearLeft()
            return true
        }
        if (native.isLongPress || native.repeatCount > 0 || native.eventTime - native.downTime >= timeout) longLeft()
        if (event.type == KeyEventType.KeyUp) {
            if (!longLeftHandled) shortPress()
            clearLeft()
        }
        return true
    }

    private fun longLeft() {
        if (longLeftHandled) return
        val current = pending ?: focused ?: return
        if (current.channelId == leftChannelId && current.time != null) pending = GuidePosition(current.channelId, null)
        longLeftHandled = true
    }

    private fun clearLeft() {
        leftTimer?.cancel()
        leftTimer = null
        leftPressedAt = null
        leftChannelId = null
        longLeftHandled = false
    }

    @Composable fun cell(channelId: String, timeline: Boolean, programme: Programme?, slot: GuidePosition?,
                         requested: GuidePosition?): Modifier {
        val focus = remember { FocusRequester() }
        fun claim() {
            if (leftChannelId != null && leftChannelId != channelId) clearLeft()
            val destination = pending?.takeIf { it.channelId == channelId && (it.time != null) == timeline }
            val retained = focused?.takeIf { owner === focus }
            val time = if (timeline) destination?.time ?: retained?.time ?: slot?.time ?: programme?.start else null
            focused = GuidePosition(channelId, time, programme?.start)
            owner = focus
            // Focus can also enter an ordinary tile from the toolbar or an accessibility service.
            if (timeline && slot == null && pending == null) pending = focused
        }
        if (slot != null) SideEffect {
            if (owner === focus && pending == null) focused = slot.copy(programmeStart = programme?.start)
        }
        if (requested != null) LaunchedEffect(requested) {
            if (pending == requested && focus.requestFocus()) {
                claim()
                pending = null
            }
        }
        return Modifier.focusRequester(focus).onFocusChanged {
            if (it.isFocused) claim()
            else if (owner === focus) {
                owner = null
                focused = null
            }
        }
    }
}
