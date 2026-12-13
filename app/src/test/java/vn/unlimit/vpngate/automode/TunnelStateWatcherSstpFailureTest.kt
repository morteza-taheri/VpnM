package vn.unlimit.vpngate.automode

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelStateWatcherSstpFailureTest {

    @Test
    fun nonEmptyServiceErrorFailsOnlyAnArmedSstpAttempt() {
        assertTrue(
            shouldReportSstpAttemptFailure(
                AutoModeProtocol.MS_SSTP,
                "OSC: ERR_UNEXPECTED",
            ),
        )
        assertFalse(
            shouldReportSstpAttemptFailure(
                AutoModeProtocol.MS_SSTP,
                "",
            ),
        )
        assertFalse(
            shouldReportSstpAttemptFailure(
                AutoModeProtocol.MS_SSTP,
                null,
            ),
        )
        assertFalse(
            shouldReportSstpAttemptFailure(
                AutoModeProtocol.SOFTETHER_TCP,
                "OSC: ERR_UNEXPECTED",
            ),
        )
        assertFalse(
            shouldReportSstpAttemptFailure(
                AutoModeProtocol.OPENVPN_TCP,
                "OSC: ERR_UNEXPECTED",
            ),
        )
        assertFalse(
            shouldReportSstpAttemptFailure(
                null,
                "OSC: ERR_UNEXPECTED",
            ),
        )
    }
}
