package vn.unlimit.softether.engine.consumer

import android.app.Activity
import android.os.Bundle
import android.widget.TextView
import org.softether.android.SeNative

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Resolve the facade at compile time. Native calls are intentionally not
        // invoked in this packaging-only APK smoke test.
        TextView(this).apply {
            text = "Official SoftEther JNI package smoke test: ${SeNative::class.java.name}"
            setPadding(24, 24, 24, 24)
        }.also(::setContentView)
    }
}
