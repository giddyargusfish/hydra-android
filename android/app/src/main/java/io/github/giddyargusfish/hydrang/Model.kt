package io.github.giddyargusfish.hydrang

import org.json.JSONArray
import org.json.JSONObject

/*
 * HydraNG's own data model: categories, queues and their schedules, speed
 * profiles, site logins, per-job metadata and the app settings. Written for
 * HydraNG; the desktop app's behaviour (category names and their file types,
 * queue/scheduler fields, speed profiles) was used as the reference, not its
 * code.
 */

/** A download category: a name, the file extensions it claims, built-in or user-made. */
data class Category(val name: String, val exts: List<String>, val builtin: Boolean = true)

object Categories {
    const val GENERAL = "General"
    const val AI = "AI & Datasets"
    const val PROGRAMS = "Programs"

    private fun e(s: String) = s.split(' ').filter { it.isNotBlank() }

    /** The stock list, in the order the drawer shows it. Extension lists are data re-typed for HydraNG. */
    val defaults: List<Category> = listOf(
        Category("Compressed", e("zip rar 7z gz gzip bz2 tar arj lzh sit sitx sea ace z xz zst tgz")),
        Category("Documents", e("doc docx pdf ppt pptx pps txt rtf odt ods odp xls xlsx csv epub chm djvu md")),
        Category("Music", e("mp3 aac m4a wav wma ogg oga opus flac aif aiff mpa ra mid midi")),
        Category(PROGRAMS, e("exe msi msu dmg pkg deb rpm appimage apk apks xapk aab bin img iso")),
        Category("Video", e("avi mp4 mkv mov mpg mpeg wmv flv m4v webm rm rmvb ogv 3gp asf qt ts m3u8 mpd")),
        Category(
            AI,
            e(
                "safetensors gguf ggml onnx pt pth ckpt pb tflite h5 hdf5 keras npy npz pkl mlmodel " +
                    "mlpackage caffemodel parquet pq arrow feather avro orc tfrecord jsonl ndjson",
            ),
        ),
    )

    /** Category for a file name. Names without an extension are usually executables. */
    fun forName(fileName: String, cats: List<Category>): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty() || ext == fileName.lowercase()) {
            return if (cats.any { it.name == PROGRAMS }) PROGRAMS else GENERAL
        }
        // Double extensions such as .tar.gz are claimed by their last part.
        return cats.firstOrNull { ext in it.exts }?.name ?: GENERAL
    }

    fun toJson(list: List<Category>) = JSONArray().apply {
        list.forEach { c ->
            put(JSONObject().put("name", c.name).put("exts", JSONArray(c.exts)).put("builtin", c.builtin))
        }
    }

    fun fromJson(a: JSONArray?): List<Category>? {
        if (a == null) return null
        return (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val exts = o.optJSONArray("exts")
            Category(
                o.optString("name"),
                if (exts == null) emptyList() else (0 until exts.length()).map { exts.optString(it) },
                o.optBoolean("builtin", false),
            )
        }.filter { it.name.isNotBlank() }
    }

    /** "zip, .rar 7z" -> [zip, rar, 7z] */
    fun parseExts(text: String): List<String> =
        text.split(' ', ',', ';', '\n', '\t').map { it.trim().trimStart('.').lowercase() }.filter { it.isNotEmpty() }.distinct()
}

/** A queue's schedule: start/stop wall-clock times, days, retries, what to do when done. */
data class Schedule(
    val startEnabled: Boolean = false,
    val startAt: String = "23:00",
    /** Start once at the next [startAt] instead of on [days]. */
    val once: Boolean = false,
    /** Monday first. */
    val days: List<Boolean> = List(7) { true },
    val stopEnabled: Boolean = false,
    val stopAt: String = "07:30",
    val retriesEnabled: Boolean = false,
    val retries: Int = 10,
    val whenDone: WhenDone = WhenDone.NOTIFY,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("startEnabled", startEnabled).put("startAt", startAt).put("once", once)
        .put("days", JSONArray(days)).put("stopEnabled", stopEnabled).put("stopAt", stopAt)
        .put("retriesEnabled", retriesEnabled).put("retries", retries).put("whenDone", whenDone.name)

    companion object {
        fun fromJson(o: JSONObject?): Schedule {
            if (o == null) return Schedule()
            val d = o.optJSONArray("days")
            return Schedule(
                startEnabled = o.optBoolean("startEnabled"),
                startAt = o.optString("startAt", "23:00"),
                once = o.optBoolean("once"),
                days = if (d == null || d.length() != 7) List(7) { true } else List(7) { d.optBoolean(it, true) },
                stopEnabled = o.optBoolean("stopEnabled"),
                stopAt = o.optString("stopAt", "07:30"),
                retriesEnabled = o.optBoolean("retriesEnabled"),
                retries = o.optInt("retries", 10).coerceIn(1, 99),
                whenDone = runCatching { WhenDone.valueOf(o.optString("whenDone")) }.getOrDefault(WhenDone.NOTIFY),
            )
        }

        /** "HH:MM" -> minutes after midnight, or null. */
        fun minutes(hhmm: String): Int? {
            val parts = hhmm.trim().split(':')
            if (parts.size != 2) return null
            val h = parts[0].toIntOrNull() ?: return null
            val m = parts[1].toIntOrNull() ?: return null
            if (h !in 0..23 || m !in 0..59) return null
            return h * 60 + m
        }
    }
}

/** What happens when every file in a queue is done. Desktop's shut-down/log-off have no phone equivalent. */
enum class WhenDone(val label: String) {
    NOTHING("Do nothing"),
    NOTIFY("Show a notification"),
    NOTIFY_SOUND("Notification and sound"),
    STOP_SERVICE("Close HydraNG's background service"),
}

data class QueueDef(
    val name: String,
    val filesAtOnce: Int = 2,
    val schedule: Schedule = Schedule(),
    val builtin: Boolean = false,
    /** Persisted so a running queue keeps going after the process is restarted. */
    val running: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().put("name", name).put("filesAtOnce", filesAtOnce)
        .put("schedule", schedule.toJson()).put("builtin", builtin).put("running", running)

    companion object {
        const val MAIN = "Main download queue"
        const val SYNC = "Synchronization queue"
        val defaults = listOf(QueueDef(MAIN, 2, builtin = true), QueueDef(SYNC, 2, builtin = true))

        fun fromJson(o: JSONObject): QueueDef = QueueDef(
            name = o.optString("name"),
            filesAtOnce = o.optInt("filesAtOnce", 2).coerceIn(1, 16),
            schedule = Schedule.fromJson(o.optJSONObject("schedule")),
            builtin = o.optBoolean("builtin"),
            running = o.optBoolean("running"),
        )
    }
}

data class SpeedProfile(val name: String, val bps: Long)

data class SiteLogin(val host: String, val user: String, val password: String)

enum class ThemeMode(val label: String) { SYSTEM("System default"), LIGHT("Light"), DARK("Dark") }

/** Accent palettes (Settings > Appearance). HYDRA is the desktop's blue. */
enum class Palette(val label: String) { HYDRA("Hydra"), OCEAN("Ocean"), FOREST("Forest"), PLUM("Plum"), SUNSET("Sunset") }

/** What kind of link the Add Download dialog treats the text as. */
enum class LinkType(val label: String) { AUTO("Auto"), FILE("File"), VIDEO("YouTube"), TORRENT("Torrent") }

/** yt-dlp release channel for self-updates. */
enum class YtdlpChannel(val label: String, val repo: String) {
    STABLE("Stable", "yt-dlp/yt-dlp"),
    NIGHTLY("Nightly", "yt-dlp/yt-dlp-nightly-builds"),
    MASTER("Master", "yt-dlp/yt-dlp-master-builds"),
}

/** BitTorrent protocol encryption, as libtorrent's in/out policies. */
enum class BtEncryption(val label: String) { PREFER("Prefer encryption"), REQUIRE("Require encryption"), DISABLE("Disable encryption") }

enum class DuplicateAction(val label: String) {
    ASK("Ask me"),
    RENAME("Add a number to the name"),
    OVERWRITE("Overwrite the existing file"),
    SKIP("Skip the new download"),
}

enum class ProxyType(val label: String, val ffi: Int) {
    NONE("No proxy", 0), HTTP("HTTP", 1), SOCKS4("SOCKS4", 2), SOCKS4A("SOCKS4a", 3), SOCKS5("SOCKS5", 4)
}

enum class LayoutMode(val label: String) { AUTO("Automatic"), LIST("List"), TABLE("Table") }

enum class SortKey(val label: String) {
    ADDED("By order of addition"), NAME("File name"), SIZE("Size"), STATUS("Status"),
    TIME_LEFT("Time left"), RATE("Transfer rate"), LAST_TRY("Last try"), QUEUE("Queue"),
}

/** Table columns, as on the desktop. */
enum class Column(val label: String, val widthDp: Int) {
    NAME("File Name", 220), QUEUE("Q", 44), SIZE("Size", 90), STATUS("Status", 120),
    TIME_LEFT("Time left", 90), RATE("Transfer rate", 100), DOWNLOADED("Downloaded", 100), LAST_TRY("Last Try", 130),
    TYPE("Type", 80), DESCRIPTION("Description", 160),
}

enum class ChecksumAlgo(val label: String, val ffi: Int, val javaName: String?, val hexLen: Int) {
    NONE("None", 0, null, 0),
    MD5("MD5", 1, "MD5", 32),
    SHA1("SHA-1", 2, "SHA-1", 40),
    SHA256("SHA-256", 3, "SHA-256", 64),
    SHA512("SHA-512", 4, "SHA-512", 128),
    BLAKE3("BLAKE3", 5, null, 64);

    companion object {
        fun guess(hex: String): ChecksumAlgo = when (hex.trim().length) {
            32 -> MD5
            40 -> SHA1
            64 -> SHA256
            128 -> SHA512
            else -> NONE
        }
    }
}

/** Sound events, as on the desktop. */
enum class SoundEvent(val label: String) {
    COMPLETE("Download complete"), FAILED("Download failed"), QUEUE_START("Queue started"), QUEUE_STOP("Queue stopped")
}

/** HydraNG's knowledge about a job beyond what the engine keeps. */
data class JobMeta(
    val category: String = Categories.GENERAL,
    val queue: String? = null,
    val queueOrder: Long = 0,
    val addedAt: Long = System.currentTimeMillis(),
    val lastTryAt: Long = 0,
    val description: String = "",
    val mirrors: List<String> = emptyList(),
    val user: String = "",
    val password: String = "",
    val speedLimit: Long = 0,
    val connections: Int = 0,
    val checksumAlgo: String = "",
    val checksumHex: String = "",
    val referer: String = "",
    /** Gave up after its retries while its queue ran; the queue skips it. */
    val queueGaveUp: Boolean = false,
    /** Content Uri (MediaStore or SAF) of the finished file, "" when it stayed in app storage. */
    val savedUri: String? = null,
    val verified: String = "",
    /** The link the user gave, without any login in it. The engine only reports where it redirected to. */
    val address: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("category", category).put("queue", queue ?: JSONObject.NULL).put("queueOrder", queueOrder)
        .put("addedAt", addedAt).put("lastTryAt", lastTryAt).put("description", description)
        .put("mirrors", JSONArray(mirrors)).put("user", user).put("password", password)
        .put("speedLimit", speedLimit).put("connections", connections)
        .put("checksumAlgo", checksumAlgo).put("checksumHex", checksumHex).put("referer", referer)
        .put("queueGaveUp", queueGaveUp).put("savedUri", savedUri ?: JSONObject.NULL).put("verified", verified)
        .put("address", address)

    companion object {
        fun fromJson(o: JSONObject): JobMeta {
            val m = o.optJSONArray("mirrors")
            return JobMeta(
                category = o.optString("category", Categories.GENERAL),
                queue = if (o.isNull("queue")) null else o.optString("queue"),
                queueOrder = o.optLong("queueOrder"),
                addedAt = o.optLong("addedAt", System.currentTimeMillis()),
                lastTryAt = o.optLong("lastTryAt"),
                description = o.optString("description"),
                mirrors = if (m == null) emptyList() else (0 until m.length()).map { m.optString(it) },
                user = o.optString("user"),
                password = o.optString("password"),
                speedLimit = o.optLong("speedLimit"),
                connections = o.optInt("connections"),
                checksumAlgo = o.optString("checksumAlgo"),
                checksumHex = o.optString("checksumHex"),
                referer = o.optString("referer"),
                queueGaveUp = o.optBoolean("queueGaveUp"),
                savedUri = if (o.isNull("savedUri") || !o.has("savedUri")) null else o.optString("savedUri"),
                verified = o.optString("verified"),
                address = o.optString("address"),
            )
        }
    }
}

/** Every user setting. Serialised whole as JSON in SharedPreferences. */
data class AppSettings(
    val wifiOnly: Boolean = false,
    val maxDownloads: Int = 3,
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val connections: Int = 8,
    val maxRetries: Int = 8,
    val speedLimitOn: Boolean = false,
    val speedLimitBps: Long = 512 * 1024,
    val speedProfiles: List<SpeedProfile> = listOf(
        SpeedProfile("Unlimited", 0), SpeedProfile("Background", 500L * 1024), SpeedProfile("Night", 5L * 1024 * 1024),
    ),
    val saveTreeUri: String = "",
    val categoryFolders: Boolean = true,
    val duplicateAction: DuplicateAction = DuplicateAction.ASK,
    val notifyComplete: Boolean = true,
    val notifyFailed: Boolean = true,
    val soundsOn: Boolean = true,
    val sounds: Map<String, String> = emptyMap(),
    val toolbarLabels: Boolean = true,
    val hiddenTools: Set<String> = emptySet(),
    val layout: LayoutMode = LayoutMode.AUTO,
    val columns: List<String> = Column.entries.map { it.name },
    val sortKey: SortKey = SortKey.ADDED,
    val sortAscending: Boolean = false,
    val checkUpdates: Boolean = false,
    val resumeAfterReboot: Boolean = true,
    val watchClipboard: Boolean = true,
    val removeCompleted: Boolean = false,
    val startImmediately: Boolean = true,
    val proxyType: ProxyType = ProxyType.NONE,
    val proxyHost: String = "",
    val proxyPort: Int = 8080,
    val proxyUser: String = "",
    val proxyPass: String = "",
    val userAgent: String = "",
    val logLevel: Int = 2,
    val logins: List<SiteLogin> = emptyList(),
    val categories: List<Category> = Categories.defaults,
    val quotaOn: Boolean = false,
    val quotaMb: Long = 500,
    val quotaHours: Long = 24,
    // ---- 0.5.0: General ----
    /** Fewer connections per download on metered (mobile) networks, the full count on unmetered ones. */
    val adaptiveConnections: Boolean = true,
    /** Only download between [windowStartHour] and [windowEndHour] (local time). */
    val windowOn: Boolean = false,
    val windowStartHour: Int = 1,
    val windowEndHour: Int = 7,
    /** Accept links from the Hydra browser extension on 127.0.0.1 (testing). */
    val receiverOn: Boolean = false,
    val batteryAsked: Boolean = false,
    // ---- Background reliability ----
    /** Only download while a VPN is the active network. */
    val vpnOnly: Boolean = false,
    /** Pause below [lowBatteryPercent] unless charging. */
    val pauseOnLowBattery: Boolean = false,
    val lowBatteryPercent: Int = 15,
    /** Pause when free space where downloads are written drops below [minFreeMb]. */
    val pauseOnLowStorage: Boolean = true,
    val minFreeMb: Long = 200,
    // ---- Torrents ----
    val btDht: Boolean = true,
    val btLsd: Boolean = true,
    val btUpnp: Boolean = true,
    val btEncryption: BtEncryption = BtEncryption.PREFER,
    val btMaxPeers: Int = 200,
    val btPeersPerTorrent: Int = 60,
    val btDownBps: Long = 0,
    val btUpBps: Long = 0,
    val btListenPort: Int = 6881,
    val btSeed: Boolean = true,
    val btSeedRatio: Float = 1.0f,
    val btSeedMinutes: Int = 0,
    val btSequential: Boolean = false,
    // ---- YouTube / video ----
    /** "best", "2160", "1440", "1080", "720", "480", "360" or "audio". */
    val ytQuality: String = "best",
    /** Container for video: mp4, mkv or webm. */
    val ytFormat: String = "mp4",
    /** Audio-only format: m4a, mp3 or opus. */
    val ytAudioFormat: String = "m4a",
    val ytSubtitles: Boolean = false,
    val ytSubLangs: String = "en.*",
    val ytAutoSubs: Boolean = false,
    val ytEmbedSubs: Boolean = true,
    val ytEmbedThumb: Boolean = true,
    val ytEmbedMeta: Boolean = true,
    val ytSponsorBlock: Boolean = false,
    val ytSponsorCats: String = "sponsor,selfpromo,interaction",
    val ytPlaylist: Boolean = false,
    val ytFragments: Int = 4,
    val ytChannel: YtdlpChannel = YtdlpChannel.STABLE,
    val ytAutoUpdate: Boolean = true,
    // ---- Appearance ----
    val dynamicColor: Boolean = false,
    val palette: Palette = Palette.HYDRA,
    val showCategoriesButton: Boolean = true,
    /** Toolbar button order (ids); missing ids go at the end. */
    val toolOrder: List<String> = emptyList(),
    /** UI scale (View > Scale): 0.85 … 1.3. */
    val uiScale: Float = 1f,
) {
    fun effectiveSpeedLimit(): Long = if (speedLimitOn) speedLimitBps else 0

    /** Settings as JSON. [secrets] false leaves out passwords (exports). */
    fun toJson(secrets: Boolean = true): JSONObject = JSONObject()
        .put("wifiOnly", wifiOnly).put("maxDownloads", maxDownloads).put("theme", theme.name)
        .put("connections", connections).put("maxRetries", maxRetries)
        .put("speedLimitOn", speedLimitOn).put("speedLimitBps", speedLimitBps)
        .put("speedProfiles", JSONArray().apply { speedProfiles.forEach { put(JSONObject().put("name", it.name).put("bps", it.bps)) } })
        .put("saveTreeUri", saveTreeUri).put("categoryFolders", categoryFolders)
        .put("duplicateAction", duplicateAction.name).put("notifyComplete", notifyComplete).put("notifyFailed", notifyFailed)
        .put("soundsOn", soundsOn).put("sounds", JSONObject(sounds as Map<*, *>))
        .put("toolbarLabels", toolbarLabels).put("hiddenTools", JSONArray(hiddenTools.toList()))
        .put("layout", layout.name).put("columns", JSONArray(columns))
        .put("sortKey", sortKey.name).put("sortAscending", sortAscending)
        .put("checkUpdates", checkUpdates).put("resumeAfterReboot", resumeAfterReboot)
        .put("watchClipboard", watchClipboard).put("removeCompleted", removeCompleted)
        .put("startImmediately", startImmediately)
        .put("proxyType", proxyType.name).put("proxyHost", proxyHost).put("proxyPort", proxyPort)
        .put("proxyUser", proxyUser).put("proxyPass", if (secrets) proxyPass else "")
        .put("userAgent", userAgent).put("logLevel", logLevel)
        .put("logins", JSONArray().apply { logins.forEach { put(JSONObject().put("host", it.host).put("user", it.user).put("password", if (secrets) it.password else "")) } })
        .put("categories", Categories.toJson(categories))
        .put("quotaOn", quotaOn).put("quotaMb", quotaMb).put("quotaHours", quotaHours)
        .put("adaptiveConnections", adaptiveConnections).put("windowOn", windowOn)
        .put("windowStartHour", windowStartHour).put("windowEndHour", windowEndHour)
        .put("receiverOn", receiverOn).put("batteryAsked", batteryAsked)
        .put("vpnOnly", vpnOnly).put("pauseOnLowBattery", pauseOnLowBattery).put("lowBatteryPercent", lowBatteryPercent)
        .put("pauseOnLowStorage", pauseOnLowStorage).put("minFreeMb", minFreeMb)
        .put("btDht", btDht).put("btLsd", btLsd).put("btUpnp", btUpnp).put("btEncryption", btEncryption.name)
        .put("btMaxPeers", btMaxPeers).put("btPeersPerTorrent", btPeersPerTorrent).put("btDownBps", btDownBps).put("btUpBps", btUpBps)
        .put("btListenPort", btListenPort).put("btSeed", btSeed).put("btSeedRatio", btSeedRatio.toDouble())
        .put("btSeedMinutes", btSeedMinutes).put("btSequential", btSequential)
        .put("ytQuality", ytQuality).put("ytFormat", ytFormat).put("ytAudioFormat", ytAudioFormat)
        .put("ytSubtitles", ytSubtitles).put("ytSubLangs", ytSubLangs).put("ytAutoSubs", ytAutoSubs).put("ytEmbedSubs", ytEmbedSubs)
        .put("ytEmbedThumb", ytEmbedThumb).put("ytEmbedMeta", ytEmbedMeta).put("ytSponsorBlock", ytSponsorBlock)
        .put("ytSponsorCats", ytSponsorCats).put("ytPlaylist", ytPlaylist).put("ytFragments", ytFragments)
        .put("ytChannel", ytChannel.name).put("ytAutoUpdate", ytAutoUpdate)
        .put("dynamicColor", dynamicColor).put("palette", palette.name).put("showCategoriesButton", showCategoriesButton)
        .put("toolOrder", JSONArray(toolOrder)).put("uiScale", uiScale.toDouble())

    companion object {
        fun fromJson(o: JSONObject, base: AppSettings = AppSettings()): AppSettings {
            fun <T : Enum<T>> en(values: Array<T>, key: String, def: T): T =
                values.firstOrNull { it.name == o.optString(key) } ?: def
            val profiles = o.optJSONArray("speedProfiles")?.let { a ->
                (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { SpeedProfile(it.optString("name"), it.optLong("bps")) }
            }
            val sounds = o.optJSONObject("sounds")?.let { s -> s.keys().asSequence().associateWith { s.optString(it) } }
            val hidden = o.optJSONArray("hiddenTools")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() }
            val cols = o.optJSONArray("columns")?.let { a -> (0 until a.length()).map { a.optString(it) } }
            val logins = o.optJSONArray("logins")?.let { a ->
                (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { SiteLogin(it.optString("host"), it.optString("user"), it.optString("password")) }
            }
            return AppSettings(
                wifiOnly = o.optBoolean("wifiOnly", base.wifiOnly),
                maxDownloads = o.optInt("maxDownloads", base.maxDownloads).coerceIn(1, 10),
                theme = en(ThemeMode.entries.toTypedArray(), "theme", base.theme),
                connections = o.optInt("connections", base.connections).coerceIn(1, MAX_CONNECTIONS),
                maxRetries = o.optInt("maxRetries", base.maxRetries).coerceIn(0, 99),
                speedLimitOn = o.optBoolean("speedLimitOn", base.speedLimitOn),
                speedLimitBps = o.optLong("speedLimitBps", base.speedLimitBps).coerceAtLeast(1024),
                speedProfiles = profiles ?: base.speedProfiles,
                saveTreeUri = o.optString("saveTreeUri", base.saveTreeUri),
                categoryFolders = o.optBoolean("categoryFolders", base.categoryFolders),
                duplicateAction = en(DuplicateAction.entries.toTypedArray(), "duplicateAction", base.duplicateAction),
                notifyComplete = o.optBoolean("notifyComplete", base.notifyComplete),
                notifyFailed = o.optBoolean("notifyFailed", base.notifyFailed),
                soundsOn = o.optBoolean("soundsOn", base.soundsOn),
                sounds = sounds ?: base.sounds,
                toolbarLabels = o.optBoolean("toolbarLabels", base.toolbarLabels),
                hiddenTools = hidden ?: base.hiddenTools,
                layout = en(LayoutMode.entries.toTypedArray(), "layout", base.layout),
                columns = cols ?: base.columns,
                sortKey = en(SortKey.entries.toTypedArray(), "sortKey", base.sortKey),
                sortAscending = o.optBoolean("sortAscending", base.sortAscending),
                checkUpdates = o.optBoolean("checkUpdates", base.checkUpdates),
                resumeAfterReboot = o.optBoolean("resumeAfterReboot", base.resumeAfterReboot),
                watchClipboard = o.optBoolean("watchClipboard", base.watchClipboard),
                removeCompleted = o.optBoolean("removeCompleted", base.removeCompleted),
                startImmediately = o.optBoolean("startImmediately", base.startImmediately),
                proxyType = en(ProxyType.entries.toTypedArray(), "proxyType", base.proxyType),
                proxyHost = o.optString("proxyHost", base.proxyHost),
                proxyPort = o.optInt("proxyPort", base.proxyPort),
                proxyUser = o.optString("proxyUser", base.proxyUser),
                proxyPass = o.optString("proxyPass", base.proxyPass).ifEmpty { base.proxyPass },
                userAgent = o.optString("userAgent", base.userAgent),
                logLevel = o.optInt("logLevel", base.logLevel).coerceIn(0, 4),
                logins = logins?.map { l -> if (l.password.isEmpty()) l.copy(password = base.logins.firstOrNull { it.host == l.host }?.password ?: "") else l }
                    ?: base.logins,
                categories = Categories.fromJson(o.optJSONArray("categories"))?.takeIf { it.isNotEmpty() } ?: base.categories,
                quotaOn = o.optBoolean("quotaOn", base.quotaOn),
                quotaMb = o.optLong("quotaMb", base.quotaMb).coerceAtLeast(1),
                quotaHours = o.optLong("quotaHours", base.quotaHours).coerceAtLeast(1),
                adaptiveConnections = o.optBoolean("adaptiveConnections", base.adaptiveConnections),
                windowOn = o.optBoolean("windowOn", base.windowOn),
                vpnOnly = o.optBoolean("vpnOnly", base.vpnOnly),
                pauseOnLowBattery = o.optBoolean("pauseOnLowBattery", base.pauseOnLowBattery),
                lowBatteryPercent = o.optInt("lowBatteryPercent", base.lowBatteryPercent).coerceIn(5, 50),
                pauseOnLowStorage = o.optBoolean("pauseOnLowStorage", base.pauseOnLowStorage),
                minFreeMb = o.optLong("minFreeMb", base.minFreeMb).coerceIn(50, 10_000),
                windowStartHour = o.optInt("windowStartHour", base.windowStartHour).coerceIn(0, 23),
                windowEndHour = o.optInt("windowEndHour", base.windowEndHour).coerceIn(0, 23),
                receiverOn = o.optBoolean("receiverOn", base.receiverOn),
                batteryAsked = o.optBoolean("batteryAsked", base.batteryAsked),
                btDht = o.optBoolean("btDht", base.btDht),
                btLsd = o.optBoolean("btLsd", base.btLsd),
                btUpnp = o.optBoolean("btUpnp", base.btUpnp),
                btEncryption = en(BtEncryption.entries.toTypedArray(), "btEncryption", base.btEncryption),
                btMaxPeers = o.optInt("btMaxPeers", base.btMaxPeers).coerceIn(10, 2000),
                btPeersPerTorrent = o.optInt("btPeersPerTorrent", base.btPeersPerTorrent).coerceIn(2, 500),
                btDownBps = o.optLong("btDownBps", base.btDownBps).coerceAtLeast(0),
                btUpBps = o.optLong("btUpBps", base.btUpBps).coerceAtLeast(0),
                btListenPort = o.optInt("btListenPort", base.btListenPort).coerceIn(0, 65535),
                btSeed = o.optBoolean("btSeed", base.btSeed),
                btSeedRatio = o.optDouble("btSeedRatio", base.btSeedRatio.toDouble()).toFloat().coerceIn(0f, 100f),
                btSeedMinutes = o.optInt("btSeedMinutes", base.btSeedMinutes).coerceIn(0, 100_000),
                btSequential = o.optBoolean("btSequential", base.btSequential),
                ytQuality = o.optString("ytQuality", base.ytQuality),
                ytFormat = o.optString("ytFormat", base.ytFormat),
                ytAudioFormat = o.optString("ytAudioFormat", base.ytAudioFormat),
                ytSubtitles = o.optBoolean("ytSubtitles", base.ytSubtitles),
                ytSubLangs = o.optString("ytSubLangs", base.ytSubLangs),
                ytAutoSubs = o.optBoolean("ytAutoSubs", base.ytAutoSubs),
                ytEmbedSubs = o.optBoolean("ytEmbedSubs", base.ytEmbedSubs),
                ytEmbedThumb = o.optBoolean("ytEmbedThumb", base.ytEmbedThumb),
                ytEmbedMeta = o.optBoolean("ytEmbedMeta", base.ytEmbedMeta),
                ytSponsorBlock = o.optBoolean("ytSponsorBlock", base.ytSponsorBlock),
                ytSponsorCats = o.optString("ytSponsorCats", base.ytSponsorCats),
                ytPlaylist = o.optBoolean("ytPlaylist", base.ytPlaylist),
                ytFragments = o.optInt("ytFragments", base.ytFragments).coerceIn(1, 16),
                ytChannel = en(YtdlpChannel.entries.toTypedArray(), "ytChannel", base.ytChannel),
                ytAutoUpdate = o.optBoolean("ytAutoUpdate", base.ytAutoUpdate),
                dynamicColor = o.optBoolean("dynamicColor", base.dynamicColor),
                palette = en(Palette.entries.toTypedArray(), "palette", base.palette),
                showCategoriesButton = o.optBoolean("showCategoriesButton", base.showCategoriesButton),
                toolOrder = o.optJSONArray("toolOrder")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: base.toolOrder,
                uiScale = o.optDouble("uiScale", base.uiScale.toDouble()).toFloat().coerceIn(0.8f, 1.4f),
            )
        }
    }
}

/** Desktop Hydra's per-download connection range is 1–256. */
const val MAX_CONNECTIONS = 256
