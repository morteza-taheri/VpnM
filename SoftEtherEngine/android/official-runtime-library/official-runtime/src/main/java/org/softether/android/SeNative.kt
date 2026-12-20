package org.softether.android

import android.content.Context
import vn.unlimit.softether.engine.OfficialAccountAuthMethod
import vn.unlimit.softether.engine.OfficialAccountCfgInput
import vn.unlimit.softether.engine.OfficialSoftEtherAccountCfgFactory
import vn.unlimit.softether.engine.OfficialSoftEtherCfgNativeApi
import vn.unlimit.softether.engine.OfficialSoftEtherCfgSecretChecks
import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Narrow CFG-only facade for the isolated VpnM official SoftEther runtime.
 * Cedar is process-global; this probe initializes it for the offline test only.
 */
data class PlatformCaSeedResult(val total: Int, val accepted: Int)

object SeNative {
    @Volatile
    private var nativeLibraryLoaded = false

    /**
     * Explicit loading lets the consumer persist a diagnostic marker first.
     * Loading is idempotent and synchronized; a failure is reported as a
     * controlled IllegalStateException so the lifecycle owner can fail cleanly
     * instead of leaving an ambiguous half-initialized state.
     */
    @Synchronized
    fun loadNativeLibrary() {
        if (nativeLibraryLoaded) return
        try {
            System.loadLibrary("vpnm_softether_official")
            nativeLibraryLoaded = true
        } catch (error: UnsatisfiedLinkError) {
            throw IllegalStateException(
                "Official SoftEther JNI library libvpnm_softether_official.so could not be loaded",
                error
            )
        } catch (error: SecurityException) {
            throw IllegalStateException(
                "Official SoftEther JNI library loading was denied by the runtime",
                error
            )
        }
    }

    /** True only after System.loadLibrary succeeded in this process. */
    fun isNativeLibraryLoaded(): Boolean = nativeLibraryLoaded

    /**
     * Loads the JNI library, verifies the packaged hamcore asset is installed
     * and readable, and configures the native runtime paths. Every JNI entry
     * point (socket/DNS callback install, runtime initialization, CFG, connect)
     * must run after this preparation. Idempotent: repeated calls do not reload
     * the library or replace a valid hamcore file.
     */
    @Synchronized
    fun prepareNativeRuntime(context: Context): Boolean {
        loadNativeLibrary()
        val hamcore = ensureHamcoreInstalled(context)
        check(hamcore.isFile && hamcore.canRead() && hamcore.length() > 0L) {
            "Official hamcore.se2 asset is missing or not readable at ${hamcore.absolutePath}"
        }
        nativeSetPaths(hamcore.absolutePath, context.cacheDir.absolutePath)
        return true
    }

    external fun nativeSetPaths(hamcorePath: String?, tmpDir: String?)
    external fun nativeInitMayaqua()
    external fun nativeInitCedar()
    external fun nativeCreateCedar()
    external fun nativeRelease()
    external fun nativeCfgDefault(accountName: String): String
    external fun nativeCfgParse(cfg: String): Array<String>?
    external fun nativeCfgLoadAccount(cfg: String): Boolean
    external fun nativeCfgCompose(triples: Array<String>): String
    external fun nativeHashPassword(user: String, pass: String): String
    external fun nativeEncryptPassword(pass: String): String

    /** Opens a fresh lock-free native cancellation window before nativeConnect. */
    external fun nativeBeginConnectCancellationWindow()

    /** Lock-free signal observed by nativeConnect at safe ownership boundaries. */
    external fun nativeRequestConnectCancellation()

    /** Best-effort JNI forwarding; the managed cancellation flag remains authoritative. */
    fun requestConnectCancellationIfLoaded() {
        if (nativeLibraryLoaded) runCatching { nativeRequestConnectCancellation() }
    }

    /** Starts the pinned official Android VLAN/Session path; returns its native handle. */
    external fun nativeConnect(cfg: String, reuseIface: Boolean): Long

    /** Stops the native Session and synchronously tears down its Android VLAN workers. */
    external fun nativeDisconnect(handle: Long): Boolean

    /** 0=connecting, 1=fully configured, 2=configuration error, 3=disconnected. */
    external fun nativeGetStatus(handle: Long): Int

    /** Human-readable native Session / Android VLAN status for diagnostics. */
    external fun nativeGetStatusText(handle: Long): String

    /** Hub-assigned IPv4 address, mask, gateway, DNS servers and classless routes. */
    external fun nativeGetIPv4Info(handle: Long): Array<String>?

    /** Hub-assigned IPv6 address, prefix length, router, routed prefix and DNS. */
    external fun nativeGetIPv6Config(handle: Long): Array<String>?

    /** Connection/TLS/certificate diagnostics for the active native Session. */
    external fun nativeGetConnInfo(handle: Long): Array<String>?

    /**
     * Attaches the already-established VpnService TUN descriptor to VLanAndroid.
     * The VpnService remains the descriptor owner and must keep it open until
     * nativeDisconnect(handle) has stopped and joined the VLan packet-pump workers.
     */
    external fun nativeSetTunFd(handle: Long, fd: Int): Boolean

    /** Drops the native bridge's cached hub DHCP/IPv6 answers after a full stop. */
    external fun nativeResetAddressCache()

    /** Official SoftEther core version, available only while Cedar is initialized. */
    external fun nativeGetCoreVersion(): String

    /** Low-level JNI insertion is private; callers must use the validated CA facade. */
    private external fun nativeAddCaCert(der: ByteArray): Int

    /**
     * Validates and installs one explicitly selected DER CA trust anchor.
     * Rejects non-CA certificates, unusable key usage, non-canonical/trailing
     * DER, oversized input and (for user-selected anchors) certificates outside
     * their validity interval before passing any bytes to native Cedar.
     */
    fun addValidatedCaAnchor(der: ByteArray) {
        addCaAnchor(der, validateUserSelectedCa = true)
    }

    private fun addCaAnchor(der: ByteArray, validateUserSelectedCa: Boolean) {
        require(der.isNotEmpty() && der.size <= 65_536) {
            "CA certificate DER must be between 1 and 65536 bytes"
        }
        val input = ByteArrayInputStream(der)
        val certificate = try {
            CertificateFactory.getInstance("X.509")
                .generateCertificate(input) as? X509Certificate
        } catch (failure: Exception) {
            throw IllegalArgumentException("Selected trust anchor is not a valid DER X.509 certificate", failure)
        } ?: throw IllegalArgumentException("Selected trust anchor is not an X.509 certificate")
        require(input.available() == 0) {
            "CA certificate DER contains trailing data or more than one certificate"
        }
        val canonicalDer = certificate.encoded
        try {
            require(canonicalDer.contentEquals(der)) {
                "CA certificate input is not canonical DER"
            }
            if (validateUserSelectedCa) {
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
            }
            check(nativeAddCaCert(canonicalDer) == 1) {
                "Cedar rejected the validated CA trust anchor"
            }
        } finally {
            canonicalDer.fill(0)
        }
    }

    /**
     * Copies the Android platform's effective default trust anchors into Cedar.
     *
     * Must run after nativeCreateCedar() and before nativeConnect(). SoftEther
     * snapshots Cedar's CA list into each new Session, so later additions do not
     * retroactively update an already-created Session. This deliberately uses
     * TrustManagerFactory's effective app trust configuration; it does not
     * assume that user-installed CAs are included by the platform policy.
     */
    @Synchronized
    fun seedPlatformCaAnchors(): PlatformCaSeedResult {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        val trustManager = factory.trustManagers
            .filterIsInstance<X509TrustManager>()
            .firstOrNull()
            ?: error("Android did not provide a default X509TrustManager")
        val anchors = trustManager.acceptedIssuers
        check(anchors.isNotEmpty()) { "Android platform trust manager returned no accepted CA certificates" }

        var accepted = 0
        for ((index, certificate) in anchors.withIndex()) {
            val der = certificate.encoded
            check(der.isNotEmpty() && der.size <= 65_536) {
                "Android trust anchor " + (index + 1) + " has an invalid DER size"
            }
            try {
                // acceptedIssuers is already the effective platform trust set.
                // Do not filter platform anchors using the stricter user-import
                // CA policy; that could discard legacy platform trust anchors.
                addCaAnchor(der, validateUserSelectedCa = false)
            } catch (failure: Exception) {
                throw IllegalStateException(
                    "Cedar rejected Android platform trust anchor " + (index + 1) + " of " + anchors.size,
                    failure
                )
            } finally {
                der.fill(0)
            }
            accepted++
        }
        check(accepted == anchors.size) {
            "Only " + accepted + " of " + anchors.size + " Android platform trust anchors were accepted by Cedar"
        }
        return PlatformCaSeedResult(total = anchors.size, accepted = accepted)
    }

    /**
     * Builds a password-authenticated account with the official CFG parser,
     * serializer and Cedar password hash. Call only after native initialization.
     */
    fun buildPasswordAccountCfg(
        accountName: String,
        hostname: String,
        port: Int,
        hubName: String,
        username: String,
        password: String,
        checkServerCert: Boolean,
        useIpv4: Boolean = true,
        useIpv6: Boolean = false
    ): String {
        require(useIpv4 || useIpv6) { "At least one IP family must be enabled" }
        val nativeApi = object : OfficialSoftEtherCfgNativeApi {
            override fun nativeCfgDefault(accountName: String): String =
                this@SeNative.nativeCfgDefault(accountName)

            override fun nativeCfgParse(cfg: String): Array<String>? =
                this@SeNative.nativeCfgParse(cfg)

            override fun nativeCfgCompose(triples: Array<String>): String =
                this@SeNative.nativeCfgCompose(triples)

            override fun nativeHashPassword(username: String, password: String): String =
                this@SeNative.nativeHashPassword(username, password)

            override fun nativeEncryptPassword(password: String): String =
                this@SeNative.nativeEncryptPassword(password)
        }
        return OfficialSoftEtherAccountCfgFactory(nativeApi).create(
            accountName = accountName,
            input = OfficialAccountCfgInput(
                hostname = hostname,
                port = port,
                hubName = hubName,
                username = username,
                password = password,
                authMethod = OfficialAccountAuthMethod.PASSWORD,
                checkServerCert = checkServerCert,
                useEncrypt = true,
                useCompress = false,
                useIpv4 = useIpv4,
                useIpv6 = useIpv6
            )
        )
    }

    /**
     * Builds an anonymous-authenticated account with the official CFG parser
     * and serializer. No password hash or encryption is needed for AuthType 0.
     */
    fun buildAnonymousAccountCfg(
        accountName: String,
        hostname: String,
        port: Int,
        hubName: String,
        username: String,
        checkServerCert: Boolean,
        useIpv4: Boolean = true,
        useIpv6: Boolean = false
    ): String {
        require(useIpv4 || useIpv6) { "At least one IP family must be enabled" }
        val nativeApi = object : OfficialSoftEtherCfgNativeApi {
            override fun nativeCfgDefault(accountName: String): String =
                this@SeNative.nativeCfgDefault(accountName)

            override fun nativeCfgParse(cfg: String): Array<String>? =
                this@SeNative.nativeCfgParse(cfg)

            override fun nativeCfgCompose(triples: Array<String>): String =
                this@SeNative.nativeCfgCompose(triples)

            override fun nativeHashPassword(username: String, password: String): String =
                this@SeNative.nativeHashPassword(username, password)

            override fun nativeEncryptPassword(password: String): String =
                this@SeNative.nativeEncryptPassword(password)
        }
        return OfficialSoftEtherAccountCfgFactory(nativeApi).create(
            accountName = accountName,
            input = OfficialAccountCfgInput(
                hostname = hostname,
                port = port,
                hubName = hubName,
                username = username,
                password = "",
                authMethod = OfficialAccountAuthMethod.ANONYMOUS,
                checkServerCert = checkServerCert,
                useEncrypt = true,
                useCompress = false,
                useIpv4 = useIpv4,
                useIpv6 = useIpv6
            )
        )
    }

    /**
     * Installs the packaged official hamcore asset into app-private storage.
     * Safe to call repeatedly; incomplete files are replaced atomically.
     */
    fun ensureHamcoreInstalled(context: Context): File {
        val hamcore = File(context.filesDir, "hamcore.se2")
        if (!hamcore.isFile || hamcore.length() == 0L) {
            val temporary = File(context.filesDir, "hamcore.se2.tmp")
            try {
                context.assets.open("hamcore.se2").use { input ->
                    temporary.outputStream().use { output -> input.copyTo(output) }
                }
                check(temporary.isFile && temporary.length() > 0L) {
                    "Official hamcore.se2 asset is empty"
                }
                if (hamcore.exists() && !hamcore.delete()) {
                    error("Could not replace incomplete hamcore.se2")
                }
                check(temporary.renameTo(hamcore)) {
                    "Could not atomically install hamcore.se2"
                }
            } finally {
                if (temporary.exists()) temporary.delete()
            }
        }
        check(hamcore.isFile && hamcore.length() > 0L) {
            "Official hamcore.se2 asset was not installed"
        }
        return hamcore
    }

    private fun decodeCfgBase64(value: String): ByteArray? =
        runCatching { android.util.Base64.decode(value, android.util.Base64.DEFAULT) }.getOrNull()

    /**
     * Exercises official CFG JNI only after the same hamcore path setup and
     * Mayaqua/Cedar initialization sequence used by the upstream Android app.
     * No session, socket, VPN permission, or TUN descriptor is created.
     *
     * The whole operation is synchronized because Cedar/Mayaqua are process-global.
     * This serializes all calls made through this facade, including init/release.
     */
    @Synchronized
    fun runCfgSmokeTest(
        context: Context,
        onStage: (String) -> Unit = {},
        afterMayaquaInitialized: () -> Unit = {}
    ): String {
        var releaseRequired = false
        fun stage(message: String) {
            // UI/logging callbacks must never prevent native cleanup.
            runCatching { onStage(message) }
        }

        try {
            stage("Loading official JNI library…")
            loadNativeLibrary()

            stage("Preparing official hamcore data…")
            val hamcore = ensureHamcoreInstalled(context)

            stage("Setting native runtime paths…")
            nativeSetPaths(hamcore.absolutePath, context.cacheDir.absolutePath)

            // Arm cleanup before entering native init: a native init call may
            // fail after partially allocating process-global state.
            releaseRequired = true
            stage("Initializing Mayaqua native subsystem…")
            nativeInitMayaqua()
            // Instrumentation can inject a managed failure at this exact boundary.
            // The finally block must release Mayaqua even though Cedar was not started.
            afterMayaquaInitialized()

            stage("Initializing Cedar native subsystem…")
            nativeInitCedar()

            stage("Creating Cedar runtime instance…")
            nativeCreateCedar()

            stage("Generating default CFG…")
            val generated = nativeCfgDefault("VpnM JNI smoke test")
            check(generated.isNotBlank()) { "nativeCfgDefault returned an empty profile" }

            // Preserve the exact JNI-returned profile before Parse for post-mortem inspection.
            val cfgDump = File(context.filesDir, "softether-generated.cfg")
            cfgDump.writeText(generated, Charsets.UTF_8)
            val preview = generated.lineSequence().take(12)
                .mapIndexed { index, line -> "${index + 1}: [${line.take(180)}]" }
                .joinToString("\n")
            val firstLine = generated.lineSequence().firstOrNull().orEmpty()
            val firstLineHex = firstLine.toByteArray(Charsets.UTF_8)
                .take(48).joinToString(" ") { "%02X".format(it) }
            stage("CFG captured (${generated.toByteArray(Charsets.UTF_8).size} bytes); first line: [${firstLine.take(120)}]; parsing…")

            stage("Parsing CFG…")
            val parsed = nativeCfgParse(generated)
                ?: error(
                    "nativeCfgParse rejected the generated profile. " +
                    "Exact CFG saved at ${cfgDump.absolutePath}; " +
                    "first-line-bytes: ${firstLineHex}; lines:\n${preview}"
                )
            check(parsed.isNotEmpty() && parsed.size % 3 == 0) {
                "nativeCfgParse returned malformed path/type/value triples"
            }

            stage("Loading Account with official SeCfgLoadAccount…")
            check(nativeCfgLoadAccount(generated)) {
                "SeCfgLoadAccount rejected the generated AccountDatabase/Account0 profile"
            }

            stage("Composing CFG…")
            val composed = nativeCfgCompose(parsed)
            check(composed.isNotBlank()) { "nativeCfgCompose returned an empty profile" }

            stage("Checking CFG semantic round trip…")
            val reparsed = nativeCfgParse(composed)
                ?: error("nativeCfgParse rejected the composed profile")
            check(reparsed.isNotEmpty() && reparsed.size % 3 == 0) {
                "Round-trip CFG parse returned malformed triples"
            }
            fun canonicalTriples(values: Array<String>): List<String> =
                values.toList().chunked(3)
                    .map { triple -> triple.joinToString("\u0000") }
                    .sorted()
            check(canonicalTriples(parsed) == canonicalTriples(reparsed)) {
                "CFG round trip changed one or more path/type/value entries"
            }

            stage("Loading round-tripped Account…")
            check(nativeCfgLoadAccount(composed)) {
                "SeCfgLoadAccount rejected the round-tripped profile"
            }

            // Exercise the actual VpnM mapper/factory source used by the future
            // engine integration, not a duplicate implementation in this probe.
            // This remains offline: no session, socket, VPN permission or TUN.
            stage("Building mapped password-authentication Account CFG with VpnM factory…")
            val nativeApi = object : OfficialSoftEtherCfgNativeApi {
                override fun nativeCfgDefault(accountName: String): String =
                    this@SeNative.nativeCfgDefault(accountName)
                override fun nativeCfgParse(cfg: String): Array<String>? =
                    this@SeNative.nativeCfgParse(cfg)
                override fun nativeCfgCompose(triples: Array<String>): String =
                    this@SeNative.nativeCfgCompose(triples)
                override fun nativeHashPassword(username: String, password: String): String =
                    this@SeNative.nativeHashPassword(username, password)
                override fun nativeEncryptPassword(password: String): String =
                    this@SeNative.nativeEncryptPassword(password)
            }
            val accountFactory = OfficialSoftEtherAccountCfgFactory(nativeApi)
            val smokeUsername = "vpnm-offline-smoke"
            val smokePassword = "offline-only-test-secret"
            val mappedCfg = accountFactory.create(
                accountName = "VpnM offline mapped account",
                input = OfficialAccountCfgInput(
                    hostname = "vpnm-smoke.invalid",
                    port = 5555,
                    hubName = "VPNM-OFFLINE",
                    username = smokeUsername,
                    password = smokePassword,
                    authMethod = OfficialAccountAuthMethod.PASSWORD,
                    checkServerCert = true
                )
            )
            check(mappedCfg.isNotBlank()) { "VpnM account factory returned an empty CFG" }
            val mappedReparsed = nativeCfgParse(mappedCfg)
                ?: error("Official parser rejected VpnM-mapped Account CFG")
            check(mappedReparsed.isNotEmpty() && mappedReparsed.size % 3 == 0) {
                "Mapped Account CFG parser returned malformed triples"
            }
            val mappedValues = mappedReparsed.toList().chunked(3)
                .associate { triple -> triple[0] to triple[2] }
            // Sensitive fields are validated individually: a whole-CFG substring
            // check false-positives when the password shares characters with the
            // username, hostname or account name.
            val secretViolations = OfficialSoftEtherCfgSecretChecks.passwordLeakViolations(
                mappedValues,
                smokePassword,
                ::decodeCfgBase64
            )
            check(secretViolations.isEmpty()) {
                "Mapped CFG sensitive-field validation failed: ${secretViolations.joinToString("; ")}"
            }
            val accountRoot = "AccountDatabase/Account0/"
            val clientOption = accountRoot + "ClientOption/"
            val clientAuth = accountRoot + "ClientAuth/"
            check(mappedValues[clientOption + "Hostname"] == "vpnm-smoke.invalid")
            check(mappedValues[clientOption + "Port"] == "5555")
            check(mappedValues[clientOption + "HubName"] == "VPNM-OFFLINE")
            check(mappedValues[clientAuth + "Username"] == smokeUsername)
            check(mappedValues[clientAuth + "AuthType"] == "1")
            check(mappedValues[clientAuth + "HashedPassword"].orEmpty().let {
                it.isNotBlank() && it != "0"
            }) { "Mapped Account does not contain an official password hash" }
            check(mappedValues[accountRoot + "CheckServerCert"] == "true")

            stage("Loading mapped Account with official SeCfgLoadAccount…")
            check(nativeCfgLoadAccount(mappedCfg)) {
                "SeCfgLoadAccount rejected the VpnM-factory-mapped password Account"
            }

            val mappedDump = File(context.filesDir, "softether-mapped-account.cfg")
            mappedDump.writeText(mappedCfg, Charsets.UTF_8)

            val composedDump = File(context.filesDir, "softether-roundtrip.cfg")
            composedDump.writeText(composed, Charsets.UTF_8)
            return "PASS: CFG parse/round trip, VpnM account factory, official password hashing and mapped Account load succeeded " +
                "(${parsed.size / 3} base triples). Dumps: ${cfgDump.name}, ${composedDump.name}, ${mappedDump.name}."
        } finally {
            if (releaseRequired) {
                stage("Releasing official Cedar/Mayaqua runtime…")
                nativeRelease()
                stage("Native runtime release completed.")
            }
        }
    }
}
