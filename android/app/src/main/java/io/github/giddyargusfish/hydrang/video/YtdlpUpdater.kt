package io.github.giddyargusfish.hydrang.video

import android.content.Context
import io.github.giddyargusfish.hydrang.AppLog
import io.github.giddyargusfish.hydrang.YtdlpChannel
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * yt-dlp self-update with verification. A release is installed only when
 *  1. its SHA2-256SUMS file carries a valid OpenPGP signature by yt-dlp's
 *     release key (bundled in assets/ytdlp/public.key, fingerprint pinned
 *     below), and
 *  2. the downloaded `yt-dlp` program matches the signed SHA-256, and
 *  3. the new program runs and reports the expected version.
 * Otherwise the previous program stays in place. Written for HydraNG; the
 * behaviour (channels, daily auto-update, signed sums) follows what yt-dlp
 * itself does on the desktop.
 */
object YtdlpUpdater {
    const val KEY_FINGERPRINT = "AC0CBBE6848D6A873464AF4E57CF65933B5A7581"
    private const val MAX_PROGRAM = 16L shl 20
    private const val MAX_SMALL = 256L shl 10
    private const val DAY_MS = 24L * 3600 * 1000

    data class Outcome(val updated: Boolean, val version: String?, val message: String)

    private fun prefs(context: Context) = context.getSharedPreferences("hydrang-video", Context.MODE_PRIVATE)

    fun lastCheck(context: Context): Long = prefs(context).getLong("ytdlp_last_check", 0)

    /** Daily automatic check; returns null when it was not due. */
    fun autoUpdateIfDue(context: Context, channel: YtdlpChannel): Outcome? {
        if (System.currentTimeMillis() - lastCheck(context) < DAY_MS) return null
        return runCatching { update(context, channel) }.getOrElse {
            AppLog.w("yt-dlp update check failed: ${it.message}")
            prefs(context).edit().putLong("ytdlp_last_check", System.currentTimeMillis()).apply()
            null
        }
    }

    @Synchronized
    fun update(context: Context, channel: YtdlpChannel, force: Boolean = false): Outcome {
        VideoRuntime.ensureReady(context)
        val current = VideoRuntime.installedVersion(context) ?: VideoRuntime.probeVersion(context)
        val release = JSONObject(fetch("https://api.github.com/repos/${channel.repo}/releases/latest", MAX_SMALL).decodeToString())
        val tag = release.optString("tag_name").trim()
        require(Regex("^\\d{4}\\.\\d{2}\\.\\d{2}(\\.\\d+)?$").matches(tag)) { "Invalid yt-dlp version: $tag" }
        prefs(context).edit().putLong("ytdlp_last_check", System.currentTimeMillis()).apply()
        if (!force && current != null && !newer(tag, current)) {
            return Outcome(false, current, "yt-dlp $current is up to date (${channel.label})")
        }
        val assets = release.optJSONArray("assets") ?: error("Invalid yt-dlp release metadata")
        fun asset(name: String): String {
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name") == name) return a.optString("browser_download_url")
            }
            error("The release has no $name")
        }
        val sums = fetch(asset("SHA2-256SUMS"), MAX_SMALL)
        val sig = fetch(asset("SHA2-256SUMS.sig"), MAX_SMALL)
        val keys = context.assets.open("ytdlp/public.key").use { it.readBytes() }.let { OpenPgp.readKeys(it) }
        require(keys.any { it.fingerprint == KEY_FINGERPRINT }) { "The bundled yt-dlp key is not the pinned one" }
        require(OpenPgp.verify(sums, sig, keys)) { "Invalid yt-dlp signature" }
        val expected = Regex("(?m)^([0-9a-fA-F]{64})[ \\t]+\\*?yt-dlp\\s*$").find(sums.decodeToString())?.groupValues?.get(1)?.lowercase()
            ?: error("The signed checksums do not list yt-dlp")
        val program = fetch(asset("yt-dlp"), MAX_PROGRAM)
        val digest = MessageDigest.getInstance("SHA-256").digest(program).joinToString("") { "%02x".format(it) }
        require(digest == expected) { "Bad yt-dlp download checksum" }
        require(program.size > 4 && program[0] == '#'.code.toByte() && program[1] == '!'.code.toByte()) { "Not a yt-dlp program" }

        val target = VideoRuntime.programFile(context)
        val backup = File(target.parentFile, "yt-dlp.previous")
        val incoming = File(target.parentFile, ".incoming-yt-dlp")
        target.parentFile?.mkdirs()
        incoming.writeBytes(program)
        if (target.exists()) {
            backup.delete()
            target.renameTo(backup)
        }
        if (!incoming.renameTo(target)) {
            backup.renameTo(target)
            error("Could not install the new yt-dlp")
        }
        val now = VideoRuntime.probeVersion(context)
        if (now == null || now != tag) {
            target.delete()
            backup.renameTo(target)
            VideoRuntime.setInstalledVersion(context, current)
            error("The new yt-dlp did not start; kept $current")
        }
        backup.delete()
        prefs(context).edit().putString("ytdlp_channel", channel.name).apply()
        AppLog.i("yt-dlp updated to $tag (${channel.label}, signature and SHA-256 verified)")
        return Outcome(true, tag, "yt-dlp updated to $tag (signature verified)")
    }

    /** "2026.12.22.232701" vs "2026.12.12": numeric, field by field. */
    fun newer(a: String, b: String): Boolean {
        val x = a.split('.').map { it.toLongOrNull() ?: 0 }
        val y = b.split('.').map { it.toLongOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val p = x.getOrElse(i) { 0 }
            val q = y.getOrElse(i) { 0 }
            if (p != q) return p > q
        }
        return false
    }

    private fun fetch(url: String, max: Long): ByteArray {
        var u = url
        repeat(6) {
            val c = URL(u).openConnection() as HttpURLConnection
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "HydraNG-yt-dlp-updater")
            c.setRequestProperty("Accept", if (u.contains("api.github.com")) "application/vnd.github+json" else "*/*")
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location") ?: error("Redirect without a location")
                c.disconnect()
                require(loc.startsWith("https://")) { "Refusing a non-HTTPS redirect" }
                u = loc
                return@repeat
            }
            if (code != 200) {
                c.disconnect()
                error("HTTP $code from ${URL(u).host}")
            }
            c.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    require(total <= max) { "Download too large" }
                    out.write(buf, 0, n)
                }
                return out.toByteArray()
            }
        }
        error("Too many redirects")
    }
}
