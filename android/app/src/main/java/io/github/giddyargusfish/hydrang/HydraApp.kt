package io.github.giddyargusfish.hydrang

import android.app.Application
import java.util.Locale

class HydraApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Notifications.createChannels(this)
        // Browser-extension links (opt-in); the settings live in the manager's prefs.
        runCatching {
            val json = getSharedPreferences("hydrang", MODE_PRIVATE).getString("settings", null)
            if (json != null && org.json.JSONObject(json).optBoolean("receiverOn")) ExtensionReceiver.start(this)
        }
    }
}

fun formatBytes(bytes: Long): String {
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

fun formatEta(seconds: Long): String = when {
    seconds <= 0 -> ""
    seconds < 60 -> "${seconds}s left"
    seconds < 3600 -> "${seconds / 60} min left"
    else -> "${seconds / 3600} h ${(seconds % 3600) / 60} min left"
}
