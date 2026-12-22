package vn.unlimit.vpngate.automode

import android.content.Context
import android.net.NetworkCapabilities
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidProbeRouteInspectorInstrumentedTest {

    @Test
    fun ownerUidReaderCanAccessPublicFrameworkApiOnApi30Plus() {
        assumeTrue("NetworkCapabilities owner UID is API 30+", Build.VERSION.SDK_INT >= 30)

        val capabilities = NetworkCapabilities.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .build()

        // A Builder-created capabilities object has an unset owner (-1), but
        // the public getter must still be reflectively accessible on API 30+.
        assertNotNull(
            "getOwnerUid must be readable on API 30+ even when no owner is assigned",
            VpnOwnerUidReader.read(capabilities, Build.VERSION.SDK_INT),
        )
    }

    @Test
    fun routeInspectorDoesNotInventTargetsWithoutAnAppOwnedVpn() {
        assumeTrue("This instrumentation contract targets API 30+", Build.VERSION.SDK_INT >= 30)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val targets = AndroidProbeRouteInspector(context).eligibleTargets()

        // The fresh CI emulator has no app-owned VPN session. Unknown or
        // absent ownership must not produce a probe target snapshot.
        assertNull("no app-owned VPN must fail closed", targets)
    }
}
