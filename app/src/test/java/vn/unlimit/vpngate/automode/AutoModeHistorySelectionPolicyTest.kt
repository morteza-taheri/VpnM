package vn.unlimit.vpngate.automode

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Auto Mode selection must be history-driven. Active endpoint reachability is
 * useful as a diagnostic/server-list tool, but it must not pre-filter Auto
 * Connect candidates before a real connection attempt can update history.
 */
class AutoModeHistorySelectionPolicyTest {
    private val engineSource: String by lazy {
        val file = File("src/main/java/vn/unlimit/vpngate/automode/AutoModeEngine.kt")
        assertTrue("AutoModeEngine source not found: ${file.absolutePath}", file.isFile)
        file.readText(Charsets.UTF_8)
    }

    @Test
    fun `production Auto Mode does not wire active reachability probes`() {
        assertFalse(
            "Auto Mode must not install a reachability pre-filter",
            engineSource.contains("reachabilityFilter ="),
        )
        assertFalse(
            "Auto Mode must not source its selection diagnostics from active probe RTT",
            engineSource.contains("activeRttProvider ="),
        )
        assertTrue(
            "the engine must document that real connection outcomes update history",
            engineSource.contains("real") && engineSource.contains("history"),
        )
    }
}
