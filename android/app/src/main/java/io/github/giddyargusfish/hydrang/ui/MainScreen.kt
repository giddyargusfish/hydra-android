package io.github.giddyargusfish.hydrang.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AlarmOn
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PanTool
import androidx.compose.material.icons.filled.PlayCircleOutline
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.Downloading
import androidx.compose.material.icons.automirrored.filled.FactCheck
import androidx.compose.material.icons.filled.PlaylistRemove
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material.icons.filled.SearchOff
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.giddyargusfish.hydrang.AppSettings
import io.github.giddyargusfish.hydrang.Column as Col
import io.github.giddyargusfish.hydrang.DownloadItem
import io.github.giddyargusfish.hydrang.DownloadManager
import io.github.giddyargusfish.hydrang.JobKind
import io.github.giddyargusfish.hydrang.JobState
import io.github.giddyargusfish.hydrang.LayoutMode
import io.github.giddyargusfish.hydrang.QueueDef
import io.github.giddyargusfish.hydrang.R
import io.github.giddyargusfish.hydrang.SortKey
import io.github.giddyargusfish.hydrang.ThemeMode
import io.github.giddyargusfish.hydrang.Updates
import io.github.giddyargusfish.hydrang.BuildConfig
import io.github.giddyargusfish.hydrang.formatBytes
import io.github.giddyargusfish.hydrang.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Which screen is showing. A phone shows one at a time where the desktop opens windows. */
sealed class Screen {
    object Main : Screen()
    data class Properties(val id: Long) : Screen()
    object Options : Screen()
    object Scheduler : Screen()
    object Logs : Screen()
    object About : Screen()
    object YouTube : Screen()
    object Notices : Screen()
    object Torrents : Screen()
    object Settings : Screen()
    object Appearance : Screen()
    object Permissions : Screen()
}

enum class Group { ALL, UNFINISHED, FINISHED, QUEUE }

/** The drawer selection: a group, optionally narrowed to one category or one queue. */
data class Filter(val group: Group = Group.ALL, val category: String? = null, val queue: String? = null) {
    fun matches(i: DownloadItem): Boolean {
        val g = when (group) {
            Group.ALL -> true
            Group.UNFINISHED -> !i.isFinished
            Group.FINISHED -> i.isFinished
            Group.QUEUE -> if (queue == null) i.queue != null else i.queue == queue
        }
        return g && (category == null || i.category == category)
    }
}

/** Requests from outside the composition (share intent, clipboard, notification). */
data class Incoming(
    val url: String? = null,
    val batch: String? = null,
    val torrent: android.net.Uri? = null,
    /** Open "Refresh address" for this job (failure notification). */
    val refreshJob: Long? = null,
)

@Composable
fun HydraAppUi(manager: DownloadManager, incoming: MutableState<Incoming?>, onFirstDownload: () -> Unit) {
    var screen by remember { mutableStateOf<Screen>(Screen.Main) }
    BackHandler(enabled = screen != Screen.Main) { screen = Screen.Main }
    when (val s = screen) {
        Screen.Main -> MainScreen(manager, incoming, onFirstDownload) { screen = it }
        is Screen.Properties -> PropertiesScreen(manager, s.id) { screen = Screen.Main }
        Screen.Options -> OptionsScreen(manager, onOpen = { screen = it }) { screen = Screen.Settings }
        Screen.Scheduler -> SchedulerScreen(manager) { screen = Screen.Main }
        Screen.Logs -> LogScreen { screen = Screen.Main }
        Screen.About -> AboutScreen(manager, onNotices = { screen = Screen.Notices }) { screen = Screen.Main }
        Screen.YouTube -> YouTubeSettingsScreen(manager) { screen = Screen.Settings }
        Screen.Notices -> NoticesScreen { screen = Screen.About }
        Screen.Torrents -> TorrentSettingsScreen(manager) { screen = Screen.Settings }
        Screen.Settings -> SettingsHubScreen(onOpen = { screen = it }) { screen = Screen.Main }
        Screen.Appearance -> AppearanceSettingsScreen(manager, onOpen = { screen = it }) { screen = Screen.Settings }
        Screen.Permissions -> OptionsScreen(manager, onOpen = { screen = it }, initialTab = "Permissions") { screen = Screen.Main }
    }
}

/** What the open dialog is. */
private sealed class Dialog {
    data class Add(val url: String) : Dialog()
    data class Batch(val text: String) : Dialog()
    data class Delete(val ids: List<Long>) : Dialog()
    data class MoveToQueue(val ids: List<Long>) : Dialog()
    object Speed : Dialog()
    object CreateTorrent : Dialog()
    object Profiles : Dialog()
    object Battery : Dialog()
    object CustomizeToolbar : Dialog()
    object Columns : Dialog()
    data class PickQueue(val start: Boolean) : Dialog()
    data class Message(val title: String, val text: String, val url: String? = null) : Dialog()
    data class Refresh(val id: Long, val url: String) : Dialog()
}

fun sortItems(list: List<DownloadItem>, key: SortKey, ascending: Boolean): List<DownloadItem> {
    val sorted = when (key) {
        SortKey.ADDED -> list.sortedBy { it.meta.addedAt }
        SortKey.NAME -> list.sortedBy { it.fileName.lowercase() }
        SortKey.SIZE -> list.sortedBy { it.size }
        SortKey.STATUS -> list.sortedBy { it.state.ordinal }
        SortKey.TIME_LEFT -> list.sortedBy { if (it.etaSeconds > 0) it.etaSeconds else Long.MAX_VALUE }
        SortKey.RATE -> list.sortedBy { it.bytesPerSecond }
        SortKey.LAST_TRY -> list.sortedBy { maxOf(it.meta.lastTryAt, it.startedAtMs) }
        SortKey.QUEUE -> list.sortedBy { (it.queue ?: "\uFFFF") + it.meta.queueOrder.toString().padStart(20, '0') }
    }
    return if (ascending) sorted else sorted.reversed()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScreen(
    manager: DownloadManager,
    incoming: MutableState<Incoming?>,
    onFirstDownload: () -> Unit,
    navigate: (Screen) -> Unit,
) {
    val context = LocalContext.current
    val items by manager.items.collectAsState()
    val settings by manager.settings.collectAsState()
    val queues by manager.queues.collectAsState()
    val error by manager.errors.collectAsState()
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val drawer = rememberDrawerState(DrawerValue.Closed)

    var filter by remember { mutableStateOf(Filter()) }
    var selected by remember { mutableStateOf(setOf<Long>()) }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var dialog by remember { mutableStateOf<Dialog?>(null) }

    val ids = items.map { it.id }.toSet()
    if (!ids.containsAll(selected)) selected = selected.intersect(ids)
    val selItems = items.filter { it.id in selected }

    val pending = incoming.value
    LaunchedEffect(pending) {
        if (pending != null) {
            if (pending.torrent != null) {
                val uri = pending.torrent
                scope.launch {
                    val r = withContext(Dispatchers.IO) {
                        val local = java.io.File(context.cacheDir, "open-${System.currentTimeMillis()}.torrent")
                        runCatching {
                            context.contentResolver.openInputStream(uri)!!.use { i -> local.outputStream().use { i.copyTo(it) } }
                            manager.addTorrentFile(local, settings.startImmediately, null, null)
                        }.getOrElse { io.github.giddyargusfish.hydrang.AddResult.Failed(it.message ?: "Could not open the file") }
                            .also { local.delete() }
                    }
                    when (r) {
                        is io.github.giddyargusfish.hydrang.AddResult.Added -> { onFirstDownload(); snackbar.showSnackbar(context.tr("Torrent added")) }
                        is io.github.giddyargusfish.hydrang.AddResult.Failed -> snackbar.showSnackbar(r.message)
                        else -> Unit
                    }
                }
            }
            // A shared or copied link for a download whose link expired goes to
            // "Refresh address" rather than adding the same file a second time.
            val expiredMatch = pending.url?.let { u ->
                val name = manager.suggestedName(u)
                items.firstOrNull { it.linkExpired && it.fileName.equals(name, true) }
            }
            dialog = when {
                pending.refreshJob != null -> Dialog.Refresh(pending.refreshJob, "")
                expiredMatch != null && pending.url != null -> Dialog.Refresh(expiredMatch.id, pending.url)
                pending.batch != null -> Dialog.Batch(pending.batch)
                pending.url != null -> Dialog.Add(pending.url)
                else -> null
            }
            incoming.value = null
        }
    }
    // Ask once, when the first download runs, to let HydraNG keep downloading with the screen off.
    val anyWanted = items.any { it.wanted }
    LaunchedEffect(anyWanted, settings.batteryAsked) {
        if (anyWanted && !settings.batteryAsked && dialog == null && !manager.isIgnoringBatteryOptimizations()) dialog = Dialog.Battery
    }
    LaunchedEffect(error) {
        val e = error ?: return@LaunchedEffect
        snackbar.showSnackbar(e)
        manager.clearError()
    }
    LaunchedEffect(Unit) {
        if (settings.checkUpdates) {
            val r = withContext(Dispatchers.IO) { Updates.check(BuildConfig.VERSION_NAME) }
            if (r.newer) dialog = Dialog.Message(context.tr("Update available"), r.message, r.url)
        }
    }

    val visible = sortItems(
        items.filter { filter.matches(it) && (query.isBlank() || it.fileName.contains(query, true) || it.url.contains(query, true)) },
        settings.sortKey, settings.sortAscending,
    )

    // Desktop: File > Export download URLs / settings, batch from text file.
    val exportUrls = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) scope.launch(Dispatchers.IO) {
            runCatching { context.contentResolver.openOutputStream(uri)!!.use { it.write(manager.exportUrls().toByteArray()) } }
                .onFailure { manager.reportError(it.message ?: "Export failed") }
        }
    }
    val importBatch = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch(Dispatchers.IO) {
            val text = runCatching { context.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() } }.getOrNull()
            if (text != null) withContext(Dispatchers.Main) { dialog = Dialog.Batch(text) }
        }
    }

    // Desktop: Tasks > open a Metalink document.
    val importMetalink = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch(Dispatchers.IO) {
            val local = java.io.File(context.cacheDir, "import-${System.currentTimeMillis()}.meta4")
            runCatching { context.contentResolver.openInputStream(uri)!!.use { i -> local.outputStream().use { i.copyTo(it) } } }
            val (n, err) = manager.addMetalink(local.absolutePath, settings.startImmediately, null, null)
            local.delete()
            if (n > 0) withContext(Dispatchers.Main) { onFirstDownload() }
            manager.reportError(if (n > 0) context.tr("Added") + ": $n" else err ?: "Metalink import failed")
        }
    }

    // Folder > Export / Import Settings.
    val exportSettings = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) scope.launch(Dispatchers.IO) {
            runCatching { context.contentResolver.openOutputStream(uri)!!.use { it.write(manager.exportSettings().toByteArray()) } }
                .onSuccess { manager.reportError(context.tr("Settings exported")) }
                .onFailure { manager.reportError(it.message ?: "Export failed") }
        }
    }
    val importSettings = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch(Dispatchers.IO) {
            val text = runCatching { context.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() } }.getOrNull()
            val err = if (text == null) "Could not read the file" else manager.importSettings(text)
            manager.reportError(err ?: context.tr("Settings imported"))
        }
    }
    var menuOpen by remember { mutableStateOf(false) }
    val canResume = selItems.filter { !it.isFinished && !it.wanted }
    val canStop = selItems.filter { it.wanted || it.state.isActive }
    val menuActions = MenuActions(
        addDownload = { dialog = Dialog.Add(clipboardUrl(context) ?: "") },
        createTorrent = { dialog = Dialog.CreateTorrent },
        addBatch = { dialog = Dialog.Batch("") },
        addBatchClipboard = { dialog = Dialog.Batch(clipboardText(context)) },
        addBatchFile = { importBatch.launch(arrayOf("text/*")) },
        addMetalink = { importMetalink.launch(arrayOf("*/*")) },
        exportUrls = if (items.isNotEmpty()) ({ exportUrls.launch("hydrang-urls.txt") }) else null,
        exit = {
            manager.stopAll()
            io.github.giddyargusfish.hydrang.DownloadService.stop(context)
            (context as? android.app.Activity)?.finishAndRemoveTask()
        },
        find = { searching = true },
        remove = if (selItems.isNotEmpty()) ({ dialog = Dialog.Delete(selItems.map { it.id }) }) else null,
        exportSettings = { exportSettings.launch("hydrang-settings.json") },
        importSettings = { importSettings.launch(arrayOf("application/json", "text/*", "*/*")) },
        downloadNow = if (canResume.isNotEmpty()) ({ manager.resume(canResume.map { it.id }) }) else null,
        stopDownload = if (canStop.isNotEmpty()) ({ manager.pause(canStop.map { it.id }) }) else null,
        redownloadCopy = if (selItems.size == 1 && selItems[0].kind != io.github.giddyargusfish.hydrang.JobKind.TORRENT) ({ manager.redownloadAsCopy(selItems[0].id) }) else null,
        pauseAll = if (items.any { it.wanted }) ({ manager.pauseAll() }) else null,
        stopAll = if (items.any { it.wanted } || queues.any { it.running }) ({ manager.stopAll() }) else null,
        deleteCompleted = if (items.any { it.isFinished }) ({
            val n = manager.deleteCompleted()
            scope.launch { snackbar.showSnackbar(context.tr("Removed finished downloads") + ": $n") }
        }) else null,
        scheduler = { navigate(Screen.Scheduler) },
        startQueue = if (queues.any { !it.running }) ({ dialog = Dialog.PickQueue(start = true) }) else null,
        stopQueue = if (queues.any { it.running }) ({ dialog = Dialog.PickQueue(start = false) }) else null,
        speedLimiter = { dialog = Dialog.Speed },
        speedProfiles = { dialog = Dialog.Profiles },
        customizeToolbar = { dialog = Dialog.CustomizeToolbar },
        columns = { dialog = Dialog.Columns },
        homePage = { openUrl(context, "https://github.com/ja7ad/hydra") },
        contribute = { openUrl(context, "https://github.com/${Updates.REPO}") },
        permissions = { navigate(Screen.Permissions) },
        logs = { navigate(Screen.Logs) },
        reportIssue = { openUrl(context, "https://github.com/${Updates.REPO}/issues") },
        options = { navigate(Screen.Settings) },
        about = { navigate(Screen.About) },
    )

    ModalNavigationDrawer(
        drawerState = drawer,
        gesturesEnabled = settings.showCategoriesButton || drawer.isOpen,
        drawerContent = {
            ModalDrawerSheet(drawerContainerColor = LocalHydra.current.surface, modifier = Modifier.widthIn(max = 320.dp)) {
                CategoryTree(items, queues, settings, filter) {
                    filter = it
                    selected = emptySet()
                    scope.launch { drawer.close() }
                }
            }
        },
    ) {
        Scaffold(
            containerColor = LocalHydra.current.chrome,
            snackbarHost = { SnackbarHost(snackbar) },
            bottomBar = { StatusBar(items) },
            topBar = {
                Column(Modifier.background(LocalHydra.current.chrome)) {
                    TopAppBar(
                        colors = TopAppBarDefaults.topAppBarColors(containerColor = LocalHydra.current.chrome),
                        navigationIcon = {
                            Box {
                                IconButton(onClick = { menuOpen = true }) { Icon(Icons.Filled.Menu, tr("Menu")) }
                                MainMenu(menuOpen, { menuOpen = false }, settings, menuActions) { manager.updateSettings(it) }
                            }
                        },
                        title = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Image(painterResource(R.drawable.hydra_logo), contentDescription = null, modifier = Modifier.size(28.dp))
                                Spacer(Modifier.width(8.dp))
                                Column {
                                    Text("HydraNG", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                    Text(filterLabel(filter), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                }
                            }
                        },
                        actions = {
                            if (selected.isNotEmpty()) {
                                Text("${selected.size}", style = MaterialTheme.typography.labelLarge)
                                IconButton(onClick = { selected = emptySet() }) { Icon(Icons.Filled.Close, tr("Clear selection")) }
                            }
                            if (searching) IconButton(onClick = { searching = false; query = "" }) { Icon(Icons.Filled.SearchOff, tr("Close search")) }
                            if (settings.showCategoriesButton) {
                                IconButton(onClick = { scope.launch { drawer.open() } }) { Icon(Icons.Filled.FolderOpen, tr("Categories")) }
                            }
                            IconButton(onClick = { dialog = Dialog.Add(clipboardUrl(context) ?: "") }) { Icon(Icons.Filled.Add, tr("Add Download"), tint = ToolTint.add) }
                        },
                    )
                    Toolbar(
                        manager, settings, queues, items, selItems,
                        onAdd = { dialog = Dialog.Add(clipboardUrl(context) ?: "") },
                        onDelete = { dialog = Dialog.Delete(selItems.map { it.id }) },
                        onSpeed = { dialog = Dialog.Speed },
                        navigate = navigate,
                        onMessage = { scope.launch { snackbar.showSnackbar(it) } },
                    )
                    if (searching) {
                        OutlinedTextField(
                            value = query, onValueChange = { query = it }, singleLine = true,
                            placeholder = { Text(tr("Find by file name or address")) },
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                    Hairline()
                }
            },
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding).background(LocalHydra.current.surface)) {
                if (visible.isEmpty()) {
                    Text(
                        if (items.isEmpty()) tr("No downloads yet. Tap Add URL, or share a link to HydraNG from your browser.") else tr("Nothing in this view."),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.Center).padding(32.dp),
                    )
                } else {
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        val table = when (settings.layout) {
                            LayoutMode.TABLE -> true
                            LayoutMode.LIST -> false
                            LayoutMode.AUTO -> maxWidth >= 600.dp
                        }
                        val onTap: (DownloadItem) -> Unit = { item ->
                            selected = when {
                                selected.size > 1 || (selected.isNotEmpty() && item.id !in selected && selectingMany) -> if (item.id in selected) selected - item.id else selected + item.id
                                selected == setOf(item.id) -> { navigate(Screen.Properties(item.id)); selected }
                                else -> setOf(item.id)
                            }
                        }
                        val onLong: (DownloadItem) -> Unit = { item ->
                            selectingMany = true
                            selected = if (item.id in selected) selected - item.id else selected + item.id
                        }
                        if (selected.isEmpty()) selectingMany = false
                        val actions = RowActions(
                            manager, settings, navigate,
                            onDelete = { dialog = Dialog.Delete(listOf(it)) },
                            onMove = { dialog = Dialog.MoveToQueue(listOf(it)) },
                            onRefresh = { dialog = Dialog.Refresh(it, "") },
                        )
                        if (table) {
                            DownloadTable(visible, selected, settings, manager, onTap, onLong, actions)
                        } else {
                            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                                items(visible, key = { it.id }) { item ->
                                    DownloadRow(item, item.id in selected, settings, onTap, onLong, actions)
                                    Hairline()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    when (val d = dialog) {
        null -> Unit
        is Dialog.Add -> AddUrlDialog(
            manager, d.url, filter, onDismiss = { dialog = null }, onAdded = { onFirstDownload() },
            onImportList = { text ->
                if (text.trimStart().startsWith("{")) {
                    scope.launch {
                        val msg = withContext(Dispatchers.IO) { manager.importList(text) }
                        snackbar.showSnackbar(msg)
                    }
                } else {
                    dialog = Dialog.Batch(text)
                }
            },
        )
        is Dialog.Batch -> BatchDialog(manager, d.text, filter, onDismiss = { dialog = null }, onAdded = { onFirstDownload() })
        is Dialog.Delete -> DeleteDialog(items.filter { it.id in d.ids }, onDismiss = { dialog = null }) { withFiles ->
            manager.remove(d.ids, withFiles)
            selected = selected - d.ids.toSet()
            dialog = null
        }
        is Dialog.MoveToQueue -> MoveToQueueDialog(queues, onDismiss = { dialog = null }) { q ->
            manager.moveToQueue(d.ids, q)
            dialog = null
        }
        Dialog.Speed -> SpeedLimitDialog(manager, settings) { dialog = null }
        Dialog.CreateTorrent -> CreateTorrentDialog(manager) { dialog = null }
        Dialog.Profiles -> SpeedProfilesDialog(manager, settings) { dialog = null }
        Dialog.Battery -> androidx.compose.material3.AlertDialog(
            onDismissRequest = { manager.updateSettings(settings.copy(batteryAsked = true)); dialog = null },
            title = { Text(tr("Keep downloading with the screen off?")) },
            text = { Text(tr("Battery optimisation can pause long downloads and seeding when the phone sleeps. You can turn it off for HydraNG in the system settings: find HydraNG and choose \"Don't optimise\" or \"Unrestricted\".")) },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    manager.updateSettings(settings.copy(batteryAsked = true))
                    dialog = null
                    runCatching {
                        context.startActivity(android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }) { Text(tr("Open settings")) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { manager.updateSettings(settings.copy(batteryAsked = true)); dialog = null }) { Text(tr("Not now")) }
            },
        )
        Dialog.CustomizeToolbar -> CustomizeToolbarDialog(settings, { manager.updateSettings(it) }) { dialog = null }
        Dialog.Columns -> ColumnsDialog(settings, { manager.updateSettings(it) }) { dialog = null }
        is Dialog.PickQueue -> PickQueueDialog(queues.filter { if (d.start) !it.running else it.running }, d.start, onDismiss = { dialog = null }) { q ->
            if (d.start) manager.startQueue(q) else manager.stopQueue(q)
            dialog = null
        }
        is Dialog.Message -> MessageDialog(d.title, d.text, d.url) { dialog = null }
        is Dialog.Refresh -> {
            val item = items.firstOrNull { it.id == d.id }
            if (item != null) {
                RefreshAddressDialog(manager, item, d.url, onDismiss = { dialog = null }) {
                    scope.launch { snackbar.showSnackbar(context.tr("New address accepted; continuing the download")) }
                }
            } else {
                LaunchedEffect(d) { dialog = null }
            }
        }
    }
}

private var selectingMany = false

/** Bottom status line: "N downloading, N queued" and the total rate. */
@Composable
private fun StatusBar(items: List<DownloadItem>) {
    val downloading = items.count { it.state == JobState.DOWNLOADING || it.state == JobState.RESOLVING || it.state == JobState.VERIFYING }
    val queued = items.count { (it.wanted && !it.state.isActive && !it.isFinished) || it.state == JobState.QUEUED || (it.queue != null && !it.isFinished && !it.wanted) }
    val rate = items.sumOf { if (it.state == JobState.DOWNLOADING) it.bytesPerSecond else 0L }
    Column(Modifier.background(LocalHydra.current.chrome).navigationBarsPadding()) {
        Hairline()
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "$downloading " + tr("downloading") + ", $queued " + tr("queued"),
                style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f),
            )
            Text(if (rate > 0) formatBytes(rate) + "/s" else "–", style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun filterLabel(f: Filter): String {
    val base = when (f.group) {
        Group.ALL -> tr("All Downloads")
        Group.UNFINISHED -> tr("Unfinished")
        Group.FINISHED -> tr("Finished")
        Group.QUEUE -> f.queue?.let { tr(it) } ?: tr("Queues")
    }
    return if (f.category != null) "$base › ${tr(f.category)}" else base
}

// ---- toolbar ---------------------------------------------------------------

/** Toolbar buttons (id, label), in their default order. */
val TOOLBAR_TOOLS = listOf(
    "add" to "Add URL", "resume" to "Resume", "stop" to "Stop", "stopall" to "Stop All", "delete" to "Delete",
    "deletecompleted" to "Delete Completed", "options" to "Options", "scheduler" to "Scheduler",
    "startqueue" to "Start Queue", "stopqueue" to "Stop Queue", "speed" to "Speed Limit",
)

private data class Tool(val id: String, val label: String, val icon: ImageVector, val tint: Color, val enabled: Boolean, val onClick: () -> Unit)

@Composable
private fun Toolbar(
    manager: DownloadManager,
    settings: AppSettings,
    queues: List<QueueDef>,
    items: List<DownloadItem>,
    sel: List<DownloadItem>,
    onAdd: () -> Unit,
    onDelete: () -> Unit,
    onSpeed: () -> Unit,
    navigate: (Screen) -> Unit,
    onMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    var queueMenu by remember { mutableStateOf<String?>(null) }
    val canResume = sel.any { !it.isFinished && !it.wanted }
    val canStop = sel.any { it.wanted || it.state.isActive }
    val tools = listOf(
        Tool("add", "Add URL", Icons.Filled.Add, ToolTint.add, true, onAdd),
        Tool("resume", "Resume", Icons.Filled.DownloadForOffline, ToolTint.resume, canResume) { manager.resume(sel.filter { !it.isFinished }.map { it.id }) },
        Tool("stop", "Stop", Icons.Filled.StopCircle, ToolTint.stop, canStop) { manager.pause(sel.map { it.id }) },
        Tool("stopall", "Stop All", Icons.Filled.PanTool, ToolTint.stopAll, items.any { it.wanted } || queues.any { it.running }) { manager.stopAll() },
        Tool("delete", "Delete", Icons.Filled.Delete, ToolTint.delete, sel.isNotEmpty(), onDelete),
        Tool("deletecompleted", "Delete Completed", Icons.Filled.DeleteSweep, ToolTint.deleteCompleted, items.any { it.isFinished }) {
            val n = manager.deleteCompleted()
            onMessage(context.tr("Removed finished downloads") + ": $n")
        },
        Tool("options", "Options", Icons.Filled.Settings, ToolTint.options, true) { navigate(Screen.Settings) },
        Tool("scheduler", "Scheduler", Icons.Filled.AlarmOn, ToolTint.scheduler, true) { navigate(Screen.Scheduler) },
        Tool("startqueue", "Start Queue", Icons.AutoMirrored.Filled.PlaylistPlay, ToolTint.startQueue, queues.any { !it.running }) { queueMenu = "start" },
        Tool("stopqueue", "Stop Queue", Icons.Filled.PlaylistRemove, ToolTint.stopQueue, queues.any { it.running }) { queueMenu = "stop" },
        Tool("speed", "Speed Limit", Icons.Filled.Speed, if (settings.speedLimitOn) ToolTint.speed else ToolTint.stop, true, onSpeed),
    ).filter { it.id !in settings.hiddenTools }
        .sortedBy { t -> settings.toolOrder.indexOf(t.id).let { if (it < 0) 1000 + TOOLBAR_TOOLS.indexOfFirst { p -> p.first == t.id } else it } }

    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp)) {
        tools.forEach { t ->
            Box {
                Column(
                    Modifier.clickable(enabled = t.enabled, onClick = t.onClick).alpha(if (t.enabled) 1f else 0.38f)
                        .padding(horizontal = 8.dp, vertical = 6.dp).widthIn(min = 52.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(t.icon, contentDescription = tr(t.label), tint = t.tint, modifier = Modifier.size(28.dp))
                    if (settings.toolbarLabels) {
                        Text(tr(t.label), style = MaterialTheme.typography.labelSmall, fontSize = 11.sp, maxLines = 1)
                    }
                }
                if ((t.id == "startqueue" && queueMenu == "start") || (t.id == "stopqueue" && queueMenu == "stop")) {
                    DropdownMenu(expanded = true, onDismissRequest = { queueMenu = null }) {
                        queues.filter { if (queueMenu == "start") !it.running else it.running }.forEach { q ->
                            DropdownMenuItem(text = { Text(tr(q.name)) }, onClick = {
                                if (queueMenu == "start") manager.startQueue(q.name) else manager.stopQueue(q.name)
                                queueMenu = null
                            })
                        }
                    }
                }
            }
        }
    }
}

fun openLanguageSettings(context: android.content.Context) {
    val intent = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
        android.content.Intent(android.provider.Settings.ACTION_APP_LOCALE_SETTINGS, android.net.Uri.parse("package:" + context.packageName))
    } else {
        android.content.Intent(android.provider.Settings.ACTION_LOCALE_SETTINGS)
    }
    runCatching { context.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

// ---- categories tree ---------------------------------------------------------

@Composable
private fun CategoryTree(items: List<DownloadItem>, queues: List<QueueDef>, settings: AppSettings, current: Filter, onPick: (Filter) -> Unit) {
    var openUnfinished by remember { mutableStateOf(false) }
    var openFinished by remember { mutableStateOf(false) }
    var openQueues by remember { mutableStateOf(true) }
    val cats = settings.categories.map { it.name }
    Column(Modifier.fillMaxHeight().verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.drawable.hydra_logo), null, Modifier.size(36.dp))
            Spacer(Modifier.width(10.dp))
            Column {
                Text("HydraNG", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(tr("Categories"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        HorizontalDivider(color = LocalHydra.current.grid)
        TreeNode(0, Icons.Filled.Folder, Color(0xFFE2B53E), tr("All Downloads"), items.size, current == Filter(), null) { onPick(Filter()) }
        cats.forEach { c ->
            val (icon, tint) = categoryIcon(c)
            TreeNode(1, icon, tint, tr(c), items.count { it.category == c }, current == Filter(Group.ALL, c), null) { onPick(Filter(Group.ALL, c)) }
        }
        val unfinished = items.filter { !it.isFinished }
        TreeNode(0, Icons.Filled.Downloading, Color(0xFF3A9E3A), tr("Unfinished"), unfinished.size, current == Filter(Group.UNFINISHED), openUnfinished, onToggle = { openUnfinished = !openUnfinished }) { onPick(Filter(Group.UNFINISHED)) }
        if (openUnfinished) cats.forEach { c ->
            val (icon, tint) = categoryIcon(c)
            TreeNode(1, icon, tint, tr(c), unfinished.count { it.category == c }, current == Filter(Group.UNFINISHED, c), null) { onPick(Filter(Group.UNFINISHED, c)) }
        }
        val finished = items.filter { it.isFinished }
        TreeNode(0, Icons.AutoMirrored.Filled.FactCheck, Color(0xFF3B6FD4), tr("Finished"), finished.size, current == Filter(Group.FINISHED), openFinished, onToggle = { openFinished = !openFinished }) { onPick(Filter(Group.FINISHED)) }
        if (openFinished) cats.forEach { c ->
            val (icon, tint) = categoryIcon(c)
            TreeNode(1, icon, tint, tr(c), finished.count { it.category == c }, current == Filter(Group.FINISHED, c), null) { onPick(Filter(Group.FINISHED, c)) }
        }
        TreeNode(0, Icons.Filled.FolderOpen, Color(0xFFE2B53E), tr("Queues"), items.count { it.queue != null }, current == Filter(Group.QUEUE), openQueues, onToggle = { openQueues = !openQueues }) { onPick(Filter(Group.QUEUE)) }
        if (openQueues) queues.forEach { q ->
            TreeNode(
                1, if (q.running) Icons.Filled.PlayCircleOutline else Icons.Filled.Folder, if (q.running) Color(0xFF3A9E3A) else Color(0xFFE2B53E),
                tr(q.name), items.count { it.queue == q.name }, current == Filter(Group.QUEUE, null, q.name), null,
            ) { onPick(Filter(Group.QUEUE, null, q.name)) }
        }
    }
}

@Composable
private fun TreeNode(
    depth: Int,
    icon: ImageVector,
    tint: Color,
    label: String,
    count: Int,
    selected: Boolean,
    expanded: Boolean?,
    onToggle: () -> Unit = {},
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().background(if (selected) LocalHydra.current.selection else Color.Transparent)
            .clickable(onClick = onClick).padding(start = (8 + depth * 22).dp, end = 16.dp, top = 9.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (expanded != null) {
            Icon(if (expanded) Icons.Filled.ExpandMore else Icons.Filled.ChevronRight, null, Modifier.size(20.dp).clickable(onClick = onToggle))
        } else {
            Spacer(Modifier.width(20.dp))
        }
        Icon(icon, null, tint = tint, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (count > 0) Text("$count", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// ---- rows ---------------------------------------------------------------------

/** Per-row context menu (desktop right-click menu). */
class RowActions(
    val manager: DownloadManager,
    val settings: AppSettings,
    val navigate: (Screen) -> Unit,
    val onDelete: (Long) -> Unit,
    val onMove: (Long) -> Unit,
    val onRefresh: (Long) -> Unit = {},
)

@Composable
fun RowMenu(item: DownloadItem, actions: RowActions) {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Filled.MoreVert, tr("Menu")) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            @Composable
            fun mi(label: String, enabled: Boolean = true, action: () -> Unit) =
                DropdownMenuItem(text = { Text(tr(label)) }, enabled = enabled, onClick = { open = false; action() })
            val m = actions.manager
            mi("Open", item.isFinished) { openFile(context, item) }
            mi("Open folder", item.isFinished) { openFolder(context, item, actions.settings.saveTreeUri) }
            mi("Share") { shareFile(context, item) }
            mi("Copy address") { copyText(context, "URL", item.url) }
            if (!item.isFinished) {
                if (item.wanted || item.state.isActive) mi("Stop Download") { m.pause(item.id) } else mi("Resume Download") { m.resume(item.id) }
            }
            if (item.kind == JobKind.HTTP && !item.isFinished) {
                mi(if (item.linkExpired) "Refresh address (link expired)" else "Refresh address") { actions.onRefresh(item.id) }
            }
            mi("Redownload") { m.redownload(item.id) }
            mi("Move to queue") { actions.onMove(item.id) }
            if (item.queue != null) {
                mi("Remove from queue") { m.moveToQueue(listOf(item.id), null) }
                mi("Move up in queue") { m.moveInQueue(item.id, -1) }
                mi("Move down in queue") { m.moveInQueue(item.id, 1) }
            }
            mi("Properties") { actions.navigate(Screen.Properties(item.id)) }
            mi("Delete") { actions.onDelete(item.id) }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DownloadRow(
    item: DownloadItem,
    selected: Boolean,
    settings: AppSettings,
    onTap: (DownloadItem) -> Unit,
    onLong: (DownloadItem) -> Unit,
    actions: RowActions,
) {
    val context = LocalContext.current
    val c = LocalHydra.current
    val (icon, tint) = categoryIcon(item.category)
    Row(
        Modifier.fillMaxWidth().background(if (selected) c.selection else c.surface)
            .combinedClickable(onClick = { onTap(item) }, onLongClick = { onLong(item) })
            .padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(28.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(item.fileName, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val status = statusText(context, item)
            val parts = listOf(sizeText(item), status, etaText(item), rateText(item)).filter { it.isNotBlank() }
            Text(
                parts.joinToString("  ·  "),
                style = MaterialTheme.typography.bodySmall,
                color = if (item.state == JobState.FAILED && !item.wanted) MaterialTheme.colorScheme.error else c.dim,
                maxLines = 1,
            )
            if (!item.isFinished && (item.total > 0 || item.state.isActive)) {
                Spacer(Modifier.height(4.dp))
                if (item.total > 0) {
                    LinearProgressIndicator(progress = { item.fraction }, modifier = Modifier.fillMaxWidth().height(4.dp), color = c.progress, trackColor = c.grid)
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(4.dp), color = c.progress, trackColor = c.grid)
                }
            }
            val last = lastTryText(item)
            val q = item.queue?.let { tr(it) }
            if (last.isNotBlank() || q != null) {
                Text(
                    listOfNotNull(q, if (last.isNotBlank()) tr("Last try") + ": " + last else null).joinToString("  ·  "),
                    style = MaterialTheme.typography.labelSmall, color = c.dim, maxLines = 1,
                )
            }
        }
        RowMenu(item, actions)
    }
}

// ---- table (wide screens / landscape) -------------------------------------------

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DownloadTable(
    visible: List<DownloadItem>,
    selected: Set<Long>,
    settings: AppSettings,
    manager: DownloadManager,
    onTap: (DownloadItem) -> Unit,
    onLong: (DownloadItem) -> Unit,
    actions: RowActions,
) {
    val context = LocalContext.current
    val c = LocalHydra.current
    val cols = settings.columns.mapNotNull { n -> Col.entries.firstOrNull { it.name == n } }.ifEmpty { listOf(Col.NAME) }
    val h = rememberScrollState()
    fun keyOf(col: Col) = when (col) {
        Col.NAME -> SortKey.NAME
        Col.QUEUE -> SortKey.QUEUE
        Col.SIZE -> SortKey.SIZE
        Col.STATUS -> SortKey.STATUS
        Col.TIME_LEFT -> SortKey.TIME_LEFT
        Col.RATE -> SortKey.RATE
        Col.LAST_TRY -> SortKey.LAST_TRY
        Col.DOWNLOADED -> SortKey.SIZE
        Col.TYPE -> SortKey.NAME
        Col.DESCRIPTION -> SortKey.NAME
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.horizontalScroll(h).background(c.surface)) {
            cols.forEach { col ->
                val key = keyOf(col)
                Row(
                    Modifier.width(col.widthDp.dp).clickable {
                        manager.updateSettings(settings.copy(sortKey = key, sortAscending = if (settings.sortKey == key) !settings.sortAscending else true))
                    }.padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(tr(col.label), style = MaterialTheme.typography.labelLarge, maxLines = 1, modifier = Modifier.weight(1f))
                    if (settings.sortKey == key && col != Col.DESCRIPTION) Icon(Icons.Filled.ArrowDropDown, null, Modifier.size(16.dp))
                }
                Box(Modifier.width(1.dp).height(30.dp).background(c.grid))
            }
            Spacer(Modifier.width(48.dp))
        }
        Hairline()
        LazyColumn(Modifier.fillMaxSize()) {
            items(visible, key = { it.id }) { item ->
                Row(
                    Modifier.horizontalScroll(h).background(if (item.id in selected) c.selection else c.surface)
                        .combinedClickable(onClick = { onTap(item) }, onLongClick = { onLong(item) }),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    cols.forEach { col ->
                        Box(Modifier.width(col.widthDp.dp).padding(horizontal = 6.dp, vertical = 8.dp)) {
                            when (col) {
                                Col.NAME -> Row(verticalAlignment = Alignment.CenterVertically) {
                                    val (icon, tint) = categoryIcon(item.category)
                                    Icon(icon, null, tint = tint, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(item.fileName, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                                }
                                Col.QUEUE -> if (item.queue != null) Icon(Icons.Filled.Folder, item.queue, tint = Color(0xFFE2B53E), modifier = Modifier.size(16.dp))
                                Col.SIZE -> Text(sizeText(item), style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                                Col.STATUS -> Column {
                                    Text(statusText(context, item), style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                                    if (!item.isFinished && item.total > 0) LinearProgressIndicator(progress = { item.fraction }, modifier = Modifier.fillMaxWidth().height(3.dp), color = c.progress, trackColor = c.grid)
                                }
                                Col.TIME_LEFT -> Text(etaText(item), style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                                Col.RATE -> Text(rateText(item), style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                                Col.LAST_TRY -> Text(lastTryText(item), style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                                Col.DOWNLOADED -> Text(if (item.downloaded > 0) formatBytes(item.downloaded) else "", style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                                Col.TYPE -> Text(tr(item.kind.label), style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                                Col.DESCRIPTION -> Text(item.meta.description, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        Box(Modifier.width(1.dp).height(36.dp).background(c.grid))
                    }
                    RowMenu(item, actions)
                }
                Hairline()
            }
        }
    }
}

fun clipboardText(context: android.content.Context): String {
    val cm = context.getSystemService(android.content.ClipboardManager::class.java) ?: return ""
    return runCatching { cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString() }.getOrNull() ?: ""
}

fun clipboardUrl(context: android.content.Context): String? {
    val text = clipboardText(context)
    return io.github.giddyargusfish.hydrang.Batch.extractUrls(text).firstOrNull()
        ?: Regex("magnet:\\?[^\\s\"'<>]+", RegexOption.IGNORE_CASE).find(text)?.value
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SubScreen(title: String, onBack: () -> Unit, actions: @Composable () -> Unit = {}, content: @Composable (PaddingValues) -> Unit) {
    Scaffold(
        containerColor = LocalHydra.current.chrome,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = LocalHydra.current.chrome),
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Back")) } },
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                actions = { actions() },
            )
        },
    ) { padding -> Surface(Modifier.fillMaxSize().padding(padding), color = LocalHydra.current.surface) { content(PaddingValues(0.dp)) } }
}

@Suppress("unused")
private fun bytes(b: Long) = formatBytes(b)
