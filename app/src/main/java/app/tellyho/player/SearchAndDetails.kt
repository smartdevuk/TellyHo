package app.tellyho.player

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable fun SearchScreen(state: LibraryState, filter: ((Filters) -> Filters) -> Unit, mode: (Boolean, String) -> Unit,
                             details: (Channel) -> Unit, play: (Channel, Programme?) -> Unit, jump: (Channel, Programme) -> Unit, more: () -> Unit,
                             download: (Channel, Programme) -> Unit = { _, _ -> }, downloadedIds: Set<String> = emptySet(),
                             openOffline: () -> Unit = {}, remind: (Channel, Programme) -> Unit = { _, _ -> }, follow: (String) -> Unit = {},
                             ready: List<OfflineItem> = emptyList(), localPlay: (OfflineItem) -> Unit = {}) {
    val term = state.filters.search.trim()
    val files = remember(term, ready) { ready.filter { it.title.contains(term, true) || it.channelName.contains(term, true) } }
    val tabs = listOf("all" to "All", "media" to "Films & series", "soon" to "Live & soon", "catchup" to "Available catch-up", "upcoming" to "Upcoming", "past" to "Past listings", "downloads" to "Offline")
    val selected = if (state.programmeSearch || state.programmeScope in listOf("media", "downloads")) state.programmeScope else "all"
    val downloads = selected == "downloads"
    val searchFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (!BuildConfig.IS_FIRE_TV && term.isEmpty()) searchFocus.requestFocus() }
    val rows = remember(state.programmeResults, selected) {
        val now = System.currentTimeMillis()
        state.programmeResults.groupBy { (programme, _) ->
            when { programme.current(now) -> "Live now"; programme.start > now -> "Coming up"; selected == "past" -> "Past listings"; else -> "Catch up" }
        }
    }
    Column {
        LibraryTextField(state.filters.search, { text -> filter { it.copy(search = text) } }, singleLine = true,
            leadingIcon = { Icon(Icons.Outlined.Search, null) }, trailingIcon = {
                if (term.isNotEmpty()) SmallIcon(Icons.Outlined.Close, "Clear search") { filter { it.copy(search = "") } }
            }, placeholder = { Text("Search your TV, films and series", fontSize = 14.sp) }, modifier = Modifier.fillMaxWidth().focusRequester(searchFocus))
        LazyRow(Modifier.semantics { contentDescription = "Search filters" }, horizontalArrangement = Arrangement.spacedBy(7.dp),
            contentPadding = PaddingValues(vertical = 7.dp)) {
            items(tabs) { (key, label) -> Choice(label, selected == key) {
                mode(key !in listOf("media", "downloads", "all"), if (key == "all") "soon" else key)
            } }
        }
        val wideSearch = selected == "all"
        val results = remember(state.items) { state.items.filter { it.type == "movie" || it.type == "series" } }
        if (selected == "media") {
            if (results.isEmpty()) QuietEmpty("No matching films or series", "Try another title.", Icons.Outlined.Theaters)
            else TitleGrid(results, state.sources, state.filters, details, more, Modifier.weight(1f))
            return@Column
        }
        val list = androidx.compose.foundation.lazy.rememberLazyListState()
        LaunchedEffect(selected, term) { list.scrollToItem(0) }
        LazyColumn(state = list, verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 24.dp), modifier = Modifier.weight(1f)) {
            if ((wideSearch || downloads) && files.isNotEmpty()) {
                item { ShelfHeading("Offline", Icons.Outlined.OfflinePin) }
                items(files, key = { "local:" + it.id }) { file ->
                    Row(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(14.dp)).fireTvFocus().clickable { localPlay(file) }.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.OfflinePin, null, tint = Mint)
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                            Text(file.title, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(file.channelName, fontSize = 12.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        PlayMark()
                    }
                }
            }
            if (wideSearch && state.searchChannels.isNotEmpty()) item {
                Column {
                    ShelfHeading("Channels", Icons.Outlined.LiveTv)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(state.searchChannels, key = { it.id }) { channel ->
                            Column(Modifier.width(106.dp).clip(RoundedCornerShape(13.dp)).background(Panel).fireTvFocus()
                                .clickable { play(channel, null) }.padding(9.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                if (channel.logo.isEmpty()) Icon(Icons.Outlined.LiveTv, null, tint = Mint, modifier = Modifier.size(44.dp))
                                else Artwork(channel.logo, channel.name, Modifier.size(44.dp), true)
                                Text(channel.name, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
            if (wideSearch && results.isNotEmpty()) item {
                PosterShelf("Matching titles", Icons.Outlined.Theaters, results.take(12), state.sources, details) { mode(false, "media") }
            }
            if (!downloads) listOf("Live now", "Catch up", "Coming up", "Past listings").forEach { group ->
                val programmes = rows[group].orEmpty()
                if (programmes.isNotEmpty()) {
                    item { ShelfHeading(group, if (group == "Catch up") Icons.Outlined.History else Icons.Outlined.Schedule) }
                    items(programmes, key = { (p, _) -> "${p.sourceId}:${p.epg}:${p.start}" }) { (programme, channel) ->
                        Box(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(15.dp)).padding(14.dp)) {
                            ProgrammeActions(state, programme, channel, downloadedIds, openOffline, download, play, remind, follow, jump)
                        }
                    }
                }
            }
            if (if (downloads) files.isEmpty() else rows.isEmpty() && (!wideSearch || (files.isEmpty() && state.searchChannels.isEmpty() && results.isEmpty()))) {
                item { QuietEmpty(if (term.isBlank()) "Find something to watch" else "No results found",
                    if (downloads) "Search your downloaded films, episodes and catch-up." else "Try a programme title, channel or film.", Icons.Outlined.Search) }
            }
        }
    }
}

internal fun sourceLabel(item: Channel, sources: List<Source>): String {
    val source = sources.firstOrNull { it.id == item.sourceId }
    val provider = if (source?.type == "plex") "Plex" else "IPTV"
    return listOf(provider, source?.name.orEmpty().takeUnless { it.equals(provider, true) }.orEmpty(), item.quality, item.edition)
        .filter(String::isNotBlank).joinToString(" · ")
}

@Composable fun DetailsDialog(state: LibraryState, dismiss: () -> Unit, toggleSaved: (Channel) -> Unit = {},
                              separate: (Channel, Boolean) -> Unit = { _, _ -> },
                              offlineStatus: Map<String, OfflineStatus> = emptyMap(), download: (Channel) -> Unit = {},
                              openOffline: () -> Unit = {}, downloadError: String = "", play: (Channel, Boolean) -> Unit) {
    val item = state.detail ?: return
    val sources = state.sources
    val series = item.type == "series"
    val grouped = remember(state.episodes) { state.episodes.groupBy { it.season } }
    val seasons = remember(grouped) { grouped.keys.sorted() }
    var selectedSeason by remember(item.id) { mutableStateOf<Int?>(null) }
    val season = selectedSeason ?: seasons.firstOrNull { it > 0 } ?: seasons.firstOrNull()
    var picker by remember(item.id) { mutableStateOf<Channel?>(null) }
    var saving by remember(item.id) { mutableStateOf<Channel?>(null) }
    fun available(title: Channel) = title.versions.filter { version ->
        canDownloadOffline(version, sources.firstOrNull { it.id == version.sourceId })
    }
    fun chooseDownload(title: Channel) {
        val versions = available(title)
        val one = versions.singleOrNull()
        when {
            one == null -> saving = title
            one.id in offlineStatus -> { dismiss(); openOffline() }
            else -> download(one)
        }
    }
    val saved = item.versions.any { it.id in state.savedIds }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize(), contentAlignment = if (BuildConfig.IS_FIRE_TV) Alignment.Center else Alignment.BottomCenter) {
            Surface(Modifier.widthIn(max = 680.dp).fillMaxWidth().fillMaxHeight(.96f).windowInsetsPadding(WindowInsets.safeDrawing),
                shape = RoundedCornerShape(21.dp), color = Panel) {
                Column {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(if (series) "Series" else "Film", color = Mint, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f).padding(start = 9.dp))
                        SmallIcon(if (saved) Icons.Outlined.Bookmark else Icons.Outlined.BookmarkBorder, if (saved) "Remove from my list" else "Add to my list",
                            tint = if (saved) Mint else Foreground) { toggleSaved(item) }
                        SmallIcon(Icons.Outlined.Close, "Close title details") { dismiss() }
                    }
                    if (downloadError.isNotBlank()) Text(downloadError, color = MaterialTheme.colorScheme.error,
                        fontSize = 13.sp, modifier = Modifier.padding(horizontal = 18.dp, vertical = 6.dp))
                    LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 32.dp)) {
                        item {
                            Box(Modifier.fillMaxWidth()) {
                                val art = item.artwork(sources)
                                if (art.isNotBlank()) Artwork(art, item.name, Modifier.matchParentSize())
                                Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(Panel.copy(alpha = .65f), Panel))))
                                Row(Modifier.fillMaxWidth().padding(18.dp), horizontalArrangement = Arrangement.spacedBy(15.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Artwork(art, item.name, Modifier.width(108.dp).aspectRatio(2f / 3).clip(RoundedCornerShape(12.dp)))
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                                            SourceMarks(item, sources)
                                            item.imdbLabel()?.let { Text(it, color = PlexGold, fontWeight = FontWeight.Bold, fontSize = 13.sp) }
                                        }
                                        Text(item.name, fontSize = 23.sp, lineHeight = 26.sp, letterSpacing = (-.5).sp, fontWeight = FontWeight.Bold, maxLines = 5, overflow = TextOverflow.Ellipsis)
                                        val facts = listOf(item.year, if (item.duration > 0) "${item.duration / 60_000} min" else "", item.edition).filter(String::isNotBlank)
                                        if (facts.isNotEmpty()) Text(facts.joinToString(" · "), fontSize = 13.sp, color = Foreground)
                                        if (item.genres.isNotBlank()) Text(item.genres.replace("|", " · "), color = Muted, fontSize = 12.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                        if (!series) item {
                            Column(Modifier.padding(horizontal = 18.dp)) {
                                Button(onClick = { dismiss(); play(item, true) }, shape = RoundedCornerShape(15.dp),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 51.dp).fireTvFocus()) {
                                    Icon(Icons.Outlined.PlayArrow, null, Modifier.size(24.dp))
                                    Text(if (item.position > 0 && (item.progressDuration == 0L || item.position < item.progressDuration * .95))
                                        "Resume · ${length(item.position)}" else "Play", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                                }
                                if (item.versions.size > 1) TextButton(onClick = { picker = item }, modifier = Modifier.fillMaxWidth().fireTvFocus()) {
                                    Text("Change source · " + sourceLabel(item, sources), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Icon(Icons.Outlined.ExpandMore, null)
                                } else Text(sourceLabel(item, sources), fontSize = 13.sp, color = Muted, modifier = Modifier.padding(vertical = 10.dp))
                                if (available(item).isNotEmpty()) {
                                    val status = item.versions.firstNotNullOfOrNull { offlineStatus[it.id] }
                                    OutlinedButton(onClick = { chooseDownload(item) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).fireTvFocus(),
                                        shape = RoundedCornerShape(14.dp)) {
                                        Icon(downloadIcon(status), null, Modifier.size(19.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text(downloadLabel(status))
                                    }
                                }
                                if (item.position > 0) TextButton(onClick = { dismiss(); play(item, false) }, modifier = Modifier.fireTvFocus()) { Text("Watch from start") }
                            }
                        }
                        if (item.description.isNotBlank()) item {
                            var expanded by remember { mutableStateOf(false) }
                            Text(item.description, color = Muted, fontSize = 14.sp, lineHeight = 21.sp, maxLines = if (!expanded && series) 3 else Int.MAX_VALUE,
                                overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth().clickable(enabled = series) { expanded = !expanded }.padding(18.dp))
                        }
                        if (state.detailsLoading) item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 18.dp)) }
                        if (series) {
                            item {
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(7.dp), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)) {
                                    items(seasons) { number -> Choice(if (number == 0) "Specials" else "Season $number", number == season) { selectedSeason = number } }
                                }
                            }
                            items(grouped[season].orEmpty(), key = { it.id }) { episode ->
                                Row(Modifier.fillMaxWidth().fireTvFocus().clickable { dismiss(); play(episode, true) }.padding(start = 18.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Text(episode.episode.toString(), color = Mint, fontWeight = FontWeight.Bold, modifier = Modifier.widthIn(min = 28.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(episode.name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        val progress = if (episode.position == 0L) "" else if (episode.progressDuration > 0 && episode.position >= episode.progressDuration * .95) "Watched" else "Resume ${length(episode.position)}"
                                        Text(listOf(sourceLabel(episode, sources), progress).filter(String::isNotBlank).joinToString(" · "), color = Muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                    if (episode.versions.size > 1) TextButton(onClick = { picker = episode }, modifier = Modifier.fireTvFocus()) {
                                        SourceMarks(episode, sources)
                                        Icon(Icons.Outlined.ExpandMore, "Change episode source", modifier = Modifier.size(17.dp))
                                    }
                                    if (available(episode).isNotEmpty()) {
                                        val status = episode.versions.firstNotNullOfOrNull { offlineStatus[it.id] }
                                        SmallIcon(downloadIcon(status), "${downloadLabel(status)} · ${episode.name}", tint = Mint) { chooseDownload(episode) }
                                    } else Icon(Icons.Outlined.PlayArrow, "Play ${episode.name}", tint = Mint, modifier = Modifier.size(22.dp))
                                }
                                HorizontalDivider(Modifier.padding(horizontal = 18.dp), color = Line)
                            }
                            if (!state.detailsLoading && state.episodes.isEmpty()) item {
                                Text("No episodes available. Check the provider and reopen this series.", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(18.dp))
                            }
                        }
                        if (item.versions.size > 1 || item.separated) item {
                            TextButton(onClick = { separate(item, !item.separated); dismiss() }, modifier = Modifier.padding(horizontal = 10.dp).fireTvFocus()) {
                                Text(if (item.separated) "Allow matching again" else "Separate incorrectly matched titles", fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
    }
    saving?.let { selected ->
        ActionPanel({ saving = null }) {
            Text("Download from", fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text(selected.name, fontSize = 14.sp, color = Muted, modifier = Modifier.padding(vertical = 8.dp))
            available(selected).forEach { version ->
                val status = offlineStatus[version.id]
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(14.dp))
                    .background(Tile).fireTvFocus().clickable {
                        saving = null
                        if (status == null) download(version) else { dismiss(); openOffline() }
                    }.padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
                    SourceMarks(version, sources)
                    Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                        Text(sourceLabel(version, sources), fontWeight = FontWeight.Medium)
                        Text(if (status == null && version.isPlex(sources)) "Requires Plex download access" else downloadLabel(status),
                            color = Muted, fontSize = 12.sp)
                    }
                    Icon(downloadIcon(status), null, tint = Mint)
                }
            }
        }
    }
    picker?.let { selected ->
        ActionPanel({ picker = null }) {
            Text("Play from", fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text(selected.name, fontSize = 14.sp, color = Muted, modifier = Modifier.padding(vertical = 8.dp))
            selected.versions.forEach { version ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(14.dp))
                    .background(if (selected.id == version.id) Selection else Tile).fireTvFocus().clickable {
                        picker = null
                        dismiss()
                        play(version.copy(copies = selected.versions), true)
                    }.padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
                    SourceMarks(version, sources)
                    Text(sourceLabel(version, sources), modifier = Modifier.weight(1f).padding(horizontal = 10.dp), fontWeight = FontWeight.Medium)
                    Icon(Icons.Outlined.PlayArrow, null, tint = Mint)
                }
            }
        }
    }
}

private fun downloadLabel(status: OfflineStatus?) = when (status) {
    OfflineStatus.Ready -> "Ready offline"
    OfflineStatus.Downloading -> "Downloading"
    OfflineStatus.Queued -> "Queued · View offline"
    OfflineStatus.Paused -> "Paused · View offline"
    OfflineStatus.Failed -> "Download failed · View offline"
    null -> "Download for offline"
}

private fun downloadIcon(status: OfflineStatus?) = when (status) {
    OfflineStatus.Ready -> Icons.Outlined.OfflinePin
    OfflineStatus.Downloading, OfflineStatus.Queued -> Icons.Outlined.Downloading
    OfflineStatus.Paused -> Icons.Outlined.PauseCircleOutline
    OfflineStatus.Failed -> Icons.Outlined.ErrorOutline
    null -> Icons.Outlined.Download
}
