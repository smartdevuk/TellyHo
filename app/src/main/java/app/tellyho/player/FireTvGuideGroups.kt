package app.tellyho.player

import android.content.SharedPreferences
import android.database.sqlite.SQLiteException
import android.view.KeyEvent
import android.view.ViewConfiguration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class FireTvGroupCounts(
    val categories: Map<String, Int>, val collections: Map<String, Int>, val favourites: Int
) {
    val total = categories.values.sum()
}

internal fun LibraryStore.tvGroupCounts(state: LibraryState): FireTvGroupCounts {
    val source = state.filters.source
    val catchup = state.filters.catchup
    val condition = "i.type='live' AND i.available=1" +
        (if (catchup) " AND i.catchupDays>0" else "") + (if (source.isBlank()) "" else " AND i.sourceId=?")
    val args = if (source.isBlank()) emptyArray() else arrayOf(source)
    fun counts(key: String, join: String = "") = readableDatabase.rawQuery(
        "SELECT $key,COUNT(*) FROM items i $join WHERE $condition GROUP BY $key", args
    ).use { cursor -> buildMap { while (cursor.moveToNext()) put(cursor.getString(0).orEmpty(), cursor.getInt(1)) } }
    val favourites = state.favourites.count {
        it.channel != null && (source.isBlank() || it.sourceId == source) && (!catchup || it.channel.catchupDays > 0)
    }
    return FireTvGroupCounts(counts("i.category"), if (state.collections.isEmpty()) emptyMap() else
        counts("m.collectionId", "JOIN collection_members m ON m.itemId=i.id"), favourites)
}

@Composable internal fun FireTvGroupDrawer(library: LibraryViewModel, state: LibraryState, session: FireTvGuideSession,
                                          rail: () -> Unit, setupFavourites: () -> Unit) {
    fun leave() {
        library.cancelTvGroupPreview()
        rail()
    }
    BackHandler(enabled = !session.besideGroups, onBack = ::leave)
    DisposableEffect(library) { onDispose { library.cancelTvGroupPreview() } }
    val settings = remember(library) { FireTvRemoteSettings.load(library.repository.preferences) }
    val counts by produceState<FireTvGroupCounts?>(null, state.filters.source, state.filters.catchup,
        state.sources, state.collections, state.favourites) {
        value = withContext(Dispatchers.IO) {
            try { library.repository.store.tvGroupCounts(state) } catch (_: SQLiteException) { null }
        }
    }
    FireTvGroupList(state, settings, library.guidePreferences, filter = { update ->
        library.commitTvGroup(update(state.filters))
    }, close = {
        if (session.groups) {
            library.cancelTvGroupPreview()
            session.closeGroups()
        }
    }, rail = ::leave, toolsAction = { action ->
        library.cancelTvGroupPreview()
        when (action) {
            GuideTool.AllGroups -> session.openGroupSearch()
            GuideTool.Favourites -> {
                session.closeGroups()
                setupFavourites()
            }
            else -> session.closeGroups()
        }
    }, modifier = Modifier.fillMaxHeight().width(296.dp).padding(end = 8.dp), counts = counts,
        active = !session.besideGroups, enter = session::focusFirstChannel, beside = session::focusFirstBesideGroups,
        preview = { filters ->
            if (session.groups && !session.besideGroups) {
                if (filters == null) library.cancelTvGroupPreview() else library.previewTvGroup(filters)
            }
        })
}

private data class GuideGroup(
    val title: String, val icon: ImageVector, val active: Boolean = false,
    val category: String? = null, val collection: String = "", val tool: GuideTool? = null, val combined: Boolean = false,
) {
    fun size(counts: FireTvGroupCounts, filters: Filters) = when {
        tool == GuideTool.Favourites -> counts.favourites
        combined -> filters.selectedGroups.sumOf { counts.categories[it] ?: 0 }
        category != null -> counts.categories[category] ?: 0
        collection.isNotEmpty() -> counts.collections[collection] ?: 0
        else -> counts.total
    }

    fun destination(origin: Filters, hasFavourites: Boolean): Filters? {
        val base = origin.copy(limit = 120, search = "", favourites = false)
        return when {
            tool == GuideTool.Favourites -> if (hasFavourites) base.copy(favourites = true) else null
            tool != null -> null
            combined -> base
            else -> base.withGuideGroups(setOfNotNull(category), collection)
        }
    }
}

private fun groupRows(state: LibraryState, filters: Filters, order: FireTvGroups): List<GuideGroup> = buildList {
    val groups = filters.selectedGroups
    add(GuideGroup(GuideTool.AllGroups.title, GuideTool.AllGroups.icon, tool = GuideTool.AllGroups))
    add(GuideGroup("Favourites", Icons.Outlined.Favorite, filters.favourites, tool = GuideTool.Favourites))
    add(GuideGroup("All channels", Icons.Outlined.LiveTv,
        !filters.favourites && filters.collection.isBlank() && groups.isEmpty()))
    if (groups.size > 1) {
        add(GuideGroup("Selected groups · ${groups.size}", Icons.Outlined.Checklist, !filters.favourites,
            combined = true))
    }
    for (collection in state.collections) {
        add(GuideGroup(collection.name, Icons.Outlined.FolderOpen,
            !filters.favourites && filters.collection == collection.id, collection = collection.id))
    }
    for (name in order.ordered(state.categories)) {
        add(GuideGroup(name, Icons.Outlined.GridView,
            !filters.favourites && name == groups.singleOrNull(), category = name))
    }
}

@Composable internal fun FireTvGroupList(state: LibraryState, settings: FireTvRemoteSettings, preferences: SharedPreferences,
                                       filter: ((Filters) -> Filters) -> Unit, close: () -> Unit, rail: (() -> Unit)?,
                                       toolsAction: (GuideTool) -> Unit, modifier: Modifier,
                                       counts: FireTvGroupCounts? = null, active: Boolean = true, enter: () -> Unit = close,
                                       beside: () -> Unit = close, preview: ((Filters?) -> Unit)? = null) {
    // The guide changes behind the drawer. Only committed selections get a tick or change the next opening position.
    var origin by remember(state.filters.source, state.loading) { mutableStateOf(state.filters) }
    val hasFavourites = remember(state.favourites, origin.source) { state.hasTvFavourites }
    val filters = remember(origin, state.categories, state.collections, hasFavourites, state.loading) {
        if (state.loading) origin else origin.availableGuideGroups(state.categories, state.collections, origin.source, hasFavourites)
    }
    val hints = settings.showHints
    // Freeze ordering until the next open. The icon can change without moving the viewer's cursor.
    val order = remember(preferences, filters.source) { FireTvGroups.load(preferences, filters.source) }
    var saved by remember(order) { mutableStateOf(order) }
    val options = remember(order, filters, state.categories, state.collections) { groupRows(state, filters, order) }
    val firstGroup = remember(options) { options.indexOfFirst { it.category != null }.takeIf { it >= 0 } ?: options.size }
    val groupCount = options.size - firstGroup
    var index by remember(options) { mutableIntStateOf(options.indexOfFirst { it.active }.coerceAtLeast(0)) }
    var browsing by remember { mutableStateOf(false) }
    val rows = rememberLazyListState((index - 2).coerceAtLeast(0))
    val scope = rememberCoroutineScope()
    var held by remember { mutableStateOf<Job?>(null) }
    var pressed by remember { mutableStateOf<GuideGroup?>(null) }
    var rightPressed by remember(options) { mutableStateOf<GuideGroup?>(null) }
    var pageKey by remember(options) { mutableIntStateOf(0) }
    var lastMove by remember { mutableLongStateOf(0L) }
    KeepOptionVisible(rows, index)
    val latestPreview by rememberUpdatedState(preview)
    val focusedGroup = options[index]
    LaunchedEffect(active, browsing, focusedGroup, filters, hasFavourites, state.loading, settings.scrollSpeed) {
        if (!active || !browsing || latestPreview == null || state.loading) return@LaunchedEffect
        // Wait beyond the repeat interval so a held button skips intermediate SQLite reads.
        delay(maxOf(160L, settings.scrollSpeed.repeatMillis + 50L))
        if (options[index] == focusedGroup) latestPreview?.invoke(focusedGroup.destination(filters, hasFavourites))
    }
    fun move(next: Int) {
        val target = next.coerceIn(options.indices)
        if (target != index) {
            browsing = true
            index = target
        }
    }
    fun cancel() {
        held?.cancel()
        held = null
        pressed = null
    }
    fun select(group: GuideGroup, right: Boolean = false) {
        val destination = group.destination(filters, hasFavourites)
        if (destination != null) {
            browsing = false
            origin = destination
            filter { destination }
            if (right) enter()
            else if (counts?.let { group.size(it, filters) } != 0) beside()
        } else if (!right && group.tool != null) {
            toolsAction(group.tool)
        } else {
            close()
        }
    }
    fun pin(group: GuideGroup) {
        val category = group.category ?: return
        if (pressed == group && options[index] == group) {
            cancel()
            saved = saved.toggle(category)
        }
    }
    DisposableEffect(options, active) { onDispose { cancel() } }
    fun navigate(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        if (event.isCanceled || !event.keyCode.isSelectButton) cancel()
        if (event.isCanceled || event.keyCode != KeyEvent.KEYCODE_DPAD_RIGHT) rightPressed = null
        if (event.isCanceled || event.keyCode != pageKey) pageKey = 0
        if (event.isCanceled) return true
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> if (down) {
                val interval = settings.scrollSpeed.repeatMillis
                if (event.repeatCount > 0 && event.eventTime - lastMove < interval) return true
                lastMove = event.eventTime
                val step = if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1
                move(index + step)
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                val forward = event.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
                if (down && event.repeatCount == 0) {
                    pageKey = event.keyCode
                    val page = rows.visibleOptionCount()
                    move(index + if (forward) page else -page)
                }
                if (pageKey == event.keyCode && event.held) move(if (forward) options.lastIndex else 0)
                if (!down) pageKey = 0
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> if (!down) (rail ?: close)()
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (down && event.repeatCount == 0) rightPressed = options[index]
                if (!down) {
                    val valid = rightPressed == options[index]
                    rightPressed = null
                    if (valid) select(options[index], right = true)
                }
            }
            KeyEvent.KEYCODE_MENU -> if (!down) toolsAction(GuideTool.AllGroups)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                val target = options[index]
                if (down && event.repeatCount == 0) {
                    cancel()
                    pressed = target
                    if (target.category != null) held = scope.launch {
                        delay(ViewConfiguration.getLongPressTimeout().toLong())
                        pin(target)
                    }
                }
                if (event.held) pin(target)
                if (!down) {
                    val valid = pressed == target
                    cancel()
                    if (valid) select(target)
                }
            }
            else -> return false
        }
        return true
    }
    GuidePanelBody("Channel groups", options[index].title, modifier.width(382.dp), ::navigate, active) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Channel groups", Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 17.sp, color = Foreground)
            val count = when {
                index >= firstGroup -> "${index - firstGroup + 1} / $groupCount"
                groupCount == 1 -> "1 group"
                else -> "$groupCount groups"
            }
            Text(count, color = Muted, fontSize = 12.sp)
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp).padding(bottom = 7.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Menu, null, Modifier.size(16.dp), tint = Mint)
            Text(" Search", color = Mint, fontSize = 12.sp, modifier = Modifier.weight(1f))
            if (hints) {
                Icon(Icons.Outlined.FastRewind, "Rewind", Modifier.size(16.dp), tint = Mint)
                Icon(Icons.Outlined.FastForward, "Fast forward", Modifier.size(16.dp), tint = Mint)
                Text(" Page  ·  Hold for top / end", color = Muted, fontSize = 11.sp)
            }
        }
        LazyColumn(Modifier.weight(1f), state = rows, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            itemsIndexed(options) { row, option ->
                val focused = active && row == index
                val pinned = option.category in saved.pinned
                val recent = !pinned && option.category in saved.recent
                val tint = if (focused) Background else if (option.active) Mint else Foreground
                Row(Modifier.fillMaxWidth().height(36.dp).clip(RoundedCornerShape(7.dp))
                    .background(if (focused) Mint else if (option.active) Selection else Color.Transparent)
                    .focusProperties { canFocus = false }.clickable { select(option) }.padding(horizontal = 9.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    when {
                        pinned -> Icon(Icons.Outlined.PushPin, "Pinned", Modifier.size(18.dp), tint = if (focused) tint else Mint)
                        recent -> Icon(Icons.Outlined.History, "Recent", Modifier.size(18.dp), tint = tint)
                        option.category == null -> Icon(option.icon, null, Modifier.size(18.dp), tint = tint)
                        else -> Spacer(Modifier.width(18.dp))
                    }
                    Text(option.title, Modifier.weight(1f), fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                        color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (option.active) Icon(Icons.Outlined.Check, "Selected", Modifier.size(16.dp), tint = tint)
                    if (counts != null && option.tool != GuideTool.AllGroups) {
                        val size = option.size(counts, filters)
                        Text(size.toString(), fontSize = 12.sp, color = if (focused || option.active) tint else Muted)
                    }
                }
            }
        }
        if (hints && !active) {
            Text("←  Groups    →  Programme", color = Foreground, fontSize = 12.sp,
                modifier = Modifier.padding(start = 6.dp, top = 5.dp))
            Text("Select to watch", color = Mint, fontWeight = FontWeight.SemiBold, fontSize = 12.sp,
                modifier = Modifier.padding(start = 6.dp, top = 3.dp))
        } else if (hints) {
            val hint = when {
                options[index].category in saved.pinned -> "Hold Select to unpin group"
                options[index].category != null -> "Hold Select to pin group"
                options[index].tool == GuideTool.Favourites && !hasFavourites -> "Select to set up favourites"
                options[index].tool == GuideTool.AllGroups -> "Select to search or combine groups"
                else -> "Hold Select on a group to pin it"
            }
            val direct = options[index].destination(filters, hasFavourites) != null
            Text(if (direct) "Select  Browse channels    →  Guide" else "→ to return to the guide",
                color = Foreground, fontSize = 12.sp, modifier = Modifier.padding(start = 6.dp, top = 5.dp))
            Text(hint, color = Mint, fontWeight = FontWeight.SemiBold, fontSize = 12.sp,
                modifier = Modifier.padding(start = 6.dp, top = 3.dp))
        }
    }
}
