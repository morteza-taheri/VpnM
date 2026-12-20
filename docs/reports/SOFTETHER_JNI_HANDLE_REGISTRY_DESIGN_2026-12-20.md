# SoftEther JNI Handle Registry — Design and Entry-Point Contract

Date: 2026-12-20  
Branch: `feature/softether-native-engine`  
Status: **Design specification only — not implemented**

## 1. Scope and evidence

This document defines the next safety boundary for the Android SoftEther JNI engine. It follows the handle-lifetime audit and is deliberately limited to the JNI/native lifetime contract. It does not claim that a use-after-free has already been reproduced.

Audited source snapshot:

- `SoftEtherClient/src/main/cpp/jni/softether_jni.c` — blob `18763e68bae9c17cf7bd38fa8252b536054a8eff`
- `SoftEtherClient/src/main/java/vn/unlimit/softether/client/SoftEtherClient.kt` — blob `9f791329b458da7dc67ca2db91ffe650e5a0eb44`
- `SoftEtherClient/src/main/java/vn/unlimit/softether/NativeLifetimeRegistry.kt` — blob `56fccf6bd5dd1a67770502ce8b000772d744cde0`
- `SoftEtherClient/src/main/java/vn/unlimit/softether/NativeLifetimeRegistryOfficialProcessLease.kt` — blob `3b67add206e9185bc303223d973f48701855ec79`
- `SoftEtherClient/src/main/java/vn/unlimit/softether/controller/NativeAttemptCoordinator.kt` — blob `dd4927ffd496a8ec283f4e88b62cf20bb7f72aac`
- `SoftEtherClient/src/main/java/vn/unlimit/softether/SoftEtherVpnService.kt` — blob `bed6ccc6b6259f871f078cbdc8799cd9c3558856`

The JNI translation unit contains 27 exported entry points. `nativeCreate` creates a `softether_connection_t*`; the other 26 exported entry points currently convert the supplied `jlong` to a raw `softether_connection_t*`. A zero-handle check is not a lifetime check: a stale non-zero pointer remains unsafe.

## 2. Required handle representation

Replace the externally visible raw pointer with an opaque 64-bit token:

- low 32 bits: slot index plus one (zero remains invalid);
- high 32 bits: slot generation;
- generation zero is invalid; increment generation whenever a slot is retired and skip zero on wrap;
- the registry slot, not the token, owns the native pointer;
- never dereference a caller-provided token before registry lookup and generation validation.

A registry slot should contain at least:

- native connection pointer;
- generation;
- lifecycle state;
- active-call count;
- synchronization primitive for state/count transitions;
- optional diagnostic connection ID (not used as a security token).

The registry must not hold its global mutex while executing SoftEther functions. Acquire/release should pin the slot under the registry lock, then execute native work without that lock, then unpin.

## 3. Lifecycle state machine

Use four explicit states:

1. **LIVE** — normal operations and interrupt operations may acquire a pin.
2. **CLOSING** — ordinary operations are rejected; only the narrowly defined interrupt operation may acquire a pin.
3. **DRAINING** — no new external pins of any kind are admitted; the destroy owner waits for all already-pinned calls to leave.
4. **DESTROYED** — pointer cleared, slot retired, generation advanced.

Required close order:

1. Atomically transition LIVE → CLOSING and claim the single destroy owner.
2. Keep a destroy-owner pin (or equivalent registry-owned lifetime reference).
3. Issue the native socket interruption/shutdown while the pointer is still protected. Do not free the connection here.
4. Transition CLOSING → DRAINING, closing the interrupt-admission gate.
5. Wait until all external active calls have released their pins.
6. Release the destroy-owner pin only after no further native access by the closer is possible.
7. Call `softether_destroy(conn)` exactly once; this function remains responsible for its own worker/thread shutdown.
8. Clear the pointer, advance generation, and publish DESTROYED.

The wait must use a condition variable or equivalent predicate loop. Never wait while holding a lock required by an operation to finish. A timeout may change UI/reporting state, but **must not** free the pointer, decrement active-call count, retire the slot, or admit a replacement connection while calls remain active.

A second destroy request must be idempotently rejected or join the existing close result; it must never become a second destructor.

## 4. JNI entry-point classification

Every exported method must use the registry. There must be no remaining direct cast from arbitrary `jlong` to `softether_connection_t*`.

| JNI entry point | Access class | Required behavior |
|---|---|---|
| `nativeCreate` | CREATE | Call `softether_create`; register pointer; return token, not address. If registration fails, destroy the just-created connection and return zero. |
| `nativeDestroy` | DESTROY | Validate token, claim single close owner, interrupt, drain, destroy, retire generation. |
| `nativeSetSocketProtector` | NORMAL_MUTATION | Acquire LIVE pin for the entire mutation and all accesses to `conn` / protector context. |
| `nativeConnect` | NORMAL_LONG | Acquire LIVE pin for the complete native connect call, including all cleanup paths. |
| `nativeConnectWithHub` | NORMAL_LONG | Same as Connect; preserve the existing native connect serialization. |
| `nativeSetAuthType` | NORMAL_MUTATION | Pin for the complete setter call. |
| `nativeDisconnect` | NORMAL_LONG | Pin across state inspection and disconnect call. |
| `nativeGetState` | NORMAL_READ | Pin across state read. Invalid/stale token returns the documented disconnected/error sentinel. |
| `nativeSend` | NORMAL_IO | Pin through the native send and JNI array release path. |
| `nativeSendSlice` | NORMAL_IO | Pin through the native send and JNI array release path. |
| `nativeReceive` | NORMAL_IO | Pin through receive and JNI array release path. |
| `nativeGetSocketFd` | NORMAL_READ | Pin while obtaining the descriptor. Document that the returned fd is a snapshot and may be closed after return. |
| `nativeReceiveBatch` | NORMAL_IO | Pin for the complete batch operation and all JNI array accesses. |
| `nativeSetMaxConnection` | NORMAL_MUTATION | Pin for setter call. |
| `nativeSetHalfConnection` | NORMAL_MUTATION | Pin for setter call. |
| `nativeGetNumConnections` | NORMAL_READ | Pin for read. |
| `nativeGetAllSocketFds` | NORMAL_READ | Pin while snapshotting descriptors; returned descriptors are not lifetime-pinned after JNI returns. |
| `nativeGetStats` | NORMAL_READ | Pin for the complete stats snapshot. |
| `nativeGetRudpSocketFd` | NORMAL_READ | Pin while reading descriptor; returned fd is a snapshot. |
| `nativeGetNatTUdpSocketFd` | NORMAL_READ | Pin while reading descriptor; returned fd is a snapshot. |
| `nativeSetOption` | NORMAL_MUTATION | Pin for the complete option update. |
| `nativeDoDhcp` | NORMAL_IO | Pin through DHCP operation and result extraction. |
| `nativeForceCloseSocket` | INTERRUPT_ONLY | May acquire only in LIVE or CLOSING; must pin while calling the shutdown-only primitive; must never free or retire the connection. Reject in DRAINING/DESTROYED. |
| `nativeSetClientMac` | NORMAL_MUTATION | Pin through setter and JNI array release. |
| `nativeGetClientMac` | NORMAL_READ | Pin through read and JNI array creation. |
| `nativeSendRaw` | NORMAL_IO | Pin through send and JNI array release. |
| `nativeGetPeerFingerprint` | NORMAL_READ | Pin the connection for the entire SSL-context lookup and fingerprint extraction. The existing SSL lifetime lock remains necessary but does not replace the connection pin. |

All JNI paths must release their pin on every return path, including failed JNI allocations, failed UTF conversions, pending Java exceptions, invalid array bounds, and native errors. Use a single cleanup label or a small scoped helper pattern in C to make missed releases auditable.

## 5. Force-close contract and close race

`nativeForceCloseSocket` is not a special bypass around lifetime protection. It is an interrupt-class operation:

- it may run while LIVE or during the interruptible CLOSING window;
- it must acquire a registry pin before obtaining the pointer;
- it only interrupts/shuts down the relevant socket(s);
- it must not call `softether_destroy`, free the connection, clear registry state, or release another operation's pin;
- once DRAINING begins, it must be rejected.

The destroy owner should itself perform the required shutdown while holding its internal lifetime reference. This avoids depending on an external Kotlin caller winning a race to invoke ForceClose.

## 6. Kotlin integration contract

The JNI token remains a `Long` at the Kotlin boundary, but is no longer a pointer value.

- `SoftEtherClient.nativeHandle` and `externalHandle` must carry the token only.
- Publish the token only after registry insertion succeeds.
- Clear Kotlin-visible token fields before requesting teardown so new wrapper calls stop at the Kotlin boundary; this is a convenience guard, not the native safety mechanism.
- All Kotlin wrapper paths, including legacy/direct native method calls, must pass the token and rely on native registry validation.
- Keep the existing official strict process lease. It prevents legacy timeout recovery from reclaiming an official process owner, but it does not pin each JNI call.
- Do not use the legacy 30 s / 90 s admission timeout as evidence that native work stopped. A timed-out UI attempt must remain quarantined until actual native teardown is confirmed or the process is restarted.
- Keep and join the receive/TUN jobs where feasible, but native per-call pinning remains mandatory because send, stats, descriptor, DHCP, and callback paths can overlap teardown independently.

## 7. Socket descriptor caveat

A descriptor returned to Kotlin is not protected after the JNI getter releases its pin. The caller must not assume that a returned fd remains valid across teardown. If Kotlin needs a descriptor for an operation that can race teardown, the design must either:

- perform that operation through a JNI method that holds a registry pin for its duration; or
- introduce an explicit descriptor lease with a separately specified close/release contract.

Do not treat a bare integer fd as a connection lifetime reference.

## 8. Required tests before integration

### Registry unit tests

- token zero rejected;
- unknown slot rejected;
- stale generation rejected after slot reuse;
- duplicate destroy has exactly one winner;
- normal acquire succeeds only in LIVE;
- normal acquire is rejected immediately after LIVE → CLOSING;
- interrupt acquire succeeds in CLOSING but fails in DRAINING;
- active count increments exactly once per successful acquire;
- every release decrements exactly once; underflow is impossible;
- DRAINING waits for active calls and wakes when the final call exits;
- timeout does not force-release an active pin or retire the pointer;
- generation changes on retirement, preventing ABA after slot reuse;
- registration allocation failure destroys the unregistered native object exactly once.

### Deterministic concurrency tests

Use barriers/latches, not sleeps, to force these interleavings:

1. Send acquires pin → Destroy starts → Send completes → Destroy proceeds.
2. ReceiveBatch acquires pin → Destroy starts and interrupts socket → ReceiveBatch exits → Destroy proceeds.
3. GetStats/GetPeerFingerprint acquires pin → Destroy starts → read completes safely.
4. ForceClose races Destroy during CLOSING; both have valid pins and only Destroy frees.
5. A normal call attempts entry after CLOSING; it is rejected without touching the pointer.
6. A call attempts entry after DRAINING; it is rejected.
7. Two Destroy calls race; exactly one invokes `softether_destroy`.
8. Old token is reused after slot retirement; stale token cannot access the new connection.
9. JNI conversion/allocation failure after acquire still releases the pin.
10. A descriptor snapshot is invalidated by teardown; Kotlin code must handle EBADF/failure and must not infer ownership.

### Native stress / sanitizer tests

- repeat create → connect/loopback → concurrent send/receive/stats → destroy for at least 10,000 iterations on host test builds;
- ThreadSanitizer for registry state/count and test fakes;
- AddressSanitizer for stale token, duplicate destroy, and use-after-free paths;
- run Android ABI builds and instrumented lifecycle tests after host tests pass.

Acceptance criteria: zero stale-token dereferences, zero active-count underflow, exactly one destructor per registered connection, no new normal operation admitted after CLOSING, and no pointer free until all admitted calls have exited.

## 9. Non-goals and preserved behavior

- Do not replace Cedar/SoftEther internal locks with the registry.
- Do not hold the registry lock around network I/O or a blocking SoftEther call.
- Do not change protocol behavior, TLS identity, certificate verification, MTU, RUDP, or packet framing in this work.
- Do not merge this work to `main` until host tests, Android builds, instrumentation, and physical-device regression pass.

## 10. Implementation status (updated 2026-12-20)

The first standalone C registry component has now been added:

- API: `SoftEtherClient/src/main/cpp/softether-core/include/native_handle_registry.h`
- Implementation: `SoftEtherClient/src/main/cpp/softether-core/src/lifecycle/native_handle_registry.c`
- Host test: `SoftEtherClient/src/main/cpp/test/native_handle_registry_host_test.c`
- CMake includes the implementation in `SOFTETHER_SOURCES`, so both the production native library and the test native library compile the same registry component.

The component currently provides:
- opaque 64-bit slot/generation tokens;
- a fixed 256-slot registry;
- LIVE / CLOSING / DRAINING / FREE internal states;
- normal and interrupt-class pins;
- active-call accounting and condition-variable drain;
- one close owner, one destructor callback, and generation retirement;
- no timeout-based forced release.

**Important boundary:** JNI still passes raw pointers and has not yet been migrated to these tokens. The registry is compiled but not wired into JNI entry points. This is intentionally an intermediate, non-behavioral stage.

Host validation performed against the standalone C component:
- GCC C11 compile with `-Wall -Wextra -Werror -pthread`;
- AddressSanitizer + UndefinedBehaviorSanitizer: PASS;
- ThreadSanitizer: PASS;
- 5 deterministic tests, including stale-generation rejection, active-call drain, duplicate-close ownership, invalid-token/table-capacity handling, and 10,000 register/acquire/release/close cycles.

Not yet performed: Android ABI/CMake build, Android instrumentation, JNI integration tests, or physical-device tests. The host harness tests the registry in isolation; it does not prove that the JNI call sites use it correctly.
