package io.github.giddyargusfish.hydrang.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.giddyargusfish.hydrang.AddRequest
import io.github.giddyargusfish.hydrang.AddResult
import io.github.giddyargusfish.hydrang.AppSettings
import io.github.giddyargusfish.hydrang.Batch
import io.github.giddyargusfish.hydrang.ChecksumAlgo
import io.github.giddyargusfish.hydrang.Checksums
import io.github.giddyargusfish.hydrang.DownloadItem
import io.github.giddyargusfish.hydrang.DownloadManager
import io.github.giddyargusfish.hydrang.DuplicateAction
import io.github.giddyargusfish.hydrang.QueueDef
import io.github.giddyargusfish.hydrang.SpeedProfile
import io.github.giddyargusfish.hydrang.formatBytes
import io.github.giddyargusfish.hydrang.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun BigDialog(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = LocalHydra.current.surface,
            modifier = Modifier.fillMaxWidth(0.94f).widthIn(max = 640.dp).heightIn(max = 760.dp),
        ) { content() }
    }
}

/** Desktop "Add URL" + its "Download file info" step, in one phone dialog. */
@Composable
fun AddUrlDialog(manager: DownloadManager, initialUrl: String, filter: Filter, onDismiss: () -> Unit, onAdded: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = manager.settings.value
    val queues = manager.queues.value
    var url by remember { mutableStateOf(initialUrl) }
    var name by remember { mutableStateOf("") }
    var nameEdited by remember { mutableStateOf(false) }
    var mirrors by remember { mutableStateOf("") }
    var category by remember { mutableStateOf(filter.category) }
    var queue by remember { mutableStateOf(if (filter.group == Group.QUEUE) filter.queue else null) }
    var more by remember { mutableStateOf(false) }
    var description by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var referer by remember { mutableStateOf("") }
    var cookie by remember { mutableStateOf("") }
    var connections by remember { mutableStateOf(0) }
    var limitKb by remember { mutableStateOf("") }
    var algo by remember { mutableStateOf(ChecksumAlgo.NONE) }
    var hex by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var duplicateOf by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

    val shownName = if (nameEdited) name else (if (url.isNotBlank()) manager.suggestedName(url) else "")

    fun submit(startNow: Boolean, duplicate: DuplicateAction? = null) {
        busy = true
        error = null
        scope.launch {
            if (manager.isMetalink(url.trim())) {
                val (n, err) = withContext(Dispatchers.IO) { manager.addMetalink(url.trim(), startNow, queue, category) }
                busy = false
                if (n > 0) { onAdded(); onDismiss() } else error = err
                return@launch
            }
            val r = withContext(Dispatchers.IO) {
                manager.add(
                    AddRequest(
                        urls = listOf(url) + mirrors.lines().map { it.trim() }.filter { it.isNotEmpty() },
                        fileName = shownName.ifBlank { null },
                        category = category, queue = queue, startNow = startNow, description = description,
                        user = user, password = password, referer = referer, cookie = cookie, connections = connections,
                        speedLimit = (limitKb.toLongOrNull() ?: 0) * 1024, checksumAlgo = algo, checksumHex = hex,
                        duplicate = duplicate,
                    ),
                )
            }
            busy = false
            when (r) {
                is AddResult.Added -> { onAdded(); onDismiss() }
                is AddResult.Failed -> error = r.message
                is AddResult.Duplicate -> duplicateOf = r.fileName to startNow
                AddResult.Skipped -> onDismiss()
            }
        }
    }

    BigDialog(onDismiss) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp)) {
            Text(tr("Add new download"), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.padding(4.dp))
            TextRow("Address (URL)", url) { url = it; error = null }
            TextRow("Save as", shownName) { name = it; nameEdited = true }
            ChoiceRow("Category", category, listOf<String?>(null) + settings.categories.map { it.name }, { if (it == null) tr("Automatic (by file type)") else tr(it) }) { category = it }
            ChoiceRow("Queue", queue, listOf<String?>(null) + queues.map { it.name }, { if (it == null) tr("None") else tr(it) }) { queue = it }
            TextButton(onClick = { more = !more }) { Text(tr(if (more) "Fewer options" else "More options")) }
            if (more) {
                TextRow("Mirrors (one address per line)", mirrors, singleLine = false) { mirrors = it }
                TextRow("Description", description) { description = it }
                Row {
                    TextRow("Login", user, Modifier.weight(1f)) { user = it }
                    Spacer(Modifier.width(8.dp))
                    TextRow("Password", password, Modifier.weight(1f), password = true) { password = it }
                }
                TextRow("Referer", referer) { referer = it }
                TextRow("Cookie", cookie) { cookie = it }
                ChoiceRow("Connections", connections, listOf(0, 1, 2, 4, 8, 16, 32), { if (it == 0) tr("Default") + " (${settings.connections})" else "$it" }) { connections = it }
                TextRow("Speed limit for this file (KB/s, empty = none)", limitKb, number = true) { limitKb = it.filter(Char::isDigit) }
                ChoiceRow("Checksum", algo, ChecksumAlgo.entries.toList(), { tr(it.label) }) { algo = it }
                if (algo != ChecksumAlgo.NONE) TextRow("Expected digest (hex)", hex) { hex = it.trim() }
                TextButton(enabled = url.isNotBlank() && !busy, onClick = {
                    busy = true
                    scope.launch {
                        val found = withContext(Dispatchers.IO) { Checksums.lookupRemote(url.trim(), shownName) }
                        busy = false
                        if (found != null) {
                            algo = found.first; hex = found.second
                        } else {
                            error = context.tr("The server publishes no checksum for this file.")
                        }
                    }
                }) { Text(tr("Look up checksum on the server")) }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Spacer(Modifier.padding(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onDismiss) { Text(tr("Cancel")) }
                Spacer(Modifier.weight(1f))
                OutlinedButton(enabled = url.isNotBlank() && !busy, onClick = { submit(false) }) { Text(tr("Download Later")) }
                Button(enabled = url.isNotBlank() && !busy, onClick = { submit(true) }) { Text(tr("Start Download")) }
            }
        }
    }

    duplicateOf?.let { (n, startNow) -> DuplicateDialog(n, onDismiss = { duplicateOf = null }) { choice -> duplicateOf = null; submit(startNow, choice) } }
}

@Composable
fun DuplicateDialog(fileName: String, onDismiss: () -> Unit, onChoose: (DuplicateAction) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("This file is already in the list")) },
        text = {
            Column {
                Text(fileName, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.padding(4.dp))
                listOf(DuplicateAction.RENAME, DuplicateAction.OVERWRITE, DuplicateAction.SKIP).forEach { a ->
                    TextButton(onClick = { onChoose(a) }) { Text(tr(a.label)) }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Cancel")) } },
    )
}

/** Desktop "Add batch download": a list of links, or a pattern like file[01-20].zip. */
@Composable
fun BatchDialog(manager: DownloadManager, initialText: String, filter: Filter, onDismiss: () -> Unit, onAdded: () -> Unit) {
    val scope = rememberCoroutineScope()
    val settings = manager.settings.value
    val queues = manager.queues.value
    var text by remember { mutableStateOf(initialText) }
    var pattern by remember { mutableStateOf("") }
    var category by remember { mutableStateOf(filter.category) }
    var queue by remember { mutableStateOf(if (filter.group == Group.QUEUE) filter.queue else QueueDef.MAIN) }
    var result by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val urls = remember(text, pattern) {
        (Batch.extractUrls(text) + if (pattern.isNotBlank()) Batch.expand(pattern.trim()).filter { it.contains("://") } else emptyList()).distinct()
    }

    fun go(startNow: Boolean) {
        busy = true
        scope.launch {
            var ok = 0
            var dup = 0
            var failed = 0
            withContext(Dispatchers.IO) {
                urls.forEach { u ->
                    when (manager.add(AddRequest(listOf(u), category = category, queue = queue, startNow = startNow, duplicate = if (settings.duplicateAction == DuplicateAction.ASK) DuplicateAction.RENAME else null))) {
                        is AddResult.Added -> ok++
                        AddResult.Skipped, is AddResult.Duplicate -> dup++
                        is AddResult.Failed -> failed++
                    }
                }
            }
            busy = false
            if (ok > 0) onAdded()
            if (failed == 0 && dup == 0) onDismiss() else result = "$ok / ${urls.size}"
        }
    }

    BigDialog(onDismiss) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp)) {
            Text(tr("Add batch download"), style = MaterialTheme.typography.titleLarge)
            TextRow("Links (paste any text; every address in it is used)", text, singleLine = false) { text = it }
            TextRow("Or a pattern, e.g. https://site/img[001-120].jpg", pattern) { pattern = it }
            Text(tr("Links found") + ": ${urls.size}", style = MaterialTheme.typography.bodyMedium)
            urls.take(5).forEach { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1) }
            ChoiceRow("Category", category, listOf<String?>(null) + settings.categories.map { it.name }, { if (it == null) tr("Automatic (by file type)") else tr(it) }) { category = it }
            ChoiceRow("Queue", queue, listOf<String?>(null) + queues.map { it.name }, { if (it == null) tr("None") else tr(it) }) { queue = it }
            result?.let { Text(tr("Added") + ": $it", color = MaterialTheme.colorScheme.primary) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onDismiss) { Text(tr("Close")) }
                Spacer(Modifier.weight(1f))
                OutlinedButton(enabled = urls.isNotEmpty() && !busy, onClick = { go(false) }) { Text(tr("Download Later")) }
                Button(enabled = urls.isNotEmpty() && !busy, onClick = { go(true) }) { Text(tr("Start Download")) }
            }
        }
    }
}

@Composable
fun DeleteDialog(items: List<DownloadItem>, onDismiss: () -> Unit, onConfirm: (withFiles: Boolean) -> Unit) {
    var withFiles by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Delete")) },
        text = {
            Column {
                Text(if (items.size == 1) items[0].fileName else tr("Downloads") + ": ${items.size}")
                Row(Modifier.clickable { withFiles = !withFiles }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = withFiles, onCheckedChange = { withFiles = it })
                    Text(tr("Also delete the files"))
                }
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(withFiles) }) { Text(tr("Delete")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Cancel")) } },
    )
}

@Composable
fun MoveToQueueDialog(queues: List<QueueDef>, onDismiss: () -> Unit, onPick: (String?) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Move to queue")) },
        text = {
            Column {
                queues.forEach { q -> TextButton(onClick = { onPick(q.name) }) { Text(tr(q.name)) } }
                TextButton(onClick = { onPick(null) }) { Text(tr("Remove from queue")) }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Cancel")) } },
    )
}

/** Desktop "Speed Limit" drop-down: on/off, a ceiling, and saved profiles. */
@Composable
fun SpeedLimitDialog(manager: DownloadManager, settings: AppSettings, onDismiss: () -> Unit) {
    var on by remember { mutableStateOf(settings.speedLimitOn) }
    var kb by remember { mutableStateOf((settings.speedLimitBps / 1024).toString()) }
    var profileName by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Speed Limiter")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("Limit all downloads"), Modifier.weight(1f))
                    Switch(checked = on, onCheckedChange = { on = it })
                }
                TextRow("Maximum speed (KB/s)", kb, number = true) { kb = it.filter(Char::isDigit) }
                Text(tr("Speed limit profiles"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
                settings.speedProfiles.forEach { p ->
                    Row(Modifier.fillMaxWidth().clickable {
                        if (p.bps <= 0) on = false else { on = true; kb = (p.bps / 1024).toString() }
                    }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = (p.bps <= 0 && !on) || (on && p.bps / 1024 == kb.toLongOrNull()), onClick = null)
                        Text(tr(p.name) + "  " + if (p.bps <= 0) tr("Unlimited") else formatBytes(p.bps) + "/s", Modifier.weight(1f))
                        TextButton(onClick = { manager.updateSettings(settings.copy(speedProfiles = settings.speedProfiles - p)) }) { Text("✕") }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextRow("New profile name", profileName, Modifier.weight(1f)) { profileName = it }
                    TextButton(enabled = profileName.isNotBlank(), onClick = {
                        val bps = (kb.toLongOrNull() ?: 0) * 1024
                        manager.updateSettings(manager.settings.value.copy(speedProfiles = manager.settings.value.speedProfiles + SpeedProfile(profileName.trim(), bps)))
                        profileName = ""
                    }) { Text(tr("Save")) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                manager.setSpeedLimit(on, (kb.toLongOrNull() ?: 512) * 1024)
                onDismiss()
            }) { Text(tr("Apply")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Cancel")) } },
    )
}

@Composable
fun MessageDialog(title: String, text: String, url: String?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            if (url != null) TextButton(onClick = { openUrl(context, url); onDismiss() }) { Text(tr("Open release page")) }
            else TextButton(onClick = onDismiss) { Text(tr("OK")) }
        },
        dismissButton = { if (url != null) TextButton(onClick = onDismiss) { Text(tr("Later")) } },
    )
}
