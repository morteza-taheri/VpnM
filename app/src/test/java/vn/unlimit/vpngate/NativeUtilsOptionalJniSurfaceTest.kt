package vn.unlimit.vpngate

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class NativeUtilsOptionalJniSurfaceTest {
    private fun nativeUtilsSource(): String {
        val source = File("../vpnLib/src/main/java/de/blinkt/openvpn/core/NativeUtils.java")
        assertTrue("vpnLib NativeUtils source must be available to this verification test", source.isFile)
        return source.readText()
    }

    @Test
    fun optionalOpenSslJniApiIsNotExposedWithoutItsNativeLibraries() {
        val source = nativeUtilsSource()
        listOf(
            "getOpenSSLVersionString",
            "getOpenSSLVersion(",
            "getOpenSSLSpeed(",
            "openSSLlengths",
            "osslutil",
            "osslspeedtest"
        ).forEach { symbol ->
            assertFalse("Unexpected unsupported OpenSSL JNI symbol: $symbol", source.contains(symbol))
        }
    }

    @Test
    fun requiredOpenVpnUtilityJniApiRemainsAvailable() {
        val source = nativeUtilsSource()
        assertTrue(source.contains("public static String getNativeAPI()"))
        assertTrue(source.contains("getJNIAPI()"))
        assertTrue(source.contains("System.loadLibrary(\"ovpnutil\")"))
    }
}
