# SoftEther Android Socket Callback / Underlay Audit

Status: source-level audit recorded; Android runtime and race acceptance pending  
VpnM branch: `feature/softether-native-engine`  
Audited VpnM HEAD: `cdfdd42bebb5eb379732424bc4b5d71eda88689a`  
Official source baseline: `SoftEtherVPN/SoftEtherVPN` commit `5be682bda753b65a24b9ee87edf336a105a9a87a`

## 1. Scope

This audit follows the outbound socket path from Mayaqua socket creation, through the VpnM C callback gate and JNI adapter, into Android's `VpnService.protect(fd)` and `Network.bindSocket(fd)`. It also examines how a validated physical-network change races with a socket being protected and bound.

This is a source review only. No Android instrumentation, physical-device run, TSAN, or native stress test was executed for this document.

## 2. Positive findings

### 2.1 JNI callback lifetime

Files:
- `SoftEtherEngine/android/vpnm_socket_protector.c`
- `SoftEtherEngine/android/vpnm_socket_protector_jni.c`
- `SoftEtherEngine/android/kotlin/OfficialSoftEtherSocketProtector.kt`

The C gate increments an in-flight counter while holding its mutex, snapshots callback/context, and invokes the callback without holding the gate mutex. Clear closes admission, waits for the in-flight count to reach zero, and only then clears callback/context.

The JNI adapter:
- obtains or attaches a `JNIEnv` for the calling native thread;
- creates a local reference from the retained global Service reference;
- invokes `protectAndBindSocket(fd)`;
- treats a Java exception as a protection failure and clears the pending exception before returning to native code;
- deletes the local reference and detaches only threads it attached itself;
- deletes the global reference only after the C gate has drained callbacks.

This is a coherent ownership chain, provided the documented precondition is enforced: native socket-producing workers must be stopped and joined before `nativeClear()`.

### 2.2 Fail-closed behavior

The C gate rejects sockets if no callback is installed, shutdown is in progress, or the callback returns failure. The JNI adapter maps Java exceptions and false returns to failure. The Android-side API therefore has no intentional unprotected fallback.

The callback must protect and bind the same descriptor. The caller must close the descriptor if the callback fails; the native patcher does this at the inserted socket creation sites.

### 2.3 Underlay selection and Binder calls

Files:
- `SoftEtherClient/src/main/java/vn/unlimit/softether/network/PhysicalNetworkSocketBindingGate.kt`
- `SoftEtherClient/src/main/java/vn/unlimit/softether/SoftEtherVpnService.kt`

The production gate captures the selected Network and generation under the shared selection lock, releases the lock, calls `VpnService.protect(fd)`, then `Network.bindSocket(fd)`, and finally reacquires the lock to verify that both the selected Network and generation are unchanged.

This is the right broad shape:
- no Android Binder call is made while holding the network-selection lock;
- protect precedes bind;
- if the underlay changes during the Binder operations, the callback returns false and the socket must be closed rather than used on a stale underlay;
- candidate capability updates, selection, and loss handling are serialized with snapshot capture.

The service publishes network-change notifications after leaving the selection critical section. This avoids invoking controller work while holding the selection lock.

### 2.4 Lock-order observation

The isolated Android owner deliberately does not acquire its synchronized start monitor from the selected-network callback. DNS network updates use a separate short lock. The socket-binding gate also uses a short snapshot lock and performs Binder operations outside it.

This reduces the most obvious lock inversion risk: a native worker blocked in a Java protect/bind callback should not require a lock held by a teardown thread that is synchronously joining that worker.

## 3. Important limits and unresolved risks

### 3.1 The callback gate is global, not session-scoped

The C callback registration and JNI registration are process-global singletons. This is consistent with the official bridge's single-live-adapter model, but it means:
- two simultaneous native sessions are unsupported;
- a new registration must not replace a callback while any old worker can still call it;
- a failed clear must retain the global reference, callback context, and process lease;
- runtime restart must not proceed merely because the UI reports disconnected.

This remains a hard architecture invariant, not an optional optimization.

### 3.2 The patcher proves four targeted hook sites, not every possible socket site

`apply_android_socket_protector.py` inserts protection at:
- outbound IPv4 TCP socket creation;
- outbound IPv6 TCP socket creation;
- ephemeral IPv4 UDP creation (`port == 0`);
- ephemeral IPv6 UDP creation (`port == 0`).

It intentionally leaves listeners, raw sockets, and IPv6 capability probes untouched. Its post-patch check verifies exactly four calls in the targeted `Network.c` source.

That verification does **not**, by itself, prove that every outbound socket opened elsewhere in Cedar/Mayaqua or by a future upstream change passes through these four call sites. Before production acceptance, inventory all socket creation and connect call sites in the pinned upstream tree, classify each as outbound/listener/raw/probe/local IPC, and prove that every Internet-bound client socket is protected before connect/send. Re-run this inventory whenever the upstream pin changes.

### 3.3 Callback exceptions are deliberately suppressed

The JNI adapter clears a pending Java exception and reports failure to native code. This is fail-closed and prevents a pending Java exception from leaking across a native worker boundary. However, the exception detail is not currently surfaced through a diagnostic channel. Add a bounded diagnostic counter or sanitized error record if operational debugging needs to distinguish a Java exception from a false return, without logging credentials or sensitive network data.

### 3.4 JNI registration lock and gate lock are nested

Install and clear hold `g_registration_lock` while invoking the platform-neutral gate's install/clear operations. Current callback execution does not acquire `g_registration_lock`, so the observed callback path does not form a reverse lock order. Preserve this property: the Java callback must never call native install/clear, and no future callback path may acquire the registration lock.

### 3.5 The in-flight counter is intentionally fail-retained on synchronization failure

If the callback cannot reacquire the gate mutex after returning from Java, the function returns failure without decrementing the in-flight counter. This can leave clear blocked forever. That is safer than freeing a possibly referenced context, but it needs an explicit terminal diagnostic state and a recovery policy (process restart is safer than forced counter repair). Do not “fix” this by decrementing without owning the mutex.

### 3.6 Generation rejection does not roll back protect/bind

If the selected underlay changes after protect/bind but before the final generation check, the callback returns false. The descriptor has already been protected and may already be bound to the old Network. The native caller must close it immediately and must not retry using the same descriptor. The current patch closes failed socket descriptors at its four insertion points; this invariant should be covered by an executable test, not only source assertions.

## 4. Required deterministic tests

| ID | Scenario | Acceptance |
|---|---|---|
| SOCK-01 | Callback enters Java; clear starts concurrently | Clear waits until callback exits; global reference remains valid. |
| SOCK-02 | Java callback throws | JNI clears exception, returns failure, native caller closes the descriptor. |
| SOCK-03 | Java callback returns false | No connect/send follows; descriptor is closed exactly once. |
| SOCK-04 | Underlay changes between snapshot and protect | Callback fails or uses a still-valid snapshot; never reports success for stale generation. |
| SOCK-05 | Underlay changes after protect but before bind | Bind may complete on old Network, but final generation check fails and caller closes fd. |
| SOCK-06 | Underlay changes after bind before final check | Callback returns false; descriptor is not reused. |
| SOCK-07 | Binder protect/bind blocks while network callback arrives | Selection callback completes without waiting on the Binder operation's lock. |
| SOCK-08 | Teardown joins a worker blocked in callback | No lock inversion; callback can finish and worker can be joined. |
| SOCK-09 | Two concurrent install attempts | Exactly one registration succeeds; loser releases its temporary global ref. |
| SOCK-10 | Clear fails due to synchronization error | Registration/context/process lease remain retained; restart is refused. |
| SOCK-11 | Inventory of upstream socket creation sites | Every Internet-bound TCP/UDP socket is protected before connect/send; exclusions are documented. |
| SOCK-12 | Repeated install/start/stop/clear cycles | No stale global ref, callback, fd, or process lease. |

Prefer host-native tests for the C gate, Android instrumentation for JNI and Binder behavior, and physical-device tests for Wi-Fi/cellular transitions. Structural Python tests are useful regression guards but do not replace these runtime tests.

## 5. Implementation guidance

1. Keep the existing callback gate and do not move Binder calls under the network-selection lock.
2. Keep the protect-then-bind order and generation revalidation.
3. Treat callback clear as a mandatory lifetime barrier after native worker joins.
4. On any callback failure, close the same descriptor and never continue the connection.
5. Keep the process-wide native lease until native joins, DNS clear, socket callback clear, and runtime release have all succeeded.
6. Add a source inventory tool/test for all upstream socket/connect creation sites before widening production wiring.
7. Add deterministic barriers around snapshot/protect/bind/final-check so network-change races are reproducible.

## 6. Decision

The current callback lifetime and underlay-selection design is directionally sound and fail-closed. It is not yet production-accepted because exhaustive upstream socket-site coverage and runtime race tests have not been demonstrated. Keep the engine isolated from the production Gradle graph until SOCK-01 through SOCK-12 have adequate executable coverage and the API29/physical test suite passes.


## 7. Additional upstream socket-site inventory finding

A targeted scan of the pinned official `src/Mayaqua/Network.c` (20,265 lines) found the following direct socket creation families:

| Source location / function | Classification | Android handling |
|---|---|---|
| `NewUDP4` / `NewUDP6` | UDP sockets; port 0 is used for ephemeral client sockets, nonzero ports are server/listener-style binds | Patcher hooks only `port == 0`, intentionally. |
| `BindConnectTimeoutIPv4` | Outbound IPv4 TCP | Patcher inserts a protect callback before bind/connect. |
| `BindConnectThreadForIPv6` | Outbound IPv6 TCP | Patcher inserts a protect callback before bind/connect. |
| `IsIPv6Supported` | Capability probe socket, immediately closed without network traffic | Correctly excluded. |
| IPv4/IPv6 listen functions | Server/listener sockets | Correctly excluded from outbound protection. |
| `NewTcpPair` -> `Connect("127.0.0.1", localPort)` | Internal loopback TCP pair used by `RUDPInitSock` | **Needs explicit review:** the generic outbound TCP hook may also protect/bind this loopback connection. |

The last row is a non-obvious special case. In the pinned upstream, `RUDPInitSock()` creates a local TCP pair through `NewTcpPair()`; `NewTcpPair()` connects to `127.0.0.1`. That connection is an internal local transport primitive, not an Internet-bound underlay socket. Because the protection hook is placed in the shared outbound TCP connector, the current Android patch may also call `VpnService.protect` and `Network.bindSocket` for this loopback socket.

Do not assume this is harmless. Verify on Android that binding a loopback connection to the selected physical Network succeeds and preserves local loopback semantics. If it causes failure or needless coupling to the physical Network, make the hook destination-aware and explicitly bypass loopback destinations while keeping all non-loopback outbound TCP fail-closed. Add a regression test proving that the bypass is limited to loopback and cannot be used to bypass protection for a non-loopback destination.

This scan is scoped to `Network.c`; it is not yet a whole-repository proof. Other upstream files may create sockets directly or use platform wrappers. The complete audit must search the pinned source tree for direct `socket()`, `ConnectSocket()`, `connect()`, UDP constructors, and any OS-specific socket factory, then classify each callsite and its reachability from the Android client.
