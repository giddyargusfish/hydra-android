package io.github.giddyargusfish.hydrang.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AlarmOn
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderCopy
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PanTool
import androidx.compose.material.icons.filled.PlaylistRemove
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import io.github.giddyargusfish.hydrang.AppSettings
import io.github.giddyargusfish.hydrang.SortKey
import io.github.giddyargusfish.hydrang.ThemeMode
import io.github.giddyargusfish.hydrang.tr

/** What the main menu can do; MainScreen fills it in. Null = greyed out. */
class MenuActions(
    val addDownload: () -> Unit,
    val createTorrent: () -> Unit,
    // Tasks
    val addBatch: () -> Unit,
    val addBatchClipboard: () -> Unit,
    val addBatchFile: () -> Unit,
    val addMetalink: () -> Unit,
    val exportUrls: (() -> Unit)?,
    val exit: () -> Unit,
    // Folder
    val find: () -> Unit,
    val remove: (() -> Unit)?,
    val exportSettings: () -> Unit,
    val importSettings: () -> Unit,
    // Downloads
    val downloadNow: (() -> Unit)?,
    val stopDownload: (() -> Unit)?,
    val redownloadCopy: (() -> Unit)?,
    val pauseAll: (() -> Unit)?,
    val stopAll: (() -> Unit)?,
    val deleteCompleted: (() -> Unit)?,
    val scheduler: () -> Unit,
    val startQueue: (() -> Unit)?,
    val stopQueue: (() -> Unit)?,
    val speedLimiter: () -> Unit,
    val speedProfiles: () -> Unit,
    // View
    val customizeToolbar: () -> Unit,
    val columns: () -> Unit,
    // Help
    val homePage: () -> Unit,
    val contribute: () -> Unit,
    val permissions: () -> Unit,
    val logs: () -> Unit,
    val reportIssue: () -> Unit,
    val options: () -> Unit,
    val about: () -> Unit,
)

private object MenuTint {
    val add = Color(0xFF2EA56B)
    val folder = Color(0xFF9FB4D6)
    val downloads = Color(0xFFE2B53E)
    val view = Color(0xFFD9779B)
    val help = Color(0xFF3D8BEA)
}

/**
 * The main menu, as in HydraNG 0.4.18: Add Download and Create .torrent on
 * top, then collapsible Tasks / Folder / Downloads / View / Help sections
 * (one open at a time), then Options and About. Items that do not apply to
 * the current selection are greyed out.
 */
@Composable
fun MainMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    settings: AppSettings,
    a: MenuActions,
    setSettings: (AppSettings) -> Unit,
) {
    var open by remember { mutableStateOf<String?>(null) }
    var sub by remember { mutableStateOf<String?>(null) }
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = { open = null; sub = null; onDismiss() },
        modifier = Modifier.widthIn(min = 260.dp, max = 320.dp),
    ) {
        fun run(f: (() -> Unit)?) { if (f != null) { open = null; sub = null; onDismiss(); f() } }

        @Composable
        fun Item(label: String, icon: ImageVector, tint: Color, action: (() -> Unit)?, indent: Boolean = false, checked: Boolean = false) {
            Row(
                Modifier.fillMaxWidth().clickable(enabled = action != null) { run(action) }
                    .padding(start = if (indent) 28.dp else 16.dp, end = 16.dp, top = 11.dp, bottom = 11.dp)
                    .alpha(if (action != null) 1f else 0.38f),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(icon, null, tint = tint, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(14.dp))
                Text(tr(label), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                if (checked) Icon(Icons.Filled.Check, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
            }
        }

        @Composable
        fun Section(key: String, label: String, icon: ImageVector, tint: Color, level: Int = 0, body: @Composable () -> Unit) {
            val isOpen = if (level == 0) open == key else sub == key
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 6.dp).clip(MaterialTheme.shapes.large)
                    .background(if (isOpen) MaterialTheme.colorScheme.surfaceContainerHighest else Color.Transparent)
                    .clickable {
                        if (level == 0) { open = if (isOpen) null else key; sub = null } else sub = if (isOpen) null else key
                    }
                    .padding(start = if (level == 0) 10.dp else 22.dp, end = 10.dp, top = 11.dp, bottom = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(icon, null, tint = tint, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(14.dp))
                Text(tr(label), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Icon(if (isOpen) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown, null)
            }
            if (isOpen) Column { body() }
        }

        @Composable
        fun Divider() = HorizontalDivider(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), color = LocalHydra.current.grid)

        Item("Add Download", Icons.Filled.Add, MenuTint.add, a.addDownload)
        Item("Create .torrent", Icons.Filled.Folder, MenuTint.folder, a.createTorrent)
        Divider()
        Section("tasks", "Tasks", Icons.Filled.Add, MenuTint.add) {
            Item("Add Download", Icons.Filled.Add, MenuTint.add, a.addDownload, indent = true)
            Item("Add Batch Download", Icons.Filled.Add, MenuTint.add, a.addBatch, indent = true)
            Item("Add Batch From Clipboard", Icons.Filled.Add, MenuTint.add, a.addBatchClipboard, indent = true)
            Item("Add Batch From Text File", Icons.AutoMirrored.Filled.InsertDriveFile, MenuTint.folder, a.addBatchFile, indent = true)
            Item("Add From Metalink File", Icons.AutoMirrored.Filled.InsertDriveFile, MenuTint.folder, a.addMetalink, indent = true)
            Item("Export Download URLs", Icons.AutoMirrored.Filled.InsertDriveFile, MenuTint.folder, a.exportUrls, indent = true)
            Item("Exit", Icons.Filled.PanTool, MenuTint.view, a.exit, indent = true)
        }
        Section("folder", "Folder", Icons.Filled.Folder, MenuTint.folder) {
            Item("Find", Icons.Filled.Public, MenuTint.help, a.find, indent = true)
            Item("Remove", Icons.Filled.Delete, MenuTint.view, a.remove, indent = true)
            Item("Create .torrent", Icons.Filled.Folder, MenuTint.folder, a.createTorrent, indent = true)
            Item("Export Settings", Icons.AutoMirrored.Filled.InsertDriveFile, Color.White.copy(alpha = 0.9f), a.exportSettings, indent = true)
            Item("Import Settings", Icons.Filled.Sync, MenuTint.add, a.importSettings, indent = true)
        }
        Section("downloads", "Downloads", Icons.Filled.FolderCopy, MenuTint.downloads) {
            Item("Download Now", Icons.Filled.DownloadForOffline, MenuTint.help, a.downloadNow, indent = true)
            Item("Stop Download", Icons.Filled.StopCircle, MenuTint.folder, a.stopDownload, indent = true)
            Item("Redownload As A Copy", Icons.Filled.Refresh, MenuTint.help, a.redownloadCopy, indent = true)
            Divider()
            Item("Pause All", Icons.Filled.PanTool, MenuTint.folder, a.pauseAll, indent = true)
            Item("Stop All", Icons.Filled.PanTool, MenuTint.folder, a.stopAll, indent = true)
            Item("Delete Completed", Icons.Filled.DeleteSweep, MenuTint.view, a.deleteCompleted, indent = true)
            Divider()
            Item("Scheduler", Icons.Filled.AlarmOn, Color(0xFFE5484D), a.scheduler, indent = true)
            Item("Start Queue", Icons.AutoMirrored.Filled.PlaylistPlay, MenuTint.add, a.startQueue, indent = true)
            Item("Stop Queue", Icons.Filled.PlaylistRemove, MenuTint.view, a.stopQueue, indent = true)
            Divider()
            Item("Speed Limiter", Icons.Filled.Speed, MenuTint.add, a.speedLimiter, indent = true)
            Item("Speed Limit Profiles", Icons.Filled.Speed, MenuTint.add, a.speedProfiles, indent = true)
        }
        Section("view", "View", Icons.Filled.Settings, MenuTint.view) {
            Item(
                if (settings.showCategoriesButton) "Hide Categories" else "Show Categories", Icons.Filled.FolderCopy, MenuTint.downloads,
                { setSettings(settings.copy(showCategoriesButton = !settings.showCategoriesButton)) }, indent = true,
            )
            Item(
                if (settings.toolbarLabels) "Hide Toolbar Text" else "Show Toolbar Text", Icons.Filled.Settings, MenuTint.view,
                { setSettings(settings.copy(toolbarLabels = !settings.toolbarLabels)) }, indent = true,
            )
            Item("Customize Toolbar", Icons.Filled.Settings, MenuTint.view, a.customizeToolbar, indent = true)
            Item("Columns", Icons.Filled.FolderCopy, MenuTint.downloads, a.columns, indent = true)
            Section("arrange", "Arrange Files", Icons.Filled.FolderCopy, MenuTint.downloads, level = 1) {
                listOf(
                    Triple("By order of addition", SortKey.ADDED, false),
                    Triple("A-Z", SortKey.NAME, true),
                    Triple("Z-A", SortKey.NAME, false),
                    Triple("Size", SortKey.SIZE, false),
                    Triple("Status", SortKey.STATUS, true),
                    Triple("Time left", SortKey.TIME_LEFT, true),
                    Triple("Transfer rate", SortKey.RATE, false),
                    Triple("Last try", SortKey.LAST_TRY, false),
                    Triple("Queue", SortKey.QUEUE, true),
                ).forEach { (label, key, asc) ->
                    Item(label, Icons.Filled.Check, Color.Transparent, { setSettings(settings.copy(sortKey = key, sortAscending = asc)) }, indent = true, checked = settings.sortKey == key && settings.sortAscending == asc)
                }
            }
            Divider()
            Section("theme", "Theme", Icons.Filled.Settings, MenuTint.view, level = 1) {
                ThemeMode.entries.forEach { m ->
                    Item(m.label, Icons.Filled.Check, Color.Transparent, { setSettings(settings.copy(theme = m)) }, indent = true, checked = settings.theme == m)
                }
            }
            Section("scale", "Scale", Icons.Filled.Settings, MenuTint.view, level = 1) {
                SCALES.forEach { v ->
                    Item("${(v * 100).toInt()}%", Icons.Filled.Check, Color.Transparent, { setSettings(settings.copy(uiScale = v)) }, indent = true, checked = kotlin.math.abs(settings.uiScale - v) < 0.01f)
                }
            }
        }
        Section("help", "Help", Icons.Filled.Info, MenuTint.help) {
            Item("Hydra Home Page", Icons.Filled.Info, MenuTint.help, a.homePage, indent = true)
            Item("Contribute On GitHub", Icons.Filled.Info, MenuTint.help, a.contribute, indent = true)
            Item("Permissions", Icons.Filled.Settings, MenuTint.view, a.permissions, indent = true)
            Item("Logs", Icons.Filled.Info, MenuTint.help, a.logs, indent = true)
            Item("Report An Issue", Icons.Filled.Info, MenuTint.help, a.reportIssue, indent = true)
        }
        Divider()
        Item("Options", Icons.Filled.Settings, MenuTint.view, a.options)
        Item("About HydraNG", Icons.Filled.Info, MenuTint.help, a.about)
    }
}

val SCALES = listOf(0.85f, 0.9f, 1f, 1.1f, 1.2f, 1.3f)
