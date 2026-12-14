package kittoku.osc.io.incoming

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PppEchoMonitoringStateTest {
    @Test
    fun doesNotProbeOrApplyEchoTimeoutBeforeLcpIsOpened() {
        assertFalse(shouldRunPppEchoMonitoring(false))
    }

    @Test
    fun enablesEchoMonitoringAfterLcpIsOpened() {
        assertTrue(shouldRunPppEchoMonitoring(true))
    }
}
