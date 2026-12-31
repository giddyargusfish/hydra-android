// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 HydraNG contributors
//
// Pure decision logic for background reliability: when to retry a failed
// download and why a wanted download is not running. No Android imports, so
// it is covered by plain JVM unit tests (app/src/test).

package io.github.giddyargusfish.hydrang

import kotlin.random.Random

/** libhydra error codes HydraNG acts on (hydra_error_code_t in include/hydra.h). */
object EngineError {
    const val NONE = 0
    const val NETWORK = 6
    const val CONNECTION = 7
    const val TIMEOUT = 8
    const val PROTOCOL = 9
    const val NO_SPACE = 12
    const val RESOURCE_LIMIT = 18
    /** The server stopped admitting the job's address (403/410/expired signature). */
    const val LINK_EXPIRED = 21
}

/** What to do about a failed download. */
enum class FailureKind {
    /** Network blip, timeout, 5xx, 408, 429: try again later on its own. */
    TRANSIENT,
    /** The link expired: retrying is refused the same way; the user needs a fresh address. */
    NEEDS_NEW_LINK,
    /** Anything else (404, a checksum mismatch, a full disk): stop and tell the user. */
    PERMANENT,
}

/**
 * Automatic re-queue of failed downloads: exponential backoff with jitter and
 * a cap on attempts.
 *
 * The delay for attempt n (1-based) is drawn uniformly from the upper half of
 * `min(cap, base * 2^(n-1))`, so a fleet of phones that lost the same Wi-Fi at
 * the same moment does not hammer the server again in lock-step, while each
 * wait is still at least half the nominal one.
 */
data class RetryPolicy(
    val baseMs: Long = 5_000,
    val capMs: Long = 5 * 60_000,
    val maxAttempts: Int = 8,
) {
    init {
        require(baseMs > 0) { "baseMs must be positive" }
        require(capMs >= baseMs) { "capMs must be at least baseMs" }
        require(maxAttempts >= 0) { "maxAttempts must not be negative" }
    }

    /** The un-jittered delay before attempt [attempt] (1-based). */
    fun nominalDelayMs(attempt: Int): Long {
        val n = (attempt - 1).coerceIn(0, 30)
        val raw = baseMs.toDouble() * (1L shl n).toDouble()
        return if (raw >= capMs) capMs else raw.toLong()
    }

    /** The delay before attempt [attempt] (1-based), jittered into [nominal/2, nominal]. */
    fun delayMs(attempt: Int, random: Random = Random.Default): Long {
        val nominal = nominalDelayMs(attempt)
        val floor = nominal / 2
        return floor + random.nextLong(nominal - floor + 1)
    }

    /** Whether attempt number [attempt] (1-based) may still run. */
    fun allows(attempt: Int): Boolean = attempt <= maxAttempts

    companion object {
        /** Sort a failure into transient, expired link or permanent. */
        fun classify(errorCode: Int, httpStatus: Int): FailureKind = when {
            errorCode == EngineError.LINK_EXPIRED -> FailureKind.NEEDS_NEW_LINK
            httpStatus == 403 || httpStatus == 410 -> FailureKind.NEEDS_NEW_LINK
            httpStatus == 408 || httpStatus == 429 -> FailureKind.TRANSIENT
            httpStatus in 500..599 -> FailureKind.TRANSIENT
            httpStatus in 400..499 -> FailureKind.PERMANENT
            errorCode == EngineError.NO_SPACE -> FailureKind.PERMANENT
            errorCode == EngineError.NETWORK || errorCode == EngineError.CONNECTION ||
                errorCode == EngineError.TIMEOUT || errorCode == EngineError.PROTOCOL ||
                errorCode == EngineError.RESOURCE_LIMIT -> FailureKind.TRANSIENT
            // Unknown failures with no HTTP status are usually transport trouble;
            // the attempt cap keeps a real fault from retrying forever.
            httpStatus == 0 && errorCode == EngineError.NONE -> FailureKind.TRANSIENT
            else -> FailureKind.PERMANENT
        }
    }
}

/**
 * An expired link is often only the signed address a stable one redirected to.
 * Before asking the user for a new link, HydraNG goes back to the address it
 * was given. This bounds how often: a few tries in a row without new data, so
 * a link that is really dead cannot loop.
 */
object Refetch {
    const val MAX_WITHOUT_PROGRESS = 3

    /** Tries made in a row and the bytes on disk at the last one. */
    data class Tries(val count: Int, val downloaded: Long)

    /** A link as it is kept for asking again: the job holds the login, so it is left out. */
    fun withoutLogin(url: String): String = url.replaceFirst(Regex("^([A-Za-z]+://)[^/?#]*@"), "$1")

    /** The link to ask: the one the user gave; [current] only for jobs saved without it. */
    fun address(given: String, current: String): String = given.ifBlank { current }

    /** The record for one more try, or null when it is time to give up. */
    fun next(previous: Tries?, downloaded: Long): Tries? {
        val count = if (previous == null || downloaded > previous.downloaded) 1 else previous.count + 1
        return if (count > MAX_WITHOUT_PROGRESS) null else Tries(count, downloaded)
    }
}

/** Why a download HydraNG wants running is held back. Ordered by how the user fixes it. */
enum class PauseReason(val text: String) {
    USER("Paused by you"),
    NO_NETWORK("Waiting for a network connection"),
    VPN_REQUIRED("Waiting for a VPN connection (VPN only is on)"),
    METERED("Waiting for Wi-Fi (Wi-Fi only is on)"),
    LOW_BATTERY("Paused: battery is low; resumes when charging"),
    LOW_STORAGE("Paused: storage is almost full"),
    QUOTA("Paused: download quota reached"),
    OUTSIDE_WINDOW("Paused until the download window opens"),
}

/** What the device looks like right now. */
data class DeviceConditions(
    val online: Boolean,
    val metered: Boolean,
    val vpn: Boolean = false,
    /** 0-100, or -1 when unknown. */
    val batteryPercent: Int = -1,
    val charging: Boolean = false,
    /** Free bytes where downloads are written, or -1 when unknown. */
    val freeBytes: Long = -1,
)

/** The user's settings that can hold downloads back. */
data class PauseRules(
    val wifiOnly: Boolean = false,
    val vpnOnly: Boolean = false,
    val pauseOnLowBattery: Boolean = false,
    val lowBatteryPercent: Int = 15,
    val pauseOnLowStorage: Boolean = true,
    val minFreeBytes: Long = 200L * 1024 * 1024,
) {
    companion object {
        fun from(s: AppSettings) = PauseRules(
            wifiOnly = s.wifiOnly,
            vpnOnly = s.vpnOnly,
            pauseOnLowBattery = s.pauseOnLowBattery,
            lowBatteryPercent = s.lowBatteryPercent,
            pauseOnLowStorage = s.pauseOnLowStorage,
            minFreeBytes = s.minFreeMb * 1024 * 1024,
        )
    }
}

object PauseReasons {
    /**
     * Every reason that holds wanted downloads back right now, most fundamental
     * first. Empty means they may run. Unknown readings (battery or storage of
     * -1) never hold anything back.
     */
    fun evaluate(
        c: DeviceConditions,
        rules: PauseRules,
        quotaBlocked: Boolean = false,
        inWindow: Boolean = true,
    ): List<PauseReason> {
        val out = ArrayList<PauseReason>()
        if (!c.online) {
            out += PauseReason.NO_NETWORK
        } else {
            if (rules.vpnOnly && !c.vpn) out += PauseReason.VPN_REQUIRED
            if (rules.wifiOnly && c.metered) out += PauseReason.METERED
        }
        if (rules.pauseOnLowBattery && !c.charging && c.batteryPercent in 0 until rules.lowBatteryPercent) {
            out += PauseReason.LOW_BATTERY
        }
        if (rules.pauseOnLowStorage && c.freeBytes >= 0 && c.freeBytes < rules.minFreeBytes) {
            out += PauseReason.LOW_STORAGE
        }
        if (quotaBlocked) out += PauseReason.QUOTA
        if (!inWindow) out += PauseReason.OUTSIDE_WINDOW
        return out
    }

    /** The "why it's paused" line: the first reason, plus how many more there are. */
    fun explain(reasons: List<PauseReason>, translate: (String) -> String = { it }): String = when (reasons.size) {
        0 -> ""
        1 -> translate(reasons[0].text)
        else -> translate(reasons[0].text) + " (+${reasons.size - 1})"
    }

    /**
     * The status line for one download: [held] are the global reasons from
     * [evaluate]; [wanted] says whether the user wants it running.
     */
    fun forItem(
        wanted: Boolean,
        terminalOrDone: Boolean,
        active: Boolean,
        held: List<PauseReason>,
    ): List<PauseReason> = when {
        terminalOrDone || active -> emptyList()
        !wanted -> listOf(PauseReason.USER)
        else -> held
    }
}
