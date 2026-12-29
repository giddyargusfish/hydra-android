package io.github.giddyargusfish.hydrang.video

import android.content.Context
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import io.github.giddyargusfish.hydrang.AppLog
import io.github.giddyargusfish.hydrang.AppSettings
import io.github.giddyargusfish.hydrang.ProxyType
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder

/** One downloadable rendition, as yt-dlp lists it. */
data class VideoFormat(
    val id: String,
    val ext: String,
    val height: Int,
    val fps: Double,
    val vcodec: String,
    val acodec: String,
    val size: Long,
    val tbr: Double,
    val note: String,
) {
    val hasVideo get() = vcodec.isNotEmpty() && vcodec != "none"
    val hasAudio get() = acodec.isNotEmpty() && acodec != "none"
    fun label(): String = buildString {
        if (hasVideo) append(if (height > 0) "${height}p" else "video") else append("audio")
        if (fps > 30.5) append(fps.toInt())
        append(" · ").append(ext)
        if (hasVideo) append(" · ").append(vcodec.substringBefore('.'))
        if (hasAudio && !hasVideo) append(" · ").append(acodec.substringBefore('.'))
        if (note.isNotBlank()) append(" · ").append(note)
    }
}

/** What yt-dlp knows about a link before downloading it. */
data class VideoMeta(
    val url: String,
    val title: String,
    val uploader: String,
    val durationSec: Long,
    val thumbnail: String,
    val extractor: String,
    val formats: List<VideoFormat>,
    val subtitles: List<String>,
    val autoCaptions: List<String>,
    val playlistCount: Int,
) {
    val isPlaylist get() = playlistCount > 0
    val heights: List<Int> get() = formats.filter { it.hasVideo && it.height > 0 }.map { it.height }.distinct().sortedDescending()
}

/**
 * HydraNG's handle on the embedded yt-dlp: CPython, yt-dlp, ffmpeg and the
 * QuickJS runtime yt-dlp uses for YouTube's JavaScript challenges, all from
 * the youtubedl-android library (GPL-3.0). Initialising unpacks Python on
 * first use, so it happens lazily on a background thread.
 */
object VideoRuntime {
    @Volatile private var ready = false
    @Volatile var initError: String? = null
        private set

    @Synchronized
    fun ensureReady(context: Context) {
        if (ready) return
        try {
            YoutubeDL.getInstance().init(context.applicationContext)
            FFmpeg.getInstance().init(context.applicationContext)
            ready = true
            initError = null
            AppLog.i("video runtime ready (yt-dlp ${installedVersion(context) ?: "bundled"})")
        } catch (t: Throwable) {
            initError = t.message ?: t.javaClass.simpleName
            AppLog.e("video runtime failed to start: $initError")
            throw t
        }
    }

    val isReady get() = ready

    /** The yt-dlp program file the library runs. */
    fun programFile(context: Context): File =
        File(File(File(context.noBackupFilesDir, YoutubeDL.baseName), YoutubeDL.ytdlpDirName), YoutubeDL.ytdlpBin)

    private fun prefs(context: Context) = context.getSharedPreferences("hydrang-video", Context.MODE_PRIVATE)

    fun installedVersion(context: Context): String? = prefs(context).getString("ytdlp_version", null)

    fun setInstalledVersion(context: Context, version: String?) {
        prefs(context).edit().putString("ytdlp_version", version).apply()
    }

    /** Runs `yt-dlp --version`. */
    fun probeVersion(context: Context): String? = runCatching {
        ensureReady(context)
        val r = YoutubeDL.getInstance().execute(YoutubeDLRequest(emptyList<String>()).addOption("--version"), null, null)
        r.out.trim().lines().lastOrNull()?.trim()?.takeIf { Regex("^\\d{4}\\.\\d{2}\\.\\d{2}.*").matches(it) }
    }.getOrNull()?.also { setInstalledVersion(context, it) }

    /** Options every yt-dlp call gets from the app settings (proxy, user agent). */
    fun commonOptions(req: YoutubeDLRequest, s: AppSettings) {
        req.addOption("--ignore-config")
        req.addOption("--no-plugin-dirs")
        req.addOption("--socket-timeout", "30")
        if (s.userAgent.isNotBlank()) req.addOption("--user-agent", s.userAgent.trim())
        if (s.proxyType != ProxyType.NONE && s.proxyHost.isNotBlank()) {
            val scheme = when (s.proxyType) {
                ProxyType.HTTP -> "http"
                ProxyType.SOCKS4 -> "socks4"
                ProxyType.SOCKS4A -> "socks4a"
                else -> "socks5"
            }
            val auth = if (s.proxyUser.isNotBlank()) {
                URLEncoder.encode(s.proxyUser, "UTF-8") + ":" + URLEncoder.encode(s.proxyPass, "UTF-8") + "@"
            } else ""
            req.addOption("--proxy", "$scheme://$auth${s.proxyHost.trim()}:${s.proxyPort}")
        }
    }

    /** Reads a link's title, formats and subtitles without downloading. */
    fun info(context: Context, url: String, s: AppSettings, processId: String? = null): VideoMeta {
        ensureReady(context)
        val req = YoutubeDLRequest(url)
        commonOptions(req, s)
        req.addOption("--dump-single-json")
        req.addOption("--skip-download")
        req.addOption("--flat-playlist")
        if (!s.ytPlaylist) req.addOption("--no-playlist")
        val r = YoutubeDL.getInstance().execute(req, processId, null)
        val text = r.out.lines().firstOrNull { it.trimStart().startsWith("{") } ?: error("yt-dlp returned nothing for this link")
        return parseInfo(url, JSONObject(text))
    }

    fun parseInfo(url: String, o: JSONObject): VideoMeta {
        val formats = o.optJSONArray("formats")?.let { a ->
            (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { f ->
                VideoFormat(
                    id = f.optString("format_id"),
                    ext = f.optString("ext"),
                    height = f.optInt("height", 0),
                    fps = f.optDouble("fps", 0.0).let { if (it.isNaN()) 0.0 else it },
                    vcodec = f.optString("vcodec").let { if (it == "null") "" else it },
                    acodec = f.optString("acodec").let { if (it == "null") "" else it },
                    size = f.optLong("filesize", 0).takeIf { it > 0 } ?: f.optDouble("filesize_approx", 0.0).let { if (it.isNaN()) 0L else it.toLong() },
                    tbr = f.optDouble("tbr", 0.0).let { if (it.isNaN()) 0.0 else it },
                    note = f.optString("format_note").let { if (it == "null") "" else it },
                )
            }.filter { it.id.isNotBlank() && (it.hasVideo || it.hasAudio) && it.ext != "mhtml" }
        } ?: emptyList()
        fun keys(name: String) = o.optJSONObject(name)?.keys()?.asSequence()?.toList()?.sorted() ?: emptyList()
        val entries: JSONArray? = o.optJSONArray("entries")
        return VideoMeta(
            url = url,
            title = o.optString("title").ifBlank { o.optString("id") },
            uploader = o.optString("uploader").let { if (it == "null") "" else it },
            durationSec = o.optDouble("duration", 0.0).let { if (it.isNaN()) 0 else it.toLong() },
            thumbnail = o.optString("thumbnail").let { if (it == "null") "" else it },
            extractor = o.optString("extractor_key").ifBlank { o.optString("extractor") },
            formats = formats,
            subtitles = keys("subtitles").filter { it != "live_chat" },
            autoCaptions = keys("automatic_captions"),
            playlistCount = if (o.optString("_type") == "playlist") entries?.length() ?: o.optInt("playlist_count", 0) else 0,
        )
    }

    fun cancel(processId: String) {
        runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
    }
}
