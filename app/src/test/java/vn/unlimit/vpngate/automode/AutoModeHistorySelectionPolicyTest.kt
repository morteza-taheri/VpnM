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
    fun `OpenVPN profile parsing is prepared before switching to Main`() {
        val adapterFile = File("src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt")
        assertTrue("AndroidConnectionAdapter source not found", adapterFile.isFile)
        val adapter = adapterFile.readText(Charsets.UTF_8)
        assertTrue(
            "OpenVPN profile preparation must use Dispatchers.Default",
            adapter.contains("withContext(Dispatchers.Default)") &&
                adapter.contains("prepareOpenVpnLaunch(conn, useUdp, excludedApps, bypassCidrs, attemptKey)"),
        )
        val launchBody = adapter.substringAfter("private suspend fun prepareOpenVpnLaunch(")
            .substringBefore("private fun connectOpenVpn(")
        assertTrue("profile parser must remain in the preparation function", launchBody.contains("ConfigParser()"))
        val profileStoreIo = launchBody.substringAfter("withContext(Dispatchers.IO) {").substringBefore("}")
        assertTrue(
            "temporary OpenVPN profile serialization must run on Dispatchers.IO",
            profileStoreIo.contains("ProfileManager.setTemporaryProfile(context, profile)"),
        )
        val mainConnector = adapter.substringAfter("private fun connectOpenVpn(")
            .substringBefore("private fun connectSstp(")
        assertFalse("the Main-thread connector must not parse profiles", mainConnector.contains("ConfigParser()"))
        assertTrue(
            "the excluded-app Room snapshot must be loaded on Dispatchers.IO",
            adapter.contains("val (excludedApps, bypassCidrs) = withContext(Dispatchers.IO)") &&
                adapter.contains("excludedAppDao?.getAllExcludedApps()"),
        )
        assertTrue(
            "OpenVPN launch must use the preloaded snapshot overload",
            adapter.contains("configureSplitTunneling(profile, excludedApps)"),
        )
        val softEtherConnector = adapter.substringAfter("private fun connectSoftEther(")
            .substringBefore("private suspend fun prepareOpenVpnLaunch(")
        assertFalse(
            "SoftEther launch must not query Room on Main",
            softEtherConnector.contains("excludedAppDao") || softEtherConnector.contains("getAllExcludedApps()"),
        )
        assertFalse(
            "SoftEther launch must not parse split-routing cache on Main",
            softEtherConnector.contains("softEtherBypassRoutes("),
        )
        val sstpConnector = adapter.substringAfter("private fun connectSstp(")
            .substringBefore("private fun startService(")
        assertFalse(
            "SSTP launch must not load split-routing cache on Main",
            sstpConnector.contains("applySstp(") || sstpConnector.contains("bypassCidrs("),
        )
        val softEtherPreparation = adapter.substringAfter("val preparedSoftEtherOptions = if")
            .substringBefore("val preparedOpenVpnLaunch = if")
        assertTrue(
            "SoftEther Room and CIDR preparation must run on Dispatchers.IO",
            softEtherPreparation.contains("withContext(Dispatchers.IO)") &&
                softEtherPreparation.contains("getAllExcludedApps()") &&
                softEtherPreparation.contains("softEtherBypassRoutes(dataUtil, context)"),
        )
        val sstpPreparation = adapter.substringAfter("val preparedSstpBypassCidrs = if")
            .substringBefore("withContext(Dispatchers.Main)")
        assertTrue(
            "SSTP CIDR snapshot must be loaded before entering Main",
            sstpPreparation.contains("withContext(Dispatchers.IO)") &&
                sstpPreparation.contains("SplitRoutingSettings.bypassCidrs(dataUtil, context)"),
        )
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
