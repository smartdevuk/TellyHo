package app.tellyho.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal fun offlineSize(bytes: Long): String {
    val size = bytes.coerceAtLeast(0)
    return when {
        size >= 1_073_741_824 -> String.format(Locale.getDefault(), "%.1f GB", size / 1_073_741_824.0)
        size >= 1_048_576 -> String.format(Locale.getDefault(), "%.1f MB", size / 1_048_576.0)
        size >= 1024 -> "${size / 1024} KB"
        else -> "$size B"
    }
}

private fun travelTime(millis: Long): String {
    val minutes = millis / 60_000
    return when {
        minutes >= 60 -> "${minutes / 60}h ${minutes % 60}m"
        minutes > 0 -> "${minutes}m"
        else -> "<1 min"
    }
}

@Composable internal fun OfflineScreen(state: OfflineState, play: (OfflineItem) -> Unit,
                                      pause: (String) -> Unit, resume: (String) -> Unit, remove: (String) -> Unit,
                                      wifiOnly: (Boolean) -> Unit, startDownloads: () -> Unit,
                                      prioritise: (String) -> Unit = {}, checkFiles: (suspend () -> String)? = null,
                                      setPosition: (String, Long) -> Unit = { _, _ -> }, restart: (OfflineItem) -> Unit = play) {
    var removing by remember { mutableStateOf<OfflineItem?>(null) }
    var cleanup by remember { mutableStateOf<List<OfflineItem>>(emptyList()) }
    var checking by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val pending = state.items.filter { it.status != OfflineStatus.Ready }
    val ready = state.items.filter { it.status == OfflineStatus.Ready }
    val watched = ready.filter { it.watched }
    val waiting = pending.filter { it.status == OfflineStatus.Queued }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Column(Modifier.fillMaxWidth().background(Brush.horizontalGradient(
                0f to Selection.copy(alpha = .62f), .54f to Panel.copy(alpha = .68f), 1f to Background.copy(alpha = .12f)
            ), RoundedCornerShape(18.dp))
                .border(1.dp, Mint.copy(alpha = .18f), RoundedCornerShape(18.dp)).padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Outlined.OfflinePin, null, tint = Mint, modifier = Modifier.size(23.dp))
                    Text(if (ready.isEmpty()) "Watch offline" else "${travelTime(ready.sumOf { it.duration })} ready",
                        fontSize = 22.sp, fontWeight = FontWeight.Bold)
                }
                if (ready.isNotEmpty() || pending.isNotEmpty()) {
                    val remaining = ready.filterNot { it.watched }.sumOf { (it.duration - it.position).coerceAtLeast(0) }
                    val summary = buildList {
                        if (remaining > 0) add("${travelTime(remaining)} unwatched")
                        else if (ready.isNotEmpty()) add("All watched")
                        if (waiting.isNotEmpty()) add("${waiting.size} queued")
                        val problems = pending.count { it.status == OfflineStatus.Paused || it.status == OfflineStatus.Failed }
                        if (problems > 0) add(if (problems == 1) "1 needs attention" else "$problems need attention")
                    }
                    if (summary.isNotEmpty()) Text(summary.joinToString("  ·  "), color = Mint, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                }
                Text("${offlineSize(state.usedBytes)} saved · ${offlineSize(state.freeBytes)} free", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 5.dp))
                if (ready.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(top = 5.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    if (checkFiles != null) TextButton(onClick = {
                        checking = true
                        scope.launch {
                            try { report = checkFiles() }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { report = "Some files could not be checked. Try playing them before you travel." }
                            finally { checking = false }
                        }
                    }, enabled = !checking, modifier = Modifier.fireTvFocus()) {
                        if (checking) CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        else Icon(Icons.Outlined.Verified, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (checking) "Checking…" else "Check files", fontSize = 13.sp)
                    }
                    if (watched.isNotEmpty()) TextButton(onClick = { cleanup = watched }, modifier = Modifier.fireTvFocus()) {
                        Text("Clear watched", color = Foreground, fontSize = 13.sp)
                    }
                }
            }
        }
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Download on Wi-Fi only", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Text("Unmetered connections only. Turn off to use mobile data or a metered hotspot.", color = Muted, fontSize = 11.sp)
                }
                Switch(state.wifiOnly, wifiOnly, modifier = Modifier.fireTvFocus())
            }
        }
        if (state.message.isNotBlank()) item { Text(state.message, color = Muted, fontSize = 12.sp) }
        if (state.streaming && pending.any { it.status == OfflineStatus.Queued || it.status == OfflineStatus.Downloading }) item {
            Column(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(9.dp)).padding(13.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Waiting until streaming stops", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                Text("Downloads wait while you stream. You can play saved videos while other downloads continue.", color = Muted, fontSize = 12.sp)
                OutlinedButton(onClick = startDownloads, modifier = Modifier.fireTvFocus()) { Text("Stop TV & download") }
            }
        }
        if (!state.streaming && pending.any { it.status == OfflineStatus.Queued }) item {
            OutlinedButton(onClick = startDownloads, modifier = Modifier.fireTvFocus()) { Text("Start downloads") }
        }
        if (state.items.isEmpty()) item {
            QuietEmpty("Take your favourites with you", "Open a film or choose an episode to download. For catch-up, hold a finished programme in the guide.", Icons.Outlined.Download)
        }
        if (pending.isNotEmpty()) {
            item { Text("Downloads · ${pending.size}", fontSize = 17.sp, fontWeight = FontWeight.SemiBold) }
            items(pending, key = { it.id }) { item ->
                OfflineCard(item, state.streaming, play, pause, resume, prioritise, setPosition, restart,
                    item.status == OfflineStatus.Queued && item.id != waiting.firstOrNull()?.id) { removing = it }
            }
        }
        if (ready.isNotEmpty()) {
            item { Text("Ready to watch · ${ready.size}", fontSize = 17.sp, fontWeight = FontWeight.SemiBold) }
            items(ready, key = { it.id }) { item -> OfflineCard(item, false, play, pause, resume, prioritise, setPosition, restart, false) { removing = it } }
        }
    }
    if (report.isNotEmpty()) AlertDialog(onDismissRequest = { report = "" }, title = { Text("Travel check") },
        text = { Text(report, modifier = Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onClick = { report = "" }, modifier = Modifier.fireTvFocus()) { Text("Done") } })
    if (cleanup.isNotEmpty()) AlertDialog(onDismissRequest = { cleanup = emptyList() }, title = { Text("Remove watched downloads?") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Free ${offlineSize(cleanup.sumOf { it.bytes })} on this device. Some titles may no longer be available to download.")
            cleanup.forEach { Text(it.title, fontWeight = FontWeight.Medium) }
        } },
        confirmButton = { TextButton(onClick = {
            val stillWatched = watched.map { it.id }.toSet()
            cleanup.filter { it.id in stillWatched }.forEach { remove(it.id) }
            cleanup = emptyList()
        }, modifier = Modifier.fireTvFocus()) { Text("Remove watched", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { cleanup = emptyList() }, modifier = Modifier.fireTvFocus()) { Text("Keep all") } })
    removing?.let { item ->
        val completed = item.status == OfflineStatus.Ready
        AlertDialog(onDismissRequest = { removing = null }, title = { Text(if (completed && item.isVod) "Remove saved video?" else if (completed) "Remove saved programme?" else "Cancel this download?") },
            text = { Text("${item.title}\n\n${if (completed && item.isVod) "This removes the saved file from this device." else if (completed) "This removes its offline copy from this device. You can download it again while it is still available on catch-up." else "This removes the download and any part already saved."}") },
            confirmButton = { TextButton(onClick = { removing = null; remove(item.id) }, modifier = Modifier.fireTvFocus()) { Text(if (completed) "Remove copy" else "Cancel download", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { removing = null }, modifier = Modifier.fireTvFocus()) { Text(if (completed && item.isVod) "Keep video" else if (completed) "Keep programme" else "Keep download") } })
    }
}

@Composable private fun OfflineCard(item: OfflineItem, streaming: Boolean, play: (OfflineItem) -> Unit,
                                    pause: (String) -> Unit, resume: (String) -> Unit, prioritise: (String) -> Unit,
                                    setPosition: (String, Long) -> Unit, restart: (OfflineItem) -> Unit,
                                    canPrioritise: Boolean, remove: (OfflineItem) -> Unit) {
    val ready = item.status == OfflineStatus.Ready
    val watchProgress = if (item.duration > 0) (item.position.toDouble() / item.duration).coerceIn(0.0, 1.0) else 0.0
    val watched = item.watched
    var options by remember(item.id) { mutableStateOf(false) }
    val date = when {
        item.plex -> "Plex"
        item.isVod -> "IPTV"
        else -> DateTimeFormatter.ofPattern("EEE d MMM · HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(item.start))
    }
    val status = when (item.status) {
        OfflineStatus.Queued -> if (streaming) "Waiting until streaming stops" else "Queued"
        OfflineStatus.Downloading -> if (item.plex && item.bytes == 0L) "Preparing on Plex…" else "Downloading"
        OfflineStatus.Paused -> "Paused"
        OfflineStatus.Ready -> "Ready offline"
        OfflineStatus.Failed -> "Download interrupted"
    }
    Column(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(16.dp)).border(1.dp, Line, RoundedCornerShape(16.dp)).padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(100.dp).aspectRatio(16f / 9).clip(RoundedCornerShape(8.dp)).background(Tile), contentAlignment = Alignment.Center) {
                Icon(if (ready) Icons.Outlined.OfflinePin else Icons.Outlined.Download, null, tint = Mint, modifier = Modifier.size(25.dp))
                if (item.artworkPath.isNotBlank()) AsyncImage(
                    model = File(item.artworkPath), contentDescription = "Saved artwork for ${item.title}",
                    modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
                )
            }
            Column(Modifier.weight(1f)) {
                Text(item.title, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(item.channelName, color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (item.duration > 0) "$date · ${length(item.duration)}" else date, color = Muted, fontSize = 11.sp)
            }
            if (ready) Box {
                SmallIcon(Icons.Outlined.MoreVert, "Options for ${item.title}") { options = true }
                DropdownMenu(expanded = options, onDismissRequest = { options = false }) {
                    if (item.position > 0 && !watched) DropdownMenuItem(text = { Text("Start again") },
                        onClick = { options = false; restart(item) })
                    DropdownMenuItem(text = { Text(if (watched || item.position > 0) "Mark unwatched" else "Mark watched") },
                        onClick = { options = false; setPosition(item.id, if (item.position > 0) 0L else item.duration) })
                    if (!watched && item.position > 0) DropdownMenuItem(text = { Text("Mark watched") },
                        onClick = { options = false; setPosition(item.id, item.duration) })
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(status, color = if (ready) Mint else Muted, fontSize = 12.sp)
            if (watched) Row(Modifier.background(Mint.copy(alpha = .12f), RoundedCornerShape(5.dp)).padding(horizontal = 7.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.CheckCircle, null, tint = Mint, modifier = Modifier.size(14.dp))
                Text("Watched", color = Mint, fontWeight = FontWeight.Medium, fontSize = 11.sp)
            }
        }
        if (ready && watchProgress > 0 && !watched) {
            Text("${(watchProgress * 100).toInt().coerceAtLeast(1)}% watched", color = Mint, fontSize = 11.sp)
            LinearProgressIndicator(progress = { watchProgress.toFloat() },
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Watch progress for ${item.title}" }, color = Mint, trackColor = Line)
        }
        if (item.status == OfflineStatus.Downloading) {
            if (item.estimatedSeconds > 0) Text(if (item.estimatedSeconds < 60) "Less than a minute left"
                else "About ${travelTime(item.estimatedSeconds * 1000)} left", color = Mint, fontSize = 12.sp)
            if (item.totalBytes > 0) LinearProgressIndicator(progress = { (item.bytes.toFloat() / item.totalBytes).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (item.bytes > 0 || item.totalBytes > 0) Text(
            if (!ready && item.totalBytes > 0) "${offlineSize(item.bytes)} of ${offlineSize(item.totalBytes)}" else offlineSize(item.bytes),
            color = Muted, fontSize = 11.sp)
        if (item.error.isNotBlank()) Text(item.error, color = if (item.status == OfflineStatus.Failed) MaterialTheme.colorScheme.error else Muted, fontSize = 12.sp)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            when (item.status) {
                OfflineStatus.Ready -> Button(onClick = { play(item) }, modifier = Modifier.fireTvFocus()) {
                    Icon(Icons.Outlined.PlayArrow, null, Modifier.size(18.dp))
                    Text(when {
                        watched -> "Watch again"
                        item.position > 0 -> "Resume ${length(item.position)}"
                        else -> "Play offline"
                    }, fontSize = 12.sp)
                }
                OfflineStatus.Queued, OfflineStatus.Downloading -> TextButton(onClick = { pause(item.id) }, modifier = Modifier.fireTvFocus()) { Icon(Icons.Outlined.Pause, null, Modifier.size(18.dp)); Text("Pause") }
                OfflineStatus.Paused, OfflineStatus.Failed -> TextButton(onClick = { resume(item.id) }, modifier = Modifier.fireTvFocus()) { Icon(Icons.Outlined.Download, null, Modifier.size(18.dp)); Text(if (item.status == OfflineStatus.Failed) "Retry" else "Resume") }
            }
            if (canPrioritise) TextButton(onClick = { prioritise(item.id) }, modifier = Modifier.fireTvFocus()) { Text("Move first") }
            TextButton(onClick = { remove(item) }, modifier = Modifier.fireTvFocus()) { Text(if (ready) "Remove" else "Cancel", color = Muted) }
        }
    }
}
