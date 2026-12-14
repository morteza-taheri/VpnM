package vn.unlimit.softether.engine

/**
 * Minimal JNI surface needed by the official TUN ownership adapter.
 *
 * The production implementation delegates to SeNative.nativeSetTunFd() and
 * SeNative.nativeDisconnect(). The former must report validated descriptor publication; the latter must remain synchronous: the pinned
 * VpnM teardown patch calls StopSession(), joins VLan/IPv6 workers through
 * VLanAndroidFree(), and only then releases SESSION/ACCOUNT.
 */
internal interface OfficialSoftEtherNativeTunApi {
    fun setTunFd(handle: Long, fd: Int): Boolean
    fun disconnect(handle: Long)
}

/**
 * Bridges the platform-neutral TUN coordinator to the native JNI API and the
 * VpnService's existing session-scoped descriptor release operation.
 *
 * This class never owns or closes the descriptor. [currentTunFd] must return
 * the fd of the still-open ParcelFileDescriptor owned by the service, and
 * [releaseServiceTun] must release it through TunOwnershipCoordinator.
 */
internal class OfficialSoftEtherNativeTunOperationsAdapter(
    private val currentTunFd: () -> Int,
    private val nativeApi: OfficialSoftEtherNativeTunApi,
    private val releaseServiceTun: () -> Boolean
) : OfficialSoftEtherTunOperations {
    private var attachedHandle: Long? = null

    override fun attachTunFd(handle: Long, fd: Int): Boolean {
        if (handle <= 0L || fd < 0 || currentTunFd() != fd || attachedHandle != null) {
            return false
        }

        // Record only after JNI returns. If JNI throws after partially publishing
        // the fd, the coordinator has already marked attach as attempted and will
        // still call disconnect before allowing the service to release the TUN.
        if (!nativeApi.setTunFd(handle, fd)) return false
        attachedHandle = handle
        return true
    }

    override fun disconnectAndJoin(handle: Long): Boolean {
        if (handle <= 0L || (attachedHandle != null && attachedHandle != handle)) {
            return false
        }

        // nativeDisconnect is void in JNI. A normal return means the synchronous
        // native teardown barrier completed; an exception is propagated to the
        // coordinator, which retains the descriptor and allows a safe retry.
        nativeApi.disconnect(handle)
        if (attachedHandle == handle) attachedHandle = null
        return true
    }

    override fun closeServiceTun(): Boolean = releaseServiceTun()
}
