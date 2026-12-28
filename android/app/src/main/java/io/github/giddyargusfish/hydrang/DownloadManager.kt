package io.github.giddyargusfish.hydrang

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Environment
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
import java.io.File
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
    /** The user wants this job running; HydraNG resumes it whenever it can. */
    val wanted: Boolean,
    /** Waiting for a network that the settings allow. */
    val waitingForNetwork: Boolean,
    /** content:// Uri in Downloads/HydraNG once the finished file was moved there. */
    val savedUri: String?,
    val saving: Boolean,
) {
    val fraction: Float get() = if (total > 0) (downloaded.toDouble() / total).toFloat().coerceIn(0f, 1f) else 0f
}

data class Settings(val wifiOnly: Boolean = false, val maxDownloads: Int = 3)

/**
 * Owns the single hydra engine for the process.
 *
 * Robust resume, in one paragraph: hydra keeps a range map per job and writes
 * it to [stateFile]. HydraNG remembers which jobs the user wants running
 * ("wanted", in SharedPreferences). Whenever something changes (a network
 * comes or goes, Wi-Fi hands over to mobile, a job fails, the process starts
 * again after being killed) [reconcile] pauses or resumes the wanted jobs so
 * that they run exactly when the settings allow, and each resume fetches only
 * the ranges that are still missing.
 */
class DownloadManager private constructor(private val context: Context) {

    companion object {
        @Volatile private var instance: DownloadManager? = null

        fun get(context: Context): DownloadManager =
            instance ?: synchronized(this) {
                instance ?: DownloadManager(context.applicationContext).also { instance = it }
            }

        private const val MAX_AUTO_RETRIES = 8
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs: SharedPreferences = context.getSharedPreferences("hydrang", Context.MODE_PRIVATE)
    private val lock = Any()

    val workDir: File = (context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(context.filesDir, "downloads"))
        .also { it.mkdirs() }
    private val stateFile = File(context.filesDir, "hydra-state.json")

    val engineVersion: String = runCatching { HydraNative.version() }.getOrElse { "unavailable" }
    private val engine: Long = HydraNative.engineCreate("HydraNG/${BuildConfig.VERSION_NAME} (Android)", stateFile.absolutePath)

    private val _items = MutableStateFlow<List<DownloadItem>>(emptyList())
    val items: StateFlow<List<DownloadItem>> = _items.asStateFlow()

    private val _settings = MutableStateFlow(
        Settings(prefs.getBoolean("wifi_only", false), prefs.getInt("max_downloads", 3)),
    )
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    private val _errors = MutableStateFlow<String?>(null)
    val errors: StateFlow<String?> = _errors.asStateFlow()

    // Guarded by [lock].
    private val wanted = prefs.getStringSet("wanted", emptySet())!!.mapNotNull { it.toLongOrNull() }.toMutableSet()
    private val saved = HashMap<Long, String>().apply {
        prefs.getStringSet("saved", emptySet())!!.forEach { entry ->
            val id = entry.substringBefore('|').toLongOrNull() ?: return@forEach
            put(id, entry.substringAfter('|'))
        }
    }
    private val saving = HashSet<Long>()
    private val retries = HashMap<Long, Int>()
    private val retryAt = HashMap<Long, Long>()
    private val notifiedDone = HashSet<Long>()

    @Volatile private var online = false
    @Volatile private var metered = true
    @Volatile private var currentNetwork: Network? = null
    @Volatile private var lastRefresh = 0L

    init {
        HydraNative.setMaxJobs(engine, _settings.value.maxDownloads)
        val restored = runCatching { HydraNative.engineRestore(engine) }
            .onFailure { Log.w(TAG, "restore failed", it) }
            .getOrDefault(0)
        Log.i(TAG, "engine ${engineVersion}, restored $restored job(s)")
        // Jobs the engine no longer knows can't be wanted.
        val known = HydraNative.listJobs(engine).toSet()
        synchronized(lock) {
            wanted.retainAll(known)
            saved.keys.retainAll(known)
            persistLocked()
        }
        watchNetwork()
        startEventLoop()
        startTicker()
        refresh()
        // Finished while the process was dying, before the move to Downloads.
        _items.value.filter { it.state == JobState.COMPLETED && synchronized(lock) { it.id !in saved } }
            .forEach { onCompleted(it.id) }
        // Restored jobs come back PAUSED; resume the ones the user wanted.
        reconcile()
    }

    // ---- user actions -------------------------------------------------

    /** Adds and starts a download. Returns null on success, or an error message. */
    fun add(url: String, requestedName: String?): String? {
        val clean = url.trim()
        if (!clean.startsWith("http://", true) && !clean.startsWith("https://", true) && !clean.startsWith("ftp://", true)) {
            return "Enter an http, https or ftp link"
        }
        val name = sanitize(requestedName?.takeIf { it.isNotBlank() } ?: fileNameFromUrl(clean))
        val file = uniqueFile(name)
        return runCatching {
            val id = HydraNative.createJob(engine, clean, file.absolutePath)
            synchronized(lock) {
                wanted += id
                persistLocked()
            }
            reconcile()
            refresh()
            DownloadService.ensureRunning(context)
            null
        }.getOrElse { it.message ?: "Could not add the download" }
    }

    fun pause(id: Long) {
        synchronized(lock) {
            wanted -= id
            retryAt -= id
            persistLocked()
        }
        call { HydraNative.jobPause(engine, id) }
        snapshotSoon()
    }

    fun resume(id: Long) {
        synchronized(lock) {
            wanted += id
            retries -= id
            retryAt -= id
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
        ids.forEach { id -> call { HydraNative.jobPause(engine, id) } }
        snapshotSoon()
    }

    /** Removes a job from the list. [deleteFile] also deletes the partial or saved file. */
    fun remove(id: Long, deleteFile: Boolean) {
        scope.launch {
            val item = _items.value.firstOrNull { it.id == id }
            synchronized(lock) {
                wanted -= id
                retryAt -= id
                persistLocked()
            }
            if (item != null && !item.state.isTerminal && item.state != JobState.CREATED) {
                call { HydraNative.jobCancel(engine, id, deleteFile) }
                // A running job reaches CANCELLED once its transfer unwinds.
                for (attempt in 0 until 30) {
                    val s = runCatching { JobState.from(HydraNative.jobNumbers(engine, id)[0].toInt()) }.getOrNull()
                    if (s == null || s.isTerminal) break
                    delay(100)
                }
            }
            call { HydraNative.jobRemove(engine, id) }
            if (deleteFile && item != null) {
                File(item.outputPath).delete()
                item.savedUri?.let { runCatching { context.contentResolver.delete(Uri.parse(it), null, null) } }
            }
            synchronized(lock) {
                saved -= id
                persistLocked()
            }
            snapshotSoon()
            refresh()
        }
    }

    fun updateSettings(newSettings: Settings) {
        _settings.value = newSettings
        prefs.edit()
            .putBoolean("wifi_only", newSettings.wifiOnly)
            .putInt("max_downloads", newSettings.maxDownloads)
            .apply()
        call { HydraNative.setMaxJobs(engine, newSettings.maxDownloads) }
        reconcile()
    }

    fun clearError() {
        _errors.value = null
    }

    /** True while any wanted job still has work to do (the service stays up). */
    fun hasPendingWork(): Boolean = synchronized(lock) {
        val states = _items.value.associate { it.id to it.state }
        wanted.any { id -> states[id]?.let { it != JobState.COMPLETED } ?: false } || saving.isNotEmpty()
    }

    /** Called when the process may be about to die (service stop, timeout). */
    fun snapshotNow() {
        call { HydraNative.engineSnapshot(engine) }
    }

    /** Android's foreground-service time limit was hit: stop transfers but keep them wanted. */
    fun suspendForTimeout() {
        val ids = synchronized(lock) { wanted.toList() }
        ids.forEach { id -> call { HydraNative.jobPause(engine, id) } }
        snapshotNow()
    }

    // ---- the reconcile loop -------------------------------------------

    private fun networkAllowed(): Boolean = online && (!_settings.value.wifiOnly || !metered)

    /** Brings every wanted job in line with what the network and settings allow. */
    fun reconcile() {
        val allowed = networkAllowed()
        val now = System.currentTimeMillis()
        val wantedNow = synchronized(lock) { wanted.toSet() }
        for (id in wantedNow) {
            val state = runCatching { JobState.from(HydraNative.jobNumbers(engine, id)[0].toInt()) }.getOrNull() ?: continue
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

    private fun onFailed(id: Long, httpStatus: Int) {
        val permanent = httpStatus in 400..499 && httpStatus != 408 && httpStatus != 429
        synchronized(lock) {
            if (id !in wanted) return
            val n = (retries[id] ?: 0) + 1
            if (permanent || n > MAX_AUTO_RETRIES) {
                wanted -= id
                retries -= id
                retryAt -= id
                persistLocked()
                return
            }
            retries[id] = n
            retryAt[id] = System.currentTimeMillis() + minOf(60_000L, 2_000L shl n)
        }
    }

    private fun onCompleted(id: Long) {
        synchronized(lock) {
            retries -= id
            retryAt -= id
            if (id in saved || id in saving) return
            saving += id
        }
        snapshotSoon()
        scope.launch { saveToDownloads(id) }
    }

    // ---- moving finished files to Downloads/HydraNG --------------------

    private fun saveToDownloads(id: Long) {
        val strings = runCatching { HydraNative.jobStrings(engine, id) }.getOrNull()
        var uri: String? = null
        var name = "download"
        var existed = false
        if (strings != null) {
            val src = File(strings[1])
            name = src.name
            existed = src.exists()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && src.exists()) {
                uri = runCatching { copyToMediaStore(src) }
                    .onFailure { Log.w(TAG, "save to Downloads failed", it) }
                    .getOrNull()
                if (uri != null) src.delete()
            }
        }
        synchronized(lock) {
            saving -= id
            // Below Android 10 (or if the copy failed) the file stays in app storage.
            saved[id] = uri ?: ""
            wanted -= id
            persistLocked()
        }
        refresh()
        val first = synchronized(lock) { notifiedDone.add(id) }
        if (first && existed) Notifications.showCompleted(context, id, name)
    }

    private fun copyToMediaStore(src: File): String {
        val resolver = context.contentResolver
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(src.extension.lowercase()) ?: "application/octet-stream"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, src.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/HydraNG")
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
                    EventKind.FAILED -> onFailed(jobId, ev[9].toInt())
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
                val active = _items.value.any { it.state.isActive }
                if (active) refresh()
                // Retry timers and the periodic range-map snapshot.
                if (ticks % 5 == 0) {
                    val due = synchronized(lock) { retryAt.values.any { it <= System.currentTimeMillis() } }
                    if (due) reconcile()
                }
                if (active && ticks % 15 == 0) snapshotNow()
            }
        }
    }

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
        val allowed = networkAllowed()
        val list: List<DownloadItem> = ids.toList().mapNotNull { id: Long ->
            runCatching {
                val n = HydraNative.jobNumbers(engine, id)
                val s = HydraNative.jobStrings(engine, id)
                val state = JobState.from(n[0].toInt())
                synchronized(lock) {
                    val savedUri = saved[id]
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
                        wanted = id in wanted,
                        waitingForNetwork = id in wanted && !allowed && !state.isTerminal,
                        savedUri = savedUri?.ifBlank { null },
                        saving = id in saving,
                    )
                }
            }.getOrNull()
        }.sortedByDescending { item -> item.createdAtMs }
        _items.value = list
        Notifications.updateProgress(context, list)
    }

    // ---- network -------------------------------------------------------

    private fun watchNetwork() {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        cm.activeNetwork?.let { n ->
            currentNetwork = n
            val caps = cm.getNetworkCapabilities(n)
            online = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            metered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true
        }
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val previous = currentNetwork
                currentNetwork = network
                online = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                if (previous != null && previous != network) {
                    // Wi-Fi <-> mobile handover: sockets on the old network are
                    // dead. Pause running jobs; the PAUSED event resumes them on
                    // the new network from their range maps.
                    kickRunning()
                }
                scope.launch { reconcile() }
            }

            override fun onLost(network: Network) {
                if (network == currentNetwork) {
                    online = false
                    currentNetwork = null
                }
                scope.launch {
                    synchronized(lock) { retries.clear() }
                    reconcile()
                }
            }
        })
    }

    private fun kickRunning() {
        _items.value.filter { it.wanted && it.state.isActive }.forEach { item ->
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

    private fun persistLocked() {
        prefs.edit()
            .putStringSet("wanted", wanted.map { it.toString() }.toSet())
            .putStringSet("saved", saved.map { (k, v) -> "$k|$v" }.toSet())
            .apply()
    }

    private fun fileNameFromUrl(url: String): String {
        val path = url.substringBefore('?').substringBefore('#').trimEnd('/')
        val last = path.substringAfterLast('/')
        val decoded = runCatching { URLDecoder.decode(last, "UTF-8") }.getOrDefault(last)
        return decoded.ifBlank { "download.bin" }
    }

    private fun sanitize(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().take(150).ifBlank { "download.bin" }

    private fun uniqueFile(name: String): File {
        val base = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        val taken = _items.value.map { it.outputPath }.toSet()
        var candidate = File(workDir, name)
        var i = 1
        while (candidate.exists() || candidate.absolutePath in taken) {
            candidate = File(workDir, "$base ($i)$ext")
            i++
        }
        return candidate
    }

    fun reportError(message: String) {
        _errors.value = message
    }
}
