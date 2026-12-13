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
 * Runs native lifecycle cases without an Activity, network socket, Session,
 * VPN permission, or TUN descriptor. Invoke with adb shell am instrument -w.
 */
@RunWith(AndroidJUnit4::class)
class SoftEtherHeadlessRuntimeTest {
    @Test
    fun offlineRuntimeLifecycleMatrix() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        SeNative.loadNativeLibrary()

        // Release must be idempotent even when no initialization has occurred.
        Log.i(TAG, "LIFECYCLE_CASE_1_RELEASE_WITHOUT_INIT_BEGIN")
        SeNative.nativeRelease()
        SeNative.nativeRelease()
        Log.i(TAG, "LIFECYCLE_CASE_1_RELEASE_WITHOUT_INIT_PASS")
        logProcThreadCensus("case1-double-release-without-init")

        Log.i(TAG, "LIFECYCLE_CASE_2_INIT_RELEASE_BEGIN")
        val baseline = readProcThreads()
        logProcThreadCensus("case2-before-init")
        val first = SeNative.runCfgSmokeTest(context, onStage = { stage ->
            Log.i(TAG, "LIFECYCLE_CASE_2_STAGE: $stage")
        })
        assertTrue(first.startsWith("PASS:"))
        Log.i(TAG, "LIFECYCLE_CASE_2_INIT_RELEASE_PASS: $first")
        logProcThreadCensus("case2-after-release", baseline)
        // An additional release after a complete lifecycle must also be safe.
        SeNative.nativeRelease()
        Log.i(TAG, "LIFECYCLE_CASE_2_RELEASE_TWICE_PASS")
        logProcThreadCensus("case2-after-second-release", baseline)

        // Deliberately stop between InitMayaqua and InitCedar. This exercises
        // cleanup of a partially initialized native subsystem.
        Log.i(TAG, "LIFECYCLE_CASE_3_PARTIAL_INIT_RELEASE_BEGIN")
        val hamcore = File(context.filesDir, "hamcore.se2")
        assertTrue("hamcore asset must have been installed by case 2", hamcore.isFile && hamcore.length() > 0L)
        val partialBaseline = readProcThreads()
        SeNative.nativeSetPaths(hamcore.absolutePath, context.cacheDir.absolutePath)
        SeNative.nativeInitMayaqua()
        Log.i(TAG, "LIFECYCLE_CASE_3_MAYAQUA_ONLY_READY")
        SeNative.nativeRelease()
        SeNative.nativeRelease()
        Log.i(TAG, "LIFECYCLE_CASE_3_PARTIAL_INIT_DOUBLE_RELEASE_PASS")
        logProcThreadCensus("case3-after-double-release", partialBaseline)
        Log.i(TAG, "LIFECYCLE_CASE_3_PARTIAL_INIT_RELEASE_PASS")

        // Inject a managed exception after native InitMayaqua has completed but
        // before InitCedar begins. This safely exercises the Kotlin finally path
        // without corrupting hamcore or invoking SoftEther's fatal Alert path.
        Log.i(TAG, "LIFECYCLE_CASE_5_INJECTED_POST_MAYAQUA_FAILURE_BEGIN")
        val failureBaseline = readProcThreads()
        var injectedFailureObserved = false
        var releaseCompleted = false
        try {
            SeNative.runCfgSmokeTest(
                context,
                onStage = { stage ->
                    if (stage == "Native runtime release completed.") {
                        releaseCompleted = true
                    }
                    Log.i(TAG, "LIFECYCLE_CASE_5_STAGE: $stage")
                },
                afterMayaquaInitialized = {
                    Log.i(TAG, "LIFECYCLE_CASE_5_INJECTING_MANAGED_FAILURE")
                    throw IllegalStateException("VPNM_TEST_POST_MAYAQUA_FAILURE")
                }
            )
        } catch (failure: IllegalStateException) {
            injectedFailureObserved = failure.message == "VPNM_TEST_POST_MAYAQUA_FAILURE"
        }
        assertTrue("Injected post-Mayaqua failure was not observed", injectedFailureObserved)
        assertTrue("nativeRelease did not complete after injected failure", releaseCompleted)
        Log.i(TAG, "LIFECYCLE_CASE_5_POST_MAYAQUA_EXCEPTION_CLEANUP_PASS")
        logProcThreadCensus("case5-after-injected-post-mayaqua-failure", failureBaseline)

        Log.i(TAG, "LIFECYCLE_CASE_4_REPEATED_INIT_RELEASE_BEGIN")
        repeat(2) { index ->
            val runBaseline = readProcThreads()
            val result = SeNative.runCfgSmokeTest(context, onStage = { stage ->
                Log.i(TAG, "LIFECYCLE_CASE_4_RUN_${index + 1}_STAGE: $stage")
            })
            assertTrue("repeat ${index + 1} failed: $result", result.startsWith("PASS:"))
            Log.i(TAG, "LIFECYCLE_CASE_4_RUN_${index + 1}_PASS: $result")
            logProcThreadCensus("case4-run-${index + 1}-after-release", runBaseline)
        }
        Log.i(TAG, "LIFECYCLE_MATRIX_PASS")
    }

    /**
     * Linux /proc view includes native pthreads that Thread.getAllStackTraces()
     * cannot enumerate. TIDs are included so before/after sets can be compared.
     */
    private fun readProcThreads(): Map<String, String> {
        val taskDir = File("/proc/self/task")
        val entries = taskDir.listFiles()
            ?: throw AssertionError("Cannot read /proc/self/task")
        val result = entries.mapNotNull { task ->
            val comm = runCatching { File(task, "comm").readText().trim() }.getOrNull()
            if (comm == null) null else task.name to comm
        }.toMap()
        assertTrue("/proc/self/task returned no readable threads", result.isNotEmpty())
        return result
    }

    private fun logProcThreadCensus(stage: String, baseline: Map<String, String>? = null) {
        val current = readProcThreads()
        val entries = current.toSortedMap().entries.joinToString("|") { (tid, name) -> "$tid:$name" }
        val added = baseline?.let { before ->
            (current.keys - before.keys).sorted().joinToString("|") { tid -> "$tid:${current[tid]}" }
        } ?: "not-compared"
        val removed = baseline?.let { before ->
            (before.keys - current.keys).sorted().joinToString(",")
        } ?: "not-compared"
        Log.i(TAG, "PROC_THREAD_CENSUS stage=$stage total=${current.size} addedSinceBaseline=$added removedSinceBaseline=$removed entries=$entries")
    }

    private companion object {
        const val TAG = "VpnMSoftEtherHeadless"
    }
}
