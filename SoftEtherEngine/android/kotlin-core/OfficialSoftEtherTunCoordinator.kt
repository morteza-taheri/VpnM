package vn.unlimit.softether.engine

/**
 * Serializes attachment and teardown of the Android TUN descriptor used by
 * the official VLanAndroid packet pump.
 *
 * The Android VpnService remains the descriptor owner. [closeServiceTun]
 * must release it through that service's ownership coordinator, and may only
 * run after [disconnectAndJoin] confirms all native VLan/IPv6 workers stopped.
 *
 * All operations are serialized under one monitor: a concurrent stop cannot
 * close the descriptor between a native attach and its completion.
 */
internal interface OfficialSoftEtherTunOperations {
    /** Attach the service-owned descriptor to the native VLan packet pump. */
    fun attachTunFd(handle: Long, fd: Int): Boolean

    /** Disconnect the native session and join its VLan/IPv6 workers. */
    fun disconnectAndJoin(handle: Long): Boolean

    /** Release the descriptor through the VpnService/TunOwnershipCoordinator. */
    fun closeServiceTun(): Boolean
}

internal enum class OfficialSoftEtherTunState {
    NO_SESSION,
    SESSION_RUNNING,
    ATTACHING,
    TUN_ATTACHED,
    STOPPING,
    STOPPED,
    FAILED_RETAINED
}

/**
 * Platform-neutral ownership barrier for the official native TUN integration.
 *
 * A false/throwing disconnect result retains the TUN descriptor and native
 * handle for a later stop() retry. It is intentionally safer to retain a
 * descriptor than to close it while a native packet-pump thread may use it.
 */
internal class OfficialSoftEtherTunCoordinator(
    private val operations: OfficialSoftEtherTunOperations
) {
    private val lock = Any()

    @Volatile
    var state: OfficialSoftEtherTunState = OfficialSoftEtherTunState.NO_SESSION
        private set

    private var nativeHandle: Long? = null
    private var tunAttachAttempted = false
    private var tunReleasePending = false

    fun onSessionStarted(handle: Long): Boolean = synchronized(lock) {
        // JNI exposes an opaque pointer bit pattern in jlong; only zero is the null-handle sentinel.
        if (handle == 0L || state != OfficialSoftEtherTunState.NO_SESSION) {
            return@synchronized false
        }
        nativeHandle = handle
        state = OfficialSoftEtherTunState.SESSION_RUNNING
        true
    }

    /** fd is borrowed; ownership stays with the Android VpnService. */
    fun attachTun(fd: Int): Boolean = synchronized(lock) {
        if (fd < 0 || state != OfficialSoftEtherTunState.SESSION_RUNNING) {
            return@synchronized false
        }
        val handle = nativeHandle ?: return@synchronized false
        state = OfficialSoftEtherTunState.ATTACHING
        // Mark before crossing JNI: even a thrown/failed call may have partially
        // published the descriptor to native code, so teardown must disconnect first.
        tunAttachAttempted = true
        val attached = safe { operations.attachTunFd(handle, fd) }
        state = if (attached) {
            OfficialSoftEtherTunState.TUN_ATTACHED
        } else {
            OfficialSoftEtherTunState.FAILED_RETAINED
        }
        attached
    }

    /**
     * Disconnects first, then releases the service-owned descriptor.
     * A failed disconnect or descriptor release is retryable and never drops
     * the remaining ownership state.
     */
    fun stop(): Boolean = synchronized(lock) {
        if (state == OfficialSoftEtherTunState.NO_SESSION) {
            // A stop request before native startup is terminal: a late session
            // callback must not adopt a handle after the service has torn down.
            state = OfficialSoftEtherTunState.STOPPED
            return@synchronized true
        }
        if (state == OfficialSoftEtherTunState.STOPPED) return@synchronized true

        val handle = nativeHandle
        if (handle != null) {
            state = OfficialSoftEtherTunState.STOPPING
            if (!safe { operations.disconnectAndJoin(handle) }) {
                state = OfficialSoftEtherTunState.FAILED_RETAINED
                return@synchronized false
            }
            nativeHandle = null
        }

        if (tunAttachAttempted || tunReleasePending) {
            tunReleasePending = true
            if (!safe { operations.closeServiceTun() }) {
                state = OfficialSoftEtherTunState.FAILED_RETAINED
                return@synchronized false
            }
            tunAttachAttempted = false
            tunReleasePending = false
        }

        state = OfficialSoftEtherTunState.STOPPED
        true
    }

    private inline fun safe(action: () -> Boolean): Boolean =
        try { action() } catch (_: Throwable) { false }
}
