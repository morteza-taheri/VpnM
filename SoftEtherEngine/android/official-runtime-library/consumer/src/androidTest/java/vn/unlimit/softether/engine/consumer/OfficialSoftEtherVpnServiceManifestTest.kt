package vn.unlimit.softether.engine.consumer

import android.Manifest
import android.content.ComponentName
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import vn.unlimit.softether.engine.OfficialSoftEtherTestVpnService

/**
 * Verifies the isolated VpnService survives manifest merging into the actual
 * consumer APK. This is a packaging/contract test; it does not start a VPN,
 * request consent, or contact a remote server.
 */
@RunWith(AndroidJUnit4::class)
class OfficialSoftEtherVpnServiceManifestTest {
    @Test
    fun officialTestServiceIsDeclaredAsProtectedVpnService() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val component = ComponentName(context, OfficialSoftEtherTestVpnService::class.java)
        val info = context.packageManager.getServiceInfo(
            component,
            PackageManager.GET_META_DATA
        )

        assertTrue(VpnService::class.java.isAssignableFrom(OfficialSoftEtherTestVpnService::class.java))
        assertEquals(Manifest.permission.BIND_VPN_SERVICE, info.permission)
        assertFalse("Test VPN service must not be exported", info.exported)
        assertTrue("Test VPN service must be enabled", info.enabled)
    }

    @Test
    fun specialUseForegroundServiceDeclarationIsPresentOnAndroid14Plus() {
        if (Build.VERSION.SDK_INT < 34) return

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val component = ComponentName(context, OfficialSoftEtherTestVpnService::class.java)
        val info = context.packageManager.getServiceInfo(component, PackageManager.GET_META_DATA)

        assertTrue(
            "Android 14+ VPN service must declare the specialUse foreground type",
            info.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE != 0
        )
        if (Build.VERSION.SDK_INT >= 31) {
            val property = context.packageManager.getProperty(
                "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE",
                component
            )
            assertNotNull(property)
            assertEquals(
                "isolated SoftEther native-engine acceptance test",
                property.getString()
            )
        }
    }
}
