# SoftEther JNI Handle Migration Audit — 2026-12-20

## Scope and provenance
Repository: `morteza-taheri/VpnM`  
Branch: `feature/softether-native-engine`  
Implementation commits: `f25d1b17b849f1c545102ff7cbde9d635c5fe416`, `e10d4e2985e806e0ef4f7a19ecdb6ab34837e537`, `1d6516c3b09c567807d5fdf334defc7ca1a1a62e`; protector test commits: `d2497f77ab6fc4b0facd96ff20082f1084375fe2`, `e4d59e590d5a95386d6e62c36cc72efdaac05565`, `5140f26f1d94fac241ae186db1220603eba737c8`, `7bdf405b81f29ebd8f80ea64d7ecff8d41197256`, `8849ad50526cc85ad85d429800c9e6c43756958b`, `071294236030b6a7d1b08fcef2109cc7393199a1`  
JNI source blob after protector hardening: `85ee0b84a8eba87fb61b7ad8ef1bfe3695fdd8d7`

This report records the JNI handle migration. All 27 JNI exports now use the opaque registry token contract; 24 normal entrypoints acquire a NORMAL lease, `nativeForceCloseSocket` acquires an INTERRUPT lease, `nativeDestroy` closes through the registry, and `nativeCreate` registers the object. A static source scan found zero direct casts of the incoming Java handle to `softether_connection_t*`.

## CI checkpoint
Android CI run 3419 for N-17 test commit `071294236030b6a7d1b08fcef2109cc7393199a1` was cancelled before jobs became available. Run 3413 remains `in_progress` but targets the earlier pre-N-17 commit `374600fa415bb9b683dd371a7f0f4c0a7c622eb2`; its pre-existing isolated socket-protector lifecycle script passed, but it does not build the new N-17 additions. Run 3420 ([50655693416](https://github.com/morteza-taheri/VpnM/actions/runs/50655693416)) was subsequently cancelled before jobs became available. The report-only follow-up triggered run 3421, which is `pending` with no jobs exposed at the latest check; it targets the current branch tree. Android CI is therefore **not yet verified**.

## JNI entrypoint inventory
The refreshed `softether_jni.c` contains 27 Java-native entrypoints (28 `JNIEXPORT` declarations including `JNI_OnLoad`) and zero direct casts of the incoming Java handle to `softether_connection_t*`:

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
**Source hardening implemented in commits `e10d4e2` and `1d6516c`:** core registration now takes the recursive `connect_mutex`, accepts changes only in `STATE_DISCONNECTED`, and rejects late updates. JNI holds the same mutex across context allocation, global-reference replacement, and core registration, serializing concurrent setters with connect start. A failed `NewGlobalRef` now frees a newly allocated protector context instead of leaking it. The JNI close destructor no longer clears callback fields before joining the additional-connect worker; it keeps the protector context alive through `softether_destroy()`, then releases the global reference/context after the worker has finished. This removes the identified unsynchronized field-write window and closes the confirmed allocation leak. Native concurrency coverage was added in N-17: N-17-A blocks a setter behind `connect_mutex`, changes state to CONNECTING, then expects rejection; N-17-B races two setters and verifies callback/context remain a matched pair; N-17-C holds a callback in a worker and verifies `softether_destroy()` cannot return before that worker is released and joined. The Android instrumentation bridge exposes this as test 42. JVM source-shape tests T-PROTECT-08/T-PROTECT-09 now assert JNI/core lock ordering and post-join context release. T-PROTECT-05 was corrected to match the safe ordering: do not clear callback fields before joining the worker; release the Java global reference only after core destroy returns. These tests are implemented but have not yet been executed in CI or on-device.

### JNI cleanup discipline
Every successful acquire is stored in a stack lease with a Clang cleanup attribute, so ordinary C returns release the lease. Acquisitions were moved to the beginning of each normal entrypoint, before JNI string/array pinning, so invalid/closing handles do not leak JNI resources. The release helper logs registry release failures. This depends on the Android Clang toolchain supporting `__attribute__((cleanup))`; CI must verify the actual NDK build.

### Interrupt race and FD snapshots
The registry allows INTERRUPT pins in LIVE/CLOSING and rejects them in DRAINING. `nativeForceCloseSocket` should fail harmlessly if pin acquisition fails. FD getters return snapshots; a registry pin protects obtaining the descriptor but does not extend descriptor lifetime after JNI returns. A separate socket ownership contract remains necessary.

### Lease caveat
A lease is a single-owner stack object. Do not copy it, store it beyond the JNI call, or release it twice. A future hardening step could add unique lease IDs if API misuse becomes a concern.

## Validation and remaining work
1. Static source scan: 27 Java-native entrypoints (plus `JNI_OnLoad`), 24 NORMAL leases, one INTERRUPT lease, registry-backed create/destroy, and zero direct incoming-handle pointer casts — PASS.
2. Existing registry host tests with ASAN/UBSAN and TSAN previously passed; rerun them against the unchanged registry implementation as part of final validation.
3. New N-17 native race tests and T-PROTECT-05/08/09 source-shape tests are committed; execution awaits the queued Android CI run 3421. Runs 3419 and 3420 were cancelled before starting.
4. Add/execute JNI-level instrumentation for stale token, duplicate destroy, invalid token, and blocked connect versus destroy; N-17 does not replace these registry tests.
5. Separately define FD snapshot lifetime semantics.
6. Run Redmi Note 10 device regression after CI. Do not merge to `main` before these gates pass.

## Current verdict
**JNI handle migration is implemented in source but not yet Android-build/device-verified.** The registry now owns connection pointers and all JNI methods use registry tokens/leases. Remaining known work: execute N-17 and JNI instrumentation, obtain Android CI result, define FD snapshot lifetime contract, and complete physical-device regression. No Android build or physical-device result is claimed.
