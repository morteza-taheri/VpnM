package vn.unlimit.vpngate.automode

import org.junit.Assert.assertEquals
import org.junit.Test

class AmbiguousLossBackoffTest {

    @Test
    fun shortAmbiguousLossesIncreaseBoundedSessionDelay() {
        val backoff = AmbiguousLossBackoff(baseDelayMs = 1_000L, maxDelayMs = 5_000L)

        assertEquals(1_000L, backoff.recordLoss(1_000L))
        assertEquals(2_000L, backoff.recordLoss(1_000L))
        assertEquals(4_000L, backoff.recordLoss(1_000L))
        assertEquals(5_000L, backoff.recordLoss(1_000L))
        assertEquals(5_000L, backoff.recordLoss(1_000L))
        assertEquals(5, backoff.consecutiveLosses())
    }

    @Test
    fun stableTunnelUptimeRehabilitatesTheSessionBackoff() {
        val backoff = AmbiguousLossBackoff(
            baseDelayMs = 1_000L,
            maxDelayMs = 8_000L,
            stableUptimeMs = 120_000L,
        )

        assertEquals(1_000L, backoff.recordLoss(1_000L))
        assertEquals(2_000L, backoff.recordLoss(1_000L))
        assertEquals(0L, backoff.recordLoss(120_000L))
        assertEquals(0, backoff.consecutiveLosses())
        assertEquals(1_000L, backoff.recordLoss(1_000L))
    }

    @Test
    fun explicitResetStartsANewUserSessionAtBaseDelay() {
        val backoff = AmbiguousLossBackoff(baseDelayMs = 500L, maxDelayMs = 4_000L)
        backoff.recordLoss(1_000L)
        backoff.recordLoss(1_000L)

        backoff.clear()

        assertEquals(0, backoff.consecutiveLosses())
        assertEquals(500L, backoff.recordLoss(1_000L))
    }
}
