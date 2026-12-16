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

// Only a horizontal move may pan the timeline to reveal more of a partially visible title.
internal data class GuidePosition(val channelId: String, val time: Long?, val programmeStart: Long? = null,
                                  val revealTitle: Boolean = false)

private const val HalfHour = 1_800_000L

private fun liveSlot(programme: Programme?, time: Long, clock: Long) =
    programme?.current(clock) ?: (time / HalfHour == clock / HalfHour)

// Lives above the two layouts. Keep data here, never a focus requester from the previous tree.
class FireTvGuideSession {
    private data class Cursor(val position: GuidePosition, val row: Int, val timeline: Long?)
    // A null channel requests the first row. A null time requests the channel name.
    private data class Target(val channelId: String?, val time: Long?)
    private val saved = linkedMapOf<Filters, Cursor>()
    private var current: Filters? = null
    private var requestedChannel: Target? = null
    internal var position: GuidePosition? = null
    internal var row = 0
    internal var timeline: Long? = null
    internal var inRail by mutableStateOf(false)
    internal var request by mutableIntStateOf(0)
    internal var tools by mutableStateOf(false)
    var groups by mutableStateOf(false)
        private set
    internal var besideGroups by mutableStateOf(false)
        private set
    internal var showGroupSearch by mutableStateOf(false)
    internal var inTimeline by mutableStateOf(false)
        private set
    var highlighted by mutableStateOf<Pair<Channel, Programme?>?>(null)
        internal set

    fun openTools() {
        besideGroups = false
        groups = false
        showGroupSearch = false
        tools = true
    }

    fun openGroups() {
        besideGroups = false
        inRail = false
        tools = false
        showGroupSearch = false
        groups = true
    }

    fun closeGroups() {
        besideGroups = false
        groups = false
        tools = false
        focusGrid()
    }

    fun openGroupSearch() {
        besideGroups = false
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
        return !liveSlot(programme, at, clock)
    }
    internal fun atNow(clock: Long): Boolean {
        val time = position?.time ?: return false
        val programme = highlighted?.takeIf { it.first.id == position?.channelId }?.second?.takeIf { it.current(time) }
        return liveSlot(programme, time, clock)
    }
    internal fun inFuture(clock: Long) = (position?.time ?: clock) > clock && !atNow(clock)
    internal fun rememberPosition(position: GuidePosition) {
        this.position = position
        inTimeline = position.time != null
        if (position.time != null) timeline = position.time
    }
    internal fun enter(filters: Filters, channels: List<Channel>) {
        if (channels.isEmpty()) return
        val key = filters.copy(limit = 0)
        val requested = requestedChannel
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
        if (requested != null && requested.channelId == null) saved.remove(key)
        requestedChannel = null
        val stored = saved[key]
        when {
            requested != null -> {
                rememberPosition(GuidePosition(requested.channelId ?: channels.first().id, requested.time, requested.time))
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
    fun focusFirstChannel() = requestChannel(null, null)
    fun focusFirstBesideGroups() {
        requestedChannel = Target(null, null)
        highlighted = null
        besideGroups = true
        focusGrid()
    }
    fun focusNow(id: String? = null) = requestChannel(id ?: position?.channelId, System.currentTimeMillis())
    fun focusRail() { inRail = true; groups = false; besideGroups = false; tools = false; showGroupSearch = false; request++ }
    fun focusChannel(id: String, time: Long? = null) = requestChannel(id, time)
    private fun requestChannel(id: String?, time: Long?) {
        besideGroups = false
        groups = false
        tools = false
        showGroupSearch = false
        requestedChannel = Target(id, time)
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
    private var nextLeftRepeat: Long? = null
    private var stoppedAtNow = false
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
            choose: (Channel, Programme?, Boolean, Boolean) -> Unit, fullyVisible: (Int) -> Boolean,
            jump: (Long) -> Unit, timelineStart: Long): Boolean {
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
        if (event.key == Key.DirectionLeft) return left(native, position) { cursor, held ->
            val channel = channels.getOrNull(rowOf(channels, cursor.channelId)) ?: return@left
            if (cursor.time == null) groups()
            else earlier(cursor, schedule(channel), held, timelineStart, jump)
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
            if (row == 0 && event.key == Key.DirectionUp && native.repeatCount == 0 && !session.besideGroups) {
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
            if (session.besideGroups) session.focusNow(channel.id)
            else if (position.time == null) move(GuidePosition(channel.id, session.timeline ?: entryTime), fullyVisible(row))
            else {
                val programmes = schedule(channel)
                val programme = resolve(programmes, position)
                val at = programme?.start ?: position.time
                val next = programmes.firstOrNull { it.start > at }
                // A not-yet-loaded schedule must not trap the viewer on the last known show.
                val time = next?.start ?: programme?.end ?: (position.time + HalfHour)
                if (time < timelineEnd) move(GuidePosition(channel.id, time, next?.start, revealTitle = true))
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

    private fun left(native: AndroidKey, cursor: GuidePosition, step: (GuidePosition, Boolean) -> Unit): Boolean {
        if (native.isCanceled) {
            clearLeft()
            return true
        }
        val down = native.action == AndroidKey.ACTION_DOWN
        val timeout = ViewConfiguration.getLongPressTimeout().toLong()
        fun repeatStep(eventTime: Long) {
            val current = position ?: return
            if (stoppedAtNow || leftChannelId != current.channelId || current.time == null) return
            if (eventTime < (nextLeftRepeat ?: 0)) return
            nextLeftRepeat = eventTime + speed.repeatMillis
            step(current, true)
        }
        if (down && native.repeatCount == 0) {
            clearLeft()
            pageBoundary = null
            val start = native.downTime
            leftPressedAt = start
            leftChannelId = cursor.channelId
            if (cursor.time != null) leftTimer = scope.launch {
                delay(timeout)
                repeatStep(start + timeout)
            }
        } else if (leftPressedAt == native.downTime) {
            val held = native.isLongPress || native.eventTime - native.downTime >= timeout
            if (down) {
                if (held) repeatStep(native.eventTime)
            } else {
                // Some remotes send only Down and Up. Never add a step when an actual repeat already moved.
                if (!stoppedAtNow && nextLeftRepeat == null) step(cursor, held)
                clearLeft()
            }
        }
        return true
    }

    private fun earlier(cursor: GuidePosition, listings: List<Programme>, held: Boolean, timelineStart: Long,
                        jump: (Long) -> Unit) {
        val time = cursor.time ?: return
        val clock = System.currentTimeMillis()
        val programme = resolve(listings, cursor)
        val live = liveSlot(programme, time, clock)
        if (live && !held) {
            session.timeline = clock
            move(GuidePosition(cursor.channelId, null), visible = true)
            return
        }
        val at = programme?.start ?: time
        val previous = listings.lastOrNull { it.start < at }
        val target = (previous?.start ?: at - HalfHour).coerceAtLeast(timelineStart)
        // Stop this gesture at live even when listings have a gap around the current time.
        if (!live && time > clock && (target <= clock || liveSlot(previous, target, clock))) {
            stoppedAtNow = true
            click()
            session.rememberPosition(cursor)
            jump(clock)
        } else if (target < at) {
            move(GuidePosition(cursor.channelId, target, previous?.start, revealTitle = true))
        }
    }

    private fun clearLeft() {
        leftTimer?.cancel()
        leftTimer = null
        leftPressedAt = null
        leftChannelId = null
        nextLeftRepeat = null
        stoppedAtNow = false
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
                focused = slot.copy(programmeStart = programme?.start, revealTitle = false).also(session::rememberPosition)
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
