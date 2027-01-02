package io.github.giddyargusfish.hydrang

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.giddyargusfish.hydrang.Checks.downloaded
import io.github.giddyargusfish.hydrang.Checks.finish
import io.github.giddyargusfish.hydrang.Checks.state
import io.github.giddyargusfish.hydrang.Checks.verify
import io.github.giddyargusfish.hydrang.Checks.waitFor
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

private const val MB = 1024 * 1024

/** The HydraNG 0.6.0 device matrix, engine level, through the real JNI library. */
@RunWith(AndroidJUnit4::class)
class EngineChecksTest {
    private lateinit var dir: File
    private var engine = 0L

    @Before fun start() {
        dir = Checks.dir("engine-${System.nanoTime()}")
        engine = Checks.engine(File(dir, "state.json"))
    }

    @After fun stop() {
        if (engine != 0L) HydraNative.engineDestroy(engine)
        dir.deleteRecursively()
    }

    private fun run(name: String, size: Int, bps: Int, connections: Int, extra: String = ""): Pair<Long, File> {
        val out = File(dir, name)
        val id = Checks.job(engine, Checks.url(name, size, bps, extra = extra), out, connections)
        HydraNative.jobStart(engine, id)
        return id to out
    }

    @Test fun sixteenConnections() {
        val (id, out) = run("c16.bin", 32 * MB, 200_000, 16)
        finish(engine, id)
        verify(out, 32 * MB)
        val peak = Checks.peak("c16.bin")
        android.util.Log.i("CHECK", "peak16=$peak")
        assertTrue("peak $peak", peak >= 16)
    }

    @Test fun ceiling256() {
        val (id, out) = run("c256.bin", 64 * MB, 20_000, 256)
        var reported = 0L
        waitFor("job $id to finish", 400) {
            reported = maxOf(reported, HydraNative.jobNumbers(engine, id)[6])
            state(engine, id).isTerminal
        }
        finish(engine, id)
        verify(out, 64 * MB)
        val peak = Checks.peak("c256.bin")
        android.util.Log.i("CHECK", "peak256 server=$peak engine=$reported")
        assertTrue("engine reported $reported", reported <= 256)
        assertTrue("server peak $peak", peak in 17..256)
    }

    @Test fun pauseAndResume() {
        val (id, out) = run("pause.bin", 16 * MB, 200_000, 8)
        waitFor("some data") { downloaded(engine, id) > 3 * MB }
        HydraNative.jobPause(engine, id)
        waitFor("pause") { state(engine, id) == JobState.PAUSED }
        val held = downloaded(engine, id)
        Thread.sleep(2000)
        assertEquals(held, downloaded(engine, id))
        HydraNative.jobResume(engine, id)
        finish(engine, id)
        verify(out, 16 * MB)
    }

    @Test fun expiredLinkTakesNewAddress() {
        val out = File(dir, "exp.bin")
        val id = Checks.job(engine, Checks.url("exp.bin", 16 * MB, 100_000, token = "x"), out, 8)
        HydraNative.jobStart(engine, id)
        waitFor("some data") { downloaded(engine, id) > 2 * MB }
        Checks.expire("x")
        waitFor("failure", 240) { state(engine, id).isTerminal }
        assertEquals(JobState.FAILED, state(engine, id))
        assertEquals(EngineError.LINK_EXPIRED, Checks.errorCode(engine, id))
        val kept = downloaded(engine, id)
        assertTrue(kept > 0)
        // A different file must be refused.
        val wrong = runCatching { HydraNative.jobSetUrl(engine, id, Checks.url("other.bin", 8 * MB, token = "b")) }
        assertTrue("different file accepted", wrong.isFailure)
        HydraNative.jobSetUrl(engine, id, Checks.url("exp.bin", 16 * MB, token = "b"))
        HydraNative.jobStart(engine, id)
        finish(engine, id)
        verify(out, 16 * MB)
    }

    @Test fun serverWithoutRanges() {
        val (id, out) = run("norange.bin", 8 * MB, 0, 16, "&norange=1")
        finish(engine, id)
        verify(out, 8 * MB)
    }

    @Test fun cancelWhileQueued() {
        HydraNative.setMaxJobs(engine, 1)
        val (first, out) = run("q1.bin", 8 * MB, 200_000, 4)
        val (second, _) = run("q2.bin", 8 * MB, 200_000, 4)
        waitFor("queued") { state(engine, second) == JobState.QUEUED }
        HydraNative.jobCancel(engine, second, true)
        waitFor("cancel") { state(engine, second) == JobState.CANCELLED }
        finish(engine, first)
        verify(out, 8 * MB)
        assertEquals(JobState.CANCELLED, state(engine, second))
        assertEquals(0, Checks.peak("q2.bin"))
    }

    @Test fun survivesEngineRestart() {
        val (id, out) = run("restart.bin", 16 * MB, 200_000, 8)
        waitFor("some data") { downloaded(engine, id) > 3 * MB }
        HydraNative.jobPause(engine, id)
        waitFor("pause") { state(engine, id) == JobState.PAUSED }
        HydraNative.engineSnapshot(engine)
        HydraNative.engineDestroy(engine)
        engine = Checks.engine(File(dir, "state.json"))
        assertEquals(1, HydraNative.engineRestore(engine))
        val restored = HydraNative.listJobs(engine).single()
        assertTrue(downloaded(engine, restored) > 0)
        HydraNative.jobResume(engine, restored)
        finish(engine, restored)
        verify(out, 16 * MB)
    }
}
