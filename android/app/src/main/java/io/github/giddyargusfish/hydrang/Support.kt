package io.github.giddyargusfish.hydrang

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.sin

/** One line of the log viewer. */
data class LogLine(val timeMs: Long, val level: String, val source: String, val message: String) {
    fun format(): String =
        "${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(timeMs))} $level [$source] $message"
}

/** In-memory log: HydraNG's own events plus the engine's log callback. */
object AppLog {
    private const val CAPACITY = 3_000
    private val lines = ArrayDeque<LogLine>()
    private val _flow = MutableStateFlow<List<LogLine>>(emptyList())
    val flow: StateFlow<List<LogLine>> = _flow.asStateFlow()

    fun i(message: String) = add(LogLine(System.currentTimeMillis(), "I", "app", message))
    fun w(message: String) = add(LogLine(System.currentTimeMillis(), "W", "app", message))
    fun e(message: String) = add(LogLine(System.currentTimeMillis(), "E", "app", message))

    @Synchronized
    fun add(line: LogLine) {
        if (lines.size >= CAPACITY) lines.removeFirst()
        lines.addLast(line)
        _flow.value = lines.toList()
        if (line.source == "app") Log.println(if (line.level == "E") Log.ERROR else if (line.level == "W") Log.WARN else Log.INFO, "HydraNG", line.message)
    }

    /** Appends engine lines ("epochMs\tlevel\tmessage"). */
    fun addEngine(raw: Array<String>) {
        if (raw.isEmpty()) return
        synchronized(this) {
            raw.forEach { r ->
                val p = r.split('\t', limit = 3)
                if (p.size == 3) {
                    if (lines.size >= CAPACITY) lines.removeFirst()
                    lines.addLast(LogLine(p[0].toLongOrNull() ?: System.currentTimeMillis(), p[1], "engine", p[2]))
                }
            }
            _flow.value = lines.toList()
        }
    }

    @Synchronized
    fun clear() {
        lines.clear()
        _flow.value = emptyList()
    }

    fun text(): String = flow.value.joinToString("\n") { it.format() }
}

/**
 * Event sounds: a file the user picked (any audio Uri) or a short generated
 * chime. Success rises, failure falls, queue start runs up, queue stop runs
 * down. Playback failures are only logged.
 */
object Sounds {
    private fun notes(event: SoundEvent): List<Pair<Double, Double>> = when (event) {
        SoundEvent.COMPLETE -> listOf(659.25 to 0.09, 880.0 to 0.16)
        SoundEvent.FAILED -> listOf(392.0 to 0.12, 261.63 to 0.22)
        SoundEvent.QUEUE_START -> listOf(523.25 to 0.07, 659.25 to 0.07, 783.99 to 0.12)
        SoundEvent.QUEUE_STOP -> listOf(783.99 to 0.07, 659.25 to 0.07, 523.25 to 0.12)
    }

    fun play(context: Context, settings: AppSettings, event: SoundEvent) {
        if (!settings.soundsOn) return
        val custom = settings.sounds[event.name]
        Thread {
            try {
                if (!custom.isNullOrBlank()) playUri(context, Uri.parse(custom)) else chime(notes(event))
            } catch (t: Throwable) {
                AppLog.w("sound for ${event.label} failed: ${t.message}")
            }
        }.apply { isDaemon = true }.start()
    }

    private fun playUri(context: Context, uri: Uri) {
        val mp = MediaPlayer()
        mp.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT).build())
        mp.setDataSource(context, uri)
        mp.setOnCompletionListener { it.release() }
        mp.setOnErrorListener { p, _, _ -> p.release(); true }
        mp.prepare()
        mp.start()
    }

    private fun chime(notes: List<Pair<Double, Double>>) {
        val rate = 44_100
        val samples = ArrayList<Short>()
        for ((freq, dur) in notes) {
            val n = (rate * dur).toInt()
            for (i in 0 until n) {
                val t = i.toDouble() / rate
                // Short attack, exponential-ish decay so notes don't click.
                val env = minOf(1.0, i / (rate * 0.005)) * (1.0 - i.toDouble() / n)
                val v = sin(2 * PI * freq * t) * 0.6 + sin(4 * PI * freq * t) * 0.15
                samples.add((v * env * 0.35 * Short.MAX_VALUE).toInt().toShort())
            }
        }
        val data = samples.toShortArray()
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(data.size * 2)
            .build()
        track.write(data, 0, data.size)
        track.play()
        Thread.sleep((data.size * 1000L / rate) + 100)
        track.release()
    }
}

/** Local file hashing and remote checksum lookup. */
object Checksums {
    fun hash(input: InputStream, algo: ChecksumAlgo, onProgress: (Long) -> Unit = {}): String {
        val md = MessageDigest.getInstance(algo.javaName ?: error("${algo.label} can't be computed on the phone"))
        val buf = ByteArray(1 shl 16)
        var total = 0L
        input.use { s ->
            while (true) {
                val n = s.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
                total += n
                onProgress(total)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Looks for a digest the server publishes beside the file: `<url>.sha256`,
     * `.sha512`, `.sha1`, `.md5`, then SHA256SUMS / SHA512SUMS / checksums.txt
     * in the same folder. Returns (algorithm, hex) or null. Blocking.
     */
    fun lookupRemote(url: String, fileName: String): Pair<ChecksumAlgo, String>? {
        val base = url.substringBefore('#').substringBefore('?')
        val dir = base.substringBeforeLast('/') + "/"
        val sidecars = listOf(
            ".sha256" to ChecksumAlgo.SHA256, ".sha512" to ChecksumAlgo.SHA512,
            ".sha1" to ChecksumAlgo.SHA1, ".md5" to ChecksumAlgo.MD5,
        )
        for ((suffix, algo) in sidecars) {
            val text = fetchSmall(base + suffix) ?: continue
            val hex = Regex("\\b[0-9a-fA-F]{${algo.hexLen}}\\b").find(text)?.value ?: continue
            return algo to hex.lowercase()
        }
        for (list in listOf("SHA256SUMS", "SHA256SUMS.txt", "sha256sums.txt", "SHA512SUMS", "checksums.txt", "CHECKSUMS")) {
            val text = fetchSmall(dir + list) ?: continue
            for (line in text.lines()) {
                val l = line.trim()
                if (!l.endsWith(fileName)) continue
                val hex = l.split(Regex("\\s+")).firstOrNull() ?: continue
                val algo = ChecksumAlgo.guess(hex)
                if (algo != ChecksumAlgo.NONE && hex.all { it.isLetterOrDigit() }) return algo to hex.lowercase()
            }
        }
        return null
    }

    private fun fetchSmall(url: String): String? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8_000
        c.readTimeout = 8_000
        c.instanceFollowRedirects = true
        if (c.responseCode !in 200..299 || c.contentLengthLong > 1_000_000) {
            c.disconnect(); null
        } else {
            c.inputStream.use { s -> String(s.readNBytesCompat(1_000_000)) }.also { c.disconnect() }
        }
    } catch (_: Throwable) {
        null
    }
}

private fun InputStream.readNBytesCompat(max: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (out.size() < max) {
        val n = read(buf, 0, minOf(buf.size, max - out.size()))
        if (n < 0) break
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}

/** Batch add: URL extraction from text and [a-z] / [001-120] pattern expansion. */
object Batch {
    private val urlRegex = Regex("(https?|ftp)://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)

    fun extractUrls(text: String): List<String> =
        urlRegex.findAll(text).map { it.value.trimEnd('.', ',', ')', ';') }.distinct().toList()

    /** Expands the first [x-y] range in [pattern]; numbers keep their zero padding. Capped at 10 000. */
    fun expand(pattern: String): List<String> {
        val m = Regex("\\[([0-9]+)-([0-9]+)]|\\[([a-zA-Z])-([a-zA-Z])]").find(pattern) ?: return listOf(pattern)
        val before = pattern.substring(0, m.range.first)
        val after = pattern.substring(m.range.last + 1)
        val out = ArrayList<String>()
        if (m.groupValues[1].isNotEmpty()) {
            val a = m.groupValues[1]
            val b = m.groupValues[2]
            val from = a.toLongOrNull() ?: return listOf(pattern)
            val to = b.toLongOrNull() ?: return listOf(pattern)
            val width = if (a.startsWith("0") || b.startsWith("0")) maxOf(a.length, b.length) else 0
            val range = if (from <= to) from..to else (to..from).reversed()
            for (n in range) {
                if (out.size >= 10_000) break
                out += before + (if (width > 0) n.toString().padStart(width, '0') else n.toString()) + after
            }
        } else {
            val a = m.groupValues[3][0]
            val b = m.groupValues[4][0]
            val range = if (a <= b) a..b else (b..a).reversed()
            for (c in range) out += before + c + after
        }
        return out.flatMap { expand(it) }.take(10_000)
    }
}

/** GitHub release check for the fork (Android's stand-in for the desktop updater). */
object Updates {
    const val REPO = "giddyargusfish/hydra-android"

    data class Result(val latestTag: String?, val url: String?, val newer: Boolean, val message: String)

    /** Blocking. */
    fun check(currentVersion: String): Result = try {
        val c = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.connectTimeout = 10_000
        c.readTimeout = 10_000
        when (val code = c.responseCode) {
            404 -> Result(null, null, false, "No HydraNG release has been published yet.")
            in 200..299 -> {
                val o = JSONObject(c.inputStream.bufferedReader().readText())
                val tag = o.optString("tag_name")
                val newer = compare(tag.trimStart('v', 'V'), currentVersion) > 0
                Result(tag, o.optString("html_url"), newer, if (newer) "HydraNG $tag is available." else "HydraNG is up to date.")
            }
            else -> Result(null, null, false, "GitHub answered HTTP $code.")
        }
    } catch (t: Throwable) {
        Result(null, null, false, "Could not reach GitHub: ${t.message}")
    }

    private fun compare(a: String, b: String): Int {
        val x = a.split('.', '-').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.', '-').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return 0
    }
}
