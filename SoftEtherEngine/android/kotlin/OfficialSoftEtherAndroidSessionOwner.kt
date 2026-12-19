package vn.unlimit.softether.engine

import vn.unlimit.softether.contract.OfficialSoftEtherProcessLease

import android.app.Service
import android.net.Network
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Native-session boundary implemented by the isolated Cedar/Mayaqua JNI adapter.
 *
 * stopAndJoinWorkers() must return true only after every native thread that can
 * resolve a hostname or create an outbound socket has terminated. Returning
 * false keeps JNI callback contexts and their owners alive.
 */
internal interface OfficialSoftEtherNativeSessionLifecycle {
    /** Reset a prior cancellation before a new lifecycle start is admitted. */
    fun prepareForStart()

    /**
     * Load the JNI library and verify the official hamcore asset before any
     * native callback install or session start. Idempotent.
     */
    fun prepareNativeRuntime(): Boolean

    /** Non-blocking signal; must not wait for the native-session monitor. */
    fun requestCancellation()

    /** May partially start native workers even when it returns false. */
    fun start(): Boolean

    /** Negotiated hub-assigned interface addresses, available only after successful connect. */
    fun negotiatedAddresses(): OfficialSoftEtherNegotiatedAddresses?

    /** Attach the currently owned service TUN descriptor after native configuration. */
    fun attachTunFd(fd: Int): Boolean

    /** Stop the native session and join every DNS/socket callback-capable worker. */
    fun stopAndJoinWorkers(): Boolean

    /** Release Cedar/Mayaqua after the session and JNI callback gates have been cleared. */
    fun releaseRuntime(): Boolean
}

/**
 * Android-side composition of the isolated resolver, socket protector and
 * lifecycle state machine.
 *
 * The owner receives only the selected physical Network supplied by its host;
 * it never binds the process default network. Call onSelectedPhysicalNetworkChanged
 * from the host's existing validated, non-VPN network-selection callback.
 *
 * This class is intentionally not instantiated by SoftEtherVpnService yet.
 * Its host must supply the real session-scoped TUN release callback and strict
 * process lease. Production wiring remains blocked on service-level tests.
 */
internal class OfficialSoftEtherAndroidSessionOwner(
    service: Service,
    private val selectedNetworkProvider: () -> Network?,
    private val nativeSession: OfficialSoftEtherNativeSessionLifecycle,
    /** Optional isolated-test mapping from the TLS hostname to a direct destination IP. */
    private val dnsHostOverride: ScopedDnsHostOverride? = null,
    // No default is intentional: a real owner must be composed with the process-wide
    // strict lease adapter; the no-op lease is reserved for isolated coordinator tests.
    private val processLease: OfficialSoftEtherProcessLease,
    // Atomically borrow the exact session-owned descriptor while the service's
    // TunOwnershipCoordinator prevents close/replacement during native attachment.
    private val withServiceTunFd: ((Int) -> Boolean) -> Boolean,
    // Idempotent; succeeds when this session has no descriptor, but never releases
    // a descriptor belonging to another session.
    private val releaseServiceTun: () -> Boolean
) {
    // Network changes must not wait for start()'s monitor: native startup can block
    // while the service still needs to advance the DNS backend to a new underlay.
    private val dnsNetworkLock = Any()
    @Volatile private var dnsNetworkState = ScopedDnsNetworkState()
    private var dnsDelegate = NetworkScopedDnsResolver(dnsNetworkState)
    private var dnsResolver = OfficialSoftEtherDnsResolver(dnsDelegate)
    private var dnsResolverClosed = false
    private val socketProtector = OfficialSoftEtherSocketProtector()
    // Sticky for this owner instance: prevents a cancellation delivered just
    // before start() from being erased by nativeSession.prepareForStart().
    private val cancellationRequested = AtomicBoolean(false)

    private val lifecycle = OfficialSoftEtherLifecycleCoordinator(
        object : OfficialSoftEtherLifecycleOperations {
            override fun prepareNativeRuntime(): Boolean =
                nativeSession.prepareNativeRuntime()

            override fun installSocketProtection(): Boolean =
                socketProtector.install(service)

            override fun installDnsResolver(): Boolean =
                dnsNetworkState.snapshot() != null && dnsResolver.install()

            override fun startNativeSession(): Boolean = nativeSession.start()

            override fun stopAndJoinNativeWorkers(): Boolean =
                nativeSession.stopAndJoinWorkers()

            override fun releaseTunDescriptor(): Boolean =
                releaseServiceTun()

            override fun clearDnsResolver(): Boolean {
                val cleared = dnsResolver.clearAfterNativeWorkersStopped()
                if (cleared) {
                    // Serialize invalidation with underlay callbacks. A callback
                    // that started just before STOPPING must not repopulate the
                    // backend after the resolver has been closed.
                    synchronized(dnsNetworkLock) {
                        dnsNetworkState.clear()
                        dnsResolverClosed = true
                    }
                }
                return cleared
            }

            override fun clearSocketProtection(): Boolean =
                socketProtector.clearAfterNativeWorkersStopped()

            override fun releaseNativeRuntime(): Boolean =
                nativeSession.releaseRuntime()
        },
        processLease
    )

    /** Install callbacks and start only when a validated physical network is available. */
    @Synchronized
    fun start(): Boolean {
        if (lifecycle.state != OfficialSoftEtherLifecycleState.NEW &&
            lifecycle.state != OfficialSoftEtherLifecycleState.FAILED
        ) return false

        // Cancellation is sticky for this owner. Check on both sides of the
        // native reset: requestCancellation() is intentionally lock-free and can
        // race with this synchronized start() method.
        if (cancellationRequested.get()) return false
        nativeSession.prepareForStart()
        if (cancellationRequested.get()) return false

        // Serialize only the small DNS-backend update, not the native start.
        // The selected-network provider is re-read inside this lock: if a service
        // callback changed the atomic selection before waiting here, startup sees
        // the newest value; if it changes afterwards, its callback applies next.
        val selected = synchronized(dnsNetworkLock) {
            val current = try {
                selectedNetworkProvider()
            } catch (_: Exception) {
                null
            }
            // No eligible physical network: keep lifecycle state untouched so the
            // caller can retry when ConnectivityManager selects a validated network.
            if (current == null) {
                dnsNetworkState.clear()
                return@synchronized null
            }

            // A cleanly failed native-start attempt stops/joins workers and clears
            // the DNS JNI gate. That also closes its executor, so a retry must use
            // a fresh resolver instance rather than reinstalling a closed delegate.
            if (dnsResolverClosed &&
                (lifecycle.state == OfficialSoftEtherLifecycleState.NEW ||
                    lifecycle.state == OfficialSoftEtherLifecycleState.FAILED)
            ) {
                dnsNetworkState = ScopedDnsNetworkState()
                dnsDelegate = NetworkScopedDnsResolver(dnsNetworkState)
                dnsResolver = OfficialSoftEtherDnsResolver(dnsDelegate)
                dnsResolverClosed = false
            }

            updateSelectedPhysicalNetwork(current)
            current
        } ?: return false

        return lifecycle.start()
    }

    /**
     * Update the immutable backend used by subsequent DNS lookups. In-flight
     * results from the previous generation are discarded by NetworkScopedDnsResolver.
     */
    fun onSelectedPhysicalNetworkChanged(network: Network?) {
        // Do not acquire the owner monitor used by start(): nativeConnect is
        // synchronous and may hold that monitor for a substantial interval.
        // DNS backend replacement is atomic and independently serialized here.
        synchronized(dnsNetworkLock) {
            when (lifecycle.state) {
                OfficialSoftEtherLifecycleState.NEW,
                OfficialSoftEtherLifecycleState.STARTING,
                OfficialSoftEtherLifecycleState.RUNNING,
                OfficialSoftEtherLifecycleState.FAILED ->
                    updateSelectedPhysicalNetwork(network)
                else -> Unit
            }
        }
    }

    /**
     * Attach only the exact descriptor still owned by this service/session.
     * On false, the caller must stop this owner; native attachment may have
     * partially published the FD and teardown will join workers before release.
     */
    @Synchronized
    fun attachOwnedTunFd(): Boolean {
        if (lifecycle.state != OfficialSoftEtherLifecycleState.RUNNING) return false
        return try {
            withServiceTunFd { ownedFd ->
                if (ownedFd < 0) false else nativeSession.attachTunFd(ownedFd)
            }
        } catch (_: Throwable) {
            false
        }
    }

    /** Negotiated interface addresses used by the development-only Builder.establish path. */
    fun negotiatedAddresses(): OfficialSoftEtherNegotiatedAddresses? =
        if (lifecycle.state == OfficialSoftEtherLifecycleState.RUNNING) {
            nativeSession.negotiatedAddresses()
        } else {
            null
        }

    /** Non-blocking cancellation signal for a host lifecycle callback. */
    fun requestCancellation() {
        cancellationRequested.set(true)
        nativeSession.requestCancellation()
    }

    /** Returns false while native workers or callback ownership remain unresolved. */
    fun stop(): Boolean {
        // Signal first without waiting for start()'s native monitor. lifecycle.stop()
        // then serializes behind startup and runs the ordinary join/cleanup barriers.
        nativeSession.requestCancellation()
        return lifecycle.stop()
    }

    val state: OfficialSoftEtherLifecycleState
        get() = lifecycle.state

    private fun updateSelectedPhysicalNetwork(network: Network?) {
        updateAndroidDnsNetwork(dnsNetworkState, network, dnsHostOverride)
    }
}
