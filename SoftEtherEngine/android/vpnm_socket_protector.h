#ifndef VPNM_SOCKET_PROTECTOR_H
#define VPNM_SOCKET_PROTECTOR_H

/*
 * VpnM-owned, platform-neutral callback gate for outbound sockets created by
 * the official Cedar/Mayaqua core.
 *
 * Contract:
 * - Install exactly one callback before starting any native worker.
 * - The callback must protect AND bind the same descriptor to the selected
 *   physical Android Network before returning success.
 * - Return 0 only on complete success. Any other result is fail-closed.
 * - Clear the callback only after stopping admission of new native work.
 *   Clear waits until every callback already in flight has returned.
 * - Never call Clear from inside the callback itself (it would wait on itself).
 * - The callback/context remain owned by the caller until Clear returns.
 *
 * This API deliberately contains no JNI types. JNI attachment and Java global
 * reference ownership belong to the Android adapter layered above this gate.
 */

#ifdef __cplusplus
extern "C" {
#endif

typedef int (*VpnMSocketProtectCallback)(void *context, int socket_fd);

/* Returns 0 when installed, -1 for invalid arguments or an occupied gate. */
int VpnMInstallSocketProtectCallback(VpnMSocketProtectCallback callback,
                                     void *context);

/*
 * Stops new callback admission and waits for all in-flight callbacks.
 * Safe to call when no callback is installed. Must not be called by the
 * callback thread itself.
 */
int VpnMClearSocketProtectCallback(void); /* 0 = cleared; -1 = retain context */

/*
 * Returns 0 only when a registered callback successfully protects/binds fd.
 * Returns -1 if no callback is installed, shutdown is in progress, or the
 * callback reports any failure.
 */
int VpnMProtectOutboundSocket(int socket_fd);

#ifdef __cplusplus
}
#endif

#endif /* VPNM_SOCKET_PROTECTOR_H */
