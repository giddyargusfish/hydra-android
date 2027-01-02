package io.github.giddyargusfish.hydrang

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.giddyargusfish.hydrang.Checks.downloaded
import io.github.giddyargusfish.hydrang.Checks.state
import io.github.giddyargusfish.hydrang.Checks.waitFor
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private const val MB = 1024 * 1024

/**
 * A half-finished 0.5.0 download must resume after upgrading. The workflow runs
 * [writeHalf] on the 0.5.0 build, installs the new build over it, then [resume].
 */
@RunWith(AndroidJUnit4::class)
class UpgradeChecksTest {
    private val dir get() = Checks.dir("upgrade")

    @Test fun writeHalf() {
        val engine = Checks.engine(File(dir, "state.json"))
        val id = Checks.job(engine, Checks.url("up.bin", 16 * MB, 200_000), File(dir, "up.bin"), 8)
        HydraNative.jobStart(engine, id)
        waitFor("some data") { downloaded(engine, id) > 4 * MB }
        HydraNative.jobPause(engine, id)
        waitFor("pause") { state(engine, id) == JobState.PAUSED }
        HydraNative.engineSnapshot(engine)
        android.util.Log.i("CHECK", "old engine ${HydraNative.version()} kept ${downloaded(engine, id)}")
        HydraNative.engineDestroy(engine)
    }

    @Test fun resume() {
        val engine = Checks.engine(File(dir, "state.json"))
        assertEquals(1, HydraNative.engineRestore(engine))
        val id = HydraNative.listJobs(engine).single()
        val kept = downloaded(engine, id)
        android.util.Log.i("CHECK", "new engine ${HydraNative.version()} restored $kept")
        assertTrue("nothing restored", kept > 4 * MB)
        HydraNative.jobResume(engine, id)
        Checks.finish(engine, id)
        Checks.verify(File(dir, "up.bin"), 16 * MB)
        HydraNative.engineDestroy(engine)
    }
}
