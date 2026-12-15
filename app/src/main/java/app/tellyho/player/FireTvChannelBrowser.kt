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
    val groups = data.groups
    val group = data.selectedGroup
    var inGroups by remember { mutableStateOf(false) }
    var groupIndex by remember(groups, group) { mutableIntStateOf(groups.indexOf(group).coerceAtLeast(0)) }
    val initial = remember(group, channels) {
        val selected = channels.indexOfFirst { it.id == (anchors[group] ?: currentId) }
        if (selected >= 0) selected else channels.indexOfFirst { it.id == currentId }.coerceAtLeast(0)
    }
    var position by remember(group, channels) { mutableIntStateOf(initial) }
    val channel = channels.getOrNull(position)
    val selection = if (inGroups) groupIndex else position
    val count = if (inGroups) groups.size else channels.size
    val focus = remember { FocusRequester() }
    val rows = key(group, inGroups) { rememberLazyListState((selection - 2).coerceAtLeast(0)) }
    var selectId by remember { mutableStateOf<String?>(null) }
    var lastMove by remember { mutableLongStateOf(0L) }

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
    LaunchedEffect(inGroups, group, selection, count, data.loading) {
        if (count == 0 || data.loading) return@LaunchedEffect
        val visible = rows.layoutInfo.visibleItemsInfo
        val last = visible.lastOrNull { it.offset + it.size <= rows.layoutInfo.viewportEndOffset }?.index
        when {
            visible.isEmpty() || selection < rows.firstVisibleItemIndex -> rows.scrollToItem(selection)
            last == null || selection > last -> rows.scrollToItem((selection - ((last ?: 0) - rows.firstVisibleItemIndex).coerceAtLeast(0)).coerceAtLeast(0))
        }
    }
    LaunchedEffect(channel?.id, group, data.loading, inGroups) {
        if (!inGroups && channel != null && !data.loading) anchors[group] = channel.id
    }
    LaunchedEffect(position / 5, channels, data.loading, inGroups) {
        if (!inGroups && channel != null && !data.loading) data.loadProgrammes(channels.neighbours(position, 24))
    }

    // Keep focus on the pane through lazy-row recycling and asynchronous group changes.
    val keys = Modifier.focusRequester(focus).onPreviewKeyEvent { key ->
        val event = key.nativeKeyEvent
        val code = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN
        if (code.isSelectButton) {
            val target = if (data.loading) null else if (inGroups) groups.getOrNull(groupIndex) else channel?.id
            if (down && event.repeatCount == 0) selectId = target
            if (event.isCanceled) selectId = null
            if (selectId != null && selectId == target && !inGroups && event.held && channel != null) {
                selectId = null
                data.favourite(channel)
            }
            if (!down) {
                val valid = selectId != null && selectId == target
                selectId = null
                if (valid && inGroups) enterGroup(groupIndex)
                else if (valid && channel != null) tune(channel)
            }
            return@onPreviewKeyEvent true
        }
        val delta = when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> -1
            KeyEvent.KEYCODE_DPAD_DOWN -> 1
            KeyEvent.KEYCODE_MEDIA_REWIND -> -6
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> 6
            else -> 0
        }
        if (delta == 0 && code != KeyEvent.KEYCODE_DPAD_LEFT && code != KeyEvent.KEYCODE_DPAD_RIGHT) return@onPreviewKeyEvent false
        if (!down || event.isCanceled || data.loading) return@onPreviewKeyEvent true
        selectId = null
        if (delta != 0 && count > 0) {
            if (event.repeatCount == 0 || event.eventTime - lastMove >= data.preferences.scrollSpeed.repeatMillis) {
                lastMove = event.eventTime
                val target = (selection + delta).coerceIn(0, count - 1)
                if (inGroups) groupIndex = target else position = target
            }
        } else if (event.repeatCount == 0) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT -> if (!inGroups && groups.isNotEmpty()) inGroups = true
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (inGroups) enterGroup(groupIndex) else if (channel != null) guide(channel)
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
            Row(Modifier.height(58.dp).fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(if (inGroups) Icons.Outlined.Folder else Icons.Outlined.ChevronLeft, null, tint = Mint, modifier = Modifier.size(22.dp))
                Text(if (inGroups) "Channel groups" else group.ifBlank { "Channels" }, modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                    fontWeight = FontWeight.Bold, fontSize = 18.sp, color = Foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (count > 0) Text("${selection + 1} / $count", fontSize = 11.sp, color = Muted)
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
                                else if (item.id in data.favouriteIds) Icon(Icons.Outlined.Favorite, "Favourite", Modifier.size(14.dp), tint = Mint)
                            }
                        }
                    }
                }
            }
            if (data.preferences.showHints) Text(if (inGroups) "Select  Choose group     Back  Channels" else "← Groups    → Guide    Hold Select  ♥",
                color = Mint, fontSize = 12.sp, modifier = Modifier.padding(vertical = 13.dp, horizontal = 6.dp))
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
