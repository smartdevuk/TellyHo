package app.tellyho.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.util.Locale

internal val Filters.selectedGroups: Set<String>
    get() = if (category.isNotBlank()) setOf(category) else groups

internal fun Filters.withGuideGroups(names: Set<String>, collectionId: String = ""): Filters = copy(
    category = names.singleOrNull().orEmpty(),
    groups = if (names.size > 1) names else emptySet(),
    collection = if (names.isEmpty()) collectionId else ""
)

internal fun Filters.availableGuideGroups(categories: List<String>, collections: List<ChannelCollection>,
                                         provider: String, hasFavourites: Boolean): Filters {
    // An initial import can publish the provider before its channels. Keep the selection until there are rows to check.
    if (categories.isEmpty()) return copy(source = provider)
    val retained = if (selectedGroups.isEmpty()) emptySet() else selectedGroups.intersect(categories.toSet())
    val selected = collection.takeIf { key -> collections.any { it.id == key } }.orEmpty()
    val filtered = withGuideGroups(retained, selected).copy(source = provider)
    if (!favourites || hasFavourites) return filtered
    if (BuildConfig.IS_FIRE_TV) return filtered.withGuideGroups(emptySet()).copy(favourites = false)
    return if (selected.isNotEmpty() || retained.isNotEmpty()) filtered.copy(favourites = false)
        else filtered.copy(favourites = false, category = categories.firstOrNull(String::isNotBlank).orEmpty())
}

private val groupNumber = Regex("[0-9]+")

internal fun sortedGroups(categories: List<String>, chosen: Set<String>): List<String> {
    val sorted = categories.map { name ->
        name to groupNumber.replace(name.lowercase(Locale.ROOT)) { it.value.padStart(12, '0') }
    }.sortedBy { it.second }.map { it.first }
    val (pinned, remaining) = sorted.partition { it in chosen }
    return pinned + remaining
}

@Composable internal fun GuideFilters(state: LibraryState, filter: ((Filters) -> Filters) -> Unit,
                                      openGroups: () -> Unit, modifier: Modifier = Modifier) {
    val filters = state.filters
    val collection = state.collections.firstOrNull { it.id == filters.collection }
    val groups = filters.selectedGroups
    val groupName = when {
        filters.favourites -> "All groups"
        collection != null -> collection.name
        groups.size > 1 -> "${groups.size} groups"
        else -> groups.firstOrNull() ?: state.sources.firstOrNull { it.id == filters.source }?.name ?: "All groups"
    }
    BoxWithConstraints(modifier) {
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val iconsOnly = maxWidth < (272 * scale).dp
        val showIcons = maxWidth >= (350 * scale).dp
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            GuideToggle("Favourites", if (filters.favourites) Icons.Outlined.Favorite else Icons.Outlined.FavoriteBorder,
                filters.favourites, showIcons, iconsOnly, state.favourites.isNotEmpty() || filters.favourites) {
                filter { it.copy(favourites = !it.favourites) }
            }
            GuideToggle("Catch-up", Icons.Outlined.History, filters.catchup, showIcons, iconsOnly) {
                filter { it.copy(catchup = !it.catchup) }
            }
            val active = !filters.favourites && (collection != null || groups.isNotEmpty() || filters.source.isNotBlank())
            Box(Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
                .clickable(role = Role.Button, onClick = openGroups)
                .semantics { contentDescription = "Choose groups" }, contentAlignment = Alignment.Center) {
                Row(Modifier.fillMaxWidth().heightIn(min = 37.dp)
                    .background(if (active) Selection else Panel, RoundedCornerShape(12.dp))
                    .border(1.dp, if (active) Mint.copy(alpha = .45f) else Line, RoundedCornerShape(12.dp))
                    .padding(horizontal = 9.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                    Text(groupName, Modifier.weight(1f, fill = false), fontWeight = FontWeight.Medium,
                        color = if (active) Mint else Foreground, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Icon(Icons.Outlined.ExpandMore, null, Modifier.size(18.dp), tint = Mint)
                }
            }
        }
    }
}

@Composable private fun GuideToggle(label: String, icon: ImageVector, checked: Boolean, showIcon: Boolean,
                                     iconsOnly: Boolean, enabled: Boolean = true, toggle: () -> Unit) {
    val tint = when { !enabled -> Muted.copy(alpha = .66f); checked -> Mint; else -> Muted }
    Box(Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
        .toggleable(checked, enabled, role = Role.Checkbox) { toggle() }, contentAlignment = Alignment.Center) {
        Row(Modifier.heightIn(min = 37.dp).widthIn(min = 48.dp)
            .background(if (checked) Selection else Panel, RoundedCornerShape(12.dp))
            .border(1.dp, if (checked) Mint.copy(alpha = .45f) else Line, RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally)) {
            if (showIcon || iconsOnly) Icon(icon, if (iconsOnly) label else null, Modifier.size(17.dp), tint = tint)
            if (!iconsOnly) Text(label, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = tint, maxLines = 1)
        }
    }
}

@Composable internal fun GuideGroupPicker(state: LibraryState, filter: ((Filters) -> Filters) -> Unit,
                                           preferences: android.content.SharedPreferences, close: () -> Unit) {
    val current = state.filters
    var query by remember { mutableStateOf("") }
    var selected by remember(current.source) { mutableStateOf(current.selectedGroups) }
    var multiple by remember(current.source) { mutableStateOf(false) }
    var selectedOnly by remember(current.source) { mutableStateOf(false) }
    val providers = state.sources.filter { it.type != "plex" }
    val shortcuts = remember(current.source, preferences) {
        if (BuildConfig.IS_FIRE_TV) FireTvGroups.load(preferences, current.source) else null
    }
    val orderedGroups = remember(state.categories, current.selectedGroups, shortcuts) {
        if (shortcuts == null) sortedGroups(state.categories, current.selectedGroups)
        else {
            val (selectedGroups, rest) = shortcuts.ordered(state.categories).partition { it in current.selectedGroups }
            selectedGroups + rest
        }
    }
    val matches = remember(orderedGroups, query, selectedOnly, selected.takeIf { selectedOnly }) {
        val term = query.trim()
        orderedGroups.filter { it.isNotBlank() && (!selectedOnly || it in selected) &&
            it.contains(term, ignoreCase = true) }
    }
    val collections = remember(state.collections, query, multiple) {
        if (multiple) emptyList() else state.collections.filter { it.name.contains(query.trim(), ignoreCase = true) }
    }
    val grid = rememberLazyGridState()
    LaunchedEffect(query, selectedOnly, multiple, current.source) { grid.scrollToItem(0) }
    fun apply(names: Set<String>, collection: String = "") {
        filter { it.withGuideGroups(names, collection).copy(favourites = false, search = if (BuildConfig.IS_FIRE_TV) "" else it.search) }
        close()
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val focus = remember { FocusRequester() }
        val selection = remember { FocusRequester() }
        val firstOption = remember { FocusRequester() }
        val remote = if (shortcuts == null) Modifier else Modifier.onPreviewKeyEvent {
            val event = it.nativeKeyEvent
            if (event.keyCode != android.view.KeyEvent.KEYCODE_MENU) false else {
                if (event.action == android.view.KeyEvent.ACTION_UP && !event.isCanceled) {
                    if (multiple) apply(selected) else focus.requestFocus()
                }
                true
            }
        }
        Surface(remote.widthIn(max = 840.dp).fillMaxWidth().fillMaxHeight(.97f).imePadding().padding(horizontal = 7.dp),
            color = Panel, shape = RoundedCornerShape(22.dp)) {
            BoxWithConstraints {
                val compact = maxHeight < 460.dp
                val keyboard = WindowInsets.ime.getBottom(LocalDensity.current) > 0
                val twoColumns = maxWidth >= (346 * LocalDensity.current.fontScale).dp
                // The full-width search and grid are closer to one another than to the button
                // at the right edge. Give the selection row an explicit stop in both directions.
                val remoteSelection = shortcuts != null && (!compact || !keyboard)
                if (shortcuts != null) LaunchedEffect(multiple) {
                    if (multiple && remoteSelection) selection.requestFocus()
                }
                val searchFocus = if (!remoteSelection) Modifier else Modifier.focusProperties { down = selection }
                val providerPicker = providers.size > 1 && !multiple
                val allGroups = !multiple && query.isBlank()
                val selectionFocus = if (!remoteSelection) Modifier else Modifier.focusRequester(selection).focusProperties {
                    up = focus
                    if (grid.firstVisibleItemIndex == 0 && (allGroups || collections.isNotEmpty() || matches.isNotEmpty()) && !providerPicker) {
                        down = firstOption
                    }
                }
                fun entry(first: Boolean) = if (remoteSelection && first && !providerPicker)
                    Modifier.focusRequester(firstOption) else Modifier
                val gridFocus = if (!remoteSelection) Modifier else Modifier.focusProperties {
                    onExit = {
                        if (requestedFocusDirection == FocusDirection.Up) selection.requestFocus()
                    }
                }.focusGroup()
                Column(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = if (compact) 4.dp else 10.dp)) {
                    if (!compact) Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Channel groups", modifier = Modifier.weight(1f), fontSize = 21.sp,
                            fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (shortcuts != null) {
                            Icon(Icons.Outlined.Menu, "Menu", Modifier.size(16.dp), tint = Mint)
                            Text(if (multiple) "  Apply selection" else "  Jump to search", color = Mint, fontSize = 13.sp)
                        }
                        SmallIcon(Icons.Outlined.Close, "Close groups", action = close)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (BuildConfig.IS_FIRE_TV) LaunchedEffect(Unit) { focus.requestFocus() }
                        LibraryTextField(query, { query = it }, Modifier.weight(1f).focusRequester(focus).then(searchFocus),
                            leadingIcon = { Icon(Icons.Outlined.Search, null, Modifier.size(20.dp)) },
                            placeholder = { Text("Search groups", fontSize = 14.sp) },
                            trailingIcon = {
                                if (query.isNotEmpty()) SmallIcon(Icons.Outlined.Close, "Clear filter") { query = "" }
                            })
                        if (compact) SmallIcon(Icons.Outlined.Close, "Close groups", action = close)
                    }
                    if (!compact || !keyboard) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).then(selectionFocus),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        if (!multiple) {
                            Text("${matches.size} groups", Modifier.weight(1f), color = Muted, fontSize = 13.sp)
                            TextButton(onClick = { multiple = true }, modifier = Modifier.fireTvFocus()) {
                                Icon(Icons.Outlined.Checklist, null, Modifier.size(19.dp))
                                Text(if (selected.size > 1) "Edit selection (${selected.size})" else "Select multiple",
                                    modifier = Modifier.padding(start = 5.dp), fontSize = 13.sp)
                            }
                        } else {
                            Choice("Selected (${selected.size})", selectedOnly) { selectedOnly = !selectedOnly }
                            Spacer(Modifier.weight(1f))
                            TextButton(enabled = matches.isNotEmpty() && !selectedOnly, modifier = Modifier.fireTvFocus(), onClick = {
                                selected = selected + matches
                            }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                                Text(if (query.isBlank()) "Select all" else "Select results", fontSize = 13.sp)
                            }
                        }
                    }
                    LazyVerticalGrid(
                        columns = if (twoColumns) GridCells.Adaptive(154.dp) else GridCells.Fixed(1),
                        state = grid, modifier = Modifier.fillMaxWidth().weight(1f).then(gridFocus),
                        horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
                        contentPadding = PaddingValues(bottom = 6.dp)
                    ) {
                        if (providerPicker) item(span = { GridItemSpan(maxLineSpan) }) {
                            Picker("All providers", providers.firstOrNull { it.id == current.source }?.name.orEmpty(),
                                providers.map { it.name }) { provider ->
                                filter { it.copy(source = providers.firstOrNull { source -> source.name == provider }?.id.orEmpty(),
                                    favourites = false, category = "", collection = "", groups = emptySet()) }
                            }
                        }
                        if (allGroups) item(span = { GridItemSpan(maxLineSpan) }) {
                            GroupOption("All groups", current.collection.isBlank() && selected.isEmpty(),
                                Icons.Outlined.GridView, modifier = entry(true)) { apply(emptySet()) }
                        }
                        if (collections.isNotEmpty()) {
                            item(span = { GridItemSpan(maxLineSpan) }) { GroupHeading("My collections") }
                            items(collections, key = { "collection:" + it.id }) { collection ->
                                GroupOption(collection.name, collection.id == current.collection, Icons.Outlined.FolderOpen,
                                    modifier = entry(!allGroups && collection == collections.first())) {
                                    apply(emptySet(), collection.id)
                                }
                            }
                            item(span = { GridItemSpan(maxLineSpan) }) { GroupHeading("Provider groups") }
                        }
                        items(matches, key = { "category:$it" }) { group ->
                            val badge = when {
                                shortcuts == null || multiple -> null
                                group in shortcuts.pinned -> Icons.Outlined.PushPin
                                group in shortcuts.recent -> Icons.Outlined.History
                                else -> null
                            }
                            GroupOption(group, group in selected, icon = badge, multiple = multiple,
                                modifier = entry(!allGroups && collections.isEmpty() && group == matches.first())) {
                                if (!multiple) apply(setOf(group))
                                else selected = if (group in selected) selected - group else selected + group
                            }
                        }
                        if (matches.isEmpty() && collections.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                            Text(if (selectedOnly && selected.isEmpty()) "Choose groups to add them here." else "No matching groups",
                                color = Muted, modifier = Modifier.padding(14.dp), fontSize = 14.sp)
                        }
                    }
                    if (multiple && (!compact || !keyboard)) Row(Modifier.fillMaxWidth().padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { selected = emptySet(); selectedOnly = false }, enabled = selected.isNotEmpty(),
                            modifier = Modifier.fireTvFocus()) {
                            Text("Clear")
                        }
                        Button(onClick = { apply(selected) }, shape = RoundedCornerShape(13.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).fireTvFocus()) {
                            Text(when (selected.size) {
                                0 -> "Show all groups"
                                1 -> "Show 1 group"
                                else -> "Show ${selected.size} groups"
                            }, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun GroupHeading(label: String) {
    Text(label, color = Muted, modifier = Modifier.padding(vertical = 6.dp), fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
}

@Composable private fun GroupOption(name: String, chosen: Boolean, icon: ImageVector? = null, multiple: Boolean = false,
                                    modifier: Modifier = Modifier, onClick: () -> Unit) {
    val tint = if (chosen) Mint else Foreground
    val action = if (multiple) Modifier.toggleable(chosen, role = Role.Checkbox) { onClick() }
        else Modifier.clickable(role = Role.Button, onClick = onClick)
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
        .background(if (chosen) Selection else Tile)
        .then(if (chosen) Modifier.border(1.dp, Mint.copy(alpha = .46f), RoundedCornerShape(12.dp)) else Modifier)
        .fireTvFocus().then(action).padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        if (icon != null) Icon(icon, null, Modifier.size(18.dp), tint = tint)
        if (multiple) Icon(if (chosen) Icons.Outlined.CheckBox else Icons.Outlined.CheckBoxOutlineBlank,
            null, Modifier.size(18.dp), tint = if (chosen) Mint else Muted)
        Text(name, Modifier.weight(1f), maxLines = 3, overflow = TextOverflow.Ellipsis,
            color = tint, fontSize = 13.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium)
        if (chosen && !multiple) Icon(Icons.Outlined.Check, null, Modifier.size(17.dp), tint = Mint)
    }
}
