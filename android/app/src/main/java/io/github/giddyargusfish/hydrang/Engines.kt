package io.github.giddyargusfish.hydrang

import kotlinx.coroutines.flow.StateFlow
import java.io.File

/** The engine behind a row of the download list. */
enum class JobKind(val label: String) { HTTP("File"), VIDEO("Video"), TORRENT("Torrent") }

/**
 * A file the finished job hands over for saving: [file] in app storage and
 * [relativeDir], the sub-folder (possibly nested, "/"-separated) it belongs
 * in under the category folder. Multi-file torrents keep their layout.
 */
data class OutputFile(val file: File, val relativeDir: String = "")

/** How an engine tells [DownloadManager] about its jobs. */
interface TaskListener {
    fun onTaskChanged()
    fun onTaskCompleted(id: Long)
    /** [permanent]: retrying will not help (bad link, unsupported site, …). */
    fun onTaskFailed(id: Long, message: String, permanent: Boolean)
}

/**
 * A download engine that is not hydra: yt-dlp for video sites and
 * libtorrent for BitTorrent. [DownloadManager] keeps owning "wanted",
 * queues, categories, the network rules and saving the finished files, so
 * these jobs share the list, queues, scheduler and notifications with
 * ordinary downloads. Ids live in their own range ([idBase] upwards) so
 * they never collide with hydra's job ids.
 */
interface TaskEngine {
    val kind: JobKind
    val idBase: Long
    val rows: StateFlow<List<DownloadItem>>

    fun owns(id: Long): Boolean = id >= idBase && id < idBase + ID_SPAN
    fun ids(): Set<Long> = rows.value.map { it.id }.toSet()
    fun state(id: Long): JobState?

    /** Start or resume the transfer; returns at once. */
    fun start(id: Long)

    /** Stop the transfer, keeping what was fetched. */
    fun pause(id: Long)

    /** Forget the job; [deleteFile] also removes partial and finished data in app storage. */
    fun remove(id: Long, deleteFile: Boolean)

    /** The finished job's files, ready to be copied to their destination. */
    fun outputs(id: Long): List<OutputFile>

    /** The finished files were copied out of app storage. */
    fun onSaved(id: Long) {}

    /** Per-job speed limit in bytes per second (0 = none). */
    fun setSpeedLimit(id: Long, bps: Long) {}

    /** Global settings changed (speed limits, peers, …). */
    fun applySettings(settings: AppSettings) {}

    /** The process may be about to die. */
    fun snapshot() {}

    companion object {
        const val ID_SPAN = 1_000_000_000_000L
        const val VIDEO_BASE = 2_000_000_000_000L
        const val TORRENT_BASE = 3_000_000_000_000L
    }
}
