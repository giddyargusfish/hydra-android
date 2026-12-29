package io.github.giddyargusfish.hydrang

/**
 * JNI surface of libhydrang.so (crates/hydra-jni), which links libhydra
 * (hya-ffi, MIT OR Apache-2.0). Every call throws RuntimeException with
 * hydra's error message on failure.
 *
 * Only [DownloadManager] talks to this object.
 */
object HydraNative {
    init {
        System.loadLibrary("hydrang")
    }

    /** libhydra (hya-ffi) version string. */
    external fun version(): String

    /**
     * Creates an engine that persists job state (range maps) at [statePath].
     * [maxConnections] is the per-job ceiling (0 = engine default, 8);
     * [maxBytesPerSecond] the engine-wide rate limit (0 = unlimited).
     */
    external fun engineCreate(userAgent: String, statePath: String, maxConnections: Int, maxBytesPerSecond: Long): Long

    /** Shuts the engine down (2 s budget, running jobs are paused) and frees it. */
    external fun engineDestroy(engine: Long)

    /** Loads persisted jobs; they come back PAUSED. Returns how many. */
    external fun engineRestore(engine: Long): Int

    /** Atomically writes every job's state to the state file. */
    external fun engineSnapshot(engine: Long)

    /** Maximum simultaneous downloads. */
    external fun setMaxJobs(engine: Long, max: Int)

    /** Every job id the engine knows. */
    external fun listJobs(engine: Long): LongArray

    /** Creates a resumable job (not started) writing to [outputPath]; returns its id. */
    external fun createJob(engine: Long, url: String, outputPath: String): Long

    /**
     * Creates a job with mirrors and options. [numbers] = [maxConnections,
     * maxRetries, priority, maxBytesPerSecond, checksumAlgorithm, proxyKind,
     * proxyPort, autoStart]; [strings] = [checksumHex, proxyHost, proxyUser,
     * proxyPassword, username, password]; [headers] = name, value, name, value...
     */
    external fun createJobEx(
        engine: Long,
        urls: Array<String>,
        outputPath: String,
        numbers: LongArray,
        strings: Array<String?>,
        headers: Array<String>,
    ): Long

    /** Files in a Metalink document (local path or http(s) URL): "name\tsize\tmirrors\tdigest". */
    external fun metalinkFiles(engine: Long, source: String): Array<String>

    /** Creates a job for file [fileIndex] of a Metalink document; options as for [createJobEx]. */
    external fun createFromMetalink(
        engine: Long,
        source: String,
        fileIndex: Int,
        outputPath: String,
        numbers: LongArray,
        strings: Array<String?>,
        headers: Array<String>,
    ): Long

    /** Engine-wide rate limit in bytes/s, applied at once (0 = unlimited). */
    external fun setMaxBytesPerSecond(engine: Long, bps: Long)

    /** Per-job rate limit in bytes/s (0 = unlimited). */
    external fun jobSetMaxBytesPerSecond(engine: Long, job: Long, bps: Long)

    /** HTTP basic / FTP login; never persisted by the engine. */
    external fun jobSetCredentials(engine: Long, job: Long, user: String?, password: String?)

    /** Moves a job's output; only while it is not running. */
    external fun jobSetOutputPath(engine: Long, job: Long, path: String)

    /**
     * Replaces a stopped job's address with a fresh link to the same file,
     * keeping the partial data. Blocking (probes the link). Throws when the
     * new link is not provably the same file (size, ETag, Last-Modified).
     */
    external fun jobSetUrl(engine: Long, job: Long, url: String)

    /** One tab-separated line per source: url, bytes, bps, latencyUs, connections, errors, active. */
    external fun jobSources(engine: Long, job: Long): Array<String>

    /** Installs the engine log sink at [level] (0 error .. 4 trace; -1 removes it). */
    external fun setLogLevel(engine: Long, level: Int)

    /** Engine log lines since the last call: "epochMs\tlevel\tmessage". */
    external fun drainLogs(): Array<String>

    /** Starts a job from CREATED, PAUSED, FAILED or CANCELLED (reuses completed ranges). */
    external fun jobStart(engine: Long, job: Long)

    /** Asks a running job to pause; PAUSED arrives as an event. */
    external fun jobPause(engine: Long, job: Long)

    /** Resumes a PAUSED job from its range map. */
    external fun jobResume(engine: Long, job: Long)

    /** Cancels a job, optionally deleting the partial file. */
    external fun jobCancel(engine: Long, job: Long, deletePartial: Boolean)

    /** Forgets a terminal job (the file is left alone). */
    external fun jobRemove(engine: Long, job: Long)

    /**
     * [state, errorCode, bytesDownloaded, totalBytes, bytesPerSecond,
     * etaSeconds, activeConnections, createdAtMs, finishedAtMs, startedAtMs,
     * averageBytesPerSecond, activeSources, completedRanges, totalRanges,
     * retryCount, stallCount]
     */
    external fun jobNumbers(engine: Long, job: Long): LongArray

    /** [url, outputPath, fileName, errorMessage] */
    external fun jobStrings(engine: Long, job: Long): Array<String>

    /**
     * Null on timeout, [-1] after shutdown, otherwise [kind, state, jobId,
     * bytesDownloaded, totalBytes, bytesPerSecond, etaSeconds,
     * activeConnections, errorCode, httpStatus].
     */
    external fun eventWait(engine: Long, timeoutMs: Int): LongArray?

    /** Releases a blocked [eventWait]. */
    external fun eventWake(engine: Long)
}

/** Mirrors hydra_job_state_t in include/hydra.h. */
enum class JobState(val label: String) {
    CREATED("Waiting"),
    QUEUED("Queued"),
    RESOLVING("Connecting"),
    DOWNLOADING("Downloading"),
    PAUSED("Paused"),
    VERIFYING("Verifying"),
    COMPLETED("Completed"),
    FAILED("Failed"),
    CANCELLED("Cancelled");

    val isTerminal: Boolean get() = this == COMPLETED || this == FAILED || this == CANCELLED
    val isActive: Boolean get() = this == QUEUED || this == RESOLVING || this == DOWNLOADING || this == VERIFYING

    companion object {
        fun from(value: Int): JobState = entries.getOrNull(value) ?: FAILED
    }
}

/** Mirrors hydra_event_type_t. */
object EventKind {
    const val PROGRESS = 4
    const val PAUSED = 5
    const val COMPLETED = 11
    const val FAILED = 12
    const val CANCELLED = 13
}
