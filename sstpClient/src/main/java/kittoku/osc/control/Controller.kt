package kittoku.osc.control

import android.util.Log
import kittoku.osc.ControlMessage
import kittoku.osc.Result
import kittoku.osc.SharedBridge
import kittoku.osc.Where
import kittoku.osc.client.SSTP_REQUEST_TIMEOUT
import kittoku.osc.client.SstpClient
import kittoku.osc.client.ppp.IpcpClient
import kittoku.osc.client.ppp.Ipv6cpClient
import kittoku.osc.client.ppp.LCPClient
import kittoku.osc.client.ppp.PPPClient
import kittoku.osc.client.ppp.PPP_NEGOTIATION_TIMEOUT
import kittoku.osc.client.ppp.auth.ChapClient
import kittoku.osc.client.ppp.auth.ChapMSCHAPV2Client
import kittoku.osc.client.ppp.auth.EAPClient
import kittoku.osc.client.ppp.auth.EAPMSAuthClient
import kittoku.osc.client.ppp.auth.PAPClient
import kittoku.osc.debug.assertAlways
import kittoku.osc.io.OutgoingManager
import kittoku.osc.io.incoming.IncomingManager
import kittoku.osc.preference.AUTH_PROTOCOL_EAP_MSCHAPv2
import kittoku.osc.preference.AUTH_PROTOCOL_MSCHAPv2
import kittoku.osc.preference.AUTH_PROTOCOl_PAP
import kittoku.osc.preference.OscPrefKey
import kittoku.osc.preference.accessor.getBooleanPrefValue
import kittoku.osc.preference.accessor.getIntPrefValue
import kittoku.osc.preference.accessor.resetReconnectionLife
import kittoku.osc.terminal.SSL_REQUEST_INTERVAL
import kittoku.osc.unit.sstp.SSTP_MESSAGE_TYPE_CALL_ABORT
import kittoku.osc.unit.sstp.SSTP_MESSAGE_TYPE_CALL_DISCONNECT
import kittoku.osc.unit.sstp.SSTP_MESSAGE_TYPE_CALL_DISCONNECT_ACK
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext


internal fun shouldRequestSstpReconnect(autoReconnectEnabled: Boolean, wasConnected: Boolean): Boolean =
    autoReconnectEnabled && wasConnected

/** Exception diagnostics must not persist provider messages that may contain secrets. */
internal fun formatSafeSstpExceptionTrace(throwable: Throwable): String = buildString {
    append(throwable.javaClass.name)
    throwable.stackTrace.forEach { append("\n  at ").append(it) }
}

internal fun canContinueAfterIpv6cpSkip(ipv4Enabled: Boolean): Boolean = ipv4Enabled

internal fun shouldIgnoreIpv6cpLeftover(ipv6WasSkipped: Boolean, source: Where): Boolean =
    ipv6WasSkipped && (source == Where.IPV6CP || source == Where.IPV6CP_IDENTIFIER)

internal class Controller(
    internal val bridge: SharedBridge,
    /**
     * BLOCK v1.0.78: the session this controller was created for. Teardown is
     * asynchronous, so a cleanup that outlives its session must not be allowed to
     * stop the service a NEWER session is using.
     */
    private val generation: Int = 0,
) {
    private var observer: NetworkObserver? = null

    private var sstpClient: SstpClient? = null
    private var pppClient: PPPClient? = null
    private var incomingManager: IncomingManager? = null
    private var outgoingManager: OutgoingManager? = null

    private var lcpClient: LCPClient? = null
    private var papClient: PAPClient? = null
    private var chapClient: ChapClient? = null
    private var eapClient: EAPClient? = null
    private var ipcpClient: IpcpClient? = null
    private var ipv6cpClient: Ipv6cpClient? = null

    private var jobMain: Job? = null

    private val mutex = Mutex()
    @Volatile
    private var destructionJob: Job? = null

    private val isReconnectionEnabled = getBooleanPrefValue(OscPrefKey.RECONNECTION_ENABLED, bridge.prefs)
    private val isReconnectionAvailable: Boolean
        get() = getIntPrefValue(OscPrefKey.RECONNECTION_LIFE, bridge.prefs) > 0

    private fun attachHandler() {
        bridge.handler = CoroutineExceptionHandler { _, throwable ->
            // Log exception types and stack frames, but omit exception messages:
            // TLS/proxy libraries may include endpoint or credential-derived text.
            logThrowableFrames(throwable)
            // Unexpected exceptions can happen before TUN establishment too.
            // Reconnect only after this session had a working tunnel; otherwise
            // setup failures can bypass failConnection()'s first-dial guard.
            kill(shouldRequestSstpReconnect(
                autoReconnectEnabled = isReconnectionEnabled,
                wasConnected = bridge.service.wasConnectedInCurrentSession(),
            )) {
                val header = "OSC: ERR_UNEXPECTED"
                // Never persist exception messages: TLS/proxy exceptions may
                // embed endpoint details or credential-derived material.
                bridge.service.logWriter?.report(header + '\n' + formatSafeSstpExceptionTrace(throwable))
                bridge.service.notifyError(header, generation)
            }
        }
    }

    internal fun launchJobMain() {
        attachHandler()

        jobMain = bridge.service.scope.launch(bridge.handler) {
            bridge.attachSSLTerminal()
            bridge.attachIPTerminal()


            bridge.sslTerminal!!.initialize()
            if (!expectProceeded(Where.SSL, SSL_REQUEST_INTERVAL)) {
                return@launch
            }


            IncomingManager(bridge).also {
                it.launchJobMain()
                incomingManager = it
            }


            SstpClient(bridge).also {
                sstpClient = it
                incomingManager!!.registerMailbox(it)
                it.launchJobRequest()

                if (!expectProceeded(Where.SSTP_REQUEST, SSTP_REQUEST_TIMEOUT)) {
                    return@launch
                }

                sstpClient!!.launchJobControl()
            }


            PPPClient(bridge).also {
                pppClient = it
                incomingManager!!.registerMailbox(it)
                it.launchJobControl()
            }


            LCPClient(bridge).also {
                lcpClient = it
                incomingManager!!.registerMailbox(it)
                it.launchJobNegotiation()

                if (!expectProceeded(Where.LCP, PPP_NEGOTIATION_TIMEOUT)) {
                    return@launch
                }

                incomingManager!!.markLcpOpened()
                incomingManager!!.unregisterMailbox(it)
            }


            val authTimeout = getIntPrefValue(OscPrefKey.PPP_AUTH_TIMEOUT, bridge.prefs) * 1000L
            when (bridge.currentAuth) {
                AUTH_PROTOCOl_PAP -> PAPClient(bridge).also {
                    papClient = it
                    incomingManager!!.registerMailbox(it)
                    it.launchJobAuth()

                    if (!expectProceeded(Where.PAP, authTimeout)) {
                        return@launch
                    }

                    incomingManager!!.unregisterMailbox(it)
                }

                AUTH_PROTOCOL_MSCHAPv2 -> ChapMSCHAPV2Client(bridge).also {
                    chapClient = it
                    incomingManager!!.registerMailbox(it)
                    it.launchJobAuth()

                    if (!expectProceeded(Where.CHAP, authTimeout)) {
                        return@launch
                    }

                    // Authentication is complete. Stop dispatching duplicate or
                    // delayed CHAP frames into the next PPP negotiation phase.
                    incomingManager!!.unregisterMailbox(it)
                }

                AUTH_PROTOCOL_EAP_MSCHAPv2 -> EAPMSAuthClient(bridge).also {
                    eapClient = it
                    incomingManager!!.registerMailbox(it)
                    it.launchJobAuth()

                    if (!expectProceeded(Where.EAP, authTimeout)) {
                        return@launch
                    }

                    // EAP Success closes the authentication exchange. Do not let
                    // late/replayed EAP packets contaminate later PPP phases.
                    incomingManager!!.unregisterMailbox(it)
                }

                else -> throw NotImplementedError(bridge.currentAuth)
            }


            sstpClient!!.sendCallConnected()


            if (bridge.PPP_IPv4_ENABLED) {
                IpcpClient(bridge).also {
                    ipcpClient = it
                    incomingManager!!.registerMailbox(it)
                    it.launchJobNegotiation()

                    if (!expectProceeded(Where.IPCP, PPP_NEGOTIATION_TIMEOUT)) {
                        return@launch
                    }

                    incomingManager!!.unregisterMailbox(it)
                }
            }


            if (bridge.PPP_IPv6_ENABLED) {
                Ipv6cpClient(bridge).also {
                    ipv6cpClient = it
                    incomingManager!!.registerMailbox(it)
                    it.launchJobNegotiation()

                    when (awaitIpv6cpNegotiation()) {
                        Ipv6cpOutcome.PROCEEDED -> {
                            if (it.hasPeerInterfaceIdentifier) {
                                bridge.isIPv6Negotiated = true
                                incomingManager!!.unregisterMailbox(it)
                            } else {
                                // RFC 5072 §4.1: after the one-time NAK, a peer
                                // that still omits its IID is assumed not to support
                                // the option. Do not configure IPv6 without a peer IID.
                                bridge.isIPv6Skipped = true
                                it.cancel()
                                incomingManager!!.unregisterMailbox(it)
                                if (!canContinueAfterIpv6cpSkip(bridge.PPP_IPv4_ENABLED)) {
                                    failConnection(
                                        ControlMessage(
                                            Where.IPv6,
                                            Result.ERR_INVALID_ADDRESS,
                                            "IPv6CP opened without a peer interface identifier; no usable network protocol remains"
                                        )
                                    )
                                    return@launch
                                }
                                bridge.service.logWriter?.report("IPv6CP opened without a peer interface identifier; continuing with IPv4-only")
                            }
                        }
                        Ipv6cpOutcome.SKIPPED -> {
                            bridge.isIPv6Skipped = true
                            it.cancel()
                            incomingManager!!.unregisterMailbox(it)
                            if (!canContinueAfterIpv6cpSkip(bridge.PPP_IPv4_ENABLED)) {
                                failConnection(
                                    ControlMessage(
                                        Where.IPv6,
                                        Result.ERR_INVALID_ADDRESS,
                                        "IPv6CP did not open and IPv4 is disabled; no usable network protocol remains"
                                    )
                                )
                                return@launch
                            }
                            bridge.service.logWriter?.report("IPv6CP not supported by server; continuing with IPv4-only")
                        }
                        Ipv6cpOutcome.ABORTED -> return@launch
                    }
                }
            }


            bridge.ipTerminal!!.initialize()
            if (!expectProceeded(Where.IP, null)) {
                return@launch
            }

            // IPTerminal sends PROCEEDED only after VpnService.Builder.establish()
            // has returned a live TUN descriptor. Publish CONNECTED at this
            // point, not when the user presses Connect.
            bridge.service.setRootState(true)

            OutgoingManager(bridge).also {
                it.launchJobMain()
                outgoingManager = it
            }


            observer = NetworkObserver(bridge)

            if (isReconnectionEnabled) {
                resetReconnectionLife(bridge.prefs)
            }


            expectProceeded(Where.SSTP_CONTROL, null) // wait ERR_ message until disconnection
        }
    }

    private suspend fun expectProceeded(where: Where, timeout: Long?): Boolean {
        while (true) {
            val received = if (timeout != null) {
                withTimeoutOrNull(timeout) {
                    bridge.controlMailbox.receive()
                } ?: ControlMessage(where, Result.ERR_TIMEOUT)
            } else {
                bridge.controlMailbox.receive()
            }

            if (isStaleIpv6cpLeftover(received)) {
                // Leftover from the IPv6CP phase we skipped; the server has no
                // usable IPv6. Drop it and wait for the actual phase result.
                bridge.service.logWriter?.report("Ignoring stale ${received.from.name}: ${received.result.name} from skipped IPv6CP")
                continue
            }

            if (received.result == Result.PROCEEDED) {
                assertAlways(received.from == where)

                return true
            }

            failConnection(received)

            return false
        }
    }

    private fun isStaleIpv6cpLeftover(received: ControlMessage): Boolean =
        shouldIgnoreIpv6cpLeftover(bridge.isIPv6Skipped, received.from)

    private enum class Ipv6cpOutcome {
        PROCEEDED,
        SKIPPED, // IPv6 not negotiated; degrade to IPv4-only
        ABORTED, // unrelated fatal error, connection is being torn down
    }

    private suspend fun awaitIpv6cpNegotiation(): Ipv6cpOutcome {
        val received = withTimeoutOrNull(PPP_NEGOTIATION_TIMEOUT) {
            bridge.controlMailbox.receive()
        }

        if (received == null) {
            // Server never answered IPv6CP; treat as unsupported.
            return Ipv6cpOutcome.SKIPPED
        }

        if (received.result == Result.PROCEEDED) {
            assertAlways(received.from == Where.IPV6CP)

            return Ipv6cpOutcome.PROCEEDED
        }

        val isIpv6cpFailure =
            (received.from == Where.IPV6CP &&
                (received.result == Result.ERR_COUNT_EXHAUSTED ||
                    received.result == Result.ERR_PROTOCOL_REJECTED)) ||
                (received.from == Where.IPV6CP_IDENTIFIER && received.result == Result.ERR_OPTION_REJECTED)

        if (isIpv6cpFailure) {
            return Ipv6cpOutcome.SKIPPED
        }

        // Unrelated fatal error; abort exactly like expectProceeded would.
        failConnection(received)

        return Ipv6cpOutcome.ABORTED
    }

    private fun failConnection(received: ControlMessage) {
        val lastPacketType = if (received.result == Result.ERR_DISCONNECT_REQUESTED) {
            SSTP_MESSAGE_TYPE_CALL_DISCONNECT_ACK
        } else {
            SSTP_MESSAGE_TYPE_CALL_ABORT
        }

        // A failed first dial is not a dropped established tunnel. Automatic
        // reconnect is useful only after this service session has actually
        // reached CONNECTED; otherwise an unreachable host can keep the UI in
        // Connecting while the service silently schedules another attempt.
        kill(shouldRequestSstpReconnect(
            autoReconnectEnabled = isReconnectionEnabled,
            wasConnected = bridge.service.wasConnectedInCurrentSession(),
        )) {
            sstpClient?.sendLastPacket(lastPacketType)

            val header = "${received.from.name}: ${received.result.name}"
            var log = header
            if (received.supplement != null) {
                log += "\n${received.supplement}"
            }

            bridge.service.logWriter?.report(log)
            bridge.service.notifyError(header, generation)
        }
    }

    internal fun disconnect(): Job? { // use if the user want to normally disconnect
        return kill(false) {
            sstpClient?.sendLastPacket(SSTP_MESSAGE_TYPE_CALL_DISCONNECT)
        }
    }

    internal fun kill(isReconnectionRequested: Boolean, cleanup: (suspend () -> Unit)?): Job? {
        Log.d("SSTPController", "kill() called, isReconnectionRequested=$isReconnectionRequested")
        
        if (!mutex.tryLock()) {
            Log.d("SSTPController", "kill(): Failed to acquire lock, returning existing destructionJob")
            return destructionJob
        }

        // Teardown must outlive the service's connection scope. Android calls
        // Service.onDestroy() synchronously; that method cancels service.scope
        // immediately after requesting cleanup. Launching cleanup in that scope
        // can cancel this job before its body starts, leaving mutex locked and
        // sockets/TUN descriptors unreleased. This root IO job is intentionally
        // independent and is bounded by the explicit close/join operations below.
        // Publish the job before it can execute. Without LAZY start, a very
        // fast cleanup can finish before the assignment below, allowing a
        // concurrent kill() to observe a stale/null destructionJob.
        val cleanupJob = CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.LAZY) {
            // Teardown must finish even if the caller cancels its orchestration
            // job. Descriptor closure and mutex release must not be skipped.
            try {
                withContext(NonCancellable) {
                    Log.d("SSTPController", "kill(): Launching cleanup job")
                    val cleanupFailures = mutableListOf<Throwable>()

                    // Every cleanup boundary is attempted independently. A failure
                    // is retained and reported after all resource-release attempts.
                    suspend fun attemptCleanup(name: String, action: suspend () -> Unit) {
                        try {
                            action()
                        } catch (failure: Throwable) {
                            Log.w("SSTPController", "kill(): cleanup step failed: $name", failure)
                            cleanupFailures += failure
                        }
                    }

                    attemptCleanup("observer.close") { observer?.close() }

                    // Stop orchestration so it cannot create new clients.
                    attemptCleanup("jobMain.cancelAndJoin") { jobMain?.cancelAndJoin() }
                    Log.d("SSTPController", "kill(): jobMain stop attempted")

                    // A failed final control packet must not prevent local cleanup,
                    // but it remains a teardown failure and therefore cannot be
                    // reported as a fully released session.
                    attemptCleanup("caller cleanup callback") { cleanup?.invoke() }

                    // Stop inbound dispatch before touching protocol workers.
                    attemptCleanup("incomingManager.cancelAndJoin") { incomingManager?.cancelAndJoin() }

                    // Request cancellation, release shared I/O, join workers and
                    // close terminals even when any preceding step failed.
                    attemptCleanup("cancelClients") { cancelClients() }
                    attemptCleanup("outgoingManager.cancelAndJoin") { outgoingManager?.cancelAndJoin() }
                    attemptCleanup("joinClients") { joinClients() }
                    attemptCleanup("closeTerminals") { closeTerminals() }

                    if (cleanupFailures.isNotEmpty()) {
                        val primary = IllegalStateException(
                            "SSTP teardown incomplete: ${cleanupFailures.size} cleanup step(s) failed",
                            cleanupFailures.first()
                        )
                        cleanupFailures.drop(1).forEach { primary.addSuppressed(it) }
                        throw primary
                    }

                    if (isReconnectionRequested && isReconnectionAvailable) {
                        Log.d("SSTPController", "kill(): Triggering reconnection")
                        bridge.service.launchJobReconnect(generation)
                    } else {
                        Log.d("SSTPController", "kill(): Closing service bridge")
                        bridge.service.closeIfCurrent(generation)
                    }
                }
            } finally {
                // Clear while still holding the mutex. Unlocking first permits
                // a new kill() to publish its job before this one clears it.
                destructionJob = null
                runCatching { mutex.unlock() }
            }
        }
        destructionJob = cleanupJob
        cleanupJob.start()
        return cleanupJob

    }

    private fun cancelClients() {
        val failures = mutableListOf<Throwable>()
        val cancellations = listOf<() -> Unit>(
            { lcpClient?.cancel() },
            { papClient?.cancel() },
            { chapClient?.cancel() },
            { eapClient?.cancel() },
            { ipcpClient?.cancel() },
            { ipv6cpClient?.cancel() },
            { sstpClient?.cancel() },
            { pppClient?.cancel() },
        )
        cancellations.forEachIndexed { index, cancel ->
            try {
                cancel()
            } catch (failure: Throwable) {
                Log.w("SSTPController", "Failed to cancel protocol client #$index", failure)
                failures += failure
            }
        }
        if (failures.isNotEmpty()) {
            val primary = IllegalStateException("Failed to cancel ${failures.size} SSTP client(s)", failures.first())
            failures.drop(1).forEach { primary.addSuppressed(it) }
            throw primary
        }
    }

    /** Every client worker must be complete before the session can be replaced. */
    private suspend fun joinClients() {
        val failures = mutableListOf<Throwable>()
        val joins = listOf<suspend () -> Unit>(
            { lcpClient?.joinAndCleanup() },
            { papClient?.joinAndCleanup() },
            { chapClient?.joinAndCleanup() },
            { eapClient?.joinAndCleanup() },
            { ipcpClient?.joinAndCleanup() },
            { ipv6cpClient?.joinAndCleanup() },
            { sstpClient?.joinAndCleanup() },
            { pppClient?.joinAndCleanup() },
        )
        joins.forEachIndexed { index, join ->
            try {
                join()
            } catch (failure: Throwable) {
                Log.w("SSTPController", "Failed to join protocol client #$index", failure)
                failures += failure
            }
        }
        if (failures.isNotEmpty()) {
            val primary = IllegalStateException("Failed to join ${failures.size} SSTP client(s)", failures.first())
            failures.drop(1).forEach { primary.addSuppressed(it) }
            throw primary
        }
    }

    private suspend fun closeTerminals() {
        val failures = mutableListOf<Throwable>()
        try {
            // Attempt both releases independently; one descriptor failure must not
            // prevent the other terminal from being closed.
            try {
                bridge.sslTerminal?.closeAndJoin()
            } catch (failure: Throwable) {
                Log.w("SSTPController", "Failed to close TLS terminal", failure)
                failures += failure
            }
            try {
                bridge.ipTerminal?.close()
            } catch (failure: Throwable) {
                Log.w("SSTPController", "Failed to close TUN terminal", failure)
                failures += failure
            }
        } finally {
            // Clear authentication material regardless of descriptor-close outcome.
            try {
                bridge.clearSessionSecrets()
            } catch (failure: Throwable) {
                Log.w("SSTPController", "Failed to clear SSTP session secrets", failure)
                failures += failure
            }
        }
        if (failures.isNotEmpty()) {
            val primary = IllegalStateException("Failed to release ${failures.size} SSTP terminal/session resource(s)", failures.first())
            failures.drop(1).forEach { primary.addSuppressed(it) }
            throw primary
        }
    }

    private fun logThrowableFrames(throwable: Throwable, depth: Int = 0) {
        if (depth > 8) return
        Log.e("SSTPController", "OSC: ERR_UNEXPECTED exception[depth=$depth]=${throwable.javaClass.name}")
        throwable.stackTrace.forEach { frame ->
            Log.e("SSTPController", "  at $frame")
        }
        throwable.suppressed.forEach { suppressed ->
            logThrowableFrames(suppressed, depth + 1)
        }
        throwable.cause?.takeIf { it !== throwable }?.let { cause ->
            logThrowableFrames(cause, depth + 1)
        }
    }
}
