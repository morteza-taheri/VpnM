package vn.unlimit.vpngate.automode

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelStateWatcherSstpFailureTest {

    @Test
    fun nonEmptyServiceErrorFailsOnlyAnArmedCurrentSstpAttempt() {
        assertTrue(
            shouldReportSstpAttemptFailure(
                AutoModeProtocol.MS_SSTP,
                "OSC: ERR_UNEXPECTED",
                generationAtArm = 4,
                activeGeneration = 5,
                errorGeneration = 5,
            ),
        )
        assertFalse(
            shouldReportSstpAttemptFailure(
                AutoModeProtocol.MS_SSTP,
                "",
                generationAtArm = 4,
                activeGeneration = 5,
                errorGeneration = 5,
            ),
        )
        assertFalse(
            shouldReportSstpAttemptFailure(
                AutoModeProtocol.MS_SSTP,
                null,
                generationAtArm = 4,
                activeGeneration = 5,
                errorGeneration = 5,
            ),
        )
        assertFalse(
            shouldReportSstpAttemptFailure(
                AutoModeProtocol.SOFTETHER_TCP,
                "OSC: ERR_UNEXPECTED",
                generationAtArm = 4,
                activeGeneration = 5,
                errorGeneration = 5,
            ),
        )
        assertFalse(
            shouldReportSstpAttemptFailure(
                AutoModeProtocol.OPENVPN_TCP,
                "OSC: ERR_UNEXPECTED",
                generationAtArm = 4,
                activeGeneration = 5,
                errorGeneration = 5,
            ),
        )
        assertFalse(
            shouldReportSstpAttemptFailure(
                null,
                "OSC: ERR_UNEXPECTED",
                generationAtArm = 4,
                activeGeneration = 5,
                errorGeneration = 5,
            ),
        )
    }

    @Test
    fun ignoresStaleErrorsFromEarlierServiceGenerations() {
        assertFalse(
            shouldReportSstpAttemptFailure(
                AutoModeProtocol.MS_SSTP,
                "old error",
                generationAtArm = 4,
                activeGeneration = 4,
                errorGeneration = 4,
            ),
        )
        assertFalse(
            shouldReportSstpAttemptFailure(
                AutoModeProtocol.MS_SSTP,
                "old error",
                generationAtArm = 4,
                activeGeneration = 5,
                errorGeneration = 4,
            ),
        )
        // Service notification errors unrelated to a controller failure (for
        // example, diagnostic-log directory setup) carry generation -1.
        assertFalse(
            shouldReportSstpAttemptFailure(
                AutoModeProtocol.MS_SSTP,
                "LOG: ERR_IO",
                generationAtArm = 4,
                activeGeneration = 5,
                errorGeneration = -1,
            ),
        )
    }
}
