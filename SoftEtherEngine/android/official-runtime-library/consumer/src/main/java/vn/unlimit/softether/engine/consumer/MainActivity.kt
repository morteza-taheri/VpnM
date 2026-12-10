package vn.unlimit.softether.engine.consumer

import android.app.Activity
import android.os.Bundle
import android.widget.TextView
import org.softether.android.SeNative

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val result = runCatching { SeNative.runCfgSmokeTest() }
            .getOrElse { error ->
                "FAIL: ${error.javaClass.simpleName}: ${error.message ?: "no details"}"
            }

        TextView(this).apply {
            text = "Official SoftEther JNI runtime smoke test\n\n$result"
            setPadding(24, 24, 24, 24)
        }.also(::setContentView)
    }
}
