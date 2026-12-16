package vn.unlimit.vpngate.automode

import org.junit.Assert.assertEquals
import org.junit.Test

class ArmedAttemptOutcomePrecedenceTest {

    @Test
    fun `terminal failure wins when CONNECTED replay and failure are both observed`() {
        assertEquals(
            AutoModeController.AttemptOutcome.NATIVE_ERROR,
            resolveArmedAttemptOutcome(
                tunnelUp = true,
                terminalFailure = true,
                nativeBusyRefusal = false,
            ),
        )
    }

    @Test
    fun `native busy refusal is not masked by a stale CONNECTED replay`() {
        assertEquals(
            AutoModeController.AttemptOutcome.NATIVE_BUSY,
            resolveArmedAttemptOutcome(
                tunnelUp = true,
                terminalFailure = false,
                nativeBusyRefusal = true,
            ),
        )
    }

    @Test
    fun `CONNECTED is accepted when no failure or refusal was observed`() {
        assertEquals(
            AutoModeController.AttemptOutcome.TUNNEL_UP,
            resolveArmedAttemptOutcome(
                tunnelUp = true,
                terminalFailure = false,
                nativeBusyRefusal = false,
            ),
        )
    }

    @Test
    fun `no callback remains a timeout`() {
        assertEquals(
            AutoModeController.AttemptOutcome.TIMED_OUT,
            resolveArmedAttemptOutcome(
                tunnelUp = false,
                terminalFailure = false,
                nativeBusyRefusal = false,
            ),
        )
    }
}
