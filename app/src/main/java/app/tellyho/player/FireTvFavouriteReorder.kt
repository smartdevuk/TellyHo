package app.tellyho.player

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Only the visible slots trade places. Missing channels and other providers retain their positions.
internal class FireTvFavouriteOrder(val slots: List<Favourite>, val visible: List<Int>) {
    val ids = slots.map { it.id }
    fun at(row: Int, picked: Int?, destination: Int): Favourite {
        val original = when {
            picked == null -> row
            row == destination -> picked
            picked < destination && row in picked until destination -> row + 1
            picked > destination && row in (destination + 1)..picked -> row - 1
            else -> row
        }
        return slots[visible[original]]
    }

    fun place(picked: Int, destination: Int): FireTvFavouriteOrder {
        val ordered = slots.toMutableList()
        for (row in minOf(picked, destination)..maxOf(picked, destination)) {
            ordered[visible[row]] = at(row, picked, destination)
        }
        return FireTvFavouriteOrder(ordered, visible)
    }
}

internal fun LibraryStore.tvFavouriteOrder(filters: Filters): FireTvFavouriteOrder {
    val slots = favourites()
    val found = if (filters.search.isBlank()) null else tvChannels(filters.copy(favourites = true),
        FireTvChannelLimit, compact = true).mapTo(hashSetOf()) { it.id }
    val visible = slots.indices.filter { index ->
        val channel = slots[index].channel ?: return@filter false
        (filters.source.isBlank() || channel.sourceId == filters.source) &&
            (!filters.catchup || channel.catchupDays > 0) && (found == null || channel.id in found)
    }
    return FireTvFavouriteOrder(slots, visible)
}

@Composable internal fun FireTvFavouriteReorder(viewModel: LibraryViewModel, initialChannelId: String?, dismiss: () -> Unit) {
    val repository = viewModel.repository
    val state = remember { viewModel.state.value }
    val initial = remember { if (state.section == Section.Guide) state.filters else Filters() }
    var filters by remember { mutableStateOf(initial) }
    var attempt by remember { mutableIntStateOf(0) }
    var snapshot by remember { mutableStateOf<FireTvFavouriteOrder?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(attempt, filters) {
        failed = false
        snapshot = null
        try {
            snapshot = withContext(Dispatchers.IO) { repository.store.tvFavouriteOrder(filters) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failed = true }
    }

    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false,
        dismissOnBackPress = false, dismissOnClickOutside = false)) {
        Surface(color = Background, modifier = Modifier.fillMaxSize()) {
            val loaded = snapshot
            if (loaded != null && loaded.visible.size > 1) {
                FireTvOrderList(loaded, initialChannelId, state.sources, dismiss,
                    reload = { attempt++ }, save = { before, after ->
                        withContext(Dispatchers.IO) {
                            repository.store.orderFavourites(after, expected = before)
                            repository.changed()
                        }
                    })
            } else if (failed || loaded != null) {
                val filtered = filters.catchup || filters.search.isNotBlank()
                val focus = remember { FocusRequester() }
                LaunchedEffect(Unit) { focus.requestFocus() }
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Reorder favourites", fontWeight = FontWeight.Bold, fontSize = 23.sp)
                    Text(when {
                        failed -> "Couldn’t load favourites."
                        filtered -> "Fewer than two favourites match the current filters."
                        else -> "Choose at least two channels in Set up favourites first."
                    }, color = Muted)
                    Button(onClick = {
                        when {
                            failed -> attempt++
                            filtered -> filters = filters.copy(search = "", catchup = false)
                            else -> dismiss()
                        }
                    }, modifier = Modifier.focusRequester(focus).fireTvFocus().onPreviewKeyEvent {
                        if (it.nativeKeyEvent.keyCode != KeyEvent.KEYCODE_BACK) false else {
                            if (it.nativeKeyEvent.action == KeyEvent.ACTION_UP) dismiss()
                            true
                        }
                    }) { Text(if (failed) "Retry" else if (filtered) "Show all favourites here" else "Close") }
                }
            } else Box(contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(32.dp), color = Mint)
            }
        }
    }
}

@Composable internal fun FireTvOrderList(
    initial: FireTvFavouriteOrder, initialChannelId: String?, sources: List<Source>,
    dismiss: () -> Unit, reload: () -> Unit, save: suspend (List<String>, List<String>) -> Unit,
) {
    var order by remember(initial) { mutableStateOf(initial) }
    var index by remember(initial) { mutableIntStateOf(initial.visible.indexOfFirst {
        initial.slots[it].channel?.id == initialChannelId
    }.coerceAtLeast(0)) }
    var picked by remember { mutableStateOf<Int?>(null) }
    var saving by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val rows = rememberLazyListState((index - 2).coerceAtLeast(0))
    val count = order.visible.size
    val hidden = order.slots.size - count
    val scope = rememberCoroutineScope()
    val providers = remember(sources) { sources.associate { it.id to it.name } }
    LaunchedEffect(Unit) { focus.requestFocus() }
    KeepOptionVisible(rows, index)
    fun choose(row: Int) {
        if (saving || failure) return
        saved = false
        index = row
        val from = picked
        if (from == null) { picked = row; return }
        if (from == row) { picked = null; return }
        saving = true
        scope.launch {
            try {
                val next = order.place(from, row)
                save(order.ids, next.ids)
                order = next
                picked = null
                saved = true
                if (closing) dismiss()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                failure = true
                picked = null
                index = from
            } finally {
                saving = false
                closing = false
            }
        }
    }
    fun back() {
        val origin = picked
        when {
            saving -> closing = true
            origin != null -> { index = origin; picked = null }
            else -> dismiss()
        }
    }

    var pressed by remember { mutableIntStateOf(0) }
    fun navigate(event: KeyEvent): Boolean {
        val key = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN
        val first = down && event.repeatCount == 0
        if (event.isCanceled) { pressed = 0; return true }
        if (first) pressed = key
        if (pressed != key) return true
        if (!down) pressed = 0
        val forward = key == KeyEvent.KEYCODE_DPAD_DOWN || key == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
        when {
            key == KeyEvent.KEYCODE_BACK || key == KeyEvent.KEYCODE_ESCAPE -> if (!down) back()
            saving -> Unit
            key.isSelectButton -> if (!down) { if (failure) reload() else choose(index) }
            failure -> Unit
            key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN -> if (down) {
                index = (index + if (forward) 1 else -1).coerceIn(0, count - 1)
                saved = false
            }
            key == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD || key == KeyEvent.KEYCODE_MEDIA_REWIND -> {
                val page = rows.visibleOptionCount()
                if (event.held) index = if (forward) count - 1 else 0
                else if (first) index = (index + if (forward) page else -page).coerceIn(0, count - 1)
                saved = false
            }
        }
        return true
    }
    val active = order.at(index, picked, index)
    val moving = picked != null
    val name = active.channel?.name ?: active.name
    Column(Modifier.fillMaxSize().focusRequester(focus).onPreviewKeyEvent { navigate(it.nativeKeyEvent) }
        .semantics { contentDescription = "Favourite order"; stateDescription = name }.focusable()
        .padding(horizontal = 34.dp, vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Outlined.SwapVert, null, tint = Mint, modifier = Modifier.size(24.dp))
            Text("Reorder favourites", Modifier.weight(1f), fontSize = 23.sp, fontWeight = FontWeight.Bold)
            if (saving) Text("Saving…", color = Muted, fontSize = 14.sp)
            if (saved) Text("Order saved", color = Mint, fontSize = 14.sp)
            Text("${index + 1} / $count", color = Mint, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        }
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            LazyColumn(Modifier.weight(1f).fillMaxHeight(), state = rows,
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                // The position stays anchored as the selected channel moves across page boundaries.
                items(count) { row ->
                    val channel = requireNotNull(order.at(row, picked, index).channel)
                    val focused = row == index
                    val tint = if (focused && !moving) Background else Foreground
                    val shape = RoundedCornerShape(10.dp)
                    Row(Modifier.fillMaxWidth().height(48.dp).clip(shape).background(when {
                        focused && moving -> Selection
                        focused -> Mint
                        else -> Panel
                    }).then(if (focused && moving) Modifier.border(2.dp, Mint, shape) else Modifier)
                        .focusProperties { canFocus = false }.semantics { selected = focused }
                        .clickable(enabled = !saving && !failure) { choose(row) }.padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                        Text("${row + 1}", Modifier.width(39.dp), color = if (focused) tint else Muted, fontSize = 14.sp)
                        ChannelMark(channel, Modifier.size(50.dp, 31.dp).background(Tile, RoundedCornerShape(6.dp)))
                        Text(channel.name, Modifier.weight(1f), color = tint, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (channel.catchupDays > 0) Icon(Icons.Outlined.History, "Catch-up", Modifier.size(16.dp), tint = tint)
                        Icon(if (focused && moving) Icons.Outlined.SwapVert else Icons.Outlined.DragHandle, null,
                            Modifier.size(19.dp), tint = if (!focused) Muted else if (moving) Mint else Background)
                    }
                }
            }
            Column(Modifier.width(286.dp).fillMaxHeight().clip(RoundedCornerShape(15.dp)).background(Panel)
                .padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (moving) "Moving favourite" else "Selected favourite", fontSize = 14.sp, color = Mint)
                Text(name, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val source = providers[active.sourceId]
                Text(listOfNotNull(source, active.channel?.category).joinToString("  ·  "), fontSize = 13.sp, color = Muted,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                HorizontalDivider(color = Line)
                if (failure) {
                    Text("Couldn’t save this move. Your list may have changed.", color = MaterialTheme.colorScheme.error)
                    Text("Select to reload favourites", fontSize = 14.sp)
                } else {
                    Text(if (moving) "Move with ↑ and ↓" else "Select to pick up", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Text(if (moving) "Select to place and save" else "Each move saves when you place it.", fontSize = 14.sp, color = Muted)
                    Spacer(Modifier.weight(1f))
                    if (hidden > 0) Text("$hidden hidden · Their positions stay fixed.", fontSize = 13.sp, color = Muted)
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Outlined.FastRewind, null, Modifier.size(18.dp), tint = Mint)
            Icon(Icons.Outlined.FastForward, null, Modifier.size(18.dp), tint = Mint)
            Text("Page   ·   Hold to jump to either end", color = Muted, fontSize = 13.sp)
            Spacer(Modifier.weight(1f))
            Text(if (moving && !saving) "Back  Cancel move" else "Back  Close", color = Mint, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}
