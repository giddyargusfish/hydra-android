package io.github.giddyargusfish.hydrang.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.giddyargusfish.hydrang.AppSettings
import io.github.giddyargusfish.hydrang.Column as Col
import io.github.giddyargusfish.hydrang.DownloadManager
import io.github.giddyargusfish.hydrang.QueueDef
import io.github.giddyargusfish.hydrang.formatBytes
import io.github.giddyargusfish.hydrang.tr

/** A list the user can tick and reorder: (id, label), ticked ids, order. */
@Composable
private fun OrderList(entries: List<Pair<String, String>>, order: List<String>, ticked: Set<String>, onChange: (List<String>, Set<String>) -> Unit) {
    val ordered = entries.sortedBy { e -> order.indexOf(e.first).let { if (it < 0) 1000 + entries.indexOf(e) else it } }
    Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
        ordered.forEachIndexed { i, (id, label) ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = id in ticked, onCheckedChange = { on -> onChange(ordered.map { it.first }, if (on) ticked + id else ticked - id) })
                Text(tr(label), Modifier.weight(1f))
                IconButton(enabled = i > 0, onClick = {
                    val ids = ordered.map { it.first }.toMutableList()
                    ids.add(i - 1, ids.removeAt(i))
                    onChange(ids, ticked)
                }) { Icon(Icons.Filled.KeyboardArrowUp, tr("Move up")) }
                IconButton(enabled = i < ordered.lastIndex, onClick = {
                    val ids = ordered.map { it.first }.toMutableList()
                    ids.add(i + 1, ids.removeAt(i))
                    onChange(ids, ticked)
                }) { Icon(Icons.Filled.KeyboardArrowDown, tr("Move down")) }
            }
        }
    }
}

/** View > Customize Toolbar: which buttons show, and their order. */
@Composable
fun CustomizeToolbarDialog(settings: AppSettings, set: (AppSettings) -> Unit, onDismiss: () -> Unit) {
    var order by remember { mutableStateOf(settings.toolOrder.ifEmpty { TOOLBAR_TOOLS.map { it.first } }) }
    var shown by remember { mutableStateOf(TOOLBAR_TOOLS.map { it.first }.filter { it !in settings.hiddenTools }.toSet()) }
    var labels by remember { mutableStateOf(settings.toolbarLabels) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Customize Toolbar")) },
        text = {
            Column {
                SwitchRow("Show button text", labels) { labels = it }
                OrderList(TOOLBAR_TOOLS, order, shown) { o, t -> order = o; shown = t }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                set(settings.copy(toolOrder = order, hiddenTools = TOOLBAR_TOOLS.map { it.first }.filter { it !in shown }.toSet(), toolbarLabels = labels))
                onDismiss()
            }) { Text(tr("Apply")) }
        },
        dismissButton = {
            TextButton(onClick = { order = TOOLBAR_TOOLS.map { it.first }; shown = order.toSet(); labels = true }) { Text(tr("Reset")) }
        },
    )
}

/** View > Columns: the table's columns and their order. */
@Composable
fun ColumnsDialog(settings: AppSettings, set: (AppSettings) -> Unit, onDismiss: () -> Unit) {
    val all = Col.entries.map { it.name to it.label }
    var order by remember { mutableStateOf(settings.columns + Col.entries.map { it.name }.filter { it !in settings.columns }) }
    var shown by remember { mutableStateOf(settings.columns.toSet()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Columns")) },
        text = {
            Column {
                Text(tr("Columns show in the table layout (wide screens, or View > Layout > Table)."), style = MaterialTheme.typography.bodySmall)
                OrderList(all, order, shown) { o, t -> order = o; shown = t + Col.NAME.name }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                set(settings.copy(columns = order.filter { it in shown }))
                onDismiss()
            }) { Text(tr("Apply")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Cancel")) } },
    )
}

/** Downloads > Speed Limit Profiles: switch the global limit with one tap. */
@Composable
fun SpeedProfilesDialog(manager: DownloadManager, settings: AppSettings, onDismiss: () -> Unit) {
    var editing by remember { mutableStateOf(false) }
    if (editing) {
        SpeedLimitDialog(manager, settings, onDismiss)
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Speed Limit Profiles")) },
        text = {
            Column {
                settings.speedProfiles.forEach { p ->
                    val active = if (p.bps <= 0) !settings.speedLimitOn else settings.speedLimitOn && settings.speedLimitBps == p.bps
                    Row(
                        Modifier.fillMaxWidth().clickable {
                            if (p.bps <= 0) manager.setSpeedLimit(false) else manager.setSpeedLimit(true, p.bps)
                            onDismiss()
                        }.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = active, onClick = null)
                        Text(tr(p.name), Modifier.weight(1f))
                        Text(if (p.bps <= 0) tr("Unlimited") else formatBytes(p.bps) + "/s", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { editing = true }) { Text(tr("Edit profiles")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Close")) } },
    )
}

/** Downloads > Start Queue / Stop Queue. */
@Composable
fun PickQueueDialog(queues: List<QueueDef>, start: Boolean, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(if (start) "Start Queue" else "Stop Queue")) },
        text = {
            Column {
                if (queues.isEmpty()) Text(tr("No queue to show."))
                queues.forEach { q ->
                    TextButton(onClick = { onPick(q.name) }) { Text(tr(q.name)) }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Cancel")) } },
    )
}
