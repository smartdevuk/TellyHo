package app.tellyho.player

import androidx.compose.foundation.background
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Sort
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

val Selection = Color(0xFF103632)
val Background = Color(0xFF080C11)
val Panel = Color(0xFF10171F)
val Line = Color(0xFF293541)
val Mint = Color(0xFF45E9CD)
val Muted = Color(0xFFAAB8C9)
val Foreground = Color(0xFFF4F7FB)
val Tile = Color(0xFF1A252F)
@Composable fun TellyHoTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme(primary = Mint, onPrimary = Color(0xFF052620), primaryContainer = Selection, onPrimaryContainer = Mint, secondary = Mint, secondaryContainer = Selection, onSecondaryContainer = Mint, surfaceContainer = Panel, surfaceContainerHigh = Tile, surfaceContainerHighest = Tile, surfaceContainerLow = Panel, surfaceTint = Color.Transparent, onSurfaceVariant = Muted, outlineVariant = Line, background = Background, surface = Panel, surfaceVariant = Tile, onSurface = Foreground, onBackground = Foreground, outline = Line),
        shapes = Shapes(small = RoundedCornerShape(10.dp), medium = RoundedCornerShape(14.dp), large = RoundedCornerShape(20.dp))) {
        Surface(color = Background, contentColor = Foreground, content = content)
    }
}
fun clock(time: Long): String = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(time))
fun length(milliseconds: Long): String { val seconds = milliseconds.coerceAtLeast(0) / 1000; return if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds % 3600 / 60, seconds % 60) else "%d:%02d".format(seconds / 60, seconds % 60) }
@Composable fun SmallIcon(icon: ImageVector, label: String, modifier: Modifier = Modifier, enabled: Boolean = true, tint: Color = Muted, action: () -> Unit) {
    IconButton(onClick = action, modifier = modifier.size(48.dp).fireTvFocus(), enabled = enabled) { Icon(icon, contentDescription = label, modifier = Modifier.size(20.dp), tint = if (enabled) tint else tint.copy(alpha = .35f)) }
}
@Composable fun PageHeading(title: String, eyebrow: String = "", subtitle: String = "") {
    Column(Modifier.padding(bottom = 14.dp)) {
        if (eyebrow.isNotBlank()) Text(eyebrow, fontSize = 11.sp, fontWeight = FontWeight.Medium, color = Mint)
        Text(title, fontSize = 26.sp, fontWeight = FontWeight.Bold, letterSpacing = (-.7).sp)
        if (subtitle.isNotBlank()) Text(subtitle, color = Muted, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 4.dp))
    }
}
@Composable fun QuietEmpty(title: String, subtitle: String, icon: ImageVector = Icons.Outlined.Tv, actionLabel: String? = null, action: () -> Unit = {}) {
    Column(Modifier.fillMaxWidth().padding(vertical = 36.dp, horizontal = 12.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(icon, null, tint = Mint, modifier = Modifier.size(36.dp))
        Text(title, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
        Text(subtitle, color = Muted, fontSize = 12.sp)
        if (actionLabel != null) Button(onClick = action, modifier = Modifier.fireTvFocus()) { Text(actionLabel) }
    }
}
@Composable fun Choice(label: String, active: Boolean, onClick: () -> Unit) {
    FilterChip(selected = active, onClick = onClick, modifier = Modifier.fireTvFocus(), shape = RoundedCornerShape(11.dp), border = BorderStroke(1.dp, if (active) Color(0xFF29675D) else Line), label = { Text(label, fontSize = 13.sp, fontWeight = FontWeight.Medium) }, colors = FilterChipDefaults.filterChipColors(containerColor = Panel, labelColor = Muted, selectedContainerColor = Selection, selectedLabelColor = Mint))
}
@Composable fun Picker(label: String, value: String, choices: List<String>, onChange: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    OutlinedButton(onClick = { search = ""; open = true }, modifier = Modifier.fireTvFocus(), contentPadding = PaddingValues(horizontal = 12.dp)) {
        Text(value.ifBlank { label }, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp, modifier = Modifier.widthIn(max = 180.dp))
        Icon(Icons.Outlined.ExpandMore, null, modifier = Modifier.size(17.dp))
    }
    if (open) androidx.compose.ui.window.Dialog(onDismissRequest = { open = false }, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.widthIn(max = 520.dp).fillMaxWidth().padding(horizontal = 12.dp).heightIn(max = 480.dp), color = Panel, shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.padding(12.dp)) {
                val searchable = label == "All groups" || choices.size > 12
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (searchable) LibraryTextField(search, { search = it }, singleLine = true, label = { Text(label) }, placeholder = { Text(if (label == "All groups") "Search groups" else "Search options") },
                        leadingIcon = { Icon(Icons.Outlined.Search, null) }, trailingIcon = { if (search.isNotEmpty()) SmallIcon(Icons.Outlined.Close, "Clear filter") { search = "" } }, modifier = Modifier.weight(1f))
                    else Text(label, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    SmallIcon(Icons.Outlined.Close, "Close picker") { open = false }
                }
                val matches = remember(choices, search) { choices.filter { it.contains(search.trim(), ignoreCase = true) } }
                val list = androidx.compose.foundation.lazy.rememberLazyListState()
                LaunchedEffect(search) { list.scrollToItem(0) }
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 320.dp).padding(top = 8.dp), state = list) {
                    item { TextButton(onClick = { onChange(""); open = false }, modifier = Modifier.fillMaxWidth().fireTvFocus()) { Text(label) } }
                    items(matches) { option -> TextButton(onClick = { onChange(option); open = false }, modifier = Modifier.fillMaxWidth().fireTvFocus()) { Text(option, color = if (option == value) Mint else Foreground) } }
                    if (matches.isEmpty()) item { Text("No matching groups or options", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(12.dp)) }
                }
            }
        }
    }
}
@Composable fun Artwork(url: String, title: String, modifier: Modifier = Modifier, isLive: Boolean = false,
                        fallbackLabel: (String) -> String = { it }) {
    Box(modifier.background(if (isLive) Color.Transparent else Tile), contentAlignment = Alignment.Center) {
        var failed by remember(url) { mutableStateOf(url.isBlank()) }
        if (url.startsWith("plex-art://")) PlexArtwork(url, title, Modifier.fillMaxSize())
        else if (url.startsWith("http://") || url.startsWith("https://")) AsyncImage(url, title, modifier = Modifier.fillMaxSize(),
            onError = { failed = true }, onSuccess = { failed = false }, contentScale = if (isLive) ContentScale.Fit else ContentScale.Crop)
        if (failed || (!url.startsWith("http") && !url.startsWith("plex-art://"))) {
            if (isLive) Text(remember(title, fallbackLabel) { fallbackLabel(title) }, color = Foreground, fontSize = 10.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, modifier = Modifier.padding(2.dp))
            else PosterFallback(title)
        }
    }
}
@Composable private fun SortPicker(current: LibrarySort, choose: (LibrarySort) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fireTvFocus(),
            contentPadding = PaddingValues(horizontal = 10.dp), border = BorderStroke(1.dp, Color(0xFF29675D)),
            colors = ButtonDefaults.outlinedButtonColors(containerColor = Selection)) {
            Icon(Icons.AutoMirrored.Outlined.Sort, "Sort by", modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(5.dp))
            Text(current.label, fontSize = 12.sp, maxLines = 1)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            LibrarySort.entries.forEach { option ->
                DropdownMenuItem(text = { Text(option.label, color = if (current == option) Mint else Foreground) },
                    trailingIcon = { if (current == option) Icon(Icons.Outlined.Check, "Selected", tint = Mint) },
                    modifier = Modifier.fireTvFocus(), onClick = { open = false; choose(option) })
            }
        }
    }
}
@Composable fun LibraryFilters(state: LibraryState, filter: ((Filters) -> Filters) -> Unit, live: Boolean = false, showSearch: Boolean = true) {
    if (showSearch) LibraryTextField(value = state.filters.search, onValueChange = { text -> filter { it.copy(search = text) } }, singleLine = true,
        leadingIcon = { Icon(Icons.Outlined.Search, null, Modifier.size(19.dp)) }, placeholder = { Text(when {
            live -> "Channels, live & next 90 minutes…"
            state.section == Section.Series -> "Search series"
            else -> "Search films"
        }, fontSize = 14.sp) }, modifier = Modifier.fillMaxWidth())
    LazyRow(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically, contentPadding = PaddingValues(vertical = 8.dp)) {
        if (state.section == Section.Guide) {
            item { Choice("Favourites", state.filters.favourites) { filter { it.copy(favourites = !it.favourites) } } }
            item { Choice("All channels", !state.filters.favourites && state.filters.category.isBlank() && state.filters.collection.isBlank()) { filter { it.copy(favourites = false, category = "", collection = "") } } }
        }
        if (live) items(state.collections, key = { it.id }) { collection ->
            Choice(collection.name, !state.filters.favourites && state.filters.collection == collection.id) { filter { it.copy(collection = collection.id, favourites = false, category = "") } }
        }
        if (live) item { Choice("◷ Catch-up", state.filters.catchup) { filter { it.copy(catchup = !it.catchup) } } }
        if (!live) item { SortPicker(state.filters.sort) { sort -> filter { it.copy(sort = sort) } } }
        item { Picker("All groups", state.filters.category.takeUnless { state.section == Section.Guide && state.filters.favourites }.orEmpty(), state.categories) { category -> filter { it.copy(collection = "", category = category, favourites = if (state.section == Section.Guide) false else it.favourites) } } }
        if (!live && state.genres.isNotEmpty()) item { Picker("All genres", state.filters.genre, state.genres) { genre -> filter { it.copy(genre = genre) } } }
        val providers = state.sources.filterNot { live && it.type == "plex" }
        if (providers.size > 1) item { Picker("All providers", providers.find { it.id == state.filters.source }?.name.orEmpty(), providers.map { it.name }) { source -> filter { it.copy(source = providers.find { it.name == source }?.id.orEmpty()) } } }
    }
}
// Keep only the catalogue position while the TV player replaces the grid. The grid itself can be disposed.
internal class FireTvPosterReturn {
    data class Position(val id: String, val group: String, val first: Int, val offset: Int) {
        fun matches(item: Channel): Boolean = item.id == id || item.groupId == group
    }
    private var opened: Position? = null
    var pending: Position? = null
        private set
    fun opened(item: Channel, first: Int, offset: Int) {
        opened = Position(item.id, item.groupId, first, offset)
    }
    fun startPlayback() { pending = opened }
    fun consumed() { pending = null }
}

@Composable internal fun MediaLibraryScreen(state: LibraryState, filter: ((Filters) -> Filters) -> Unit,
                                            details: (Channel) -> Unit, more: () -> Unit, tvPosters: FireTvPosterReturn? = null) {
    Column {
        PageHeading(if (state.section == Section.Movies) "Films" else "Series")
        LibraryFilters(state, filter)
        if (state.items.isEmpty()) QuietEmpty("Nothing here yet.", "Try another group or refresh your provider.")
        else TitleGrid(state.items, state.sources, state.filters, details, more, Modifier.weight(1f), tvPosters)
    }
}

@Composable internal fun TitleGrid(titles: List<Channel>, sources: List<Source>, filters: Filters, details: (Channel) -> Unit,
                                   more: () -> Unit, modifier: Modifier = Modifier, tvPosters: FireTvPosterReturn? = null) {
    val query = filters.copy(limit = 0)
    val restore = remember(query, tvPosters) { tvPosters?.pending }
    val grid = androidx.compose.foundation.lazy.grid.rememberLazyGridState(restore?.first ?: 0, restore?.offset ?: 0)
    var restoreId by remember(query) { mutableStateOf<String?>(null) }
    LaunchedEffect(query) {
        if (restore == null) {
            grid.scrollToItem(0)
        } else {
            tvPosters?.consumed()
            val index = titles.indexOfFirst(restore::matches)
            if (index >= 0) {
                // A provider refresh or a change of layout can move the selected title to another row.
                withFrameNanos { }
                if (grid.layoutInfo.visibleItemsInfo.none { it.index == index }) grid.scrollToItem(index)
                restoreId = titles[index].id
            }
        }
    }
    LazyVerticalGrid(columns = GridCells.Adaptive(100.dp), state = grid, horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp), contentPadding = PaddingValues(bottom = 24.dp), modifier = modifier) {
        items(titles, key = { it.id }) { item ->
            val target = if (tvPosters != null && item.id == restoreId) {
                val focus = remember { FocusRequester() }
                LaunchedEffect(focus) {
                    focus.requestFocus()
                    restoreId = null
                }
                Modifier.focusRequester(focus)
            } else Modifier
            PosterCard(item, sources, Modifier.fillMaxWidth().then(target)) {
                tvPosters?.opened(it, grid.firstVisibleItemIndex, grid.firstVisibleItemScrollOffset)
                details(it)
            }
        }
        if (titles.size >= filters.limit && filters.limit < 10_000) item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
            OutlinedButton(onClick = more, modifier = Modifier.fillMaxWidth().fireTvFocus()) { Text("Load more") }
        }
    }
}
@Composable fun LiveScreen(state: LibraryState, filter: ((Filters) -> Filters) -> Unit, play: (Channel, Programme?) -> Unit, favourite: (Channel) -> Unit, more: () -> Unit) {
    Column {
        if (BuildConfig.IS_FIRE_TV) PageHeading("Live TV")
        LibraryFilters(state, filter, live = true)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(7.dp), modifier = Modifier.weight(1f)) {
            items(state.items, key = { it.id }) { item ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Panel).fireTvFocus().combinedClickable(onClick = { play(item, null) }, onLongClick = { favourite(item) }, onLongClickLabel = if (item.favourite) "Remove favourite" else "Add favourite", hapticFeedbackEnabled = true).padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Artwork(item.logo, item.name, Modifier.size(43.dp).clip(RoundedCornerShape(6.dp)), true)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(item.name, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(state.programmes["${item.sourceId}:${item.epg}"]?.firstOrNull { it.current() }?.title ?: item.category, fontSize = 11.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (item.catchupDays > 0) Icon(Icons.Outlined.History, "Catch-up available", tint = Mint, modifier = Modifier.size(17.dp))
                    SmallIcon(if (item.favourite) Icons.Outlined.Favorite else Icons.Outlined.FavoriteBorder, "Favourite ${item.name}", tint = if (item.favourite) Mint else Muted) { favourite(item) }
                }
            }
            if (state.items.size >= state.filters.limit) item { OutlinedButton(onClick = more, modifier = Modifier.fillMaxWidth().fireTvFocus()) { Text("Load more channels") } }
            if (state.items.isEmpty()) item { QuietEmpty("No channels found.", "Try another group or refresh your provider.") }
        }
    }
}
