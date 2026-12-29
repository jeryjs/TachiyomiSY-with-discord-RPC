package eu.kanade.tachiyomi.translation

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.SmallExtendedFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.DragHandle
import mihon.icons.materialsymbols.rounded.MoreVert
import mihon.icons.materialsymbols.roundedfilled.Pause
import mihon.icons.materialsymbols.roundedfilled.PlayArrow
import sh.calvin.reorderable.ReorderableCollectionItemScope
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import tachiyomi.i18n.MR
import tachiyomi.i18n.sy.SYMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen

/**
 * P6 "Translations" tab of the download queue screen. The screen keeps its own bar, actions and FAB;
 * while this tab is selected it shows [Actions], [Fab] and [Content] instead. Hidden when the master
 * switch is off.
 */
@Stable
class TranslationQueueTab internal constructor(internal val bt: BackgroundTranslation) {
    internal var index by mutableStateOf(0)
    internal var visible by mutableStateOf(false)

    val selected: Boolean get() = visible && index == 1

    @Composable
    fun Tabs() {
        if (!visible) return
        val q by bt.queue.queue.collectAsState()
        PrimaryTabRow(selectedTabIndex = index) {
            Tab(selected = index == 0, onClick = { index = 0 }, text = { Text(stringResource(MR.strings.label_download_queue)) })
            Tab(
                selected = index == 1,
                onClick = { index = 1 },
                text = {
                    val label = stringResource(SYMR.strings.sumi_translations_tab)
                    Text(if (q.isEmpty()) label else label + " (" + q.size + ")")
                },
            )
        }
    }

    @Composable
    fun Actions() {
        if (!selected) return
        val q by bt.queue.queue.collectAsState()
        if (q.isEmpty()) return
        var menu by remember { mutableStateOf(false) }
        IconButton(onClick = { menu = true }) { Icon(MaterialSymbols.Rounded.MoreVert, contentDescription = null) }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(MR.strings.action_cancel_all)) },
                onClick = {
                    bt.queue.clear()
                    menu = false
                },
            )
        }
    }

    @Composable
    fun Fab() {
        val q by bt.queue.queue.collectAsState()
        if (q.isEmpty()) return
        val running by bt.isWorkerRunning.collectAsState(false)
        SmallExtendedFloatingActionButton(
            text = { Text(stringResource(if (running) MR.strings.action_pause else MR.strings.action_resume)) },
            icon = {
                Icon(
                    if (running) MaterialSymbols.RoundedFilled.Pause else MaterialSymbols.RoundedFilled.PlayArrow,
                    contentDescription = null,
                )
            },
            onClick = { if (running) bt.pause() else bt.start() },
        )
    }

    @Composable
    fun Content(contentPadding: PaddingValues) {
        val q by bt.queue.queue.collectAsState()
        if (q.isEmpty()) {
            EmptyScreen(stringRes = SYMR.strings.sumi_no_translations, modifier = Modifier.padding(contentPadding))
            return
        }
        TranslationQueueList(q, contentPadding, bt)
    }
}

@Composable
fun rememberTranslationQueueTab(): TranslationQueueTab {
    val bt = backgroundTranslation()
    val tab = remember { TranslationQueueTab(bt) }
    var index by rememberSaveable { mutableStateOf(0) }
    val on by remember { bt.prefs.enabled.changes() }.collectAsState(bt.prefs.enabled.get())
    LaunchedEffect(on) { tab.visible = on }
    LaunchedEffect(tab.index) { index = tab.index }
    LaunchedEffect(Unit) { tab.index = index }
    return tab
}

@Composable
private fun TranslationQueueList(items: List<QueuedTranslation>, contentPadding: PaddingValues, bt: BackgroundTranslation) {
    val list = remember { items.toMutableStateList() }
    val listState = rememberLazyListState()
    val reorder = rememberReorderableLazyListState(listState, scrollThresholdPadding = contentPadding) { from, to ->
        list.add(to.index, list.removeAt(from.index))
    }
    LaunchedEffect(items) {
        if (!reorder.isAnyItemDragging) {
            list.clear()
            list.addAll(items)
        }
    }
    var details by remember { mutableStateOf<QueuedTranslation?>(null) }
    LazyColumn(modifier = Modifier.fillMaxSize(), state = listState, contentPadding = contentPadding) {
        items(list, key = { it.chapterId }) { item ->
            ReorderableItem(reorder, key = item.chapterId) { dragging ->
                QueueRow(
                    item = item,
                    dragging = dragging,
                    onDragStopped = { bt.queue.reorder(list.map { it.chapterId }) },
                    onMove = { top -> bt.queue.move(item.chapterId, top) },
                    onCancel = { bt.queue.remove(listOf(item.chapterId)) },
                    onRetry = { bt.retry(item.chapterId) },
                    onDetails = { details = item },
                )
            }
        }
    }
    details?.let { TranslationDetailsDialog(bt.details(it)) { details = null } }
}

@Composable
private fun ReorderableCollectionItemScope.QueueRow(
    item: QueuedTranslation,
    dragging: Boolean,
    onDragStopped: () -> Unit,
    onMove: (Boolean) -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onDetails: () -> Unit,
) {
    val failed = item.state as? QueuedTranslation.State.Failed
    Surface(
        color = if (dragging) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent,
        shadowElevation = if (dragging) 4.dp else 0.dp,
        modifier = if (failed != null) Modifier.combinedClickable(onClick = onRetry, onLongClick = onDetails) else Modifier,
    ) {
        Row(
            modifier = Modifier.padding(start = MaterialTheme.padding.small, end = MaterialTheme.padding.extraSmall),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = {}, modifier = Modifier.draggableHandle(onDragStopped = { onDragStopped() })) {
                Icon(MaterialSymbols.Rounded.DragHandle, contentDescription = null)
            }
            Column(modifier = Modifier.weight(1f).padding(vertical = MaterialTheme.padding.small)) {
                Text(item.task.mangaTitle, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        item.task.chapterName,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    val s = item.state
                    if (s is QueuedTranslation.State.Running && s.total > 0) {
                        Text(s.done.toString() + "/" + s.total, style = MaterialTheme.typography.bodySmall)
                    }
                }
                when (val s = item.state) {
                    is QueuedTranslation.State.Running -> {
                        val p by animateFloatAsState(if (s.total == 0) 0f else s.done.toFloat() / s.total, label = "p")
                        LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                    }
                    is QueuedTranslation.State.Failed -> Text(
                        if (s.failedPages > 0) stringResource(SYMR.strings.sumi_translation_failed_pages, s.failedPages) else s.message,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    QueuedTranslation.State.Queued -> LinearProgressIndicator(
                        progress = { 0f },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    )
                }
            }
            var menu by remember { mutableStateOf(false) }
            IconButton(onClick = { menu = true }) {
                Icon(MaterialSymbols.Rounded.MoreVert, contentDescription = null)
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    if (failed != null) {
                        DropdownMenuItem(text = { Text(stringResource(MR.strings.action_retry)) }, onClick = {
                            onRetry()
                            menu = false
                        })
                        DropdownMenuItem(
                            text = { Text(stringResource(SYMR.strings.sumi_error_details)) },
                            onClick = {
                                onDetails()
                                menu = false
                            },
                        )
                    }
                    DropdownMenuItem(text = { Text(stringResource(MR.strings.action_move_to_top)) }, onClick = {
                        onMove(true)
                        menu = false
                    })
                    DropdownMenuItem(
                        text = { Text(stringResource(MR.strings.action_move_to_bottom)) },
                        onClick = {
                            onMove(false)
                            menu = false
                        },
                    )
                    DropdownMenuItem(text = { Text(stringResource(MR.strings.action_cancel)) }, onClick = {
                        onCancel()
                        menu = false
                    })
                }
            }
        }
    }
}
