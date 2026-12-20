package vn.unlimit.softether.engine.consumer

import android.app.Activity
import android.app.AlertDialog
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import org.softether.android.SeNative
import vn.unlimit.softether.engine.OfficialSoftEtherTestVpnService
import java.io.File
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var runButton: Button
    private lateinit var hostField: EditText
    private lateinit var destinationField: EditText
    private lateinit var portField: EditText
    private lateinit var hubField: EditText
    private lateinit var usernameField: EditText
    private lateinit var passwordField: EditText
    private lateinit var dnsField: EditText
    private lateinit var mtuField: EditText
    private lateinit var trafficProbeUrlField: EditText
    private lateinit var trafficProbeButton: Button
    private lateinit var authModeSpinner: Spinner
    private lateinit var tlsModeSpinner: Spinner
    private var pendingVpnStart: android.content.Intent? = null
    private var vpnStartRequested = false
    private val smokeTestRunning = java.util.concurrent.atomic.AtomicBoolean(false)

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
        if (!smokeTestRunning.compareAndSet(false, true)) {
            if (::status.isInitialized) {
                status.text = "The offline JNI smoke test is already running."
            }
            return
        }
        val connectivity = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = connectivity.activeNetwork
        val isVpnActive = active?.let(connectivity::getNetworkCapabilities)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        if (vpnStartRequested || isVpnActive) {
            smokeTestRunning.set(false)
            if (::status.isInitialized) {
                status.text = "Stop the test VPN and reopen this app before running the offline JNI smoke test; both use process-global Cedar/Mayaqua."
            }
            return
        }
        runButton.isEnabled = false
        runButton.text = "Test running…"
        recordStage("Starting offline JNI smoke test")
        Thread({
            try {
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
            } finally {
                smokeTestRunning.set(false)
                runOnUiThread {
                    if (::runButton.isInitialized) {
                        runButton.isEnabled = true
                        runButton.text = "Run offline JNI test again"
                    }
                }
            }
        }, "softether-jni-smoke").start()
    }

    private fun addField(
        parent: LinearLayout,
        label: String,
        hint: String,
        inputType: Int = InputType.TYPE_CLASS_TEXT,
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

    private fun isNumericIpv4(value: String): Boolean {
        val parts = value.split('.')
        return parts.size == 4 && parts.all {
            it.isNotEmpty() && it.all(Char::isDigit) && (it.toIntOrNull() ?: -1) in 0..255
        }
    }

    private fun selectedAuthMethod(): String =
        if (authModeSpinner.selectedItemPosition == 1) {
            OfficialSoftEtherTestVpnService.AUTH_PASSWORD
        } else {
            OfficialSoftEtherTestVpnService.AUTH_ANONYMOUS
        }

    private fun selectedTlsMode(): String = when (tlsModeSpinner.selectedItemPosition) {
        1 -> OfficialSoftEtherTestVpnService.TLS_MODE_CUSTOM_CA
        2 -> OfficialSoftEtherTestVpnService.TLS_MODE_INSECURE
        else -> OfficialSoftEtherTestVpnService.TLS_MODE_STANDARD
    }

    private fun buildVpnStartIntent(): android.content.Intent? {
        val host = hostField.text.toString().trim()
        val destination = destinationField.text.toString().trim()
        val port = portField.text.toString().trim().toIntOrNull()
        val hub = hubField.text.toString().trim()
        val username = usernameField.text.toString().trim()
        val password = passwordField.text.toString()
        val dns = dnsField.text.toString().trim()
        val mtu = mtuField.text.toString().trim().toIntOrNull() ?: 1400
        val authMethod = selectedAuthMethod()
        val tlsMode = selectedTlsMode()
        val caFile = File(filesDir, OfficialSoftEtherTestVpnService.CUSTOM_CA_FILE)
        val destinationValid = destination.isEmpty() || isNumericIpv4(destination)
        val passwordAuth = authMethod == OfficialSoftEtherTestVpnService.AUTH_PASSWORD
        if (host.isBlank() || port == null || port !in 1..65535 || hub.isBlank() ||
            (passwordAuth && username.isBlank()) || (passwordAuth && password.isEmpty()) ||
            mtu !in 576..9000 || !destinationValid ||
            (tlsMode == OfficialSoftEtherTestVpnService.TLS_MODE_CUSTOM_CA && !caFile.isFile)
        ) {
            status.text = "Enter a valid TLS hostname, port and hub. " +
                "Password is required only for Password authentication. " +
                "Destination override must be blank or a numeric IPv4 address. MTU must be 576..9000."
            return null
        }
        return android.content.Intent(this, OfficialSoftEtherTestVpnService::class.java).apply {
            action = OfficialSoftEtherTestVpnService.ACTION_START
            putExtra(OfficialSoftEtherTestVpnService.EXTRA_HOST, host)
            putExtra(OfficialSoftEtherTestVpnService.EXTRA_TLS_HOSTNAME, host)
            putExtra(OfficialSoftEtherTestVpnService.EXTRA_DESTINATION_IPV4, destination)
            putExtra(OfficialSoftEtherTestVpnService.EXTRA_PORT, port)
            putExtra(OfficialSoftEtherTestVpnService.EXTRA_HUB, hub)
            putExtra(OfficialSoftEtherTestVpnService.EXTRA_USERNAME, username)
            putExtra(OfficialSoftEtherTestVpnService.EXTRA_PASSWORD, password)
            putExtra(OfficialSoftEtherTestVpnService.EXTRA_AUTH_METHOD, authMethod)
            putExtra(OfficialSoftEtherTestVpnService.EXTRA_DNS_IPV4, dns)
            putExtra(OfficialSoftEtherTestVpnService.EXTRA_MTU, mtu)
            putExtra(OfficialSoftEtherTestVpnService.EXTRA_TLS_MODE, tlsMode)
            putExtra(
                OfficialSoftEtherTestVpnService.EXTRA_INSECURE_CONFIRMED,
                tlsMode != OfficialSoftEtherTestVpnService.TLS_MODE_INSECURE || insecureTlsConfirmed
            )
        }
    }

    private var insecureTlsConfirmed = false

    private fun launchVpnService(intent: android.content.Intent) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            vpnStartRequested = true
            if (::passwordField.isInitialized) passwordField.text.clear()
            status.text = "VPN test start requested. Watch Logcat tag $VPN_LOG_TAG for native connection, TUN attachment and packet-test status."
            Log.i(TAG, "User requested isolated test VpnService start")
        } catch (failure: Throwable) {
            Log.e(TAG, "Could not start isolated test VpnService", failure)
            status.text = "Could not start test VPN: ${failure.javaClass.simpleName}: ${failure.message}"
        }
    }

    private fun requestVpnPermissionAndStart() {
        val intent = buildVpnStartIntent() ?: return
        if (selectedTlsMode() == OfficialSoftEtherTestVpnService.TLS_MODE_INSECURE) {
            AlertDialog.Builder(this)
                .setTitle("Disable TLS certificate validation?")
                .setMessage(
                    "DANGER: the server identity will not be verified. A man-in-the-middle may impersonate the VPN server, intercept or modify traffic, and expose data. Use only for a disposable test on a network you trust. This is not a secure acceptance test."
                )
                .setNegativeButton("Cancel", null)
                .setPositiveButton("I understand — continue") { _, _ ->
                    insecureTlsConfirmed = true
                    val confirmedIntent = android.content.Intent(intent).putExtra(
                        OfficialSoftEtherTestVpnService.EXTRA_INSECURE_CONFIRMED, true
                    )
                    beginVpnPermissionFlow(confirmedIntent)
                }
                .show()
        } else {
            insecureTlsConfirmed = false
            beginVpnPermissionFlow(intent)
        }
    }

    private fun beginVpnPermissionFlow(intent: android.content.Intent) {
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

    private fun importCustomCaCertificate() {
        AlertDialog.Builder(this)
            .setTitle("Trust an additional CA certificate?")
            .setMessage(
                "A CA trust anchor can authorize multiple server certificates issued by that CA. " +
                    "This is not a pin to one server certificate. Only import a CA you control or " +
                    "explicitly intend to trust. Certificate-chain and TLS-hostname checks remain enabled."
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Choose CA certificate") { _, _ ->
                val intent = android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(android.content.Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                @Suppress("DEPRECATION")
                startActivityForResult(intent, CA_CERTIFICATE_REQUEST)
            }
            .show()
    }

    private fun saveAndValidateCustomCa(uri: Uri) {
        try {
            val bytes = contentResolver.openInputStream(uri)?.use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= 1_048_576) { "CA certificate exceeds 1 MiB" }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            } ?: throw IllegalArgumentException("Could not read selected certificate")
            try {
                val certificate = CertificateFactory.getInstance("X.509")
                    .generateCertificate(bytes.inputStream()) as X509Certificate
                require(certificate.basicConstraints >= 0) {
                    "Selected certificate is not a CA certificate (basicConstraints)"
                }
                val keyUsage = certificate.keyUsage
                require(keyUsage == null || (keyUsage.size > 5 && keyUsage[5])) {
                    "Selected CA certificate does not permit certificate signing"
                }
                val now = System.currentTimeMillis()
                require(certificate.notBefore.time <= now && certificate.notAfter.time > now) {
                    "Selected CA certificate is not currently valid"
                }
                val der = certificate.encoded
                require(der.isNotEmpty() && der.size <= 65_536) {
                    "Normalized DER CA certificate exceeds the native 64 KiB limit"
                }
                File(filesDir, OfficialSoftEtherTestVpnService.CUSTOM_CA_FILE).writeBytes(der)
                der.fill(0)
            } finally {
                bytes.fill(0)
            }
            status.text = "CA validated and saved. Choose Trust selected CA for the next session; TLS chain and hostname validation remain enabled."
            Log.i(TAG, "A user-selected CA certificate was validated and stored in app-private storage")
        } catch (failure: Throwable) {
            status.text = "CA certificate rejected: ${failure.message ?: failure.javaClass.simpleName}"
            Log.w(TAG, "Selected CA certificate was rejected", failure)
        }
    }

    @Deprecated("The isolated test harness uses the platform VPN consent activity.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == CA_CERTIFICATE_REQUEST) {
            if (resultCode == RESULT_OK && data?.data != null) saveAndValidateCustomCa(data.data!!)
            return
        }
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
     * Launch the HTTPS probe in a separate browser app. The VPN app's own UID
     * is excluded from its VpnService tunnel, so probing from this Activity
     * would produce a false positive; the browser has a separate UID.
     */
    private fun openTunnelTrafficProbe() {
        val endpoint = Uri.parse(trafficProbeUrlField.text.toString().trim())
        if (endpoint.scheme != "https" || endpoint.host.isNullOrBlank()) {
            status.text = "Enter a valid HTTPS endpoint reachable through the VPN."
            return
        }
        val connectivity = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = connectivity.activeNetwork
        val capabilities = active?.let(connectivity::getNetworkCapabilities)
        if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) {
            status.text = "The Android active default network is not a VPN. Start the test tunnel first."
            return
        }
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, endpoint)
        if (intent.resolveActivity(packageManager) == null) {
            status.text = "No browser is available to open the HTTPS traffic probe."
            return
        }
        startActivity(intent)
        status.text = "Opened the HTTPS probe in a separate browser app. Confirm that the page loads while the test VPN is active; the browser UID, unlike this VPN app's UID, is routed through the test tunnel."
        Log.i(TAG, "Launched separate-app HTTPS probe while Android reports VPN as active network")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val previousStage = runCatching {
            File(filesDir, STAGE_FILE).takeIf { it.isFile }?.readText(Charsets.UTF_8)
        }.getOrNull()

        status = TextView(this).apply {
            tag = STATUS_VIEW_TAG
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
        hostField = addField(form, "TLS hostname / SNI (must match certificate)", "vpn.example.net", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        destinationField = addField(form, "Destination IPv4 override (optional)", "Leave blank to resolve the TLS hostname", InputType.TYPE_CLASS_TEXT)
        form.addView(TextView(this).apply {
            text = "Leave the override blank to connect to the TLS hostname. Set it to a numeric IPv4 " +
                "to connect directly while SNI and certificate hostname verification still use the TLS hostname. " +
                "The separate tunnel DNS field below is not the destination."
            textSize = 12f
        })
        portField = addField(form, "Server port", "443", InputType.TYPE_CLASS_NUMBER, "443")
        hubField = addField(form, "Virtual Hub", "HUB")
        form.addView(TextView(this).apply {
            text = "Authentication"
            textSize = 14f
            setPadding(4, 12, 4, 2)
        })
        authModeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("Anonymous authentication (no password)", "Password authentication")
            )
        }
        form.addView(authModeSpinner)
        usernameField = addField(form, "Username", "vpn")
        passwordField = addField(form, "Password (only for Password authentication)", "Leave blank for Anonymous", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        dnsField = addField(form, "Optional tunnel DNS IPv4", "Leave blank to omit", InputType.TYPE_CLASS_TEXT)
        mtuField = addField(form, "TUN MTU", "1400", InputType.TYPE_CLASS_NUMBER, "1400")
        form.addView(TextView(this).apply {
            text = "TLS certificate policy"
            textSize = 14f
            setPadding(4, 12, 4, 2)
        })
        tlsModeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf(
                    "Standard validation (recommended)",
                    "Trust selected CA (validation stays enabled)",
                    "Disable validation (dangerous; explicit warning)"
                )
            )
        }
        form.addView(tlsModeSpinner)
        form.addView(Button(this).apply {
            text = "Select trusted CA certificate (DER or X.509)"
            setOnClickListener { importCustomCaCertificate() }
        })
        form.addView(TextView(this).apply {
            text = "Standard is the default. An added CA can authorize multiple certificates from that CA; it is not single-server pinning. Custom CA keeps chain and hostname checks enabled. Disabling validation permits server impersonation and MITM attacks."
            textSize = 12f
        })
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
            text = "Open HTTPS probe through VPN"
            setOnClickListener { openTunnelTrafficProbe() }
        }
        form.addView(trafficProbeButton)
        form.addView(Button(this).apply {
            text = "Stop test tunnel"
            setOnClickListener { requestVpnStop() }
        })
        // Assign the lateinit field before the button is attached: startSmokeTest()
        // reads runButton.isEnabled/text on the UI thread.
        runButton = Button(this).apply {
            text = "Run offline JNI smoke test"
            setOnClickListener { startSmokeTest() }
        }
        form.addView(runButton)
        form.addView(status, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        setContentView(ScrollView(this).apply {
            addView(form)
        })
        Log.i(TAG, "Isolated SoftEther test activity ready")
    }

    companion object {
        const val TAG = "VpnMSoftEtherPOC"
        const val VPN_LOG_TAG = "VpnMSoftEtherTestVpn"
        const val STAGE_FILE = "softether-probe-stage.txt"
        const val STATUS_VIEW_TAG = "vpnm_softether_status"
        const val VPN_PERMISSION_REQUEST = 2402
        const val CA_CERTIFICATE_REQUEST = 2403
    }
}
