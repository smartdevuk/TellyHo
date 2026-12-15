package app.tellyho.player

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable internal fun FireTvLiveSearch(
    state: LibraryState, filter: ((Filters) -> Filters) -> Unit, play: (Channel, Programme?) -> Unit,
    remind: (Channel, Programme) -> Unit, jump: (Channel, Programme) -> Unit, favourite: (Channel) -> Unit,
    more: () -> Unit, scope: (LiveScope) -> Unit,
) {
    val searchFocus = remember { FocusRequester() }
    val list = rememberLazyListState()
    val term = state.filters.search
    val results = state.liveResults
    var selected by remember { mutableStateOf<LiveResult?>(null) }
    val application = LocalContext.current.applicationContext as? TellyHoApplication
    val hints = remember(application) { application?.repository?.preferences?.let { FireTvRemoteSettings.load(it).showHints } != false }
    LaunchedEffect(term, results.scope) { list.scrollToItem(0) }
    Column(Modifier.fillMaxSize().padding(top = 10.dp).onPreviewKeyEvent {
        val event = it.nativeKeyEvent
        if (event.keyCode != KeyEvent.KEYCODE_MENU) false else {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) searchFocus.requestFocus()
            true
        }
    }) {
        Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Live search", fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text("All groups  ·  Now and the next hour", Modifier.weight(1f), fontSize = 13.sp, color = Muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (hints) {
                Icon(Icons.Outlined.Menu, "Menu", tint = Mint, modifier = Modifier.size(16.dp))
                Text("Search    ·    Hold Select for options", fontSize = 12.sp, color = Mint)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LibraryTextField(term, { value -> filter { it.copy(search = value) } },
                leadingIcon = { Icon(Icons.Outlined.Search, null, tint = Mint) },
                placeholder = { Text("Search programmes or channels", fontSize = 14.sp, maxLines = 1) },
                modifier = Modifier.weight(1f).focusRequester(searchFocus))
            if (term.isNotEmpty()) SmallIcon(Icons.Outlined.Close, "Clear live search") {
                searchFocus.requestFocus()
                filter { it.copy(search = "") }
            }
            LiveScope.entries.forEach { option -> Choice(option.label, option == results.scope) { scope(option) } }
        }
        Spacer(Modifier.height(10.dp))
        when {
            results.searching -> LinearProgressIndicator(Modifier.fillMaxWidth())
            results.failed -> QuietEmpty("Couldn’t read the guide", "Check your provider in Settings and try again.",
                Icons.Outlined.Refresh, "Try again", more)
            results.rows.isEmpty() -> QuietEmpty(if (term.isBlank()) "No listings found" else "No matches in the next hour",
                "Try a different channel or programme. Use Search for later dates or catch-up.", Icons.Outlined.Search)
            else -> LazyColumn(state = list, verticalArrangement = Arrangement.spacedBy(5.dp),
                contentPadding = PaddingValues(bottom = 12.dp), modifier = Modifier.weight(1f)) {
                items(results.rows, key = { it.channel.id + ":" + (it.programme?.start ?: "live") }) { row ->
                    LiveSearchRow(row, state.reminders, results.asOf, {
                        if (row.programme == null || row.programme.current()) play(row.channel, null) else selected = row
                    }, { selected = row })
                }
                if (results.total > state.filters.limit && state.filters.limit < FireTvChannelLimit) item {
                    OutlinedButton(onClick = more, modifier = Modifier.fillMaxWidth().fireTvFocus()) {
                        Text("Show more  ·  " + results.rows.size + " of " + results.total)
                    }
                }
            }
        }
    }
    selected?.let { row ->
        ActionPanel({ selected = null }) {
            LiveSearchActions(row, state.reminders, { selected = null; play(row.channel, it) },
                { selected = null; remind(row.channel, it) }, { selected = null; jump(row.channel, it) },
                { selected = null; favourite(row.channel) })
        }
    }
}

@Composable private fun LiveSearchRow(row: LiveResult, reminders: List<ProgrammeReminder>, now: Long,
                                      select: () -> Unit, options: () -> Unit) {
    val channel = row.channel
    val show = row.programme
    val soon = show != null && show.start > now
    val booked = soon && reminders.any { it.matches(channel, requireNotNull(show)) }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Panel).fireTvFocus()
        .combinedClickable(onClick = select, onLongClick = options, onLongClickLabel = "Channel options")
        .padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (channel.logo.isBlank()) Icon(Icons.Outlined.LiveTv, null, tint = Muted, modifier = Modifier.size(38.dp))
        else Artwork(channel.logo, channel.name, Modifier.size(38.dp), isLive = true)
        Column(Modifier.weight(1f)) {
            Text(show?.title ?: channel.name, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (channel.favourite) Icon(Icons.Outlined.Favorite, "Favourite", Modifier.size(13.dp), tint = Mint)
                Text(if (show == null) channel.category else channel.name + "  ·  " + channel.category,
                    fontSize = 13.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (show != null) Text(clock(show.start) + " – " + clock(show.end), color = Muted, fontSize = 13.sp)
        val label = when {
            show == null -> "Channel"
            !soon -> "On now"
            else -> "In " + ((show.start - now + 59_999) / 60_000) + " min"
        }
        Text(label, Modifier.width(76.dp), color = if (soon) Foreground else Mint, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        Icon(when { booked -> Icons.Outlined.NotificationsActive; soon -> Icons.Outlined.Schedule; else -> Icons.Outlined.PlayArrow },
            if (booked) "Reminder set" else null, Modifier.size(20.dp), tint = if (soon && !booked) Muted else Mint)
    }
}

@Composable private fun LiveSearchActions(
    row: LiveResult, reminders: List<ProgrammeReminder>, watch: (Programme?) -> Unit, remind: (Programme) -> Unit,
    jump: (Programme) -> Unit, favourite: () -> Unit,
) {
    val show = row.programme
    val channel = row.channel
    val first = remember { FocusRequester() }
    LaunchedEffect(first) { first.requestFocus() }
    Text(show?.title ?: channel.name, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
    if (show != null) Text(channel.name + "  ·  " + clock(show.start) + " – " + clock(show.end), fontSize = 14.sp,
        color = Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
    Spacer(Modifier.height(12.dp))
    Column(Modifier.fillMaxWidth().focusRequester(first), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val future = show != null && show.start > System.currentTimeMillis()
        val button = Modifier.fillMaxWidth().fireTvFocus()
        if (future && show != null) Button(onClick = { remind(show) }, modifier = button) {
            Text(if (reminders.any { it.matches(channel, show) }) "Remove reminder" else "Remind me")
        }
        FilledTonalButton(onClick = { watch(null) }, modifier = button) { Text("Watch channel now") }
        if (show != null) {
            if (!future && Catchup.available(channel, show)) FilledTonalButton(onClick = { watch(show) }, modifier = button) {
                Text(if (show.current()) "Watch from start" else "Play catch-up")
            }
            FilledTonalButton(onClick = { jump(show) }, modifier = button) { Text("Show in guide") }
        }
        FilledTonalButton(onClick = favourite, modifier = button) {
            Text(if (channel.favourite) "Remove from favourites" else "Add to favourites")
        }
    }
}
