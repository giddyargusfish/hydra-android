package io.github.giddyargusfish.hydrang.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import io.github.giddyargusfish.hydrang.AppSettings
import io.github.giddyargusfish.hydrang.Categories
import io.github.giddyargusfish.hydrang.Category
import io.github.giddyargusfish.hydrang.Column as Col
import io.github.giddyargusfish.hydrang.DownloadManager
import io.github.giddyargusfish.hydrang.DuplicateAction
import io.github.giddyargusfish.hydrang.LayoutMode
import io.github.giddyargusfish.hydrang.ProxyType
import io.github.giddyargusfish.hydrang.Scheduler
import io.github.giddyargusfish.hydrang.SiteLogin
import io.github.giddyargusfish.hydrang.SoundEvent
import io.github.giddyargusfish.hydrang.Sounds
import io.github.giddyargusfish.hydrang.ThemeMode
import io.github.giddyargusfish.hydrang.formatBytes
import io.github.giddyargusfish.hydrang.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val TABS = listOf(
    "General", "File types", "Save to", "Downloads", "Connection", "Speed limit", "Quota", "Proxy", "Sites",
    "Sounds", "Notifications", "Permissions", "Backup", "Logs",
)

/** Desktop Options dialog: the same tabs, as chips over one scrolling page per tab. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OptionsScreen(manager: DownloadManager, onOpen: (Screen) -> Unit, onBack: () -> Unit) {
    val s by manager.settings.collectAsState()
    var tab by remember { mutableStateOf("General") }
    val set: (AppSettings) -> Unit = { manager.updateSettings(it) }
    SubScreen(tr("Options"), onBack) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TABS.forEach { t -> FilterChip(selected = tab == t, onClick = { tab = t }, label = { Text(tr(t)) }) }
            }
            Hairline()
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
                when (tab) {
                    "General" -> GeneralTab(s, set, onOpen)
                    "File types" -> FileTypesTab(s, set)
                    "Save to" -> SaveToTab(manager, s, set)
                    "Downloads" -> DownloadsTab(s, set)
                    "Connection" -> ConnectionTab(manager, s, set)
                    "Speed limit" -> SpeedTab(s, set)
                    "Quota" -> QuotaTab(manager, s, set)
                    "Proxy" -> ProxyTab(s, set)
                    "Sites" -> SitesTab(s, set)
                    "Sounds" -> SoundsTab(s, set)
                    "Notifications" -> NotificationsTab(s, set)
                    "Permissions" -> PermissionsTab()
                    "Backup" -> BackupTab(manager)
                    "Logs" -> LogsTab(s, set, onOpen)
                }
                Spacer(Modifier.height(48.dp))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GeneralTab(s: AppSettings, set: (AppSettings) -> Unit, onOpen: (Screen) -> Unit) {
    val context = LocalContext.current
    SectionHeader("Appearance")
    ChoiceRow("Theme", s.theme, ThemeMode.entries.toList(), { tr(it.label) }) { set(s.copy(theme = it)) }
    ChoiceRow("Download list layout", s.layout, LayoutMode.entries.toList(), { tr(it.label) }) { set(s.copy(layout = it)) }
    SwitchRow("Show toolbar text", s.toolbarLabels) { set(s.copy(toolbarLabels = it)) }
    Text(tr("Toolbar buttons"), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(top = 8.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(
            "add" to "Add URL", "resume" to "Resume", "stop" to "Stop", "stopall" to "Stop All", "delete" to "Delete",
            "deletecompleted" to "Delete Completed", "options" to "Options", "scheduler" to "Scheduler",
            "startqueue" to "Start Queue", "stopqueue" to "Stop Queue", "speed" to "Speed Limit",
        ).forEach { (id, label) ->
            FilterChip(selected = id !in s.hiddenTools, onClick = {
                set(s.copy(hiddenTools = if (id in s.hiddenTools) s.hiddenTools - id else s.hiddenTools + id))
            }, label = { Text(tr(label)) })
        }
    }
    Text(tr("Table columns"), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(top = 8.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Col.entries.forEach { c ->
            FilterChip(selected = c.name in s.columns, onClick = {
                val cols = if (c.name in s.columns) s.columns - c.name else Col.entries.map { it.name }.filter { it in s.columns || it == c.name }
                set(s.copy(columns = cols))
            }, label = { Text(tr(c.label)) })
        }
    }
    SectionHeader("Language")
    Text(tr("HydraNG follows the phone's language. On Android 13 and later you can pick a language for HydraNG alone."), style = MaterialTheme.typography.bodySmall)
    TextButton(onClick = { openLanguageSettings(context) }) { Text(tr("Language")) }
    SectionHeader("Startup")
    SwitchRow("Offer to resume downloads after the phone restarts", s.resumeAfterReboot) { set(s.copy(resumeAfterReboot = it)) }
    SwitchRow("Offer links copied to the clipboard", s.watchClipboard, "When you open HydraNG with a link on the clipboard") { set(s.copy(watchClipboard = it)) }
    SwitchRow("Check for updates on startup", s.checkUpdates, "Asks GitHub for the newest HydraNG release") { set(s.copy(checkUpdates = it)) }
    TextButton(onClick = { onOpen(Screen.Torrents) }) { Text(tr("Torrents")) }
    TextButton(onClick = { onOpen(Screen.YouTube) }) { Text(tr("YouTube and video sites")) }
    TextButton(onClick = { onOpen(Screen.About) }) { Text(tr("About HydraNG")) }
}

@Composable
private fun FileTypesTab(s: AppSettings, set: (AppSettings) -> Unit) {
    SectionHeader("Categories and their file types")
    Text(tr("Downloads are sorted into a category by their extension. Separate extensions with spaces."), style = MaterialTheme.typography.bodySmall)
    s.categories.forEach { c ->
        var text by remember(c.name, c.exts) { mutableStateOf(c.exts.joinToString(" ")) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextRow(c.name, text, Modifier.weight(1f), singleLine = false) { text = it }
            Column {
                TextButton(onClick = { set(s.copy(categories = s.categories.map { if (it.name == c.name) it.copy(exts = Categories.parseExts(text)) else it })) }) { Text(tr("Save")) }
                if (!c.builtin) TextButton(onClick = { set(s.copy(categories = s.categories - c)) }) { Text(tr("Remove")) }
            }
        }
    }
    var name by remember { mutableStateOf("") }
    var exts by remember { mutableStateOf("") }
    SectionHeader("New category")
    TextRow("Name", name) { name = it }
    TextRow("File types", exts) { exts = it }
    Row {
        Button(enabled = name.isNotBlank() && s.categories.none { it.name.equals(name.trim(), true) }, onClick = {
            set(s.copy(categories = s.categories + Category(name.trim(), Categories.parseExts(exts), builtin = false)))
            name = ""; exts = ""
        }) { Text(tr("Add")) }
        Spacer(Modifier.width(8.dp))
        OutlinedButton(onClick = { set(s.copy(categories = Categories.defaults)) }) { Text(tr("Restore defaults")) }
    }
}

@Composable
private fun SaveToTab(manager: DownloadManager, s: AppSettings, set: (AppSettings) -> Unit) {
    val context = LocalContext.current
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            set(manager.settings.value.copy(saveTreeUri = uri.toString()))
        }
    }
    SectionHeader("Where finished files go")
    InfoLine("Folder", if (s.saveTreeUri.isBlank()) "Download/HydraNG" else Uri.decode(s.saveTreeUri.substringAfterLast("/tree/")))
    Row {
        Button(onClick = { pick.launch(null) }) { Text(tr("Choose folder")) }
        Spacer(Modifier.width(8.dp))
        if (s.saveTreeUri.isNotBlank()) OutlinedButton(onClick = { set(s.copy(saveTreeUri = "")) }) { Text(tr("Use Download/HydraNG")) }
    }
    SwitchRow("A folder per category", s.categoryFolders, "e.g. Download/HydraNG/Video") { set(s.copy(categoryFolders = it)) }
    Text(tr("Files download into HydraNG's own storage and move to this folder when they finish."), style = MaterialTheme.typography.bodySmall)
    SectionHeader("When the file already exists")
    ChoiceRow("Duplicate files", s.duplicateAction, DuplicateAction.entries.toList(), { tr(it.label) }) { set(s.copy(duplicateAction = it)) }
}

@Composable
private fun DownloadsTab(s: AppSettings, set: (AppSettings) -> Unit) {
    SectionHeader("Downloads")
    Text(tr("Downloads at once") + ": ${s.maxDownloads}", style = MaterialTheme.typography.bodyLarge)
    Slider(value = s.maxDownloads.toFloat(), onValueChange = { set(s.copy(maxDownloads = it.roundToInt().coerceIn(1, 10))) }, valueRange = 1f..10f, steps = 8)
    SwitchRow("Wi-Fi only", s.wifiOnly, "Pause on mobile data and resume on Wi-Fi") { set(s.copy(wifiOnly = it)) }
    SwitchRow("Remove finished downloads from the list", s.removeCompleted, "The files stay where they were saved") { set(s.copy(removeCompleted = it)) }
}

@Composable
private fun ConnectionTab(manager: DownloadManager, s: AppSettings, set: (AppSettings) -> Unit) {
    SectionHeader("Connections")
    ChoiceRow("Connections per download", s.connections, listOf(1, 2, 4, 8, 16, 32), { "$it" }) { set(s.copy(connections = it)) }
    if (s.connections != manager.engineConnections) {
        Text(tr("New downloads use this at once; the engine-wide ceiling changes the next time HydraNG starts."), style = MaterialTheme.typography.bodySmall)
    }
    ChoiceRow("Automatic retries", s.maxRetries, listOf(0, 1, 3, 5, 8, 10, 20, 50), { "$it" }) { set(s.copy(maxRetries = it)) }
    var ua by remember { mutableStateOf(s.userAgent) }
    TextRow("User agent (empty = HydraNG's own)", ua) { ua = it }
    if (ua != s.userAgent) TextButton(onClick = { set(s.copy(userAgent = ua.trim())) }) { Text(tr("Save")) }
}

@Composable
private fun SpeedTab(s: AppSettings, set: (AppSettings) -> Unit) {
    SectionHeader("Speed limit")
    SwitchRow("Limit all downloads", s.speedLimitOn) { set(s.copy(speedLimitOn = it)) }
    var kb by remember { mutableStateOf((s.speedLimitBps / 1024).toString()) }
    TextRow("Maximum speed (KB/s)", kb, number = true) { kb = it.filter(Char::isDigit) }
    TextButton(onClick = { set(s.copy(speedLimitBps = ((kb.toLongOrNull() ?: 512) * 1024).coerceAtLeast(1024))) }) { Text(tr("Save")) }
    SectionHeader("Speed limit profiles")
    s.speedProfiles.forEach { p ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr(p.name), Modifier.weight(1f))
            Text(if (p.bps <= 0) tr("Unlimited") else formatBytes(p.bps) + "/s")
            TextButton(onClick = { set(s.copy(speedProfiles = s.speedProfiles - p)) }) { Text(tr("Remove")) }
        }
    }
    Text(tr("Add profiles from the toolbar's Speed Limit button."), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun QuotaTab(manager: DownloadManager, s: AppSettings, set: (AppSettings) -> Unit) {
    SectionHeader("Download quota")
    Text(tr("Stop downloading after a set amount of data in a period, and continue when the next period starts."), style = MaterialTheme.typography.bodySmall)
    SwitchRow("Use a download quota", s.quotaOn) { set(s.copy(quotaOn = it)) }
    var mb by remember { mutableStateOf(s.quotaMb.toString()) }
    var hours by remember { mutableStateOf(s.quotaHours.toString()) }
    Row {
        TextRow("MB", mb, Modifier.weight(1f), number = true) { mb = it.filter(Char::isDigit) }
        Spacer(Modifier.width(8.dp))
        TextRow("Every (hours)", hours, Modifier.weight(1f), number = true) { hours = it.filter(Char::isDigit) }
    }
    TextButton(onClick = { set(s.copy(quotaMb = mb.toLongOrNull() ?: 500, quotaHours = hours.toLongOrNull() ?: 24)) }) { Text(tr("Save")) }
    val (used, start) = manager.quotaUsage()
    InfoLine("Used this period", formatBytes(used) + if (start > 0) "  (${tr("since")} ${dateText(start)})" else "")
}

@Composable
private fun ProxyTab(s: AppSettings, set: (AppSettings) -> Unit) {
    SectionHeader("Proxy / Socks")
    var type by remember { mutableStateOf(s.proxyType) }
    var host by remember { mutableStateOf(s.proxyHost) }
    var port by remember { mutableStateOf(s.proxyPort.toString()) }
    var user by remember { mutableStateOf(s.proxyUser) }
    var pass by remember { mutableStateOf(s.proxyPass) }
    ChoiceRow("Type", type, ProxyType.entries.toList(), { tr(it.label) }) { type = it }
    if (type != ProxyType.NONE) {
        TextRow("Address", host) { host = it.trim() }
        TextRow("Port", port, number = true) { port = it.filter(Char::isDigit) }
        TextRow("Login", user) { user = it }
        TextRow("Password", pass, password = true) { pass = it }
    }
    Button(onClick = { set(s.copy(proxyType = type, proxyHost = host, proxyPort = port.toIntOrNull() ?: 8080, proxyUser = user, proxyPass = pass)) }) { Text(tr("Save")) }
    Text(tr("Applies to downloads added from now on. A download restored after a restart keeps its proxy but not the proxy password."), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun SitesTab(s: AppSettings, set: (AppSettings) -> Unit) {
    SectionHeader("Site logins")
    Text(tr("Used automatically for downloads from these sites."), style = MaterialTheme.typography.bodySmall)
    s.logins.forEach { l ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${l.host}  ·  ${l.user}", Modifier.weight(1f))
            TextButton(onClick = { set(s.copy(logins = s.logins - l)) }) { Text(tr("Remove")) }
        }
    }
    var host by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    TextRow("Site (e.g. example.com)", host) { host = it.trim() }
    TextRow("Login", user) { user = it }
    TextRow("Password", pass, password = true) { pass = it }
    Button(enabled = host.isNotBlank() && user.isNotBlank(), onClick = {
        set(s.copy(logins = s.logins.filter { it.host != host } + SiteLogin(host.removePrefix("https://").removePrefix("http://").trimEnd('/'), user, pass)))
        host = ""; user = ""; pass = ""
    }) { Text(tr("Add")) }
}

@Composable
private fun SoundsTab(s: AppSettings, set: (AppSettings) -> Unit) {
    val context = LocalContext.current
    var picking by remember { mutableStateOf<SoundEvent?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val ev = picking
        if (uri != null && ev != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val cur = io.github.giddyargusfish.hydrang.DownloadManager.get(context).settings.value
            set(cur.copy(sounds = cur.sounds + (ev.name to uri.toString())))
        }
        picking = null
    }
    SectionHeader("Sounds")
    SwitchRow("Play sounds", s.soundsOn) { set(s.copy(soundsOn = it)) }
    SoundEvent.entries.forEach { ev ->
        Column(Modifier.padding(vertical = 4.dp)) {
            Text(tr(ev.label), style = MaterialTheme.typography.bodyLarge)
            Text(s.sounds[ev.name]?.let { Uri.decode(it.substringAfterLast('/')) } ?: tr("(default chime)"), style = MaterialTheme.typography.bodySmall)
            Row {
                TextButton(onClick = { Sounds.play(context, s.copy(soundsOn = true), ev) }) { Text(tr("Test")) }
                TextButton(onClick = { picking = ev; pick.launch(arrayOf("audio/*")) }) { Text(tr("Choose sound")) }
                if (s.sounds.containsKey(ev.name)) TextButton(onClick = { set(s.copy(sounds = s.sounds - ev.name)) }) { Text(tr("Default")) }
            }
        }
    }
}

@Composable
private fun NotificationsTab(s: AppSettings, set: (AppSettings) -> Unit) {
    SectionHeader("Notifications")
    SwitchRow("When a download finishes", s.notifyComplete, "With an Open button") { set(s.copy(notifyComplete = it)) }
    SwitchRow("When a download fails", s.notifyFailed) { set(s.copy(notifyFailed = it)) }
    Text(tr("Queue notifications are set per queue in the Scheduler."), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun PermissionsTab() {
    val context = LocalContext.current
    SectionHeader("Permissions")
    val notif = Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    val askNotif = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    PermissionRow("Notifications", "Progress, finished downloads and queue events", notif) {
        if (Build.VERSION.SDK_INT >= 33) askNotif.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    PermissionRow("Alarms & reminders", "Lets the scheduler start and stop queues on time", Scheduler.canExact(context)) {
        if (Build.VERSION.SDK_INT >= 31) runCatching {
            context.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + context.packageName)))
        }
    }
    val pm = context.getSystemService(PowerManager::class.java)
    PermissionRow("Unrestricted battery use", "Fewer interruptions on long downloads", pm.isIgnoringBatteryOptimizations(context.packageName)) {
        runCatching { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
    }
    TextButton(onClick = {
        runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.packageName))) }
    }) { Text(tr("Open HydraNG's system settings")) }
}

@Composable
private fun PermissionRow(title: String, subtitle: String, granted: Boolean, onFix: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(tr(title), style = MaterialTheme.typography.bodyLarge)
            Text(tr(subtitle), style = MaterialTheme.typography.bodySmall)
        }
        if (granted) Text(tr("Allowed"), color = LocalHydra.current.progress) else TextButton(onClick = onFix) { Text(tr("Allow")) }
    }
}

@Composable
private fun BackupTab(manager: DownloadManager) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    fun write(uri: Uri?, text: () -> String) {
        if (uri == null) return
        scope.launch(Dispatchers.IO) {
            message = runCatching { context.contentResolver.openOutputStream(uri)!!.use { it.write(text().toByteArray()) }; context.tr("Saved") }
                .getOrElse { it.message }
        }
    }
    fun read(uri: Uri?, use: (String) -> String?) {
        if (uri == null) return
        scope.launch(Dispatchers.IO) {
            message = runCatching { use(context.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() }) ?: context.tr("Imported") }
                .getOrElse { it.message }
        }
    }
    val exportSettings = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { write(it) { manager.exportSettings() } }
    val importSettings = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { read(it) { t -> manager.importSettings(t) } }
    val exportList = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { write(it) { manager.exportList() } }
    val importList = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { read(it) { t -> manager.importList(t) } }
    val exportUrls = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { write(it) { manager.exportUrls() } }
    SectionHeader("Settings")
    Text(tr("Settings, categories and queues as one file. Passwords are left out."), style = MaterialTheme.typography.bodySmall)
    Row {
        Button(onClick = { exportSettings.launch("hydrang-settings.json") }) { Text(tr("Export settings")) }
        Spacer(Modifier.width(8.dp))
        OutlinedButton(onClick = { importSettings.launch(arrayOf("application/json", "text/*", "*/*")) }) { Text(tr("Import settings")) }
    }
    SectionHeader("Download list")
    Row {
        Button(onClick = { exportList.launch("hydrang-downloads.json") }) { Text(tr("Export list")) }
        Spacer(Modifier.width(8.dp))
        OutlinedButton(onClick = { importList.launch(arrayOf("application/json", "text/*", "*/*")) }) { Text(tr("Import list")) }
    }
    TextButton(onClick = { exportUrls.launch("hydrang-urls.txt") }) { Text(tr("Export download URLs")) }
    message?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
}

@Composable
private fun LogsTab(s: AppSettings, set: (AppSettings) -> Unit, onOpen: (Screen) -> Unit) {
    SectionHeader("Logs")
    ChoiceRow("Engine log detail", s.logLevel, listOf(0, 1, 2, 3, 4), { tr(listOf("Errors", "Warnings", "Information", "Debug", "Trace")[it]) }) { set(s.copy(logLevel = it)) }
    Button(onClick = { onOpen(Screen.Logs) }) { Text(tr("Open log viewer")) }
}
