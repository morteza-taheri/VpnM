package vn.unlimit.softether.test

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import vn.unlimit.softether.test.model.NativeTestResult

/**
 * Isolated hermetic AM-015 resolver tests.
 *
 * This class deliberately does not share NativeConnectionTest's VPNGate
 * @BeforeClass discovery, so the resolver lifecycle test has no network setup.
 */
@RunWith(AndroidJUnit4::class)
class BoundedResolverInstrumentationTest {
    companion object {
        init {
            System.loadLibrary("softether_test")
        }
    }

    private external fun nativeTestBoundedResolverLifecycle(): NativeTestResult

    @Test
    fun boundedResolverWorkerLifecycle() {
        val result = nativeTestBoundedResolverLifecycle()
        assertTrue(
            "Bounded resolver lifecycle failed: ${result.errorMessage} (code: ${result.errorCode})",
            result.success
        )
    }
}
