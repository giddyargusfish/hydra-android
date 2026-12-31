package io.github.giddyargusfish.hydrang

import android.content.ContentValues
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import android.webkit.MimeTypeMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.giddyargusfish.hydrang.video.VideoRequest
import io.github.giddyargusfish.hydrang.video.VideoTasks
import io.github.giddyargusfish.hydrang.torrent.TorrentTasks
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.URI
import java.net.URLDecoder

private const val TAG = "HydraNG"

/** One row of the download list. */
data class DownloadItem(
    val id: Long,
    val url: String,
    val fileName: String,
    val outputPath: String,
    val state: JobState,
    val errorMessage: String,
    val downloaded: Long,
    val total: Long,
    val bytesPerSecond: Long,
    val etaSeconds: Long,
    val connections: Long,
    val createdAtMs: Long,
    val startedAtMs: Long = 0,
    val finishedAtMs: Long = 0,
    val averageBps: Long = 0,
    val activeSources: Long = 0,
    val completedRanges: Long = 0,
    val totalRanges: Long = 0,
    val retryCount: Long = 0,
    val stallCount: Long = 0,
    /** The user wants this job running; HydraNG resumes it whenever it can. */
    val wanted: Boolean,
    /** Waiting for a network that the settings allow. */
    val waitingForNetwork: Boolean,
    /** content:// Uri of the finished file once it was moved out of app storage. */
    val savedUri: String?,
    val saving: Boolean,
    val meta: JobMeta = JobMeta(),
    val blockedByQuota: Boolean = false,
    /** Which engine runs it: hydra (HTTP/FTP), yt-dlp (video) or libtorrent. */
    val kind: JobKind = JobKind.HTTP,
    /** Engine-specific status line ("Merging video and audio", "Seeding, ratio 0.42"). */
    val detail: String = "",
    /** Torrent peers / seeds, video format, … shown in Properties. */
    val extra: Map<String, String> = emptyMap(),
    /** libhydra's error code for a failed job ([EngineError]); 0 otherwise. */
    val errorCode: Int = 0,
    /** "Why it's paused": empty while it runs or once it is done. */
    val pauseReason: String = "",
) {
    /** The link stopped working (403/410/expired signature); a fresh address can rescue the partial data. */
    val linkExpired: Boolean get() = state == JobState.FAILED && errorCode == EngineError.LINK_EXPIRED

    val fraction: Float get() = if (total > 0) (downloaded.toDouble() / total).toFloat().coerceIn(0f, 1f) else 0f
    val category: String get() = meta.category
    val queue: String? get() = meta.queue
    val isFinished: Boolean get() = state == JobState.COMPLETED
    val size: Long get() = if (total > 0) total else downloaded
}

/** Everything the Add URL / batch dialogs can ask for. */
data class AddRequest(
    /** Main URL first, then mirrors. */
    val urls: List<String>,
    val fileName: String? = null,
    /** null = by extension. */
    val category: String? = null,
    /** null = not in a queue. */
    val queue: String? = null,
    val startNow: Boolean = true,
    val description: String = "",
    val user: String = "",
    val password: String = "",
    val referer: String = "",
    val cookie: String = "",
    val connections: Int = 0,
    val speedLimit: Long = 0,
    val checksumAlgo: ChecksumAlgo = ChecksumAlgo.NONE,
    val checksumHex: String = "",
    /** null = the Options setting. */
    val duplicate: DuplicateAction? = null,
)

sealed class AddResult {
    data class Added(val id: Long) : AddResult()
    data class Failed(val message: String) : AddResult()
    data class Duplicate(val fileName: String) : AddResult()
    object Skipped : AddResult()
}

data class SourceInfo(
    val url: String, val bytes: Long, val bps: Long, val latencyUs: Long,
    val connections: Long, val errors: Long, val active: Boolean,
)

/**
 * Owns the single hydra engine for the process, HydraNG's per-job metadata,
 * the queues and the settings.
 *
 * Robust resume, in one paragraph: hydra keeps a range map per job and writes
 * it to [stateFile]. HydraNG remembers which jobs the user wants running
 * ("wanted", in SharedPreferences). Whenever something changes (a network
 * comes or goes, Wi-Fi hands over to mobile, a job fails, a queue starts, the
 * process starts again after being killed) [reconcile] pauses or resumes the
 * wanted jobs so that they run exactly when the settings allow, and each
 * resume fetches only the ranges that are still missing.
 *
 * Queues sit on top of "wanted": a running queue marks its next members
 * wanted, up to its files-at-once, as earlier ones finish.
 */
class DownloadManager private constructor(private val context: Context) : TaskListener {

    companion object {
        @Volatile private var instance: DownloadManager? = null

        fun get(context: Context): DownloadManager =
            instance ?: synchronized(this) {
                instance ?: DownloadManager(context.applicationContext).also { instance = it }
            }

        fun peek(): DownloadManager? = instance
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs: SharedPreferences = context.getSharedPreferences("hydrang", Context.MODE_PRIVATE)
    private val lock = Any()

    val workDir: File = (context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(context.filesDir, "downloads"))
        .also { it.mkdirs() }
    private val stateFile = File(context.filesDir, "hydra-state.json")
    private val metaFile = File(context.filesDir, "hydrang-jobs.json")

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    val engineVersion: String = runCatching { HydraNative.version() }.getOrElse { "unavailable" }

    /** Connections/user agent the engine was created with (changes apply after a restart). */
    val engineConnections: Int = _settings.value.connections
    private val engine: Long = HydraNative.engineCreate(
        _settings.value.userAgent.ifBlank { "HydraNG/${BuildConfig.VERSION_NAME} (Android)" },
        stateFile.absolutePath,
        // Engine ceiling is the desktop maximum; each job passes its own count.
        MAX_CONNECTIONS,
        _settings.value.effectiveSpeedLimit(),
    )

    private val _items = MutableStateFlow<List<DownloadItem>>(emptyList())
    val items: StateFlow<List<DownloadItem>> = _items.asStateFlow()

    private val _queues = MutableStateFlow(loadQueues())
    val queues: StateFlow<List<QueueDef>> = _queues.asStateFlow()

    private val _errors = MutableStateFlow<String?>(null)
    val errors: StateFlow<String?> = _errors.asStateFlow()

    // Guarded by [lock].
    private val wanted = prefs.getStringSet("wanted", emptySet())!!.mapNotNull { it.toLongOrNull() }.toMutableSet()
    private val meta = HashMap<Long, JobMeta>()
    private val saving = HashSet<Long>()
    private val retries = HashMap<Long, Int>()
    private val retryAt = HashMap<Long, Long>()
    private val refetches = HashMap<Long, Refetch.Tries>()
    private val notifiedDone = HashSet<Long>()

    @Volatile private var online = false
    @Volatile private var metered = true
    @Volatile private var vpn = false
    @Volatile private var batteryPercent = -1
    @Volatile private var charging = false
    private var lastHolds: List<PauseReason> = emptyList()
    @Volatile private var currentNetwork: Network? = null
    @Volatile private var lastRefresh = 0L
    @Volatile private var quotaBlocked = false
    private var lastTotalBytes = -1L

    /** yt-dlp (video sites) and libtorrent jobs, in the same list as hydra's. */
    private val engines = ArrayList<TaskEngine>()
    lateinit var video: VideoTasks
        private set

    private fun engineFor(id: Long): TaskEngine? = engines.firstOrNull { it.owns(id) }

    /** libtorrent jobs; null only if the engine class could not be created. */
    var torrents: TorrentTasks? = null
        private set

    private fun createTorrentEngine(): TaskEngine? = runCatching {
        TorrentTasks(context, File(workDir, ".torrent"), this) { _settings.value }.also { torrents = it }
    }.onFailure { AppLog.e("BitTorrent engine unavailable: ${it.message}") }.getOrNull()

    private fun torrentRecheck(id: Long) {
        torrents?.recheck(id)
        resume(id)
    }

    private sealed class TorrentSource {
        data class Link(val link: String) : TorrentSource()
        data class Data(val file: File) : TorrentSource()
    }

    private fun addTorrentImpl(src: TorrentSource, startNow: Boolean, queue: String?, category: String?, description: String): AddResult {
        val t = torrents ?: return AddResult.Failed("BitTorrent is not available on this device")
        return runCatching {
            val id = when (src) {
                is TorrentSource.Link -> t.addLink(src.link)
                is TorrentSource.Data -> t.addFile(src.file)
            }
            val name = t.rows.value.firstOrNull { it.id == id }?.fileName ?: "torrent"
            synchronized(lock) {
                meta[id] = JobMeta(
                    category = category ?: Categories.forName(name, _settings.value.categories).takeIf { it != Categories.GENERAL } ?: Categories.GENERAL,
                    queue = queue,
                    queueOrder = System.currentTimeMillis(),
                    description = description,
                    lastTryAt = if (startNow) System.currentTimeMillis() else 0,
                )
                if (startNow) wanted += id
                persistLocked()
            }
            AppLog.i("added torrent $name")
            reconcile()
            if (startNow || queueRunning(queue)) DownloadService.ensureRunning(context)
            AddResult.Added(id)
        }.getOrElse { AddResult.Failed(it.message ?: "Could not add the torrent") }
    }

    init {
        loadMeta()
        video = VideoTasks(context, File(workDir, ".video"), this) { _settings.value }
        engines += video
        createTorrentEngine()?.let { engines += it }
        HydraNative.setMaxJobs(engine, _settings.value.maxDownloads)
        runCatching { HydraNative.setLogLevel(engine, _settings.value.logLevel) }
        val restored = runCatching { HydraNative.engineRestore(engine) }
            .onFailure { Log.w(TAG, "restore failed", it) }
            .getOrDefault(0)
        AppLog.i("engine libhydra $engineVersion started, restored $restored job(s)")
        val hydraIds = HydraNative.listJobs(engine).toSet()
        val known = hydraIds + engines.flatMap { it.ids() }
        synchronized(lock) {
            wanted.retainAll(known)
            meta.keys.retainAll(known)
            // Jobs from M1 (or created before metadata existed) get metadata now.
            for (id in hydraIds) if (id !in meta) {
                val s = runCatching { HydraNative.jobStrings(engine, id) }.getOrNull()
                val n = runCatching { HydraNative.jobNumbers(engine, id) }.getOrNull()
                val name = s?.let { File(it[1]).name.ifBlank { it[2] } } ?: ""
                meta[id] = JobMeta(category = Categories.forName(name, _settings.value.categories), addedAt = n?.get(7) ?: System.currentTimeMillis())
            }
            // Migrate M1's "saved" set (id|uri) into metadata.
            prefs.getStringSet("saved", null)?.forEach { entry ->
                val id = entry.substringBefore('|').toLongOrNull() ?: return@forEach
                meta[id]?.let { meta[id] = it.copy(savedUri = entry.substringAfter('|')) }
            }
            prefs.edit().remove("saved").apply()
            // Credentials and per-job limits the engine does not keep across restarts.
            meta.filterKeys { engineFor(it) == null }.forEach { (id, m) ->
                if (m.user.isNotEmpty()) call { HydraNative.jobSetCredentials(engine, id, m.user, m.password) }
                if (m.speedLimit > 0) call { HydraNative.jobSetMaxBytesPerSecond(engine, id, m.speedLimit) }
            }
            persistLocked()
        }
        quotaBlocked = quotaExceeded()
        watchNetwork()
        watchBattery()
        startEventLoop()
        startTicker()
        refresh()
        // Finished while the process was dying, before the move to Downloads.
        _items.value.filter { it.state == JobState.COMPLETED && it.meta.savedUri == null }
            .forEach { onCompleted(it.id) }
        // Restored jobs come back PAUSED; resume the ones the user wanted.
        reconcile()
    }

    // ---- adding ---------------------------------------------------------

    fun add(request: AddRequest): AddResult {
        val urls = request.urls.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val main = urls.firstOrNull() ?: return AddResult.Failed("Enter a link")
        for (u in urls) {
            if (!u.startsWith("http://", true) && !u.startsWith("https://", true) && !u.startsWith("ftp://", true)) {
                return AddResult.Failed("Enter an http, https or ftp link: $u")
            }
        }
        val s = _settings.value
        val name = sanitize(request.fileName?.takeIf { it.isNotBlank() } ?: fileNameFromUrl(main))
        val existing = _items.value.filter { it.fileName.equals(name, true) || it.url == main }
        val clash = existing.isNotEmpty() || File(workDir, name).exists()
        val file: File = if (!clash) {
            File(workDir, name)
        } else {
            when (request.duplicate ?: s.duplicateAction) {
                DuplicateAction.ASK -> return AddResult.Duplicate(name)
                DuplicateAction.SKIP -> {
                    AppLog.i("skipped duplicate $name")
                    return AddResult.Skipped
                }
                DuplicateAction.RENAME -> uniqueFile(name)
                DuplicateAction.OVERWRITE -> {
                    existing.filter { it.fileName.equals(name, true) }.forEach { removeNow(it.id, deleteFile = true) }
                    File(workDir, name).delete()
                    File(workDir, name)
                }
            }
        }
        val host = runCatching { URI(main).host ?: "" }.getOrDefault("")
        val login = if (request.user.isBlank()) s.logins.firstOrNull { host.isNotEmpty() && (host == it.host || host.endsWith("." + it.host)) } else null
        val user = request.user.ifBlank { login?.user ?: "" }
        val password = if (request.user.isBlank()) login?.password ?: "" else request.password
        val headers = ArrayList<String>()
        if (request.referer.isNotBlank()) headers += listOf("Referer", request.referer.trim())
        if (request.cookie.isNotBlank()) headers += listOf("Cookie", request.cookie.trim())
        if (s.userAgent.isNotBlank()) headers += listOf("User-Agent", s.userAgent.trim())
        val proxyOn = s.proxyType != ProxyType.NONE && s.proxyHost.isNotBlank()
        val numbers = longArrayOf(
            (request.connections.takeIf { it > 0 } ?: adaptiveConnections(s)).toLong(),
            0,
            1,
            request.speedLimit,
            if (request.checksumHex.isNotBlank()) request.checksumAlgo.ffi.toLong() else 0,
            if (proxyOn) s.proxyType.ffi.toLong() else 0,
            s.proxyPort.toLong(),
            0,
        )
        val strings = arrayOf<String?>(
            request.checksumHex.trim().takeIf { it.isNotEmpty() },
            if (proxyOn) s.proxyHost.trim() else null,
            if (proxyOn) s.proxyUser.ifBlank { null } else null,
            if (proxyOn) s.proxyPass.ifBlank { null } else null,
            user.ifBlank { null },
            password.ifBlank { null },
        )
        return runCatching {
            val id = HydraNative.createJobEx(engine, urls.toTypedArray(), file.absolutePath, numbers, strings, headers.toTypedArray())
            val category = request.category ?: Categories.forName(file.name, s.categories)
            synchronized(lock) {
                meta[id] = JobMeta(
                    category = category,
                    queue = request.queue,
                    queueOrder = System.currentTimeMillis(),
                    description = request.description,
                    mirrors = urls.drop(1),
                    address = Refetch.withoutLogin(main),
                    user = user, password = password,
                    speedLimit = request.speedLimit,
                    connections = request.connections,
                    checksumAlgo = if (request.checksumHex.isNotBlank()) request.checksumAlgo.name else "",
                    checksumHex = request.checksumHex.trim(),
                    referer = request.referer,
                    lastTryAt = if (request.startNow) System.currentTimeMillis() else 0,
                )
                if (request.startNow) wanted += id
                persistLocked()
            }
            AppLog.i("added ${file.name} ($main)${if (urls.size > 1) " with ${urls.size - 1} mirror(s)" else ""}")
            reconcile()
            if (request.startNow || queueRunning(request.queue)) DownloadService.ensureRunning(context)
            AddResult.Added(id)
        }.getOrElse { AddResult.Failed(it.message ?: "Could not add the download") }
    }

    /** Adds a video-site download (yt-dlp). */
    fun addVideo(request: VideoRequest): AddResult {
        val url = request.url.trim()
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return AddResult.Failed("Enter an http or https video link")
        return runCatching {
            val id = video.add(request.copy(url = url))
            val name = request.title.ifBlank { url }
            synchronized(lock) {
                meta[id] = JobMeta(
                    category = request.category ?: if (request.quality == "audio") "Music" else "Video",
                    queue = request.queue,
                    queueOrder = System.currentTimeMillis(),
                    description = request.description,
                    referer = request.referer,
                    lastTryAt = if (request.startNow) System.currentTimeMillis() else 0,
                )
                if (request.startNow) wanted += id
                persistLocked()
            }
            AppLog.i("added video $name")
            reconcile()
            if (request.startNow || queueRunning(request.queue)) DownloadService.ensureRunning(context)
            AddResult.Added(id)
        }.getOrElse { AddResult.Failed(it.message ?: "Could not add the video") }
    }

    /**
     * Connections for a new download when the user set none. With adaptive
     * connections on, a metered (mobile) network gets at most 4 so one file
     * does not flood a cellular link, and an unmetered one the full count.
     */
    private fun adaptiveConnections(s: AppSettings): Int =
        if (s.adaptiveConnections && metered) minOf(4, s.connections) else s.connections

    fun isIgnoringBatteryOptimizations(): Boolean =
        context.getSystemService(android.os.PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) ?: true

    /** What [LinkType.AUTO] resolves a link to. */
    fun detectType(text: String): LinkType {
        val t = text.trim()
        return when {
            VideoSites.isMagnet(t) || VideoSites.isTorrentUrl(t) -> LinkType.TORRENT
            VideoSites.matches(t) -> LinkType.VIDEO
            else -> LinkType.FILE
        }
    }

    /** Adds a magnet link or an http(s) link to a .torrent file. */
    fun addTorrentLink(link: String, startNow: Boolean, queue: String?, category: String?, description: String = ""): AddResult =
        addTorrentImpl(TorrentSource.Link(link.trim()), startNow, queue, category, description)

    /** Adds a .torrent file the user picked (copied into app storage first). */
    fun addTorrentFile(file: File, startNow: Boolean, queue: String?, category: String?, description: String = ""): AddResult =
        addTorrentImpl(TorrentSource.Data(file), startNow, queue, category, description)

    /** True for links yt-dlp should handle rather than a plain file download. */
    fun looksLikeVideoSite(url: String): Boolean = VideoSites.matches(url)

    fun isMetalink(source: String): Boolean {
        val path = source.substringBefore('?').substringBefore('#').lowercase()
        return path.endsWith(".metalink") || path.endsWith(".meta4")
    }

    /**
     * Adds every file of a Metalink document (a local file or an http(s)
     * URL). The document supplies mirrors, size, ranking and digests.
     * Returns how many were added, or an error message.
     */
    fun addMetalink(source: String, startNow: Boolean, queue: String?, category: String?): Pair<Int, String?> {
        val s = _settings.value
        val files = runCatching { HydraNative.metalinkFiles(engine, source) }.getOrElse { return 0 to (it.message ?: "Not a Metalink document") }
        if (files.isEmpty()) return 0 to "The Metalink document lists no files"
        val proxyOn = s.proxyType != ProxyType.NONE && s.proxyHost.isNotBlank()
        val headers = if (s.userAgent.isNotBlank()) arrayOf("User-Agent", s.userAgent.trim()) else emptyArray()
        var added = 0
        var lastError: String? = null
        files.forEachIndexed { index, line ->
            val p = line.split('\t')
            val name = sanitize(p.getOrNull(0)?.substringAfterLast('/')?.ifBlank { null } ?: "metalink-file-${index + 1}")
            val file = uniqueFile(name)
            val numbers = longArrayOf(s.connections.toLong(), 0, 1, 0, 0, if (proxyOn) s.proxyType.ffi.toLong() else 0, s.proxyPort.toLong(), 0)
            val strings = arrayOf<String?>(null, if (proxyOn) s.proxyHost else null, if (proxyOn) s.proxyUser.ifBlank { null } else null, if (proxyOn) s.proxyPass.ifBlank { null } else null, null, null)
            runCatching { HydraNative.createFromMetalink(engine, source, index, file.absolutePath, numbers, strings, headers) }
                .onSuccess { id ->
                    synchronized(lock) {
                        meta[id] = JobMeta(
                            category = category ?: Categories.forName(file.name, s.categories), queue = queue,
                            queueOrder = System.currentTimeMillis() + index, description = "Metalink",
                            lastTryAt = if (startNow) System.currentTimeMillis() else 0,
                            checksumHex = p.getOrNull(3) ?: "",
                        )
                        if (startNow) wanted += id
                        persistLocked()
                    }
                    added++
                    // Refresh so the next uniqueFile() sees this name as taken.
                    refresh()
                }
                .onFailure { lastError = it.message }
        }
        AppLog.i("Metalink: added $added of ${files.size} file(s) from $source")
        reconcile()
        if (added > 0 && (startNow || queueRunning(queue))) DownloadService.ensureRunning(context)
        return added to lastError
    }

    private fun queueRunning(name: String?) = name != null && _queues.value.any { it.name == name && it.running }

    // ---- download actions -------------------------------------------------

    fun pause(id: Long) = pause(listOf(id))

    fun pause(ids: Collection<Long>) {
        synchronized(lock) {
            wanted -= ids.toSet()
            ids.forEach { retryAt -= it }
            persistLocked()
        }
        ids.forEach { pauseJob(it) }
        snapshotSoon()
        refresh()
    }

    private fun pauseJob(id: Long) {
        val e = engineFor(id)
        if (e != null) call { e.pause(id) } else call { HydraNative.jobPause(engine, id) }
    }

    private fun jobState(id: Long): JobState? {
        val e = engineFor(id)
        return if (e != null) e.state(id) else runCatching { JobState.from(HydraNative.jobNumbers(engine, id)[0].toInt()) }.getOrNull()
    }

    fun resume(id: Long) = resume(listOf(id))

    fun resume(ids: Collection<Long>) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            ids.forEach { id ->
                wanted += id
                retries -= id
                retryAt -= id
                refetches -= id
                meta[id]?.let { meta[id] = it.copy(lastTryAt = now, queueGaveUp = false) }
            }
            persistLocked()
        }
        reconcile()
        DownloadService.ensureRunning(context)
    }

    fun pauseAll() {
        val ids = synchronized(lock) {
            val copy = wanted.toList()
            wanted.clear()
            retryAt.clear()
            persistLocked()
            copy
        }
        ids.forEach { pauseJob(it) }
        snapshotSoon()
        refresh()
    }

    /** Desktop "Stop All": every download and every running queue. */
    fun stopAll() {
        _queues.value.filter { it.running }.forEach { stopQueue(it.name, sound = false) }
        pauseAll()
    }

    /** Removes a job from the list. [deleteFile] also deletes the partial or saved file. */
    fun remove(id: Long, deleteFile: Boolean) {
        scope.launch { removeNow(id, deleteFile) }
    }

    fun remove(ids: Collection<Long>, deleteFile: Boolean) {
        scope.launch { ids.forEach { removeNow(it, deleteFile) } }
    }

    /** Desktop "Delete Completed": forget finished downloads, keep their files. */
    fun deleteCompleted(): Int {
        val done = _items.value.filter { it.state == JobState.COMPLETED && !it.saving }.map { it.id }
        remove(done, deleteFile = false)
        return done.size
    }

    private fun removeNow(id: Long, deleteFile: Boolean) {
        val item = _items.value.firstOrNull { it.id == id }
        synchronized(lock) {
            wanted -= id
            retryAt -= id
            refetches -= id
            persistLocked()
        }
        val ext = engineFor(id)
        if (ext != null) {
            call { ext.remove(id, deleteFile) }
        } else {
            if (item != null && !item.state.isTerminal && item.state != JobState.CREATED) {
                call { HydraNative.jobCancel(engine, id, deleteFile) }
                waitTerminal(id)
            }
            call { HydraNative.jobRemove(engine, id) }
        }
        if (deleteFile && item != null) {
            File(item.outputPath).delete()
            item.savedUri?.let { deleteContent(it) }
        }
        synchronized(lock) {
            meta -= id
            persistLocked()
        }
        AppLog.i("removed ${item?.fileName ?: id}${if (deleteFile) " and its file" else ""}")
        snapshotSoon()
        refresh()
    }

    private fun waitTerminal(id: Long) {
        // A running job reaches CANCELLED once its transfer unwinds.
        for (attempt in 0 until 30) {
            val s = runCatching { JobState.from(HydraNative.jobNumbers(engine, id)[0].toInt()) }.getOrNull()
            if (s == null || s.isTerminal) break
            Thread.sleep(100)
        }
    }

    /** Desktop "Redownload As A Copy": the same link again, saved under a new name; the original stays. */
    fun redownloadAsCopy(id: Long) {
        scope.launch {
            val item = _items.value.firstOrNull { it.id == id } ?: return@launch
            val m = item.meta
            val r = when (item.kind) {
                JobKind.VIDEO -> video.copyOf(id)?.let { addVideo(it.copy(startNow = true)) } ?: AddResult.Failed("Download not found")
                JobKind.TORRENT -> AddResult.Failed("A torrent can't be added twice")
                JobKind.HTTP -> add(
                    AddRequest(
                        urls = listOf(item.url) + m.mirrors, fileName = item.fileName, category = m.category,
                        queue = m.queue, startNow = true, description = m.description, user = m.user,
                        password = m.password, referer = m.referer, connections = m.connections, speedLimit = m.speedLimit,
                        checksumAlgo = runCatching { ChecksumAlgo.valueOf(m.checksumAlgo) }.getOrDefault(ChecksumAlgo.NONE),
                        checksumHex = m.checksumHex, duplicate = DuplicateAction.RENAME,
                    ),
                )
            }
            if (r is AddResult.Failed) reportError(r.message)
        }
    }

    /** Desktop "Redownload": throw away what was fetched and start from zero. */
    fun redownload(id: Long) {
        scope.launch {
            val item = _items.value.firstOrNull { it.id == id } ?: return@launch
            if (item.kind == JobKind.VIDEO) {
                video.copyOf(id)?.let { req -> addVideo(req.copy(startNow = true)) }
                return@launch
            }
            if (item.kind == JobKind.TORRENT) {
                torrentRecheck(id)
                return@launch
            }
            if (item.state == JobState.COMPLETED) {
                // A completed job can't be restarted; add it again with the same settings.
                val m = item.meta
                val r = add(
                    AddRequest(
                        urls = listOf(item.url) + m.mirrors, fileName = item.fileName, category = m.category,
                        queue = m.queue, startNow = true, description = m.description, user = m.user,
                        password = m.password, referer = m.referer, connections = m.connections, speedLimit = m.speedLimit,
                        checksumAlgo = runCatching { ChecksumAlgo.valueOf(m.checksumAlgo) }.getOrDefault(ChecksumAlgo.NONE),
                        checksumHex = m.checksumHex, duplicate = DuplicateAction.RENAME,
                    ),
                )
                if (r is AddResult.Added) removeNow(id, deleteFile = false) else if (r is AddResult.Failed) reportError(r.message)
            } else {
                call { HydraNative.jobCancel(engine, id, true) }
                waitTerminal(id)
                resume(id)
            }
        }
    }

    /**
     * Gives a stopped download a fresh link to the same file and continues it
     * from what is already on disk. The engine probes the new link first and
     * refuses it unless the size (and the original's ETag / Last-Modified)
     * match, so a different file can never be spliced in.
     *
     * Blocking (one network probe): call off the main thread. Returns null on
     * success, otherwise the reason it was refused; the download is then left
     * exactly as it was.
     */
    fun refreshAddress(id: Long, newUrl: String): String? {
        val url = newUrl.trim()
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
            return context.tr("Enter an http or https link")
        }
        if (engineFor(id) != null) return context.tr("Only regular file downloads can take a new address")
        if (jobState(id)?.isActive == true) {
            synchronized(lock) {
                wanted -= id
                retryAt -= id
                persistLocked()
            }
            call { HydraNative.jobPause(engine, id) }
            for (attempt in 0 until 50) {
                if (jobState(id)?.isActive != true) break
                Thread.sleep(100)
            }
        }
        try {
            HydraNative.jobSetUrl(engine, id, url)
            updateMeta(id) { it.copy(address = Refetch.withoutLogin(url)) }
        } catch (t: Throwable) {
            val raw = t.message ?: "The new link was refused"
            AppLog.w("new address refused: $raw")
            return raw.substringAfter(": ", raw)
        }
        AppLog.i("download $id: address replaced; continuing from ${formatBytes(_items.value.firstOrNull { it.id == id }?.downloaded ?: 0)}")
        Notifications.cancelFailed(context, id)
        snapshotSoon()
        resume(listOf(id))
        return null
    }

    fun setJobSpeedLimit(id: Long, bps: Long) {
        val ext = engineFor(id)
        if (ext != null) call { ext.setSpeedLimit(id, bps) } else call { HydraNative.jobSetMaxBytesPerSecond(engine, id, bps) }
        updateMeta(id) { it.copy(speedLimit = bps) }
    }

    fun setCredentials(id: Long, user: String, password: String) {
        if (engineFor(id) == null) call { HydraNative.jobSetCredentials(engine, id, user.ifBlank { null }, password.ifBlank { null }) }
        updateMeta(id) { it.copy(user = user, password = password) }
    }

    fun setCategory(id: Long, category: String) = updateMeta(id) { it.copy(category = category) }

    fun setDescription(id: Long, text: String) = updateMeta(id) { it.copy(description = text) }

    /** Moves downloads into a queue (null removes them from their queue). */
    fun moveToQueue(ids: Collection<Long>, queue: String?) {
        val base = System.currentTimeMillis()
        synchronized(lock) {
            ids.forEachIndexed { i, id -> meta[id]?.let { meta[id] = it.copy(queue = queue, queueOrder = base + i, queueGaveUp = false) } }
            persistLocked()
        }
        reconcile()
    }

    /** Moves a queued download up (-1) or down (+1) in its queue. */
    fun moveInQueue(id: Long, delta: Int) {
        synchronized(lock) {
            val q = meta[id]?.queue ?: return
            val members = meta.entries.filter { it.value.queue == q }.sortedBy { it.value.queueOrder }.map { it.key }.toMutableList()
            val i = members.indexOf(id)
            val j = (i + delta).coerceIn(0, members.lastIndex)
            if (i < 0 || i == j) return
            members.removeAt(i)
            members.add(j, id)
            members.forEachIndexed { k, mid -> meta[mid] = meta[mid]!!.copy(queueOrder = k.toLong()) }
            persistLocked()
        }
        refresh()
    }

    /** Renames a download. Not while it runs. Returns an error message or null. */
    fun rename(id: Long, newName: String): String? {
        val item = _items.value.firstOrNull { it.id == id } ?: return "Download not found"
        val name = sanitize(newName)
        if (item.state.isActive) return "Stop the download before renaming it"
        if (item.kind != JobKind.HTTP && item.savedUri == null) return "Video and torrent downloads can be renamed once they are finished"
        val saved = item.savedUri
        return runCatching {
            if (saved != null) {
                val uri = Uri.parse(saved)
                if (DocumentsContract.isDocumentUri(context, uri) && saved.contains("/tree/")) {
                    val newUri = DocumentsContract.renameDocument(context.contentResolver, uri, name) ?: uri
                    updateMeta(id) { it.copy(savedUri = newUri.toString()) }
                } else {
                    context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name) }, null, null)
                }
            }
            val target = File(File(item.outputPath).parentFile ?: workDir, name)
            if (item.kind == JobKind.HTTP) {
                if (File(item.outputPath).exists()) File(item.outputPath).renameTo(target)
                HydraNative.jobSetOutputPath(engine, id, target.absolutePath)
            }
            snapshotSoon()
            refresh()
            null
        }.getOrElse { it.message ?: "Rename failed" }
    }

    fun sources(id: Long): List<SourceInfo> = if (engineFor(id) != null) emptyList() else runCatching {
        HydraNative.jobSources(engine, id).mapNotNull { line ->
            val p = line.split('\t')
            if (p.size < 7) null else SourceInfo(p[0], p[1].toLongOrNull() ?: 0, p[2].toLongOrNull() ?: 0, p[3].toLongOrNull() ?: 0, p[4].toLongOrNull() ?: 0, p[5].toLongOrNull() ?: 0, p[6] == "1")
        }
    }.getOrDefault(emptyList())

    /** Opens the finished (or partial) file for reading. */
    fun openInput(item: DownloadItem): InputStream? =
        item.savedUri?.let { runCatching { context.contentResolver.openInputStream(Uri.parse(it)) }.getOrNull() }
            ?: File(item.outputPath).takeIf { it.exists() }?.inputStream()

    /** Hashes the file on the phone. Returns the hex digest. */
    suspend fun verify(id: Long, algo: ChecksumAlgo, onProgress: (Long) -> Unit): String = withContext(Dispatchers.IO) {
        val item = _items.value.firstOrNull { it.id == id } ?: error("Download not found")
        val input = openInput(item) ?: error("The file is no longer there")
        val hex = Checksums.hash(input, algo, onProgress)
        updateMeta(id) { it.copy(verified = "${algo.label} $hex") }
        AppLog.i("${algo.label} of ${item.fileName}: $hex")
        hex
    }

    private fun updateMeta(id: Long, f: (JobMeta) -> JobMeta) {
        synchronized(lock) {
            meta[id]?.let { meta[id] = f(it) }
            persistLocked()
        }
        refresh()
    }

    // ---- queues -------------------------------------------------------------

    fun startQueue(name: String) {
        updateQueues { list -> list.map { if (it.name == name) it.copy(running = true) else it } }
        synchronized(lock) {
            meta.entries.filter { it.value.queue == name }.forEach { (id, m) -> meta[id] = m.copy(queueGaveUp = false) }
            persistLocked()
        }
        AppLog.i("queue \"$name\" started")
        Sounds.play(context, _settings.value, SoundEvent.QUEUE_START)
        reconcile()
        DownloadService.ensureRunning(context)
    }

    fun stopQueue(name: String, sound: Boolean = true) {
        updateQueues { list -> list.map { if (it.name == name) it.copy(running = false) else it } }
        val ids = synchronized(lock) { meta.filter { it.value.queue == name }.keys.toList() }
        pause(ids)
        AppLog.i("queue \"$name\" stopped")
        if (sound) Sounds.play(context, _settings.value, SoundEvent.QUEUE_STOP)
    }

    fun saveQueue(def: QueueDef, oldName: String? = null) {
        updateQueues { list ->
            val key = oldName ?: def.name
            if (list.any { it.name == key }) list.map { if (it.name == key) def.copy(builtin = it.builtin, running = it.running) else it } else list + def
        }
        if (oldName != null && oldName != def.name) {
            synchronized(lock) {
                meta.entries.filter { it.value.queue == oldName }.forEach { (id, m) -> meta[id] = m.copy(queue = def.name) }
                persistLocked()
            }
        }
        Scheduler.rescheduleAll(context)
        reconcile()
    }

    fun deleteQueue(name: String) {
        val q = _queues.value.firstOrNull { it.name == name } ?: return
        if (q.builtin) return
        if (q.running) stopQueue(name, sound = false)
        updateQueues { list -> list.filter { it.name != name } }
        moveToQueue(synchronized(lock) { meta.filter { it.value.queue == name }.keys.toList() }, null)
        Scheduler.rescheduleAll(context)
    }

    private fun updateQueues(f: (List<QueueDef>) -> List<QueueDef>) {
        synchronized(lock) {
            _queues.value = f(_queues.value)
            prefs.edit().putString("queues", JSONArray().apply { _queues.value.forEach { put(it.toJson()) } }.toString()).apply()
        }
    }

    /** Marks the next members of each running queue wanted, up to its files-at-once. */
    private fun pumpQueues() {
        val running = _queues.value.filter { it.running }
        if (running.isEmpty()) return
        val finished = ArrayList<QueueDef>()
        synchronized(lock) {
            val states = _items.value.associate { it.id to it.state }
            for (q in running) {
                val members = meta.entries.filter { it.value.queue == q.name }.sortedBy { it.value.queueOrder }
                val remaining = members.filter { (id, m) -> states[id] != JobState.COMPLETED && !m.queueGaveUp && saving.none { it == id } }
                if (remaining.isEmpty() && members.none { it.key in saving }) {
                    finished += q
                    continue
                }
                var active = remaining.count { it.key in wanted }
                for ((id, m) in remaining) {
                    if (active >= q.filesAtOnce) break
                    if (id !in wanted) {
                        wanted += id
                        meta[id] = m.copy(lastTryAt = System.currentTimeMillis())
                        active++
                    }
                }
            }
            persistLocked()
        }
        finished.forEach { finishQueue(it) }
    }

    private fun finishQueue(q: QueueDef) {
        updateQueues { list -> list.map { if (it.name == q.name) it.copy(running = false) else it } }
        AppLog.i("queue \"${q.name}\" finished")
        when (q.schedule.whenDone) {
            WhenDone.NOTHING -> Unit
            WhenDone.NOTIFY -> Notifications.showQueueDone(context, q.name)
            WhenDone.NOTIFY_SOUND -> {
                Notifications.showQueueDone(context, q.name)
                Sounds.play(context, _settings.value, SoundEvent.QUEUE_STOP)
            }
            WhenDone.STOP_SERVICE -> if (!hasPendingWork()) DownloadService.stop(context)
        }
    }

    // ---- settings -------------------------------------------------------------

    fun updateSettings(newSettings: AppSettings) {
        val old = _settings.value
        _settings.value = newSettings
        prefs.edit().putString("settings", newSettings.toJson().toString()).apply()
        if (old.maxDownloads != newSettings.maxDownloads) call { HydraNative.setMaxJobs(engine, newSettings.maxDownloads) }
        if (old.effectiveSpeedLimit() != newSettings.effectiveSpeedLimit()) {
            call { HydraNative.setMaxBytesPerSecond(engine, newSettings.effectiveSpeedLimit()) }
            AppLog.i("speed limit: ${if (newSettings.speedLimitOn) formatBytes(newSettings.speedLimitBps) + "/s" else "off"}")
        }
        if (old.logLevel != newSettings.logLevel) call { HydraNative.setLogLevel(engine, newSettings.logLevel) }
        engines.forEach { e -> call { e.applySettings(newSettings) } }
        if (old.receiverOn != newSettings.receiverOn) {
            if (newSettings.receiverOn) ExtensionReceiver.start(context) else ExtensionReceiver.stop()
        }
        if (old.quotaOn != newSettings.quotaOn || old.quotaMb != newSettings.quotaMb || old.quotaHours != newSettings.quotaHours) {
            quotaBlocked = quotaExceeded()
        }
        reconcile()
    }

    fun setSpeedLimit(on: Boolean, bps: Long = _settings.value.speedLimitBps) =
        updateSettings(_settings.value.copy(speedLimitOn = on, speedLimitBps = bps.coerceAtLeast(1024)))

    private fun loadSettings(): AppSettings {
        val json = prefs.getString("settings", null)
        if (json != null) return runCatching { AppSettings.fromJson(JSONObject(json)) }.getOrDefault(AppSettings())
        // M1 stored two keys.
        return AppSettings(wifiOnly = prefs.getBoolean("wifi_only", false), maxDownloads = prefs.getInt("max_downloads", 3))
    }

    private fun loadQueues(): List<QueueDef> {
        val json = prefs.getString("queues", null) ?: return QueueDef.defaults
        val list = runCatching { JSONArray(json).let { a -> (0 until a.length()).map { QueueDef.fromJson(a.getJSONObject(it)) } } }.getOrNull()
        return if (list.isNullOrEmpty()) QueueDef.defaults else list
    }

    // ---- import / export -------------------------------------------------------

    /** Settings and queues as JSON, passwords left out (desktop: File > Export settings). */
    fun exportSettings(): String = JSONObject()
        .put("format", "hydrang-settings").put("version", 1)
        .put("settings", _settings.value.toJson(secrets = false))
        .put("queues", JSONArray().apply { _queues.value.forEach { put(it.copy(running = false).toJson()) } })
        .toString(2)

    fun importSettings(text: String): String? = runCatching {
        val o = JSONObject(text)
        require(o.optString("format") == "hydrang-settings") { "Not a HydraNG settings file" }
        o.optJSONObject("settings")?.let { updateSettings(AppSettings.fromJson(it, _settings.value)) }
        o.optJSONArray("queues")?.let { a ->
            val imported = (0 until a.length()).map { QueueDef.fromJson(a.getJSONObject(it)) }
            updateQueues { current -> imported.map { q -> q.copy(running = current.firstOrNull { it.name == q.name }?.running ?: false) } }
            Scheduler.rescheduleAll(context)
        }
        AppLog.i("settings imported")
        null
    }.getOrElse { it.message ?: "Import failed" }

    /** One URL per line (desktop: Tasks > Export download URLs). */
    fun exportUrls(): String = _items.value.sortedBy { it.meta.addedAt }.joinToString("\n") { it.url } + "\n"

    /** The download list with its metadata (no passwords). */
    fun exportList(): String = JSONObject()
        .put("format", "hydrang-downloads").put("version", 1)
        .put("downloads", JSONArray().apply {
            _items.value.sortedBy { it.meta.addedAt }.forEach { i ->
                put(
                    JSONObject().put("url", i.url).put("mirrors", JSONArray(i.meta.mirrors)).put("fileName", i.fileName)
                        .put("category", i.category).put("queue", i.queue ?: JSONObject.NULL)
                        .put("description", i.meta.description).put("referer", i.meta.referer)
                        .put("checksumAlgo", i.meta.checksumAlgo).put("checksumHex", i.meta.checksumHex)
                        .put("finished", i.isFinished),
                )
            }
        }).toString(2)

    /** Imports a list exported by [exportList] (unfinished entries are added, not started). Returns a summary. */
    fun importList(text: String): String = runCatching {
        val o = JSONObject(text)
        require(o.optString("format") == "hydrang-downloads") { "Not a HydraNG download list" }
        val a = o.getJSONArray("downloads")
        var added = 0
        for (k in 0 until a.length()) {
            val d = a.getJSONObject(k)
            if (d.optBoolean("finished")) continue
            val mirrors = d.optJSONArray("mirrors")?.let { m -> (0 until m.length()).map { m.optString(it) } } ?: emptyList()
            val r = add(
                AddRequest(
                    urls = listOf(d.optString("url")) + mirrors, fileName = d.optString("fileName"),
                    category = d.optString("category").ifBlank { null }, queue = if (d.isNull("queue")) null else d.optString("queue"),
                    startNow = false, description = d.optString("description"), referer = d.optString("referer"),
                    checksumAlgo = runCatching { ChecksumAlgo.valueOf(d.optString("checksumAlgo")) }.getOrDefault(ChecksumAlgo.NONE),
                    checksumHex = d.optString("checksumHex"), duplicate = DuplicateAction.SKIP,
                ),
            )
            if (r is AddResult.Added) added++
        }
        "Imported $added download(s)"
    }.getOrElse { it.message ?: "Import failed" }

    // ---- misc -------------------------------------------------------------------

    fun clearError() {
        _errors.value = null
    }

    fun reportError(message: String) {
        _errors.value = message
        AppLog.w(message)
    }

    /** True while any wanted job still has work to do (the service stays up). */
    fun hasPendingWork(): Boolean = synchronized(lock) {
        val states = _items.value.associate { it.id to it.state }
        wanted.any { id -> states[id]?.let { it != JobState.COMPLETED } ?: false } || saving.isNotEmpty() ||
            _queues.value.any { it.running } || (torrents?.seedingCount() ?: 0) > 0
    }

    fun pendingCount(): Int = _items.value.count { it.wanted && !it.isFinished }

    /** Called when the process may be about to die (service stop, timeout). */
    fun snapshotNow() {
        call { HydraNative.engineSnapshot(engine) }
        engines.forEach { e -> call { e.snapshot() } }
    }

    /** Android's foreground-service time limit was hit: stop transfers but keep them wanted. */
    fun suspendForTimeout() {
        val ids = synchronized(lock) { wanted.toList() }
        ids.forEach { pauseJob(it) }
        snapshotNow()
    }

    // ---- the reconcile loop -------------------------------------------

    private fun networkAllowed(): Boolean = holdReasons().isEmpty()

    /** Device state the pause rules look at. */
    private fun conditions() = DeviceConditions(
        online = online,
        metered = metered,
        vpn = vpn,
        batteryPercent = batteryPercent,
        charging = charging,
        freeBytes = runCatching { workDir.usableSpace }.getOrDefault(-1L),
    )

    /** Every setting or condition holding wanted downloads back right now (empty = they may run). */
    fun holdReasons(): List<PauseReason> =
        PauseReasons.evaluate(conditions(), PauseRules.from(_settings.value), quotaBlocked, inWindow())

    /** Options > General > download window: only between the start and end hour (local time). */
    fun inWindow(): Boolean {
        val s = _settings.value
        if (!s.windowOn || s.windowStartHour == s.windowEndHour) return true
        val h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        return if (s.windowStartHour < s.windowEndHour) h in s.windowStartHour until s.windowEndHour
        else h >= s.windowStartHour || h < s.windowEndHour
    }

    private var lastWindow: Boolean? = null

    /** Brings every wanted job in line with queues, the network and the settings. */
    fun reconcile() {
        pumpQueues()
        val allowed = networkAllowed()
        torrents?.setNetworkAllowed(allowed)
        val now = System.currentTimeMillis()
        val wantedNow = synchronized(lock) { wanted.toSet() }
        for (id in wantedNow) {
            val state = jobState(id) ?: continue
            val ext = engineFor(id)
            if (ext != null) {
                if (allowed) {
                    val due = synchronized(lock) { (retryAt[id] ?: 0L) <= now }
                    when (state) {
                        JobState.PAUSED, JobState.CREATED, JobState.CANCELLED -> call { ext.start(id) }
                        JobState.FAILED -> if (due) call { ext.start(id) }
                        else -> Unit
                    }
                } else if (state.isActive) {
                    call { ext.pause(id) }
                }
                continue
            }
            if (allowed) {
                val due = synchronized(lock) { (retryAt[id] ?: 0L) <= now }
                when (state) {
                    JobState.PAUSED -> if (due) call { HydraNative.jobResume(engine, id) }
                    JobState.CREATED, JobState.CANCELLED -> call { HydraNative.jobStart(engine, id) }
                    JobState.FAILED -> if (due) call { HydraNative.jobStart(engine, id) }
                    else -> Unit
                }
            } else if (state.isActive) {
                // Pause instead of letting retries burn out with no network.
                call { HydraNative.jobPause(engine, id) }
            }
        }
        refresh()
    }

    private fun retryBudget(id: Long): Int {
        val q = synchronized(lock) { meta[id]?.queue }?.let { name -> _queues.value.firstOrNull { it.name == name && it.running } }
        return if (q != null && q.schedule.retriesEnabled) q.schedule.retries else _settings.value.maxRetries
    }

    /** A hydra job failed: retry transient failures with backoff, stop on the rest. */
    private fun onFailed(id: Long, httpStatus: Int, errorCode: Int) {
        when (RetryPolicy.classify(errorCode, httpStatus)) {
            FailureKind.TRANSIENT -> onFailed(id, httpStatus, permanent = false)
            FailureKind.PERMANENT -> onFailed(id, httpStatus, permanent = true)
            FailureKind.NEEDS_NEW_LINK -> if (!refetch(id, httpStatus)) onFailed(id, httpStatus, permanent = true, linkExpired = true)
        }
    }

    /**
     * Goes back to the job's own address for a fresh redirect. The engine takes it
     * only if size, ETag and Last-Modified still match the partial data, so a
     * changed file is never spliced in or started over. False when not tried.
     */
    private fun refetch(id: Long, httpStatus: Int): Boolean {
        if (engineFor(id) != null) return false
        val item = _items.value.firstOrNull { it.id == id } ?: return false
        val url = Refetch.address(item.meta.address, item.url)
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return false
        val downloaded = runCatching { HydraNative.jobNumbers(engine, id)[2] }.getOrDefault(item.downloaded)
        synchronized(lock) {
            if (id !in wanted) return false
            refetches[id] = Refetch.next(refetches[id], downloaded) ?: return false
            // Held back while the address is checked.
            retryAt[id] = Long.MAX_VALUE
        }
        AppLog.i("${item.fileName}: the link expired, asking the original address again")
        scope.launch {
            val accepted = runCatching { HydraNative.jobSetUrl(engine, id, url) }
            // Resume and Pause clear the hold; then the check no longer decides anything.
            val stillHeld = synchronized(lock) { retryAt.remove(id) == Long.MAX_VALUE }
            accepted.onSuccess { reconcile() }.onFailure {
                AppLog.w("${item.fileName}: ${it.message}")
                if (stillHeld) onFailed(id, httpStatus, permanent = true, linkExpired = true)
                refresh()
            }
        }
        return true
    }

    private fun retryPolicy(id: Long) = RetryPolicy(maxAttempts = retryBudget(id))

    // ---- TaskListener: video and torrent engines ----------------------

    override fun onTaskChanged() {
        val now = System.currentTimeMillis()
        if (now - lastRefresh > 400) refresh()
    }

    override fun onTaskCompleted(id: Long) {
        onCompleted(id)
        refresh()
    }

    override fun onTaskFailed(id: Long, message: String, permanent: Boolean) {
        AppLog.w("$message")
        onFailed(id, 0, permanent)
        refresh()
    }

    private fun onFailed(id: Long, httpStatus: Int, permanent: Boolean, linkExpired: Boolean = false) {
        val policy = retryPolicy(id)
        var gaveUp = false
        synchronized(lock) {
            if (id !in wanted) return
            val n = (retries[id] ?: 0) + 1
            if (permanent || !policy.allows(n)) {
                wanted -= id
                retries -= id
                retryAt -= id
                meta[id]?.let { if (it.queue != null) meta[id] = it.copy(queueGaveUp = true) }
                persistLocked()
                gaveUp = true
            } else {
                retries[id] = n
                retryAt[id] = System.currentTimeMillis() + policy.delayMs(n)
            }
        }
        val item = _items.value.firstOrNull { it.id == id }
        if (gaveUp) {
            AppLog.e("${item?.fileName ?: id} failed${if (httpStatus != 0) " (HTTP $httpStatus)" else ""}: ${item?.errorMessage ?: ""}")
            Sounds.play(context, _settings.value, SoundEvent.FAILED)
            if (_settings.value.notifyFailed) Notifications.showFailed(context, id, item?.fileName ?: "Download", linkExpired)
            scope.launch { reconcile() }
        } else {
            val wait = synchronized(lock) { retryAt[id] }?.let { (it - System.currentTimeMillis()) / 1000 } ?: 0
            AppLog.w("${item?.fileName ?: id} interrupted, will retry in ${wait}s")
        }
    }

    private fun onCompleted(id: Long) {
        synchronized(lock) {
            retries -= id
            retryAt -= id
            refetches -= id
            if (meta[id]?.savedUri != null || id in saving) return
            saving += id
        }
        snapshotSoon()
        scope.launch { saveToDestination(id) }
    }

    // ---- moving finished files out of app storage --------------------

    private fun saveToDestination(id: Long) {
        val ext = engineFor(id)
        if (ext != null) return saveEngineOutputs(id, ext)
        val strings = runCatching { HydraNative.jobStrings(engine, id) }.getOrNull()
        var uri: String? = null
        var name = "download"
        var existed = false
        val s = _settings.value
        val category = synchronized(lock) { meta[id]?.category } ?: Categories.GENERAL
        if (strings != null) {
            val src = File(strings[1])
            name = src.name
            existed = src.exists()
            if (src.exists()) {
                if (s.saveTreeUri.isNotBlank()) {
                    uri = runCatching { copyToTree(src, Uri.parse(s.saveTreeUri), if (s.categoryFolders) category else null) }
                        .onFailure { AppLog.w("save to the chosen folder failed: ${it.message}") }
                        .getOrNull()
                }
                if (uri == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    uri = runCatching { copyToMediaStore(src, if (s.categoryFolders) category else null) }
                        .onFailure { AppLog.w("save to Downloads failed: ${it.message}") }
                        .getOrNull()
                }
                if (uri != null) src.delete()
            }
        }
        synchronized(lock) {
            saving -= id
            // Below Android 10 (or if the copy failed) the file stays in app storage.
            meta[id]?.let { meta[id] = it.copy(savedUri = uri ?: "") }
            wanted -= id
            persistLocked()
        }
        refresh()
        val first = synchronized(lock) { notifiedDone.add(id) }
        if (first && existed) {
            AppLog.i("finished $name")
            Sounds.play(context, s, SoundEvent.COMPLETE)
            if (s.notifyComplete) Notifications.showCompleted(context, id, name, uri)
        }
        if (s.removeCompleted) remove(id, deleteFile = false)
        reconcile()
    }

    /** Copies every output of a finished video/torrent job to the chosen folder or Downloads. */
    private fun saveEngineOutputs(id: Long, ext: TaskEngine) {
        val s = _settings.value
        val category = synchronized(lock) { meta[id]?.category } ?: Categories.GENERAL
        val outputs = runCatching { ext.outputs(id) }.getOrDefault(emptyList()).filter { it.file.exists() }
        var firstUri: String? = null
        var allSaved = outputs.isNotEmpty()
        for (o in outputs) {
            val sub = listOfNotNull(if (s.categoryFolders) category else null, o.relativeDir.ifBlank { null }).joinToString("/").ifBlank { null }
            var uri: String? = null
            if (s.saveTreeUri.isNotBlank()) {
                uri = runCatching { copyToTree(o.file, Uri.parse(s.saveTreeUri), sub) }
                    .onFailure { AppLog.w("save to the chosen folder failed: ${it.message}") }.getOrNull()
            }
            if (uri == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                uri = runCatching { copyToMediaStore(o.file, sub) }
                    .onFailure { AppLog.w("save to Downloads failed: ${it.message}") }.getOrNull()
            }
            if (uri == null) allSaved = false
            if (firstUri == null) firstUri = uri
        }
        if (allSaved) call { ext.onSaved(id) }
        val name = _items.value.firstOrNull { it.id == id }?.fileName ?: "download"
        synchronized(lock) {
            saving -= id
            meta[id]?.let { meta[id] = it.copy(savedUri = if (allSaved) firstUri ?: "" else "") }
            wanted -= id
            persistLocked()
        }
        refresh()
        val first = synchronized(lock) { notifiedDone.add(id) }
        if (first && outputs.isNotEmpty()) {
            AppLog.i("finished $name")
            Sounds.play(context, s, SoundEvent.COMPLETE)
            if (s.notifyComplete) Notifications.showCompleted(context, id, name, if (allSaved) firstUri else null)
        }
        if (s.removeCompleted) remove(id, deleteFile = false)
        reconcile()
    }

    private fun mimeFor(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

    private fun copyToMediaStore(src: File, subfolder: String?): String {
        val resolver = context.contentResolver
        val rel = Environment.DIRECTORY_DOWNLOADS + "/HydraNG" + (subfolder?.split('/')?.filter { it.isNotBlank() }?.joinToString("") { "/" + sanitize(it) } ?: "")
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, src.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeFor(src.name))
            put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("MediaStore refused the file")
        try {
            resolver.openOutputStream(uri)!!.use { out -> src.inputStream().use { it.copyTo(out, 1 shl 20) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            throw t
        }
        return uri.toString()
    }

    /** Copies into a folder the user picked with the system folder picker (SAF). */
    private fun copyToTree(src: File, tree: Uri, subfolder: String?): String {
        val resolver = context.contentResolver
        var parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        subfolder?.split('/')?.filter { it.isNotBlank() }?.forEach { part -> parent = findOrCreateDir(tree, parent, sanitize(part)) }
        val doc = DocumentsContract.createDocument(resolver, parent, mimeFor(src.name), src.name)
            ?: error("The folder refused the file")
        try {
            resolver.openOutputStream(doc)!!.use { out -> src.inputStream().use { it.copyTo(out, 1 shl 20) } }
        } catch (t: Throwable) {
            runCatching { DocumentsContract.deleteDocument(resolver, doc) }
            throw t
        }
        return doc.toString()
    }

    private fun findOrCreateDir(tree: Uri, parent: Uri, name: String): Uri {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent))
        context.contentResolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE),
            null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) == name && c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                    return DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
                }
            }
        }
        return DocumentsContract.createDocument(context.contentResolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, name) ?: parent
    }

    private fun deleteContent(uri: String) {
        if (uri.isBlank()) return
        runCatching {
            val u = Uri.parse(uri)
            if (uri.contains("/tree/")) DocumentsContract.deleteDocument(context.contentResolver, u) else context.contentResolver.delete(u, null, null)
        }
    }

    // ---- engine events and list refresh --------------------------------

    private fun startEventLoop() {
        Thread({
            while (true) {
                val ev = try {
                    HydraNative.eventWait(engine, 1_000)
                } catch (t: Throwable) {
                    Log.w(TAG, "event wait failed", t)
                    null
                } ?: continue
                if (ev.size == 1) break // engine shut down
                val kind = ev[0].toInt()
                val jobId = ev[2]
                when (kind) {
                    EventKind.COMPLETED -> onCompleted(jobId)
                    EventKind.FAILED -> onFailed(jobId, ev[9].toInt(), ev[8].toInt())
                    EventKind.PAUSED -> {
                        snapshotSoon()
                        // A pause we asked for to rebind after a network change:
                        // resume it straight away if it is still wanted.
                        val stillWanted = synchronized(lock) { jobId in wanted }
                        if (stillWanted && networkAllowed()) scope.launch { reconcile() }
                    }
                }
                val now = System.currentTimeMillis()
                if (kind != EventKind.PROGRESS || now - lastRefresh > 500) refresh()
            }
        }, "hydra-events").apply { isDaemon = true }.start()
    }

    private fun startTicker() {
        scope.launch {
            var ticks = 0
            while (isActive) {
                delay(1_000)
                ticks++
                runCatching { AppLog.addEngine(HydraNative.drainLogs()) }
                val active = _items.value.any { it.state.isActive }
                if (active) refresh()
                accountQuota()
                // Retry timers and the periodic range-map snapshot.
                if (ticks % 5 == 0) {
                    val due = synchronized(lock) { retryAt.values.any { it <= System.currentTimeMillis() } }
                    val w = inWindow()
                    val windowChanged = lastWindow != null && lastWindow != w
                    lastWindow = w
                    // Battery and storage change without a callback we act on directly.
                    val holds = holdReasons()
                    val holdsChanged = holds != lastHolds
                    lastHolds = holds
                    if (due || windowChanged || holdsChanged || _queues.value.any { it.running }) reconcile()
                }
                if (active && ticks % 15 == 0) snapshotNow()
            }
        }
    }

    // ---- download quota (desktop Options > Quota) ----------------------------

    private fun quotaExceeded(): Boolean {
        val s = _settings.value
        if (!s.quotaOn) return false
        val start = prefs.getLong("quota_start", 0)
        if (start == 0L || System.currentTimeMillis() - start > s.quotaHours * 3_600_000) return false
        return prefs.getLong("quota_used", 0) >= s.quotaMb * 1024 * 1024
    }

    private fun accountQuota() {
        val total = _items.value.sumOf { it.downloaded }
        val delta = if (lastTotalBytes < 0) 0 else (total - lastTotalBytes).coerceAtLeast(0)
        lastTotalBytes = total
        val s = _settings.value
        if (!s.quotaOn) {
            if (quotaBlocked) {
                quotaBlocked = false
                reconcile()
            }
            return
        }
        val now = System.currentTimeMillis()
        var start = prefs.getLong("quota_start", 0)
        var used = prefs.getLong("quota_used", 0)
        if (start != 0L && now - start > s.quotaHours * 3_600_000) {
            start = 0
            used = 0
        }
        if (delta > 0) {
            if (start == 0L) start = now
            used += delta
        }
        prefs.edit().putLong("quota_start", start).putLong("quota_used", used).apply()
        val blocked = start != 0L && used >= s.quotaMb * 1024 * 1024
        if (blocked != quotaBlocked) {
            quotaBlocked = blocked
            AppLog.i(if (blocked) "download quota reached; downloads wait for the next period" else "download quota period renewed")
            reconcile()
        }
    }

    fun quotaUsage(): Pair<Long, Long> = prefs.getLong("quota_used", 0) to prefs.getLong("quota_start", 0)

    private fun snapshotSoon() {
        scope.launch { snapshotNow() }
    }

    fun refresh() {
        lastRefresh = System.currentTimeMillis()
        val ids: LongArray = try {
            HydraNative.listJobs(engine)
        } catch (t: Throwable) {
            Log.w(TAG, "list jobs failed", t)
            return
        }
        val holds = holdReasons()
        val allowed = holds.isEmpty()
        val now = System.currentTimeMillis()
        val list: List<DownloadItem> = ids.toList().mapNotNull { id: Long ->
            runCatching {
                val n = HydraNative.jobNumbers(engine, id)
                val s = HydraNative.jobStrings(engine, id)
                val state = JobState.from(n[0].toInt())
                fun at(i: Int) = if (n.size > i) n[i] else 0L
                synchronized(lock) {
                    val m = meta[id] ?: JobMeta()
                    DownloadItem(
                        id = id,
                        url = s[0],
                        fileName = File(s[1]).name.ifBlank { s[2] },
                        outputPath = s[1],
                        state = state,
                        errorMessage = s[3],
                        downloaded = n[2],
                        total = n[3],
                        bytesPerSecond = n[4],
                        etaSeconds = n[5],
                        connections = n[6],
                        createdAtMs = n[7],
                        finishedAtMs = at(8),
                        startedAtMs = at(9),
                        averageBps = at(10),
                        activeSources = at(11),
                        completedRanges = at(12),
                        totalRanges = at(13),
                        retryCount = at(14),
                        stallCount = at(15),
                        wanted = id in wanted,
                        waitingForNetwork = id in wanted && !allowed && !state.isTerminal,
                        savedUri = m.savedUri?.ifBlank { null },
                        saving = id in saving,
                        meta = m,
                        blockedByQuota = quotaBlocked && id in wanted && !state.isTerminal,
                        errorCode = n[1].toInt(),
                        pauseReason = whyPaused(id, state, holds, now, n[1].toInt()),
                    )
                }
            }.getOrNull()
        } + engineRows(allowed, holds, now)
        _items.value = list.sortedByDescending { item -> item.meta.addedAt }
        val list2 = _items.value
        Notifications.updateProgress(context, list2)
    }

    /** The "why it's paused" line for one job. Call with [lock] held. */
    private fun whyPaused(id: Long, state: JobState, holds: List<PauseReason>, now: Long, errorCode: Int): String {
        if (state == JobState.COMPLETED || state.isActive) return ""
        val wantedNow = id in wanted
        if (state == JobState.FAILED) {
            val at = retryAt[id]
            return when {
                errorCode == EngineError.LINK_EXPIRED -> context.tr("The link expired; refresh the address to continue")
                wantedNow && at != null && at != Long.MAX_VALUE && holds.isEmpty() -> {
                    val secs = ((at - now) / 1000).coerceAtLeast(0)
                    context.tr("Retrying in") + " ${secs}s (${retries[id] ?: 0}/${retryBudget(id)})"
                }
                wantedNow -> PauseReasons.explain(holds) { context.tr(it) }
                else -> ""
            }
        }
        val reasons = PauseReasons.forItem(wantedNow, terminalOrDone = false, active = false, held = holds)
        if (!wantedNow && state != JobState.PAUSED) return ""
        return PauseReasons.explain(reasons) { context.tr(it) }
    }

    private fun engineRows(allowed: Boolean, holds: List<PauseReason>, now: Long): List<DownloadItem> = engines.flatMap { e ->
        e.rows.value.map { r ->
            synchronized(lock) {
                val m = meta[r.id] ?: JobMeta(category = Categories.forName(r.fileName, _settings.value.categories))
                r.copy(
                    wanted = r.id in wanted,
                    waitingForNetwork = r.id in wanted && !allowed && !r.state.isTerminal,
                    savedUri = m.savedUri?.ifBlank { null },
                    saving = r.id in saving,
                    meta = m,
                    blockedByQuota = quotaBlocked && r.id in wanted && !r.state.isTerminal,
                    pauseReason = whyPaused(r.id, r.state, holds, now, 0),
                )
            }
        }
    }

    // ---- network -------------------------------------------------------

    private fun watchNetwork() {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        cm.activeNetwork?.let { n ->
            currentNetwork = n
            val caps = cm.getNetworkCapabilities(n)
            online = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            metered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true
            vpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val previous = currentNetwork
                currentNetwork = network
                online = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                if (previous != null && previous != network) {
                    // Wi-Fi <-> mobile handover: sockets on the old network are
                    // dead. Pause running jobs; the PAUSED event resumes them on
                    // the new network from their range maps.
                    AppLog.i("network changed; rebinding running downloads")
                    kickRunning()
                }
                scope.launch { reconcile() }
            }

            override fun onLost(network: Network) {
                if (network == currentNetwork) {
                    online = false
                    currentNetwork = null
                    AppLog.i("network lost; downloads wait for it to return")
                }
                scope.launch {
                    synchronized(lock) { retries.clear() }
                    reconcile()
                }
            }
        })
    }

    /** Battery level and charging state for the low-battery pause. Sticky broadcast: no polling. */
    private fun watchBattery() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                batteryPercent = if (level >= 0 && scale > 0) level * 100 / scale else -1
                val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL ||
                    intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                if (_settings.value.pauseOnLowBattery) scope.launch { reconcile() }
            }
        }
        runCatching {
            ContextCompat.registerReceiver(context, receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        }.onFailure { Log.w(TAG, "battery watch unavailable", it) }
    }

    private fun kickRunning() {
        // Only hydra rebinds its sockets; yt-dlp and libtorrent cope with a new network themselves.
        _items.value.filter { it.wanted && it.state.isActive && it.kind == JobKind.HTTP }.forEach { item ->
            call { HydraNative.jobPause(engine, item.id) }
        }
    }

    // ---- helpers ---------------------------------------------------------

    private fun call(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Log.w(TAG, "engine call failed", t)
        }
    }

    private fun loadMeta() {
        runCatching {
            if (!metaFile.exists()) return
            val o = JSONObject(metaFile.readText())
            synchronized(lock) {
                o.keys().forEach { k -> k.toLongOrNull()?.let { meta[it] = JobMeta.fromJson(o.getJSONObject(k)) } }
            }
        }.onFailure { Log.w(TAG, "metadata unreadable", it) }
    }

    private fun persistLocked() {
        prefs.edit().putStringSet("wanted", wanted.map { it.toString() }.toSet()).apply()
        val o = JSONObject()
        meta.forEach { (id, m) -> o.put(id.toString(), m.toJson()) }
        val text = o.toString()
        scope.launch {
            synchronized(metaFile) {
                runCatching {
                    val tmp = File(metaFile.parentFile, metaFile.name + ".tmp")
                    tmp.writeText(text)
                    tmp.renameTo(metaFile)
                }
            }
        }
    }

    private fun fileNameFromUrl(url: String): String {
        val path = url.substringBefore('?').substringBefore('#').trimEnd('/')
        val last = path.substringAfterLast('/')
        val decoded = runCatching { URLDecoder.decode(last, "UTF-8") }.getOrDefault(last)
        return decoded.ifBlank { "download.bin" }
    }

    fun suggestedName(url: String): String = sanitize(fileNameFromUrl(url.trim()))

    private fun sanitize(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().take(150).ifBlank { "download.bin" }

    private fun uniqueFile(name: String): File {
        val base = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        val taken = _items.value.map { it.outputPath }.toSet()
        val takenNames = _items.value.map { it.fileName.lowercase() }.toSet()
        var candidate = File(workDir, name)
        var i = 1
        while (candidate.exists() || candidate.absolutePath in taken || candidate.name.lowercase() in takenNames) {
            candidate = File(workDir, "$base ($i)$ext")
            i++
        }
        return candidate
    }
}
