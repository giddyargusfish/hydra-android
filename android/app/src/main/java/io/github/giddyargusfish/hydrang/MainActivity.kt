package io.github.giddyargusfish.hydrang

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import io.github.giddyargusfish.hydrang.ui.HydraAppUi
import io.github.giddyargusfish.hydrang.ui.HydraTheme
import io.github.giddyargusfish.hydrang.ui.Incoming
import io.github.giddyargusfish.hydrang.ui.clipboardUrl

class MainActivity : ComponentActivity() {

    companion object {
        /** Long: open the "Refresh address" dialog for this job (from a failure notification). */
        const val EXTRA_REFRESH_JOB = "io.github.giddyargusfish.hydrang.REFRESH_JOB"
    }

    private val incoming = mutableStateOf<Incoming?>(null)
    private var lastClipboardOffer: String? = null

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIntent(intent)
        val manager = runCatching { DownloadManager.get(this) }
        manager.getOrNull()?.let {
            if (it.hasPendingWork()) DownloadService.ensureRunning(this)
            Scheduler.rescheduleAll(this)
        }
        setContent {
            val m = manager.getOrNull()
            if (m == null) {
                HydraTheme(ThemeMode.SYSTEM) {
                    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                        Text("The download engine failed to start: ${manager.exceptionOrNull()?.message}")
                    }
                }
            } else {
                val settings by m.settings.collectAsState()
                HydraTheme(settings.theme, settings.palette, settings.dynamicColor, settings.uiScale) {
                    HydraAppUi(m, incoming, onFirstDownload = ::askForNotifications)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Android 10+ only lets the focused app read the clipboard, so this is
        // the phone's version of the desktop's clipboard monitor.
        if (!hasFocus || incoming.value != null) return
        val m = DownloadManager.peek() ?: return
        if (!m.settings.value.watchClipboard) return
        val url = clipboardUrl(this) ?: return
        if (url == lastClipboardOffer || m.items.value.any { it.url == url }) return
        lastClipboardOffer = url
        incoming.value = Incoming(url = url)
    }

    private fun handleIntent(intent: Intent?) {
        val refresh = intent?.getLongExtra(EXTRA_REFRESH_JOB, -1L) ?: -1L
        if (refresh >= 0) {
            intent?.removeExtra(EXTRA_REFRESH_JOB)
            incoming.value = Incoming(refreshJob = refresh)
            return
        }
        // A .torrent file opened from a file manager or browser download, or shared.
        val stream: Uri? = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data?.takeIf { it.scheme == "content" || it.scheme == "file" }
            Intent.ACTION_SEND -> if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
            else -> null
        }
        if (stream != null) {
            incoming.value = Incoming(torrent = stream)
            return
        }
        // magnet: links from a browser or another app.
        val data = intent?.dataString
        if (intent?.action == Intent.ACTION_VIEW && data != null && data.startsWith("magnet:", true)) {
            incoming.value = Incoming(url = data)
            return
        }
        val text = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        } ?: return
        val urls = Batch.extractUrls(text)
        val magnet = Regex("magnet:\\?[^\\s\"'<>]+", RegexOption.IGNORE_CASE).find(text)?.value
        when {
            magnet != null && urls.isEmpty() -> incoming.value = Incoming(url = magnet)
            urls.size > 1 -> incoming.value = Incoming(batch = text)
            urls.size == 1 -> {
                lastClipboardOffer = urls[0]
                incoming.value = Incoming(url = urls[0])
            }
        }
    }

    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
