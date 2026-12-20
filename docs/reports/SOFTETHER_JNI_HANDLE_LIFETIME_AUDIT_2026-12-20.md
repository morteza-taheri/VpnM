# SoftEther JNI Handle & Process-Lifetime Audit

**Date:** 2026-12-20  
**Branch:** `feature/softether-native-engine`  
**Audited HEAD:** `2fce4353175def8eb84eb4c8399aac728303de8b`  
**Scope:** JNI handle representation, native entry-point lifetime, legacy/official process admission, interrupt-vs-destroy semantics.  
**Change type:** Documentation only. No production source or test code changed in this audit.

## 1. Executive summary

The current JNI boundary still exposes a raw `softether_connection_t*` as a Java `Long`. The current `softether_jni.c` contains 27 JNI exports: `nativeCreate` returns the pointer, `nativeDestroy` consumes it, and 25 other handle-taking exports cast the supplied `jlong` directly back to `softether_connection_t*`. In total, 26 handle-taking JNI exports perform the raw-pointer cast.

This is not by itself proof of a use-after-free in the normal controller flow. The Kotlin `NativeAttemptCoordinator` provides strong single-owner protection for the primary connect flow: it registers the flow before `nativeCreate`, interrupts rather than frees while connect is executing, and only allows cleanup after the flow's exit latch is observed. However, that coordinator tracks the connect flow, not every JNI operation that can be in flight.

The process-wide admission layer has two policies:
- the official-engine bridge `NativeLifetimeRegistryOfficialProcessLease` uses `tryAcquireStrict()`, which cannot be reclaimed by legacy timeout recovery;
- the legacy `SoftEtherVpnService` still calls non-strict `tryAcquire()` and can reclaim a CONNECTING lease after 30 seconds or a TEARDOWN lease after 90 seconds (subject to the registry's documented conditions).

A forced release clears the process admission lease; it does **not** itself free the old native pointer. Its safety problem is that it can admit a new attempt while the old native operation may still be executing. This can create overlapping native connection structures; it is not sufficient evidence on its own to claim a use-after-free.

## 2. Source snapshot and provenance

| File | Blob SHA at audited HEAD |
|---|---|
| `SoftEtherClient/src/main/cpp/jni/softether_jni.c` | `18763e68bae9c17cf7bd38fa8252b536054a8eff` |
| `SoftEtherClient/src/main/java/vn/unlimit/softether/NativeLifetimeRegistry.kt` | `56fccf6bd5dd1a67770502ce8b000772d744cde0` |
| `SoftEtherClient/src/main/java/vn/unlimit/softether/NativeLifetimeRegistryOfficialProcessLease.kt` | `3b67add206e9185bc303223d973f48701855ec79` |
| `SoftEtherClient/src/main/java/vn/unlimit/softether/SoftEtherVpnService.kt` | `bed6ccc6b6259f871f078cbdc8799cd9c3558856` |
| `SoftEtherClient/src/main/java/vn/unlimit/softether/controller/NativeAttemptCoordinator.kt` | `dd4927ffd496a8ec283f4e88b62cf20bb7f72aac` |
| `SoftEtherClient/src/test/java/vn/unlimit/softether/NativeLifetimeRegistryOfficialProcessLeaseTest.kt` | `55323b8d92da01f9e555f243e433b31f21d6c0c3` |

## 3. JNI handle inventory

The JNI translation unit contains 27 exports. `nativeCreate` returns a raw pointer as `jlong`; the remaining 26 exports accept a handle and cast it directly to `softether_connection_t*`.

Handle-taking exports:
- `nativeDestroy`
- `nativeSetSocketProtector`
- `nativeConnect`
- `nativeConnectWithHub`
- `nativeSetAuthType`
- `nativeDisconnect`
- `nativeGetState`
- `nativeSend`
- `nativeSendSlice`
- `nativeReceive`
- `nativeGetSocketFd`
- `nativeReceiveBatch`
- `nativeSetMaxConnection`
- `nativeSetHalfConnection`
- `nativeGetNumConnections`
- `nativeGetAllSocketFds`
- `nativeGetStats`
- `nativeGetRudpSocketFd`
- `nativeGetNatTUdpSocketFd`
- `nativeSetOption`
- `nativeDoDhcp`
- `nativeForceCloseSocket`
- `nativeSetClientMac`
- `nativeGetClientMac`
- `nativeSendRaw`
- `nativeGetPeerFingerprint`

There is no JNI-side handle table, generation token, active-call counter, or common acquire/release guard in this file. Internal per-connection mutexes protect selected data/operations, but they cannot validate that the pointer itself is still alive before a JNI entry point dereferences it.

### 3.1 Destroy path

Current `nativeDestroy`:
1. casts `handle` directly to `softether_connection_t*`;
2. calls `softether_get_state(conn)`;
3. reads `conn->protect_socket_ctx`;
4. clears the socket-protector callback;
5. calls `softether_destroy(conn)`;
6. releases the JNI socket-protector object.

The socket-protector release ordering is deliberate: the global Java reference and mutex are freed only after `softether_destroy()` has joined the additional-connect worker. That protects the callback context from that worker's lifetime. It does not provide a general pin for unrelated JNI calls that may already have captured the same connection pointer.

### 3.2 Interrupt path

`nativeForceCloseSocket` also casts the raw handle directly and calls `softether_force_close_socket(conn)`.

The C implementation sets `abort_connect`, calls `shutdown()` on the primary TCP socket, and interrupts the NAT-T UDP socket when present. Its comments explicitly state that it does **not** close the primary fd or free the connection: the connect thread still owns SSL/fd cleanup, and the normal disconnect path must close it later.

This is the correct conceptual distinction between *interrupt* and *destroy*. But the interrupt call still dereferences the raw connection pointer; therefore its safety depends on an external owner guaranteeing that the connection structure remains alive for the entire interrupt call. A future handle registry must support a narrowly scoped interrupt acquisition while closing, without permitting ordinary new work.

### 3.3 Existing internal serialization

The current protocol layer has already moved the connect lock to the shared connect implementation: `softether_connect_with_hub_nolock()` is wrapped by the public `softether_connect_with_hub()`, which owns `connect_mutex`. Its source comment says this covers `softether_connect`, direct JNI connect-with-hub, and `softether_reconnect`, and serializes them against `softether_disconnect`.

This addresses the older N-16 caller-layer asymmetry documented in the October 2026 design/verification reports. Do not re-open that old finding as an unimplemented defect without checking the current wrapper first.

That lock is per connection. It is not a process-wide handle pin and does not make arbitrary concurrent JNI calls safe against `nativeDestroy`.

## 4. Kotlin ownership: what is protected and what is not

### 4.1 Primary connect flow — protected

`NativeAttemptCoordinator` documents and implements these important rules:
- register one flow before `nativeCreate`, avoiding an unregistered in-flight connect window;
- publish the created handle to the flow;
- on teardown, interrupt the socket and wait for the connect flow to exit;
- if the wait expires, return `UNRESOLVED` without destroying the connection or releasing the process lease;
- exactly one cleanup owner destroys and then releases;
- the flow's exit latch is counted down only after its last native call.

This is a sound single-owner protocol for the tracked connect flow. It must be preserved.

### 4.2 Remaining API coverage gap

The coordinator's own contract is specifically about the native connect flow. The JNI surface also exposes send, send-slice, receive, receive-batch, statistics, state, socket-FD queries, configuration setters, DHCP, MAC, fingerprint and socket-protector calls.

The Kotlin `SoftEtherClient` wrappers often read `externalHandle`/ `nativeHandle` into a local variable and then call JNI. Setting the field to zero prevents later wrapper calls from obtaining the old handle, but it cannot revoke a handle already copied into a local variable by an in-flight call.

The normal controller path was previously observed to launch one receive-batch coroutine, but cancellation of a CoroutineScope is not proof that an already-entered JNI call has returned. The receive loop should be explicitly joined before destruction, and native lifetime protection must still cover every JNI entry point (including calls from other threads).

This is a source-level concurrency risk. It is not evidence that the standard single-receiver execution necessarily races on every disconnect.

## 5. Process-wide lease policy

### 5.1 Legacy service path

Current `SoftEtherVpnService.acquireNativeSlotOrRecover()` calls `NativeLifetimeRegistry.process.tryAcquire()`.

If the slot is held, it may call `forceReleaseStaleTeardown()` and retry. The registry's non-strict path also evaluates:
- CONNECTING soft bound: 30,000 ms;
- TEARDOWN soft bound: 90,000 ms, after the reporting deadline has expired and the other TEARDOWN preconditions are met.

The registry source explicitly says the native operation may still be running when these soft releases occur. `SoftEtherVpnService.abandonWedgedConnectingAttemptIfAny()` separately cancels the Kotlin job and clears controller/TUN ownership after the CONNECTING bound; its comment explicitly says it does not dispatch native destroy because the native operation is wedged.

**Finding:** the legacy path can recover admission/UI state without observing native completion. This can admit a replacement attempt while an old native call remains active. This is a process-lifetime policy risk, not proof that the old pointer was freed or that a UAF necessarily occurs.

### 5.2 Official-engine bridge

`NativeLifetimeRegistryOfficialProcessLease.acquire()` calls `tryAcquireStrict()`. The registry marks this lease strict, and legacy timeout recovery checks `activeStrict` and refuses to reclaim it.

The associated unit tests cover:
- a strict official lease surviving the legacy CONNECTING timeout;
- strict acquisition refusing to reclaim an old legacy owner;
- a second official owner acquiring only after confirmed teardown.

This is useful protection for an official-engine owner. It does not by itself migrate the legacy `SoftEtherVpnService` path to strict semantics. Confirm the production wiring of the official runtime before claiming that all user-visible SoftEther connections are covered by the strict lease.

## 6. Risk register

| ID | Severity | Finding | Evidence class | Required response |
|---|---|---|---|---|
| JNI-LIFE-01 | P1 / high | Raw pointer handle is dereferenced by 26 handle-taking JNI exports; no common active-call pin exists at JNI boundary. | Direct source observation | Add opaque generation-tagged handle registry and acquire/release guard to every entry point. |
| JNI-LIFE-02 | P1 / high | `nativeDestroy` can free the connection without a generic JNI active-call drain for non-connect operations. | Direct source observation + concurrency implication | Mark closing, reject new ordinary calls, wait active calls to drain, then destroy. |
| JNI-LIFE-03 | P1 / high | Legacy process lease can be soft-released after CONNECTING/TEARDOWN bounds without proof native work exited. | Direct Kotlin source observation | Use strict ownership for native lifetime; a timeout may change UI state but must not release native admission. |
| JNI-LIFE-04 | P1 / high | `nativeForceCloseSocket` is a raw-pointer interrupt path and can race destruction unless the caller pins the structure. | Direct source observation + concurrency implication | Add a special interrupt pin valid during CLOSING; never allow it to free. |
| JNI-LIFE-05 | P2 / medium | Public receive and receive-batch JNI APIs share receive state; concurrent consumers need an explicit serialization contract. | Previously observed source structure | Add native receive mutex or enforce one consumer at API boundary; test both APIs racing. |
| JNI-LIFE-06 | P2 / medium | Coroutine cancellation alone does not prove a JNI receive/send call has returned. | Kotlin lifecycle semantics + source structure | Persist receive Job, cancel and join it; keep native pinning as final safety net. |

Severity is a prioritization for engineering review, not a claim that every race has been reproduced on-device.

## 7. Recommended target design

1. **Opaque handle registry:** return a non-pointer token containing slot identity and generation. Never expose a dereferenceable native address to Kotlin.
2. **Per-entry pin:** every normal JNI method acquires a live entry, increments `active_calls`, obtains the pointer under registry protection, performs its operation, then releases the pin.
3. **Close transition:** destroy atomically changes LIVE → CLOSING, rejects new normal acquisitions, waits for `active_calls == 0`, then calls `softether_destroy()` and retires the generation.
4. **Interrupt exception:** `nativeForceCloseSocket` gets a distinct interrupt pin allowed in CLOSING while the structure remains allocated. It performs shutdown only; it never destroys or releases the registry entry.
5. **Kotlin drain:** keep the receive Job; cancel and join it before requesting native destruction. Keep connect-flow ownership and its exit latch.
6. **Strict process lease:** all production paths that own native structures must use strict admission. UI recovery can report “native operation unresolved” and request process restart where necessary, but must not make the process slot reusable solely because a timer elapsed.
7. **Receive serialization:** add a dedicated receive mutex around queue head/tail/count mutations, or make the single-consumer contract enforced and impossible to bypass from public wrappers.
8. **Diagnostics:** log handle token/generation, state transition, active-call count, close wait duration, and the exact operation preventing drain. Never log passwords or other credentials.

## 8. Required tests before implementation acceptance

- HND-01: every JNI entry rejects zero, stale, forged, and generation-mismatched handles without dereferencing them.
- HND-02: destroy races with send; destroy waits until send pin releases.
- HND-03: destroy races with receive and receive-batch; no crash, duplicate free, or use-after-free.
- HND-04: destroy races with stats/state/socket-fd queries.
- HND-05: interrupt is accepted during CLOSING, wakes a blocked connect, and does not free the structure.
- HND-06: ordinary calls are rejected after CLOSING begins.
- HND-07: two concurrent destroy calls result in exactly one native destroy.
- HND-08: stale token cannot address a new connection after slot reuse (generation/ABA test).
- HND-09: legacy CONNECTING timeout cannot admit a second native connection before the first native flow exits, after migration to strict ownership.
- HND-10: receive and receive-batch called concurrently are serialized or rejected deterministically.
- HND-11: cancellation of the Kotlin receive job is followed by observed job completion before destroy.
- HND-12: forced process death/restart recovers a permanently wedged native operation without reusing its in-process pointer.

## 9. Implementation order and boundaries

Recommended order:
1. Write and test the C handle registry independently.
2. Add registry tests for generation, pin, close, interrupt pin, and concurrent destroy.
3. Convert JNI entry points in small groups; do not leave mixed raw-pointer and registry-token semantics undocumented.
4. Add Kotlin handle owner abstraction and make the raw `Long` opaque.
5. Join the receive job and migrate legacy service admission to strict lease semantics.
6. Run native host tests, Android instrumentation tests, and physical-device connect/disconnect stress.
7. Only then consider integrating the official Cedar/Mayaqua runtime with the app-facing service.

No production changes are made by this report. Each implementation phase should be isolated, tested, and separately reviewed.

## 10. Related prior records

- `docs/reports/FIX_NATIVE_LIFETIME_SYNC_DESIGN_REPORT.md`
- `docs/reports/FIX_NATIVE_LIFETIME_SYNC_IMPL_REPORT.md`
- `docs/reports/FIX_NATIVE_LIFETIME_SYNC_VERIFY_REPORT.md`

The October 2026 reports cover RUDP context reference counting and connect/disconnect mutex ownership. This December 2026 report extends the review to the JNI handle boundary and the coexistence of legacy soft-bound and official strict process leases.
