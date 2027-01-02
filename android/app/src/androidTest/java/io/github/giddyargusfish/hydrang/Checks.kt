package io.github.giddyargusfish.hydrang

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.URL
import java.security.MessageDigest

/** Shared helpers. The server is scripts/ci/check_server.py on the runner (10.0.2.2). */
object Checks {
    const val BASE = "http://10.0.2.2:8000"
    val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    fun dir(name: String) = File(context.filesDir, "checks/$name").also { it.mkdirs() }

    fun url(name: String, size: Int, bps: Int = 0, token: String = "a", extra: String = "") =
        "$BASE/data/$name?size=$size&bps=$bps&token=$token$extra"

    fun engine(state: File, maxConnections: Int = 256): Long =
        HydraNative.engineCreate("HydraNG/checks", state.absolutePath, maxConnections, 0)

    fun job(engine: Long, url: String, out: File, connections: Int): Long =
        HydraNative.createJobEx(
            engine, arrayOf(url), out.absolutePath,
            longArrayOf(connections.toLong(), 0, 1, 0, 0, 0, 0, 0),
            arrayOfNulls(6), emptyArray(),
        )

    fun state(engine: Long, job: Long) = JobState.from(HydraNative.jobNumbers(engine, job)[0].toInt())
    fun errorCode(engine: Long, job: Long) = HydraNative.jobNumbers(engine, job)[1].toInt()
    fun downloaded(engine: Long, job: Long) = HydraNative.jobNumbers(engine, job)[2]

    fun waitFor(what: String, seconds: Int = 180, done: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000L
        while (!done()) {
            check(System.currentTimeMillis() < end) { "timed out waiting for $what" }
            Thread.sleep(100)
        }
    }

    fun finish(engine: Long, job: Long, seconds: Int = 240) {
        waitFor("job $job to finish", seconds) { state(engine, job).isTerminal }
        check(state(engine, job) == JobState.COMPLETED) {
            "job ended ${state(engine, job)}: ${HydraNative.jobStrings(engine, job)[3]}"
        }
    }

    /** Same byte pattern as the server: block i is sha256("i"), 32 bytes. */
    fun expectedSha(size: Int): String {
        val out = MessageDigest.getInstance("SHA-256")
        val block = MessageDigest.getInstance("SHA-256")
        var i = 0
        var left = size
        while (left > 0) {
            val b = block.digest((i++).toString().toByteArray())
            out.update(b, 0, minOf(left, b.size))
            left -= b.size
        }
        return out.digest().joinToString("") { "%02x".format(it) }
    }

    fun verify(file: File, size: Int) {
        check(file.length() == size.toLong()) { "size ${file.length()} != $size" }
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { s ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = s.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        check(md.digest().joinToString("") { "%02x".format(it) } == expectedSha(size)) { "content differs" }
    }

    /** Peak simultaneous connections the server saw for [name]. */
    fun peak(name: String) = URL("$BASE/peak/$name").readText().trim().toInt()
    fun expire(token: String) { URL("$BASE/expire/$token").readText() }

    fun shell(command: String) {
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).readBytes() }
    }
}
