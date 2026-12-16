package app.tellyho.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.sp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.window.Dialog
import androidx.core.content.edit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import java.time.Instant
import java.time.DayOfWeek
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.TemporalAdjusters
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private data class GuideFetchBand(val firstRow: Int, val lastRow: Int, val offset: Int, val viewport: Int)

// TV moves the grid in whole rows. A second automatic focus scroll would fight the next key.
@OptIn(ExperimentalFoundationApi::class)
private object TvGuideTimeline : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float) = 0f
}

private val TvFocus = Color(0xFFF1F6FC)
private val TvLive = Color(0xFF233041)
private val TvTile = Color(0xFF18212E)
private val TvPlaying = Color(0xFF25394A)

@OptIn(ExperimentalFoundationApi::class)
@Composable private fun GuideRows(rows: LazyListState, content: LazyListScope.() -> Unit) {
    if (BuildConfig.IS_FIRE_TV) {
        CompositionLocalProvider(LocalBringIntoViewSpec provides TvGuideTimeline) {
            LazyColumn(Modifier.fillMaxSize(), state = rows, content = content)
        }
    } else LazyColumn(Modifier.fillMaxSize(), state = rows, content = content)
}

private fun Modifier.visibleTitle(scroll: ScrollState, left: Float): Modifier =
    layout { measurable, constraints ->
        val offset = left.dp.roundToPx() - scroll.value
        val inset = (-offset).coerceIn(0, constraints.maxWidth)
        val viewport = scroll.viewportSize.takeIf { it > 0 } ?: constraints.maxWidth
        val available = minOf(constraints.maxWidth - inset, (viewport - offset.coerceAtLeast(0)).coerceAtLeast(0))
        val label = measurable.measure(constraints.copy(minWidth = 0, maxWidth = available))
        layout(constraints.maxWidth, label.height) { label.place(inset, 0) }
    }

// Keep the clock legible on both sides of a half-hour mark. Avoid partial digits at a scrolled edge.
private fun Modifier.visibleClock(scroll: ScrollState, left: Float, nowOffset: Float? = null): Modifier =
    layout { measurable, constraints ->
        val label = measurable.measure(constraints)
        val x = left.dp.roundToPx() - scroll.value
        val liveX = nowOffset?.dp?.roundToPx()?.minus(scroll.value)
        val overlaps = liveX != null && liveX < x + label.width + 4.dp.roundToPx() && x < liveX + 47.dp.roundToPx()
        layout(label.width, label.height) {
            if (!overlaps && x >= 0 && x + label.width <= scroll.viewportSize) label.place(0, 0)
        }
    }

@Composable private fun GuideTimeline(scroll: ScrollState, modifier: Modifier, content: @Composable BoxScope.() -> Unit) {
    if (BuildConfig.IS_FIRE_TV) {
        // The header owns the scroll position. TV rows only place their visible window, so a
        // channel entering the list doesn't need another scrollable or mutate the header's bounds.
        Box(modifier.fillMaxHeight().clipToBounds().layout { measurable, constraints ->
            val row = measurable.measure(constraints.copy(minWidth = 0, maxWidth = androidx.compose.ui.unit.Constraints.Infinity))
            layout(constraints.maxWidth, row.height) { row.place(-scroll.value, 0) }
        }, content = content)
    } else Box(modifier.horizontalScroll(scroll), content = content)
}

// Keep the true boundaries so an empty slot stays aligned while the window moves.
private fun tvListingGaps(programmes: List<Programme>, start: Long, end: Long): List<LongRange> = buildList {
    var cursor = start
    for (programme in programmes) {
        if (programme.start > cursor) add(cursor until programme.start)
        cursor = maxOf(cursor, programme.end)
    }
    if (cursor < end) add(cursor until end)
}

@Composable private fun TvProgramme(
    label: String, live: Boolean, empty: Boolean, reminder: Boolean, size: GuideSize,
    scroll: ScrollState, left: Float, width: Float, modifier: Modifier, click: () -> Unit, hold: (() -> Unit)?,
) {
    // The key handler owns the cursor. Moving it between rows changes paint only, including
    // the text colour. Keep the same font metrics to avoid rewrapping the title on every move.
    var focused by remember { mutableStateOf(false) }
    val fontSize = if (empty) 12 else maxOf(size.titleSize, 13)
    val style = LocalTextStyle.current.copy(fontSize = fontSize.sp, lineHeight = (fontSize + 3).sp,
        fontWeight = if (live) FontWeight.SemiBold else FontWeight.Medium)
    val tile = Modifier.offset(x = left.dp).width(width.dp).padding(1.dp).fillMaxHeight().drawBehind {
        drawRoundRect(if (focused) TvFocus else if (live) TvLive else TvTile, cornerRadius = CornerRadius(4.dp.toPx()))
    }.then(modifier).focusProperties { canFocus = true }.onFocusChanged { focused = it.isFocused }
        .combinedClickable(onClick = click, onLongClick = hold, onLongClickLabel = "Toggle favourite")
    val title = Modifier.visibleTitle(scroll, left).padding(horizontal = 7.dp, vertical = 1.dp)
    @Composable fun name(modifier: Modifier) {
        BasicText(label, modifier, style = style, maxLines = if (size == GuideSize.Compact) 1 else 2,
            overflow = TextOverflow.Ellipsis, color = { if (focused) Background else if (empty) Muted else Foreground })
    }
    Box(tile, contentAlignment = Alignment.CenterStart) {
        if (!reminder) name(title)
        else Row(title, verticalAlignment = Alignment.CenterVertically) {
            name(Modifier.weight(1f))
            Icon(Icons.Outlined.NotificationsActive, "Reminder set", tint = if (focused) Background else Mint, modifier = Modifier.size(13.dp))
        }
    }
}

private enum class GuideSize(val label: String, val normalHeight: Int, val landscapeHeight: Int, val titleSize: Int) {
    Compact("Compact", 48, 48, 11),
    Standard("Standard", 62, 49, 12),
    Comfortable("Comfortable", 76, 60, 15)
}

private enum class GuideMenu { Search, Date, Calendar, Appearance, Groups }

internal fun channelInitials(name: String): String {
    val label = ChannelMatcher.name(name).ifBlank { name.trim() }.uppercase(Locale.ROOT)
    if (label.length <= 4) return label
    val words = label.split(' ').filter { it.isNotBlank() }
    if (words.size == 1) return label.take(4)
    return words.take(3).joinToString("") { if (it.all(Char::isDigit)) it else it.take(1) }.take(4)
}

internal fun guideShortcuts(now: Long, zone: ZoneId): List<Pair<String, Long>> {
    val current = Instant.ofEpochMilli(now).atZone(zone).withMinute(0).withSecond(0).withNano(0)
    val saturday = current.with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY))
    return listOf(
        "Yesterday" to current.minusDays(1),
        "Now" to current,
        "Tonight" to current.withHour(19),
        "Tomorrow" to current.plusDays(1),
        "Weekend" to saturday.withHour(9),
    ).map { (name, time) -> name to time.toInstant().toEpochMilli() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun GuideSheet(title: String, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val body = @Composable {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 18.dp, end = 18.dp, bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), color = Foreground, fontWeight = FontWeight.Bold, fontSize = 20.sp,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 25.sp)
                SmallIcon(Icons.Outlined.Close, "Close sheet") { close() }
            }
            if (BuildConfig.IS_FIRE_TV) {
                val firstAction = remember { FocusRequester() }
                Column(Modifier.fillMaxWidth().focusRequester(firstAction), verticalArrangement = Arrangement.spacedBy(8.dp),
                    content = content)
                LaunchedEffect(Unit) { firstAction.requestFocus() }
            } else content()
        }
    }
    if (BuildConfig.IS_FIRE_TV) {
        Dialog(onDismissRequest = close) {
            Surface(Modifier.widthIn(max = 540.dp), shape = RoundedCornerShape(20.dp), color = Panel) { body() }
        }
    } else {
        ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = Panel, contentColor = Foreground, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)) { body() }
    }
}

@Composable private fun GuideAction(icon: ImageVector, label: String, primary: Boolean = false, action: () -> Unit) {
    val colour = if (primary) Background else Foreground
    Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).clip(RoundedCornerShape(13.dp))
        .background(if (primary) Mint else Tile).fireTvFocus().clickable(onClick = action)
        .padding(horizontal = 15.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(icon, null, Modifier.size(20.dp), tint = if (primary) colour else Mint)
        Text(label, fontSize = 15.sp, color = colour, fontWeight = FontWeight.SemiBold)
    }
}

@Composable private fun GuideDayPicker(scroll: ScrollState, anchor: Long, pixelsPerMinute: Float, earliest: Long,
                                     chooseDate: () -> Unit, guideTime: (Long) -> Unit, showArrows: Boolean = true) {
    val zone = ZoneId.systemDefault()
    fun visibleTime() = anchor + (scroll.value * 60_000.0 / pixelsPerMinute).roundToLong()
    fun visibleDateTime() = Instant.ofEpochMilli(visibleTime()).atZone(zone)
    val day by remember(scroll, zone) { derivedStateOf(structuralEqualityPolicy()) { visibleDateTime().toLocalDate() } }
    val canGoBack by remember(scroll, earliest) { derivedStateOf(structuralEqualityPolicy()) { visibleTime() > earliest } }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (showArrows) SmallIcon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, "Previous guide day", enabled = canGoBack) {
            guideTime(visibleDateTime().minusDays(1).toInstant().toEpochMilli())
        }
        TextButton(onClick = chooseDate, modifier = Modifier.semantics { contentDescription = "Choose guide date" },
            contentPadding = PaddingValues(horizontal = 3.dp)) {
            if (!showArrows) Icon(Icons.Outlined.CalendarMonth, null, modifier = Modifier.padding(end = 5.dp).size(16.dp))
            Text(day.format(DateTimeFormatter.ofPattern("EEE d MMM")), fontSize = 12.sp, maxLines = 1)
        }
        if (showArrows) SmallIcon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, "Next guide day") {
            guideTime(visibleDateTime().plusDays(1).toInstant().toEpochMilli())
        }
    }
}

@Composable private fun GuideSurface(modifier: Modifier, television: Boolean, menuKey: Modifier,
                                    panel: @Composable BoxScope.() -> Unit, grid: @Composable ColumnScope.() -> Unit) {
    if (television) Box(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().then(menuKey), content = grid)
        panel()
    } else Column(modifier.fillMaxSize(), content = grid)
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable fun GuideScreen(state: LibraryState, fullscreen: Boolean, filter: ((Filters) -> Filters) -> Unit,
                           play: (Channel, Programme?) -> Unit, favourite: (Channel) -> Unit,
                           guideTime: (Long) -> Unit, more: () -> Unit, modifier: Modifier = Modifier,
                           playingId: String? = null, viewportTime: (Long) -> Unit = guideTime, remind: (Channel, Programme) -> Unit = { _, _ -> },
                           extendGuide: suspend (List<Channel>, Long, Long) -> Unit = { _, _, _ -> },
                           download: (Channel, Programme) -> Unit = { _, _ -> }, downloadedIds: Set<String> = emptySet(), openOffline: () -> Unit = {},
                           prefetchGuide: (List<Channel>, Long, Long) -> Unit = { _, _, _ -> },
                           refresh: (Source) -> Unit = {}, follow: (String) -> Unit = {},
                           fromStart: (Channel, Programme) -> Unit = { channel, programme -> play(channel, programme) },
                           tvSession: FireTvGuideSession? = null, returnToVideo: (() -> Unit)? = null,
                           playingProgramme: Programme? = null, openMainMenu: (() -> Unit)? = null,
                           setupFavourites: (() -> Unit)? = null, externalGroups: Boolean = false,
                           reorderFavourites: (() -> Unit)? = null) {
    val window = LocalWindowInfo.current.containerSize
    val windowWidth = with(LocalDensity.current) { window.width.toDp() }
    val windowHeight = with(LocalDensity.current) { window.height.toDp() }
    val landscape = windowWidth > windowHeight
    val compact = landscape && windowHeight < 600.dp
    val context = LocalContext.current
    val session = if (BuildConfig.IS_FIRE_TV) tvSession ?: remember { FireTvGuideSession() } else null
    val settings = if (session == null) null else remember(context) {
        FireTvRemoteSettings.load(context.getSharedPreferences("playback", android.content.Context.MODE_PRIVATE))
    }
    val preferences = remember(context) { context.getSharedPreferences("guide", android.content.Context.MODE_PRIVATE) }
    var size by remember(preferences) { mutableStateOf(GuideSize.entries.firstOrNull { it.name == preferences.getString("size", null) } ?: GuideSize.Standard) }
    val quickRows = session != null || compact || size == GuideSize.Compact
    val changingGroup = session != null && state.displayedGuideFilters != null && state.filters.copy(limit = 0) != state.displayedGuideFilters
    val anchor = state.guideAnchor
    val density = LocalDensity.current.density
    val timelineMinutes = if (BuildConfig.IS_FIRE_TV) 48 * 60 else 120 * 60
    val timelineEnd = anchor + timelineMinutes * 60_000L
    val lastTick = timelineMinutes / 30 - 1
    // Keep the measured width within Compose's packed constraints even at very high display densities.
    val preferredWidth = when {
        session != null -> ((windowWidth.value - 190f) / 128f).coerceIn(4.2f, 12f)
        windowWidth < 600.dp -> 2.5f
        else -> 3.8f
    }
    val minuteWidth = minOf(preferredWidth, 250_000f / timelineMinutes / density)
    val timelineWidth = timelineMinutes * minuteWidth
    val pixelsPerMinute = minuteWidth * density
    val scroll = remember(anchor, state.guideJump, pixelsPerMinute) {
        val clock = System.currentTimeMillis()
        val openAtNow = session != null && (state.guideStart == clock / 3_600_000 * 3_600_000 ||
            kotlin.math.abs(state.guideStart - clock) < 30_000)
        val start = if (openAtNow) clock - 8 * 60_000 else state.guideStart
        ScrollState(((start - anchor) / 60_000.0 * pixelsPerMinute).roundToInt().coerceAtLeast(0))
    }
    var menu by remember { mutableStateOf<GuideMenu?>(null) }
    // A retained channel key may jump far down the new list when leaving a collection.
    // Start at the top for explicit filters, but keep position when loading another page.
    val rows = key(state.displayedGuideFilters) {
        if (session != null) {
            val cache = remember { LazyLayoutCacheWindow(ahead = 120.dp, behind = 80.dp) }
            rememberLazyListState(cacheWindow = cache)
        } else rememberLazyListState()
    }
    var showFilters by remember { mutableStateOf(true) }
    LaunchedEffect(rows, compact, state.items) {
        showFilters = true
        if (!compact && !BuildConfig.IS_FIRE_TV) {
            snapshotFlow { if (rows.isScrollInProgress) null else rows.firstVisibleItemIndex to rows.lastScrolledBackward }
                .filterNotNull().collect { (first, back) ->
                    showFilters = first < 2 || back
                }
        }
    }
    var programmeMenu by remember { mutableStateOf<Pair<Channel, Programme>?>(null) }
    var emptySlot by remember { mutableStateOf<Channel?>(null) }
    val groupPanel = session?.groups == true && !session.besideGroups
    LaunchedEffect(session?.besideGroups, state.items.isEmpty(), changingGroup, state.loading) {
        if (session?.besideGroups == true && state.items.isEmpty() && !changingGroup && !state.loading) session.openGroups()
    }
    val now by produceState(System.currentTimeMillis()) { while (true) { value = System.currentTimeMillis(); kotlinx.coroutines.delay(15_000) } }
    val searched = state.filters.search.isNotBlank()
    val searchTerm = @Composable { modifier: Modifier ->
        Row(modifier.background(Selection, RoundedCornerShape(10.dp)), verticalAlignment = Alignment.CenterVertically) {
            Text(state.filters.search, modifier = Modifier.weight(1f).clickable { menu = GuideMenu.Search }.padding(horizontal = 12.dp),
                color = Mint, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            SmallIcon(Icons.Outlined.Close, "Clear guide search") { filter { it.copy(search = "") } }
        }
    }
    val chooseGroups = { menu = GuideMenu.Groups }
    fun toggleFavourites() {
        if (setupFavourites != null && !state.hasTvFavourites && !state.filters.favourites) setupFavourites()
        else {
            filter { it.copy(favourites = !it.favourites) }
            session?.focusGrid()
        }
    }
    fun watch(channel: Channel, programme: Programme?) {
        if (session != null && returnToVideo != null && channel.id == playingId && playingProgramme?.start == programme?.start) returnToVideo()
        else play(channel, programme)
    }
    fun choose(channel: Channel, programme: Programme?, timeline: Boolean, held: Boolean) {
        when {
            held -> favourite(channel)
            !timeline -> watch(channel, null)
            programme == null -> emptySlot = channel
            programme.start > now -> programmeMenu = channel to programme
            programme.current(now) -> watch(channel, null)
            Catchup.available(channel, programme, now) -> watch(channel, programme)
            else -> programmeMenu = channel to programme
        }
    }
    fun jump(time: Long) {
        val at = time.coerceAtLeast(now - 30L * 86_400_000)
        if (session != null) {
            session.position?.let { session.focusChannel(it.channelId, at) } ?: session.focusGrid()
        }
        guideTime(at)
    }
    if (session != null) {
        LaunchedEffect(session.showGroupSearch) {
            if (session.showGroupSearch) {
                session.showGroupSearch = false
                menu = GuideMenu.Groups
            }
        }
        BackHandler(enabled = !session.inRail && !session.tools && !groupPanel && menu == null &&
            emptySlot == null && programmeMenu == null) {
            val clock = System.currentTimeMillis()
            val start = anchor + (scroll.value * 60_000.0 / pixelsPerMinute).roundToLong()
            val end = start + (scroll.viewportSize * 60_000.0 / pixelsPerMinute).roundToLong()
            val away = session.browsingAwayFromNow(clock, state) || (scroll.viewportSize > 0 && clock !in start until end)
            if (session.besideGroups) session.openGroups()
            else if (!changingGroup && state.items.isNotEmpty() && away) jump(clock)
            else session.openGroups()
        }
    }
    val menuKey = if (session == null) Modifier else Modifier.onPreviewKeyEvent {
        val key = it.nativeKeyEvent
        if (key.keyCode != android.view.KeyEvent.KEYCODE_MENU) false else {
            if (key.action == android.view.KeyEvent.ACTION_UP && !key.isCanceled) {
                session.openTools()
            }
            true
        }
    }
    val toolbar = remember { FocusRequester() }
    val quickMenu = remember { FocusRequester() }
    val panelOpen = session != null && (session.tools || groupPanel)
    GuideSurface(modifier, session != null, menuKey, panel = {
        if (session != null && settings != null && panelOpen && !(groupPanel && externalGroups)) {
            fun dismiss() {
                if (groupPanel) session.closeGroups()
                session.tools = false
            }
            FireTvGuidePanel(state, groupPanel, returnToVideo != null, setupFavourites != null,
                settings, preferences, filter, hasProgramme = session.highlighted?.second != null, close = {
                dismiss()
                session.focusGrid()
            }, rail = openMainMenu?.let { open -> { dismiss(); session.focusRail(); open() } },
                toolsAction = { action ->
                    val start = anchor + (scroll.value * 60_000.0 / pixelsPerMinute).roundToLong()
                    val end = start + (scroll.viewportSize * 60_000.0 / pixelsPerMinute).roundToLong()
                    val cursor = session.timeline ?: now.takeIf { it in start until end } ?: start
                    dismiss()
                    when (action) {
                        GuideTool.Setup -> setupFavourites?.invoke()
                        GuideTool.Reorder -> reorderFavourites?.invoke()
                        GuideTool.Favourites -> toggleFavourites()
                        GuideTool.Catchup -> { filter { it.copy(catchup = !it.catchup) }; session.focusGrid() }
                        GuideTool.ClearSearch -> { filter { it.copy(search = "") }; session.focusGrid() }
                        GuideTool.Video -> returnToVideo?.invoke()
                        GuideTool.Groups -> session.openGroups()
                        GuideTool.AllGroups -> menu = GuideMenu.Groups
                        GuideTool.Now -> jump(System.currentTimeMillis())
                        GuideTool.Previous, GuideTool.Next -> jump(Instant.ofEpochMilli(cursor).atZone(ZoneId.systemDefault())
                            .plusDays(if (action == GuideTool.Previous) -1L else 1L).toInstant().toEpochMilli())
                        GuideTool.Date -> menu = GuideMenu.Date
                        GuideTool.Search -> menu = GuideMenu.Search
                        GuideTool.Appearance -> menu = GuideMenu.Appearance
                        GuideTool.Programme -> session.highlighted?.let { (channel, programme) ->
                            if (programme != null) programmeMenu = channel to programme
                        }
                    }
                })
        }
    }) {
        if (session != null) {
            FireTvGuideBar(state, settings?.showHints == true, session, toolbar, quickMenu,
                toggleFavourites = ::toggleFavourites, toggleCatchup = { filter { it.copy(catchup = !it.catchup) } },
                openGroups = session::openGroups, clear = { filter { it.copy(search = "") } },
                gridAvailable = !changingGroup && state.items.isNotEmpty(), panelOpen = panelOpen)
        } else if (compact) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val showArrows = maxWidth >= (692 * LocalDensity.current.fontScale).dp
                val showDate = maxWidth >= 455.dp
                val showNow = maxWidth >= 376.dp
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    GuideFilters(state, filter, chooseGroups, Modifier.weight(1f))
                    if (showDate) GuideDayPicker(scroll, anchor, pixelsPerMinute, now - 30 * 86_400_000L,
                        { menu = GuideMenu.Date }, guideTime, showArrows)
                    else SmallIcon(Icons.Outlined.CalendarMonth, "Choose guide date") { menu = GuideMenu.Date }
                    if (showNow) TextButton(onClick = { guideTime(now / 3_600_000 * 3_600_000) },
                        contentPadding = PaddingValues(horizontal = 3.dp)) { Text("Now", fontSize = 13.sp) }
                    SmallIcon(Icons.Outlined.Search, "Search guide", tint = if (searched) Mint else Muted) { menu = GuideMenu.Search }
                    SmallIcon(Icons.Outlined.Tune, "Guide options") { menu = GuideMenu.Appearance }
                }
            }
        } else {
            if (showFilters) GuideFilters(state, filter, chooseGroups, Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                GuideDayPicker(scroll, anchor, pixelsPerMinute, now - 30 * 86_400_000L, { menu = GuideMenu.Date }, guideTime,
                    showArrows = windowWidth >= 370.dp && LocalDensity.current.fontScale <= 1.3f || windowWidth >= 600.dp)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { guideTime(now / 3_600_000 * 3_600_000) }, contentPadding = PaddingValues(horizontal = 3.dp)) { Text("Now", fontSize = 13.sp) }
                if (!BuildConfig.IS_FIRE_TV) SmallIcon(Icons.Outlined.Search, "Search guide", tint = if (state.filters.search.isNotBlank()) Mint else Muted) { menu = GuideMenu.Search }
                if (!showFilters) SmallIcon(Icons.Outlined.FilterList, "Show guide filters", tint = Mint) { showFilters = true }
                else SmallIcon(Icons.Outlined.Tune, "Guide options") { menu = GuideMenu.Appearance }
            }
        }
        if (session == null && searched) searchTerm(Modifier.fillMaxWidth())
        if (changingGroup || session != null && state.loading && state.items.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Opening channels…", color = Muted)
            }
        } else if (state.items.isEmpty()) {
            val noFavourites = state.filters.favourites && state.favourites.isEmpty()
            QuietEmpty(if (noFavourites) "Keep your channels close." else "No matching channels.",
                when {
                    session != null && state.filters.catchup -> "Press Menu to turn off Catch-up only or choose another group."
                    session != null -> "Press Menu for the Quick menu and channel groups."
                    noFavourites -> "Hold a channel icon to add it to your favourites."
                    else -> "Try another group or clear the filters."
                },
                actionLabel = if (session != null && state.filters.catchup) "Show channels without catch-up too" else "Show all channels", action = {
                    if (session != null && state.filters.catchup) filter { it.copy(catchup = false) }
                    else filter { Filters(favourites = false) }
                })
        } else {
            val channelWidth = if (session != null) 170.dp else if (windowWidth < 600.dp) 58.dp else 156.dp
            val rowHeight = when {
                session != null -> when (size) {
                    GuideSize.Compact -> 34.dp
                    GuideSize.Standard -> 39.dp
                    GuideSize.Comfortable -> 49.dp
                }
                compact -> size.landscapeHeight.dp
                else -> size.normalHeight.dp
            }
            val labelWidth = with(LocalDensity.current) { scroll.viewportSize.takeIf { it > 0 }?.toDp() ?: windowWidth }
            val renderTicks by remember(scroll, pixelsPerMinute, window.width) {
                derivedStateOf(structuralEqualityPolicy()) {
                    // Touch flings need a wider margin. Shift the rendered window in bands, never per pixel.
                    val bandTicks = if (BuildConfig.IS_FIRE_TV) 1 else 2
                    val bandWidth = bandTicks * 30 * pixelsPerMinute
                    val viewport = scroll.viewportSize.takeIf { it > 0 } ?: window.width
                    val first = (scroll.value / bandWidth).toInt()
                    val last = ((scroll.value + viewport) / bandWidth).toInt()
                    ((first - 1) * bandTicks).coerceIn(0, lastTick)..((last + 2) * bandTicks - 1).coerceIn(0, lastTick)
                }
            }
            val zone = ZoneId.systemDefault()
            val locale = Locale.getDefault(Locale.Category.FORMAT)
            val timeFormat = remember(zone, locale) { DateTimeFormatter.ofPattern("HH:mm", locale).withZone(zone) }
            val scope = rememberCoroutineScope()
            val view = LocalView.current
            val remote = if (session != null && settings != null) remember(fullscreen, session, view, settings) {
                FireTvGuideNavigation(scope, session, settings.scrollSpeed) {
                    if (settings.guideSounds) view.playSoundEffect(android.view.SoundEffectConstants.CLICK)
                }
            } else null
            fun schedule(channel: Channel): List<Programme> =
                state.guideListings(channel).filter {
                    it.end > anchor && it.start < timelineEnd && it.end > it.start
                }
            fun entryTime(): Long {
                val start = anchor + (scroll.value * 60_000.0 / pixelsPerMinute).roundToLong()
                val end = start + (scroll.viewportSize * 60_000.0 / pixelsPerMinute).roundToLong()
                return if (now in start until end) now else start
            }
            if (panelOpen && remote != null) SideEffect { remote.suspendFocus() }
            LaunchedEffect(remote, session?.request, state.guideJump, rows) {
                if (session != null && !panelOpen) {
                    session.enter(state.displayedGuideFilters ?: state.filters, state.items)
                    remote?.restore(state.items, playingId, anchor, timelineEnd)
                }
            }
            if (remote != null && session != null) {
                var pageError by remember(remote) { mutableIntStateOf(state.guidePageError) }
                LaunchedEffect(remote, state.items, state.guideEnd, state.guidePageError) {
                    if (!session.tools && !groupPanel) remote.channelsChanged(state.items, state.guideEnd, pageError != state.guidePageError)
                    pageError = state.guidePageError
                }
                LaunchedEffect(remote, state.items, state.programmes, state.guideBuffer, now, groupPanel) {
                    if (groupPanel) return@LaunchedEffect
                    snapshotFlow { remote.position }.collect { position ->
                        val index = remote.rowOf(state.items, position?.channelId)
                        val channel = state.items.getOrNull(index) ?: return@collect
                        session.row = index
                        val listings = state.guideListings(channel)
                        val programme = if (position?.time != null) remote.resolve(listings, position)
                            else listings.firstOrNull { it.current(now) }
                        session.highlighted = channel to programme
                    }
                }
            }
            val motion = remember(rows, rowHeight, density) { FireTvGuideScroll(rows, scope) }
            if (remote != null) DisposableEffect(motion) {
                onDispose { motion.stop() }
            }
            LaunchedEffect(remote, rows, state.items, rowHeight, density) {
                if (remote == null) return@LaunchedEffect
                snapshotFlow { remote.pending?.channelId }.collect { channelId ->
                    if (channelId == null) return@collect
                    val index = remote.rowOf(state.items, channelId)
                    if (index >= 0) {
                        if (rows.layoutInfo.visibleItemsInfo.none { it.key == channelId }) remote.parkFocus()
                        motion.reveal(index)
                    }
                }
            }
            val currentTime by rememberUpdatedState(viewportTime)
            val extendVisibleGuide by rememberUpdatedState(extendGuide)
            val prefetchLocalGuide by rememberUpdatedState(prefetchGuide)
            LaunchedEffect(scroll) {
                snapshotFlow { if (scroll.isScrollInProgress) null else scroll.value }.filterNotNull().drop(1).collect { position ->
                    currentTime(anchor + (position * 60_000.0 / pixelsPerMinute).roundToLong())
                }
            }
            LaunchedEffect(rows, scroll, state.items, groupPanel) {
                if (groupPanel) return@LaunchedEffect
                // Local reads can follow a fling. Keep provider requests on their separate, settled path below.
                val rowBandSize = 4
                snapshotFlow {
                    val visible = rows.layoutInfo.visibleItemsInfo
                    val first = visible.firstOrNull() ?: return@snapshotFlow null
                    if (scroll.viewportSize == 0 || state.items.getOrNull(first.index)?.id != first.key) return@snapshotFlow null
                    val last = minOf(visible.last().index, state.items.lastIndex)
                    val hour = (scroll.value / (60 * pixelsPerMinute)).toInt()
                    GuideFetchBand(first.index / rowBandSize, last / rowBandSize, hour, scroll.viewportSize)
                }.filterNotNull().collect { band ->
                    val first = band.firstRow * rowBandSize
                    val last = minOf((band.lastRow + 1) * rowBandSize - 1, state.items.lastIndex)
                    val channels = buildList {
                        addAll(state.items.subList(first, last + 1))
                        for (distance in 1..(if (remote != null) 9 else 5)) {
                            state.items.getOrNull(last + distance)?.let(::add)
                            state.items.getOrNull(first - distance)?.let(::add)
                        }
                    }
                    val start = anchor + band.offset * 3_600_000L
                    val viewportHours = kotlin.math.ceil(band.viewport / (60.0 * pixelsPerMinute)).toLong()
                    prefetchLocalGuide(channels, start, start + (viewportHours + 1) * 3_600_000L)
                }
            }
            var fetching by remember(rows, scroll, state.items) { mutableStateOf(emptySet<String>()) }
            LaunchedEffect(rows, scroll, state.items, groupPanel) {
                if (groupPanel) return@LaunchedEffect
                val fireTv = remote != null
                snapshotFlow {
                    val visible = rows.layoutInfo.visibleItemsInfo
                    if (scroll.viewportSize == 0 || visible.isEmpty() ||
                        (!fireTv && (rows.isScrollInProgress || scroll.isScrollInProgress))) return@snapshotFlow null
                    // A filter change can reuse the same row indices before the new channels are laid out.
                    if (visible.first().index >= state.items.size ||
                        visible.any { it.index < state.items.size && state.items[it.index].id != it.key }) return@snapshotFlow null
                    // Reset the provider delay on each row change. Only local reads follow a held D-pad.
                    val offset = if (fireTv) (scroll.value / (15 * pixelsPerMinute)).toInt() else scroll.value
                    GuideFetchBand(visible.first().index, visible.last().index, offset, scroll.viewportSize)
                }.collectLatest { band ->
                    if (band == null) return@collectLatest
                    delay(if (fireTv) 260 else 400)
                    val visible = rows.layoutInfo.visibleItemsInfo.filter { row ->
                        state.items.getOrNull(row.index)?.id == row.key
                    }
                    if (visible.isEmpty()) return@collectLatest
                    val channels = visible.map { state.items[it.index] }.toMutableList()
                    if (fireTv) {
                        val first = visible.first().index
                        val last = visible.last().index
                        for (index in last + 1..minOf(last + 4, state.items.lastIndex)) channels.add(state.items[index])
                        for (index in first - 1 downTo maxOf(first - 4, 0)) channels.add(state.items[index])
                    }
                    val bandDuration = if (fireTv) 15 * 60_000L else 0L
                    val start = anchor + if (fireTv) band.offset * bandDuration else (band.offset * 60_000.0 / pixelsPerMinute).roundToLong()
                    val end = start + bandDuration + (band.viewport * 60_000.0 / pixelsPerMinute).roundToLong()
                    val target = if (fireTv) channels.filter { it.epg.isNotBlank() && state.sources.any { source ->
                        source.id == it.sourceId && source.type == "xtream"
                    } }.take(24) else channels.take(24)
                    if (target.isEmpty()) return@collectLatest
                    fetching = target.mapTo(mutableSetOf()) { it.id }
                    try {
                        extendVisibleGuide(target, start, end)
                    } finally {
                        fetching = emptySet()
                    }
                }
            }
            val gridKeys = if (remote == null) Modifier else Modifier.onPreviewKeyEvent {
                val layout = rows.layoutInfo
                val pageSize = ((layout.viewportEndOffset - layout.viewportStartOffset) / (rowHeight.value * density)).toInt().coerceAtLeast(1)
                remote.key(it, state.items, entryTime(), timelineEnd, !state.guideEnd && state.items.size >= state.filters.limit,
                    pageSize, ::schedule, more, { session?.openGroups() },
                    { toolbar.requestFocus() }, ::choose, motion::reveal, ::jump, timelineStart = anchor)
            }
            val nowOffset = ((now - anchor) / 60_000f * minuteWidth)
            val frame = if (remote == null) Modifier.border(1.dp, Line, RoundedCornerShape(12.dp)).clip(RoundedCornerShape(12.dp)) else Modifier.background(Background)
            Column(Modifier.weight(1f).then(gridKeys).semantics { contentDescription = "TV guide grid" }.then(frame)) {
                Row(Modifier.fillMaxWidth().height(if (remote != null) 23.dp else if (compact) 29.dp else 33.dp).background(Panel)) {
                    Box(Modifier.width(channelWidth).fillMaxHeight().then(if (remote == null) Modifier.border(width = 1.dp, color = Line) else Modifier), contentAlignment = Alignment.CenterStart) {
                        if (remote != null) {
                            Spacer(Modifier.size(1.dp).clearAndSetSemantics {}.then(remote.parkingTarget()))
                            val date by remember(scroll, anchor, pixelsPerMinute, locale, zone, now, session) {
                                val formatter = DateTimeFormatter.ofPattern("EEE d MMM", locale)
                                derivedStateOf(structuralEqualityPolicy()) {
                                    val start = anchor + (scroll.value * 60_000.0 / pixelsPerMinute).roundToLong()
                                    val end = start + (scroll.viewportSize * 60_000.0 / pixelsPerMinute).roundToLong()
                                    val cursor = session?.takeIf { it.inTimeline }?.highlighted?.second?.takeUnless { it.current(now) }
                                    val day = cursor?.start ?: now.takeIf { it in start until end } ?: start
                                    Instant.ofEpochMilli(day).atZone(zone).toLocalDate().format(formatter)
                                }
                            }
                            Text(date, color = Foreground, fontWeight = FontWeight.SemiBold, fontSize = 12.sp,
                                modifier = Modifier.padding(start = 10.dp))
                        } else Text(if (channelWidth < 70.dp) "TV" else "CHANNELS · ${state.items.size}", color = Muted, fontWeight = FontWeight.SemiBold, fontSize = 10.sp, modifier = Modifier.padding(start = 12.dp))
                    }
                    Box(Modifier.weight(1f).semantics { contentDescription = "Guide timeline" }.horizontalScroll(scroll)) {
                        Box(Modifier.width(timelineWidth.dp).fillMaxHeight(), contentAlignment = Alignment.CenterStart) {
                            for (tick in renderTicks) key(tick) {
                                val tickOffset = tick * 30 * minuteWidth
                                if (remote != null || nowOffset !in (tickOffset - 40f)..(tickOffset + 43f)) {
                                    val label = remember(anchor, tick, timeFormat) { timeFormat.format(Instant.ofEpochMilli(anchor + tick * 1_800_000L)) }
                                    val tickVisibility = if (remote != null) Modifier.visibleClock(scroll, tickOffset, nowOffset) else Modifier
                                    Text(label, color = Muted, fontSize = 11.sp, fontWeight = FontWeight.Medium, modifier = Modifier.offset(x = tickOffset.dp).then(tickVisibility).padding(start = 7.dp))
                                }
                            }
                            if (nowOffset >= 0 && nowOffset < timelineWidth) Text(timeFormat.format(Instant.ofEpochMilli(now)), color = Background, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                                modifier = Modifier.offset(x = nowOffset.dp)
                                    .then(if (remote != null) Modifier.visibleClock(scroll, nowOffset) else Modifier)
                                    .background(Mint, RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 3.dp))
                        }
                    }
                }
                GuideRows(rows) {
                    itemsIndexed(state.items, key = { _, channel -> channel.id }) { _, channel ->
                        val listings = if (remote == null) state.guideListings(channel) else {
                            val key = "${channel.sourceId}:${channel.epg}"
                            remember(key, state.programmes[key], state.guideBuffer.rows[key]) { state.guideListings(channel) }
                        }
                        val programmes = remember(listings, anchor) { listings.filter { it.end > anchor && it.start < timelineEnd && it.end > it.start } }
                        val rowDestination by remember(remote, channel.id) {
                            derivedStateOf(structuralEqualityPolicy()) { remote?.pending?.takeIf { it.channelId == channel.id } }
                        }
                        val requestedSlot = rowDestination?.takeIf { it.time != null }
                        var retainedSlot by remember(remote, scroll) {
                            mutableStateOf(remote?.let { GuidePosition(channel.id, it.position?.time ?: entryTime()) })
                        }
                        if (requestedSlot != null && retainedSlot != requestedSlot) SideEffect { retainedSlot = requestedSlot }
                        val slot = requestedSlot ?: retainedSlot
                        val slotProgramme = slot?.let { remote?.resolve(programmes, it) }
                        val gaps = if (remote == null) emptyList() else remember(programmes, anchor, timelineEnd) {
                            tvListingGaps(programmes, anchor, timelineEnd)
                        }
                        val slotGap = if (slotProgramme == null && slot?.time != null)
                            gaps.firstOrNull { slot.time in it } else null
                        val renderedProgrammes = remember(programmes, renderTicks, anchor) {
                            programmes.filter {
                                it.end > anchor + renderTicks.first * 1_800_000L && it.start < anchor + (renderTicks.last + 1) * 1_800_000L
                            }
                        }
                        val emptyViewport by remember(scroll, renderedProgrammes) {
                            derivedStateOf(structuralEqualityPolicy()) {
                                if (renderedProgrammes.isEmpty()) true else {
                                    val start = anchor + (scroll.value * 60_000.0 / pixelsPerMinute).roundToLong()
                                    val end = start + (scroll.viewportSize * 60_000.0 / pixelsPerMinute).roundToLong()
                                    renderedProgrammes.none { it.end > start && it.start < end }
                                }
                            }
                        }
                        LaunchedEffect(requestedSlot, slotProgramme) {
                            val at = requestedSlot?.time ?: return@LaunchedEffect
                            if (scroll.viewportSize <= 0) return@LaunchedEffect
                            val left = (((slotProgramme?.start ?: at) - anchor) / 60_000.0 * pixelsPerMinute).roundToInt()
                            val right = (((slotProgramme?.end ?: (at + 1_800_000)) - anchor) / 60_000.0 * pixelsPerMinute).roundToInt()
                            val slotX = ((at - anchor) / 60_000.0 * pixelsPerMinute).roundToInt()
                            val windowEnd = scroll.value + scroll.viewportSize
                            val visible = minOf(right, windowEnd) - maxOf(left, scroll.value)
                            val minimum = minOf(right - left, (140 * density).roundToInt())
                            val onAir = slotProgramme?.current(now) == true && kotlin.math.abs(at - now) < 60_000
                            if (slotX !in scroll.value until windowEnd || requestedSlot.revealTitle && !onAir && visible < minimum) {
                                // Reveal enough of the title even when a long programme peeks in at the edge.
                                val first = (slotX - scroll.viewportSize + minimum).coerceAtMost(slotX)
                                val target = if (slotX < scroll.value) maxOf(left, slotX - scroll.viewportSize / 4)
                                    else maxOf(minOf(left, right - scroll.viewportSize), first)
                                scroll.scrollTo(target.coerceAtLeast(0))
                            }
                        }
                        val channelFocusState = if (remote != null) remember { mutableStateOf(false) } else null
                        val channelFocus = if (channelFocusState == null) Modifier else Modifier
                            .padding(1.dp)
                            .drawBehind {
                                drawRoundRect(if (channelFocusState.value) TvFocus else if (channel.id == playingId) TvPlaying else Panel,
                                    cornerRadius = CornerRadius(4.dp.toPx()))
                            }
                            .focusProperties { canFocus = true }.onFocusChanged { channelFocusState.value = it.isFocused }
                        val rowSurface = if (remote != null) Modifier else Modifier.background(if (channel.id == playingId) Selection else Panel).border(.5.dp, Line)
                        Row(Modifier.fillMaxWidth().height(rowHeight).then(rowSurface)) {
                            Row(Modifier.width(channelWidth).fillMaxHeight().semantics { contentDescription = channel.name; stateDescription = if (channel.favourite) "Favourite" else "Not a favourite" }
                                .then(remote?.cell(channel.id, false, null, null, rowDestination?.takeIf { it.time == null }) ?: Modifier)
                                .then(channelFocus)
                                .combinedClickable(onClick = { watch(channel, null) }, onLongClick = { favourite(channel) }, onLongClickLabel = if (channel.favourite) "Remove favourite" else "Add favourite", hapticFeedbackEnabled = true)
                                .padding(horizontal = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box {
                                    Artwork(channel.logo, channel.name, Modifier.size(if (remote != null) 29.dp else if (channelWidth < 70.dp) 42.dp else 34.dp)
                                        .clip(RoundedCornerShape(7.dp)).background(Tile), true, ::channelInitials)
                                    if (channel.catchupDays > 0 && (remote != null || channelWidth < 70.dp)) Icon(Icons.Outlined.History, "Catch-up available", tint = Mint, modifier = Modifier.size(13.dp).align(Alignment.BottomEnd).background(Panel))
                                    if (channel.favourite && (remote == null || !state.filters.favourites)) Icon(Icons.Outlined.Favorite, null, tint = Mint, modifier = Modifier.size(12.dp).align(Alignment.TopEnd).background(Panel, RoundedCornerShape(3.dp)))
                                }
                                if (remote != null) {
                                    BasicText(channel.name, Modifier.weight(1f).padding(start = 7.dp),
                                        style = LocalTextStyle.current.copy(fontSize = if (size == GuideSize.Comfortable) 14.sp else 12.sp,
                                            fontWeight = FontWeight.SemiBold, lineHeight = 14.sp),
                                        maxLines = if (size == GuideSize.Compact) 1 else 2,
                                        color = { if (channelFocusState?.value == true) Background else if (channel.id == playingId) Mint else Foreground },
                                        overflow = TextOverflow.Ellipsis)
                                } else if (channelWidth > 70.dp) {
                                    Column(Modifier.weight(1f).padding(start = 7.dp)) {
                                        Text(channel.name, fontSize = if (size == GuideSize.Comfortable) 13.sp else 11.sp, maxLines = if (quickRows) 1 else 2, overflow = TextOverflow.Ellipsis, lineHeight = 15.sp)
                                        if (channel.catchupDays > 0) Text("◷ ${channel.catchupDays} days", color = Mint, fontSize = 10.sp)
                                    }
                                }
                            }
                            GuideTimeline(scroll, Modifier.weight(1f)) {
                                Box(Modifier.width(timelineWidth.dp).fillMaxHeight()) {
                                    @Composable fun programmeCell(programme: Programme?, selected: GuidePosition? = null, gap: LongRange? = null) {
                                        val at = selected?.time ?: anchor
                                        val from = programme?.start ?: gap?.first ?: anchor
                                        val until = programme?.end ?: gap?.let { it.last + 1 } ?: timelineEnd
                                        val left = ((from - anchor) / 60_000f * minuteWidth).coerceAtLeast(0f)
                                        val right = ((until - anchor) / 60_000f * minuteWidth).coerceAtMost(timelineWidth)
                                        val width = (right - left).coerceAtLeast(1f)
                                        val live = programme?.current(now) == true
                                        if (remote != null) {
                                            TvProgramme(programme?.title ?: if (channel.id in fetching) "Loading listings…" else "No programme information",
                                                live, programme == null, programme != null && state.reminders.any { it.matches(channel, programme) },
                                                size, scroll, left, width, remote.cell(channel.id, true, programme, selected,
                                                    requestedSlot?.takeIf { selected != null }),
                                                click = { choose(channel, programme, true, false) },
                                                hold = { favourite(channel) })
                                            return
                                        }
                                        val shape = RoundedCornerShape(7.dp)
                                        Box(Modifier.offset {
                                            val x = if (programme != null) left.dp.roundToPx() else ((at - anchor) / 60_000.0 * pixelsPerMinute).roundToInt().coerceIn(
                                                left.dp.roundToPx(), (right - width).dp.roundToPx().coerceAtLeast(left.dp.roundToPx()))
                                            IntOffset(x, 0)
                                        }.width(width.dp).padding(2.dp).fillMaxHeight().clip(shape)
                                                .background(if (live) Selection else Tile).drawBehind {
                                                    if (live) {
                                                        val bar = 2.dp.toPx()
                                                        val progress = ((nowOffset - left) / width).coerceIn(0f, 1f)
                                                        drawRect(Mint.copy(alpha = .78f),
                                                            androidx.compose.ui.geometry.Offset(0f, this.size.height - bar),
                                                            androidx.compose.ui.geometry.Size(this.size.width * progress, bar))
                                                    }
                                                }.border(.5.dp, if (live) Mint.copy(alpha = .35f) else Line, shape)
                                            .combinedClickable(onClick = {
                                                if (programme != null && programme.start > now) programmeMenu = channel to programme
                                                else play(channel, programme?.takeIf { it.end <= now && Catchup.available(channel, it, now) })
                                            }, onLongClick = programme?.let {
                                                { programmeMenu = channel to it }
                                            }, onLongClickLabel = "Programme options"), contentAlignment = Alignment.CenterStart) {
                                            // Translate only the label during a fling. Cell boundaries, time and focus remain anchored.
                                            if (programme == null) {
                                                val message = if (channel.id in fetching) "Loading listings…" else "No programme information"
                                                Text(message, color = Muted, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 7.dp))
                                            } else Column(Modifier.offset {
                                                IntOffset((scroll.value - left.dp.roundToPx()).coerceAtLeast(0), 0)
                                            }.widthIn(max = labelWidth).padding(horizontal = 7.dp, vertical = 3.dp),
                                                verticalArrangement = Arrangement.Center) {
                                                Row(verticalAlignment = Alignment.CenterVertically) {
                                                    Text(programme.title, fontSize = size.titleSize.sp, color = Foreground,
                                                        fontWeight = if (live) FontWeight.SemiBold else FontWeight.Medium, maxLines = if (quickRows) 1 else 2,
                                                        lineHeight = (size.titleSize + 3).sp, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                                    if (state.reminders.any { it.matches(channel, programme) }) Icon(Icons.Outlined.NotificationsActive, "Reminder set", tint = Mint, modifier = Modifier.size(13.dp))
                                                }
                                                if (!quickRows) {
                                                    val times = remember(programme.start, programme.end, timeFormat) {
                                                        timeFormat.format(Instant.ofEpochMilli(programme.start)) + "–" + timeFormat.format(Instant.ofEpochMilli(programme.end))
                                                    }
                                                    val catchup = programme.end <= now && Catchup.available(channel, programme, now)
                                                    Text(if (catchup) "$times · ◷" else times, fontSize = if (size == GuideSize.Comfortable) 12.sp else 10.sp, color = if (live) Color(0xFFC5E3DD) else Muted, maxLines = 1, overflow = TextOverflow.Clip)
                                                }
                                            }
                                        }
                                    }
                                    for (programme in renderedProgrammes) {
                                        if (programme != slotProgramme) key(programme.start) { programmeCell(programme) }
                                    }
                                    for (gap in gaps) {
                                        if (gap != slotGap && gap.last >= anchor + renderTicks.first * 1_800_000L &&
                                            gap.first < anchor + (renderTicks.last + 1) * 1_800_000L) {
                                            key("gap", gap.first) { programmeCell(null, gap = gap) }
                                        }
                                    }
                                    if (slot != null) programmeCell(slotProgramme, slot, slotGap)
                                    else if (emptyViewport) {
                                        val source = state.sources.firstOrNull { it.id == channel.sourceId }
                                        val pending = !BuildConfig.IS_FIRE_TV && (channel.id in fetching || source?.status == "syncing")
                                        val failed = !BuildConfig.IS_FIRE_TV && source?.status == "error"
                                        Row(Modifier.offset { IntOffset(scroll.value, 0) }.fillMaxHeight().padding(start = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically) {
                                            Text(when {
                                                pending -> "Updating listings…"
                                                failed -> "Refresh failed"
                                                else -> "No programme information"
                                            }, color = Muted, fontSize = 11.sp)
                                            if (source != null && !pending && !BuildConfig.IS_FIRE_TV) SmallIcon(Icons.Outlined.Refresh, "Refresh ${source.name} listings", tint = Mint) { refresh(source) }
                                        }
                                    }
                                    if (nowOffset >= 0 && nowOffset < timelineWidth) Box(Modifier.offset(x = nowOffset.dp).width(1.dp).fillMaxHeight().background(Mint.copy(alpha = .5f)))
                                }
                            }
                        }
                    }
                    if (remote == null && state.items.size >= state.filters.limit) item { TextButton(onClick = more, modifier = Modifier.fillMaxWidth()) { Text("Load more channels") } }
                }
            }
        }
    }
    if (session != null) {
        var dialogOpen by remember { mutableStateOf(false) }
        val visible = menu != null || programmeMenu != null || emptySlot != null
        LaunchedEffect(visible) {
            if (dialogOpen && !visible) session.focusGrid()
            dialogOpen = visible
        }
    }
    emptySlot?.let { channel ->
        GuideSheet(channel.name, { emptySlot = null }) {
            Text("No programme information for this time.", color = Muted, fontSize = 14.sp)
            GuideAction(Icons.Outlined.LiveTv, "Watch live", true) { emptySlot = null; watch(channel, null) }
        }
    }
    if (menu == GuideMenu.Groups) GuideGroupPicker(state, filter, preferences) { menu = null; session?.focusGrid() }
    if (menu == GuideMenu.Search) {
        GuideSheet("Search the guide", { menu = null }) {
            val requester = remember { FocusRequester() }
            LibraryTextField(state.filters.search, { text -> filter { it.copy(search = text) } },
                placeholder = { Text("Channels, live & soon", fontSize = 14.sp) }, singleLine = true,
                modifier = Modifier.fillMaxWidth().focusRequester(requester),
                leadingIcon = { Icon(Icons.Outlined.Search, null) },
                trailingIcon = {
                    if (state.filters.search.isNotEmpty()) SmallIcon(Icons.Outlined.Close, "Clear search") { filter { it.copy(search = "") } }
                })
            if (!BuildConfig.IS_FIRE_TV) LaunchedEffect(Unit) { requester.requestFocus() }
            GuideAction(Icons.Outlined.Check, "Done", true) { menu = null }
        }
    }
    if (menu == GuideMenu.Appearance) {
        GuideSheet("Guide options", { menu = null }) {
            Text("Row size", fontSize = 14.sp, color = Muted)
            for (choice in GuideSize.entries) {
                GuideAction(if (choice == size) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                    choice.label, choice == size) {
                    size = choice
                    preferences.edit { putString("size", choice.name) }
                    menu = null
                }
            }
            val sources = state.sources.filter { it.type != "plex" && (state.filters.source.isBlank() || it.id == state.filters.source) }
            if (sources.isNotEmpty()) {
                Text("Programme listings", fontSize = 14.sp, color = Muted, modifier = Modifier.padding(top = 8.dp))
                sources.forEach { source ->
                    if (source.status == "syncing") Text("Updating ${source.name}…", color = Mint)
                    else GuideAction(Icons.Outlined.Refresh, "Refresh ${source.name}") { menu = null; refresh(source) }
                }
            }
        }
    }
    if (menu == GuideMenu.Date) {
        val zone = ZoneId.systemDefault()
        GuideSheet("Jump to", { menu = null }) {
            val format = remember(zone) { DateTimeFormatter.ofPattern("EEE d MMM · HH:mm").withZone(zone) }
            for ((label, at) in guideShortcuts(now, zone)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).clip(RoundedCornerShape(13.dp)).background(Tile)
                    .fireTvFocus().clickable { menu = null; jump(if (session != null && label == "Now") now else at) }.padding(horizontal = 15.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(label, Modifier.weight(1f), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(format.format(Instant.ofEpochMilli(at)), fontSize = 12.sp, color = Mint)
                }
            }
            GuideAction(Icons.Outlined.CalendarMonth, "Choose another date") { menu = GuideMenu.Calendar }
        }
    }
    if (menu == GuideMenu.Calendar) {
        val visibleTime = anchor + (scroll.value * 60_000.0 / pixelsPerMinute).roundToLong()
        val localDay = Instant.ofEpochMilli(visibleTime).atZone(ZoneId.systemDefault()).toLocalDate()
        val picker = rememberDatePickerState(initialSelectedDateMillis = localDay.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
            initialDisplayMode = if (compact && session == null) DisplayMode.Input else DisplayMode.Picker)
        DatePickerDialog(onDismissRequest = { menu = null }, confirmButton = { TextButton(onClick = {
            picker.selectedDateMillis?.let { selected ->
                val selectedDay = Instant.ofEpochMilli(selected).atZone(ZoneOffset.UTC).toLocalDate()
                val zone = ZoneId.systemDefault()
                val time = session?.let { Instant.ofEpochMilli(it.timeline ?: now).atZone(zone).toLocalTime() }
                jump(if (time != null) selectedDay.atTime(time).atZone(zone).toInstant().toEpochMilli()
                    else selectedDay.atStartOfDay(zone).toInstant().toEpochMilli())
            }
            menu = null
        }) { Text("Open day") } }, dismissButton = { TextButton(onClick = { menu = null }) { Text("Cancel") } }) { DatePicker(picker, showModeToggle = !compact) }
    }
    programmeMenu?.let { (channel, programme) ->
        val saved = downloadedIds.isNotEmpty() && offlineId(channel, programme) in downloadedIds
        val future = programme.start > now
        val catchup = Catchup.available(channel, programme, now)
        val source = state.sources.find { it.id == channel.sourceId }
        val followed = programme.title in state.followed
        GuideSheet(programme.title, { programmeMenu = null }) {
            Text(channel.name, color = Foreground, fontWeight = FontWeight.Medium)
            val starts = DateTimeFormatter.ofPattern("EEE d MMM · HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(programme.start))
            Text("$starts–${clock(programme.end)}", color = Mint, fontSize = 13.sp)
            if (future) {
                val reminder = state.reminders.any { it.matches(channel, programme) }
                if (!reminder) Text("Get a reminder 2 minutes before it starts.", color = Muted, fontSize = 13.sp)
                GuideAction(if (reminder) Icons.Outlined.NotificationsOff else Icons.Outlined.NotificationsActive,
                    if (reminder) "Remove reminder" else "Remind me", true) {
                    programmeMenu = null
                    remind(channel, programme)
                }
            } else {
                if (session != null && !catchup && programme.end <= now) {
                    Text("Catch-up isn’t available for this programme.", color = Muted, fontSize = 13.sp)
                }
                if (catchup) GuideAction(Icons.Outlined.Replay, "Watch from start", true) {
                    programmeMenu = null
                    fromStart(channel, programme)
                }
                if (saved || canDownloadOffline(channel, programme, source, now)) {
                    GuideAction(if (saved) Icons.Outlined.OfflinePin else Icons.Outlined.Download,
                        if (saved) "View download" else "Download for offline") {
                        programmeMenu = null
                        if (saved) openOffline() else download(channel, programme)
                    }
                } else if (catchup && programme.end > now && source?.type == "xtream") {
                    Text("Download is available after this programme finishes.", color = Muted, fontSize = 13.sp)
                }
            }
            GuideAction(Icons.Outlined.LiveTv, if (future) "Watch channel now" else "Watch live", !future && !catchup) {
                programmeMenu = null
                play(channel, null)
            }
            GuideAction(if (followed) Icons.Outlined.BookmarkAdded else Icons.Outlined.BookmarkAdd,
                if (followed) "Unfollow programme" else "Follow programme") {
                programmeMenu = null
                follow(programme.title)
            }
            if (programme.description.isNotBlank()) Text(programme.description, color = Muted, fontSize = 13.sp,
                lineHeight = 18.sp, modifier = Modifier.padding(top = 6.dp))
        }
    }
}
