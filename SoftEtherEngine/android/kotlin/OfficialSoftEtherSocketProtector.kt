package vn.unlimit.softether.engine

import android.app.Service
import androidx.annotation.Keep

/**
 * VpnM-owned bridge for the official Cedar/Mayaqua outbound socket protector.
 *
 * This wrapper is intentionally isolated from the production SoftEtherClient
 * module until the official engine's session lifecycle is implemented.
 *
 * The supplied Service must expose:
 *   @Keep fun protectAndBindSocket(fd: Int): Boolean
 *
 * Lifecycle contract:
 * 1. Call install(service) before starting any Cedar/Mayaqua worker.
 * 2. Stop the native session and join every worker that may create sockets.
 * 3. Only then call clearAfterNativeWorkersStopped().
 *
 * clearAfterNativeWorkersStopped() waits for callbacks already in Java to
 * return. It cannot stop native workers itself. Do not call it from a socket
 * protection callback or while native socket creation can still be initiated.
 */
@Keep
class OfficialSoftEtherSocketProtector {

    /**
     * Installs the service callback. Returns false if registration fails.
     * A second live registration is rejected.
     */
    external fun nativeInstall(service: Service): Boolean

    /**
     * Lifetime barrier; invoke only after the native session has been stopped
     * and all socket-producing Cedar/Mayaqua workers have been joined.
     */
    external fun nativeClear(): Boolean

    /** Exercises Mayaqua's patched IPv4 TCP connector against loopback only. */
    external fun nativeRunTcpLoopbackProbe(): Boolean

    /** Exercises Mayaqua's complete NewTcpPair listener/connect/accept lifecycle. */
    external fun nativeRunTcpPairProbe(): Boolean

    /** Exercises the Android JNI protection callback with an AF_INET6 TCP descriptor. */
    external fun nativeRunTcp6LoopbackProbe(): Boolean

    /** Exercises the patched ephemeral UDP4 or UDP6 constructor (port zero). */
    external fun nativeRunUdpLoopbackProbe(ipv6: Boolean): Boolean

    fun install(service: Service): Boolean = nativeInstall(service)

    fun clearAfterNativeWorkersStopped(): Boolean = nativeClear()

    fun runNativeTcpLoopbackProbe(): Boolean = nativeRunTcpLoopbackProbe()

    fun runNativeTcpPairProbe(): Boolean = nativeRunTcpPairProbe()

    fun runNativeTcp6LoopbackProbe(): Boolean = nativeRunTcp6LoopbackProbe()

    fun runNativeUdpLoopbackProbe(ipv6: Boolean): Boolean = nativeRunUdpLoopbackProbe(ipv6)
}
