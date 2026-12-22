package vn.unlimit.vpngate.automode

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidProbeRouteInspectorInstrumentedTest {

    @Test
    fun ownerUidReaderCanAccessPublicFrameworkApiOnApi30Plus() {
        assumeTrue("NetworkCapabilities owner UID is API 30+", Build.VERSION.SDK_INT >= 30)

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val network = manager.activeNetwork
        assumeTrue("emulator must have an active network", network != null)
        val capabilities = manager.getNetworkCapabilities(network!!)
        assertNotNull("active network capabilities must be available", capabilities)

        assertNotNull(
            "getOwnerUid must be reflectively readable on API 30+",
            VpnOwnerUidReader.read(capabilities!!, Build.VERSION.SDK_INT),
        )
    }

    @Test
    fun routeInspectorDoesNotInventTargetsWithoutAnAppOwnedVpn() {
        assumeTrue("This instrumentation contract targets API 30+", Build.VERSION.SDK_INT >= 30)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        stopFixtureAndAwaitNoOwnedVpn(context)
        assertNull(
            "no app-owned VPN must fail closed after fixture teardown",
            AndroidProbeRouteInspector(context).eligibleTargets(),
        )
    }

    @Test
    fun api33ExcludedRouteFixtureRunsOnAndroid13() {
        assertTrue(
            "This instrumentation workflow must execute the excludeRoute fixture on API 33+",
            Build.VERSION.SDK_INT >= 33,
        )
    }

    @Test
    fun liveAppOwnedVpnPublishesOnlyTargetsCoveredByItsInstalledRoutes() {
        assumeTrue("Live VPN owner attribution is API 30+", Build.VERSION.SDK_INT >= 30)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext

        grantVpnConsentForInstrumentation(context)
        val serviceIntent = Intent(context, AutoModeRouteTestVpnService::class.java)
        context.startService(serviceIntent)

        try {
            val deadline = SystemClock.elapsedRealtime() + 15_000L
            var targets: ProbeTargets? = null
            while (SystemClock.elapsedRealtime() < deadline) {
                instrumentation.waitForIdleSync()
                targets = AndroidProbeRouteInspector(context).eligibleTargets()
                if (AutoModeRouteTestVpnService.isEstablished && targets != null) break
                SystemClock.sleep(200)
            }

            assertTrue("debug VPN fixture must establish", AutoModeRouteTestVpnService.isEstablished)
            assertNotNull("inspector must identify the app-owned VPN", targets)
            val tcpHosts = targets!!.tcp.map { it.first }.toSet()
            val udpHosts = targets.udp.map { it.first }.toSet()
            val expectedHosts = if (Build.VERSION.SDK_INT >= 33) {
                // Default route admits all probe endpoints except the more-specific THROW prefix.
                setOf("8.8.8.8", "9.9.9.9", "1.0.0.1")
            } else {
                setOf("1.1.1.1", "8.8.8.8")
            }
            assertEquals(
                "TCP probe destinations must follow the effective VPN include/exclude routes",
                expectedHosts,
                tcpHosts,
            )
            assertEquals(
                "UDP probe destinations must follow the effective VPN include/exclude routes",
                expectedHosts,
                udpHosts,
            )

            if (Build.VERSION.SDK_INT >= 33) {
                val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
                val vpnNetwork = manager.allNetworks.single { network ->
                    val caps = manager.getNetworkCapabilities(network)
                    caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true &&
                        VpnOwnerUidReader.read(caps, Build.VERSION.SDK_INT) == android.os.Process.myUid()
                }
                val routes = manager.getLinkProperties(vpnNetwork)!!.routes
                assertTrue(
                    "Android 13+ LinkProperties must expose the installed RTN_THROW exclusion",
                    routes.any { route ->
                        route.type == android.net.RouteInfo.RTN_THROW &&
                            route.destination.address?.hostAddress == "1.1.1.0" &&
                            route.destination.prefixLength == 24
                    },
                )
            }
        } finally {
            stopFixtureAndAwaitNoOwnedVpn(context)
        }
    }

    /**
     * VpnService.stopService() is asynchronous. Wait for both service teardown
     * and removal of its Network from ConnectivityManager before another test
     * assumes that this package has no active VPN.
     */
    private fun stopFixtureAndAwaitNoOwnedVpn(context: Context) {
        context.startService(
            Intent(context, AutoModeRouteTestVpnService::class.java)
                .setAction(AutoModeRouteTestVpnService.ACTION_STOP),
        )
        val inspector = AndroidProbeRouteInspector(context)
        val deadline = SystemClock.elapsedRealtime() + 10_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (!AutoModeRouteTestVpnService.isEstablished &&
                inspector.eligibleTargets() == null
            ) {
                return
            }
            SystemClock.sleep(100)
        }
        assertTrue("debug VPN fixture must be destroyed", !AutoModeRouteTestVpnService.isEstablished)
        assertNull(
            "ConnectivityManager must remove the app-owned VPN Network after teardown",
            inspector.eligibleTargets(),
        )
    }

    private fun grantVpnConsentForInstrumentation(context: Context) {
        if (VpnService.prepare(context) == null) return

        // CI owns this emulator. Grant only the test target package's VPN
        // activation AppOp; this avoids brittle localized dialog matching.
        val command = "appops set ${context.packageName} ACTIVATE_VPN allow"
        val output = InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand(command)
        val commandOutput = android.os.ParcelFileDescriptor.AutoCloseInputStream(output)
            .bufferedReader()
            .use { it.readText() }

        assertNull(
            "VPN activation AppOp must make VpnService.prepare return null; command output: $commandOutput",
            VpnService.prepare(context),
        )
    }
}
