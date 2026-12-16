package vn.unlimit.softether.engine.consumer

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * D2 regression: clicking "Run offline JNI smoke test" on the real
 * MainActivity must not crash with "lateinit property runButton has not been
 * initialized", a second click while running must be rejected without
 * crashing, and the smoke test must finish with a PASS status.
 */
@RunWith(AndroidJUnit4::class)
class MainActivitySmokeButtonTest {
    private fun findViews(root: View, predicate: (View) -> Boolean): List<View> {
        val out = mutableListOf<View>()
        fun visit(view: View) {
            if (predicate(view)) out += view
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) visit(view.getChildAt(index))
            }
        }
        visit(root)
        return out
    }

    private fun statusText(activity: MainActivity): String {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var text = ""
        instrumentation.runOnMainSync {
            val status = findViews(activity.window.decorView) { view ->
                view is TextView && view.tag == MainActivity.STATUS_VIEW_TAG
            }.firstOrNull() as? TextView
            text = status?.text?.toString().orEmpty()
        }
        return text
    }

    @Test(timeout = 150_000)
    fun smokeButtonIsInitializedHandlesDoubleClickAndFinishesWithoutCrash() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = instrumentation.startActivitySync(intent) as MainActivity
        try {
            var smokeButton: Button? = null
            instrumentation.runOnMainSync {
                smokeButton = findViews(activity.window.decorView) { view ->
                    view is Button && view.text?.toString() == "Run offline JNI smoke test"
                }.firstOrNull() as? Button
            }
            val button = smokeButton
                ?: throw AssertionError("Run offline JNI smoke test button was not found")

            // Both clicks run on the UI thread; the old code threw
            // UninitializedPropertyAccessException here and crashed the process.
            instrumentation.runOnMainSync {
                button.performClick()
                button.performClick()
            }
            Log.i(TAG, "SMOKE_BUTTON_DOUBLE_CLICK_DISPATCHED")

            val deadline = SystemClock.elapsedRealtime() + 120_000L
            var lastStatus = ""
            var finished = false
            while (SystemClock.elapsedRealtime() < deadline) {
                lastStatus = statusText(activity)
                if (lastStatus.contains("Offline test finished:")) {
                    finished = true
                    break
                }
                if (lastStatus.contains("Stop the test VPN")) {
                    throw AssertionError("Smoke test refused to start because a VPN is active: $lastStatus")
                }
                SystemClock.sleep(250L)
            }
            assertTrue("Offline smoke test did not finish; last status: $lastStatus", finished)
            assertTrue(
                "Offline smoke test did not pass: ${lastStatus.take(400)}",
                lastStatus.contains("Offline test finished: PASS")
            )
            Log.i(TAG, "MAIN_ACTIVITY_SMOKE_BUTTON_PASS")
        } finally {
            instrumentation.runOnMainSync { runCatching { activity.finish() } }
        }
    }

    private companion object {
        const val TAG = "VpnMSoftEtherSmokeButton"
    }
}
