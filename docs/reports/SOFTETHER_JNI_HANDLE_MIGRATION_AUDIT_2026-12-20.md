# SoftEther JNI Handle Migration Audit — 2026-12-20

## Scope and provenance
Repository: `morteza-taheri/VpnM`  
Branch: `feature/softether-native-engine`  
Implementation commit: `f25d1b17b849f1c545102ff7cbde9d635c5fe416`  
JNI source blob after migration: `4ef80db14a25f312cb5337484fd9f1a3fd7e286f`

This report records the JNI handle migration. All 27 JNI exports now use the opaque registry token contract; 24 normal entrypoints acquire a NORMAL lease, `nativeForceCloseSocket` acquires an INTERRUPT lease, `nativeDestroy` closes through the registry, and `nativeCreate` registers the object. A static source scan found zero direct casts of the incoming Java handle to `softether_connection_t*`.

## CI checkpoint
GitHub Actions run [50654616184](https://github.com/morteza-taheri/VpnM/actions/runs/50654616184), Android CI run 3407, is associated with implementation commit `f25d1b17b849f1c545102ff7cbde9d635c5fe416`. At the time this report was updated its status was `pending`, with no conclusion. Android CI is therefore **not yet verified**.

## JNI entrypoint inventory
The refreshed `softether_jni.c` contains 27 JNI exports and 26 direct `(softether_connection_t*)handle` casts:

1. `nativeCreate` — register pointer and return opaque token; destroy locally if registration fails.
2. `nativeDestroy` — registry close; interrupt via `softether_force_close_socket`, destructor via `softether_destroy`.
3. `nativeSetSocketProtector` — NORMAL pin; separately serialize protector replacement and upcall lifetime.
4. `nativeConnect` — NORMAL pin held for full blocking call.
5. `nativeConnectWithHub` — NORMAL pin held for full blocking call.
6. `nativeSetAuthType` — NORMAL pin.
7. `nativeDisconnect` — NORMAL pin through state read and disconnect.
8. `nativeGetState` — NORMAL pin through state snapshot.
9. `nativeSend` — NORMAL pin through send and JNI buffer release.
10. `nativeSendSlice` — NORMAL pin through send and JNI buffer release.
11. `nativeReceive` — NORMAL pin through receive.
12. `nativeGetSocketFd` — NORMAL pin for FD snapshot only.
13. `nativeReceiveBatch` — NORMAL pin through batch receive.
14. `nativeSetMaxConnection` — NORMAL pin.
15. `nativeSetHalfConnection` — NORMAL pin.
16. `nativeGetNumConnections` — NORMAL pin.
17. `nativeGetAllSocketFds` — NORMAL pin for FD snapshot only.
18. `nativeGetStats` — NORMAL pin through snapshot creation.
19. `nativeGetRudpSocketFd` — NORMAL pin for FD snapshot only.
20. `nativeGetNatTUdpSocketFd` — NORMAL pin for FD snapshot only.
21. `nativeSetOption` — NORMAL pin before any field access.
22. `nativeDoDhcp` — NORMAL pin through DHCP and ARP resolution; release on every allocation/return path.
23. `nativeForceCloseSocket` — INTERRUPT pin; never destroys the object.
24. `nativeSetClientMac` — NORMAL pin.
25. `nativeGetClientMac` — NORMAL pin through array copy.
26. `nativeSendRaw` — NORMAL pin through send and JNI buffer release.
27. `nativeGetPeerFingerprint` — NORMAL pin in addition to existing SSL lifetime read lock.

## Implementation details and remaining risks

### Opaque tokens
After migration, no JNI method may cast a Java `jlong` to `softether_connection_t*`. Convert only to `se_handle_token_t`, then obtain a lease with `se_handle_acquire`.

### Close sequencing
The close interrupt callback calls `softether_force_close_socket(conn)`; the destroy callback calls `softether_destroy(conn)`. The registry sets CLOSING, rejects new NORMAL pins, invokes interrupt, transitions to DRAINING, waits for admitted leases, then destroys once. A failed close must not trigger an independent destroy/free.

### Socket protector synchronization
The entrypoint now holds a NORMAL lease, protecting the connection from destruction during the setter. However, `softether_set_socket_protector()` is currently a plain assignment and the `protect_socket_fn` / `protect_socket_ctx` fields are documented as written before connect. Concurrent setter calls or a setter racing with the additional-connect thread are not independently serialized by the registry. The expected production call order is registration before connect; this still needs an explicit native-side synchronization contract and focused race test.

### JNI cleanup discipline
Every successful acquire is stored in a stack lease with a Clang cleanup attribute, so ordinary C returns release the lease. Acquisitions were moved to the beginning of each normal entrypoint, before JNI string/array pinning, so invalid/closing handles do not leak JNI resources. The release helper logs registry release failures. This depends on the Android Clang toolchain supporting `__attribute__((cleanup))`; CI must verify the actual NDK build.

### Interrupt race and FD snapshots
The registry allows INTERRUPT pins in LIVE/CLOSING and rejects them in DRAINING. `nativeForceCloseSocket` should fail harmlessly if pin acquisition fails. FD getters return snapshots; a registry pin protects obtaining the descriptor but does not extend descriptor lifetime after JNI returns. A separate socket ownership contract remains necessary.

### Lease caveat
A lease is a single-owner stack object. Do not copy it, store it beyond the JNI call, or release it twice. A future hardening step could add unique lease IDs if API misuse becomes a concern.

## Validation and remaining work
1. Static source scan: 27 JNI exports, 24 NORMAL leases, one INTERRUPT lease, registry-backed create/destroy, and zero direct incoming-handle pointer casts — PASS.
2. Existing registry host tests with ASAN/UBSAN and TSAN previously passed; rerun them against the unchanged registry implementation as part of final validation.
3. Android CI run 50654616184 is pending; no Android ABI build result is claimed yet.
4. Add/execute JNI-level instrumentation for stale token, duplicate destroy, invalid token, and blocked connect versus destroy.
5. Resolve and test socket-protector registration/upcall synchronization and FD snapshot lifetime semantics.
6. Run Redmi Note 10 device regression after CI. Do not merge to `main` before these gates pass.

## Current verdict
**JNI handle migration is implemented in source but not yet Android-build/device-verified.** The registry now owns connection pointers and all JNI methods use registry tokens/leases. Remaining known work: socket-protector race hardening, JNI instrumentation, Android CI, and physical-device regression. No Android build or physical-device result is claimed.
