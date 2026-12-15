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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import coil3.compose.AsyncImage
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

internal val PlexGold = Color(0xFFFFBC40)
internal fun Channel.isPlex(sources: List<Source>) = sources.any { it.id == sourceId && it.type == "plex" }

@Composable internal fun SourceMarks(item: Channel, sources: List<Source>, modifier: Modifier = Modifier) {
    val plex = item.versions.any { it.isPlex(sources) }
    val iptv = item.versions.any { !it.isPlex(sources) }
    Row(modifier.background(Color(0xE6080C11), RoundedCornerShape(8.dp)).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (plex) Icon(Icons.Outlined.ChevronRight, "Plex", Modifier.size(18.dp), tint = PlexGold)
        if (iptv) Icon(Icons.Outlined.LiveTv, "IPTV", Modifier.size(17.dp).padding(1.dp), tint = Mint)
    }
}

internal fun Channel.artwork(sources: List<Source>): String =
    versions.firstOrNull { it.isPlex(sources) && it.logo.isNotBlank() }?.logo ?: logo.ifBlank { versions.firstOrNull { it.logo.isNotBlank() }?.logo.orEmpty() }

private val skies = listOf(
    Color(0xFF18585D) to Color(0xFF72E9C6), Color(0xFF64365C) to Color(0xFFFFA486),
    Color(0xFF303377) to Color(0xFFCCA7FF), Color(0xFF15516F) to Color(0xFF81CDFF),
    Color(0xFF683546) to Color(0xFFFFBE6D), Color(0xFF33515A) to Color(0xFFE4DB9B)
)

// Draw locally when a provider omits a poster, including when browsing without a connection.
@Composable internal fun PosterFallback(title: String) {
    val seed = remember(title) { title.hashCode().ushr(1) }
    val (sky, sun) = skies[seed % skies.size]
    Canvas(Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        drawRect(Brush.verticalGradient(listOf(Background, sky, sun, sky), endY = h * .9f))
        val x = w * (.25f + seed % 13 / 24f)
        val y = h * (.32f + seed % 8 / 60f)
        val radius = minOf(w, h) * (.14f + seed % 6 * .016f)
        drawCircle(Brush.radialGradient(listOf(sun.copy(alpha = .6f), Color.Transparent), Offset(x, y), radius * 2),
            radius * 2, Offset(x, y))
        drawCircle(Color.White.copy(alpha = .82f), radius, Offset(x, y))
        repeat(4) { layer ->
            val base = h * (.57f + layer * .095f)
            val contour = Path().apply {
                moveTo(0f, h)
                for (i in 0..20) {
                    val angle = ((seed % 70) + layer * 2.2 + i * .34)
                    lineTo(i * w / 20, base + h * (.08 * kotlin.math.sin(angle) + .02 * kotlin.math.cos(angle * 3.7)).toFloat())
                }
                lineTo(w, h)
                close()
            }
            drawPath(contour, color = Background.copy(alpha = .38f + .16f * layer))
        }
    }
}

@Composable internal fun PosterCard(item: Channel, sources: List<Source>, modifier: Modifier = Modifier, onClick: (Channel) -> Unit) {
    var displayed by remember(item) { mutableStateOf(item) }
    val score = displayed.imdbLabel()
    val app = LocalContext.current.applicationContext as? TellyHoApplication
    val visibility = if (app != null && score == null && item.type in listOf("movie", "series")) {
        var visible by remember(item.id) { mutableStateOf(false) }
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        if (visible) LaunchedEffect(item, sources, lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                delay(450)
                try { displayed = app.repository.ratings.poster(item) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* A missing rating must never block browsing. */ }
            }
        }
        Modifier.onGloballyPositioned { visible = !it.boundsInWindow().isEmpty }
    } else Modifier
    Column(modifier.width(125.dp).then(visibility).fireTvFocus().clickable { onClick(displayed) }) {
        Box(Modifier.fillMaxWidth().aspectRatio(2f / 3).clip(RoundedCornerShape(13.dp)).border(1.dp, Line, RoundedCornerShape(13.dp))) {
            Artwork(item.artwork(sources), item.name, Modifier.fillMaxSize())
            SourceMarks(item, sources, Modifier.align(Alignment.TopEnd).padding(6.dp))
            if (item.position > 0 && item.progressDuration > 0) ProgressLine(item.position, item.progressDuration, Modifier.align(Alignment.BottomCenter))
        }
        Text(item.name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis,
            lineHeight = 18.sp, modifier = Modifier.padding(top = 8.dp))
        if (score != null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(score, fontSize = 11.sp, color = PlexGold, fontWeight = FontWeight.SemiBold, maxLines = 1)
                if (item.year.isNotBlank()) Text(item.year, fontSize = 11.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        } else {
            val label = listOf(item.year, item.genres.substringBefore('|').substringBefore(',')).filter(String::isNotBlank).joinToString(" · ")
            Text(label, fontSize = 12.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable private fun ProgressLine(value: Long, duration: Long, modifier: Modifier) {
    LinearProgressIndicator(progress = { (value.toFloat() / duration.coerceAtLeast(1)).coerceIn(0f, 1f) },
        modifier = modifier.fillMaxWidth().height(3.dp), color = Mint, trackColor = Color(0x884C5964), drawStopIndicator = {})
}

@Composable internal fun ShelfHeading(title: String, icon: ImageVector, action: (() -> Unit)? = null, actionLabel: String = "View all") {
    Row(Modifier.fillMaxWidth().heightIn(min = 46.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = Mint, modifier = Modifier.size(21.dp))
        Text(title, fontWeight = FontWeight.Bold, fontSize = 19.sp, letterSpacing = (-.45).sp, modifier = Modifier.weight(1f).padding(start = 9.dp))
        if (action != null) TextButton(onClick = action, contentPadding = PaddingValues(horizontal = 8.dp),
            colors = ButtonDefaults.textButtonColors(containerColor = Background.copy(alpha = .76f)), modifier = Modifier.fireTvFocus()) {
            Text(actionLabel, fontSize = 13.sp)
            Icon(Icons.Outlined.ChevronRight, null, Modifier.size(17.dp))
        }
    }
}

@Composable internal fun PosterShelf(title: String, icon: ImageVector, rows: List<Channel>, sources: List<Source>, details: (Channel) -> Unit, viewAll: (() -> Unit)? = null) {
    Column {
        ShelfHeading(title, icon, viewAll)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(rows, key = { it.id }) { item -> PosterCard(item, sources, onClick = details) }
        }
    }
}

@Composable internal fun PlayMark(modifier: Modifier = Modifier) {
    Box(modifier.size(35.dp).background(Mint, RoundedCornerShape(50)), contentAlignment = Alignment.Center) {
        Icon(Icons.Outlined.PlayArrow, null, Modifier.size(23.dp), tint = Background)
    }
}

@Composable private fun ResumeCard(entry: ResumeEntry, sources: List<Source>, play: () -> Unit) {
    val remain = (entry.duration - entry.position).coerceAtLeast(0)
    Column(Modifier.width(207.dp).fireTvFocus().clickable(onClick = play)) {
        Box(Modifier.fillMaxWidth().aspectRatio(1.78f).clip(RoundedCornerShape(13.dp)).background(Tile)) {
            if (entry.offline != null) {
                if (entry.image.isNotBlank()) AsyncImage(File(entry.image), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                else Icon(Icons.Outlined.OfflinePin, null, Modifier.size(38.dp).align(Alignment.Center), tint = Mint)
            } else Artwork(entry.image, entry.title, Modifier.fillMaxSize())
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xEE060B12)))))
            Row(Modifier.align(Alignment.TopStart).fillMaxWidth().padding(7.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    if (entry.nextEpisode) Text("Next episode", color = Background, fontWeight = FontWeight.Bold, fontSize = 12.sp,
                        lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier
                            .background(Mint, RoundedCornerShape(7.dp)).padding(horizontal = 8.dp, vertical = 4.dp))
                }
                entry.item?.let { SourceMarks(it, sources) }
            }
            Text(entry.caption, fontSize = 12.sp, color = Color.White, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.BottomStart).padding(start = 12.dp, end = 50.dp, bottom = 12.dp))
            PlayMark(Modifier.align(Alignment.BottomEnd).padding(10.dp))
            if (!entry.nextEpisode) ProgressLine(entry.position, entry.duration, Modifier.align(Alignment.BottomCenter))
        }
        Text(entry.title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 7.dp))
        val detail = when {
            entry.nextEpisode -> entry.item!!.episodeTitle()
            remain > 0L -> "${(remain + 59_999) / 60_000} min left"
            else -> "Resume at ${length(entry.position)}"
        }
        Text(detail, color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable private fun FirstRun(add: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 22.dp).clip(RoundedCornerShape(24.dp))
        .background(Brush.linearGradient(listOf(Color(0xFF123834), Panel, Color(0xFF141927))))
        .border(1.dp, Line, RoundedCornerShape(24.dp)).padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(painterResource(R.drawable.ic_telly_ho_foreground), null, tint = Color.Unspecified, modifier = Modifier.size(136.dp))
        Text("Bring your TV with you", fontSize = 23.sp, fontWeight = FontWeight.Bold, letterSpacing = (-.5).sp)
        Text("Connect IPTV for live TV and catch-up, or add your films and series from Plex.", color = Muted,
            fontSize = 14.sp, lineHeight = 21.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            modifier = Modifier.padding(vertical = 16.dp))
        Button(onClick = add, shape = RoundedCornerShape(15.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).fireTvFocus()) {
            Icon(Icons.Outlined.Add, null)
            Spacer(Modifier.width(6.dp))
            Text("Add a provider", fontWeight = FontWeight.Bold)
        }
    }
}

@Composable internal fun LibraryBackdrop(section: Section) {
    val art = when (section) {
        Section.Home -> R.drawable.home_signal
        Section.Guide -> R.drawable.guide_signal
        Section.Movies -> R.drawable.films_signal
        Section.Series -> R.drawable.series_signal
        Section.Offline -> R.drawable.offline_signal
        else -> return
    }
    val home = section == Section.Home
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopEnd) {
        // Keep the subject beside the heading on wider screens, clear of the status bar and filters.
        val artWidth = if (home) maxWidth else maxWidth.coerceAtMost(540.dp)
        val artHeight = if (home) (maxWidth * .95f).coerceAtMost(490.dp) else artWidth * .8f
        val fade = if (section == Section.Guide) Brush.verticalGradient(
            0f to Background.copy(alpha = .90f), .18f to Background.copy(alpha = .26f),
            .35f to Background.copy(alpha = .46f), .56f to Background
        ) else if (home) Brush.verticalGradient(
            0f to Background.copy(alpha = .82f), .23f to Color.Transparent,
            .60f to Background.copy(alpha = .13f), 1f to Background
        ) else Brush.verticalGradient(
            0f to Background.copy(alpha = .92f), .13f to Background.copy(alpha = .52f),
            .27f to Color.Transparent, .58f to Background.copy(alpha = .39f), 1f to Background
        )
        Box(Modifier.width(artWidth).height(artHeight)) {
            Image(painterResource(art), null, Modifier.matchParentSize(),
                contentScale = ContentScale.Crop, alignment = Alignment.TopEnd, alpha = if (home) .74f else .66f)
            Box(Modifier.matchParentSize().background(Brush.horizontalGradient(
                0f to Background, .29f to Background.copy(alpha = .78f), .68f to Background.copy(alpha = .08f), 1f to Background.copy(alpha = .16f)
            )).background(fade))
        }
    }
}

@Composable private fun RecentChannel(channel: Channel, programme: Programme?, now: Long, play: () -> Unit) {
    val live = programme?.takeIf { it.current(now) && it.title.isNotBlank() }
    Row(Modifier.fillMaxWidth().fireTvFocus().clickable(onClickLabel = "Watch ${channel.name}", onClick = play)
        .heightIn(min = 56.dp).padding(horizontal = 11.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
        Artwork(channel.logo, channel.name, Modifier.size(42.dp, 36.dp).clip(RoundedCornerShape(8.dp))
            .background(Tile.copy(alpha = .84f)).padding(3.dp), true, ::channelInitials)
        Column(Modifier.weight(1f)) {
            Text(live?.title ?: channel.name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                lineHeight = 19.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (live != null) channel.name else "No listing available", color = Color(0xFFBECCDA),
                    fontSize = 12.sp, lineHeight = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false))
                if (live != null) {
                    val left = (live.end - now + 59_999) / 60_000
                    Text("  ·  $left min left", color = Color(0xFFBECCDA), fontSize = 12.sp,
                        lineHeight = 17.sp, maxLines = 1)
                }
            }
        }
        Box(Modifier.size(30.dp).background(Background.copy(alpha = .76f), RoundedCornerShape(50)),
            contentAlignment = Alignment.Center) {
            if (live != null) CircularProgressIndicator(
                progress = { ((now - live.start).toFloat() / live.duration).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxSize(), color = Mint, strokeWidth = 2.dp, trackColor = Color(0xFF364652))
            Icon(Icons.Outlined.PlayArrow, null, Modifier.size(19.dp), tint = Mint)
        }
    }
}

@Composable private fun HomeChannels(state: LibraryState, play: (Channel, Programme?) -> Unit, navigate: (Section) -> Unit) {
    Column {
        ShelfHeading(if (state.recent.isEmpty()) "Favourite channels" else "Recent channels", Icons.Outlined.LiveTv,
            action = { navigate(if (BuildConfig.IS_FIRE_TV) Section.Guide else Section.Live) },
            actionLabel = if (BuildConfig.IS_FIRE_TV) "TV guide" else "Live TV")
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
            .background(Brush.horizontalGradient(listOf(Panel.copy(alpha = .88f), Panel.copy(alpha = .63f), Background.copy(alpha = .24f))))
            .border(1.dp, Color.White.copy(alpha = .12f), RoundedCornerShape(18.dp))) {
            state.homeChannels.forEachIndexed { index, channel ->
                key(channel.id) {
                    if (index > 0) HorizontalDivider(Modifier.padding(start = 64.dp, end = 12.dp), color = Color.White.copy(alpha = .09f))
                    val programme = state.homeProgrammes["${channel.sourceId}:${channel.epg}"]?.firstOrNull()
                    RecentChannel(channel, programme, state.homeTime) { play(channel, null) }
                }
            }
        }
    }
}

@Composable fun HomeScreen(state: LibraryState, play: (Channel, Programme?) -> Unit, details: (Channel) -> Unit, addSource: () -> Unit,
                           navigate: (Section) -> Unit, downloads: List<OfflineItem> = emptyList(), localPlay: (OfflineItem) -> Unit = {}) {
    val resumes = remember(state.unfinished, state.catchupProgress, state.supersededEpisodeDownloads, downloads) { resumeEntries(state, downloads) }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(11.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
        if (state.sources.isEmpty()) item { FirstRun(addSource) }
        if (state.homeChannels.isNotEmpty()) item {
            HomeChannels(state, play, navigate)
        } else if (state.sources.any { it.type != "plex" }) item {
            TextButton(onClick = { navigate(Section.Guide) }, modifier = Modifier.fillMaxWidth().fireTvFocus()) {
                Icon(Icons.Outlined.LiveTv, null)
                Text("Open TV guide", modifier = Modifier.padding(start = 10.dp))
            }
        }
        if (resumes.isNotEmpty()) item {
            Column {
                ShelfHeading("Continue watching", Icons.Outlined.PlayCircleOutline)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(resumes, key = { it.id }) { entry -> ResumeCard(entry, state.sources) {
                        when {
                            entry.offline != null -> localPlay(entry.offline)
                            entry.archive != null -> play(entry.archive.channel, entry.archive.programme)
                            entry.item != null -> play(entry.item, null)
                        }
                    } }
                }
            }
        }
        if (state.series.isNotEmpty()) item {
            PosterShelf("New shows", Icons.Outlined.Tv, state.series, state.sources, details) { navigate(Section.Series) }
        }
        if (state.films.isNotEmpty()) item {
            PosterShelf("New films", Icons.Outlined.Movie, state.films, state.sources, details) { navigate(Section.Movies) }
        }
        if (state.sources.isNotEmpty() && state.films.isEmpty() && state.series.isEmpty() && state.homeChannels.isEmpty() && resumes.isEmpty()) item {
            val failed = state.sources.any { it.status == "error" }
            QuietEmpty(if (failed) "Check your connection" else "Your library is getting started",
                if (failed) "Open Providers for details and retry the import." else "Your films and channels will appear here as they arrive.",
                actionLabel = "View providers", action = { navigate(Section.Settings) })
        }
    }
}
