package io.github.giddyargusfish.hydrang.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.giddyargusfish.hydrang.AppSettings
import io.github.giddyargusfish.hydrang.BtEncryption
import io.github.giddyargusfish.hydrang.DownloadItem
import io.github.giddyargusfish.hydrang.DownloadManager
import io.github.giddyargusfish.hydrang.formatBytes
import io.github.giddyargusfish.hydrang.torrent.TorrentFile
import io.github.giddyargusfish.hydrang.torrent.TorrentTasks
import io.github.giddyargusfish.hydrang.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Properties > Torrent: the file list with tick boxes, magnet link, re-check. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TorrentSection(manager: DownloadManager, item: DownloadItem) {
    val context = LocalContext.current
    val t = manager.torrents ?: return
    var files by remember(item.id) { mutableStateOf<List<TorrentFile>>(emptyList()) }
    var wanted by remember(item.id) { mutableStateOf<Set<Int>?>(null) }
    LaunchedEffect(item.id) {
        while (true) {
            files = withContext(Dispatchers.IO) { t.files(item.id) }
            if (wanted == null && files.isNotEmpty()) wanted = files.filter { it.wanted }.map { it.index }.toSet()
            delay(2_000)
        }
    }
    SectionHeader("Files in this torrent")
    if (files.isEmpty()) {
        Text(tr("The file list appears once the torrent's metadata has arrived."), style = MaterialTheme.typography.bodySmall)
    } else {
        val sel = wanted ?: emptySet()
        Text(
            "${sel.size} / ${files.size} " + tr("files selected") + " · " + formatBytes(files.filter { it.index in sel }.sumOf { it.size }),
            style = MaterialTheme.typography.labelMedium,
        )
        Column(Modifier.fillMaxWidth()) {
            files.take(500).forEach { f ->
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = !item.isFinished) {
                        wanted = if (f.index in sel) sel - f.index else sel + f.index
                    },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = f.index in sel, enabled = !item.isFinished, onCheckedChange = { on -> wanted = if (on) sel + f.index else sel - f.index })
                    Column(Modifier.weight(1f)) {
                        Text(f.path, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(formatBytes(f.done) + " / " + formatBytes(f.size), style = MaterialTheme.typography.labelSmall, color = LocalHydra.current.dim)
                    }
                }
            }
            if (files.size > 500) Text(tr("Only the first 500 files are listed."), style = MaterialTheme.typography.labelSmall)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!item.isFinished) {
                TextButton(onClick = { wanted = files.map { it.index }.toSet() }) { Text(tr("Select all")) }
                TextButton(onClick = { wanted = emptySet() }) { Text(tr("Select none")) }
                val changed = sel != files.filter { it.wanted }.map { it.index }.toSet()
                Button(enabled = changed && sel.isNotEmpty(), onClick = { t.setWanted(item.id, sel) }) { Text(tr("Apply selection")) }
            }
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        t.magnetOf(item.id)?.let { m -> OutlinedButton(onClick = { copyText(context, "magnet", m) }) { Text(tr("Copy magnet link")) } }
        if (!item.isFinished) OutlinedButton(onClick = { manager.redownload(item.id) }) { Text(tr("Check files again")) }
    }
    t.initError?.let { Text(tr("BitTorrent engine error") + ": " + it, color = MaterialTheme.colorScheme.error) }
}

/** Settings > Torrents. */
@Composable
fun TorrentSettingsScreen(manager: DownloadManager, onBack: () -> Unit) {
    val s by manager.settings.collectAsState()
    SettingsPage("Torrents", onBack) { TorrentSettings(s) { manager.updateSettings(it) } }
}

@Composable
fun TorrentSettings(s: AppSettings, set: (AppSettings) -> Unit) {
    SectionHeader("Network")
    SwitchRow("DHT (find peers without trackers)", s.btDht) { set(s.copy(btDht = it)) }
    SwitchRow("Local peer discovery (LSD)", s.btLsd) { set(s.copy(btLsd = it)) }
    SwitchRow("Port forwarding (UPnP / NAT-PMP)", s.btUpnp) { set(s.copy(btUpnp = it)) }
    ChoiceRow("Encryption", s.btEncryption, BtEncryption.entries.toList(), { tr(it.label) }) { set(s.copy(btEncryption = it)) }
    TextRow("Listening port", s.btListenPort.toString(), number = true) { v -> v.toIntOrNull()?.let { set(s.copy(btListenPort = it.coerceIn(0, 65535))) } }

    SectionHeader("Peers")
    ChoiceRow("Maximum connections", s.btMaxPeers, listOf(50, 100, 200, 300, 500, 800), { "$it" }) { set(s.copy(btMaxPeers = it)) }
    ChoiceRow("Connections per torrent", s.btPeersPerTorrent, listOf(20, 40, 60, 100, 150, 200), { "$it" }) { set(s.copy(btPeersPerTorrent = it)) }

    SectionHeader("Speed")
    TextRow("Download limit (KB/s, 0 = none)", (s.btDownBps / 1024).toString(), number = true) { v -> v.toLongOrNull()?.let { set(s.copy(btDownBps = it * 1024)) } }
    TextRow("Upload limit (KB/s, 0 = none)", (s.btUpBps / 1024).toString(), number = true) { v -> v.toLongOrNull()?.let { set(s.copy(btUpBps = it * 1024)) } }
    SwitchRow("Download pieces in order", s.btSequential, "Lets you preview media while it downloads; can be slower") { set(s.copy(btSequential = it)) }

    SectionHeader("Seeding")
    SwitchRow("Seed after downloading", s.btSeed, "Shares the finished files while HydraNG runs, until a limit below is reached") { set(s.copy(btSeed = it)) }
    ChoiceRow("Stop at share ratio", s.btSeedRatio, listOf(0f, 0.5f, 1f, 1.5f, 2f, 3f, 5f), { if (it == 0f) tr("No limit") else "%.1f".format(it) }) { set(s.copy(btSeedRatio = it)) }
    ChoiceRow("Stop after seeding for", s.btSeedMinutes, listOf(0, 30, 60, 180, 720, 1440, 10080), { if (it == 0) tr("No limit") else if (it < 60) "$it min" else "${it / 60} h" }) { set(s.copy(btSeedMinutes = it)) }
    Text(
        tr("With no limit at all, seeding stops when HydraNG's background service stops."),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** Folder > Create .torrent: pick a file, add trackers, save the .torrent. */
@Composable
fun CreateTorrentDialog(manager: DownloadManager, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var source by remember { mutableStateOf<File?>(null) }
    var sourceName by remember { mutableStateOf("") }
    var trackers by remember { mutableStateOf("udp://tracker.opentrackr.org:1337/announce\nudp://open.stealth.si:80/announce") }
    var webSeeds by remember { mutableStateOf("") }
    var comment by remember { mutableStateOf("") }
    var private by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<Float?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<ByteArray?>(null) }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            progress = 0f
            error = null
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val name = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')?.ifBlank { null } ?: "file"
                    val display = context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    } ?: name
                    val dir = File(context.cacheDir, "mktorrent").apply { deleteRecursively(); mkdirs() }
                    val f = File(dir, display.replace('/', '_'))
                    context.contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { i.copyTo(it) } }
                    f
                }
            }
            progress = null
            r.onSuccess { source = it; sourceName = it.name; result = null }.onFailure { error = it.message }
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-bittorrent")) { uri ->
        val bytes = result
        if (uri != null && bytes != null) scope.launch(Dispatchers.IO) {
            runCatching { context.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) } }
                .onSuccess { manager.reportError(context.tr("Saved") + ": $sourceName.torrent") }
                .onFailure { manager.reportError(it.message ?: "Save failed") }
        }
    }

    BigDialog(onDismiss) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp)) {
            Text(tr("Create .torrent"), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.padding(4.dp))
            OutlinedButton(enabled = progress == null, onClick = { pick.launch(arrayOf("*/*")) }) {
                Text(if (sourceName.isBlank()) tr("Choose a file…") else sourceName)
            }
            source?.let { Text(formatBytes(it.length()), style = MaterialTheme.typography.labelMedium) }
            TextRow("Trackers (one per line)", trackers, singleLine = false) { trackers = it }
            TextRow("Web seeds (one URL per line)", webSeeds, singleLine = false) { webSeeds = it }
            TextRow("Comment", comment) { comment = it }
            SwitchRow("Private torrent (no DHT or peer exchange)", private) { private = it }
            progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (result != null) Text(tr("The .torrent is ready."), color = MaterialTheme.colorScheme.primary)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onDismiss) { Text(tr("Close")) }
                Spacer(Modifier.weight(1f))
                if (result == null) {
                    Button(enabled = source != null && progress == null, onClick = {
                        val src = source ?: return@Button
                        progress = 0f
                        error = null
                        scope.launch {
                            val r = withContext(Dispatchers.IO) {
                                runCatching {
                                    TorrentTasks.create(src, trackers.lines(), webSeeds.lines(), comment, private) { p, total ->
                                        if (total > 0) progress = p.toFloat() / total
                                    }
                                }
                            }
                            progress = null
                            r.onSuccess { result = it }.onFailure { error = it.message ?: context.tr("Could not create the torrent") }
                        }
                    }) { Text(tr("Create")) }
                } else {
                    Button(onClick = { save.launch("$sourceName.torrent") }) { Text(tr("Save .torrent")) }
                }
            }
        }
    }
}
