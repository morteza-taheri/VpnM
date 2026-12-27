package vn.unlimit.softether.client

import android.util.Log
import vn.unlimit.softether.security.ServerFingerprint
import java.util.concurrent.atomic.AtomicBoolean

/** Explicit native receive outcome — never conflate timeout with traffic. */
enum class RxEvent(val nativeValue: Int) {
    DATA(1),
    KEEPALIVE(2),
    IDLE_TIMEOUT(3),
    SKIPPED(4),
    ERROR(5);

    companion object {
        fun fromNative(value: Int): RxEvent = entries.firstOrNull { it.nativeValue == value } ?: ERROR
    }
}

data class ReceiveBatchResult(val total: Int, val event: RxEvent)

/**
 * SoftEtherClient - JNI bridge wrapper to native SoftEther implementation
 * Provides high-level API for connection management
 */
class SoftEtherClient {

    private val tag = "SoftEtherClient"
    private var nativeHandle: Long = 0
    private val isConnected = AtomicBoolean(false)
    
    // External handle set by ConnectionController when it manages the native connection directly
    @Volatile
    var externalHandle: Long = 0

    @Volatile
    private var legacyNativeLoaded: Boolean = false

    init {
        // The official Cedar JNI bridge and VpnM's legacy JNI bridge are separate
        // libraries. Load both: certificate-check-disabled sessions intentionally
        // use the legacy engine, even when the official libraries are present.
        try {
            System.loadLibrary("softether_legacy")
            legacyNativeLoaded = true
        } catch (e: UnsatisfiedLinkError) {
            Log.w(tag, "Legacy SoftEther JNI library unavailable: ${e.message}")
        }

        // Load/validate the official engine independently; never let its presence
        // suppress loading the legacy bridge.
        runCatching { org.softether.android.SeNative.ensureLoaded() }
    }

    fun requireLegacyNativeAvailable() {
        if (!legacyNativeLoaded) {
            throw UnsatisfiedLinkError(
                "Legacy SoftEther JNI library is not packaged. " +
                    "This connection requires the legacy engine because CA certificate " +
                    "verification is disabled or the official engine is unavailable."
            )
        }
    }

    /**
     * Set half/full-duplex mode (Phase 17).
     * @param halfConnection true = half-duplex (directional C2S/S2C split),
     *   false = full-duplex (all connections BOTH). Must be called before connect.
     *
     * @deprecated F.28AL-AUTOCONNECT-BUG3-FIX: guards on this object's private
     *   `nativeHandle`, which is 0 on the controller-managed connect path, so the
     *   call silently no-ops. Use [setHalfConnection(handle, halfConnection)] with
     *   the caller's own handle instead. Retained unchanged for backward
     *   compatibility with callers that keep their own handle in this object.
     */
    @Deprecated(
        message = "Guards on the client's private handle, which is 0 on the " +
            "controller-managed connect path. Use setHalfConnection(handle, halfConnection).",
        replaceWith = ReplaceWith("setHalfConnection(handle, halfConnection)"),
    )
    fun setHalfConnection(halfConnection: Boolean) {
        if (nativeHandle == 0L) return
        nativeSetHalfConnection(nativeHandle, halfConnection)
    }

    /**
     * F.28AL-AUTOCONNECT-BUG3-FIX: explicit-handle half/full-duplex setter.
     *
     * Root cause fixed here (see F28AL_AUTOCONNECT_BUG3_AUDIT_REPORT.md, A2/A3/H2):
     * the legacy [setHalfConnection] guarded on this object's **private**
     * `nativeHandle`, which is never assigned a real handle when the connection
     * is managed by `ConnectionController` — that controller keeps its own
     * handle and publishes it to [externalHandle] only **after**
     * `nativeConnectWithHub` returns. On the Auto Mode connect path this method
     * runs *before* connect, so the legacy guard was `0L` and the call silently
     * no-op'd, disabling duplex selection.
     *
     * This overload takes the caller's handle explicitly, so the caller's
     * `nativeHandle` (the very same value passed to `nativeConnectWithHub`) is
     * used regardless of this object's internal state. `handle == 0L` still
     * short-circuits: an invalid handle must never reach native.
     *
     * @param handle the native connection handle owned by the caller.
     * @param halfConnection true = half-duplex, false = full-duplex.
     */
    fun setHalfConnection(handle: Long, halfConnection: Boolean) {
        if (handle == 0L) return
        nativeSetHalfConnection(handle, halfConnection)
    }

    /**
     * Get all active TCP socket FDs (primary + additional) for VpnService.protect()
     * @return Array of socket FDs, or null if none
     */
    fun getAllSocketFds(): IntArray? {
        if (nativeHandle == 0L) return null
        return nativeGetAllSocketFds(nativeHandle)
    }

    /**
     * v1.0.51 (ADDITIONAL-CONNECT-PROTECT): arm the per-connection socket
     * protector used by the native additional-connect path.
     *
     * The additional TCP sockets are created in native code *after* tun0
     * exists, and the previous implementation only protected them from the
     * receive loop — i.e. after `connect()` had already been routed into the
     * tunnel it was building. Registering the host here lets native code call
     * [protect] on the fd between socket creation and connect.
     *
     * [protector] must expose `boolean protect(int)`; the app passes its
     * `SoftEtherVpnService`. It is typed as [Any] on purpose so this class
     * stays free of Android framework types (it is unit-tested on the JVM).
     *
     * @param handle the native connection handle owned by the caller.
     * @return true when the hook is armed. A false result means additional
     *   connections must be treated as unprotected — callers on the VPN path
     *   must fail closed instead of connecting.
     */
    fun setSocketProtector(handle: Long, protector: Any?): Boolean {
        if (handle == 0L || protector == null) return false
        return nativeSetSocketProtector(handle, protector)
    }

    /**
     * Send data through the VPN tunnel
     *
     * @param data Data to send
     * @return Number of bytes sent, or -1 on error
     */
    fun send(data: ByteArray): Int {
        val handle = externalHandle.takeIf { it != 0L } ?: nativeHandle
        if (handle == 0L) return -1
        return nativeSend(handle, data, data.size)
    }

    /**
     * Send a slice of [buffer] through the VPN tunnel without copying
     * (Phase 13E: lets the TUN read loop pass its scratch buffer directly).
     *
     * @return Number of bytes sent, or -1 on error
     */
    fun send(buffer: ByteArray, offset: Int, length: Int): Int {
        val handle = externalHandle.takeIf { it != 0L } ?: nativeHandle
        if (handle == 0L) return -1
        return nativeSendSlice(handle, buffer, offset, length)
    }

    /**
     * Receive data from the VPN tunnel
     *
     * @param buffer Buffer to store received data
     * @return Number of bytes received, 0 for keepalive, or -1 on error
     */
    fun receive(buffer: ByteArray): Int {
        val handle = externalHandle.takeIf { it != 0L } ?: nativeHandle
        if (handle == 0L) return -1
        return nativeReceive(handle, buffer, buffer.size)
    }

    /**
     * Receive multiple packets in one call (Phase 13D), with an explicit event.
     *
     * The native layer distinguishes data, a real keepalive, an idle timeout,
     * skipped frames and an error/closed socket. Callers must never treat an
     * idle timeout as evidence of peer liveness.
     */
    fun receiveBatchWithEvent(buffer: ByteArray, lengths: IntArray): ReceiveBatchResult {
        val handle = externalHandle.takeIf { it != 0L } ?: nativeHandle
        if (handle == 0L) return ReceiveBatchResult(-1, RxEvent.ERROR)
        val eventOut = IntArray(1)
        val total = nativeReceiveBatch(handle, buffer, buffer.size, lengths, lengths.size, eventOut)
        return ReceiveBatchResult(total, RxEvent.fromNative(eventOut[0]))
    }

    /** Backward-compatible wrapper for callers that only need the byte count. */
    fun receiveBatch(buffer: ByteArray, lengths: IntArray): Int =
        receiveBatchWithEvent(buffer, lengths).total


    /**
     * Permanent traffic/health counters (Phase 13G).
     *
     * @return Snapshot of native counters, or null when disconnected
     */
    fun getStats(): NativeStats? {
        val handle = externalHandle.takeIf { it != 0L } ?: nativeHandle
        if (handle == 0L) return null
        val arr = nativeGetStats(handle) ?: return null
        if (arr.size < 9) return null
        return NativeStats(
            txPackets = arr[0],
            txBytes = arr[1],
            rxPackets = arr[2],
            rxBytes = arr[3],
            rxSkippedBlocks = arr[4],
            rudpOverflowCount = arr[5],
            rudpRxPackets = arr[6],
            rudpTickGaps = arr[7],
            rudpDataSuspended = arr[8] != 0L
        )
    }

    /**
     * Check if currently connected
     */
    fun isConnected(): Boolean = isConnected.get()

    /**
     * Set connection timeout
     *
     * @param timeoutMs Timeout in milliseconds
     *
     * @deprecated F.28AL-AUTOCONNECT-BUG3-FIX: guards on this object's private
     *   `nativeHandle`, which is 0 on the controller-managed connect path, so this
     *   method silently no-ops and the native connection keeps its 30000 ms default
     *   (see F28AL_AUTOCONNECT_BUG3_AUDIT_REPORT.md). Use [setTimeout(handle, timeoutMs)]
     *   with the caller's own handle instead. Retained unchanged for backward
     *   compatibility, now resolving through the published [externalHandle] first.
     */
    @Deprecated(
        message = "Guards on the client's private handle, which is 0 on the " +
            "controller-managed connect path. Use setTimeout(handle, timeoutMs).",
        replaceWith = ReplaceWith("setTimeout(handle, timeoutMs)"),
    )
    fun setTimeout(timeoutMs: Int) {
        val h = externalHandle.takeIf { it != 0L } ?: nativeHandle
        if (h != 0L) {
            nativeSetOption(h, OPTION_TIMEOUT, timeoutMs.toLong())
        }
    }

    /**
     * F.28AL-AUTOCONNECT-BUG3-FIX: explicit-handle connection-timeout setter.
     *
     * Root cause fixed here (see F28AL_AUTOCONNECT_BUG3_AUDIT_REPORT.md, A2/A3/H2):
     * the legacy [setTimeout] guarded on this object's **private** `nativeHandle`,
     * which is never assigned a real handle when the connection is managed by
     * `ConnectionController`. That controller keeps its own handle and publishes it
     * to [externalHandle] only **after** `nativeConnectWithHub` returns — but
     * `setTimeout` must run **before** the native race, so at that moment both
     * `nativeHandle` and `externalHandle` are still `0L` and the legacy call
     * silently no-op'd. The native connection therefore kept its 30000 ms default
     * (`softether_protocol.c:962`) and ignored the user-configured per-attempt
     * timeout entirely.
     *
     * This overload takes the caller's handle explicitly, so the value is applied
     * regardless of this object's internal state. `handle == 0L` still
     * short-circuits: an invalid handle must never reach native.
     *
     * @param handle the native connection handle owned by the caller.
     * @param timeoutMs Timeout in milliseconds.
     */
    fun setTimeout(handle: Long, timeoutMs: Int) {
        if (handle != 0L) {
            nativeSetOption(handle, OPTION_TIMEOUT, timeoutMs.toLong())
        }
    }

    // Native methods
    external fun nativeCreate(): Long
    external fun nativeDestroy(handle: Long)
    external fun nativeConnect(
        handle: Long,
        host: String,
        port: Int,
        username: String,
        password: String
    ): Int
    external fun nativeConnectWithHub(
        handle: Long,
        host: String,
        port: Int,
        username: String,
        password: String,
        hubName: String,
        useTcp: Boolean,
        clientProductName: String,
        clientVersion: String,
        clientBuild: Int,
        clientOsName: String,
        clientOsVersion: String,
        clientOsProductId: String,
        clientHostName: String,
        clientIpAddress: String,
        clientPort: Int,
        serverHostName: String,
        serverIpAddress: String,
        serverPort: Int,
        expectedPeerFingerprint: String
    ): Int
    external fun nativeDisconnect(handle: Long)
    external fun nativeGetState(handle: Long): Int
    external fun nativeSend(handle: Long, data: ByteArray, length: Int): Int
    external fun nativeSendSlice(handle: Long, data: ByteArray, offset: Int, length: Int): Int
    external fun nativeGetStats(handle: Long): LongArray?
    external fun nativeReceive(handle: Long, buffer: ByteArray, maxLength: Int): Int
    external fun nativeReceiveBatch(handle: Long, buffer: ByteArray, maxLength: Int, lengths: IntArray, maxPackets: Int, eventOut: IntArray): Int
    external fun nativeSetOption(handle: Long, option: Int, value: Long)
    external fun nativeGetSocketFd(handle: Long): Int
    external fun nativeGetRudpSocketFd(handle: Long): Int
    external fun nativeGetNatTUdpSocketFd(handle: Long): Int
    external fun nativeDoDhcp(handle: Long): IntArray?
    external fun nativeSetAuthType(handle: Long, authType: Int)
    external fun nativeSetMaxConnection(handle: Long, maxConnections: Int)
    external fun nativeSetHalfConnection(handle: Long, halfConnection: Boolean)
    external fun nativeGetNumConnections(handle: Long): Int
    external fun nativeGetAllSocketFds(handle: Long): IntArray?
    external fun nativeSetSocketProtector(handle: Long, protector: Any?): Boolean
    external fun nativeForceCloseSocket(handle: Long)
    external fun nativeGetClientMac(handle: Long): ByteArray?
    external fun nativeSetClientMac(handle: Long, mac: ByteArray)
    external fun nativeSendRaw(handle: Long, data: ByteArray, length: Int): Int
    external fun nativeGetPeerFingerprint(handle: Long): ByteArray?

    /**
     * This session's virtual MAC address (6 bytes), or null if the handle is invalid.
     */
    fun getClientMac(handle: Long = nativeHandle): ByteArray? = nativeGetClientMac(handle)

    /**
     * Set a stable client MAC (local-bridge ARP stability across reconnects).
     */
    fun setClientMac(handle: Long = nativeHandle, mac: ByteArray) = nativeSetClientMac(handle, mac)

    /**
     * Send a raw L2 Ethernet frame (no automatic Ethernet-header wrapping).
     * Benchmark/diagnostics use only.
     */
    fun sendRaw(handle: Long = nativeHandle, frame: ByteArray): Int =
        nativeSendRaw(handle, frame, frame.size)

    /**
     * SEC-01 (TOFU fingerprint pinning): the SHA-256 fingerprint of the certificate the
     * peer presented on this connection's completed TLS handshake, as 64 lowercase hex
     * characters.
     *
     * @param handle the native connection handle owned by the caller. The controller-managed
     *   connect path must pass its own handle explicitly, since this object's private
     *   `nativeHandle` is 0 there (same reason as [setTimeout]).
     * @return 64-char lowercase hex, or null when the handle is invalid, the TLS handshake has
     *   not completed, or the native extraction failed.
     */
    fun getPeerFingerprint(handle: Long = nativeHandle): String? {
        if (handle == 0L) return null
        val bytes = nativeGetPeerFingerprint(handle) ?: return null
        if (bytes.size != 32) return null
        return ServerFingerprint.toHex(bytes)
    }

    /**
     * Perform DHCP over SoftEther tunnel to get IP configuration
     * @param handle Native connection handle (from ConnectionController)
     * @return DhcpResult or null on failure
     */
    fun doDhcp(handle: Long = nativeHandle): DhcpResult? {
        if (handle == 0L) return null
        val arr = nativeDoDhcp(handle) ?: return null
        if (arr.size < 7 || arr[0] == 0) return null
        return DhcpResult(
            assignedIp = intToIpString(arr[1]),
            subnetMask = intToIpString(arr[2]),
            gateway = intToIpString(arr[3]),
            dnsServer = intToIpString(arr[4]),
            dnsServer2 = intToIpString(arr[5]),
            leaseTime = arr[6],
            prefixLength = subnetMaskToPrefix(arr[2])
        )
    }

    companion object {
        // Option types for nativeSetOption
        const val OPTION_TIMEOUT = 1
        const val OPTION_UDP_PORT = 4
        const val OPTION_UDP_ONLY = 5

        private fun intToIpString(ip: Int): String {
            return "${(ip ushr 24) and 0xFF}.${(ip ushr 16) and 0xFF}.${(ip ushr 8) and 0xFF}.${ip and 0xFF}"
        }

        private fun subnetMaskToPrefix(mask: Int): Int {
            var m = mask
            var prefix = 0
            for (i in 31 downTo 0) {
                if ((m and (1 shl i)) != 0) prefix++ else break
            }
            return prefix
        }
    }
}

/**
 * DHCP result from SoftEther tunnel
 */
data class DhcpResult(
    val assignedIp: String,
    val subnetMask: String,
    val gateway: String,
    val dnsServer: String,
    val dnsServer2: String,
    val leaseTime: Int,
    val prefixLength: Int
)

/**
 * Permanent native traffic/health counters (Phase 13G).
 *
 * @param rudpDataSuspended true = data currently routed via TCP while RUDP re-probes
 */
data class NativeStats(
    val txPackets: Long,
    val txBytes: Long,
    val rxPackets: Long,
    val rxBytes: Long,
    val rxSkippedBlocks: Long,
    val rudpOverflowCount: Long,
    val rudpRxPackets: Long,
    val rudpTickGaps: Long,
    val rudpDataSuspended: Boolean
)
