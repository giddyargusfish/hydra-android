package io.github.giddyargusfish.hydrang

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.giddyargusfish.hydrang.Checks.waitFor
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private const val MB = 1024 * 1024

/** The app's own download manager across forced idle and a network drop. */
@RunWith(AndroidJUnit4::class)
class BackgroundChecksTest {
    @Test fun idleAndNetworkSwitch() {
        val manager = DownloadManager.get(Checks.context)
        val added = manager.add(
            AddRequest(urls = listOf(Checks.url("bg.bin", 48 * MB, 100_000)), fileName = "bg.bin", connections = 8),
        )
        assertTrue("add: $added", added is AddResult.Added)
        val id = (added as AddResult.Added).id
        fun item() = manager.items.value.first { it.id == id }
        try {
            waitFor("data") { manager.items.value.any { it.id == id && it.downloaded > 2 * MB } }
            Checks.shell("dumpsys battery unplug")
            Checks.shell("input keyevent KEYCODE_SLEEP")
            Checks.shell("dumpsys deviceidle force-idle")
            Thread.sleep(15_000)
            android.util.Log.i("CHECK", "idle: ${item().state} ${item().downloaded}")
            Checks.shell("dumpsys deviceidle unforce")
            Checks.shell("dumpsys battery reset")
            Checks.shell("input keyevent KEYCODE_WAKEUP")
            Checks.shell("svc wifi disable")
            Thread.sleep(8_000)
            android.util.Log.i("CHECK", "wifi off: ${item().state} ${item().downloaded}")
            Checks.shell("svc data disable")
            Thread.sleep(8_000)
            android.util.Log.i("CHECK", "no network: ${item().state} ${item().downloaded}")
            Checks.shell("svc data enable")
            Checks.shell("svc wifi enable")
            waitFor("completion", 300) { item().state == JobState.COMPLETED }
            // Finished files may be moved out of app storage; read whichever copy there is.
            val copy = File(Checks.dir("bg"), "bg.bin")
            manager.openInput(item())!!.use { input -> copy.outputStream().use { input.copyTo(it) } }
            Checks.verify(copy, 48 * MB)
        } finally {
            Checks.shell("dumpsys deviceidle unforce")
            Checks.shell("dumpsys battery reset")
            Checks.shell("svc data enable")
            Checks.shell("svc wifi enable")
            manager.remove(id, true)
        }
    }
}
