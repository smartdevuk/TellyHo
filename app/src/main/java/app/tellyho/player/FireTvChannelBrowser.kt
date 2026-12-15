package app.tellyho.player

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable internal fun FireTvSurfPreview(channel: Channel, data: FireTvPlayerData, modifier: Modifier) {
    val index = remember(channel.id, data.channels) { data.channels.indexOfFirst { it.id == channel.id } }
    LaunchedEffect(index / 5, data.channels) { data.loadProgrammes(data.channels.neighbours(index, 14)) }
    Row(modifier.widthIn(max = 440.dp).background(Background.copy(alpha = .96f), RoundedCornerShape(16.dp))
        .padding(horizontal = 18.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(15.dp)) {
        ChannelMark(channel)
        Column(Modifier.weight(1f, fill = false)) {
            Text("Release to watch", color = Mint, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            Text(channel.name, color = Foreground, maxLines = 1, fontSize = 21.sp, fontWeight = FontWeight.SemiBold,
                overflow = TextOverflow.Ellipsis)
            val programme = data.programmes.playingNow(channel)
            if (programme != null) Text(programme.title, color = Muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable internal fun FireTvChannelBrowser(
    currentId: String, data: FireTvPlayerData, anchors: MutableMap<String, String>,
    tune: (Channel) -> Unit, guide: (Channel) -> Unit, dismiss: () -> Unit,
) {
    val channels = data.channels
    val group = data.selectedGroup
    var inGroups by remember { mutableStateOf(false) }
    // Updating a pin changes the icon immediately. Reorder only on reopening this panel.
    val groups = if (inGroups) remember(group) { data.groups } else data.groups
    var groupIndex by remember(groups, group) { mutableIntStateOf(groups.indexOf(group).coerceAtLeast(0)) }
    val lastRow = remember(group) { mutableIntStateOf(-1) }
    var position by remember(group, channels) {
        val anchor = anchors[group] ?: currentId
        val selected = channels.indexOfFirst { it.id == anchor }
        val initial = when {
            selected >= 0 -> selected
            lastRow.intValue >= 0 -> lastRow.intValue.coerceAtMost(channels.lastIndex)
            else -> channels.indexOfFirst { it.id == currentId }
        }
        mutableIntStateOf(initial.coerceAtLeast(0))
    }
    val channel = channels.getOrNull(position)
    val selection = if (inGroups) groupIndex else position
    val count = if (inGroups) groups.size else channels.size
    val focus = remember { FocusRequester() }
    val rows = key(group, inGroups) { rememberLazyListState((selection - 2).coerceAtLeast(0)) }
    var selectId by remember { mutableStateOf<String?>(null) }
    var lastMove by remember { mutableLongStateOf(0L) }
    var pageKey by remember { mutableIntStateOf(0) }
    val selectedGroup = groups.getOrNull(groupIndex)

    fun enterGroup(index: Int) {
        val name = groups.getOrNull(index) ?: return
        inGroups = false
        if (name != group) data.loadGroup(name)
    }
    fun back() {
        if (inGroups) inGroups = false else dismiss()
    }
    BackHandler { back() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    if (!data.loading && count > 0) KeepOptionVisible(rows, selection)
    LaunchedEffect(position, channel?.id, group, data.loading, inGroups) {
        if (!inGroups && channel != null && !data.loading) {
            anchors[group] = channel.id
            lastRow.intValue = position
        }
    }
    LaunchedEffect(position / 5, channels, data.loading, inGroups) {
        if (!inGroups && channel != null && !data.loading) data.loadProgrammes(channels.neighbours(position, 24))
    }

    // Keep focus on the pane through lazy-row recycling and asynchronous group changes.
    val keys = Modifier.focusRequester(focus).onPreviewKeyEvent { key ->
        val event = key.nativeKeyEvent
        val code = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN
        if (code != pageKey || event.isCanceled) pageKey = 0
        if (code.isSelectButton) {
            val item = channels.getOrNull(position)
            val target = if (data.loading) null else if (inGroups) groups.getOrNull(groupIndex) else item?.id
            if (down && event.repeatCount == 0) selectId = target
            if (event.isCanceled) selectId = null
            if (target != null && selectId == target && event.held) {
                selectId = null
                if (inGroups && target in data.pinnableGroups) data.togglePin(target)
                else if (!inGroups && item != null) data.favourite(item)
            }
            if (!down) {
                val valid = selectId != null && selectId == target
                selectId = null
                if (valid && inGroups) enterGroup(groupIndex)
                else if (valid && item != null) tune(item)
            }
            return@onPreviewKeyEvent true
        }
        val paging = code == KeyEvent.KEYCODE_MEDIA_REWIND || code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
        val vertical = code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN
        if (!paging && !vertical && code != KeyEvent.KEYCODE_DPAD_LEFT && code != KeyEvent.KEYCODE_DPAD_RIGHT) return@onPreviewKeyEvent false
        selectId = null
        if (event.isCanceled || data.loading) {
            pageKey = 0
            return@onPreviewKeyEvent true
        }
        if (count > 0 && (paging || vertical)) {
            val first = down && event.repeatCount == 0
            val forward = code == KeyEvent.KEYCODE_DPAD_DOWN || code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
            val from = if (inGroups) groupIndex else position
            val next = when {
                paging && first -> {
                    pageKey = code
                    val page = rows.visibleOptionCount()
                    from + if (forward) page else -page
                }
                paging && pageKey == code && event.held -> if (forward) count - 1 else 0
                vertical && down && (first || event.eventTime - lastMove >= data.preferences.scrollSpeed.repeatMillis) -> {
                    lastMove = event.eventTime
                    from + if (forward) 1 else -1
                }
                else -> from
            }.coerceIn(0, count - 1)
            if (!down) pageKey = 0
            if (inGroups) groupIndex = next else position = next
        } else if (down && event.repeatCount == 0) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT -> if (inGroups) groupIndex = 0 else if (groups.isNotEmpty()) inGroups = true
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (inGroups) enterGroup(groupIndex) else channels.getOrNull(position)?.let(guide)
            }
        }
        true
    }.semantics {
        contentDescription = if (inGroups) "Channel groups" else "Channel browser"
        stateDescription = if (inGroups) groups.getOrNull(groupIndex).orEmpty() else channel?.name.orEmpty()
    }.focusable()

    Row(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxHeight().widthIn(min = 290.dp, max = 420.dp).fillMaxWidth(.34f)
            .background(Background.copy(alpha = .93f)).then(keys).padding(horizontal = 12.dp)) {
            Row(Modifier.height(47.dp).fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(if (inGroups) Icons.Outlined.Folder else Icons.Outlined.ChevronLeft, null, tint = Mint, modifier = Modifier.size(22.dp))
                Text(if (inGroups) "Channel groups" else group.ifBlank { "Channels" }, modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                    fontWeight = FontWeight.Bold, fontSize = 18.sp, color = Foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (data.catchupOnly) Icon(Icons.Outlined.History, "Catch-up only", tint = Mint,
                    modifier = Modifier.padding(end = 6.dp).size(16.dp))
                if (count > 0) Text("${selection + 1} / $count", fontSize = 11.sp, color = Muted)
            }
            if (data.preferences.showHints && count > 8) Row(
                Modifier.fillMaxWidth().padding(start = 10.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(Icons.Outlined.FastRewind, "Rewind", Modifier.size(16.dp), tint = Mint)
                Icon(Icons.Outlined.FastForward, "Fast forward", Modifier.size(16.dp), tint = Mint)
                Text("Page   ·   Hold to jump to either end", color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            when {
                data.loading -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(28.dp), color = Mint)
                }
                count == 0 -> Text(if (groups.isEmpty()) "No channels available" else "No channels here. Press Left to choose another group.",
                    color = Muted, modifier = Modifier.weight(1f).padding(16.dp), fontSize = 14.sp)
                else -> BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    val rowCount = ((maxHeight.value + 4) / 59).toInt().coerceAtLeast(1)
                    LazyColumn(Modifier.height((59 * rowCount - 4).dp).fillMaxWidth(), state = rows,
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (inGroups) itemsIndexed(groups, key = { _, name -> name }) { index, name ->
                            BrowserRow(index == groupIndex, { enterGroup(index) }) {
                                when {
                                    name in data.pinnedGroups -> Icon(Icons.Outlined.PushPin, "Pinned", Modifier.size(17.dp), tint = Mint)
                                    name in data.recentGroups -> Icon(Icons.Outlined.History, "Recent", Modifier.size(17.dp), tint = Muted)
                                    name == "Favourites" -> Icon(Icons.Outlined.Favorite, null, Modifier.size(17.dp), tint = Mint)
                                }
                                Text(name, color = if (group == name) Mint else Foreground, fontSize = 15.sp, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                if (group == name) Icon(Icons.Outlined.Check, null, Modifier.size(16.dp), tint = Mint)
                            }
                        } else itemsIndexed(channels, key = { _, item -> item.id }) { index, item ->
                            BrowserRow(index == position, { tune(item) }) {
                                ChannelMark(item, Modifier.size(53.dp, 32.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(item.name, fontWeight = FontWeight.SemiBold, color = if (item.id == currentId) Mint else Foreground,
                                        fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(data.programmes.playingNow(item)?.title ?: "No programme information", fontSize = 12.sp,
                                        color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (item.id == currentId) Icon(Icons.Outlined.Equalizer, "Playing", Modifier.size(18.dp), tint = Mint)
                                if (item.id in data.favouriteIds) Icon(Icons.Outlined.Favorite, "Favourite", Modifier.size(14.dp), tint = Mint)
                            }
                        }
                    }
                }
            }
            if (data.preferences.showHints) {
                val hint = when {
                    inGroups && selectedGroup in data.pinnedGroups -> "Hold Select to unpin group"
                    inGroups && selectedGroup in data.pinnableGroups -> "Hold Select to pin group"
                    inGroups -> "Select to choose group"
                    channel == null -> "Choose a group to begin"
                    channel.id in data.favouriteIds -> "Hold Select to remove favourite"
                    else -> "Hold Select to add favourite"
                }
                Column(Modifier.fillMaxWidth().padding(vertical = 8.dp, horizontal = 9.dp)) {
                    Text(hint, color = Mint, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (inGroups) "← Top of list      Back  Channels" else "← Groups      → Guide",
                        color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        Spacer(Modifier.fillMaxHeight().width(80.dp).background(Brush.horizontalGradient(listOf(Background.copy(alpha = .65f), Color.Transparent))))
    }
}

@Composable private fun BrowserRow(active: Boolean, pick: () -> Unit, content: @Composable RowScope.() -> Unit) {
    val shape = RoundedCornerShape(9.dp)
    Row(Modifier.fillMaxWidth().height(55.dp).clip(shape).then(if (active) Modifier.background(Selection)
        .border(2.dp, Mint, shape) else Modifier).focusProperties { canFocus = false }
        .clickable(onClick = pick).semantics { selected = active }.padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically, content = content)
}
