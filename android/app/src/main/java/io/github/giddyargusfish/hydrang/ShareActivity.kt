// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 HydraNG contributors

package io.github.giddyargusfish.hydrang

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import io.github.giddyargusfish.hydrang.ui.AddUrlDialog
import io.github.giddyargusfish.hydrang.ui.BatchDialog
import io.github.giddyargusfish.hydrang.ui.Filter
import io.github.giddyargusfish.hydrang.ui.HydraTheme
import io.github.giddyargusfish.hydrang.ui.RefreshAddressDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A shared link opens the Add dialog over the app it was shared from, instead
 * of switching to HydraNG.
 */
class ShareActivity : ComponentActivity() {

    private var askingPermission = false
    private var importing = false

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { finish() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val shared = SharedText.parse(intent?.getCharSequenceExtra(Intent.EXTRA_TEXT))
        if (shared == SharedText.None) {
            // A .torrent file can arrive labelled as text: the main screen opens those.
            if (intent?.hasExtra(Intent.EXTRA_STREAM) == true) {
                startActivity(Intent(intent).setClass(this, MainActivity::class.java).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            } else {
                Toast.makeText(this, tr("No download link in the shared text"), Toast.LENGTH_LONG).show()
            }
            finish()
            return
        }
        val manager = runCatching { DownloadManager.get(this) }.getOrNull()
        if (manager == null) {
            // The main screen says why the engine did not start.
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }
        setContent {
            val settings by manager.settings.collectAsState()
            HydraTheme(settings.theme, settings.palette, settings.dynamicColor, settings.uiScale) {
                val batch = remember { mutableStateOf((shared as? SharedText.Many)?.text) }
                // A fresh link for a download whose link expired replaces its address
                // rather than adding the same file a second time.
                val expired = remember {
                    (shared as? SharedText.Single)?.let { s ->
                        val name = manager.suggestedName(s.url)
                        manager.items.value.firstOrNull { it.linkExpired && it.fileName.equals(name, true) }
                    }
                }
                val refreshing = remember { mutableStateOf(expired != null) }
                val list = batch.value
                when {
                    list != null -> BatchDialog(manager, list, Filter(), onDismiss = ::close, onAdded = ::added)
                    expired != null && refreshing.value ->
                        RefreshAddressDialog(manager, expired, (shared as SharedText.Single).url, onDismiss = ::close) {}
                    else -> AddUrlDialog(
                        manager, (shared as SharedText.Single).url, Filter(),
                        // Import List dismisses first and hands over the list right after,
                        // so look again once both have run.
                        onDismiss = { window.decorView.post { if (batch.value == null && !importing) close() } },
                        onAdded = ::added,
                        onImportList = { text ->
                            if (text.trimStart().startsWith("{")) importExported(manager, text) else batch.value = text
                        },
                    )
                }
            }
        }
    }

    /** A list exported by HydraNG, picked through Import List. */
    private fun importExported(manager: DownloadManager, text: String) {
        importing = true
        lifecycleScope.launch {
            val message = withContext(Dispatchers.IO) { manager.importList(text) }
            Toast.makeText(this@ShareActivity, message, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun added() {
        if (askingPermission) return
        Toast.makeText(this, tr("Added to HydraNG"), Toast.LENGTH_SHORT).show()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            askingPermission = true
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun close() {
        if (!askingPermission) finish()
    }
}
