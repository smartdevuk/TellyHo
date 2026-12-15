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
    BackHandler(onBack = rail)
    val settings = remember(library) { FireTvRemoteSettings.load(library.repository.preferences) }
    val counts by produceState<FireTvGroupCounts?>(null, state.filters.source, state.filters.catchup,
        state.sources, state.collections, state.favourites) {
        value = withContext(Dispatchers.IO) {
            try { library.repository.store.tvGroupCounts(state) } catch (_: SQLiteException) { null }
        }
    }
    FireTvGroupList(state, settings, library.guidePreferences, library::filter, session::closeGroups, rail, { action ->
        when (action) {
            GuideTool.AllGroups -> session.openGroupSearch()
            GuideTool.Favourites -> {
                session.closeGroups()
                setupFavourites()
            }
            else -> session.closeGroups()
        }
    }, Modifier.fillMaxHeight().width(296.dp).padding(end = 8.dp), counts)
}

private data class GuideGroup(
    val title: String, val icon: ImageVector, val active: Boolean = false,
    val category: String? = null, val collection: String = "", val tool: GuideTool? = null,
)

private fun groupRows(state: LibraryState, order: FireTvGroups): List<GuideGroup> = buildList {
    val filters = state.filters
    add(GuideGroup(GuideTool.AllGroups.title, GuideTool.AllGroups.icon, tool = GuideTool.AllGroups))
    add(GuideGroup("Favourites", Icons.Outlined.Favorite, filters.favourites, tool = GuideTool.Favourites))
    add(GuideGroup("All channels", Icons.Outlined.LiveTv,
        !filters.favourites && filters.collection.isBlank() && filters.selectedGroups.isEmpty()))
    for (collection in state.collections) {
        add(GuideGroup(collection.name, Icons.Outlined.FolderOpen,
            !filters.favourites && filters.collection == collection.id, collection = collection.id))
    }
    for (name in order.ordered(state.categories)) {
        if (name.isNotBlank()) add(GuideGroup(name, Icons.Outlined.GridView,
            !filters.favourites && name in filters.selectedGroups, category = name))
    }
}

@Composable internal fun FireTvGroupList(state: LibraryState, settings: FireTvRemoteSettings, preferences: SharedPreferences,
                                       filter: ((Filters) -> Filters) -> Unit, close: () -> Unit, rail: (() -> Unit)?,
                                       toolsAction: (GuideTool) -> Unit, modifier: Modifier,
                                       counts: FireTvGroupCounts? = null) {
    val filters = state.filters
    val hints = settings.showHints
    // Freeze ordering until the next open. The icon can change without moving the viewer's cursor.
    val order = remember(preferences, filters.source) { FireTvGroups.load(preferences, filters.source) }
    var saved by remember(order) { mutableStateOf(order) }
    val options = remember(order, filters, state.categories, state.collections) { groupRows(state, order) }
    val firstGroup = remember(options) { options.indexOfFirst { it.category != null }.takeIf { it >= 0 } ?: options.size }
    val groupCount = options.size - firstGroup
    var index by remember(options) { mutableIntStateOf(options.indexOfFirst { it.active }.coerceAtLeast(0)) }
    val rows = rememberLazyListState((index - 2).coerceAtLeast(0))
    val scope = rememberCoroutineScope()
    var held by remember { mutableStateOf<Job?>(null) }
    var pressed by remember { mutableStateOf<GuideGroup?>(null) }
    var pageKey by remember(options) { mutableIntStateOf(0) }
    var lastMove by remember { mutableLongStateOf(0L) }
    KeepOptionVisible(rows, index)
    fun cancel() {
        held?.cancel()
        held = null
        pressed = null
    }
    fun select(group: GuideGroup) {
        // This list chooses a destination. Re-selecting Favourites mustn't switch it off.
        if (group.tool == GuideTool.Favourites && state.hasTvFavourites) {
            filter { it.copy(favourites = true, search = "") }
            close()
            return
        }
        if (group.tool != null) {
            toolsAction(group.tool)
            return
        }
        filter { it.withGuideGroups(setOfNotNull(group.category), group.collection).copy(favourites = false, search = "") }
        close()
    }
    fun pin(group: GuideGroup) {
        val category = group.category ?: return
        if (pressed == group && options[index] == group) {
            cancel()
            saved = saved.toggle(category)
        }
    }
    DisposableEffect(options) { onDispose { cancel() } }
    fun navigate(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        if (event.isCanceled || !event.keyCode.isSelectButton) cancel()
        if (event.isCanceled || event.keyCode != pageKey) pageKey = 0
        if (event.isCanceled) return true
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> if (down) {
                val interval = settings.scrollSpeed.repeatMillis
                if (event.repeatCount > 0 && event.eventTime - lastMove < interval) return true
                lastMove = event.eventTime
                val step = if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1
                index = (index + step).coerceIn(options.indices)
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                val forward = event.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
                if (down && event.repeatCount == 0) {
                    pageKey = event.keyCode
                    val page = rows.visibleOptionCount()
                    index = (index + if (forward) page else -page).coerceIn(options.indices)
                }
                if (pageKey == event.keyCode && event.held) index = if (forward) options.lastIndex else 0
                if (!down) pageKey = 0
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> if (!down) (rail ?: close)()
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (!down) close()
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
    GuidePanelBody("Channel groups", options[index].title, modifier.width(382.dp), ::navigate) {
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
                val focused = row == index
                val pinned = option.category in saved.pinned
                val recent = !pinned && option.category in saved.recent
                val tint = if (focused) Background else if (option.active) Mint else Foreground
                Row(Modifier.fillMaxWidth().height(36.dp).clip(RoundedCornerShape(7.dp))
                    .background(if (focused) Mint else if (option.active) Selection else Color.Transparent)
                    .clickable { select(option) }.padding(horizontal = 9.dp),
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
                        val size = when {
                            option.tool == GuideTool.Favourites -> counts.favourites
                            option.category != null -> counts.categories[option.category] ?: 0
                            option.collection.isNotEmpty() -> counts.collections[option.collection] ?: 0
                            else -> counts.total
                        }
                        Text(size.toString(), fontSize = 12.sp, color = if (focused || option.active) tint else Muted)
                    }
                }
            }
        }
        if (hints) {
            val hint = when {
                options[index].category in saved.pinned -> "Hold Select to unpin group"
                options[index].category != null -> "Hold Select to pin group"
                options[index].tool == GuideTool.Favourites && !state.hasTvFavourites -> "Select to set up favourites"
                else -> "Hold Select on a group to pin it"
            }
            Text(hint, color = Mint, fontWeight = FontWeight.SemiBold, fontSize = 12.sp,
                modifier = Modifier.padding(start = 6.dp, top = 7.dp))
        }
    }
}
