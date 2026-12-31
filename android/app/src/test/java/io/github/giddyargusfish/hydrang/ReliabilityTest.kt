// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 HydraNG contributors

package io.github.giddyargusfish.hydrang

import kotlin.random.Random
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RefetchTest {
    @Test
    fun stopsAfterThreeTriesWithoutNewData() {
        var tries: Refetch.Tries? = null
        repeat(Refetch.MAX_WITHOUT_PROGRESS) { tries = Refetch.next(tries, 100); assertNotNull(tries) }
        assertNull(Refetch.next(tries, 100))
    }

    @Test
    fun asksTheLinkTheUserGaveNotWhereItRedirected() {
        val given = "https://a.example/get/file.zip"
        val redirected = "https://cdn.example/f?sig=old"
        assertEquals(given, Refetch.address(given, redirected))
        assertEquals(redirected, Refetch.address("", redirected))
    }

    @Test
    fun theKeptLinkHasNoLogin() {
        assertEquals("https://a.example/f", Refetch.withoutLogin("https://me:p@ss@a.example/f"))
        assertEquals("https://a.example/f?to=x@y.example", Refetch.withoutLogin("https://a.example/f?to=x@y.example"))
    }

    @Test
    fun newDataStartsTheCountAgain() {
        val used = Refetch.Tries(Refetch.MAX_WITHOUT_PROGRESS, 100)
        assertEquals(Refetch.Tries(1, 200), Refetch.next(used, 200))
    }
}

class RetryPolicyTest {

    private val policy = RetryPolicy(baseMs = 5_000, capMs = 300_000, maxAttempts = 8)

    @Test
    fun nominalDelayDoublesUntilTheCap() {
        assertEquals(5_000, policy.nominalDelayMs(1))
        assertEquals(10_000, policy.nominalDelayMs(2))
        assertEquals(20_000, policy.nominalDelayMs(3))
        assertEquals(160_000, policy.nominalDelayMs(6))
        assertEquals(300_000, policy.nominalDelayMs(7))
        assertEquals(300_000, policy.nominalDelayMs(50))
    }

    @Test
    fun attemptZeroOrNegativeIsTreatedAsTheFirst() {
        assertEquals(5_000, policy.nominalDelayMs(0))
        assertEquals(5_000, policy.nominalDelayMs(-3))
    }

    @Test
    fun jitterStaysInTheUpperHalfOfTheNominalDelay() {
        val random = Random(42)
        for (attempt in 1..12) {
            val nominal = policy.nominalDelayMs(attempt)
            repeat(200) {
                val d = policy.delayMs(attempt, random)
                assertTrue("attempt $attempt: $d < ${nominal / 2}", d >= nominal / 2)
                assertTrue("attempt $attempt: $d > $nominal", d <= nominal)
            }
        }
    }

    @Test
    fun jitterActuallySpreadsTheDelays() {
        val random = Random(7)
        val seen = (1..50).map { policy.delayMs(4, random) }.toSet()
        assertTrue("expected varied delays, got $seen", seen.size > 10)
    }

    @Test
    fun theAttemptCapIsInclusive() {
        assertTrue(policy.allows(1))
        assertTrue(policy.allows(8))
        assertFalse(policy.allows(9))
        assertFalse(RetryPolicy(maxAttempts = 0).allows(1))
    }

    @Test(expected = IllegalArgumentException::class)
    fun aCapBelowTheBaseIsRejected() {
        RetryPolicy(baseMs = 10_000, capMs = 1_000)
    }

    @Test
    fun transientFailuresAreRetried() {
        assertEquals(FailureKind.TRANSIENT, RetryPolicy.classify(EngineError.NETWORK, 0))
        assertEquals(FailureKind.TRANSIENT, RetryPolicy.classify(EngineError.TIMEOUT, 0))
        assertEquals(FailureKind.TRANSIENT, RetryPolicy.classify(EngineError.CONNECTION, 0))
        assertEquals(FailureKind.TRANSIENT, RetryPolicy.classify(EngineError.NETWORK, 503))
        assertEquals(FailureKind.TRANSIENT, RetryPolicy.classify(EngineError.NETWORK, 500))
        assertEquals(FailureKind.TRANSIENT, RetryPolicy.classify(EngineError.NETWORK, 429))
        assertEquals(FailureKind.TRANSIENT, RetryPolicy.classify(EngineError.NETWORK, 408))
    }

    @Test
    fun expiredLinksNeedANewAddress() {
        assertEquals(FailureKind.NEEDS_NEW_LINK, RetryPolicy.classify(EngineError.LINK_EXPIRED, 403))
        assertEquals(FailureKind.NEEDS_NEW_LINK, RetryPolicy.classify(EngineError.LINK_EXPIRED, 0))
        // An older engine that only reports the status.
        assertEquals(FailureKind.NEEDS_NEW_LINK, RetryPolicy.classify(EngineError.NETWORK, 410))
    }

    @Test
    fun otherClientErrorsAndAFullDiskArePermanent() {
        assertEquals(FailureKind.PERMANENT, RetryPolicy.classify(EngineError.NETWORK, 404))
        assertEquals(FailureKind.PERMANENT, RetryPolicy.classify(EngineError.NETWORK, 401))
        assertEquals(FailureKind.PERMANENT, RetryPolicy.classify(EngineError.NO_SPACE, 0))
        assertEquals(FailureKind.PERMANENT, RetryPolicy.classify(13 /* checksum */, 0))
    }
}

class PauseReasonsTest {

    private val online = DeviceConditions(online = true, metered = false, vpn = false, batteryPercent = 80, charging = false, freeBytes = 10L shl 30)

    @Test
    fun nothingHoldsDownloadsBackByDefault() {
        assertEquals(emptyList<PauseReason>(), PauseReasons.evaluate(online, PauseRules()))
    }

    @Test
    fun offlineIsReportedAloneAmongNetworkReasons() {
        val r = PauseReasons.evaluate(online.copy(online = false, metered = true), PauseRules(wifiOnly = true, vpnOnly = true))
        assertEquals(listOf(PauseReason.NO_NETWORK), r)
    }

    @Test
    fun wifiOnlyHoldsOnMeteredNetworksOnly() {
        val rules = PauseRules(wifiOnly = true)
        assertEquals(listOf(PauseReason.METERED), PauseReasons.evaluate(online.copy(metered = true), rules))
        assertEquals(emptyList<PauseReason>(), PauseReasons.evaluate(online, rules))
    }

    @Test
    fun vpnOnlyHoldsWithoutAVpn() {
        val rules = PauseRules(vpnOnly = true)
        assertEquals(listOf(PauseReason.VPN_REQUIRED), PauseReasons.evaluate(online, rules))
        assertEquals(emptyList<PauseReason>(), PauseReasons.evaluate(online.copy(vpn = true), rules))
    }

    @Test
    fun lowBatteryHoldsUnlessChargingAndOnlyWhenEnabled() {
        val low = online.copy(batteryPercent = 9)
        assertEquals(emptyList<PauseReason>(), PauseReasons.evaluate(low, PauseRules()))
        val rules = PauseRules(pauseOnLowBattery = true, lowBatteryPercent = 15)
        assertEquals(listOf(PauseReason.LOW_BATTERY), PauseReasons.evaluate(low, rules))
        assertEquals(emptyList<PauseReason>(), PauseReasons.evaluate(low.copy(charging = true), rules))
        assertEquals(emptyList<PauseReason>(), PauseReasons.evaluate(online.copy(batteryPercent = 15), rules))
        // An unknown level never holds anything back.
        assertEquals(emptyList<PauseReason>(), PauseReasons.evaluate(online.copy(batteryPercent = -1), rules))
    }

    @Test
    fun lowStorageHoldsBelowTheThreshold() {
        val rules = PauseRules(pauseOnLowStorage = true, minFreeBytes = 200L shl 20)
        assertEquals(listOf(PauseReason.LOW_STORAGE), PauseReasons.evaluate(online.copy(freeBytes = 100L shl 20), rules))
        assertEquals(emptyList<PauseReason>(), PauseReasons.evaluate(online.copy(freeBytes = 300L shl 20), rules))
        assertEquals(emptyList<PauseReason>(), PauseReasons.evaluate(online.copy(freeBytes = -1), rules))
        assertEquals(emptyList<PauseReason>(), PauseReasons.evaluate(online.copy(freeBytes = 1), rules.copy(pauseOnLowStorage = false)))
    }

    @Test
    fun quotaAndWindowAreIncludedInOrder() {
        val r = PauseReasons.evaluate(online.copy(metered = true), PauseRules(wifiOnly = true), quotaBlocked = true, inWindow = false)
        assertEquals(listOf(PauseReason.METERED, PauseReason.QUOTA, PauseReason.OUTSIDE_WINDOW), r)
    }

    @Test
    fun explainShowsTheFirstReasonAndCountsTheRest() {
        assertEquals("", PauseReasons.explain(emptyList()))
        assertEquals(PauseReason.METERED.text, PauseReasons.explain(listOf(PauseReason.METERED)))
        assertEquals(
            PauseReason.NO_NETWORK.text + " (+2)",
            PauseReasons.explain(listOf(PauseReason.NO_NETWORK, PauseReason.LOW_STORAGE, PauseReason.QUOTA)),
        )
        assertEquals("[x]", PauseReasons.explain(listOf(PauseReason.USER)) { "[x]" })
    }

    @Test
    fun perItemReasons() {
        val held = listOf(PauseReason.METERED)
        assertEquals(listOf(PauseReason.USER), PauseReasons.forItem(wanted = false, terminalOrDone = false, active = false, held = held))
        assertEquals(held, PauseReasons.forItem(wanted = true, terminalOrDone = false, active = false, held = held))
        assertEquals(emptyList<PauseReason>(), PauseReasons.forItem(wanted = true, terminalOrDone = false, active = true, held = held))
        assertEquals(emptyList<PauseReason>(), PauseReasons.forItem(wanted = true, terminalOrDone = true, active = false, held = held))
    }
}
