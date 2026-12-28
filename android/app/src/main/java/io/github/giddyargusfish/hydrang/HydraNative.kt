package io.github.giddyargusfish.hydrang

/**
 * JNI surface of libhydrang.so (crates/hydra-jni), which links libhydra
 * (hya-ffi, MIT OR Apache-2.0). Every call throws RuntimeException with
 * hydra's error message on failure.
 */
object HydraNative {
    init {
        System.loadLibrary("hydrang")
    }

    /** libhydra (hya-ffi) version string. */
    external fun version(): String

    /** Creates an engine and returns its opaque handle. */
    external fun engineCreate(userAgent: String): Long

    /** Shuts the engine down (2 s budget) and frees it. */
    external fun engineDestroy(engine: Long)

    /** Creates and starts a single-URL job writing to [outputPath]; returns its id. */
    external fun download(engine: Long, url: String, outputPath: String): Long

    /** The job's hydra_job_state_t value; see [JobState]. */
    external fun jobState(engine: Long, job: Long): Int

    /** [bytesDownloaded, totalBytes, bytesPerSecond, etaSeconds, activeConnections] */
    external fun jobProgress(engine: Long, job: Long): LongArray

    /** Cancels the job, keeping the partial file. */
    external fun jobCancel(engine: Long, job: Long)
}

/** Mirrors hydra_job_state_t in include/hydra.h. */
enum class JobState(val label: String) {
    CREATED("Created"),
    QUEUED("Queued"),
    RESOLVING("Resolving"),
    DOWNLOADING("Downloading"),
    PAUSED("Paused"),
    VERIFYING("Verifying"),
    COMPLETED("Completed"),
    FAILED("Failed"),
    CANCELLED("Cancelled");

    val isTerminal: Boolean get() = this == COMPLETED || this == FAILED || this == CANCELLED

    companion object {
        fun from(value: Int): JobState? = entries.getOrNull(value)
    }
}
