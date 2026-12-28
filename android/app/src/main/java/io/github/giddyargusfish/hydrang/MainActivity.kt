package io.github.giddyargusfish.hydrang

import android.os.Bundle
import android.os.Environment
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

private const val DEFAULT_URL = "https://proof.ovh.net/files/10Mb.dat"

/** Process-wide engine for the spike. M1 moves this into a foreground service. */
object HydraEngine {
    val handle: Long by lazy { HydraNative.engineCreate("HydraNG/0.1.0-spike (Android)") }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // App-specific external storage: a plain filesystem path, which is what
        // hydra's output_path needs, and no storage permission is required.
        val downloadDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
        setContent {
            MaterialTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { padding ->
                    SpikeScreen(downloadDir, Modifier.padding(padding))
                }
            }
        }
    }
}

private data class Progress(
    val downloaded: Long = 0,
    val total: Long = 0,
    val bytesPerSecond: Long = 0,
    val etaSeconds: Long = 0,
    val connections: Long = 0,
)

@Composable
private fun SpikeScreen(downloadDir: File, modifier: Modifier = Modifier) {
    var url by remember { mutableStateOf(DEFAULT_URL) }
    var jobId by remember { mutableStateOf<Long?>(null) }
    var state by remember { mutableStateOf<JobState?>(null) }
    var progress by remember { mutableStateOf(Progress()) }
    var outputFile by remember { mutableStateOf<File?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val version = remember { runCatching { HydraNative.version() }.getOrElse { "load failed: ${it.message}" } }

    // Poll the job while it runs. M1 replaces this with hydra_event_wait -> Flow.
    LaunchedEffect(jobId) {
        val id = jobId ?: return@LaunchedEffect
        while (true) {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val s = JobState.from(HydraNative.jobState(HydraEngine.handle, id))
                    val p = HydraNative.jobProgress(HydraEngine.handle, id)
                    s to Progress(p[0], p[1], p[2], p[3], p[4])
                }
            }
            result.onSuccess { (s, p) ->
                state = s
                progress = p
            }.onFailure {
                error = it.message
            }
            if (result.isFailure || state?.isTerminal == true) break
            delay(250)
        }
    }

    Column(
        modifier = modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("HydraNG", style = MaterialTheme.typography.headlineMedium)
        Text("Engine: libhydra $version", style = MaterialTheme.typography.bodySmall)

        OutlinedTextField(
            value = url,
            onValueChange = { url = it },
            label = { Text("URL") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        val running = jobId != null && state?.isTerminal != true
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = !running && url.isNotBlank(),
                onClick = {
                    error = null
                    state = null
                    progress = Progress()
                    val name = url.substringAfterLast('/').substringBefore('?').ifBlank { "download.bin" }
                    val file = File(downloadDir, name)
                    file.delete()
                    outputFile = file
                    runCatching { HydraNative.download(HydraEngine.handle, url.trim(), file.absolutePath) }
                        .onSuccess { jobId = it }
                        .onFailure { error = it.message }
                },
            ) { Text("Download") }

            OutlinedButton(
                enabled = running,
                onClick = {
                    val id = jobId ?: return@OutlinedButton
                    runCatching { HydraNative.jobCancel(HydraEngine.handle, id) }
                        .onFailure { error = it.message }
                },
            ) { Text("Cancel") }
        }

        if (jobId != null) {
            Text("State: ${state?.label ?: "Starting"}", style = MaterialTheme.typography.titleMedium)
            if (progress.total > 0) {
                LinearProgressIndicator(
                    progress = { (progress.downloaded.toDouble() / progress.total).toFloat().coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else if (running) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            val total = if (progress.total > 0) " of ${formatBytes(progress.total)}" else ""
            Text("${formatBytes(progress.downloaded)}$total")
            if (running) {
                Text("${formatBytes(progress.bytesPerSecond)}/s · ${progress.connections} connections · ETA ${progress.etaSeconds}s")
            }
            if (state == JobState.COMPLETED) {
                outputFile?.let { Text("Saved to ${it.absolutePath} (${formatBytes(it.length())})") }
            }
        }

        error?.let { Text("Error: $it", color = MaterialTheme.colorScheme.error) }
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes / 1024.0
    var i = 0
    while (value >= 1024 && i < units.lastIndex) {
        value /= 1024
        i++
    }
    return String.format(Locale.US, "%.1f %s", value, units[i])
}
