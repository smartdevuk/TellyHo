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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal fun programmeTime(programme: Programme): String {
    val start = Instant.ofEpochMilli(programme.start).atZone(ZoneId.systemDefault())
    return start.format(DateTimeFormatter.ofPattern("EEE d MMM · HH:mm")) + "–" + clock(programme.end)
}

@Composable internal fun ProgrammeCard(channel: Channel, programme: Programme?, live: Boolean, click: () -> Unit) {
    val now = System.currentTimeMillis()
    val poster = programme?.poster.orEmpty()
    val status = when {
        live -> "●  LIVE"
        programme != null && programme.end <= now -> "REPLAY"
        else -> programme?.let { clock(it.start) }.orEmpty()
    }
    val background = remember(channel.id) {
        val shades = listOf(Color(0xFF16584E), Color(0xFF273F6B), Color(0xFF62375D), Color(0xFF55422F))
        Brush.linearGradient(listOf(shades[Math.floorMod(channel.id.hashCode(), shades.size)], Panel))
    }
    Column(Modifier.width(222.dp).fireTvFocus().clickable(onClick = click)) {
        Box(Modifier.fillMaxWidth().aspectRatio(1.72f).clip(RoundedCornerShape(15.dp)).background(background)
            .border(1.dp, Line, RoundedCornerShape(15.dp))) {
            if (poster.isNotBlank()) Artwork(poster, programme?.title.orEmpty(), Modifier.fillMaxSize())
            else if (channel.logo.isNotBlank()) Artwork(channel.logo, channel.name, Modifier.align(Alignment.Center).size(72.dp), isLive = true)
            else Text(channel.name, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = Color.White, modifier = Modifier.align(Alignment.Center).padding(horizontal = 21.dp))
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color.Transparent, Color(0xDF060B12)))))
            Text(status, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Mint,
                modifier = Modifier.padding(9.dp).background(Color(0xE6081018), RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 4.dp))
            if (live) {
                PlayMark(Modifier.align(Alignment.BottomEnd).padding(10.dp))
                if (programme != null && programme.duration > 0) {
                    val percent = ((now - programme.start).toFloat() / programme.duration).coerceIn(0f, 1f)
                    Text("${((programme.end - now + 59_999) / 60_000).coerceAtLeast(0)} min left", color = Color.White, fontSize = 12.sp,
                        modifier = Modifier.align(Alignment.BottomStart).padding(12.dp))
                    Box(Modifier.align(Alignment.BottomStart).fillMaxWidth(percent).height(3.dp).background(Mint))
                }
            }
        }
        Text(programme?.title ?: channel.name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
        Text(if (live) channel.name else "${programme?.let { programmeTime(it).substringBefore(" ·") }} · ${channel.name}",
            fontSize = 12.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable internal fun ProgrammeActions(state: LibraryState, programme: Programme, channel: Channel, downloadedIds: Set<String>,
        openOffline: () -> Unit, download: (Channel, Programme) -> Unit, play: (Channel, Programme?) -> Unit,
        remind: (Channel, Programme) -> Unit, follow: (String) -> Unit, jump: (Channel, Programme) -> Unit) {
    val now = System.currentTimeMillis()
    val future = programme.start > now
    val available = Catchup.available(channel, programme, now)
    val saved = downloadedIds.isNotEmpty() && remember(channel.sourceId, channel.key, programme.start) { offlineId(channel, programme) } in downloadedIds
    val canSave = canDownloadOffline(channel, programme, state.sources.firstOrNull { it.id == channel.sourceId }, now)
    Column {
        Text(programme.title, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(programmeTime(programme), color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
        TextButton(onClick = { jump(channel, programme) }, modifier = Modifier.fireTvFocus(), contentPadding = PaddingValues(0.dp)) {
            Icon(Icons.Outlined.GridView, null, Modifier.size(16.dp))
            Spacer(Modifier.width(5.dp))
            Text(channel.name, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (programme.description.isNotBlank()) Text(programme.description, color = Muted, fontSize = 13.sp, lineHeight = 18.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        if (!future && programme.end <= now && available) {
            val expiry = programme.start + channel.catchupDays.coerceAtMost(30) * 86_400_000L
            Text("Catch-up until about " + Instant.ofEpochMilli(expiry).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("EEE HH:mm")), fontSize = 12.sp, color = Muted)
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
            item {
                val booked = state.reminders.any { it.matches(channel, programme) }
                val archive = !future && programme.end <= now && available
                Button(onClick = { if (future) remind(channel, programme) else play(channel, if (archive) programme else null) },
                    modifier = Modifier.fireTvFocus(), shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(horizontal = 14.dp)) {
                    Icon(if (future) Icons.Outlined.Notifications else Icons.Outlined.PlayArrow, null, Modifier.size(18.dp))
                    Text(when { future && booked -> "Remove reminder"; future -> "Remind me"; archive -> "Play catch-up"; else -> "Watch live" }, fontSize = 13.sp)
                }
            }
            if (saved || canSave) item { TextButton(onClick = { if (saved) openOffline() else download(channel, programme) }, modifier = Modifier.fireTvFocus()) {
                Icon(if (saved) Icons.Outlined.OfflinePin else Icons.Outlined.Download, null, Modifier.size(17.dp))
                Text(if (saved) "View download" else "Download for offline", fontSize = 13.sp)
            } }
            if (future) item { TextButton(onClick = { play(channel, null) }, modifier = Modifier.fireTvFocus()) { Text("Watch channel now") } }
            if (programme.current(now) && available) item { TextButton(onClick = { play(channel, programme) }, modifier = Modifier.fireTvFocus()) { Text("Watch from start") } }
        }
        TextButton(onClick = { follow(programme.title) }, contentPadding = PaddingValues(horizontal = 0.dp), modifier = Modifier.fireTvFocus()) {
            val followed = state.followed.any { it.equals(programme.title, true) }
            Icon(if (followed) Icons.Outlined.Bookmark else Icons.Outlined.BookmarkBorder, null, Modifier.size(18.dp))
            Text(if (followed) "Following · Unfollow" else "Follow programme", fontSize = 13.sp)
        }
    }
}

@Composable internal fun DiscoverScreen(state: LibraryState, details: (Channel) -> Unit, navigate: (Section) -> Unit,
        play: (Channel, Programme?) -> Unit, remind: (Channel, Programme) -> Unit, follow: (String) -> Unit,
        download: (Channel, Programme) -> Unit, downloadedIds: Set<String>, openOffline: () -> Unit, jump: (Channel, Programme) -> Unit) {
    var selected by remember { mutableStateOf<Pair<Programme, Channel>?>(null) }
    val list = state.section == Section.MyList
    val width = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp
    val columns = when {
        width < 340 -> 2
        width < 600 -> 3
        width < 780 -> 4
        width < 1000 -> 5
        else -> 6
    }
    val savedRows = remember(list, state.myList, columns) { if (list) state.myList.chunked(columns) else emptyList() }
    val sections = if (list) listOf("Following" to state.following) else listOf(
        "Following" to state.following, "Tonight" to state.tonight, "Starting soon" to state.soon,
        "Leaving catch-up" to state.expiring, "Catch up" to state.catchup)
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(15.dp), contentPadding = PaddingValues(bottom = 32.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(if (list) "My list" else "Discover", fontSize = 26.sp, letterSpacing = (-.6).sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                if (!BuildConfig.IS_FIRE_TV) FilledTonalButton(onClick = { navigate(if (list) Section.Discover else Section.MyList) }, shape = RoundedCornerShape(12.dp), modifier = Modifier.fireTvFocus()) {
                    Icon(if (list) Icons.Outlined.Explore else Icons.Outlined.BookmarkBorder, null, Modifier.size(19.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(if (list) "Discover" else "My list")
                }
            }
        }
        if (list && state.followed.isNotEmpty()) item {
            Text("Followed programmes", color = Muted, fontSize = 13.sp)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.followed.toList()) { title -> InputChip(selected = true, onClick = { follow(title) },
                    label = { Text(title, maxLines = 1) }, trailingIcon = { Icon(Icons.Outlined.Close, "Unfollow $title", Modifier.size(16.dp)) }, modifier = Modifier.fireTvFocus()) }
            }
        }
        if (list) {
            items(savedRows) { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { title -> PosterCard(title, state.sources, Modifier.weight(1f), details) }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        if (!list && state.suggestions.isNotEmpty()) item {
            PosterShelf("Based on your viewing", Icons.Outlined.AutoAwesome, state.suggestions, state.sources, details)
        }
        sections.forEach { (heading, rows) ->
            if (rows.isNotEmpty()) item {
                Column {
                    ShelfHeading(heading, when (heading) {
                        "Tonight" -> Icons.Outlined.NightsStay
                        "Following" -> Icons.Outlined.BookmarkBorder
                        "Catch up" -> Icons.Outlined.History
                        "Leaving catch-up" -> Icons.Outlined.HourglassEmpty
                        else -> Icons.Outlined.Schedule
                    })
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(rows) { pair -> ProgrammeCard(pair.second, pair.first, pair.first.current()) { selected = pair } }
                    }
                }
            }
        }
        if (!list && state.films.isNotEmpty()) item { PosterShelf("Films to explore", Icons.Outlined.Movie, state.films, state.sources, details) { navigate(Section.Movies) } }
        if (!list && state.series.isNotEmpty()) item { PosterShelf("Series to explore", Icons.Outlined.Tv, state.series, state.sources, details) { navigate(Section.Series) } }
        if (list && state.myList.isEmpty() && state.followed.isEmpty()) item { QuietEmpty("Save something for later",
            "Use the bookmark on a film or series, or follow a programme in the guide.", Icons.Outlined.BookmarkBorder,
            "Browse films") { navigate(Section.Movies) } }
        if (!list && state.suggestions.isEmpty() && sections.all { it.second.isEmpty() } && state.films.isEmpty() && state.series.isEmpty()) item {
            QuietEmpty("Explore your library", "Suggestions will appear when your provider has loaded.",
                Icons.Outlined.Explore, "View providers") { navigate(Section.Settings) }
        }
    }
    selected?.let { (programme, channel) ->
        ActionPanel({ selected = null }) {
            ProgrammeActions(state, programme, channel, downloadedIds, { selected = null; openOffline() },
                { c,p -> selected = null; download(c,p) }, { c,p -> selected = null; play(c,p) },
                { c,p -> selected = null; remind(c,p) }, { selected = null; follow(it) }, { c,p -> selected = null; jump(c,p) })
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun ActionPanel(dismiss: () -> Unit, content: @Composable () -> Unit) {
    if (BuildConfig.IS_FIRE_TV) {
        Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.widthIn(max = 540.dp).fillMaxWidth().padding(14.dp), shape = RoundedCornerShape(20.dp), color = Panel) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp)) { content() }
            }
        }
    } else ModalBottomSheet(onDismissRequest = dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = Panel) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 18.dp)) { content() }
    }
}
