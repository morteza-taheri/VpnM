package vn.unlimit.softether.engine.consumer

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.softether.android.SeNative
import java.io.File

/**
 * Runs native lifecycle cases without an Activity, network socket, VPN permission,
 * Session, or TUN descriptor. Invoke with adb shell am instrument -w.
 */
@RunWith(AndroidJUnit4::class)
class SoftEtherHeadlessRuntimeTest {
    @Test
    fun offlineRuntimeLifecycleMatrix() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        SeNative.loadNativeLibrary()

        Log.i(TAG, "LIFECYCLE_CASE_1_RELEASE_WITHOUT_INIT_BEGIN")
        SeNative.nativeRelease()
        Log.i(TAG, "LIFECYCLE_CASE_1_RELEASE_WITHOUT_INIT_PASS")
        logThreadCensus("case1-release-without-init")

        Log.i(TAG, "LIFECYCLE_CASE_2_INIT_RELEASE_BEGIN")
        val first = SeNative.runCfgSmokeTest(context) { stage ->
            Log.i(TAG, "LIFECYCLE_CASE_2_STAGE: $stage")
        }
        assertTrue(first.startsWith("PASS:"))
        Log.i(TAG, "LIFECYCLE_CASE_2_INIT_RELEASE_PASS: $first")
        logThreadCensus("case2-init-release")

        // Deliberately stop between InitMayaqua and InitCedar. This models a
        // managed-side startup failure at the earliest split-init boundary.
        Log.i(TAG, "LIFECYCLE_CASE_3_PARTIAL_INIT_RELEASE_BEGIN")
        val hamcore = File(context.filesDir, "hamcore.se2")
        assertTrue("hamcore asset must have been installed by case 2", hamcore.isFile && hamcore.length() > 0L)
        SeNative.nativeSetPaths(hamcore.absolutePath, context.cacheDir.absolutePath)
        SeNative.nativeInitMayaqua()
        Log.i(TAG, "LIFECYCLE_CASE_3_MAYAQUA_ONLY_READY")
        SeNative.nativeRelease()
        Log.i(TAG, "LIFECYCLE_CASE_3_PARTIAL_INIT_RELEASE_PASS")
        logThreadCensus("case3-mayaqua-only-release")

        Log.i(TAG, "LIFECYCLE_CASE_4_REPEATED_INIT_RELEASE_BEGIN")
        repeat(2) { index ->
            val result = SeNative.runCfgSmokeTest(context) { stage ->
                Log.i(TAG, "LIFECYCLE_CASE_4_RUN_${index + 1}_STAGE: $stage")
            }
            assertTrue("repeat ${index + 1} failed: $result", result.startsWith("PASS:"))
            Log.i(TAG, "LIFECYCLE_CASE_4_RUN_${index + 1}_PASS: $result")
        }
        Log.i(TAG, "LIFECYCLE_MATRIX_PASS")
    }

    private fun logThreadCensus(stage: String) {
        val threads = Thread.getAllStackTraces().keys
        val nativeCandidates = threads
            .map { it.name }
            .filter { it.contains("mayaqua", true) || it.contains("cedar", true) ||
                it.contains("session", true) || it.contains("vlan", true) ||
                it.equals("tick", true) || it.equals("pss", true) || it.equals("penc", true) }
            .distinct()
            .sorted()
        Log.i(TAG, "THREAD_CENSUS stage=$stage total=${threads.size} nativeCandidates=${nativeCandidates.joinToString(",")}")
    }

    private companion object {
        const val TAG = "VpnMSoftEtherHeadless"
    }
}
