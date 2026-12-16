package vn.unlimit.softether.engine.consumer

import android.app.Activity
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.softether.android.SeNative
import vn.unlimit.softether.engine.OfficialSoftEtherTestVpnService
import java.io.File
import java.net.URL
import javax.net.ssl.HttpsURLConnection

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var runButton: Button
    private lateinit var hostField: EditText
    private lateinit var portField: EditText
    private lateinit var hubField: EditText
    private lateinit var usernameField: EditText
    private lateinit var passwordField: EditText
    private lateinit var dnsField: EditText
    private lateinit var mtuField: EditText
    private lateinit var trafficProbeUrlField: EditText
    private lateinit var trafficProbeButton: Button
    private var pendingVpnStart: android.content.Intent? = null

    private fun recordStage(message: String) {
        // Persist before touching JNI. If native code aborts the process, the
        // last completed marker survives and identifies the failing boundary.
        runCatching {
            File(filesDir, STAGE_FILE).writeText(message, Charsets.UTF_8)
        }.onFailure { Log.w(TAG, "Could not persist probe stage", it) }
        Log.i(TAG, message)
        runOnUiThread {
            if (::status.isInitialized) {
                status.text = message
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
            recordStage("Offline test finished: $result")
            runOnUiThread {
                runButton.isEnabled = true
                runButton.text = "Run offline JNI test again"
            }
        }, "softether-jni-smoke").start()
    }

    private fun addField(
        parent: LinearLayout,
        label: String,
        hint: String,
        inputType: Int,
        defaultValue: String = ""
    ): EditText {
        parent.addView(TextView(this).apply {
            text = label
            textSize = 14f
            setPadding(4, 12, 4, 2)
        })
        return EditText(this).apply {
            this.hint = hint
            this.inputType = inputType
            setSingleLine(true)
            setText(defaultValue)
            parent.addView(this, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
    }

    private fun buildVpnStartIntent(): android.content.Intent? {
        val host = hostField.text.toString().trim()
        val port = portField.text.toString().trim().toIntOrNull()
        val hub = hubField.text.toString().trim()
        val username = usernameField.text.toString().trim()
        val password = passwordField.text.toString()
        val dns = dnsField.text.toString().trim()
        val mtu = mtuField.text.toString().trim().toIntOrNull() ?: 1400
        if (host.isBlank() || port == null || port !in 1..65535 || hub.isBlank() ||
            username.isBlank() || password.isEmpty() || mtu !in 576..9000
        ) {
            status.text = "Enter a valid server, port, hub, username and password. MTU must be 576..9000."
            return null
        }
        return android.content.Intent(this, OfficialSoftEtherTestVpnService::class.java).apply {
            action = OfficialSoftEtherTestVpnService.ACTION_START
            putExtra(OfficialSoftEtherTestVpnService.EXTRA_HOST, host)
            putExtra(OfficialSoftEtherTestVpnService.EXTRA_PORT, port)
            putExtra(OfficialSoftEtherTestVpnService.EXTRA_HUB, hub)
            putExtra(OfficialSoftEtherTestVpnService.EXTRA_USERNAME, username)
            putExtra(OfficialSoftEtherTestVpnService.EXTRA_PASSWORD, password)
            putExtra(OfficialSoftEtherTestVpnService.EXTRA_DNS_IPV4, dns)
            putExtra(OfficialSoftEtherTestVpnService.EXTRA_MTU, mtu)
        }
    }

    private fun launchVpnService(intent: android.content.Intent) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            status.text = "VPN test start requested. Watch Logcat tag $VPN_LOG_TAG for native connection, TUN attachment and packet-test status."
            Log.i(TAG, "User requested isolated test VpnService start")
        } catch (failure: Throwable) {
            Log.e(TAG, "Could not start isolated test VpnService", failure)
            status.text = "Could not start test VPN: ${failure.javaClass.simpleName}: ${failure.message}"
        }
    }

    private fun requestVpnPermissionAndStart() {
        val intent = buildVpnStartIntent() ?: return
        pendingVpnStart = intent
        val permissionIntent = VpnService.prepare(this)
        if (permissionIntent == null) {
            pendingVpnStart = null
            launchVpnService(intent)
        } else {
            @Suppress("DEPRECATION")
            startActivityForResult(permissionIntent, VPN_PERMISSION_REQUEST)
        }
    }

    @Deprecated("The isolated test harness uses the platform VPN consent activity.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != VPN_PERMISSION_REQUEST) return
        val pending = pendingVpnStart
        pendingVpnStart = null
        if (resultCode == RESULT_OK && pending != null) {
            launchVpnService(pending)
        } else {
            status.text = "VPN permission was not granted; no test tunnel was started."
        }
    }

    private fun requestVpnStop() {
        val intent = android.content.Intent(this, OfficialSoftEtherTestVpnService::class.java).apply {
            action = OfficialSoftEtherTestVpnService.ACTION_STOP
        }
        runCatching { startService(intent) }
            .onSuccess { status.text = "VPN stop requested; wait for native workers to join. Check Logcat for final STOPPED status." }
            .onFailure { status.text = "Could not request VPN stop: ${it.message}" }
    }

    /**
     * A successful HTTPS response while Android reports the VPN as its active
     * network is an end-to-end bidirectional packet check for this test TUN.
     * The endpoint is configurable because the VPN hub must provide egress to it.
     */
    private fun runTunnelTrafficProbe() {
        val endpoint = runCatching { URL(trafficProbeUrlField.text.toString().trim()) }.getOrNull()
        if (endpoint == null || endpoint.protocol != "https" || endpoint.host.isBlank()) {
            status.text = "Enter a valid HTTPS endpoint reachable through the VPN."
            return
        }
        trafficProbeButton.isEnabled = false
        status.text = "Checking VPN default route and HTTPS round trip…"
        Thread({
            val result = runCatching {
                val connectivity = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
                val active = connectivity.activeNetwork
                    ?: error("Android has no active default network")
                val capabilities = connectivity.getNetworkCapabilities(active)
                    ?: error("Android could not read active-network capabilities")
                check(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    "The active default network is not a VPN"
                }
                val connection = endpoint.openConnection() as? HttpsURLConnection
                    ?: error("HTTPS connection could not be created")
                try {
                    connection.connectTimeout = 10_000
                    connection.readTimeout = 15_000
                    connection.requestMethod = "GET"
                    connection.instanceFollowRedirects = false
                    val code = connection.responseCode
                    check(code in 200..299) { "HTTPS endpoint returned HTTP $code" }
                    val body = connection.inputStream.bufferedReader().use { it.readText().take(4096) }
                    check(body.isNotBlank()) { "HTTPS endpoint returned an empty response" }
                    "PASS: active Android network is VPN; HTTPS returned HTTP $code with ${body.length} response characters. Bidirectional traffic crossed the test VPN route."
                } finally {
                    connection.disconnect()
                }
            }.fold(
                onSuccess = { it },
                onFailure = { "FAIL: ${it.javaClass.simpleName}: ${it.message ?: "no details"}" }
            )
            Log.i(TAG, "Tunnel traffic probe: $result")
            runOnUiThread {
                status.text = result
                trafficProbeButton.isEnabled = true
            }
        }, "softether-tun-traffic-probe").start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val previousStage = runCatching {
            File(filesDir, STAGE_FILE).takeIf { it.isFile }?.readText(Charsets.UTF_8)
        }.getOrNull()

        status = TextView(this).apply {
            textSize = 14f
            setPadding(8, 12, 8, 12)
            gravity = Gravity.CENTER_VERTICAL
            text = buildString {
                append("Official SoftEther isolated runtime test\n")
                append("Offline smoke test does not connect to a VPN server.\n")
                if (!previousStage.isNullOrBlank()) {
                    append("\nPrevious run: ")
                    append(previousStage)
                }
            }
        }

        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 12, 16, 20)
        }
        form.addView(TextView(this).apply {
            text = "Real-server TUN test (isolated test service only)"
            textSize = 18f
            setPadding(4, 12, 4, 4)
        })
        form.addView(TextView(this).apply {
            text = "Use a permitted test account. The password is kept only in this Activity's memory and is not written to disk or Logcat."
            textSize = 13f
        })
        hostField = addField(form, "Server hostname or IP", "vpn.example.net", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        portField = addField(form, "Server port", "443", InputType.TYPE_CLASS_NUMBER, "443")
        hubField = addField(form, "Virtual Hub", "HUB")
        usernameField = addField(form, "Username", "test-user")
        passwordField = addField(form, "Password", "Test account password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        dnsField = addField(form, "Optional tunnel DNS IPv4", "Leave blank to omit", InputType.TYPE_CLASS_TEXT)
        mtuField = addField(form, "TUN MTU", "1400", InputType.TYPE_CLASS_NUMBER, "1400")
        trafficProbeUrlField = addField(
            form,
            "HTTPS endpoint for bidirectional VPN test",
            "https://1.1.1.1/cdn-cgi/trace",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            "https://1.1.1.1/cdn-cgi/trace"
        )

        form.addView(Button(this).apply {
            text = "Request VPN permission and start test tunnel"
            setOnClickListener { requestVpnPermissionAndStart() }
        })
        trafficProbeButton = Button(this).apply {
            text = "Test bidirectional traffic through VPN"
            setOnClickListener { runTunnelTrafficProbe() }
        }
        form.addView(trafficProbeButton)
        form.addView(Button(this).apply {
            text = "Stop test tunnel"
            setOnClickListener { requestVpnStop() }
        })
        form.addView(Button(this).apply {
            text = "Run offline JNI smoke test"
            setOnClickListener { startSmokeTest() }
        })
        form.addView(status, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        setContentView(ScrollView(this).apply {
            addView(form)
        })
        Log.i(TAG, "Isolated SoftEther test activity ready")
    }

    private companion object {
        const val TAG = "VpnMSoftEtherPOC"
        const val VPN_LOG_TAG = "VpnMSoftEtherTestVpn"
        const val STAGE_FILE = "softether-probe-stage.txt"
        const val VPN_PERMISSION_REQUEST = 2402
    }
}
