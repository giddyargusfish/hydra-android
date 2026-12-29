package io.github.giddyargusfish.hydrang.video

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import io.github.giddyargusfish.hydrang.AppLog
import io.github.giddyargusfish.hydrang.AppSettings
import io.github.giddyargusfish.hydrang.DownloadItem
import io.github.giddyargusfish.hydrang.JobKind
import io.github.giddyargusfish.hydrang.JobState
import io.github.giddyargusfish.hydrang.OutputFile
import io.github.giddyargusfish.hydrang.TaskEngine
import io.github.giddyargusfish.hydrang.TaskListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Everything a video download was asked for; kept so it can be resumed or redone. */
data class VideoRequest(
    val url: String,
    val title: String = "",
    /** "best", a height ("1080") or "audio". */
    val quality: String = "best",
    /** An explicit yt-dlp format id from the format picker, or "". */
    val formatId: String = "",
    val container: String = "mp4",
    val audioFormat: String = "m4a",
    val subtitles: Boolean = false,
    val subLangs: String = "en.*",
    val autoSubs: Boolean = false,
    val embedSubs: Boolean = true,
    val embedThumb: Boolean = true,
    val embedMeta: Boolean = true,
    val sponsorBlock: Boolean = false,
    val sponsorCats: String = "sponsor,selfpromo,interaction",
    val playlist: Boolean = false,
    val referer: String = "",
    val cookie: String = "",
    val userAgent: String = "",
    val category: String? = null,
    val queue: String? = null,
    val startNow: Boolean = true,
    val description: String = "",
    val speedLimit: Long = 0,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("url", url).put("title", title).put("quality", quality).put("formatId", formatId)
        .put("container", container).put("audioFormat", audioFormat).put("subtitles", subtitles).put("subLangs", subLangs)
        .put("autoSubs", autoSubs).put("embedSubs", embedSubs).put("embedThumb", embedThumb).put("embedMeta", embedMeta)
        .put("sponsorBlock", sponsorBlock).put("sponsorCats", sponsorCats).put("playlist", playlist)
        .put("referer", referer).put("cookie", cookie).put("userAgent", userAgent)
        .put("category", category ?: JSONObject.NULL).put("queue", queue ?: JSONObject.NULL)
        .put("description", description).put("speedLimit", speedLimit)

    companion object {
        fun fromSettings(url: String, s: AppSettings) = VideoRequest(
            url = url, quality = s.ytQuality, container = s.ytFormat, audioFormat = s.ytAudioFormat,
            subtitles = s.ytSubtitles, subLangs = s.ytSubLangs, autoSubs = s.ytAutoSubs, embedSubs = s.ytEmbedSubs,
            embedThumb = s.ytEmbedThumb, embedMeta = s.ytEmbedMeta, sponsorBlock = s.ytSponsorBlock,
            sponsorCats = s.ytSponsorCats, playlist = s.ytPlaylist,
        )

        fun fromJson(o: JSONObject) = VideoRequest(
            url = o.optString("url"), title = o.optString("title"), quality = o.optString("quality", "best"),
            formatId = o.optString("formatId"), container = o.optString("container", "mp4"),
            audioFormat = o.optString("audioFormat", "m4a"), subtitles = o.optBoolean("subtitles"),
            subLangs = o.optString("subLangs", "en.*"), autoSubs = o.optBoolean("autoSubs"),
            embedSubs = o.optBoolean("embedSubs", true), embedThumb = o.optBoolean("embedThumb", true),
            embedMeta = o.optBoolean("embedMeta", true), sponsorBlock = o.optBoolean("sponsorBlock"),
            sponsorCats = o.optString("sponsorCats", "sponsor,selfpromo,interaction"), playlist = o.optBoolean("playlist"),
            referer = o.optString("referer"), cookie = o.optString("cookie"), userAgent = o.optString("userAgent"),
            category = if (o.isNull("category")) null else o.optString("category"),
            queue = if (o.isNull("queue")) null else o.optString("queue"),
            description = o.optString("description"), speedLimit = o.optLong("speedLimit"),
        )
    }
}

private class VideoJob(
    val id: Long,
    val request: VideoRequest,
    var name: String,
    var state: JobState = JobState.CREATED,
    var downloaded: Long = 0,
    var total: Long = 0,
    var speed: Long = 0,
    var eta: Long = 0,
    var detail: String = "",
    var error: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    var startedAt: Long = 0,
    var finishedAt: Long = 0,
    var outputs: List<String> = emptyList(),
    var speedLimit: Long = request.speedLimit,
    @Volatile var stopping: Boolean = false,
    var worker: Job? = null,
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("request", request.toJson()).put("name", name)
        .put("state", state.name).put("downloaded", downloaded).put("total", total).put("error", error)
        .put("createdAt", createdAt).put("startedAt", startedAt).put("finishedAt", finishedAt)
        .put("outputs", JSONArray(outputs)).put("speedLimit", speedLimit)

    companion object {
        fun fromJson(o: JSONObject): VideoJob {
            val st = runCatching { JobState.valueOf(o.optString("state")) }.getOrDefault(JobState.PAUSED)
            val outs = o.optJSONArray("outputs")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
            return VideoJob(
                id = o.getLong("id"), request = VideoRequest.fromJson(o.getJSONObject("request")), name = o.optString("name"),
                // A transfer that was running when the process died comes back paused; "wanted" resumes it.
                state = if (st.isActive) JobState.PAUSED else st,
                downloaded = o.optLong("downloaded"), total = o.optLong("total"), error = o.optString("error"),
                createdAt = o.optLong("createdAt"), startedAt = o.optLong("startedAt"), finishedAt = o.optLong("finishedAt"),
                outputs = outs, speedLimit = o.optLong("speedLimit"),
            )
        }
    }
}

/**
 * Video-site downloads through yt-dlp. Each job runs one yt-dlp process in
 * its own folder under [root]; stopping kills the process and starting
 * again continues from yt-dlp's .part files, so pause/resume and process
 * death behave like ordinary downloads. ffmpeg merges the video and audio
 * streams and embeds subtitles, thumbnail and metadata.
 */
class VideoTasks(
    private val context: Context,
    private val root: File,
    private val listener: TaskListener,
    private val settings: () -> AppSettings,
) : TaskEngine {
    override val kind = JobKind.VIDEO
    override val idBase = TaskEngine.VIDEO_BASE

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val jobs = LinkedHashMap<Long, VideoJob>()
    private val store = File(context.filesDir, "hydrang-video-jobs.json")
    private val _rows = MutableStateFlow<List<DownloadItem>>(emptyList())
    override val rows: StateFlow<List<DownloadItem>> = _rows.asStateFlow()

    /** Waiting for a free slot (Options > simultaneous downloads). */
    private val waiting = ArrayDeque<Long>()

    init {
        root.mkdirs()
        runCatching {
            if (store.exists()) {
                val a = JSONArray(store.readText())
                for (i in 0 until a.length()) VideoJob.fromJson(a.getJSONObject(i)).let { jobs[it.id] = it }
            }
        }.onFailure { AppLog.w("video job list unreadable: ${it.message}") }
        publish()
    }

    private fun dirOf(id: Long) = File(root, (id - idBase).toString())

    fun add(request: VideoRequest): Long {
        val id = synchronized(lock) {
            val next = (jobs.keys.maxOrNull() ?: idBase) + 1
            val name = request.title.ifBlank { request.url.substringAfter("://").take(80) }
            jobs[next] = VideoJob(next, request, name)
            next
        }
        dirOf(id).mkdirs()
        persist()
        publish()
        return id
    }

    fun copyOf(id: Long): VideoRequest? = synchronized(lock) { jobs[id]?.request }

    override fun state(id: Long): JobState? = synchronized(lock) { jobs[id]?.state }

    override fun start(id: Long) {
        synchronized(lock) {
            val j = jobs[id] ?: return
            if (j.state.isActive || j.state == JobState.COMPLETED) return
            val running = jobs.values.count { it.worker?.isActive == true }
            if (running >= settings().maxDownloads.coerceAtLeast(1)) {
                if (id !in waiting) waiting.addLast(id)
                j.state = JobState.QUEUED
                j.detail = ""
            } else {
                launch(j)
            }
        }
        publish()
    }

    private fun launch(j: VideoJob) {
        j.state = JobState.RESOLVING
        j.stopping = false
        j.error = ""
        j.detail = "Starting yt-dlp"
        if (j.startedAt == 0L) j.startedAt = System.currentTimeMillis()
        j.worker = scope.launch { run(j) }
    }

    private fun startNextWaiting() {
        synchronized(lock) {
            while (waiting.isNotEmpty() && jobs.values.count { it.worker?.isActive == true } < settings().maxDownloads.coerceAtLeast(1)) {
                val next = jobs[waiting.removeFirst()] ?: continue
                if (next.state == JobState.QUEUED) launch(next)
            }
        }
        publish()
    }

    override fun pause(id: Long) {
        val j = synchronized(lock) { jobs[id] } ?: return
        synchronized(lock) {
            waiting.remove(id)
            j.stopping = true
            if (j.state != JobState.COMPLETED && j.state != JobState.FAILED) j.state = JobState.PAUSED
            j.speed = 0
            j.detail = ""
        }
        VideoRuntime.cancel(id.toString())
        persist()
        publish()
    }

    override fun remove(id: Long, deleteFile: Boolean) {
        pause(id)
        synchronized(lock) { jobs.remove(id) }
        // The folder only ever holds this job's partial and finished files.
        dirOf(id).deleteRecursively()
        persist()
        publish()
    }

    override fun outputs(id: Long): List<OutputFile> = synchronized(lock) { jobs[id]?.outputs ?: emptyList() }
        .map { File(it) }.filter { it.exists() }.map { OutputFile(it) }

    override fun onSaved(id: Long) {
        // The files now live in Downloads (or the chosen folder); free app storage.
        synchronized(lock) { jobs[id]?.let { j -> j.outputs = emptyList() } }
        dirOf(id).deleteRecursively()
        persist()
    }

    override fun setSpeedLimit(id: Long, bps: Long) {
        synchronized(lock) { jobs[id]?.speedLimit = bps }
        persist()
    }

    override fun snapshot() = persist()

    // ---- running yt-dlp --------------------------------------------------

    private suspend fun run(j: VideoJob) {
        val s = settings()
        try {
            VideoRuntime.ensureReady(context)
            if (s.ytAutoUpdate) {
                YtdlpUpdater.autoUpdateIfDue(context, s.ytChannel)?.let { if (it.updated) AppLog.i(it.message) }
            }
            if (j.stopping) return
            val dir = dirOf(j.id).apply { mkdirs() }
            val req = buildRequest(j, dir, s)
            j.detail = ""
            publish()
            val r = YoutubeDL.getInstance().execute(req, j.id.toString()) { _, _, line -> onLine(j, line) }
            val files = dir.listFiles()?.filter { f ->
                f.isFile && !f.name.endsWith(".part") && !f.name.endsWith(".ytdl") && !f.name.contains(".part-Frag") &&
                    !f.name.endsWith(".temp") && !f.name.startsWith(".")
            }?.sortedByDescending { it.length() } ?: emptyList()
            if (files.isEmpty()) {
                fail(j, "yt-dlp finished without a file. " + r.err.lines().lastOrNull { it.isNotBlank() }.orEmpty(), permanent = false)
                return
            }
            synchronized(lock) {
                j.outputs = files.map { it.absolutePath }
                j.name = files.first().name
                j.state = JobState.COMPLETED
                j.finishedAt = System.currentTimeMillis()
                j.downloaded = files.sumOf { it.length() }
                j.total = j.downloaded
                j.speed = 0
                j.detail = ""
            }
            persist()
            publish()
            listener.onTaskCompleted(j.id)
        } catch (c: YoutubeDL.CanceledException) {
            // Stopped by the user or by the network rules.
        } catch (e: YoutubeDLException) {
            if (j.stopping) return
            val msg = e.message.orEmpty()
            val last = msg.lines().lastOrNull { it.contains("ERROR") }?.substringAfter("ERROR:")?.trim() ?: msg.lines().lastOrNull { it.isNotBlank() }.orEmpty()
            fail(j, last.ifBlank { "yt-dlp failed" }, permanent = isPermanent(msg))
        } catch (t: Throwable) {
            if (j.stopping) return
            fail(j, t.message ?: t.javaClass.simpleName, permanent = false)
        } finally {
            synchronized(lock) { j.worker = null }
            startNextWaiting()
        }
    }

    private fun isPermanent(msg: String): Boolean = listOf(
        "Unsupported URL", "is not a valid URL", "Video unavailable", "Private video", "This video is private",
        "HTTP Error 404", "HTTP Error 410", "Requested format is not available", "members-only", "Sign in to confirm your age",
    ).any { msg.contains(it, ignoreCase = true) }

    private fun fail(j: VideoJob, message: String, permanent: Boolean) {
        synchronized(lock) {
            j.state = JobState.FAILED
            j.error = message.take(400)
            j.speed = 0
            j.detail = ""
        }
        persist()
        publish()
        listener.onTaskFailed(j.id, "${j.name}: $message", permanent)
    }

    private fun buildRequest(j: VideoJob, dir: File, s: AppSettings): YoutubeDLRequest {
        val r = j.request
        val req = YoutubeDLRequest(r.url)
        VideoRuntime.commonOptions(req, s)
        val template = if (r.playlist) "%(playlist_index|0)03d - %(title).120B [%(id)s].%(ext)s" else "%(title).150B [%(id)s].%(ext)s"
        req.addOption("-o", File(dir, template).absolutePath)
        req.addOption("--newline")
        req.addOption("--no-mtime")
        req.addOption("--no-colors")
        req.addOption("--continue")
        req.addOption("--retries", "10")
        req.addOption("--fragment-retries", "10")
        req.addOption("--concurrent-fragments", s.ytFragments.coerceIn(1, 16).toString())
        req.addOption(
            "--progress-template",
            "download:[hng] %(progress.downloaded_bytes)s %(progress.total_bytes)s %(progress.total_bytes_estimate)s %(progress.speed)s %(progress.eta)s",
        )
        req.addOption("--progress-template", "postprocess:[hngpp] %(progress.postprocessor)s %(progress.status)s")
        if (!r.playlist) req.addOption("--no-playlist") else req.addOption("--yes-playlist")
        val limit = j.speedLimit.takeIf { it > 0 } ?: s.effectiveSpeedLimit().takeIf { it > 0 }?.let { it / s.maxDownloads.coerceAtLeast(1) }
        if (limit != null && limit > 0) req.addOption("--limit-rate", limit.toString())
        if (r.referer.isNotBlank()) req.addOption("--referer", r.referer)
        if (r.cookie.isNotBlank()) req.addOption("--add-header", "Cookie:${r.cookie}")
        if (r.userAgent.isNotBlank()) req.addOption("--user-agent", r.userAgent)

        val audioOnly = r.quality == "audio"
        when {
            r.formatId.isNotBlank() -> {
                req.addOption("-f", "${r.formatId}+ba/${r.formatId}")
                if (!audioOnly) req.addOption("--merge-output-format", r.container)
            }
            audioOnly -> {
                req.addOption("-f", "ba/b")
                req.addOption("-x")
                req.addOption("--audio-format", r.audioFormat)
                req.addOption("--audio-quality", "0")
            }
            else -> {
                val h = r.quality.toIntOrNull()
                req.addOption("-f", if (h != null) "bv*[height<=$h]+ba/b[height<=$h]/bv*+ba/b" else "bv*+ba/b")
                // Prefer streams that fit the chosen container, so ffmpeg only remuxes.
                val sort = when (r.container) {
                    "mp4" -> "res,ext:mp4:m4a"
                    "webm" -> "res,ext:webm:webm"
                    else -> "res"
                }
                req.addOption("-S", sort)
                req.addOption("--merge-output-format", r.container)
            }
        }
        if (r.subtitles) {
            req.addOption("--write-subs")
            if (r.autoSubs) req.addOption("--write-auto-subs")
            req.addOption("--sub-langs", r.subLangs.ifBlank { "en.*" })
            if (r.embedSubs && !audioOnly) req.addOption("--embed-subs") else req.addOption("--convert-subs", "srt")
        }
        if (r.embedThumb) {
            req.addOption("--embed-thumbnail")
            req.addOption("--convert-thumbnails", "jpg")
        }
        if (r.embedMeta) req.addOption("--embed-metadata")
        if (r.sponsorBlock && r.sponsorCats.isNotBlank()) req.addOption("--sponsorblock-remove", r.sponsorCats)
        return req
    }

    private var lastPublish = 0L

    private fun onLine(j: VideoJob, line: String) {
        val t = line.trim()
        when {
            t.startsWith("[hng] ") -> {
                val p = t.removePrefix("[hng] ").split(' ')
                fun num(i: Int) = p.getOrNull(i)?.toDoubleOrNull()?.toLong()
                synchronized(lock) {
                    j.state = JobState.DOWNLOADING
                    num(0)?.let { j.downloaded = it }
                    (num(1) ?: num(2))?.let { j.total = it }
                    j.speed = num(3) ?: 0
                    j.eta = num(4) ?: 0
                    j.detail = ""
                }
            }
            t.startsWith("[hngpp] ") -> {
                val pp = t.removePrefix("[hngpp] ").substringBefore(' ')
                synchronized(lock) {
                    j.state = JobState.VERIFYING
                    j.speed = 0
                    j.detail = stage(pp)
                }
            }
            t.startsWith("[Merger]") -> synchronized(lock) { j.state = JobState.VERIFYING; j.detail = "Merging video and audio" }
            t.startsWith("[youtube]") || t.startsWith("[info]") -> synchronized(lock) {
                if (j.state == JobState.RESOLVING) j.detail = "Reading video information"
            }
            t.startsWith("[download] Destination:") -> synchronized(lock) {
                val n = File(t.substringAfter("Destination:").trim()).name
                if (n.isNotBlank()) j.name = n.replace(Regex("\\.f\\d+(?=\\.)"), "")
            }
            t.startsWith("[download] Sleeping") -> synchronized(lock) { j.detail = "Waiting (rate limit)" }
        }
        val now = System.currentTimeMillis()
        if (now - lastPublish > 500) {
            lastPublish = now
            publish()
            listener.onTaskChanged()
        }
    }

    private fun stage(pp: String): String = when (pp) {
        "Merger" -> "Merging video and audio"
        "EmbedSubtitle" -> "Adding subtitles"
        "EmbedThumbnail" -> "Adding thumbnail"
        "FFmpegMetadata", "Metadata" -> "Adding media metadata"
        "ExtractAudio" -> "Extracting audio"
        "SponsorBlock", "ModifyChapters" -> "Removing sponsor segments"
        "FixupM3u8", "FixupM4a", "FixupStretched", "FixupDuplicateMoov", "FixupTimestamp" -> "Fixing media container"
        "FFmpegSubtitlesConvertor" -> "Converting subtitles"
        "FFmpegThumbnailsConvertor" -> "Converting thumbnail"
        "MoveFiles" -> "Finishing"
        else -> "Processing"
    }

    // ---- list rows -------------------------------------------------------

    private fun publish() {
        val list = synchronized(lock) {
            jobs.values.map { j ->
                DownloadItem(
                    id = j.id, url = j.request.url, fileName = j.name, outputPath = j.outputs.firstOrNull() ?: dirOf(j.id).absolutePath,
                    state = j.state, errorMessage = j.error, downloaded = j.downloaded, total = j.total,
                    bytesPerSecond = j.speed, etaSeconds = j.eta, connections = 0, createdAtMs = j.createdAt,
                    startedAtMs = j.startedAt, finishedAtMs = j.finishedAt,
                    wanted = false, waitingForNetwork = false, savedUri = null, saving = false,
                    kind = JobKind.VIDEO, detail = j.detail,
                    extra = buildMap {
                        put("Quality", if (j.request.formatId.isNotBlank()) "format ${j.request.formatId}" else j.request.quality)
                        put("Container", if (j.request.quality == "audio") j.request.audioFormat else j.request.container)
                        if (j.request.subtitles) put("Subtitles", j.request.subLangs)
                        if (j.request.sponsorBlock) put("SponsorBlock", j.request.sponsorCats)
                    },
                )
            }
        }
        _rows.value = list
    }

    private fun persist() {
        val text = synchronized(lock) { JSONArray().apply { jobs.values.forEach { put(it.toJson()) } }.toString() }
        synchronized(store) {
            runCatching {
                val tmp = File(store.parentFile, store.name + ".tmp")
                tmp.writeText(text)
                tmp.renameTo(store)
            }
        }
    }
}
