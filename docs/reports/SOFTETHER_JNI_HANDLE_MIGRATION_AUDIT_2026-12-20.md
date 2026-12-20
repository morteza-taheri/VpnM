# SoftEther JNI Handle Migration Audit — 2026-12-20

## Scope and provenance
Repository: `morteza-taheri/VpnM`  
Branch: `feature/softether-native-engine`  
Audited head: `48a538bca22f04a0d686a26c437b317364dc4c07`  
JNI source blob: `18763e68bae9c17cf7bd38fa8252b536054a8eff`

This is a source inventory and migration design note. It does **not** claim that JNI has been migrated. The native handle registry is present in the CMake source list, but this JNI file still uses raw pointer handles.

## CI checkpoint
GitHub Actions run [50653771736](https://github.com/morteza-taheri/VpnM/actions/runs/50653771736), Android CI run 3400, is associated with the audited head. At audit time its status was `pending`, with no conclusion. Android CI is therefore **not yet verified**.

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

## Critical implementation details

### Opaque tokens
After migration, no JNI method may cast a Java `jlong` to `softether_connection_t*`. Convert only to `se_handle_token_t`, then obtain a lease with `se_handle_acquire`.

### Close sequencing
The close interrupt callback calls `softether_force_close_socket(conn)`; the destroy callback calls `softether_destroy(conn)`. The registry sets CLOSING, rejects new NORMAL pins, invokes interrupt, transitions to DRAINING, waits for admitted leases, then destroys once. A failed close must not trigger an independent destroy/free.

### Socket protector synchronization
Pinning protects the connection from destruction during `nativeSetSocketProtector`, but does not serialize two setters or an upcall observing a replaced protector. Define per-connection protector ownership and synchronization before migrating this entrypoint. The registry lock does not protect fields inside the connection.

### JNI cleanup discipline
Every successful acquire must have exactly one release, including failures from `GetStringUTFChars`, `GetByteArrayElements`, `NewIntArray`, and `NewByteArray`, state-check early returns, and exception paths. Prefer one cleanup label per function or audited helpers; avoid early returns that bypass release.

### Interrupt race and FD snapshots
The registry allows INTERRUPT pins in LIVE/CLOSING and rejects them in DRAINING. `nativeForceCloseSocket` should fail harmlessly if pin acquisition fails. FD getters return snapshots; a registry pin protects obtaining the descriptor but does not extend descriptor lifetime after JNI returns. A separate socket ownership contract remains necessary.

### Lease caveat
A lease is a single-owner stack object. Do not copy it, store it beyond the JNI call, or release it twice. A future hardening step could add unique lease IDs if API misuse becomes a concern.

## Recommended migration order
1. Add typed token conversion and helper functions; include the registry header.
2. Migrate create/destroy/force-close and add focused JNI tests.
3. Migrate short accessors and setters.
4. Migrate send/receive/batch with cleanup-path tests.
5. Migrate blocking connect calls after close interruption/drain is tested.
6. Migrate socket protector only after its replacement/upcall synchronization contract is settled.
7. Re-enumerate the source and assert zero raw pointer casts from JNI handles.
8. Run host sanitizer tests, Android CI for supported ABIs, then Redmi Note 10 device regression. Do not merge to `main` before these gates pass.

## Current verdict
**Registry implementation exists; JNI migration remains NOT STARTED.** This 27-entrypoint inventory is the migration checklist. CI run 50653771736 was pending at audit time. No Android build or physical-device result is claimed.
