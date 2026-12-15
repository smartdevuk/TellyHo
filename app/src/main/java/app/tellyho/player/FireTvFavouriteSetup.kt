package app.tellyho.player

import android.view.KeyEvent
import android.view.ViewConfiguration
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable internal fun FireTvFavouriteSetup(viewModel: LibraryViewModel, initialChannelId: String?,
                                             onViewFavourites: (String) -> Unit, dismiss: () -> Unit) {
    val state = remember { viewModel.state.value }
    val source = state.filters.source.takeIf { state.section == Section.Guide }.orEmpty()
    val groups = remember { FireTvGroups.load(viewModel.guidePreferences, source) }
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var viewAfterSave by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf("") }
    var attempt by remember { mutableIntStateOf(0) }
    var catalogue by remember { mutableStateOf<FireTvStations?>(null) }
    val selected = remember { mutableStateMapOf<String, Boolean>() }
    // Preserve the order in which the viewer picked channels, independent of visible rows and search results.
    val order = remember { linkedSetOf<String>() }
    LaunchedEffect(attempt) {
        failure = ""
        try {
            val stations = withContext(Dispatchers.IO) { viewModel.repository.store.tvStations(source) }
            order.clear()
            selected.clear()
            order.addAll(stations.saved.keys)
            for (id in order) selected[id] = true
            catalogue = stations
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failure = "Couldn’t load channels." }
    }
    fun finish(show: Boolean) {
        if (saving) return
        val changes = catalogue?.changes(order)
        if (changes == null || !show && changes.add.isEmpty() && changes.remove.isEmpty()) {
            dismiss()
            return
        }
        viewAfterSave = show
        saving = true
        scope.launch {
            try {
                val first = viewModel.saveTvFavourites(changes, show, source)
                if (show && first != null) onViewFavourites(first)
                dismiss()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failure = "Couldn’t save changes. Your original list is safe." }
            finally { saving = false }
        }
    }
    Dialog(onDismissRequest = { finish(false) }, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Surface(color = Background, modifier = Modifier.fillMaxSize()) {
            val stations = catalogue
            if (stations != null) {
                FireTvStationPicker(stations, groups, state.sources, initialChannelId, state.filters, selected, saving,
                    toggle = { id ->
                        if (order.remove(id)) selected.remove(id)
                        else { order.add(id); selected[id] = true }
                    }, finish = ::finish)
            } else if (failure.isEmpty()) Box(contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(32.dp), color = Mint)
            }
        }
        if (failure.isNotEmpty()) AlertDialog(onDismissRequest = { if (catalogue == null) dismiss() else failure = "" },
            title = { Text(failure) }, text = { Text(if (catalogue == null) "Try loading your channels again."
                else "Retry to keep your picks. Reload discards unsaved changes and reads the latest channels.") },
            confirmButton = {
                val focus = remember { FocusRequester() }
                TextButton(onClick = { failure = ""; if (catalogue == null) attempt++ else finish(viewAfterSave) },
                    modifier = Modifier.focusRequester(focus).fireTvFocus()) { Text("Retry") }
                LaunchedEffect(Unit) { focus.requestFocus() }
            }, dismissButton = {
                TextButton(onClick = { if (catalogue == null) dismiss() else { catalogue = null; attempt++ } },
                    modifier = Modifier.fireTvFocus()) { Text(if (catalogue == null) "Close" else "Reload") }
            })
    }
}

private enum class SetupPane { Groups, Channels, Toolbar }
private enum class SetupAction(val label: String, val icon: ImageVector) {
    Search("Search groups or channels", Icons.Outlined.Search),
    Catchup("Catch-up", Icons.Outlined.History),
    Quality("FHD", Icons.Outlined.HighQuality),
    View("View favourites", Icons.Outlined.Favorite),
    Done("Done", Icons.Outlined.Check)
}

@Composable internal fun FireTvStationPicker(stations: FireTvStations, shortcuts: FireTvGroups, sources: List<Source>,
                                             initialId: String?, initial: Filters, saved: Map<String, Boolean>,
                                             saving: Boolean, toggle: (String) -> Unit, finish: (Boolean) -> Unit) {
    val focus = remember { FocusRequester() }
    var searchOpen by remember { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    // A pin changes the badge immediately. Keep rows still until the next visit.
    var storedGroups by remember(shortcuts) { mutableStateOf(shortcuts) }
    var filter by remember { mutableStateOf(FireTvStationFilter(catchup = initial.catchup)) }
    val matches by produceState<FireTvMatches?>(null, stations, filter) {
        if (filter.search.isNotBlank() && value?.filter?.search != filter.search) delay(100)
        value = withContext(Dispatchers.Default) { FireTvMatches(filter, stations, shortcuts) }
    }
    val current = matches
    val busy = saving || current?.filter != filter
    var pane by remember { mutableStateOf(SetupPane.Channels) }
    var previous by remember { mutableStateOf(pane) }
    var action by remember { mutableStateOf(SetupAction.Search) }
    val providerNames = remember(sources) { sources.filter { it.type != "plex" }.associate { it.id to it.name } }
    val firstGroup = remember { initial.category.takeUnless { initial.favourites }.orEmpty() }
    var group by remember { mutableStateOf(firstGroup) }
    val anchors = remember { mutableMapOf(firstGroup to initialId) }
    val groups = current?.groups ?: listOf("")
    val groupIndex = remember(groups, group) { groups.indexOf(group).coerceAtLeast(0) }
    val active = groups[groupIndex]
    val channels = current?.channels(active).orEmpty()
    var index by remember(current, active) {
        mutableIntStateOf(anchors[active]?.let { id -> channels.indexOfFirst { it.id == id } }?.coerceAtLeast(0) ?: 0)
    }
    val channel = channels.getOrNull(index)
    val groupRows = rememberLazyListState()
    val channelRows = key(active, current) { rememberLazyListState((index - 2).coerceAtLeast(0)) }
    KeepOptionVisible(groupRows, groupIndex)
    if (channels.isNotEmpty()) KeepOptionVisible(channelRows, index)
    LaunchedEffect(searchOpen) { if (!searchOpen) focus.requestFocus() }
    LaunchedEffect(current) {
        if (current != null && !busy) {
            group = active
            if (channels.isEmpty() && pane != SetupPane.Toolbar) { pane = SetupPane.Toolbar; action = SetupAction.Search }
        }
    }
    fun selectGroup(position: Int, enter: Boolean) {
        group = groups[position.coerceIn(groups.indices)]
        pane = if (enter) SetupPane.Channels else SetupPane.Groups
    }
    fun closeSearch(showResults: Boolean) {
        keyboard?.hide()
        searchOpen = false
        previous = SetupPane.Channels
        if (showResults && (busy || channels.isNotEmpty())) pane = SetupPane.Channels
    }
    fun selectAction(choice: SetupAction) {
        if (saving) return
        when (choice) {
            SetupAction.Search -> {
                pane = SetupPane.Toolbar
                action = choice
                searchOpen = true
            }
            SetupAction.Catchup -> filter = filter.copy(catchup = !filter.catchup)
            SetupAction.Quality -> filter = filter.copy(fullHd = !filter.fullHd)
            SetupAction.View -> if (saved.isNotEmpty()) finish(true)
            SetupAction.Done -> finish(false)
        }
    }
    fun toolbar(choice: SetupAction) {
        if (pane != SetupPane.Toolbar) previous = pane
        pane = SetupPane.Toolbar
        action = choice
    }
    val selectedKey = when (pane) {
        SetupPane.Groups -> "group:$active"
        SetupPane.Channels -> channel?.id
        SetupPane.Toolbar -> action.name
    }
    var pressed by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    var pinJob by remember { mutableStateOf<Job?>(null) }
    fun clearPress() { pressed = null; pinJob?.cancel(); pinJob = null }
    fun togglePin() {
        if (pane == SetupPane.Groups && active.isNotBlank() && pressed == selectedKey) {
            clearPress()
            storedGroups = storedGroups.toggle(active)
        }
    }
    DisposableEffect(current) { onDispose { clearPress() } }
    var pageKey by remember { mutableIntStateOf(0) }
    fun handle(event: KeyEvent): Boolean {
        val key = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN
        if (event.isCanceled || !key.isSelectButton) clearPress()
        if (event.isCanceled || key != pageKey) pageKey = 0
        if (event.isCanceled || saving) return true
        if (key == KeyEvent.KEYCODE_BACK || key == KeyEvent.KEYCODE_ESCAPE) {
            if (!down) {
                if (searchOpen) closeSearch(false) else finish(false)
            }
            return true
        }
        if (searchOpen) {
            when (key) {
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER ->
                    if (!down) closeSearch(true)
                KeyEvent.KEYCODE_MENU -> if (!down) { group = ""; filter = filter.copy(search = "") }
                else -> return false
            }
            return true
        }
        if (key.isSelectButton) {
            if (down && event.repeatCount == 0) {
                clearPress()
                pressed = selectedKey
                if (!busy && pane == SetupPane.Groups && active.isNotBlank()) pinJob = scope.launch {
                    delay(ViewConfiguration.getLongPressTimeout().toLong())
                    togglePin()
                }
            }
            if (event.held && !busy) togglePin()
            if (!down) {
                val valid = pressed != null && pressed == selectedKey
                clearPress()
                if (valid && pane == SetupPane.Toolbar) selectAction(action)
                else if (valid && !busy && pane == SetupPane.Groups) selectGroup(groupIndex, true)
                else if (valid && !busy && channel != null) toggle(channel.id)
            }
            return true
        }
        when (key) {
            KeyEvent.KEYCODE_MENU -> if (!down) {
                if (pane == SetupPane.Toolbar && channels.isNotEmpty()) pane = previous else toolbar(SetupAction.Search)
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> if (!down && saved.isNotEmpty()) finish(true)
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> if (down && event.repeatCount == 0) {
                val right = key == KeyEvent.KEYCODE_DPAD_RIGHT
                when (pane) {
                    SetupPane.Toolbar -> {
                        val options = SetupAction.entries.filter { it != SetupAction.View || saved.isNotEmpty() }
                        action = options[(options.indexOf(action) + if (right) 1 else -1).coerceIn(options.indices)]
                    }
                    SetupPane.Channels -> if (right) toolbar(if (saved.isEmpty()) SetupAction.Done else SetupAction.View)
                        else pane = SetupPane.Groups
                    SetupPane.Groups -> if (right) pane = SetupPane.Channels else toolbar(SetupAction.Search)
                }
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                val forward = key == KeyEvent.KEYCODE_DPAD_DOWN || key == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
                val page = key == KeyEvent.KEYCODE_MEDIA_REWIND || key == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
                if (pane == SetupPane.Toolbar) {
                    if (down && forward && event.repeatCount == 0 && !busy && channels.isNotEmpty()) pane = previous
                } else if (!busy) {
                    val inGroups = pane == SetupPane.Groups
                    val from = if (inGroups) groupIndex else index
                    val end = if (inGroups) groups.lastIndex else channels.lastIndex
                    val step = if (page) (if (inGroups) groupRows else channelRows).visibleOptionCount() else 1
                    if (page && down && event.repeatCount == 0) pageKey = key
                    val next = when {
                        page && pageKey == key && event.held -> if (forward) end else 0
                        !down || page && event.repeatCount != 0 -> return true
                        from == 0 && !forward && !page && event.repeatCount == 0 -> { toolbar(SetupAction.Search); return true }
                        else -> (from + if (forward) step else -step).coerceIn(0, end.coerceAtLeast(0))
                    }
                    if (inGroups) selectGroup(next, false)
                    else if (next in channels.indices) { index = next; anchors[active] = channels[next].id }
                }
                if (!down) pageKey = 0
            }
            else -> return false
        }
        return true
    }
    val target = when (pane) {
        SetupPane.Toolbar -> action.label
        SetupPane.Groups -> active.ifBlank { "All channels" }
        SetupPane.Channels -> channel?.name.orEmpty()
    }
    Column(Modifier.fillMaxSize().focusRequester(focus).onPreviewKeyEvent { handle(it.nativeKeyEvent) }
        .semantics { contentDescription = "Favourites editor"; stateDescription = target }.focusable()
        .padding(horizontal = 32.dp, vertical = 20.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Outlined.Favorite, null, Modifier.size(23.dp), tint = Mint)
            Text("Set up favourites", fontSize = 23.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            if (busy) CircularProgressIndicator(Modifier.size(17.dp), strokeWidth = 2.dp)
            Text(if (saving) "Saving…" else "${saved.size} selected", color = Mint, fontSize = 15.sp, fontWeight = FontWeight.Medium)
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SetupAction.entries.forEach { button ->
                val text = if (button == SetupAction.Search && filter.search.isNotBlank()) filter.search else button.label
                val checked = button == SetupAction.Catchup && filter.catchup || button == SetupAction.Quality && filter.fullHd
                val enabled = button != SetupAction.View || saved.isNotEmpty()
                val focused = pane == SetupPane.Toolbar && action == button
                val tint = if (focused) Background else if (checked) Mint else if (!enabled) Muted.copy(alpha = .5f) else Foreground
                val width = if (button == SetupAction.Search) Modifier.weight(1f) else Modifier
                Row(width.height(39.dp).clip(RoundedCornerShape(10.dp))
                    .background(if (focused) Mint else if (checked) Selection else Tile)
                    .clickable(enabled = enabled) { selectAction(button) }.padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    Icon(if (checked) Icons.Outlined.CheckCircle else button.icon, null, Modifier.size(17.dp), tint = tint)
                    if (button == SetupAction.Search && searchOpen) {
                        val field = remember { FocusRequester() }
                        BasicTextField(filter.search, { group = ""; filter = filter.copy(search = it) },
                            Modifier.weight(1f).focusRequester(field).semantics { contentDescription = "Find a channel or group" },
                            singleLine = true, textStyle = TextStyle(color = tint, fontSize = 14.sp),
                            cursorBrush = SolidColor(tint), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { closeSearch(true) }))
                        LaunchedEffect(Unit) { field.requestFocus(); keyboard?.show() }
                    } else Text(text, color = tint, fontWeight = FontWeight.SemiBold, fontSize = 13.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val counter = if (groupIndex > 0) "$groupIndex / ${groups.lastIndex}" else groups.lastIndex.toString()
            SetupColumn("Groups", counter, Modifier.weight(.34f)) {
                LazyColumn(Modifier.fillMaxSize(), state = groupRows, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    itemsIndexed(groups, key = { _, name -> name }) { i, name ->
                        val chosen = name == active
                        val focused = chosen && pane == SetupPane.Groups
                        val tint = if (focused) Background else if (chosen) Mint else Foreground
                        Row(Modifier.fillMaxWidth().height(40.dp).clip(RoundedCornerShape(8.dp))
                            .background(if (focused) Mint else if (chosen) Selection else Color.Transparent)
                            .clickable { selectGroup(i, true) }.padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            if (name in storedGroups.pinned) Icon(Icons.Outlined.PushPin, "Pinned", Modifier.size(16.dp), tint = tint)
                            Text(name.ifBlank { "All channels" }, Modifier.weight(1f), fontSize = 14.sp,
                                fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, color = tint)
                            Text("${current?.channels(name)?.size ?: 0}", fontSize = 12.sp, color = if (focused) tint else Muted)
                        }
                    }
                }
            }
            SetupColumn(active.ifBlank { "Channels" }, if (channel != null) "${index + 1} / ${channels.size}" else "", Modifier.weight(.66f)) {
                if (channels.isEmpty() && !busy) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("No matches. Change your search or filters above.", color = Muted, fontSize = 14.sp)
                } else LazyColumn(Modifier.fillMaxSize(), state = channelRows, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    itemsIndexed(channels, key = { _, item -> item.id }) { row, item ->
                        val focused = pane == SetupPane.Channels && index == row
                        val subtitle = if (providerNames.size > 1) listOfNotNull(providerNames[item.sourceId], item.group).joinToString("  ·  ") else item.group
                        StationRow(item, subtitle, focused, item.id in saved) { if (!saving && !busy) toggle(item.id) }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 9.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Menu, null, Modifier.size(17.dp), tint = Mint)
            val hint = when {
                pane == SetupPane.Groups && active.isNotBlank() ->
                    if (active in storedGroups.pinned) "Hold Select to unpin group" else "Hold Select to pin group"
                pane == SetupPane.Groups -> "Right  Browse channels"
                searchOpen -> "Down  View matches"
                pane == SetupPane.Toolbar && channels.isEmpty() -> "Select  Change filter"
                pane == SetupPane.Toolbar -> "Down  Return to list"
                else -> "Select  Add or remove"
            }
            Text(if (searchOpen) "  Clear search    ·    $hint    " else "  Search & filters    ·    $hint    ·    ", fontSize = 12.sp, color = Muted)
            if (!searchOpen) {
                Icon(Icons.Outlined.FastRewind, null, Modifier.size(17.dp), tint = Muted)
                Icon(Icons.Outlined.FastForward, null, Modifier.size(17.dp), tint = Muted)
                Text(" Page", fontSize = 12.sp, color = Muted)
                if (saved.isNotEmpty()) {
                    Text("    ·    ", fontSize = 12.sp, color = Muted)
                    Icon(Icons.Outlined.PlayArrow, null, Modifier.size(15.dp), tint = Muted)
                    Icon(Icons.Outlined.Pause, null, Modifier.size(14.dp), tint = Muted)
                    Text(" View favourites", fontSize = 12.sp, color = Muted)
                }
            }
            Spacer(Modifier.weight(1f))
            Text(if (searchOpen) "Back  Close keyboard" else "Back  Save & close", color = Mint, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
        }
    }
}

@Composable private fun SetupColumn(title: String, count: String, modifier: Modifier, content: @Composable () -> Unit) {
    Column(modifier.fillMaxHeight().clip(RoundedCornerShape(14.dp)).background(Panel)
        .border(1.dp, Line, RoundedCornerShape(14.dp)).padding(horizontal = 8.dp, vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth().height(30.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, color = Mint, fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold)
            Text(count, color = Muted, fontSize = 12.sp)
        }
        content()
    }
}

@Composable private fun StationRow(item: FireTvStation, subtitle: String, focused: Boolean, favourite: Boolean, toggle: () -> Unit) {
    val tint = if (focused) Background else Foreground
    Row(Modifier.fillMaxWidth().height(45.dp).clip(RoundedCornerShape(9.dp))
        .background(if (focused) Mint else if (favourite) Selection else Color.Transparent)
        .semantics { selected = favourite; contentDescription = item.name }.clickable(onClick = toggle)
        .padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Artwork(item.logo, item.name, Modifier.size(40.dp, 32.dp).clip(RoundedCornerShape(6.dp)).background(Tile), true, ::channelInitials)
        Column(Modifier.weight(1f)) {
            Text(item.name, color = tint, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = if (focused) tint else Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (item.days > 0) {
            Icon(Icons.Outlined.History, "Catch-up available", Modifier.size(17.dp), tint = if (focused) tint else Mint)
            Text("${item.days}d", fontSize = 12.sp, color = if (focused) tint else Mint)
        }
        Icon(if (favourite) Icons.Outlined.Favorite else Icons.Outlined.FavoriteBorder,
            if (favourite) "Remove favourite" else "Add favourite", Modifier.size(20.dp),
            tint = if (focused) tint else if (favourite) Mint else Muted)
    }
}
