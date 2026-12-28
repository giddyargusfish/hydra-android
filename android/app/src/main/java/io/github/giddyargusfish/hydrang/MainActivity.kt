package io.github.giddyargusfish.hydrang

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private val sharedUrl = mutableStateOf<String?>(null)

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIntent(intent)
        val manager = runCatching { DownloadManager.get(this) }
        manager.getOrNull()?.let { if (it.hasPendingWork()) DownloadService.ensureRunning(this) }
        setContent {
            HydraTheme {
                val m = manager.getOrNull()
                if (m == null) {
                    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                        Text("The download engine failed to start: ${manager.exceptionOrNull()?.message}")
                    }
                } else {
                    ManagerScreen(m, sharedUrl, onFirstDownload = ::askForNotifications)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val text = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        } ?: return
        extractUrl(text)?.let { sharedUrl.value = it }
    }

    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

private fun extractUrl(text: String): String? =
    Regex("(https?|ftp)://\\S+", RegexOption.IGNORE_CASE).find(text)?.value?.trimEnd('.', ',', ')', '"', '\'')

@Composable
private fun HydraTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ManagerScreen(manager: DownloadManager, sharedUrl: MutableState<String?>, onFirstDownload: () -> Unit) {
    val items by manager.items.collectAsState()
    val settings by manager.settings.collectAsState()
    var showAdd by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    val context = LocalContext.current

    val incoming = sharedUrl.value
    LaunchedEffect(incoming) { if (incoming != null) showAdd = true }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("HydraNG") },
                actions = {
                    IconButton(onClick = { showSettings = true }) {
                        Icon(Icons.Filled.Settings, contentDescription = "Settings")
                    }
                },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { showAdd = true },
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text("Add") },
            )
        },
    ) { padding ->
        if (items.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(padding).padding(32.dp), contentAlignment = Alignment.Center) {
                Text(
                    "No downloads yet.\n\nTap Add and paste a link, or share a link to HydraNG from your browser.",
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 12.dp,
                    end = 12.dp,
                    top = padding.calculateTopPadding() + 8.dp,
                    bottom = padding.calculateBottomPadding() + 96.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(items, key = { it.id }) { item ->
                    DownloadCard(item, settings, manager, context)
                }
            }
        }
    }

    if (showAdd) {
        AddDialog(
            initialUrl = incoming ?: clipboardUrl(context) ?: "",
            onDismiss = {
                showAdd = false
                sharedUrl.value = null
            },
            onAdd = { url, name ->
                val error = manager.add(url, name)
                if (error == null) {
                    showAdd = false
                    sharedUrl.value = null
                    onFirstDownload()
                }
                error
            },
        )
    }

    if (showSettings) {
        SettingsDialog(settings, manager.engineVersion, onChange = manager::updateSettings, onDismiss = { showSettings = false })
    }
}

private fun clipboardUrl(context: Context): String? {
    val cm = context.getSystemService(ClipboardManager::class.java) ?: return null
    val text = runCatching { cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString() }.getOrNull() ?: return null
    return extractUrl(text)
}

@Composable
private fun DownloadCard(item: DownloadItem, settings: Settings, manager: DownloadManager, context: Context) {
    var confirmDelete by remember { mutableStateOf(false) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(item.fileName, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(statusLine(item, settings), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

            val showBar = item.state != JobState.COMPLETED && item.state != JobState.CANCELLED
            if (showBar && item.total > 0) {
                LinearProgressIndicator(progress = { item.fraction }, modifier = Modifier.fillMaxWidth())
            } else if (item.state.isActive || item.saving) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                when {
                    item.state == JobState.COMPLETED -> {
                        if (!item.saving) TextButton(onClick = { openFile(context, item) }) { Text("Open") }
                        TextButton(onClick = { confirmDelete = true }) { Text("Remove") }
                    }
                    item.wanted -> {
                        TextButton(onClick = { manager.pause(item.id) }) { Text("Pause") }
                        TextButton(onClick = { confirmDelete = true }) { Text("Delete") }
                    }
                    item.state == JobState.FAILED || item.state == JobState.CANCELLED -> {
                        TextButton(onClick = { manager.resume(item.id) }) { Text("Retry") }
                        TextButton(onClick = { confirmDelete = true }) { Text("Delete") }
                    }
                    else -> {
                        TextButton(onClick = { manager.resume(item.id) }) { Text("Resume") }
                        TextButton(onClick = { confirmDelete = true }) { Text("Delete") }
                    }
                }
            }
        }
    }

    if (confirmDelete) {
        val finished = item.state == JobState.COMPLETED
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(if (finished) "Remove download?" else "Delete download?") },
            text = {
                Text(
                    if (finished) "Remove ${item.fileName} from the list, or delete the file as well?"
                    else "Stop ${item.fileName} and delete what was downloaded so far?",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    manager.remove(item.id, deleteFile = true)
                }) { Text("Delete file") }
            },
            dismissButton = {
                Row {
                    if (finished) {
                        TextButton(onClick = {
                            confirmDelete = false
                            manager.remove(item.id, deleteFile = false)
                        }) { Text("Keep file") }
                    }
                    TextButton(onClick = { confirmDelete = false }) { Text("Cancel") }
                }
            },
        )
    }
}

private fun statusLine(item: DownloadItem, settings: Settings): String {
    val sizes = if (item.total > 0) "${formatBytes(item.downloaded)} of ${formatBytes(item.total)}" else formatBytes(item.downloaded)
    return when {
        item.saving -> "Saving to Downloads…"
        item.state == JobState.COMPLETED ->
            if (item.savedUri != null) "In Downloads/HydraNG · ${formatBytes(item.total.coerceAtLeast(item.downloaded))}"
            else "In HydraNG's storage · ${formatBytes(item.total.coerceAtLeast(item.downloaded))}"
        item.waitingForNetwork -> (if (settings.wifiOnly) "Waiting for Wi-Fi" else "Waiting for network") + " · $sizes"
        item.state == JobState.DOWNLOADING -> listOf(sizes, "${formatBytes(item.bytesPerSecond)}/s", formatEta(item.etaSeconds))
            .filter { it.isNotBlank() }.joinToString(" · ")
        item.state == JobState.FAILED && item.wanted -> "Connection lost, retrying · $sizes"
        item.state == JobState.FAILED -> "Failed: ${item.errorMessage.ifBlank { "unknown error" }}"
        item.state == JobState.PAUSED && item.wanted -> "Resuming · $sizes"
        item.state == JobState.PAUSED -> "Paused · $sizes"
        item.state == JobState.CANCELLED -> "Stopped · $sizes"
        else -> "${item.state.label} · $sizes"
    }
}

private fun openFile(context: Context, item: DownloadItem) {
    val uri: Uri = item.savedUri?.let(Uri::parse)
        ?: runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.files", File(item.outputPath))
        }.getOrElse {
            Toast.makeText(context, "The file is no longer there", Toast.LENGTH_SHORT).show()
            return
        }
    val ext = item.fileName.substringAfterLast('.', "").lowercase()
    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
    val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(Intent.createChooser(intent, "Open with"))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "No app can open this file", Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun AddDialog(initialUrl: String, onDismiss: () -> Unit, onAdd: (String, String?) -> String?) {
    var url by remember(initialUrl) { mutableStateOf(initialUrl) }
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New download") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it; error = null },
                    label = { Text("Link") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("File name (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = url.isNotBlank(), onClick = { error = onAdd(url, name.ifBlank { null }) }) { Text("Download") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun SettingsDialog(settings: Settings, engineVersion: String, onChange: (Settings) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Settings") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Wi-Fi only", style = MaterialTheme.typography.titleSmall)
                        Text("Pause on mobile data and resume on Wi-Fi", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(checked = settings.wifiOnly, onCheckedChange = { onChange(settings.copy(wifiOnly = it)) })
                }
                Text("Downloads at once: ${settings.maxDownloads}", style = MaterialTheme.typography.titleSmall)
                Slider(
                    value = settings.maxDownloads.toFloat(),
                    onValueChange = { onChange(settings.copy(maxDownloads = it.roundToInt().coerceIn(1, 5))) },
                    valueRange = 1f..5f,
                    steps = 3,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "HydraNG ${BuildConfig.VERSION_NAME} · engine libhydra $engineVersion",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}
