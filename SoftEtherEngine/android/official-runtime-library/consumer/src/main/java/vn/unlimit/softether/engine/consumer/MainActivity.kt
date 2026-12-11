package vn.unlimit.softether.engine.consumer

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import org.softether.android.SeNative
import java.io.File

class MainActivity : Activity() {
    private lateinit var status: TextView
    private val mainHandler = Handler(Looper.getMainLooper())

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
                append("Official SoftEther JNI runtime probe\n\nPreparing test…")
                if (!previousStage.isNullOrBlank()) {
                    append("\n\nPrevious run reached: ")
                    append(previousStage)
                }
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12, 12, 12, 12)
            addView(status, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            ))
        })

        Log.i(TAG, "Probe activity created; scheduling offline JNI test")
        // Give Android a frame to render the diagnostic screen before native
        // loading/initialization starts on the worker thread.
        mainHandler.postDelayed({
            Thread({
                recordStage("Starting offline JNI smoke test")
                val result = runCatching {
                    SeNative.runCfgSmokeTest(applicationContext) { stage ->
                        recordStage(stage)
                    }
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
                }
            }, "softether-jni-smoke").start()
        }, 350L)
    }

    private companion object {
        const val TAG = "VpnMSoftEtherPOC"
        const val STAGE_FILE = "softether-probe-stage.txt"
    }
}
