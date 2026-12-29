package io.github.giddyargusfish.hydrang.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.giddyargusfish.hydrang.ChecksumAlgo
import io.github.giddyargusfish.hydrang.DownloadManager
import io.github.giddyargusfish.hydrang.JobState
import io.github.giddyargusfish.hydrang.SourceInfo
import io.github.giddyargusfish.hydrang.formatBytes
import io.github.giddyargusfish.hydrang.formatEta
import io.github.giddyargusfish.hydrang.tr
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Desktop download properties / progress window, as a phone screen. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PropertiesScreen(manager: DownloadManager, id: Long, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val items by manager.items.collectAsState()
    val settings by manager.settings.collectAsState()
    val queues by manager.queues.collectAsState()
    val item = items.firstOrNull { it.id == id }
    if (item == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    var sources by remember { mutableStateOf<List<SourceInfo>>(emptyList()) }
    LaunchedEffect(id) {
        while (true) {
            sources = manager.sources(id)
            delay(1_000)
        }
    }
    var limitOn by remember(id) { mutableStateOf(item.meta.speedLimit > 0) }
    var limitKb by remember(id) { mutableStateOf(if (item.meta.speedLimit > 0) (item.meta.speedLimit / 1024).toString() else "256") }
    var user by remember(id) { mutableStateOf(item.meta.user) }
    var password by remember(id) { mutableStateOf(item.meta.password) }
    var description by remember(id) { mutableStateOf(item.meta.description) }
    var renaming by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var algo by remember(id) { mutableStateOf(runCatching { ChecksumAlgo.valueOf(item.meta.checksumAlgo) }.getOrDefault(ChecksumAlgo.SHA256).let { if (it.javaName == null) ChecksumAlgo.SHA256 else it }) }
    var expected by remember(id) { mutableStateOf(item.meta.checksumHex) }
    var hashing by remember { mutableStateOf<Long?>(null) }
    var computed by remember { mutableStateOf<String?>(null) }
    var zipEntries by remember { mutableStateOf<List<Pair<String, Long>>?>(null) }

    SubScreen(
        title = (if (item.total > 0 && !item.isFinished) "${(item.fraction * 100).toInt()}% " else "") + item.fileName,
        onBack = onBack,
    ) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
            SectionHeader("Download status")
            Text(item.url, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(6.dp))
            InfoLine("Status", statusText(context, item) + if (item.state == JobState.FAILED && item.errorMessage.isNotBlank()) " — ${item.errorMessage}" else "", MaterialTheme.colorScheme.primary)
            InfoLine("File size", if (item.total > 0) formatBytes(item.total) else tr("Unknown"))
            InfoLine("Downloaded", formatBytes(item.downloaded) + if (item.total > 0) String.format("  ( %.2f%% )", item.fraction * 100) else "")
            InfoLine("Transfer rate", rateText(item).ifBlank { "—" })
            InfoLine("Average rate", if (item.averageBps > 0) formatBytes(item.averageBps) + "/s" else "—")
            InfoLine("Time left", formatEta(item.etaSeconds).ifBlank { "—" })
            InfoLine("Resume capability", tr(if (item.totalRanges > 1 || item.downloaded > 0) "Yes" else "Unknown"))
            InfoLine("Connections", "${item.connections}  (${tr("limit")} ${item.meta.connections.takeIf { it > 0 } ?: settings.connections})")
            InfoLine("Sources", "${item.activeSources} / ${1 + item.meta.mirrors.size}")
            InfoLine("Ranges", "${item.completedRanges} / ${item.totalRanges}")
            InfoLine("Retries / stalls", "${item.retryCount} / ${item.stallCount}")
            Spacer(Modifier.height(8.dp))
            if (!item.isFinished) {
                LinearProgressIndicator(progress = { item.fraction }, modifier = Modifier.fillMaxWidth().height(6.dp), color = LocalHydra.current.progress, trackColor = LocalHydra.current.grid)
                Spacer(Modifier.height(6.dp))
            }
            Text(tr("Download progress by range"), style = MaterialTheme.typography.labelMedium)
            SegmentBar(item, Modifier.fillMaxWidth().padding(vertical = 4.dp))

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!item.isFinished) {
                    if (item.wanted || item.state.isActive) Button(onClick = { manager.pause(id) }) { Text(tr("Pause")) }
                    else Button(onClick = { manager.resume(id) }) { Text(tr("Resume")) }
                }
                if (item.isFinished) {
                    Button(onClick = { openFile(context, item) }) { Text(tr("Open")) }
                    OutlinedButton(onClick = { openFolder(context, item, settings.saveTreeUri) }) { Text(tr("Open folder")) }
                }
                OutlinedButton(onClick = { shareFile(context, item) }) { Text(tr("Share")) }
                OutlinedButton(onClick = { copyText(context, "URL", item.url) }) { Text(tr("Copy address")) }
                if (item.kind == io.github.giddyargusfish.hydrang.JobKind.HTTP && !item.isFinished) {
                    if (item.linkExpired) Button(onClick = { refreshing = true }) { Text(tr("Refresh address")) }
                    else OutlinedButton(onClick = { refreshing = true }) { Text(tr("Refresh address")) }
                }
                OutlinedButton(onClick = { manager.redownload(id) }) { Text(tr("Redownload")) }
                OutlinedButton(onClick = { renaming = item.fileName }) { Text(tr("Move/Rename")) }
                OutlinedButton(onClick = { deleting = true }) { Text(tr("Delete")) }
                if (item.isFinished && item.fileName.lowercase().let { it.endsWith(".zip") || it.endsWith(".apk") || it.endsWith(".jar") }) {
                    OutlinedButton(onClick = {
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val out = ArrayList<Pair<String, Long>>()
                            runCatching {
                                java.util.zip.ZipInputStream(manager.openInput(item) ?: return@runCatching).use { z ->
                                    while (out.size < 2_000) {
                                        val e = z.nextEntry ?: break
                                        out += e.name to e.size
                                    }
                                }
                            }
                            zipEntries = out
                        }
                    }) { Text(tr("Preview ZIP contents")) }
                }
            }

            if (item.extra.isNotEmpty()) {
                SectionHeader(if (item.kind == io.github.giddyargusfish.hydrang.JobKind.TORRENT) "Torrent" else "Video")
                if (item.detail.isNotBlank()) InfoLine("Activity", tr(item.detail))
                item.extra.forEach { (k, v) -> InfoLine(k, v) }
            }
            if (item.kind == io.github.giddyargusfish.hydrang.JobKind.TORRENT) TorrentSection(manager, item)

            SectionHeader("Sources")
            if (sources.isEmpty()) {
                (listOf(item.url) + item.meta.mirrors).forEach { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1) }
            } else {
                sources.forEachIndexed { i, s ->
                    Text("${i + 1}. ${s.url}", style = MaterialTheme.typography.bodySmall, maxLines = 1)
                    Text(
                        "   ${formatBytes(s.bytes)} · ${formatBytes(s.bps)}/s · ${s.connections} ${tr("connections")} · ${s.latencyUs / 1000} ms · ${s.errors} ${tr("errors")}" +
                            if (!s.active) " · " + tr("idle") else "",
                        style = MaterialTheme.typography.labelSmall, color = LocalHydra.current.dim,
                    )
                }
            }

            SectionHeader("File")
            InfoLine("Saved to", item.savedUri ?: item.outputPath)
            InfoLine("Added", dateText(item.meta.addedAt))
            InfoLine("Last try", lastTryText(item).ifBlank { "—" })
            InfoLine("Started", dateText(item.startedAtMs).ifBlank { "—" })
            InfoLine("Finished", dateText(item.finishedAtMs).ifBlank { "—" })
            ChoiceRow("Category", item.category, settings.categories.map { it.name } + "General", { tr(it) }) { manager.setCategory(id, it) }
            ChoiceRow("Queue", item.queue, listOf<String?>(null) + queues.map { it.name }, { if (it == null) tr("None") else tr(it) }) { manager.moveToQueue(listOf(id), it) }
            TextRow("Description", description) { description = it }
            if (description != item.meta.description) TextButton(onClick = { manager.setDescription(id, description) }) { Text(tr("Save")) }

            SectionHeader("Speed Limiter")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("Limit this download"), Modifier.weight(1f))
                Switch(checked = limitOn, onCheckedChange = {
                    limitOn = it
                    manager.setJobSpeedLimit(id, if (it) (limitKb.toLongOrNull() ?: 256) * 1024 else 0)
                })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextRow("KB/s", limitKb, Modifier.weight(1f), number = true) { limitKb = it.filter(Char::isDigit) }
                TextButton(enabled = limitOn, onClick = { manager.setJobSpeedLimit(id, (limitKb.toLongOrNull() ?: 256) * 1024) }) { Text(tr("Apply")) }
            }
            if (settings.speedLimitOn) Text(tr("The global limit also applies") + ": ${formatBytes(settings.speedLimitBps)}/s", style = MaterialTheme.typography.bodySmall)

            SectionHeader("Login")
            Row {
                TextRow("Login", user, Modifier.weight(1f)) { user = it }
                Spacer(Modifier.width(8.dp))
                TextRow("Password", password, Modifier.weight(1f), password = true) { password = it }
            }
            TextButton(onClick = { manager.setCredentials(id, user, password) }) { Text(tr("Save login (applies on the next attempt)")) }

            SectionHeader("Checksum")
            if (item.meta.checksumHex.isNotBlank()) {
                InfoLine("Expected", "${item.meta.checksumAlgo} ${item.meta.checksumHex}")
                Text(tr("The engine verifies this digest when the download finishes."), style = MaterialTheme.typography.bodySmall)
            }
            if (item.meta.verified.isNotBlank()) InfoLine("Last verified", item.meta.verified)
            ChoiceRow("Algorithm", algo, ChecksumAlgo.entries.filter { it.javaName != null }, { it.label }) { algo = it }
            TextRow("Compare with (optional)", expected) { expected = it.trim() }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(enabled = hashing == null && (item.isFinished || item.downloaded > 0), onClick = {
                    hashing = 0
                    computed = null
                    scope.launch {
                        computed = runCatching { manager.verify(id, algo) { hashing = it } }.getOrElse { "error: ${it.message}" }
                        hashing = null
                    }
                }) { Text(tr("Verify file")) }
                Spacer(Modifier.width(12.dp))
                hashing?.let { Text(formatBytes(it)) }
            }
            computed?.let { hex ->
                Text(hex, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                if (expected.isNotBlank()) {
                    val ok = expected.equals(hex, ignoreCase = true)
                    Text(tr(if (ok) "Checksum matches" else "Checksum does NOT match"), color = if (ok) LocalHydra.current.progress else MaterialTheme.colorScheme.error)
                }
            }
            Spacer(Modifier.height(40.dp))
        }
    }

    renaming?.let { current ->
        var text by remember { mutableStateOf(current) }
        var err by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text(tr("Move/Rename")) },
            text = {
                Column {
                    TextRow("File name", text) { text = it }
                    err?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = { TextButton(onClick = { err = manager.rename(id, text); if (err == null) renaming = null }) { Text(tr("Rename")) } },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text(tr("Cancel")) } },
        )
    }
    zipEntries?.let { entries ->
        AlertDialog(
            onDismissRequest = { zipEntries = null },
            title = { Text(tr("ZIP contents") + " (${entries.size})") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    entries.forEach { (n, size) ->
                        Text(n + if (size >= 0) "  ·  " + formatBytes(size) else "", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { zipEntries = null }) { Text(tr("Close")) } },
        )
    }
    if (refreshing) {
        RefreshAddressDialog(manager, item, "", onDismiss = { refreshing = false }) {}
    }
    if (deleting) {
        DeleteDialog(listOf(item), onDismiss = { deleting = false }) { withFiles ->
            deleting = false
            manager.remove(id, withFiles)
            onBack()
        }
    }
}
