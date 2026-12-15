package app.tellyho.player

import android.view.ViewConfiguration
import android.view.KeyEvent as AndroidKey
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

// Lives above the two layouts. Keep data here, never a focus requester from the previous tree.
class FireTvGuideSession {
    internal var position: GuidePosition? = null
    internal var row = 0
    internal var timeline: Long? = null
    internal var inRail by mutableStateOf(false)
    internal var request by mutableIntStateOf(0)
    internal var tools by mutableStateOf(false)
    var highlighted by mutableStateOf<Pair<Channel, Programme?>?>(null)
        internal set

    fun openTools() { tools = true }
    fun focusGrid() { inRail = false; request++ }
    fun focusRail() { inRail = true; tools = false; request++ }
    fun focusChannel(id: String) {
        tools = false
        position = GuidePosition(id, null)
        row = 0
        timeline = null
        highlighted = null
        focusGrid()
    }
}

internal class FireTvGuideNavigation(private val scope: CoroutineScope, private val session: FireTvGuideSession,
                                     private val speed: FireTvScrollSpeed) {
    var pending by mutableStateOf<GuidePosition?>(null)
        private set
    private var focused by mutableStateOf<GuidePosition?>(null)
    val position get() = pending ?: focused ?: session.position
    private var owner: FocusRequester? = null
    private var pageBoundary: GuidePosition? = null
    private var pageStep = 1
    private var lastRepeat = 0L
    private var selected: Pair<GuidePosition, Programme?>? = null
    private var selectTimer: Job? = null
    private var leftPressedAt: Long? = null
    private var leftChannelId: String? = null
    private var leftTimer: Job? = null
    private var longLeftHandled = false
    private val parking = FocusRequester()

    fun parkFocus() = parking.requestFocus()

    fun parkingTarget(): Modifier = Modifier.focusRequester(parking).focusProperties { canFocus = pending != null }.focusable()

    fun resolve(programmes: List<Programme>, position: GuidePosition): Programme? {
        val time = position.time ?: return null
        return programmes.find { it.start == position.programmeStart && it.current(time) }
            ?: programmes.firstOrNull { it.current(time) }
    }

    fun restore(channels: List<Channel>, playingId: String?, start: Long, end: Long) {
        clearLeft()
        cancelSelection()
        pageBoundary = null
        if (session.inRail || channels.isEmpty()) {
            pending = null
            return
        }
        val previous = session.position
        val channel = channels.find { it.id == (previous?.channelId ?: playingId) }
            ?: channels[session.row.coerceIn(channels.indices)]
        val time = previous?.time?.takeIf { it in start until end }
        session.timeline = session.timeline?.takeIf { it in start until end }
        pending = GuidePosition(channel.id, time, previous?.programmeStart?.takeIf { time != null })
    }

    fun channelsChanged(channels: List<Channel>, reachedEnd: Boolean, failed: Boolean) {
        if (failed) pageBoundary = null
        val cursor = position ?: return
        val index = channels.indexOfFirst { it.id == cursor.channelId }
        if (index < 0) {
            pageBoundary = null
            if (channels.isNotEmpty() && !session.inRail) {
                pending = GuidePosition(channels[session.row.coerceIn(channels.indices)].id, cursor.time)
            }
            return
        }
        session.row = index
        val boundary = pageBoundary ?: return
        if (cursor.channelId == boundary.channelId && !session.inRail && index < channels.lastIndex) {
            pending = GuidePosition(channels[minOf(index + pageStep, channels.lastIndex)].id, boundary.time)
        }
        if (cursor.channelId != boundary.channelId || index < channels.lastIndex || reachedEnd) pageBoundary = null
    }

    fun key(event: KeyEvent, channels: List<Channel>, entryTime: Long, timelineEnd: Long, hasMore: Boolean, pageSize: Int,
            schedule: (Channel) -> List<Programme>, more: () -> Unit, groups: () -> Unit, toolbar: () -> Unit,
            choose: (Channel, Programme?, Boolean, Boolean) -> Unit): Boolean {
        val native = event.nativeKeyEvent
        val direction = when (native.keyCode) {
            AndroidKey.KEYCODE_MEDIA_REWIND -> -pageSize
            AndroidKey.KEYCODE_MEDIA_FAST_FORWARD -> pageSize
            AndroidKey.KEYCODE_DPAD_UP -> -1
            AndroidKey.KEYCODE_DPAD_DOWN -> 1
            AndroidKey.KEYCODE_DPAD_LEFT, AndroidKey.KEYCODE_DPAD_RIGHT -> 0
            AndroidKey.KEYCODE_DPAD_CENTER, AndroidKey.KEYCODE_ENTER, AndroidKey.KEYCODE_NUMPAD_ENTER ->
                return select(native, channels, schedule, choose)
            else -> return false
        }
        cancelSelection()
        val position = position ?: return true
        if (event.key == Key.DirectionLeft) return left(event, position) {
            if (position.time == null) groups()
            else {
                val channel = channels.find { it.id == position.channelId } ?: return@left
                val programmes = schedule(channel)
                val at = resolve(programmes, position)?.start ?: position.time
                programmes.lastOrNull { it.start < at }?.let {
                    pending = GuidePosition(channel.id, it.start, it.start)
                }
            }
        }
        if (event.type != KeyEventType.KeyDown || native.isCanceled) return true
        clearLeft()
        val row = channels.indexOfFirst { it.id == position.channelId }
        val channel = channels.getOrNull(row) ?: return true
        if (direction != 0) {
            val interval = if (native.eventTime - native.downTime > 1800L) speed.repeatMillis / 2 else speed.repeatMillis
            if (native.repeatCount > 2 && native.eventTime - lastRepeat < interval) return true
            lastRepeat = native.eventTime
            val adjacent = (row + direction).coerceIn(channels.indices)
            if (row == 0 && position.time == null && event.key == Key.DirectionUp && native.repeatCount == 0) {
                pageBoundary = null
                toolbar()
            } else if (row + direction > channels.lastIndex && hasMore) {
                if (pageBoundary == null) {
                    pageBoundary = position
                    pageStep = direction
                    more()
                }
            } else if (adjacent != row) {
                pageBoundary = null
                pending = GuidePosition(channels[adjacent].id, position.time)
            }
        } else {
            pageBoundary = null
            if (position.time == null) pending = GuidePosition(channel.id, session.timeline ?: entryTime)
            else {
                val programmes = schedule(channel)
                val programme = resolve(programmes, position)
                val at = programme?.start ?: position.time
                val next = programmes.firstOrNull { it.start > at }
                // A not-yet-loaded schedule must not trap the viewer on the last known show.
                val time = next?.start ?: programme?.end ?: (position.time + 1_800_000)
                if (time < timelineEnd) pending = GuidePosition(channel.id, time, next?.start)
            }
        }
        return true
    }

    private fun cancelSelection() {
        selectTimer?.cancel()
        selectTimer = null
        selected = null
    }

    // Only activate the tile the viewer pressed. A late EPG response must never tune a different show.
    private fun select(event: AndroidKey, channels: List<Channel>, schedule: (Channel) -> List<Programme>,
                       choose: (Channel, Programme?, Boolean, Boolean) -> Unit): Boolean {
        val at = focused
        if (pending != null || at == null || event.isCanceled) { cancelSelection(); return true }
        val channel = channels.firstOrNull { it.id == at.channelId } ?: return true
        val programme = if (at.time != null) resolve(schedule(channel), at) else null
        val timeout = ViewConfiguration.getLongPressTimeout().toLong()
        fun activate(held: Boolean) {
            val valid = selected == (at to programme) && focused == at && pending == null
            cancelSelection()
            if (valid) choose(channel, programme, at.time != null, held)
        }
        if (event.action == AndroidKey.ACTION_DOWN && event.repeatCount == 0) {
            clearLeft()
            cancelSelection()
            selected = at to programme
            selectTimer = scope.launch { delay(timeout); activate(true) }
        } else if (event.isLongPress || event.eventTime - event.downTime >= timeout) activate(true)
        else if (event.action == AndroidKey.ACTION_UP) activate(false)
        return true
    }

    private fun left(event: KeyEvent, position: GuidePosition, shortPress: () -> Unit): Boolean {
        val native = event.nativeKeyEvent
        val timeout = ViewConfiguration.getLongPressTimeout().toLong()
        if (event.type == KeyEventType.KeyDown && native.repeatCount == 0 && native.downTime != leftPressedAt) {
            clearLeft()
        }
        if (leftPressedAt == null) {
            if (event.type != KeyEventType.KeyDown || native.repeatCount > 0) return true
            pageBoundary = null
            leftPressedAt = native.downTime
            leftChannelId = position.channelId
            if (position.time != null) leftTimer = scope.launch {
                delay(timeout)
                longLeft()
            }
        }
        if (native.isCanceled) {
            clearLeft()
            return true
        }
        if (native.isLongPress || native.eventTime - native.downTime >= timeout) longLeft()
        if (event.type == KeyEventType.KeyUp) {
            if (!longLeftHandled) shortPress()
            clearLeft()
        }
        return true
    }

    private fun longLeft() {
        if (longLeftHandled) return
        val current = pending ?: focused ?: return
        if (current.channelId == leftChannelId && current.time != null) {
            session.timeline = current.time
            pending = GuidePosition(current.channelId, null)
        }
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
            session.position = focused
            if (time != null) session.timeline = time
            session.inRail = false
            owner = focus
            // Focus can also enter an ordinary tile from the toolbar or an accessibility service.
            if (timeline && slot == null && pending == null) pending = focused
        }
        if (slot != null) SideEffect {
            if (owner === focus && pending == null) {
                if (selected != null && selected?.second != programme) cancelSelection()
                focused = slot.copy(programmeStart = programme?.start)
                session.position = focused
            }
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
                cancelSelection()
                focused = null
            }
        }
    }
}
