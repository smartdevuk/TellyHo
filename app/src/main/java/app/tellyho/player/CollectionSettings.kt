package app.tellyho.player

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay

@Composable internal fun CollectionSettings(collections: List<ChannelCollection>, viewModel: LibraryViewModel) {
    var editing by remember { mutableStateOf<ChannelCollection?>(null) }
    var remove by remember { mutableStateOf<ChannelCollection?>(null) }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 28.dp)) {
        item {
            Text("Channel collections", fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text("Create your own groups in the guide. Each has its own channel order.", fontSize = 13.sp, lineHeight = 18.sp, color = Muted)
        }
        item {
            Button(onClick = { editing = ChannelCollection("", "", emptyList()) }, modifier = Modifier.fireTvFocus()) {
                Icon(Icons.Outlined.Add, null)
                Text("New collection")
            }
        }
        items(collections, key = { it.id }) { collection ->
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Panel).fireTvFocus()
                .clickable { editing = collection }.padding(start = 15.dp, end = 6.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(collection.name, fontWeight = FontWeight.Bold)
                    Text("${collection.channels.size} channels", color = Muted, fontSize = 12.sp)
                }
                SmallIcon(Icons.Outlined.Edit, "Edit ${collection.name}") { editing = collection }
                SmallIcon(Icons.Outlined.DeleteOutline, "Delete ${collection.name}") { remove = collection }
            }
        }
    }
    remove?.let { collection ->
        AlertDialog(onDismissRequest = { remove = null }, title = { Text("Remove ${collection.name}?") },
            text = { Text("Your channels and favourites will stay available.") },
            confirmButton = { TextButton(onClick = { viewModel.deleteCollection(collection.id); remove = null }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { remove = null }) { Text("Cancel") } })
    }
    editing?.let { original ->
        val selected = remember(original) { original.channels.toMutableStateList() }
        var name by remember(original) { mutableStateOf(original.name) }
        var query by remember(original) { mutableStateOf("") }
        var selection by remember(original) { mutableStateOf(original.channels.isNotEmpty()) }
        val results by produceState(emptyList<Channel>(), query, selection) {
            if (!selection) {
                if (query.isNotBlank()) delay(150)
                value = viewModel.collectionChannels(query)
            }
        }
        val selectedIds by remember(selected) { derivedStateOf { selected.map { it.id }.toSet() } }
        Dialog(onDismissRequest = { editing = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.widthIn(max = 610.dp).fillMaxWidth().fillMaxHeight(.95f).windowInsetsPadding(WindowInsets.safeDrawing),
                shape = RoundedCornerShape(20.dp), color = Panel) {
                Column(Modifier.padding(horizontal = 15.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Collection", modifier = Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 20.sp)
                        SmallIcon(Icons.Outlined.Close, "Cancel changes") { editing = null }
                        Button(onClick = { viewModel.saveCollection(name, selected.toList(), original.id); editing = null },
                            enabled = name.isNotBlank() && selected.isNotEmpty(), modifier = Modifier.fireTvFocus()) { Text("Save") }
                    }
                    LibraryTextField(name, { name = it.take(64) }, label = { Text("Collection name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Choice("Add channels", !selection) { selection = false }
                        Choice("Selected (${selected.size})", selection) { selection = true }
                    }
                    if (!selection) LibraryTextField(query, { query = it }, leadingIcon = { Icon(Icons.Outlined.Search, null) },
                        placeholder = { Text("Search channels") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    val channels = if (selection) selected else results
                    val scroll = androidx.compose.foundation.lazy.rememberLazyListState()
                    LaunchedEffect(query, selection) { scroll.scrollToItem(0) }
                    LazyColumn(Modifier.weight(1f), state = scroll) {
                        items(channels, key = { it.id }) { channel ->
                            val included = channel.id in selectedIds
                            Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).fireTvFocus().clickable(enabled = !selection) {
                                if (included) selected.removeAll { it.id == channel.id } else selected.add(channel)
                            }, verticalAlignment = Alignment.CenterVertically) {
                                Text(channel.name, fontSize = 14.sp, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (selection) {
                                    val index = selected.indexOf(channel)
                                    SmallIcon(Icons.Outlined.ArrowUpward, "Move ${channel.name} up", enabled = index > 0) { selected.add(index - 1, selected.removeAt(index)) }
                                    SmallIcon(Icons.Outlined.ArrowDownward, "Move ${channel.name} down", enabled = index < selected.lastIndex) { selected.add(index + 1, selected.removeAt(index)) }
                                    SmallIcon(Icons.Outlined.Close, "Remove ${channel.name}") { selected.remove(channel) }
                                } else Checkbox(checked = included, onCheckedChange = null)
                            }
                            HorizontalDivider(color = Line)
                        }
                    }
                }
            }
        }
    }
}
