package kittoku.osc.terminal

import android.os.Build
import android.util.Base64
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import kittoku.osc.ControlMessage
import kittoku.osc.Result
import kittoku.osc.SharedBridge
import kittoku.osc.Where
import kittoku.osc.extension.capacityAfterLimit
import kittoku.osc.extension.slide
import kittoku.osc.extension.toIntAsUByte
import kittoku.osc.preference.OscPrefKey
import kittoku.osc.preference.accessor.getBooleanPrefValue
import kittoku.osc.preference.accessor.getIntPrefValue
import kittoku.osc.preference.accessor.getSetPrefValue
import kittoku.osc.preference.accessor.getStringPrefValue
import kittoku.osc.preference.accessor.getURIPrefValue
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLSession
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory


private const val HTTP_DELIMITER = "\r\n"
private const val HTTP_SUFFIX = "\r\n\r\n"

/**
 * BLOCK v1.0.78 (deep-review fix) — the three bounds this handshake lacked.
 *
 * The socket used to be created with `Socket(host, port)`, i.e. the OS default
 * connect timeout (minutes), and with NO read timeout until after the SSTP HTTP
 * setup. An unresponsive or malicious proxy/server could therefore block the
 * connecting thread for minutes, and the header loops below appended one byte at
 * a time with no ceiling and no EOF check — `read()` returning -1 became the
 * character U+FFFF and the loop never ended.
 */
private const val CONNECT_TIMEOUT_MS = 10_000
private const val HANDSHAKE_TIMEOUT_MS = 10_000
private const val MAX_HTTP_HEADER_BYTES = 16 * 1024

/**
 * SEC-F12: one absolute monotonic deadline for the *entire* TLS handshake +
 * proxy CONNECT + SSTP HTTP setup. The individual connect/read/header limits
 * above are per-operation; a slow-drip peer can keep each one satisfied while
 * stretching setup forever. 45s leaves room for the 10s connect, the 10s
 * handshake and a few HTTP round-trips on a slow mobile link.
 */
internal const val SETUP_DEADLINE_MS = 45_000L

/** Fail closed instead of issuing a zero-length socket read or retrying an
 * unwrap forever when a TLS record cannot fit in the provider-sized buffer. */
internal fun clearByteBufferContents(buffer: ByteBuffer) {
    if (buffer.hasArray() && !buffer.isReadOnly) {
        buffer.array().fill(0)
    }
    buffer.position(0)
    buffer.limit(0)
}

internal fun requireTlsReadCapacity(buffer: ByteBuffer): Int {
    val available = buffer.capacityAfterLimit
    if (available <= 0) {
        throw javax.net.ssl.SSLException(
            "TLS buffer is full and cannot accept more bytes"
        )
    }
    return available
}

internal fun isSetupDeadlineExceeded(deadlineNanos: Long, nowNanos: Long): Boolean =
    deadlineNanos > 0L && nowNanos >= deadlineNanos

internal fun isEstablishedTlsSession(protocol: String, cipherSuite: String): Boolean =
    protocol != "NONE" && cipherSuite != "SSL_NULL_WITH_NULL_NULL"

/** Build a proxy CONNECT header without converting Basic credentials to an immutable String. */
internal fun buildProxyConnectRequest(
    hostname: String,
    port: Int,
    encodedCredentials: ByteArray?
): ByteArray {
    val baseHeaders = (
        "CONNECT $hostname:$port HTTP/1.1" + HTTP_DELIMITER +
            "Host: $hostname:$port" + HTTP_DELIMITER +
            "SSTPVERSION: 1.0"
        ).toByteArray(Charsets.US_ASCII)
    val authPrefix = if (encodedCredentials == null || encodedCredentials.isEmpty()) {
        ByteArray(0)
    } else {
        (HTTP_DELIMITER + "Proxy-Authorization: Basic ").toByteArray(Charsets.US_ASCII)
    }
    val suffix = HTTP_SUFFIX.toByteArray(Charsets.US_ASCII)
    return ByteArray(baseHeaders.size + authPrefix.size + (encodedCredentials?.size ?: 0) + suffix.size).also { request ->
        var offset = 0
        baseHeaders.copyInto(request, offset)
        offset += baseHeaders.size
        authPrefix.copyInto(request, offset)
        offset += authPrefix.size
        if (encodedCredentials != null && encodedCredentials.isNotEmpty()) {
            encodedCredentials.copyInto(request, offset)
            offset += encodedCredentials.size
        }
        suffix.copyInto(request, offset)
    }
}

internal fun setupReadTimeoutMillis(deadlineNanos: Long, nowNanos: Long): Int? {
    if (deadlineNanos <= 0L) return null
    val remainingNanos = deadlineNanos - nowNanos
    if (remainingNanos <= 0L) {
        throw SocketTimeoutException("SSTP setup exceeded its absolute deadline")
    }
    val remainingMillis = (remainingNanos - 1L) / 1_000_000L + 1L
    return remainingMillis.coerceAtMost(HANDSHAKE_TIMEOUT_MS.toLong()).toInt()
}


/**
 * Holds TLS application bytes received after the SSTP HTTP response header.
 * The HTTP parser and the SSTP frame parser share one ordered TLS stream; bytes
 * beyond the header must be replayed before the next SSLEngine.unwrap().
 */
internal class PendingApplicationData {
    private var pending: ByteBuffer? = null

    fun store(source: ByteBuffer) {
        if (!source.hasRemaining()) return
        check(pending == null || pending?.hasRemaining() == false) {
            "Unconsumed TLS application data would be overwritten"
        }
        pending = ByteBuffer.allocate(source.remaining()).also {
            it.put(source)
            it.flip()
        }
    }

    /** Wipes any application bytes that were not consumed before teardown. */
    fun clear() {
        pending?.let(::clearByteBufferContents)
        pending = null
    }

    /** Appends pending bytes to [destination] using receive()'s output contract. */
    fun drainTo(destination: ByteBuffer): Int {
        val source = pending ?: return 0
        if (!source.hasRemaining()) {
            clearByteBufferContents(source)
            pending = null
            return 0
        }

        val start = destination.position()
        destination.position(destination.limit())
        destination.limit(destination.capacity())
        val count = minOf(source.remaining(), destination.remaining())
        val sourceLimit = source.limit()
        source.limit(source.position() + count)
        destination.put(source)
        source.limit(sourceLimit)
        destination.limit(destination.position())
        destination.position(start)

        if (!source.hasRemaining()) {
            clearByteBufferContents(source)
            pending = null
        }
        return count
    }
}

internal const val SSL_REQUEST_INTERVAL = SETUP_DEADLINE_MS + 5_000L

internal class SSLTerminal(private val bridge: SharedBridge) {
    private val mutex = Mutex()
    // SSLEngine is not thread-safe: serialize wrap/unwrap, but never hold this
    // monitor while waiting for socket input.
    private val engineLock = Any()

    private var socket: Socket? = null
    // close() can race setup before the TCP socket is assigned. Once closed,
    // setup must never publish a newly-created socket that teardown cannot see.
    @Volatile
    private var closed = false
    private lateinit var socketInputStream: InputStream
    private lateinit var socketOutputStream: OutputStream
    private lateinit var inboundBuffer: ByteBuffer
    private lateinit var outboundBuffer: ByteBuffer
    private val pendingApplicationData = PendingApplicationData()

    private lateinit var engine: SSLEngine

    private var jobInitialize: Job? = null
    @Volatile
    private var setupDeadlineNanos: Long = 0L
    // Safe, credential-free phase marker for diagnosing setup failures from logcat.
    @Volatile
    private var setupPhase: String = "NOT_STARTED"

    private fun checkSetupDeadline() {
        val timeout = setupReadTimeoutMillis(setupDeadlineNanos, System.nanoTime()) ?: return
        socket?.soTimeout = timeout
    }

    private val doUseProxy = getBooleanPrefValue(OscPrefKey.PROXY_DO_USE_PROXY, bridge.prefs)
    private val sslHostname = getStringPrefValue(OscPrefKey.HOME_HOSTNAME, bridge.prefs)
    private val sslPort = getIntPrefValue(OscPrefKey.SSL_PORT, bridge.prefs)
    private val selectedVersion = getStringPrefValue(OscPrefKey.SSL_VERSION, bridge.prefs)
    private val enabledSuites = getSetPrefValue(OscPrefKey.SSL_SUITES, bridge.prefs)

    internal fun initialize() {
        jobInitialize = bridge.service.scope.launch(bridge.handler) {
            // SEC-F12: bound the whole setup, not each read. On expiry close
            // the socket so a blocked read cannot keep the coroutine alive;
            // the normal 1s data-plane timeout is applied only after success.
            try {
                withTimeout(SETUP_DEADLINE_MS) {
                    setupDeadlineNanos = System.nanoTime() + SETUP_DEADLINE_MS * 1_000_000L
                    try {
                        setupPhase = "TLS_CONTEXT_AND_SOCKET_SETUP"
                        if (!establishSSL()) return@withTimeout
                        setupPhase = "SSTP_HTTP_NEGOTIATION"
                        if (!establishHttp()) return@withTimeout
                        setupPhase = "COMPLETE"
                        bridge.controlMailbox.send(ControlMessage(Where.SSL, Result.PROCEEDED))
                    } finally {
                        setupDeadlineNanos = 0L
                    }
                }
            } catch (_: TimeoutCancellationException) {
                Log.w("SSLTerminal", "SSTP setup timed out; phase=$setupPhase")
                closeSocketOnFailure()
                bridge.controlMailbox.send(ControlMessage(Where.SSL, Result.ERR_TIMEOUT))
            } catch (_: SocketTimeoutException) {
                Log.w("SSLTerminal", "SSTP socket timed out; phase=$setupPhase")
                closeSocketOnFailure()
                bridge.controlMailbox.send(ControlMessage(Where.SSL, Result.ERR_TIMEOUT))
            } catch (exception: Exception) {
                // close() deliberately interrupts blocking socket I/O. Do not
                // report that expected shutdown as a second connection failure.
                if (currentCoroutineContext().isActive) {
                    Log.e("SSLTerminal", "SSTP setup failed; phase=$setupPhase, exception=${exception.javaClass.name}")
                    throw exception
                }
            }
        }
    }

    private fun closeSocketOnFailure() {
        val transportSocket = synchronized(this) {
            socket.also { socket = null }
        }
        try {
            transportSocket?.close()
        } catch (_: Exception) {
            // best-effort: the deadline has already expired
        }
    }

    /**
     * Publish a socket only while this terminal is live. If teardown won the
     * race before socket creation completed, close the candidate immediately
     * instead of leaving an untracked transport behind.
     */
    @Synchronized
    private fun registerSocket(candidate: Socket): Boolean {
        if (closed) return false
        socket = candidate
        return true
    }

    private suspend fun createTrustManagers(): Array<TrustManager>? {
        val certUri = getURIPrefValue(OscPrefKey.SSL_CERT_DIR, bridge.prefs)
        val document = certUri?.let { DocumentFile.fromTreeUri(bridge.service, it) }
        if (document == null) {
            bridge.controlMailbox.send(
                ControlMessage(Where.CERT, Result.ERR_PARSING_FAILED, "The selected certificate directory is unavailable")
            )
            return null
        }

        val certFactory = CertificateFactory.getInstance("X.509")
        val keyStore = KeyStore.getDefaultType().let {
            KeyStore.getInstance(it)
        }
        keyStore.load(null, null)

        val files = try {
            document.listFiles()
        } catch (e: Exception) {
            bridge.controlMailbox.send(
                ControlMessage(Where.CERT, Result.ERR_PARSING_FAILED, "Unable to list the selected certificate directory: ${e.javaClass.simpleName}")
            )
            return null
        }

        var certificateCount = 0
        for (file in files) {
            if (!file.isFile) continue

            val input = try {
                bridge.service.contentResolver.openInputStream(file.uri)
            } catch (e: Exception) {
                null
            }
            if (input == null) {
                bridge.controlMailbox.send(
                    ControlMessage(Where.CERT, Result.ERR_PARSING_FAILED, "Unable to open certificate file: ${file.name ?: "unnamed"}")
                )
                return null
            }

            val ca = try {
                BufferedInputStream(input).use {
                    certFactory.generateCertificate(it) as X509Certificate
                }
            } catch (e: Exception) {
                val certificateError = if (e is CertificateException) e else CertificateException(e)
                bridge.controlMailbox.send(
                    ControlMessage(
                        Where.CERT,
                        Result.ERR_PARSING_FAILED,
                        generateParsingCertLog(file.name, certificateError)
                    )
                )
                return null
            }

            val alias = file.name?.takeIf { it.isNotBlank() } ?: "custom-ca-$certificateCount"
            keyStore.setCertificateEntry(alias, ca)
            certificateCount++
        }

        if (certificateCount == 0) {
            bridge.controlMailbox.send(
                ControlMessage(Where.CERT, Result.ERR_PARSING_FAILED, "The selected certificate directory contains no readable X.509 certificates")
            )
            return null
        }

        val tmFactory = TrustManagerFactory.getDefaultAlgorithm().let {
            TrustManagerFactory.getInstance(it)
        }
        tmFactory.init(keyStore)

        return tmFactory.trustManagers
    }

    private suspend fun establishSSL(): Boolean {
        setupPhase = "TLS_CONTEXT_INIT"
        val sslContext = if (getBooleanPrefValue(OscPrefKey.SSL_DO_SPECIFY_CERT, bridge.prefs)) {
            setupPhase = "CUSTOM_CERTIFICATE_LOADING"
            val managers = createTrustManagers() ?: return false

            setupPhase = "TLS_CONTEXT_INIT"
            SSLContext.getInstance(selectedVersion).also {
                it.init(null, managers, null)
            }
        } else {
            SSLContext.getDefault()
        }

        setupPhase = "TLS_ENGINE_CREATE"
        engine = sslContext.createSSLEngine(sslHostname, sslPort)
        engine.useClientMode = true

        if (selectedVersion != "DEFAULT") {
            setupPhase = "TLS_PROTOCOL_CONFIG"
            engine.enabledProtocols = arrayOf(selectedVersion)
        }

        if (getBooleanPrefValue(OscPrefKey.SSL_DO_SELECT_SUITES, bridge.prefs)) {
            setupPhase = "TLS_CIPHER_SUITE_CONFIG"
            val sortedSuites = engine.supportedCipherSuites.filter {
                enabledSuites.contains(it)
            }

            engine.enabledCipherSuites = sortedSuites.toTypedArray()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && getBooleanPrefValue(OscPrefKey.SSL_DO_USE_CUSTOM_SNI, bridge.prefs)) {
            setupPhase = "TLS_SNI_CONFIG"
            engine.sslParameters = engine.sslParameters.also {
                it.serverNames = listOf(SNIHostName(getStringPrefValue(OscPrefKey.SSL_CUSTOM_SNI, bridge.prefs)))
            }
        }

        // Service-owned, per-session bootstrap result. Never read a durable
        // hostname/IP preference: it can outlive the physical network that
        // produced it. TLS identity remains sslHostname below.
        val resolvedIp = if (doUseProxy) {
            bridge.service.bootstrapProxyResolvedIp
        } else {
            bridge.service.bootstrapResolvedIp
        }
        val configuredSocketHost = if (doUseProxy) {
            getStringPrefValue(OscPrefKey.PROXY_HOSTNAME, bridge.prefs)
        } else {
            sslHostname
        }
        val socketHostname = resolvedIp.ifBlank { configuredSocketHost }
        val isLiteralHost = kittoku.osc.service.isSstpIpLiteral(configuredSocketHost)
        if (bridge.service.bootstrapNetwork == null) {
            throw java.io.IOException("No eligible physical network is available for SSTP")
        }
        if (resolvedIp.isBlank() && !isLiteralHost) {
            throw java.io.IOException("Could not resolve SSTP transport host on the selected physical network")
        }
        val socketPort = if (doUseProxy) getIntPrefValue(OscPrefKey.PROXY_PORT, bridge.prefs) else sslPort
        // Protect the transport socket BEFORE connect(). If another VPN is
        // already routing traffic, protecting it after the TCP handshake is too
        // late: the SSTP control connection itself may enter that tunnel.
        setupPhase = "SOCKET_CREATE"
        val transportSocket = Socket()
        setupPhase = "SOCKET_REGISTER"
        if (!registerSocket(transportSocket)) {
            runCatching { transportSocket.close() }
            throw kotlinx.coroutines.CancellationException("TLS terminal was closed before socket setup")
        }
        // Bind the transport to the exact physical Network that performed
        // bootstrap DNS/DoH. If that network disappeared, fail this attempt
        // rather than silently dialing the resolved IP over another interface.
        bridge.service.bootstrapNetwork?.let { network ->
            try {
                network.bindSocket(transportSocket)
            } catch (error: java.io.IOException) {
                runCatching { transportSocket.close() }
                throw java.io.IOException("Selected underlying network is no longer available", error)
            }
        }
        setupPhase = "VPN_SOCKET_PROTECT"
        if (!bridge.service.protect(transportSocket)) {
            synchronized(this) {
                if (socket === transportSocket) socket = null
            }
            transportSocket.close()
            throw java.io.IOException("VpnService.protect() rejected the SSTP transport socket")
        }
        // BLOCK v1.0.78: bounded connect, and a read timeout BEFORE the
        // handshake (the old code only set soTimeout after the SSTP HTTP
        // setup, so a peer that accepted the TCP connection and then went
        // silent blocked this thread indefinitely).
        setupPhase = "TCP_CONNECT"
        transportSocket.connect(java.net.InetSocketAddress(socketHostname, socketPort), CONNECT_TIMEOUT_MS)
        setupPhase = "TCP_STREAM_SETUP"
        transportSocket.soTimeout = HANDSHAKE_TIMEOUT_MS
        socketInputStream = transportSocket.getInputStream()
        socketOutputStream = transportSocket.getOutputStream()

        if (doUseProxy) {
            setupPhase = "PROXY_CONNECT"
            if (!establishProxy()) {
                return false
            }
        }

        inboundBuffer = ByteBuffer.allocate(engine.session.packetBufferSize).also { it.limit(0) }
        outboundBuffer = ByteBuffer.allocate(engine.session.packetBufferSize)

        setupPhase = "TLS_HANDSHAKE"
        try {
            startSSLHandshake()
        } catch (e: CertificateException) {
            val cause = e.cause
            if (cause is CertPathValidatorException) {
                bridge.controlMailbox.send(ControlMessage(Where.CERT_PATH, Result.ERR_VERIFICATION_FAILED, generateCertPathLog(cause)))
                return false
            } else {
                throw e
            }
        }

        if (getBooleanPrefValue(OscPrefKey.SSL_DO_VERIFY, bridge.prefs)) {
            HttpsURLConnection.getDefaultHostnameVerifier().also {
                if (!it.verify(sslHostname, engine.session)) {
                    bridge.controlMailbox.send(ControlMessage(Where.SSL, Result.ERR_VERIFICATION_FAILED))
                    return false
                }
            }
        }

        return true
    }

    private suspend fun startSSLHandshake() {
        // Keep application data produced by the final handshake unwrap. A
        // zero-capacity destination can turn a coalesced Finished + app-data
        // record into BUFFER_OVERFLOW on some SSLEngine providers.
        val tempBuffer = ByteBuffer.allocate(engine.session.applicationBufferSize).also {
            it.limit(0)
        }
        val emptyBuffer = ByteBuffer.allocate(0)

        try {
            engine.beginHandshake()

            while (true) {
                yield()

                // Compare enum names rather than referencing NEED_UNWRAP_AGAIN
                // directly: that status was added after older Android releases,
                // while this library still supports API 24.
                when (engine.handshakeStatus.name) {
                    "NEED_WRAP" -> {
                        val result = send(emptyBuffer)
                        if (result.handshakeStatus == SSLEngineResult.HandshakeStatus.FINISHED) {
                            break
                        }
                    }

                    "NEED_UNWRAP", "NEED_UNWRAP_AGAIN" -> {
                        // NEED_UNWRAP_AGAIN asks the engine to consume already
                        // buffered TLS bytes before another network read. receive()
                        // first attempts unwrap and reads only on BUFFER_UNDERFLOW.
                        val result = receive(tempBuffer) ?: continue
                        if (result.handshakeStatus == SSLEngineResult.HandshakeStatus.FINISHED) {
                            break
                        }
                    }

                    // SSLEngine delegates certificate-path validation and other
                    // provider work through NEED_TASK. Ignoring this state makes
                    // otherwise valid TLS handshakes fail on providers/API levels
                    // that require delegated work (notably Android Conscrypt).
                    "NEED_TASK" -> {
                        var task = engine.delegatedTask
                        if (task == null) {
                            throw javax.net.ssl.SSLException("TLS engine requested a delegated task but supplied none")
                        }
                        while (task != null) {
                            task.run()
                            task = engine.delegatedTask
                        }
                    }

                    else -> {
                        throw javax.net.ssl.SSLException(
                            "Unsupported TLS handshake state: " + engine.handshakeStatus.name
                        )
                    }
                }
            }

            // The HTTP/SSTP layer must see any application bytes that arrived in
            // the same TLS record as the handshake completion, before another
            // network unwrap is attempted. store() takes its own copy.
            pendingApplicationData.store(tempBuffer)
        } finally {
            // The pending queue owns an independent copy; erase this temporary
            // plaintext buffer on both success and every exceptional exit.
            clearByteBufferContents(tempBuffer)
        }
    }

    private suspend fun establishProxy(): Boolean {
        val username = getStringPrefValue(OscPrefKey.PROXY_USERNAME, bridge.prefs)
        val password = getStringPrefValue(OscPrefKey.PROXY_PASSWORD, bridge.prefs)

        val usernameBytes = username.toByteArray(Charsets.US_ASCII)
        val passwordBytes = password.toByteArray(Charsets.US_ASCII)
        val credentials = ByteArray(usernameBytes.size + 1 + passwordBytes.size).also {
            usernameBytes.copyInto(it)
            it[usernameBytes.size] = ':'.code.toByte()
            passwordBytes.copyInto(it, usernameBytes.size + 1)
        }
        var encodedCredentials: ByteArray? = null
        var request: ByteArray? = null
        try {
            if (usernameBytes.isNotEmpty() || passwordBytes.isNotEmpty()) {
                encodedCredentials = Base64.encode(credentials, Base64.NO_WRAP)
            }
            request = buildProxyConnectRequest(sslHostname, sslPort, encodedCredentials)
            socketOutputStream.write(request)
            socketOutputStream.flush()
        } finally {
            // Erase every mutable application-owned representation after the
            // synchronous write, including the Basic header and its source bytes.
            request?.fill(0)
            encodedCredentials?.fill(0)
            credentials.fill(0)
            usernameBytes.fill(0)
            passwordBytes.fill(0)
        }

        var response = ""
        while (true) {
            checkSetupDeadline()
            val byte = socketInputStream.read()
            checkSetupDeadline()
            // BLOCK v1.0.78: -1 is EOF, not a character. The old line turned it
            // into U+FFFF and looped forever, growing `response` until the
            // process ran out of memory.
            if (byte < 0) {
                bridge.controlMailbox.send(ControlMessage(Where.PROXY, Result.ERR_UNEXPECTED_MESSAGE))
                return false
            }
            response += byte.toChar()
            if (response.length > MAX_HTTP_HEADER_BYTES) {
                // A header that never terminates is a hostile peer, not a slow one.
                bridge.controlMailbox.send(ControlMessage(Where.PROXY, Result.ERR_UNEXPECTED_MESSAGE))
                return false
            }

            if (response.endsWith(HTTP_SUFFIX)) {
                break
            }
        }

        val statusCode = parseHttpStatusCode(response.substringBefore(HTTP_DELIMITER))

        if (statusCode == 401 || statusCode == 403 || statusCode == 407) {
            bridge.controlMailbox.send(ControlMessage(Where.PROXY, Result.ERR_AUTHENTICATION_FAILED))
            return false
        }

        if (statusCode != 200) {
            bridge.controlMailbox.send(ControlMessage(Where.PROXY, Result.ERR_UNEXPECTED_MESSAGE))
            return false
        }

        return true
    }

    private suspend fun establishHttp(): Boolean {
        setupPhase = "SSTP_HTTP_REQUEST"
        val buffer = ByteBuffer.allocate(getApplicationBufferSize())
        try {

        val request = arrayOf(
            "SSTP_DUPLEX_POST /sra_{BA195980-CD49-458b-9E23-C84EE0ADCD75}/ HTTP/1.1",
            "Content-Length: 18446744073709551615",
            "Host: $sslHostname",
            "SSTPCORRELATIONID: {${bridge.guid}}"
        ).joinToString(separator = HTTP_DELIMITER, postfix = HTTP_SUFFIX).toByteArray(Charsets.US_ASCII)

        buffer.put(request)
        buffer.flip()

        send(buffer)

        buffer.position(0)
        buffer.limit(0)

        var response = ""
        outer@ while (true) {
            checkSetupDeadline()
            // A socket read timeout is a poll boundary, not a TLS failure.
            // Keep the partial TLS record in inboundBuffer and retry until the
            // enclosing setup deadline expires.
            if (receive(buffer) == null) {
                checkSetupDeadline()
                continue
            }
            checkSetupDeadline()

            for (i in 0 until buffer.remaining()) {
                response += buffer.get().toIntAsUByte().toChar()

                if (response.length > MAX_HTTP_HEADER_BYTES) {
                    // BLOCK v1.0.78: same ceiling as the proxy path.
                    bridge.controlMailbox.send(ControlMessage(Where.SSL, Result.ERR_UNEXPECTED_MESSAGE))
                    return false
                }

                if (response.endsWith(HTTP_SUFFIX)) {
                    break@outer
                }
            }
        }

        if (parseHttpStatusCode(response.substringBefore(HTTP_DELIMITER)) != 200) {
            bridge.controlMailbox.send(ControlMessage(Where.SSL, Result.ERR_UNEXPECTED_MESSAGE))
            return false
        }


        // Preserve any SSTP frame bytes coalesced with the HTTP response.
        pendingApplicationData.store(buffer)

        socket!!.soTimeout = 1_000
        return true
        } finally {
            // HTTP parsing may leave decrypted SSTP payload bytes in this
            // local buffer. pendingApplicationData owns a copy after store().
            clearByteBufferContents(buffer)
        }
    }

    private fun generateParsingCertLog(filename: String?, exception: CertificateException): String {
        var log = "[FAILED FILE]\n$filename\n\n"

        log += "[STACK TRACE]\n${exception.stackTraceToString()}"

        return log
    }

    private fun generateCertPathLog(exception: CertPathValidatorException): String {
        var log = "[MESSAGE]\n${exception.message}\n\n"

        if (Build.VERSION.SDK_INT >= 24) {
            log += "[REASON]\n${exception.reason}\n\n"
        }

        log += "[CERT PATH]\n"
        exception.certPath.certificates.forEachIndexed { i, cert ->
            log += "-----CERT at $i-----\n"
            log += "$cert\n"
            log += "-----END CERT-----\n\n"
        }

        log += "[FAILED CERT INDEX]\n"
        log += if (exception.index == -1) "NOT DEFINED" else exception.index.toString()
        log += "\n\n"

        log += "[STACK TRACE]\n${exception.stackTraceToString()}"

        return log
    }

    internal fun getSession(): SSLSession {
        return engine.session
    }

    /** Returns null until the SSLEngine has completed its TLS handshake. */
    internal fun getSessionOrNull(): SSLSession? {
        if (!this::engine.isInitialized) return null
        return synchronized(engineLock) {
            engine.session.takeIf {
                isEstablishedTlsSession(it.protocol, it.cipherSuite)
            }
        }
    }

    internal fun getServerCertificate(): ByteArray {
        return engine.session.peerCertificates[0].encoded
    }

    internal fun getApplicationBufferSize(): Int {
        return engine.session.applicationBufferSize
    }

    internal fun receive(buffer: ByteBuffer): SSLEngineResult? {
        // HTTP setup may already have decrypted the first SSTP frame(s).
        // Replay those bytes before asking SSLEngine for more network data.
        val pendingCount = pendingApplicationData.drainTo(buffer)
        if (pendingCount > 0) {
            return SSLEngineResult(
                SSLEngineResult.Status.OK,
                engine.handshakeStatus,
                0,
                pendingCount
            )
        }

        var startPayload: Int
        var result: SSLEngineResult

        while (true) {
            startPayload = buffer.position()
            buffer.position(buffer.limit())
            buffer.limit(buffer.capacity())

            result = synchronized(engineLock) { engine.unwrap(inboundBuffer, buffer) }

            when (result.status) {
                SSLEngineResult.Status.OK -> {
                    break
                }

                SSLEngineResult.Status.CLOSED -> {
                    // Conscrypt may return the final application bytes together
                    // with close_notify. Deliver those bytes first; the next
                    // receive() observes CLOSED with no payload and ends cleanly.
                    if (result.bytesProduced() > 0) {
                        break
                    }
                    throw java.io.EOFException("peer closed the TLS session")
                }

                SSLEngineResult.Status.BUFFER_OVERFLOW -> {
                    buffer.limit(buffer.position())
                    buffer.position(startPayload)

                    buffer.slide()
                    requireTlsReadCapacity(buffer)
                }

                SSLEngineResult.Status.BUFFER_UNDERFLOW -> {
                    buffer.limit(buffer.position())
                    buffer.position(startPayload)

                    inboundBuffer.slide()
                    val readCapacity = requireTlsReadCapacity(inboundBuffer)
                    checkSetupDeadline()

                    try {
                        val readSize = socketInputStream.read(
                            inboundBuffer.array(),
                            inboundBuffer.limit(),
                            readCapacity
                        )

                        // BLOCK v1.0.78: read() == -1 is EOF. The old line did
                        // `limit(limit + (-1))`, which throws
                        // IllegalArgumentException from a data-plane coroutine
                        // instead of a controlled shutdown.
                        if (readSize < 0) {
                            throw java.io.EOFException(
                                "peer closed the connection during the TLS read",
                            )
                        }
                        checkSetupDeadline()
                        inboundBuffer.limit(inboundBuffer.limit() + readSize)
                    } catch (_: SocketTimeoutException) {
                        // Preserve the partial encrypted record and return
                        // control to the caller so PPP/SSTP liveness checks and
                        // the absolute TLS setup deadline can run.
                        return null
                    }
                }

                else -> {
                    throw NotImplementedError(result.status.name)
                }
            }
        }

        buffer.limit(buffer.position())
        buffer.position(startPayload)

        return result
    }

    internal suspend fun send(buffer: ByteBuffer): SSLEngineResult {
        mutex.withLock {
            var result: SSLEngineResult

            while (true) {
                outboundBuffer.clear()

                result = synchronized(engineLock) { engine.wrap(buffer, outboundBuffer) }
                when (result.status) {
                    SSLEngineResult.Status.OK -> Unit
                    SSLEngineResult.Status.CLOSED ->
                        throw java.io.EOFException("TLS session is closed; encrypted data cannot be sent")
                    else -> throw javax.net.ssl.SSLException(
                        "TLS engine could not wrap outgoing data"
                    )
                }

                try {
                    socketOutputStream.write(
                        outboundBuffer.array(),
                        0,
                        outboundBuffer.position()
                    )
                } finally {
                    // The blocking write has returned (successfully or with an
                    // error), so this TLS record is no longer owned by the socket
                    // output call and can be erased before the next wrap.
                    clearByteBufferContents(outboundBuffer)
                }

                if (!buffer.hasRemaining()) {
                    socketOutputStream.flush()

                    break
                }
            }

            return result
        }
    }

    @Synchronized
    internal fun close() {
        closed = true
        jobInitialize?.cancel()
        val transportSocket = socket
        socket = null
        runCatching { transportSocket?.close() }
    }

    /**
     * Cancel setup and wait until its coroutine has observed socket closure.
     * Controller invokes this after stopping the data-plane workers.
     */
    internal suspend fun closeAndJoin() {
        close()
        jobInitialize?.join()

        // Controller reaches this point only after the incoming and outgoing
        // workers have joined. No caller can still be inside unwrap()/wrap(),
        // and setup can no longer publish or use these buffers.
        pendingApplicationData.clear()
        if (this::inboundBuffer.isInitialized) {
            clearByteBufferContents(inboundBuffer)
        }
        if (this::outboundBuffer.isInitialized) {
            clearByteBufferContents(outboundBuffer)
        }
    }
}
