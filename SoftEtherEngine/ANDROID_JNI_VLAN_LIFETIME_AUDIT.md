# SoftEther Android JNI / VLan Lifetime Audit

Status: source-level findings recorded; runtime acceptance remains pending  
VpnM branch: `feature/softether-native-engine`  
VpnM HEAD at audit start: `e6da93d8e9b52607fe97a17338782cb76116646e`  
Official source: `SoftEtherVPN/SoftEtherVPN` commit `5be682bda753b65a24b9ee87edf336a105a9a87a`  
Scope: official Android JNI bridge, `VLanAndroid`, VpnM Android lifecycle adapter, callback gates

## 1. Executive conclusions

1. The native Android bridge is a process-global, single-live-adapter design: `se_jni.c` holds one `g_v`, and the Android JNI API returns the `VLAN_ANDROID *` as an opaque `jlong`. This is not a multi-session JNI API.
2. The official bridge's `nativeDisconnect()` serializes teardown with `g_lock` and makes duplicate/stale handles harmless by requiring `v == g_v`, then clears `g_v` before teardown. The lock is held across synchronous stop/join/free operations. This blocks concurrent getters from dereferencing the adapter during teardown, at the cost of making those JNI getters wait for teardown.
3. `VLanAndroidFree()` is a real worker-lifetime barrier: it sets `v->Halt`, disconnects DHCP wake tubes, stops/joins the IPv6 gate, waits for the main VLan pump thread, and only then frees IPC, socket, tubes and `VLAN_ANDROID`.
4. The official sample's original JNI disconnect order is unsafe for the adapter/session dependency: it stops and releases SESSION and ACCOUNT before `VLanAndroidFree()` has joined the VLan pump thread. VpnM's `apply_android_session_teardown.py` corrects this by calling `StopSession(session)`, then `VLanAndroidFree(v)`, then `ReleaseSession(session)`, then `CiFreeAccount(account)`. The same dependency order is applied to partial-start failure.
5. The VpnM cancellation patch adds a process-global atomic cancellation flag around `nativeConnect()`. This is acceptable only under the existing single-process-session admission contract. The official bridge itself has one `g_v`; VpnM's process lease and serialized test-service executor are therefore important invariants, not optional optimizations.
6. Cancellation is cooperative. It is checked at explicit ownership boundaries and after nativeConnect returns; it cannot asynchronously interrupt a JNI callback already blocked in Java/Kotlin. Socket-protection callback latency must therefore be bounded and must not perform network discovery or blocking network I/O.
7. VpnM's socket-protection gate has a sound lifetime design: it closes admission, waits for in-flight callbacks, then clears callback/context. A deterministic host test proves clear waits for an active callback. The gate must remain installed until native workers have stopped and joined.
8. The Kotlin lifecycle coordinator's fake-operation tests verify ordering and retained-failure behavior, but they are not proof that the real native implementation has no deadlock or UAF. Device instrumentation and repeated physical tests remain required.

## 2. Official JNI bridge: process-global ownership

Pinned source: `SoftEtherVPN-Android/app/src/main/cpp/se_jni.c`.

Observed:
- `static CEDAR *cedar` is process-global.
- `static pthread_mutex_t g_lock` protects `g_v` and address-cache state.
- `static VLAN_ANDROID *g_v` is the one published live adapter.
- `nativeConnect()` constructs a new `VLAN_ANDROID`, creates a SESSION, starts the VLan worker, and only then publishes `g_v` under `g_lock`.
- `nativeDisconnect()` takes `g_lock`, rejects null/stale handles, sets `g_v = NULL`, and performs synchronous teardown before releasing the lock.

Implications:
- Do not expose this JNI bridge as if it supported independent simultaneous native sessions.
- Admission must be serialized before entering nativeConnect, not merely after a handle has been returned.
- A failed/partially completed startup must unwind its local adapter/session/account without publishing a dangling `g_v`.
- Getters that take `g_lock` can block behind disconnect. Do not call them from a thread that teardown itself is waiting to join.

Potential edge to prove with tests: concurrent direct calls to `nativeConnect()` are not guarded by a visible “connect-in-progress” reservation around the whole construction path. Current VpnM test-service architecture mitigates this with a single-thread executor, owner admission check and process lease. Keep those guarantees if the adapter is reused elsewhere.

## 3. VLanAndroid worker barriers

Pinned source: `src/Cedar/VLanAndroid.c`, `src/Cedar/VLanAndroid.h`.

`VLanAndroidStart()` creates the pump worker using Mayaqua `NewThread(VLanAndroidThread, v)`.

`VLanAndroidFree()` performs this order:
1. Set `v->Halt = true`.
2. Disconnect both DHCP halt tubes to wake a pending `IPCDhcpAllocateIP()`.
3. Call `VLanStopIpv6Gate(v)`, which must stop and wait for the IPv6 gate worker.
4. `WaitThread(v->Thread, INFINITE)`, then `ReleaseThread(v->Thread)`.
5. Free IPC, release the in-process socket, release tube references and free the adapter.

The pump and IPv6 gate both dereference `VLAN_ANDROID`; the pump also uses `SESSION` and the PacketAdapter. Therefore the VLan barrier must complete before releasing the SESSION/PacketAdapter dependency and before freeing the adapter.

The `Halt` and related worker flags are declared `volatile bool` in the Android adapter header. As with Cedar's `CONNECTION::Halt`, volatile alone is not a portable inter-thread synchronization primitive. Audit the project's atomic conventions and run TSAN-capable host tests where feasible before treating these flags as formally race-free.

## 4. Corrected JNI teardown dependency order

The official sample's original `nativeDisconnect()` sequence was:
- abort DHCP;
- StopSession;
- ReleaseSession;
- free ACCOUNT;
- VLanAndroidFree.

This can release the PacketAdapter/SESSION resources while the VLan pump still has a worker that references them.

VpnM's patch changes normal disconnect to:
- snapshot SESSION and ACCOUNT pointers;
- Abort DHCP;
- StopSession(session);
- VLanAndroidFree(v) — joins VLan and IPv6 workers and frees adapter;
- ReleaseSession(session);
- CiFreeAccount(account).

The partial `VLanAndroidStart()` failure path is changed to the same dependency order:
- StopSession(s);
- VLanAndroidFree(v);
- ReleaseSession(s);
- CiFreeAccount(acc).

This is a justified Android bridge patch against the pinned official source; Cedar's general Session implementation is not modified by it. Preserve this order in future upstream rebases.

Patch and host-test references:
- `SoftEtherEngine/patches/apply_android_session_teardown.py`
- `SoftEtherEngine/tests/test_android_session_teardown_patch.py`
- `SoftEtherEngine/patches/apply_android_connect_cancellation.py`
- `SoftEtherEngine/tests/test_android_connect_cancellation_patch.py`

## 5. Cancellation-window contract

VpnM's native cancellation patch uses an atomic process-global integer:
- `nativeBeginConnectCancellationWindow()` resets it to zero;
- `nativeRequestConnectCancellation()` sets it to one;
- `nativeConnect()` checks it before/after selected allocation and ownership transitions;
- Kotlin also keeps an `AtomicBoolean` cancellation flag, checks it after opening the native window, after nativeConnect returns, and during status polling.

This is a two-layer cancellation design:
- Kotlin flag is authoritative for the owner lifecycle, including cancellation before the library is loaded.
- Native atomic flag closes the race while nativeConnect is constructing resources.

Safety constraints:
- Only one native connect lifecycle may own this process-global cancellation window at a time.
- A new start must not reset the native flag while a previous nativeConnect call is still executing.
- Every cancellation branch after an object is allocated must unwind in reverse dependency order.
- If nativeConnect returns a nonzero handle after cancellation races, Kotlin must first retain ownership of that handle and route it through synchronous disconnect/join.
- Do not use pthread_cancel to terminate JNI/Cedar workers.

The VpnM native lifecycle implementation holds its instance lock through startup and polling; requestCancellation intentionally does not take that lock and only flips the atomic signal. The isolated test VpnService also serializes startup/stop work through a single-thread executor and uses a process-wide native lifetime lease. These are required invariants for the current global JNI design.

Important limitation: the current host tests for the cancellation patch largely assert patch structure and cleanup ordering against source fixtures. They do not execute the real JNI code under a cancellation race. Add deterministic native/JNI integration tests at each cancellation boundary before production acceptance.

## 6. Outbound socket-protection callback lifetime

VpnM's `vpnm_socket_protector.c` provides one process-global callback gate:
- installation rejects null, duplicate or closing registrations;
- protect acquires the gate lock, snapshots callback/context and increments `g_in_flight`;
- callback executes without holding the gate mutex;
- clear first closes admission, waits for `g_in_flight == 0`, then clears callback/context;
- a mutex/condition failure retains ownership/fails closed rather than pretending teardown is safe.

The Android callback `protectAndBindSocket(fd)`:
- selects the current validated physical underlay;
- calls `VpnService.protect()` on the same socket descriptor;
- binds that socket to the selected Android `Network`;
- returns failure if either step fails.

The host C lifecycle test uses condition variables to hold a callback in-flight and proves clear cannot complete until that callback returns. This is good deterministic coverage of callback-context lifetime.

Rules:
- Keep the callback fail-closed: do not continue a native connection if protect or bind fails.
- Keep callback code short and avoid DNS, connect, blocking I/O, or waiting for the native teardown path.
- Never clear the callback from inside the callback.
- Stop and join every native worker that can call the protector before clearing the callback/context.
- If callback clear fails, retain the context and process lease; do not free Java global references or reuse the native runtime.

Potential deadlock to test: callback holds the Android network-selection lock while invoking protect/bind. Verify no teardown/network-callback path holds another lock and synchronously waits for a native worker that is itself waiting for this same network lock.

## 7. Existing VpnM test coverage and what it proves

| Test | What it proves | What it does not prove |
|---|---|---|
| `test_android_session_teardown_patch.py` | Textual patch transforms both normal and partial-start teardown to the intended order. | Actual worker completion, memory safety or JNI runtime behavior. |
| `test_android_connect_cancellation_patch.py` | Required cancellation entry points/checks and dependency-order cleanup exist in transformed source; Kotlin facade forwards cancellation. | All real native cancellation interleavings are safe. |
| `socket_protector_lifecycle_test.c` | Callback clear waits for a callback already in flight; no callback admission after clear. | Android VpnService protect/bind behavior or JNI attach/detach correctness. |
| `OfficialSoftEtherLifecycleCoordinatorTest` | Coordinator operation ordering, retryable retained failures and concurrent stop/start ordering with fakes. | Real Cedar/Mayaqua teardown and physical TUN behavior. |
| Android instrumentation | Must prove actual JNI, native threads, Android service and TUN behavior on device. | Not yet a substitute for longer physical traffic/stress tests. |

## 8. Required next tests

| ID | Scenario | Acceptance condition |
|---|---|---|
| JNI-01 | Two concurrent nativeConnect admissions | Second is rejected before allocating/publishing a second adapter. |
| JNI-02 | Stop arrives before nativeConnect starts | Native entry is skipped; no adapter/session/account leak. |
| JNI-03 | Stop at each cancellation checkpoint | All already-created resources unwind exactly once. |
| JNI-04 | Stop races with nativeConnect return | Returned handle is retained and synchronously disconnected. |
| JNI-05 | Disconnect while VLan pump waits for DHCP | Tube wakeup causes bounded pump exit; SESSION remains alive until VLan join. |
| JNI-06 | Disconnect while IPv6 gate sleeps/sends RS | Gate exits and is joined before adapter free. |
| JNI-07 | Disconnect while pump accesses PacketAdapter/SESSION | No UAF; all workers finish before ReleaseSession. |
| JNI-08 | Socket callback blocked while clear starts | Clear waits; callback context remains alive. |
| JNI-09 | Callback fails protect or Network.bindSocket | Native connect fails closed; no unprotected socket continues. |
| JNI-10 | Network change races with socket protect/bind | Socket binds to a currently selected validated underlay or fails closed. |
| JNI-11 | Stop while callback is blocked on network-selection lock | No lock inversion/deadlock; callback and teardown eventually finish. |
| JNI-12 | Repeated start/stop/start in one process | No stale `g_v`, callback, process lease, TUN fd or runtime state. |
| JNI-13 | JNI getter races with disconnect | Getter blocks safely or returns terminal state; no freed adapter access. |
| JNI-14 | Callback clear or native join fails | Process lease and callback context remain retained; no unsafe restart. |

## 9. Implementation decision

Do not replace the official VLan thread model with a second thread manager. Keep Mayaqua `THREAD`/WaitThread semantics. The VpnM changes belong at the Android JNI ownership boundary:
- explicit single-session admission;
- cooperative per-lifecycle cancellation under a process-global native runtime lease;
- VLan worker join before SESSION/ACCOUNT release;
- callback gate drained before callback context release;
- TUN descriptor retained until all native readers have stopped.

No claim of production readiness is made. The official upstream remains pinned and isolated from the VpnM production Gradle graph. No Android device test or TSAN run was executed as part of this source-only audit.
