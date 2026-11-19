package dev.miao.locus

import android.text.format.Formatter
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp

private data class BoardDeletion(val linkId: Long, val targets: List<Segment>, val unsynced: Int, val keepsNewest: Boolean)

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SegmentList(
    state: LogScreenState, newestFirst: Boolean, reverseOrder: () -> Unit,
    onSync: (Long, List<Segment>) -> Unit, onDelete: (Long, List<Segment>) -> Unit, onExport: (Segment) -> Unit,
    modifier: Modifier = Modifier, beforeSegments: LazyListScope.() -> Unit = {}, afterSegments: LazyListScope.() -> Unit = {},
) {
    // UTC names sort lexically. Reverse only the view; all actions still use the canonical inventory.
    val inventory = state.segments
    val newest = inventory.lastOrNull()
    val rows = remember(inventory, newestFirst) { if (newestFirst) inventory.asReversed() else inventory }
    val pending = remember(state.pending) { state.pending.mapTo(HashSet()) { it.name } }
    val conflicts = state.conflicts
    val ready = state.connection.linked && state.phase == Phase.READY && !state.prompt
    val canDelete = ready && state.canDelete
    val selected = remember(state.linkId) { mutableStateMapOf<Segment, Unit>() }
    LaunchedEffect(state.linkId, inventory) {
        selected.keys.removeAll { segment ->
            val i = inventory.binarySearchBy(segment.name) { it.name }
            i < 0 || inventory[i] != segment
        }
    }
    val hasSyncTargets by remember(state.linkId, pending, conflicts) {
        derivedStateOf { pending.isNotEmpty() && selected.keys.any { it.name in pending && it.name !in conflicts } }
    }
    // Never restore a destructive prompt or recalculate its targets for a changed inventory or link.
    var deletion by remember(state.linkId, canDelete, inventory, pending, conflicts) { mutableStateOf<BoardDeletion?>(null) }
    fun askDelete(targets: List<Segment>, keepsNewest: Boolean = false) {
        if (canDelete && targets.isNotEmpty()) deletion = BoardDeletion(state.linkId, targets,
            targets.count { it.name in pending || it.name in conflicts }, keepsNewest)
    }

    LazyColumn(modifier, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        beforeSegments()
        if (newest != null) {
            item(key = "segments") { DashboardHeading("Segments on board") }
            stickyHeader(key = "segmentActions") {
                val keepsNewest = newest in selected
                SegmentToolbar(state.linkId, selected.size, keepsNewest, newestFirst, reverseOrder, ready,
                    boardCanDelete = state.canDelete, syncEnabled = hasSyncTargets,
                    deleteEnabled = selected.size > (if (keepsNewest) 1 else 0),
                    selectAll = { syncedOnly ->
                        val members = buildMap {
                            for (s in inventory) if (!syncedOnly || (s.name !in pending && s.name !in conflicts)) put(s, Unit)
                        }
                        selected.clear()
                        selected.putAll(members)
                    }, clear = selected::clear,
                    sync = { onSync(state.linkId, inventory.filter { it in selected && it.name in pending && it.name !in conflicts }) },
                    delete = { askDelete(buildList { inventory.filterTo(this) { it in selected && it != newest } }, keepsNewest) })
            }
            items(rows, key = { it.name }, contentType = { "segment" }) { s ->
                val isSelected = s in selected
                SegmentRow(s, state.linkId, selected = isSelected, pending = s.name in pending, conflict = s.name in conflicts,
                    newest = s == newest, enabled = ready, canDelete = canDelete,
                    toggle = { if (isSelected) selected.remove(s) else selected[s] = Unit },
                    sync = { onSync(state.linkId, listOf(s)) }, delete = { askDelete(listOf(s)) }, export = { onExport(s) })
            }
        }
        afterSegments()
    }
    deletion?.let { request ->
        DeleteSegmentsDialog(request, cancel = { deletion = null }, confirm = {
            if (deletion === request) {
                deletion = null
                onDelete(request.linkId, request.targets)
            }
        })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SegmentToolbar(
    linkId: Long, count: Int, keepsNewest: Boolean, newestFirst: Boolean, reverseOrder: () -> Unit, enabled: Boolean,
    boardCanDelete: Boolean, syncEnabled: Boolean, deleteEnabled: Boolean, selectAll: (syncedOnly: Boolean) -> Unit,
    clear: () -> Unit, sync: () -> Unit, delete: () -> Unit,
) {
    var menu by remember(linkId, enabled) { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = reverseOrder, enabled = enabled) {
                    LocusIcon(if (newestFirst) LocusSymbol.Descending else LocusSymbol.Ascending)
                    Spacer(Modifier.width(6.dp))
                    Text(if (newestFirst) "UTC: newest first" else "UTC: oldest first")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box {
                        IconButton(onClick = { menu = true }, enabled = enabled) { LocusIcon(LocusSymbol.SelectAll, "Selection options") }
                        if (menu) DropdownMenu(expanded = true, onDismissRequest = { menu = false }) {
                            SegmentMenuItem("Select all", LocusSymbol.SelectAll) { menu = false; selectAll(false) }
                            SegmentMenuItem("Select all synced", LocusSymbol.DoneAll) { menu = false; selectAll(true) }
                            SegmentMenuItem("Clear selection", LocusSymbol.Close, enabled = count > 0) { menu = false; clear() }
                        }
                    }
                    if (count > 0) {
                        IconButton(onClick = sync, enabled = enabled && syncEnabled) { LocusIcon(LocusSymbol.Sync, "Sync selected") }
                        IconButton(onClick = delete, enabled = enabled && boardCanDelete && deleteEnabled) {
                            LocusIcon(LocusSymbol.Delete, "Delete selected")
                        }
                    }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("$count selected", style = MaterialTheme.typography.labelLarge)
                if (keepsNewest) SupportingText("Newest segment protected")
                if (enabled && !boardCanDelete) SupportingText("This board does not support deletion.")
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SegmentRow(
    segment: Segment, linkId: Long, selected: Boolean, pending: Boolean, conflict: Boolean, newest: Boolean,
    enabled: Boolean, canDelete: Boolean, toggle: () -> Unit, sync: () -> Unit, delete: () -> Unit, export: () -> Unit,
) {
    var menu by remember(linkId, segment, enabled) { mutableStateOf(false) }
    val selectLabel = if (selected) "Deselect" else "Select"
    val status = when { conflict -> "File changed"; pending -> "Not fully synced"; else -> "Saved" }
    val color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface
    Column {
        Row(Modifier.fillMaxWidth().background(color, MaterialTheme.shapes.small)
            .combinedClickable(enabled = enabled, role = Role.Checkbox, onClickLabel = selectLabel, onClick = toggle,
                onLongClickLabel = "Show segment actions", onLongClick = { menu = true })
            .semantics { toggleableState = ToggleableState(selected) }.padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = selected, onCheckedChange = null, enabled = enabled, modifier = Modifier.padding(horizontal = 8.dp))
            Column(Modifier.weight(1f)) {
                Text(segment.name, style = MaterialTheme.typography.titleMedium)
                Text(if (newest) "$status - newest protected" else status, style = MaterialTheme.typography.labelLarge,
                    color = if (conflict) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary)
                SupportingText("${Formatter.formatFileSize(LocalContext.current, segment.size)} committed")
            }
            Box {
                IconButton(onClick = { menu = true }, enabled = enabled) { LocusIcon(LocusSymbol.More, "Actions for ${segment.name}") }
                if (menu) DropdownMenu(expanded = true, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text(selectLabel) }, leadingIcon = { Checkbox(checked = selected, onCheckedChange = null) },
                        onClick = { menu = false; toggle() })
                    SegmentMenuItem("Sync", LocusSymbol.Sync, enabled = pending && !conflict) { menu = false; sync() }
                    SegmentMenuItem("Delete from board", LocusSymbol.Delete, enabled = canDelete && !newest) { menu = false; delete() }
                    SegmentMenuItem("Export raw", LocusSymbol.Download) { menu = false; export() }
                }
            }
        }
        HorizontalDivider()
    }
}

@Composable
private fun SegmentMenuItem(label: String, icon: LocusSymbol, enabled: Boolean = true, action: () -> Unit) {
    DropdownMenuItem(text = { Text(label) }, leadingIcon = { LocusIcon(icon) }, onClick = action, enabled = enabled)
}

@Composable
private fun DeleteSegmentsDialog(request: BoardDeletion, cancel: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = cancel, icon = { LocusIcon(LocusSymbol.Delete) },
        title = { Text("Delete ${segments(request.targets.size)}?") },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item { Text("Deletion is permanent on the board's SD card. Data saved on this phone stays.") }
                if (request.unsynced > 0) item {
                    val notSaved = if (request.unsynced == 1) "1 segment is" else "${request.unsynced} segments are"
                    Text("$notSaved not fully synced. Unsaved data will be lost.", color = MaterialTheme.colorScheme.error)
                }
                if (request.keepsNewest) item { Text("The newest segment is protected and will stay on the board.") }
                items(request.targets, key = { it.name }) { segment -> Text(segment.name, style = MaterialTheme.typography.labelLarge) }
            }
        },
        confirmButton = { TextButton(onClick = confirm) { Text("Delete from board", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = cancel) { Text("Cancel") } })
}
