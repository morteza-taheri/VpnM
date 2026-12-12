package vn.unlimit.softether.engine.consumer

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith
import org.softether.android.SeNative

/**
 * Runs the official Mayaqua/Cedar/CFG smoke test without creating an Activity
 * or a UI RenderThread. Invoke with: adb shell am instrument -w
 * vn.unlimit.softether.engine.consumer.api29.test/androidx.test.runner.AndroidJUnitRunner
 */
@RunWith(AndroidJUnit4::class)
class SoftEtherHeadlessRuntimeTest {
    @Test
    fun offlineCfgSmokeTestWithoutActivity() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        Log.i(TAG, "HEADLESS_TEST_BEGIN")
        val result = SeNative.runCfgSmokeTest(context) { stage ->
            Log.i(TAG, "HEADLESS_STAGE: $stage")
        }
        Log.i(TAG, "HEADLESS_TEST_PASS: $result")
    }

    private companion object {
        const val TAG = "VpnMSoftEtherHeadless"
    }
}
