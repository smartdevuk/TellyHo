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
    private data class Cursor(val position: GuidePosition, val row: Int, val timeline: Long?)
    private val saved = linkedMapOf<Filters, Cursor>()
    private var current: Filters? = null
    private var requestedChannel: GuidePosition? = null
    private var firstChannelRequested = false
    internal var position: GuidePosition? = null
    internal var row = 0
    internal var timeline: Long? = null
    internal var inRail by mutableStateOf(false)
    internal var request by mutableIntStateOf(0)
    internal var tools by mutableStateOf(false)
    var groups by mutableStateOf(false)
        private set
    internal var showGroupSearch by mutableStateOf(false)
    internal var inTimeline by mutableStateOf(false)
        private set
    var highlighted by mutableStateOf<Pair<Channel, Programme?>?>(null)
        internal set

    fun openTools() {
        groups = false
        showGroupSearch = false
        tools = true
    }

    fun openGroups() {
        inRail = false
        tools = false
        showGroupSearch = false
        groups = true
    }

    fun closeGroups() {
        groups = false
        tools = false
        focusGrid()
    }

    fun openGroupSearch() {
        groups = false
        tools = false
        showGroupSearch = true
    }

    internal fun browsingAwayFromNow(clock: Long, library: LibraryState): Boolean {
        val at = timeline ?: return false
        val channel = highlighted?.first?.takeIf { it.id == position?.channelId }
        val programme = if (channel == null) null else library.guideListings(channel)
            .firstOrNull { it.current(at) }
        // Gaps have no programme boundaries. Treat the current half-hour as the live slot.
        return programme?.let { !it.current(clock) } ?: (at / 1_800_000 != clock / 1_800_000)
    }
    internal fun inFuture(clock: Long): Boolean {
        val time = position?.time ?: return false
        val programme = highlighted?.takeIf { it.first.id == position?.channelId }?.second?.takeIf { it.current(time) }
        return (programme?.start ?: time) > clock
    }
    internal fun rememberPosition(position: GuidePosition) {
        this.position = position
        inTimeline = position.time != null
        if (position.time != null) timeline = position.time
    }
    internal fun enter(filters: Filters, channels: List<Channel>) {
        val key = filters.copy(limit = 0)
        val requested = if (firstChannelRequested) GuidePosition(channels.first().id, null) else requestedChannel
        if (key == current && requested == null) return
        val old = position
        current?.let { previous ->
            if (old != null && previous.search.isBlank()) {
                saved.remove(previous)
                saved[previous] = Cursor(old, row, timeline)
                if (saved.size > 32) saved.remove(saved.keys.first())
            }
        }
        current = key
        if (firstChannelRequested) saved.remove(key)
        firstChannelRequested = false
        requestedChannel = null
        val stored = saved[key]
        when {
            requested != null -> {
                rememberPosition(requested)
                row = 0
                timeline = requested.time
            }
            stored != null -> {
                rememberPosition(stored.position)
                row = stored.row
                timeline = stored.timeline
            }
            old != null && channels.none { it.id == old.channelId } -> {
                row = 0
                rememberPosition(GuidePosition(channels.first().id, old.time))
            }
        }
    }
    fun focusGrid() { inRail = false; request++ }
    fun focusFirstChannel() {
        firstChannelRequested = true
        requestedChannel = null
        highlighted = null
        closeGroups()
    }
    fun focusRail() { inRail = true; groups = false; tools = false; showGroupSearch = false; request++ }
    fun focusChannel(id: String, time: Long? = null) {
        firstChannelRequested = false
        groups = false
        tools = false
        showGroupSearch = false
        requestedChannel = GuidePosition(id, time, time)
        highlighted = null
        focusGrid()
    }
}

internal class FireTvGuideNavigation(private val scope: CoroutineScope, private val session: FireTvGuideSession,
                                     private val speed: FireTvScrollSpeed, private val click: () -> Unit) {
    // The two stable targets on each visible row can accept focus during key dispatch.
    // Only off-screen rows and changes of programme need to wait for composition.
    private val labels = mutableMapOf<String, FocusRequester>()
    private val slots = mutableMapOf<String, Pair<Long?, FocusRequester>>()
    private var direct: GuidePosition? = null
    var pending by mutableStateOf<GuidePosition?>(null)
        private set
    private var focused by mutableStateOf<GuidePosition?>(null)
    val position get() = pending ?: focused ?: session.position
    private var owner: FocusRequester? = null
    private var lastRow = session.row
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

    private fun move(next: GuidePosition, visible: Boolean = false) {
        if (next == position) return
        click()
        if (visible && pending == null) {
            val target = if (next.time == null) labels[next.channelId]
                else slots[next.channelId]?.takeIf { it.first == next.time }?.second
            if (target != null && owner !== target) {
                direct = next
                try {
                    if (target.requestFocus() && owner === target) return
                } finally {
                    direct = null
                }
            }
        }
        pending = next
    }

    fun parkFocus() = parking.requestFocus()

    // Most D-pad presses hit the same row or a neighbour. Keep this constant-time even as
    // the guide grows, without allocating another map of the provider's whole channel list.
    fun rowOf(channels: List<Channel>, channelId: String?): Int {
        if (channelId == null) return -1
        val index = when (channelId) {
            channels.getOrNull(lastRow)?.id -> lastRow
            channels.getOrNull(lastRow + 1)?.id -> lastRow + 1
            channels.getOrNull(lastRow - 1)?.id -> lastRow - 1
            channels.getOrNull(session.row)?.id -> session.row
            else -> channels.indexOfFirst { it.id == channelId }
        }
        if (index >= 0) lastRow = index
        return index
    }

    fun parkingTarget(): Modifier = Modifier.focusRequester(parking).focusProperties { canFocus = pending != null }.focusable()

    fun resolve(programmes: List<Programme>, position: GuidePosition): Programme? {
        val time = position.time ?: return null
        val start = position.programmeStart
        if (start != null) {
            val index = programmes.binarySearchBy(start) { it.start }
            if (index >= 0 && programmes[index].current(time)) return programmes[index]
        }
        return programmes.firstOrNull { it.current(time) }
    }

    private fun cancelKeys() {
        clearLeft()
        cancelSelection()
        pageBoundary = null
    }

    fun suspendFocus() {
        cancelKeys()
        pending?.let(session::rememberPosition)
        pending = null
    }

    fun restore(channels: List<Channel>, playingId: String?, start: Long, end: Long) {
        cancelKeys()
        if (session.inRail || channels.isEmpty()) {
            pending = null
            return
        }
        val previous = session.position
        val channel = channels.getOrNull(rowOf(channels, previous?.channelId ?: playingId))
            ?: channels[session.row.coerceIn(channels.indices)]
        val time = previous?.time?.takeIf { it in start until end }
        session.timeline = session.timeline?.takeIf { it in start until end }
        pending = GuidePosition(channel.id, time, previous?.programmeStart?.takeIf { time != null })
    }

    fun channelsChanged(channels: List<Channel>, reachedEnd: Boolean, failed: Boolean) {
        if (failed) pageBoundary = null
        val cursor = position ?: return
        val index = rowOf(channels, cursor.channelId)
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
            move(GuidePosition(channels[minOf(index + pageStep, channels.lastIndex)].id, boundary.time))
        }
        if (cursor.channelId != boundary.channelId || index < channels.lastIndex || reachedEnd) pageBoundary = null
    }

    fun key(event: KeyEvent, channels: List<Channel>, entryTime: Long, timelineEnd: Long, hasMore: Boolean, pageSize: Int,
            schedule: (Channel) -> List<Programme>, more: () -> Unit, groups: () -> Unit, toolbar: () -> Unit,
            choose: (Channel, Programme?, Boolean, Boolean) -> Unit, fullyVisible: (Int) -> Boolean, jump: (Long) -> Unit): Boolean {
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
        if (event.key == Key.DirectionLeft) return left(event, position, jump) {
            if (position.time == null) groups()
            else {
                val channel = channels.getOrNull(rowOf(channels, position.channelId)) ?: return@left
                val programmes = schedule(channel)
                val at = resolve(programmes, position)?.start ?: position.time
                programmes.lastOrNull { it.start < at }?.let {
                    move(GuidePosition(channel.id, it.start, it.start))
                }
            }
        }
        if (event.type != KeyEventType.KeyDown || native.isCanceled) return true
        clearLeft()
        val row = rowOf(channels, position.channelId)
        val channel = channels.getOrNull(row) ?: return true
        if (direction != 0) {
            val stepMillis = when (speed) {
                FireTvScrollSpeed.Slow -> 165L
                FireTvScrollSpeed.Normal -> 85L
                FireTvScrollSpeed.Fast -> 55L
            }
            val interval = if (native.eventTime - native.downTime > 1200L) stepMillis / 2 else stepMillis
            // Carry a small remainder forward so 50 ms remote repeats don't round 55 ms to 100 ms.
            if (native.repeatCount > 2 && native.eventTime < lastRepeat + interval) return true
            lastRepeat = if (native.repeatCount <= 2) native.eventTime
                else maxOf(lastRepeat + interval, native.eventTime - interval / 2)
            val adjacent = (row + direction).coerceIn(channels.indices)
            if (row == 0 && event.key == Key.DirectionUp && native.repeatCount == 0) {
                suspendFocus()
                click()
                toolbar()
            } else if (row + direction > channels.lastIndex && hasMore) {
                if (pageBoundary == null) {
                    pageBoundary = position
                    pageStep = direction
                    more()
                }
            } else if (adjacent != row) {
                pageBoundary = null
                lastRow = adjacent
                move(GuidePosition(channels[adjacent].id, position.time), fullyVisible(adjacent))
            }
        } else {
            pageBoundary = null
            if (position.time == null) move(GuidePosition(channel.id, session.timeline ?: entryTime), fullyVisible(row))
            else {
                val programmes = schedule(channel)
                val programme = resolve(programmes, position)
                val at = programme?.start ?: position.time
                val next = programmes.firstOrNull { it.start > at }
                // A not-yet-loaded schedule must not trap the viewer on the last known show.
                val time = next?.start ?: programme?.end ?: (position.time + 1_800_000)
                if (time < timelineEnd) move(GuidePosition(channel.id, time, next?.start))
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
        val channel = channels.getOrNull(rowOf(channels, at.channelId)) ?: return true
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

    private fun left(event: KeyEvent, position: GuidePosition, jump: (Long) -> Unit, shortPress: () -> Unit): Boolean {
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
                longLeft(jump)
            }
        }
        if (native.isCanceled) {
            clearLeft()
            return true
        }
        if (native.isLongPress || native.eventTime - native.downTime >= timeout) longLeft(jump)
        if (event.type == KeyEventType.KeyUp) {
            if (!longLeftHandled) shortPress()
            clearLeft()
        }
        return true
    }

    private fun longLeft(jump: (Long) -> Unit) {
        if (longLeftHandled) return
        val current = pending ?: focused ?: return
        if (current.channelId == leftChannelId && current.time != null) {
            val clock = System.currentTimeMillis()
            if ((current.programmeStart ?: current.time) > clock) {
                click()
                session.rememberPosition(current)
                jump(clock)
            } else {
                session.timeline = current.time
                move(GuidePosition(current.channelId, null), visible = true)
            }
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
        if (!timeline || slot != null) DisposableEffect(this, channelId, focus, slot?.time) {
            if (!timeline) labels[channelId] = focus else slots[channelId] = slot?.time to focus
            onDispose {
                if (!timeline && labels[channelId] === focus) labels.remove(channelId)
                if (timeline && slots[channelId]?.second === focus) slots.remove(channelId)
            }
        }
        fun claim() {
            if (leftChannelId != null && leftChannelId != channelId) clearLeft()
            val destination = (direct ?: pending)?.takeIf { it.channelId == channelId && (it.time != null) == timeline }
            val retained = focused?.takeIf { owner === focus }
            val time = if (timeline) destination?.time ?: retained?.time ?: slot?.time ?: programme?.start else null
            focused = GuidePosition(channelId, time, programme?.start).also(session::rememberPosition)
            session.inRail = false
            owner = focus
            // Focus can also enter an ordinary tile from the toolbar or an accessibility service.
            if (timeline && slot == null && pending == null) pending = focused
        }
        if (slot != null) SideEffect {
            if (owner === focus && pending == null) {
                if (selected != null && selected?.second != programme) cancelSelection()
                focused = slot.copy(programmeStart = programme?.start).also(session::rememberPosition)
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
