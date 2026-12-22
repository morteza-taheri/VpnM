package vn.unlimit.vpngate.automode

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
        assertNull(
            "no app-owned VPN must fail closed",
            AndroidProbeRouteInspector(context).eligibleTargets(),
        )
    }

    @Test
    fun liveAppOwnedVpnPublishesOnlyTargetsCoveredByItsInstalledRoutes() {
        assumeTrue("Live VPN owner attribution is API 30+", Build.VERSION.SDK_INT >= 30)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext

        authorizeVpnIfNeeded(context)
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
            assertTrue("route 1.1.1.0/24 must admit probe target 1.1.1.1", "1.1.1.1" in tcpHosts)
            assertTrue("route 8.8.8.0/24 must admit probe target 8.8.8.8", "8.8.8.8" in tcpHosts)
        } finally {
            context.stopService(serviceIntent)
            val stopDeadline = SystemClock.elapsedRealtime() + 5_000L
            while (AutoModeRouteTestVpnService.isEstablished &&
                SystemClock.elapsedRealtime() < stopDeadline
            ) {
                SystemClock.sleep(100)
            }
        }
    }

    private fun authorizeVpnIfNeeded(context: Context) {
        val consentIntent = VpnService.prepare(context) ?: return
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        context.startActivity(consentIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

        val deadline = SystemClock.elapsedRealtime() + 15_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            if (root != null && clickVpnConsentButton(root)) {
                SystemClock.sleep(500)
                if (VpnService.prepare(context) == null) return
            }
            SystemClock.sleep(200)
        }
        throw AssertionError("VPN consent dialog was not approved by instrumentation")
    }

    private fun clickVpnConsentButton(root: AccessibilityNodeInfo): Boolean {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            val label = node.text?.toString()?.trim()?.lowercase().orEmpty()
            if (node.isEnabled && node.isClickable &&
                label in setOf("ok", "allow", "allow vpn", "start")
            ) {
                return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            for (index in 0 until node.childCount) {
                node.getChild(index)?.let(stack::add)
            }
        }
        return false
    }
}
