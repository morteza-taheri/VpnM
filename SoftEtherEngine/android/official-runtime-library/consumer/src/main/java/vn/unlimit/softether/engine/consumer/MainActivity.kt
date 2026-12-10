package vn.unlimit.softether.engine.consumer

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import org.softether.android.SeNative

class MainActivity : Activity() {
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        status = TextView(this).apply {
            textSize = 16f
            setPadding(28, 32, 28, 32)
            gravity = Gravity.CENTER_VERTICAL
            text = "Official SoftEther JNI runtime probe\n\nPreparing test…"
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12, 12, 12, 12)
            addView(status, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            ))
        })

        Log.i(TAG, "Probe activity created; starting offline JNI test")
        Thread({
            val result = runCatching {
                SeNative.runCfgSmokeTest(applicationContext) { stage ->
                    Log.i(TAG, stage)
                    runOnUiThread { status.text = "Official SoftEther JNI runtime probe\n\n$stage" }
                }
            }.fold(
                onSuccess = { "PASS\n\n$it" },
                onFailure = { error ->
                    Log.e(TAG, "JNI smoke test failed", error)
                    "FAIL\n\n${error.javaClass.name}: ${error.message ?: "no details"}"
                }
            )
            Log.i(TAG, "Probe finished: $result")
            runOnUiThread { status.text = "Official SoftEther JNI runtime probe\n\n$result" }
        }, "softether-jni-smoke").start()
    }

    private companion object {
        const val TAG = "VpnMSoftEtherPOC"
    }
}
