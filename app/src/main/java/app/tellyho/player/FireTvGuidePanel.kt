package app.tellyho.player

import android.content.SharedPreferences
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ManageSearch
import androidx.compose.material.icons.automirrored.outlined.PlaylistAdd
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal enum class GuideTool(val title: String, val icon: ImageVector) {
    Favourites("Favourites", Icons.Outlined.Favorite),
    Catchup("Catch-up only", Icons.Outlined.History),
    Groups("Channel groups", Icons.Outlined.GridView),
    Search("Search channels", Icons.Outlined.Search),
    Setup("Set up favourites", Icons.AutoMirrored.Outlined.PlaylistAdd),
    Reorder("Reorder favourites", Icons.Outlined.SwapVert),
    Video("Return to video", Icons.Outlined.Fullscreen),
    Now("Jump to now", Icons.Outlined.Schedule),
    Date("Choose date", Icons.Outlined.CalendarMonth),
    Previous("Previous day", Icons.Outlined.SkipPrevious),
    Next("Next day", Icons.Outlined.SkipNext),
    Appearance("Guide options", Icons.Outlined.Tune),
    Programme("Programme options", Icons.Outlined.Info),
    ClearSearch("Clear search", Icons.Outlined.Close),
    AllGroups("Search or combine groups", Icons.AutoMirrored.Outlined.ManageSearch)
}

private fun groupTitle(state: LibraryState): String {
    val filters = state.filters
    val collection = state.collections.firstOrNull { it.id == filters.collection }
    return when {
        filters.favourites -> "Channel groups"
        collection != null -> collection.name
        filters.selectedGroups.size > 1 -> "${filters.selectedGroups.size} groups"
        else -> filters.selectedGroups.firstOrNull() ?: "All channels"
    }
}

@Composable private fun GuideBarAction(label: String, icon: ImageVector, onClick: () -> Unit, modifier: Modifier = Modifier,
                                      active: Boolean? = null, iconDescription: String? = null) {
    var focused by remember { mutableStateOf(false) }
    val colour = when {
        focused -> Background
        active == true -> Mint
        else -> Foreground
    }
    val surface = when {
        focused -> Mint
        active == true -> Selection
        else -> Panel
    }
    Row(modifier.height(30.dp).clip(RoundedCornerShape(8.dp)).background(surface)
        .focusProperties { canFocus = true }.onFocusChanged { focused = it.isFocused }
        .semantics { if (active != null) selected = active }
        .clickable(onClick = onClick).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(icon, iconDescription, Modifier.size(15.dp), tint = if (focused) Background else if (active == false) Muted else Mint)
        Text(label, color = colour, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
            overflow = TextOverflow.Ellipsis)
    }
}

@Composable internal fun FireTvGuideBar(state: LibraryState, hints: Boolean, session: FireTvGuideSession,
                                       focus: FocusRequester, tools: FocusRequester,
                                       toggleFavourites: () -> Unit, toggleCatchup: () -> Unit, openGroups: () -> Unit,
                                       clear: () -> Unit, gridAvailable: Boolean, panelOpen: Boolean) {
    LaunchedEffect(session.request, gridAvailable, panelOpen) {
        if (!gridAvailable && !panelOpen && !session.inRail) focus.requestFocus()
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val wide = maxWidth >= 760.dp
        Row(Modifier.fillMaxWidth().height(36.dp).onPreviewKeyEvent {
            if (it.key != Key.DirectionDown || !gridAvailable) false else {
                if (it.type == KeyEventType.KeyDown) session.focusGrid()
                true
            }
        }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            GuideBarAction("Favourites", if (state.filters.favourites) Icons.Outlined.Favorite else Icons.Outlined.FavoriteBorder,
                toggleFavourites, Modifier.focusRequester(focus), state.filters.favourites)
            GuideBarAction("Catch-up", Icons.Outlined.History, toggleCatchup, active = state.filters.catchup)
            val search = state.filters.search
            GuideBarAction(search.ifBlank { groupTitle(state) }, if (search.isBlank()) Icons.Outlined.GridView else Icons.Outlined.Close,
                if (search.isBlank()) openGroups else clear, Modifier.weight(1f),
                iconDescription = if (search.isBlank()) "Open groups" else "Clear search")
            if (hints && wide && gridAvailable) {
                val hint by remember(session) {
                    derivedStateOf(structuralEqualityPolicy()) {
                        when {
                            session.inTimeline && session.atNow(System.currentTimeMillis()) -> "← Channels  ·  Hold for past"
                            session.inTimeline && session.inFuture(System.currentTimeMillis()) -> "Hold ←  Scroll to now"
                            session.inTimeline -> "← Earlier  ·  Back to now"
                            session.highlighted?.first?.favourite == true -> "Hold Select  ·  Unfavourite"
                            else -> "Hold Select  ·  Favourite"
                        }
                    }
                }
                Text(hint, Modifier.width(176.dp), color = Muted, fontSize = 12.sp, maxLines = 1, softWrap = false,
                    overflow = TextOverflow.Ellipsis)
            }
            GuideBarAction("Quick menu", Icons.Outlined.Menu, session::openTools,
                Modifier.focusRequester(tools).focusProperties { right = FocusRequester.Cancel }, iconDescription = "Menu")
        }
    }
}

@Composable internal fun FireTvGuidePanel(state: LibraryState, groups: Boolean, hasVideo: Boolean, canSetUp: Boolean,
                                         settings: FireTvRemoteSettings, preferences: SharedPreferences, filter: ((Filters) -> Filters) -> Unit,
                                         hasProgramme: Boolean, close: () -> Unit, rail: (() -> Unit)?, toolsAction: (GuideTool) -> Unit) {
    BackHandler(onBack = close)
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .48f))) {
        if (groups) {
            FireTvGroupList(state, settings, preferences, filter, close, rail, toolsAction, Modifier.align(Alignment.CenterStart))
        } else {
            FireTvQuickMenu(state, hasVideo, canSetUp, hasProgramme, settings.showHints, close, toolsAction, Modifier.align(Alignment.CenterEnd))
        }
    }
}

@Composable internal fun GuidePanelBody(title: String, selection: String, modifier: Modifier, input: (KeyEvent) -> Boolean,
                                        active: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(active) { if (active) focus.requestFocus() }
    Column(modifier.clip(RoundedCornerShape(16.dp)).background(Panel)
        .border(1.dp, Line, RoundedCornerShape(16.dp)).focusRequester(focus)
        .onPreviewKeyEvent { active && input(it.nativeKeyEvent) }
        .semantics { contentDescription = title; stateDescription = selection }
        .focusable(enabled = active).padding(horizontal = 12.dp, vertical = 9.dp), content = content)
}

@Composable private fun FireTvQuickMenu(state: LibraryState, hasVideo: Boolean, canSetUp: Boolean, hasProgramme: Boolean, hints: Boolean,
                                       close: () -> Unit, select: (GuideTool) -> Unit, modifier: Modifier) {
    val filters = state.filters
    val canReorder = remember(state.favourites, filters.source) {
        state.favourites.asSequence().filter {
            it.channel != null && (filters.source.isBlank() || it.sourceId == filters.source)
        }.take(2).count() == 2
    }
    val actions = remember(hasVideo, canSetUp, canReorder, hasProgramme, filters.search) {
        buildList {
            add(listOf(GuideTool.Favourites, GuideTool.Catchup))
            if (canSetUp) add(listOfNotNull(GuideTool.Setup, GuideTool.Reorder.takeIf { canReorder }))
            add(listOf(GuideTool.Groups, GuideTool.Search))
            if (hasProgramme) add(listOf(GuideTool.Programme))
            add(listOf(GuideTool.Now, GuideTool.Date))
            add(listOf(GuideTool.Previous, GuideTool.Next))
            add(listOfNotNull(GuideTool.Appearance, GuideTool.Video.takeIf { hasVideo }))
            if (filters.search.isNotBlank()) add(listOf(GuideTool.ClearSearch))
        }
    }
    var row by remember { mutableIntStateOf(0) }
    var column by remember { mutableIntStateOf(0) }
    val currentRow = row.coerceIn(actions.indices)
    val current = actions[currentRow][column.coerceAtMost(actions[currentRow].lastIndex)]
    var pressed by remember { mutableStateOf<GuideTool?>(null) }
    val rows = rememberLazyListState()
    KeepOptionVisible(rows, currentRow)
    fun navigate(event: KeyEvent): Boolean {
        if (!event.keyCode.isSelectButton) pressed = null
        if (event.isCanceled) {
            pressed = null
            return true
        }
        val down = event.action == KeyEvent.ACTION_DOWN
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> if (down) {
                row = (row + if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1).coerceIn(actions.indices)
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> if (down) column = 0
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (down) column = actions[row.coerceIn(actions.indices)].lastIndex
            KeyEvent.KEYCODE_MENU -> if (!down) close()
            KeyEvent.KEYCODE_MEDIA_REWIND -> if (down) row = 0
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> if (down) row = actions.lastIndex
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                val options = actions[row.coerceIn(actions.indices)]
                val target = options[column.coerceAtMost(options.lastIndex)]
                if (down && event.repeatCount == 0) pressed = target
                if (!down) {
                    val valid = pressed == target
                    pressed = null
                    if (valid) select(target)
                }
            }
            else -> return false
        }
        return true
    }
    GuidePanelBody("Quick menu", current.title, modifier.width(456.dp), ::navigate) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Quick menu", Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 18.sp, color = Foreground)
            Icon(Icons.Outlined.Menu, null, Modifier.size(16.dp), tint = Muted)
            Text("  Close", color = Muted, fontSize = 12.sp)
        }
        LazyColumn(Modifier.weight(1f, fill = false), state = rows, verticalArrangement = Arrangement.spacedBy(5.dp)) {
            itemsIndexed(actions) { _, pair ->
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    pair.forEach { action ->
                        val active = when (action) {
                            GuideTool.Favourites -> filters.favourites
                            GuideTool.Catchup -> filters.catchup
                            else -> null
                        }
                        val focused = action == current
                        val tint = if (focused) Background else if (active == true) Mint else Foreground
                        Row(Modifier.weight(1f).height(43.dp).clip(RoundedCornerShape(10.dp))
                            .background(if (focused) Mint else if (active == true) Selection else Tile)
                            .clickable { select(action) }.padding(horizontal = 11.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            Icon(action.icon, null, Modifier.size(18.dp), tint = if (focused || active != null) tint else Mint)
                            Text(action.title, Modifier.weight(1f), fontSize = 14.sp, color = tint, maxLines = 1,
                                overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                            if (active != null) Icon(if (active) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                                if (active) "On" else "Off", Modifier.size(18.dp), tint = tint)
                        }
                    }
                }
            }
        }
        if (hints) {
            val hint = when (current) {
                GuideTool.Favourites -> if (canSetUp && !state.hasTvFavourites)
                    "Select to set up favourites, or hold Select on a channel."
                else "Hold Select on a channel or show to toggle a favourite."
                GuideTool.Catchup -> if (filters.catchup) "Select to show channels without catch-up too."
                    else "Show only channels that can replay past programmes."
                GuideTool.Groups -> "Hold Select to pin a group. Press Menu to search groups."
                GuideTool.Programme -> "Watch from the start, follow a show or set a reminder."
                GuideTool.Setup -> "Pick several channels without starting playback."
                GuideTool.Reorder -> "Pick a favourite, move it with the arrows and press Select."
                GuideTool.Search -> "Find channels and programmes live or starting soon."
                GuideTool.ClearSearch -> "Keep your group and filters, and clear the search."
                GuideTool.Video -> "You can also hold Back to return to the video."
                GuideTool.Appearance -> "Change the row size or refresh programme listings."
                else -> "Back returns to the guide without changing the time."
            }
            Text(hint, fontSize = 12.sp, modifier = Modifier.padding(start = 5.dp, top = 6.dp),
                color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

internal fun LazyListState.visibleOptionCount(): Int {
    val layout = layoutInfo
    val itemSize = layout.visibleItemsInfo.firstOrNull()?.size ?: return 1
    val spacing = layout.mainAxisItemSpacing
    return ((layout.viewportEndOffset - layout.viewportStartOffset + spacing) / (itemSize + spacing).coerceAtLeast(1)).coerceAtLeast(1)
}

@Composable internal fun KeepOptionVisible(rows: LazyListState, selected: Int) {
    LaunchedEffect(rows, selected) {
        val layout = rows.layoutInfo
        val current = layout.visibleItemsInfo.firstOrNull { it.index == selected }
        if (current == null || current.offset < layout.viewportStartOffset || current.offset + current.size > layout.viewportEndOffset) {
            rows.scrollToItem(if (selected <= rows.firstVisibleItemIndex) selected else (selected - rows.visibleOptionCount() + 1).coerceAtLeast(0))
        }
    }
}
