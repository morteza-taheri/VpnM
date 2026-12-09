package vn.unlimit.softether.test

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import vn.unlimit.softether.test.model.NativeTestResult

/** Device-side regression tests for the native pre-authentication TLS pin gate. */
@RunWith(AndroidJUnit4::class)
class NativeSecurityTest {
    companion object {
        init {
            System.loadLibrary("softether")
            System.loadLibrary("softether_test")
        }
    }

    private external fun nativeTestPeerFingerprintPin(): NativeTestResult

    @Test
    fun nativePeerFingerprintPinValidation() {
        val result = nativeTestPeerFingerprintPin()
        assertTrue("Native TLS pin validation failed: ${result.errorMessage}", result.success)
    }
}
