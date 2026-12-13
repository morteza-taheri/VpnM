package vn.unlimit.softether.engine.consumer

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.softether.android.SeNative
import java.io.File

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var runButton: Button

    private fun recordStage(message: String) {
        // Persist before touching JNI. If native code aborts the process, the
        // last completed marker survives and identifies the failing boundary.
        runCatching {
            File(filesDir, STAGE_FILE).writeText(message, Charsets.UTF_8)
        }.onFailure { Log.w(TAG, "Could not persist probe stage", it) }
        Log.i(TAG, message)
        runOnUiThread {
            if (::status.isInitialized) {
                status.text = "Official SoftEther JNI runtime probe\n\n$message"
            }
        }
    }

    private fun startSmokeTest() {
        runButton.isEnabled = false
        runButton.text = "Test running…"
        recordStage("Starting offline JNI smoke test")
        Thread({
            val result = runCatching {
                SeNative.runCfgSmokeTest(
                    context = applicationContext,
                    onStage = { stage -> recordStage(stage) }
                )
            }.fold(
                onSuccess = { "PASS\n\n$it" },
                onFailure = { error ->
                    Log.e(TAG, "JNI smoke test failed", error)
                    "FAIL\n\n${error.javaClass.name}: ${error.message ?: "no details"}"
                }
            )
            Log.i(TAG, "Probe finished: $result")
            recordStage("Finished: $result")
            runOnUiThread {
                status.text = "Official SoftEther JNI runtime probe\n\n$result"
                runButton.isEnabled = true
                runButton.text = "Run test again"
            }
        }, "softether-jni-smoke").start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val previousStage = runCatching {
            File(filesDir, STAGE_FILE).takeIf { it.isFile }?.readText(Charsets.UTF_8)
        }.getOrNull()

        status = TextView(this).apply {
            textSize = 16f
            setPadding(28, 32, 28, 32)
            gravity = Gravity.CENTER_VERTICAL
            text = buildString {
                append("Official SoftEther JNI runtime probe\n\nReady. The test does not establish a VPN connection.")
                if (!previousStage.isNullOrBlank()) {
                    append("\n\nPrevious run reached:\n")
                    append(previousStage)
                }
                append("\n\nPress the button to start a new offline test.")
            }
        }
        runButton = Button(this).apply {
            text = "Run offline JNI test"
            setOnClickListener { startSmokeTest() }
        }

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12, 12, 12, 12)
            addView(status, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            ))
            addView(runButton, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        })

        Log.i(TAG, "Probe activity created; waiting for explicit test request")
    }

    private companion object {
        const val TAG = "VpnMSoftEtherPOC"
        const val STAGE_FILE = "softether-probe-stage.txt"
    }
}
