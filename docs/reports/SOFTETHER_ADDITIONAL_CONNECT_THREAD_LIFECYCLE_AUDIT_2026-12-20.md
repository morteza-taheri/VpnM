# SoftEther Additional-Connect Thread Lifecycle Research — 2026-12-20

## Scope
Repository: `morteza-taheri/VpnM`  
Branch: `feature/softether-native-engine`  
Reviewed files:
- `SoftEtherClient/src/main/cpp/softether-core/include/softether_protocol.h`
- `SoftEtherClient/src/main/cpp/softether-core/src/proto/softether_protocol.c`
- `SoftEtherClient/src/main/cpp/jni/softether_jni.c`
- `SoftEtherClient/src/main/cpp/test/native_test.c`

This is a source audit and upstream design comparison. No code changes, Android build, native test execution, or device test are claimed in this report.

## Confirmed local findings

### 1. One flag currently represents multiple lifecycle facts
The connection struct currently has:
- `pthread_t additional_thread`
- `int additional_connecting`
- `int additional_connect_slot`
- `int additional_connect_result`

The worker routine writes `additional_connect_result`, then sets `additional_connecting = 0`, then returns. The consumer-side code may interpret zero as proof that no join is required. However, zero only says the worker has reached that assignment; it does not prove that the pthread has been joined or that its joinable resources have been reclaimed.

Relevant local locations:
- worker launch and failure reset: `softether_protocol.c`, approximately lines 3598–3623
- close/join helper: approximately lines 4111–4182
- worker completion: approximately lines 4165–4173
- destroy: approximately lines 1091–1101
- disconnect: approximately lines 3335–3340
- struct fields: `softether_protocol.h`, approximately lines 273–277

### 2. The lifecycle flag is accessed without a common synchronization contract
The worker writes `additional_connecting` while the receive/maintenance path, disconnect, close-additional, thread-wait, and destroy paths read or write it. The reviewed accesses are not consistently protected by a dedicated mutex or atomic operations. A pthread join synchronizes with the target thread's termination, but it does not retroactively make unsynchronized accesses before the join data-race-free.

The same review should include `additional_connect_result` and `additional_connect_slot`: these fields are published/read across the worker/consumer boundary and currently do not have a clearly documented publication protocol.

### 3. Join ownership is not centralized
There are separate conditional join blocks in:
- `softether_destroy()`
- `softether_disconnect()`
- `softether_close_additional()`
- `softether_additional_thread_wait()`

This allows duplicated ownership logic. A future fix must ensure that only one caller claims and performs the join, while concurrent waiters receive a well-defined completion result. It must also ensure a completed-but-unjoined thread is still joined before its pthread_t is overwritten by a new `pthread_create`.

### 4. The worker's callback lifetime is protected only by waiting for worker completion
JNI's close destructor keeps the socket-protector global reference/context alive until `softether_destroy()` returns. This is the right ordering for the currently designed callback path, but it makes the worker completion/join contract security- and memory-safety-critical. An indefinitely blocked Java callback can therefore indefinitely delay native destruction; this is a safety-over-liveness choice, not a bounded teardown guarantee.

### 5. Additional-connect cancellation is not yet a complete interrupt protocol
`softether_additional_connect()` creates a local socket, invokes the socket-protector callback, then performs TCP connect and TLS/protocol I/O. The active additional-connect socket is not consistently published as a connection-owned interrupt target during all of these phases. `softether_force_close_socket()` primarily targets the primary socket and NAT-T transport; it cannot reliably interrupt a Java protector callback that never returns. The additional-connect socket timeout code also logs when applying a timeout fails, meaning the actual upper bound may then depend on OS TCP/TLS behavior.

A robust design should define explicit cancellation checkpoints and publish an in-flight socket/operation handle that teardown can safely interrupt. Callback code must remain bounded and must not re-enter the connection.

## Official SoftEther upstream comparison

Reviewed official repository:
- `SoftEtherVPN/SoftEtherVPN`
- commit: `b930bfa4cde79b63e582694a89aa0f33d0e2c2a4`
- `src/Cedar/Connection.c`: `StopAllAdditionalConnectThread()`
- `src/Cedar/Session.c`: `ClientAdditionalThread()` and `SessionAdditionalConnect()`

The upstream pattern differs materially from the current Android adaptation:
1. Additional-connect workers are tracked in a connection-owned `ConnectingThreads` list with thread reference counting.
2. Their in-progress sockets are tracked separately in `ConnectingSocks`.
3. Stop first snapshots/removes the connecting sockets and disconnects them, to unblock socket work.
4. It then snapshots/removes the worker-thread list and waits for each thread with `WaitThread(..., INFINITE)`, releasing its thread reference afterwards.
5. The worker registers itself in the thread list and removes itself before releasing its session reference.

This upstream design provides useful guidance: track worker ownership explicitly and separate cancellation targets from worker completion. It should not be copied mechanically; the Android pthread implementation has different object ownership and JNI callback requirements.

Official source links:
- https://github.com/SoftEtherVPN/SoftEtherVPN/blob/b930bfa4cde79b63e582694a89aa0f33d0e2c2a4/src/Cedar/Connection.c
- https://github.com/SoftEtherVPN/SoftEtherVPN/blob/b930bfa4cde79b63e582694a89aa0f33d0e2c2a4/src/Cedar/Session.c
- https://github.com/SoftEtherVPN/SoftEtherVPN_Stable

## Recommended implementation contract (not yet implemented)

Prefer a small explicit lifecycle object protected by a dedicated mutex and condition variable, rather than another overloaded Boolean. A candidate state model is:
- `IDLE`: no thread is owned.
- `RUNNING`: a created worker may access the connection.
- `EXITED_JOINABLE`: worker published completion, but no join has reclaimed it.
- `JOINING`: exactly one caller owns pthread_join; other waiters wait on the condition variable.

Required invariants:
1. Only the lifecycle mutex protects state transitions and the published `pthread_t`.
2. Worker completion publishes result and transitions RUNNING → EXITED_JOINABLE under that mutex; it must not mark the thread as IDLE.
3. Exactly one join owner transitions EXITED_JOINABLE/RUNNING → JOINING, copies the pthread_t, unlocks, calls pthread_join, then relocks and transitions JOINING → IDLE and broadcasts.
4. Concurrent waiters never join the same pthread twice; they wait for JOINING to finish.
5. A new worker cannot be created until the previous worker is in IDLE.
6. pthread_create failure rolls back to IDLE without exposing an invalid thread handle.
7. No lifecycle lock is held across the blocking Java callback, network operations, or pthread_join.
8. Teardown first requests cancellation / interrupts all published in-flight resources, then performs the common join operation, then releases callback context and destroys connection locks/storage.
9. The callback context must outlive every possible callback invocation. If callback cancellation cannot be guaranteed, teardown must document that it may block indefinitely.
10. The worker must not access the connection after publishing EXITED_JOINABLE, except for operations that are explicitly guaranteed to use only copied local data.

Before implementation, audit lock ordering against `connect_mutex`, `ssl_lifetime_lock`, per-link I/O locks, and JNI handle-registry close callbacks. In particular, do not hold the lifecycle mutex while calling a callback or waiting for a callback.

## Required deterministic tests

Replace timing-only assertions with condition-variable handshakes:
- Setter-vs-connect: prove setter has attempted lock acquisition before transitioning to CONNECTING; no fixed sleep.
- Destroy-vs-worker: prove the join owner has claimed JOINING before releasing the blocked callback; no 50 ms heuristic.
- Worker returns before destroy: EXITED_JOINABLE must still be joined exactly once.
- Two simultaneous waiters: exactly one actual pthread_join owner; both return after IDLE.
- Disconnect racing with natural worker exit.
- New worker launch after old worker completion but before/after join.
- pthread_create failure rollback.
- Protector callback blocked while teardown requests cancellation.
- In-flight TCP connect/TLS read interruption and timeout-application failure.
- Repeat lifecycle transitions under ThreadSanitizer; assert no data races and no leaked joinable worker.

N-17-A currently uses a 40 ms sleep; N-17-C uses a 50 ms sleep after a `started` flag. These are scheduler heuristics, not deterministic proofs of lock/join acquisition. N-17-B currently performs one concurrent setter pair and should be supplemented with repeated stress.

## CI checkpoint
At the latest source review, Android CI run 3422:
- run ID: `50655785754`
- head commit: `6283eda35daf5ae3180f9223bf7ba774e87816b9`
- job `build-pro` was `in_progress`, still in container initialization.
- No N-17, Android build, or instrumentation result was available yet.

Run link: https://github.com/morteza-taheri/VpnM/actions/runs/50655785754

The `main` branch was unchanged at `30bd7c798ecf2a3606bc6ff29888da8761e09be5` at the time of this audit.

## Verdict
The existing conditional-join implementation is not ready for approval. The next code change should implement a single, explicit worker lifecycle/join owner and a separate cancellation/interrupt contract, informed by the official upstream thread-list + connecting-socket teardown pattern. Keep the work on `feature/softether-native-engine`; do not merge to `main` until native host tests, Android CI, instrumentation, and physical-device validation pass.
