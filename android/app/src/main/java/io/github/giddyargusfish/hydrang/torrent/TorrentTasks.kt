package io.github.giddyargusfish.hydrang.torrent

import android.content.Context
import io.github.giddyargusfish.hydrang.AppLog
import io.github.giddyargusfish.hydrang.AppSettings
import io.github.giddyargusfish.hydrang.BtEncryption
import io.github.giddyargusfish.hydrang.BuildConfig
import io.github.giddyargusfish.hydrang.DownloadItem
import io.github.giddyargusfish.hydrang.JobKind
import io.github.giddyargusfish.hydrang.JobState
import io.github.giddyargusfish.hydrang.OutputFile
import io.github.giddyargusfish.hydrang.TaskEngine
import io.github.giddyargusfish.hydrang.TaskListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.AlertListener
import org.libtorrent4j.ErrorCode
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.TorrentStatus
import org.libtorrent4j.Vectors
import org.libtorrent4j.alerts.AddTorrentAlert
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.MetadataReceivedAlert
import org.libtorrent4j.alerts.SaveResumeDataAlert
import org.libtorrent4j.alerts.TorrentErrorAlert
import org.libtorrent4j.alerts.TorrentFinishedAlert
import org.libtorrent4j.swig.libtorrent
import org.libtorrent4j.swig.settings_pack
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** One file inside a torrent, for the file-selection list. */
data class TorrentFile(val index: Int, val path: String, val size: Long, val done: Long, val wanted: Boolean)

private class TorrentJob(
    val id: Long,
    /** Info-hash (best of v1/v2), hex. */
    var hash: String,
    var name: String,
    /** The magnet link, or "" when the job came from a .torrent file. */
    val magnet: String,
    var state: JobState = JobState.CREATED,
    var error: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    var startedAt: Long = 0,
    var finishedAt: Long = 0,
    var total: Long = 0,
    var done: Long = 0,
    /** Files the user unticked. */
    var skipped: Set<Int> = emptySet(),
    var speedLimit: Long = 0,
    /** The finished files were copied out of app storage. */
    var saved: Boolean = false,
    /** Seeding stopped (ratio/time reached, or seeding is off). */
    var seedDone: Boolean = false,
    var uploaded: Long = 0,
    var seedStartedAt: Long = 0,
    // Live values, not persisted.
    var down: Long = 0,
    var up: Long = 0,
    var peers: Int = 0,
    var seeds: Int = 0,
    var detail: String = "",
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("hash", hash).put("name", name).put("magnet", magnet)
        .put("state", state.name).put("error", error).put("createdAt", createdAt).put("startedAt", startedAt)
        .put("finishedAt", finishedAt).put("total", total).put("done", done).put("skipped", JSONArray(skipped.toList()))
        .put("speedLimit", speedLimit).put("saved", saved).put("seedDone", seedDone).put("uploaded", uploaded)
        .put("seedStartedAt", seedStartedAt)

    companion object {
        fun fromJson(o: JSONObject): TorrentJob {
            val st = runCatching { JobState.valueOf(o.optString("state")) }.getOrDefault(JobState.PAUSED)
            val sk = o.optJSONArray("skipped")?.let { a -> (0 until a.length()).map { a.optInt(it) }.toSet() } ?: emptySet()
            return TorrentJob(
                id = o.getLong("id"), hash = o.optString("hash"), name = o.optString("name"), magnet = o.optString("magnet"),
                state = if (st.isActive) JobState.PAUSED else st, error = o.optString("error"),
                createdAt = o.optLong("createdAt"), startedAt = o.optLong("startedAt"), finishedAt = o.optLong("finishedAt"),
                total = o.optLong("total"), done = o.optLong("done"), skipped = sk, speedLimit = o.optLong("speedLimit"),
                saved = o.optBoolean("saved"), seedDone = o.optBoolean("seedDone"), uploaded = o.optLong("uploaded"),
                seedStartedAt = o.optLong("seedStartedAt"),
            )
        }
    }
}

/**
 * BitTorrent through libtorrent (libtorrent4j). One session for the
 * process; each job keeps its data in its own folder under [root] plus its
 * .torrent (or magnet) and libtorrent resume data, so pause/resume and
 * process death pick up where they left off. DownloadManager decides when a
 * job should run ("wanted", queues, network rules); this class only drives
 * libtorrent. Finished files are copied out by DownloadManager; seeding
 * continues from app storage until the ratio or time limit, then the local
 * copy is removed.
 */
class TorrentTasks(
    private val context: Context,
    private val root: File,
    private val listener: TaskListener,
    private val settings: () -> AppSettings,
) : TaskEngine {
    override val kind = JobKind.TORRENT
    override val idBase = TaskEngine.TORRENT_BASE

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val jobs = LinkedHashMap<Long, TorrentJob>()
    private val handles = HashMap<Long, TorrentHandle>()
    private val store = File(context.filesDir, "hydrang-torrent-jobs.json")
    private val _rows = MutableStateFlow<List<DownloadItem>>(emptyList())
    override val rows: StateFlow<List<DownloadItem>> = _rows.asStateFlow()

    @Volatile private var session: SessionManager? = null
    @Volatile private var networkAllowed = true
    @Volatile var initError: String? = null
        private set

    init {
        root.mkdirs()
        runCatching {
            if (store.exists()) {
                val a = JSONArray(store.readText())
                for (i in 0 until a.length()) TorrentJob.fromJson(a.getJSONObject(i)).let { jobs[it.id] = it }
            }
        }.onFailure { AppLog.w("torrent job list unreadable: ${it.message}") }
        publish()
        // Unfinished or still-seeding torrents need the session at start-up.
        if (jobs.values.any { it.state != JobState.COMPLETED || (!it.seedDone && settings().btSeed) }) {
            scope.launch { runCatching { ensureSession() } }
        }
        startTicker()
    }

    private fun dirOf(id: Long) = File(root, (id - idBase).toString())
    private fun dataDir(id: Long) = File(dirOf(id), "data")
    private fun torrentFile(id: Long) = File(dirOf(id), "meta.torrent")
    private fun resumeFile(id: Long) = File(dirOf(id), "resume.dat")

    // ---- session ---------------------------------------------------------

    @Synchronized
    private fun ensureSession(): SessionManager {
        session?.let { return it }
        try {
            val sm = SessionManager(false)
            sm.addListener(alerts)
            sm.start(SessionParams(buildSettings(settings())))
            session = sm
            initError = null
            AppLog.i("BitTorrent session started (libtorrent4j)")
            synchronized(lock) { jobs.values.toList() }.forEach { j -> addToSession(j, paused = true) }
            if (!networkAllowed) sm.pause()
            return sm
        } catch (t: Throwable) {
            initError = t.message ?: t.javaClass.simpleName
            AppLog.e("BitTorrent session failed to start: $initError")
            throw t
        }
    }

    private fun handleOf(id: Long): TorrentHandle? = synchronized(lock) { handles[id] }?.takeIf { it.isValid }

    private fun buildSettings(s: AppSettings): SettingsPack {
        val p = SettingsPack()
        val enc = when (s.btEncryption) {
            BtEncryption.REQUIRE -> settings_pack.enc_policy.pe_forced.swigValue()
            BtEncryption.PREFER -> settings_pack.enc_policy.pe_enabled.swigValue()
            BtEncryption.DISABLE -> settings_pack.enc_policy.pe_disabled.swigValue()
        }
        p.setBoolean(settings_pack.bool_types.enable_dht.swigValue(), s.btDht)
        p.setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), s.btLsd)
        p.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), s.btUpnp)
        p.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), s.btUpnp)
        p.setInteger(settings_pack.int_types.in_enc_policy.swigValue(), enc)
        p.setInteger(settings_pack.int_types.out_enc_policy.swigValue(), enc)
        p.connectionsLimit(s.btMaxPeers)
        p.downloadRateLimit(s.btDownBps.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        p.uploadRateLimit(s.btUpBps.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        // HydraNG starts and stops torrents itself; no libtorrent queueing.
        p.activeDownloads(-1)
        p.activeSeeds(-1)
        p.activeLimit(-1)
        val port = s.btListenPort
        p.listenInterfaces("0.0.0.0:$port,[::]:$port")
        p.setString(settings_pack.string_types.user_agent.swigValue(), "HydraNG/${BuildConfig.VERSION_NAME} libtorrent")
        return p
    }

    override fun applySettings(settings: AppSettings) {
        val sm = session ?: return
        runCatching { sm.applySettings(buildSettings(settings)) }.onFailure { AppLog.w("torrent settings: ${it.message}") }
        synchronized(lock) { handles.entries.toList() }.forEach { (id, h) ->
            runCatching {
                if (settings.btSequential) h.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD) else h.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                h.swig().set_max_connections(settings.btPeersPerTorrent)
                val lim = synchronized(lock) { jobs[id]?.speedLimit } ?: 0
                h.setDownloadLimit(lim.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().takeIf { it > 0 } ?: -1)
            }
        }
    }

    /** Wi-Fi-only, quota and the download window apply to seeding as well. */
    fun setNetworkAllowed(allowed: Boolean) {
        if (networkAllowed == allowed) return
        networkAllowed = allowed
        val sm = session ?: return
        runCatching { if (allowed) sm.resume() else sm.pause() }
    }

    private fun addToSession(j: TorrentJob, paused: Boolean) {
        val sm = session ?: return
        if (handleOf(j.id) != null) return
        if (j.state == JobState.COMPLETED && (j.seedDone || j.saved && !settings().btSeed)) return
        val params = loadParams(j) ?: return
        val s = settings()
        params.setSavePath(dataDir(j.id).apply { mkdirs() }.absolutePath)
        var flags = params.getFlags().and_(TorrentFlags.AUTO_MANAGED.inv())
        flags = if (paused) flags.or_(TorrentFlags.PAUSED) else flags.and_(TorrentFlags.PAUSED.inv())
        if (s.btSequential) flags = flags.or_(TorrentFlags.SEQUENTIAL_DOWNLOAD)
        params.setFlags(flags)
        params.setMaxConnections(s.btPeersPerTorrent)
        if (j.speedLimit > 0) params.setDownloadLimit(j.speedLimit.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        val ti = params.getTorrentInfo()
        if (ti != null && ti.isValid && j.skipped.isNotEmpty()) {
            params.filePriorities(Array(ti.numFiles()) { if (it in j.skipped) Priority.IGNORE else Priority.DEFAULT })
        }
        SessionHandle(sm.swig()).asyncAddTorrent(params)
    }

    /** Resume data first, then the saved .torrent, then the magnet. */
    private fun loadParams(j: TorrentJob): AddTorrentParams? {
        val resume = resumeFile(j.id)
        if (resume.exists()) {
            val p = runCatching {
                val ec = org.libtorrent4j.swig.error_code()
                val raw = libtorrent.read_resume_data_ex(Vectors.bytes2byte_vector(resume.readBytes()), ec)
                if (ec.value() != 0) error(ec.message())
                AddTorrentParams(raw)
            }.onFailure { AppLog.w("${j.name}: resume data unusable (${it.message}), checking files again") }.getOrNull()
            if (p != null) return p
        }
        val tf = torrentFile(j.id)
        if (tf.exists()) {
            return runCatching { AddTorrentParams().apply { setTorrentInfo(TorrentInfo(tf)) } }
                .onFailure { AppLog.w("${j.name}: .torrent unreadable: ${it.message}") }.getOrNull()
        }
        if (j.magnet.isNotBlank()) return runCatching { AddTorrentParams.parseMagnetUri(j.magnet) }.getOrNull()
        return null
    }

    // ---- alerts --------------------------------------------------------------

    private val alerts = object : AlertListener {
        override fun types(): IntArray = intArrayOf(
            AlertType.ADD_TORRENT.swig(), AlertType.METADATA_RECEIVED.swig(), AlertType.TORRENT_FINISHED.swig(),
            AlertType.SAVE_RESUME_DATA.swig(), AlertType.TORRENT_ERROR.swig(),
        )

        override fun alert(alert: Alert<*>) {
            runCatching {
                when (alert) {
                    is AddTorrentAlert -> onAdded(alert)
                    is MetadataReceivedAlert -> onMetadata(alert.handle())
                    is TorrentFinishedAlert -> onFinished(alert.handle())
                    is SaveResumeDataAlert -> onResumeData(alert)
                    is TorrentErrorAlert -> onError(alert.handle(), alert.error())
                    else -> Unit
                }
            }.onFailure { AppLog.w("torrent alert ${alert.type()}: ${it.message}") }
        }
    }

    private fun hashOf(h: TorrentHandle): String = runCatching { h.status().getInfoHashes().getBest().toHex() }.getOrDefault("")

    private fun jobFor(h: TorrentHandle): TorrentJob? {
        val hash = hashOf(h)
        return synchronized(lock) { jobs.values.firstOrNull { it.hash.equals(hash, true) } }
    }

    private fun onAdded(a: AddTorrentAlert) {
        val err: ErrorCode = a.error()
        val h = a.handle()
        val j = if (h.isValid) jobFor(h) else null
        if (err.isError || j == null) {
            if (err.isError) AppLog.w("torrent add failed: ${err.getMessage()}")
            return
        }
        synchronized(lock) { handles[j.id] = h }
        if (h.torrentFile() != null) onMetadata(h)
        if (synchronized(lock) { j.state.isActive }) runCatching { h.resume() }
        publish()
    }

    private fun onMetadata(h: TorrentHandle) {
        val j = jobFor(h) ?: return
        val ti = h.torrentFile() ?: return
        val tf = torrentFile(j.id)
        if (!tf.exists()) runCatching {
            val bytes = Vectors.byte_vector2bytes(libtorrent.write_torrent_file_buf_ex(AddTorrentParams().apply { setTorrentInfo(ti) }.swig()))
            tf.parentFile?.mkdirs()
            tf.writeBytes(bytes)
        }.onFailure { AppLog.w("could not keep ${j.name}.torrent: ${it.message}") }
        synchronized(lock) {
            j.name = ti.name().ifBlank { j.name }
            j.total = ti.totalSize()
            if (j.skipped.isNotEmpty()) {
                h.prioritizeFiles(Array(ti.numFiles()) { if (it in j.skipped) Priority.IGNORE else Priority.DEFAULT })
            }
        }
        h.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
        persist()
        publish()
    }

    private fun onFinished(h: TorrentHandle) {
        val j = jobFor(h) ?: return
        val first = synchronized(lock) {
            if (j.state == JobState.COMPLETED) return@synchronized false
            j.state = JobState.COMPLETED
            j.finishedAt = System.currentTimeMillis()
            j.seedStartedAt = j.finishedAt
            j.down = 0
            j.error = ""
            j.detail = ""
            true
        }
        runCatching { h.saveResumeData(TorrentHandle.SAVE_INFO_DICT) }
        if (!settings().btSeed) runCatching { h.pause() }
        persist()
        publish()
        if (first) listener.onTaskCompleted(j.id)
    }

    private fun onResumeData(a: SaveResumeDataAlert) {
        val h = a.handle()
        val j = jobFor(h) ?: return
        runCatching {
            val bytes = AddTorrentParams.writeResumeDataBuf(a.params())
            val f = resumeFile(j.id)
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeBytes(bytes)
            tmp.renameTo(f)
        }.onFailure { AppLog.w("${j.name}: resume data not saved: ${it.message}") }
    }

    private fun onError(h: TorrentHandle, e: ErrorCode) {
        val j = jobFor(h) ?: return
        synchronized(lock) {
            if (j.state == JobState.COMPLETED) return
            j.state = JobState.FAILED
            j.error = e.getMessage().take(300)
            j.down = 0
        }
        runCatching { h.pause() }
        persist()
        publish()
        // Disk full, permission… a retry later may help.
        listener.onTaskFailed(j.id, "${j.name}: ${e.getMessage()}", permanent = false)
    }

    // ---- adding -------------------------------------------------------------

    /** Adds a magnet link, or downloads an http(s) .torrent and adds that. Returns the job id. */
    fun addLink(link: String): Long {
        val t = link.trim()
        if (t.startsWith("magnet:?", true)) {
            val p = runCatching { AddTorrentParams.parseMagnetUri(t) }.getOrElse { error("Not a valid magnet link") }
            val hash = p.getInfoHashes().getBest().toHex()
            require(hash.isNotBlank() && !p.getInfoHashes().getBest().isAllZeros) { "The magnet link has no info-hash" }
            val dn = p.getName().ifBlank { "magnet:" + hash.take(12) }
            return newJob(hash, dn, t, null)
        }
        require(t.startsWith("http://", true) || t.startsWith("https://", true)) { "Enter a magnet link or a .torrent address" }
        val bytes = fetchTorrent(t)
        val tmp = File(context.cacheDir, "dl-${System.currentTimeMillis()}.torrent")
        tmp.writeBytes(bytes)
        return try { addFile(tmp) } finally { tmp.delete() }
    }

    /** Adds a .torrent file. Returns the job id. */
    fun addFile(file: File): Long {
        val ti = runCatching { TorrentInfo(file) }.getOrElse { error("Not a valid .torrent file") }
        require(ti.isValid) { "Not a valid .torrent file" }
        val hash = ti.infoHashes().getBest().toHex()
        return newJob(hash, ti.name().ifBlank { file.nameWithoutExtension }, "", file).also { id ->
            synchronized(lock) { jobs[id]?.total = ti.totalSize() }
        }
    }

    private fun newJob(hash: String, name: String, magnet: String, torrent: File?): Long {
        val id = synchronized(lock) {
            jobs.values.firstOrNull { it.hash.equals(hash, true) }?.let { error("This torrent is already in the list: ${it.name}") }
            val next = (jobs.keys.maxOrNull() ?: idBase) + 1
            jobs[next] = TorrentJob(next, hash, name, magnet)
            next
        }
        dataDir(id).mkdirs()
        torrent?.copyTo(torrentFile(id), overwrite = true)
        persist()
        publish()
        scope.launch {
            runCatching { ensureSession() }.onSuccess {
                synchronized(lock) { jobs[id] }?.let { addToSession(it, paused = true) }
            }
        }
        return id
    }

    private fun fetchTorrent(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 20_000
        c.readTimeout = 30_000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "HydraNG/${BuildConfig.VERSION_NAME}")
        try {
            if (c.responseCode !in 200..299) error("The server answered HTTP ${c.responseCode}")
            val bytes = c.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > 20 * 1024 * 1024) error("The .torrent file is too large")
                }
                out.toByteArray()
            }
            return bytes
        } finally {
            c.disconnect()
        }
    }

    // ---- TaskEngine ---------------------------------------------------------

    override fun state(id: Long): JobState? = synchronized(lock) { jobs[id]?.state }

    override fun start(id: Long) {
        val j = synchronized(lock) { jobs[id] } ?: return
        synchronized(lock) {
            if (j.state == JobState.COMPLETED) return
            j.state = JobState.RESOLVING
            j.error = ""
            j.detail = "Starting"
            if (j.startedAt == 0L) j.startedAt = System.currentTimeMillis()
        }
        publish()
        scope.launch {
            runCatching { ensureSession() }.onFailure {
                synchronized(lock) { j.state = JobState.FAILED; j.error = "BitTorrent engine: ${it.message}" }
                publish()
                listener.onTaskFailed(id, "${j.name}: BitTorrent engine failed to start", permanent = true)
                return@launch
            }
            val h = handleOf(id)
            if (h == null) addToSession(j, paused = false) else runCatching { h.resume() }
        }
    }

    override fun pause(id: Long) {
        val j = synchronized(lock) { jobs[id] } ?: return
        synchronized(lock) {
            if (j.state != JobState.COMPLETED && j.state != JobState.FAILED) j.state = JobState.PAUSED
            j.down = 0
            j.detail = ""
        }
        handleOf(id)?.let { h ->
            runCatching {
                if (j.state != JobState.COMPLETED) h.pause()
                h.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
            }
        }
        persist()
        publish()
    }

    override fun remove(id: Long, deleteFile: Boolean) {
        val h = handleOf(id)
        synchronized(lock) {
            jobs.remove(id)
            handles.remove(id)
        }
        if (h != null) runCatching { session?.remove(h) }
        // The folder holds only this torrent's data, metadata and resume data.
        scope.launch {
            delay(1500)
            dirOf(id).deleteRecursively()
        }
        persist()
        publish()
    }

    override fun outputs(id: Long): List<OutputFile> {
        val j = synchronized(lock) { jobs[id] } ?: return emptyList()
        val ti = handleOf(id)?.torrentFile() ?: torrentFile(id).takeIf { it.exists() }?.let { runCatching { TorrentInfo(it) }.getOrNull() } ?: return emptyList()
        val fs = ti.files()
        return (0 until fs.numFiles()).filter { it !in j.skipped && !fs.padFileAt(it) }.map { i ->
            val rel = fs.filePath(i)
            OutputFile(File(dataDir(id), rel), rel.substringBeforeLast('/', "").substringBeforeLast(File.separatorChar, ""))
        }
    }

    override fun onSaved(id: Long) {
        val seed = settings().btSeed
        synchronized(lock) { jobs[id]?.saved = true }
        if (!seed) finishSeeding(id, "seeding is off")
        persist()
    }

    override fun setSpeedLimit(id: Long, bps: Long) {
        synchronized(lock) { jobs[id]?.speedLimit = bps }
        handleOf(id)?.let { runCatching { it.setDownloadLimit(bps.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().takeIf { v -> v > 0 } ?: -1) } }
        persist()
    }

    override fun snapshot() {
        synchronized(lock) { handles.values.toList() }.forEach { h -> runCatching { h.saveResumeData(TorrentHandle.SAVE_INFO_DICT) } }
        persist()
    }

    // ---- torrent-only actions --------------------------------------------------

    /** Re-hashes the data on disk (desktop "Redownload" for a torrent). */
    fun recheck(id: Long) {
        val j = synchronized(lock) { jobs[id] } ?: return
        synchronized(lock) {
            if (j.state == JobState.COMPLETED && j.saved) return
            j.state = JobState.VERIFYING
            j.detail = "Checking files"
        }
        publish()
        scope.launch {
            runCatching { ensureSession() }
            val h = handleOf(id) ?: run { addToSession(j, paused = false); return@launch }
            runCatching { h.forceRecheck(); h.resume() }
        }
    }

    fun files(id: Long): List<TorrentFile> {
        val j = synchronized(lock) { jobs[id] } ?: return emptyList()
        val h = handleOf(id)
        val ti = h?.torrentFile() ?: torrentFile(id).takeIf { it.exists() }?.let { runCatching { TorrentInfo(it) }.getOrNull() } ?: return emptyList()
        val progress = runCatching { h?.fileProgress(TorrentHandle.PIECE_GRANULARITY) }.getOrNull()
        val fs = ti.files()
        return (0 until fs.numFiles()).filter { !fs.padFileAt(it) }.map { i ->
            TorrentFile(i, fs.filePath(i), fs.fileSize(i), progress?.getOrNull(i) ?: 0, i !in j.skipped)
        }
    }

    fun setWanted(id: Long, wanted: Set<Int>) {
        val j = synchronized(lock) { jobs[id] } ?: return
        val h = handleOf(id)
        val n = h?.torrentFile()?.numFiles() ?: files(id).maxOfOrNull { it.index + 1 } ?: 0
        synchronized(lock) { j.skipped = (0 until n).filter { it !in wanted }.toSet() }
        h?.let { runCatching { it.prioritizeFiles(Array(n) { i -> if (i in wanted) Priority.DEFAULT else Priority.IGNORE }) } }
        persist()
        publish()
    }

    fun magnetOf(id: Long): String? = handleOf(id)?.let { runCatching { it.makeMagnetUri() }.getOrNull() }
        ?: synchronized(lock) { jobs[id]?.magnet?.ifBlank { null } }

    /** True while a finished torrent is still seeding (keeps the service alive). */
    fun seedingCount(): Int = synchronized(lock) { jobs.values.count { it.state == JobState.COMPLETED && !it.seedDone && handles[it.id] != null } }

    private fun finishSeeding(id: Long, why: String) {
        val j = synchronized(lock) { jobs[id] } ?: return
        val h = handleOf(id)
        synchronized(lock) {
            j.seedDone = true
            j.up = 0
            j.detail = ""
            handles.remove(id)
        }
        if (h != null) runCatching { session?.remove(h) }
        if (j.saved) {
            // The files live in Downloads now; drop the app-storage copy.
            scope.launch {
                delay(1500)
                dataDir(id).deleteRecursively()
            }
        }
        AppLog.i("${j.name}: stopped seeding ($why)")
        persist()
        publish()
    }

    // ---- polling ---------------------------------------------------------------

    private fun startTicker() {
        scope.launch {
            var n = 0
            while (isActive) {
                delay(1000)
                n++
                if (session == null) continue
                val s = settings()
                for ((id, h) in synchronized(lock) { handles.entries.map { it.key to it.value } }) {
                    if (!h.isValid) continue
                    val st = runCatching { h.status() }.getOrNull() ?: continue
                    val j = synchronized(lock) { jobs[id] } ?: continue
                    update(j, st)
                    if (j.state == JobState.COMPLETED && !j.seedDone && j.saved) {
                        val ratio = if (j.total > 0) j.uploaded.toDouble() / j.total else 0.0
                        val minutes = (System.currentTimeMillis() - j.seedStartedAt) / 60_000
                        when {
                            !s.btSeed -> finishSeeding(id, "seeding is off")
                            s.btSeedRatio > 0 && ratio >= s.btSeedRatio -> finishSeeding(id, "ratio %.2f reached".format(ratio))
                            s.btSeedMinutes > 0 && minutes >= s.btSeedMinutes -> finishSeeding(id, "seed time reached")
                        }
                    }
                    if (n % 60 == 0 && h.needSaveResumeData()) runCatching { h.saveResumeData(TorrentHandle.SAVE_INFO_DICT) }
                }
                publish()
                listener.onTaskChanged()
                if (n % 30 == 0) persist()
            }
        }
    }

    private fun update(j: TorrentJob, st: TorrentStatus) {
        synchronized(lock) {
            j.down = st.downloadPayloadRate().toLong()
            j.up = st.uploadPayloadRate().toLong()
            j.peers = st.numPeers()
            j.seeds = st.numSeeds()
            if (st.hasMetadata()) {
                j.total = st.totalWanted()
                j.done = st.totalWantedDone()
            }
            j.uploaded = maxOf(j.uploaded, st.allTimeUpload())
            if (j.state == JobState.COMPLETED) {
                val ratio = if (j.total > 0) j.uploaded.toDouble() / j.total else 0.0
                j.detail = if (!j.seedDone && j.up > 0 || !j.seedDone && j.peers > 0) "Seeding · ratio %.2f".format(ratio) else ""
                return
            }
            if (j.state == JobState.PAUSED || j.state == JobState.FAILED) return
            val paused = st.flags().and_(TorrentFlags.PAUSED).non_zero()
            if (paused) return
            when (st.state()) {
                TorrentStatus.State.DOWNLOADING_METADATA -> { j.state = JobState.RESOLVING; j.detail = "Fetching metadata · ${j.peers} peers" }
                TorrentStatus.State.CHECKING_FILES, TorrentStatus.State.CHECKING_RESUME_DATA -> { j.state = JobState.VERIFYING; j.detail = "Checking files" }
                TorrentStatus.State.DOWNLOADING -> { j.state = JobState.DOWNLOADING; j.detail = "${j.seeds} seeds · ${j.peers} peers" }
                TorrentStatus.State.FINISHED, TorrentStatus.State.SEEDING -> Unit // TorrentFinishedAlert completes it
                else -> Unit
            }
        }
    }

    // ---- list rows ---------------------------------------------------------------

    private fun publish() {
        val list = synchronized(lock) {
            jobs.values.map { j ->
                val eta = if (j.down > 0 && j.total > j.done) (j.total - j.done) / j.down else 0
                DownloadItem(
                    id = j.id, url = j.magnet.ifBlank { "torrent:" + j.hash }, fileName = j.name,
                    outputPath = dataDir(j.id).absolutePath, state = j.state, errorMessage = j.error,
                    downloaded = j.done, total = j.total, bytesPerSecond = j.down, etaSeconds = eta,
                    connections = j.peers.toLong(), createdAtMs = j.createdAt, startedAtMs = j.startedAt,
                    finishedAtMs = j.finishedAt, wanted = false, waitingForNetwork = false, savedUri = null, saving = false,
                    kind = JobKind.TORRENT, detail = j.detail,
                    extra = buildMap {
                        put("Info-hash", j.hash)
                        put("Peers", "${j.peers} (${j.seeds} seeds)")
                        if (j.up > 0) put("Upload rate", "${j.up / 1024} KB/s")
                        put("Uploaded", "${j.uploaded / 1024 / 1024} MB")
                        if (j.skipped.isNotEmpty()) put("Skipped files", j.skipped.size.toString())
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

    companion object {
        /**
         * Builds a .torrent for [source] (a file or folder in app storage) and
         * returns its bencoded bytes. [trackers] one per line; [webSeeds] likewise.
         */
        fun create(
            source: File,
            trackers: List<String>,
            webSeeds: List<String>,
            comment: String,
            private: Boolean,
            onProgress: (Int, Int) -> Unit = { _, _ -> },
        ): ByteArray {
            val b = TorrentBuilder().path(source).creator("HydraNG ${BuildConfig.VERSION_NAME}")
                .creationDate(System.currentTimeMillis() / 1000).setPrivate(private)
            if (comment.isNotBlank()) b.comment(comment)
            trackers.map { it.trim() }.filter { it.isNotEmpty() }.forEachIndexed { tier, t -> b.addTracker(t, tier) }
            webSeeds.map { it.trim() }.filter { it.isNotEmpty() }.forEach { b.addUrlSeed(it) }
            b.listener(object : TorrentBuilder.Listener {
                override fun accept(filename: String): Boolean = true
                override fun progress(piece: Int, total: Int) = onProgress(piece, total)
            })
            return b.generate().entry().bencode()
        }
    }
}
