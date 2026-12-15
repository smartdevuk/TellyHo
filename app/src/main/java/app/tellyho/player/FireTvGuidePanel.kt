package app.tellyho.player

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ManageSearch
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToLong

internal enum class GuideTool(val title: String, val icon: ImageVector) {
    Video("Return to video", Icons.Outlined.Fullscreen),
    Now("Jump to now", Icons.Outlined.Schedule),
    Previous("Previous day", Icons.Outlined.SkipPrevious),
    Next("Next day", Icons.Outlined.SkipNext),
    Date("Choose date", Icons.Outlined.CalendarMonth),
    Search("Search guide", Icons.Outlined.Search),
    Groups("Channel groups", Icons.Outlined.GridView),
    AllGroups("Search or combine groups", Icons.AutoMirrored.Outlined.ManageSearch),
    Appearance("Guide options", Icons.Outlined.Tune)
}

private data class GuideOption(val label: String, val icon: ImageVector, val active: Boolean = false, val select: () -> Unit)

private fun groupTitle(state: LibraryState): String {
    val filters = state.filters
    val collection = state.collections.firstOrNull { it.id == filters.collection }
    return when {
        collection != null -> collection.name
        filters.selectedGroups.size > 1 -> "${filters.selectedGroups.size} groups"
        else -> filters.selectedGroups.firstOrNull() ?: "All channels"
    }
}

@Composable internal fun FireTvGuideBar(state: LibraryState, hints: Boolean, scroll: ScrollState, anchor: Long,
                                       pixelsPerMinute: Float, filter: ((Filters) -> Filters) -> Unit,
                                       session: FireTvGuideSession, focus: FocusRequester, openGroups: () -> Unit,
                                       clear: () -> Unit) {
    val day by remember(scroll, anchor, pixelsPerMinute) {
        val zone = ZoneId.systemDefault()
        derivedStateOf(structuralEqualityPolicy()) {
            Instant.ofEpochMilli(anchor + (scroll.value * 60_000.0 / pixelsPerMinute).roundToLong()).atZone(zone).toLocalDate()
        }
    }
    LaunchedEffect(session.request, state.items.isEmpty()) {
        if (state.items.isEmpty() && !session.inRail) focus.requestFocus()
    }
    Row(Modifier.fillMaxWidth().height(46.dp).onPreviewKeyEvent {
        if (it.key != Key.DirectionDown || state.items.isEmpty()) false else {
            if (it.type == KeyEventType.KeyDown) session.focusGrid()
            true
        }
    }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.focusRequester(focus)) {
            Choice("Favourites", state.filters.favourites) { filter { it.copy(favourites = !it.favourites) } }
        }
        val search = state.filters.search
        Row(Modifier.weight(1f).height(36.dp).clip(RoundedCornerShape(9.dp))
            .fireTvFocus().clickable(onClick = if (search.isBlank()) openGroups else clear).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            Icon(if (search.isBlank()) Icons.Outlined.GridView else Icons.Outlined.Close,
                if (search.isBlank()) "Open groups" else "Clear search", Modifier.size(16.dp), tint = Mint)
            Text(search.ifBlank { groupTitle(state) }, Modifier.weight(1f, fill = false), color = Foreground,
                fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (state.filters.catchup) Icon(Icons.Outlined.History, "Catch-up only", Modifier.size(16.dp), tint = Mint)
        }
        Text(day.format(DateTimeFormatter.ofPattern("EEE d MMM")), color = Foreground, fontSize = 13.sp,
            fontWeight = FontWeight.Medium, maxLines = 1)
        if (hints) {
            Text("Hold ←  Channels", color = Muted, fontSize = 12.sp, maxLines = 1)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.FastRewind, null, Modifier.size(17.dp), tint = Muted)
                Icon(Icons.Outlined.FastForward, null, Modifier.size(17.dp), tint = Muted)
                Text(" Page", color = Muted, fontSize = 12.sp, maxLines = 1)
            }
        }
        Row(Modifier.height(34.dp).clip(RoundedCornerShape(9.dp)).background(Selection)
            .fireTvFocus().clickable(onClick = session::openTools).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Outlined.Menu, null, Modifier.size(16.dp), tint = Mint)
            Text("Guide tools", color = Mint, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable internal fun FireTvGuidePanel(state: LibraryState, groups: Boolean, hasVideo: Boolean,
                                         filter: ((Filters) -> Filters) -> Unit, close: () -> Unit, rail: (() -> Unit)?,
                                         toolsAction: (GuideTool) -> Unit) {
    val filters = state.filters
    val options = remember(groups, filters, state.categories, state.collections, hasVideo, filter, close, toolsAction) {
        buildList {
            fun tool(action: GuideTool) {
                add(GuideOption(action.title, action.icon) { toolsAction(action) })
            }
            fun selectGroup(names: Set<String>, collection: String = "") {
                filter { it.withGuideGroups(names, collection).copy(favourites = false, search = "") }
                close()
            }
            if (groups) {
                tool(GuideTool.AllGroups)
                add(GuideOption("Favourites", Icons.Outlined.Favorite, filters.favourites) {
                    filter { it.copy(favourites = !it.favourites, search = "") }; close()
                })
                add(GuideOption("All channels", Icons.Outlined.LiveTv,
                    !filters.favourites && filters.collection.isBlank() && filters.selectedGroups.isEmpty()) { selectGroup(emptySet()) })
                state.collections.forEach { collection ->
                    add(GuideOption(collection.name, Icons.Outlined.FolderOpen, !filters.favourites && filters.collection == collection.id) {
                        selectGroup(emptySet(), collection.id)
                    })
                }
                state.categories.filter { it.isNotBlank() }.forEach { name ->
                    add(GuideOption(name, Icons.Outlined.GridView, !filters.favourites && name in filters.selectedGroups) {
                        selectGroup(setOf(name))
                    })
                }
            } else {
                if (hasVideo) tool(GuideTool.Video)
                tool(GuideTool.Now)
                tool(GuideTool.Previous)
                tool(GuideTool.Next)
                tool(GuideTool.Date)
                tool(GuideTool.Search)
                if (filters.search.isNotBlank()) add(GuideOption("Clear search", Icons.Outlined.Close) {
                    filter { it.copy(search = "") }; close()
                })
                tool(GuideTool.Groups)
                add(GuideOption("Favourites", Icons.Outlined.Favorite, filters.favourites) {
                    filter { it.copy(favourites = !it.favourites) }; close()
                })
                add(GuideOption("Catch-up only", Icons.Outlined.History, filters.catchup) {
                    filter { it.copy(catchup = !it.catchup) }; close()
                })
                tool(GuideTool.Appearance)
            }
        }
    }
    val initial = if (groups) options.indexOfFirst { it.active }.coerceAtLeast(0) else 0
    var cursor by remember(groups) { mutableIntStateOf(initial) }
    val selected = cursor.coerceIn(options.indices)
    val rows = key(groups) { rememberLazyListState((selected - 2).coerceAtLeast(0)) }
    val focus = remember { FocusRequester() }
    val title = if (groups) "Channel groups" else "Guide tools"
    LaunchedEffect(groups) { focus.requestFocus() }
    LaunchedEffect(selected, groups) {
        val layout = rows.layoutInfo
        val current = layout.visibleItemsInfo.firstOrNull { it.index == selected }
        val capacity = (layout.viewportEndOffset / (layout.visibleItemsInfo.firstOrNull()?.let { it.size + layout.mainAxisItemSpacing }
            ?: 1).coerceAtLeast(1)).coerceAtLeast(1)
        if (current == null || current.offset < layout.viewportStartOffset || current.offset + current.size > layout.viewportEndOffset) {
            rows.scrollToItem(if (selected < rows.firstVisibleItemIndex) selected else (selected - capacity + 1).coerceAtLeast(0))
        }
    }
    BackHandler(onBack = close)
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .48f))) {
        Column(Modifier.align(if (groups) Alignment.CenterStart else Alignment.CenterEnd).width(340.dp)
            .fillMaxHeight().clip(RoundedCornerShape(16.dp)).background(Panel)
            .border(1.dp, Line, RoundedCornerShape(16.dp)).focusRequester(focus)
            .onPreviewKeyEvent {
                val event = it.nativeKeyEvent
                val page = (rows.layoutInfo.visibleItemsInfo.size - 1).coerceAtLeast(1)
                if (!event.isCanceled) when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND -> if (event.action == KeyEvent.ACTION_DOWN) {
                        val step = when (event.keyCode) {
                            KeyEvent.KEYCODE_DPAD_UP -> -1
                            KeyEvent.KEYCODE_DPAD_DOWN -> 1
                            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> page
                            else -> -page
                        }
                        cursor = (cursor + step).coerceIn(options.indices)
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> if (event.action == KeyEvent.ACTION_UP) {
                        if (groups && rail != null) rail() else close()
                    }
                    KeyEvent.KEYCODE_MENU -> if (event.action == KeyEvent.ACTION_UP) {
                        if (groups) toolsAction(GuideTool.AllGroups) else close()
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> if (event.action == KeyEvent.ACTION_UP) close()
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
                        if (event.action == KeyEvent.ACTION_UP) options[cursor.coerceIn(options.indices)].select()
                    else -> return@onPreviewKeyEvent false
                }
                true
            }.semantics { contentDescription = title; stateDescription = options[selected].label }
            .focusable().padding(horizontal = 12.dp, vertical = 9.dp)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 18.sp, color = Foreground)
                Text("${selected + 1} / ${options.size}", color = Muted, fontSize = 12.sp)
            }
            if (groups) Row(Modifier.padding(start = 6.dp, bottom = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Menu, null, Modifier.size(15.dp), tint = Mint)
                Text(" Search or combine groups", color = Mint, fontSize = 12.sp)
            }
            LazyColumn(Modifier.weight(1f), state = rows, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                itemsIndexed(options) { index, option ->
                    val focused = index == selected
                    val tint = if (focused) Background else if (option.active) Mint else Foreground
                    Row(Modifier.fillMaxWidth().height(42.dp).clip(RoundedCornerShape(10.dp))
                        .background(if (focused) Mint else if (option.active) Selection else Color.Transparent)
                        .clickable(onClick = option.select).padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(option.icon, null, Modifier.size(18.dp), tint = tint)
                        Text(option.label, Modifier.weight(1f), fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                            color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (option.active) Icon(Icons.Outlined.Check, "Selected", Modifier.size(18.dp), tint = tint)
                    }
                }
            }
        }
    }
}
