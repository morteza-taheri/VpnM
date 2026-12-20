# SoftEther Additional-Connection Lifecycle Audit

Status: source audit in progress; no production adoption approved  
Audited VpnM branch: `feature/softether-native-engine`  
Audited VpnM HEAD before this document: `2f5160f37bcb4a64c3e0f3a65b0d327bb9621549`  
Pinned upstream: `SoftEtherVPN/SoftEtherVPN` commit `5be682bda753b65a24b9ee87edf336a105a9a87a` (Developer Edition 5.02)  
Stable comparison: `SoftEtherVPN/SoftEtherVPN_Stable` commit `ed17437af9719ac66acab30faa29e375d613c35f` (v4.44-9807-rtm)

## 1. Executive conclusions

1. The exact identifiers `additional_connect_thread` and `additional_connecting` are not the identifiers used by the pinned official Cedar implementation. The corresponding upstream path is `ClientAdditionalThread`, `SessionAdditionalConnect`, `ClientAdditionalConnect`, `ClientAdditionalConnectToServer`, `ClientConnectGetSocket`, and `StopAllAdditionalConnectThread`. The primary registry is `CONNECTION::ConnectingThreads`; in-flight connected socket objects are tracked separately in `CONNECTION::ConnectingSocks`.
2. The proposed single-worker `IDLE/RUNNING/EXITED_JOINABLE/JOINING` manager and raw `pthread_join()` model do not match this Cedar path. Cedar uses Mayaqua's pooled `THREAD` abstraction: `NewThread()`, `WaitThreadInit()`, `WaitThread()`, and reference-counted `ReleaseThread()`. It does not expose a raw pthread handle here. Any lifecycle coordinator must preserve this abstraction unless a separate native worker is deliberately introduced.
3. More than one additional-connect worker can be active at once. The correct model is a multi-worker registry / ownership protocol, not a single active-thread slot. The existing `ConnectingThreads` list already implements much of that protocol and must be audited before adding a replacement.
4. The nested network connector creates its own IPv4 and IPv6 workers. Its local cancellation flag and stack-owned parameters remain valid because the parent waits for both child workers before returning.
5. `ConnectingSocks` is populated only after `ClientConnectGetSocket()` has returned a connected `SOCK *`. The TCP connect phase is instead cooperatively cancelled through `c->Halt` passed into the DNS/connect path. The registry therefore covers TLS and authentication after connection establishment, not the raw socket while TCP is still being established.
6. The earlier proposed ownership rule “teardown only calls shutdown; worker alone closes” must not be transplanted literally onto SoftEther's `SOCK` abstraction. Upstream teardown calls `Disconnect(SOCK *)`, which performs shutdown/close and SSL cleanup under SoftEther's socket locks. Reference ownership is handled separately by `AddRef`/`ReleaseSock`. A raw file descriptor and a ref-counted `SOCK *` are different ownership domains.
7. Several plain shared fields deserve targeted race analysis: `CONNECTION::Halt` is declared `volatile bool` but is read/written across threads; `AdditionalConnectionFailedCounter`, `LastCounterResetTick`, and `SESSION::LastTryAddConnectTime` are also accessed by concurrent paths without an evident common lock in the inspected code. These are high-priority TSAN/audit candidates, not yet runtime-confirmed defects.

## 2. Actual upstream call graph

```text
ClientAdditionalConnectChance(SESSION *)
  └─ SessionAdditionalConnect(SESSION *)
       ├─ AddRef(session)
       ├─ NewThread(ClientAdditionalThread, session)
       ├─ WaitThreadInit(thread)
       └─ ReleaseThread(thread)                 // caller reference
            |
            v
       ClientAdditionalThread(THREAD *, SESSION *)
         ├─ increment CurrentNumConnection
         ├─ add THREAD to CONNECTION::ConnectingThreads + AddRef(thread)
         ├─ NoticeThreadInit(thread)
         ├─ ClientAdditionalConnect(CONNECTION *, THREAD *)
         │    └─ ClientAdditionalConnectToServer(CONNECTION *)
         │         └─ ClientConnectGetSocket(CONNECTION *, true)
         │              └─ BindTcpIpConnectEx2 / BindConnectEx5
         │                   ├─ IPv6 worker (when applicable)
         │                   └─ IPv4 worker (when applicable)
         ├─ update connection-failure accounting
         ├─ remove THREAD from ConnectingThreads when still present
         ├─ release registry reference if it removed itself
         └─ ReleaseSession(session)
```

The relevant implementation is in the pinned upstream:
- [Session.c: additional-connect scheduler and worker](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Session.c#L910-L1105)
- [Protocol.c: additional socket setup and handshake](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Protocol.c#L3877-L3945)
- [Protocol.c: additional authentication and cleanup](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Protocol.c#L4020-L4180)

## 3. Mayaqua THREAD semantics — do not substitute pthread_join

In the pinned source, `NewThreadNamed()` creates a logical pooled `THREAD` object and dispatches its procedure through a reusable pool-host thread. The pool host signals initialization before calling the procedure; the additional-connect procedure then adds itself to `ConnectingThreads` and calls `NoticeThreadInit()`. `SessionAdditionalConnect()` waits for this second notification before returning.

`WaitThread()` does not call `pthread_join()`. It registers a completion event in `THREAD::PoolWaitList`; the pool worker marks `PoolHalting`, signals all registered waiters, and then waits until outstanding references are released before recycling the host thread.

Consequences:
- Do not add a pthread join state machine around these `THREAD *` objects.
- Preserve the two-stage initialization contract: pool dispatch initialization, then worker registration/initialization.
- Multiple waiters are represented by separate events in `PoolWaitList`; the registry's reference accounting still must ensure every owner releases exactly once.
- A lifecycle layer should model worker records and reference ownership, not OS pthread identity.

Source:
- [Kernel.c: pooled worker and dispatch](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Mayaqua/Kernel.c#L840-L945)
- [Kernel.c: NewThreadNamed / ReleaseThread / WaitThreadInit / WaitThread](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a/src/Mayaqua/Kernel.c#L975-L1165)

## 4. Existing worker registry ownership protocol

The current protocol is:

- Worker takes a session reference before thread creation.
- Worker adds its `THREAD *` to `ConnectingThreads` under the list lock and takes a list-owned thread reference.
- Worker signals initialization only after registration.
- On natural completion, worker removes itself under the same list lock. If removal succeeds, it releases the list-owned reference.
- Teardown snapshots the list and calls `DeleteAll()` while holding the list lock. It then waits for each snapshot entry and releases the reference that was transferred to teardown.
- If teardown already removed the worker from the list, the worker's later `Delete()` returns false and the worker does not release the transferred registry reference. Teardown releases it after waiting.

This is a transfer-of-reference protocol. Replacing it with a new manager without preserving the transfer rule risks either a leak or double release.

Teardown is called from session cleanup after the session/connection halt path has been entered. In the inspected code, `StopAllAdditionalConnectThread()` first removes/disconnects the current socket snapshot, then snapshots and waits for worker threads.

Source:
- [Connection.c: StopAllAdditionalConnectThread](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Connection.c#L3095-L3137)
- [Connection.c: CleanupConnection registry release](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a/src/Cedar/Connection.c#L3340-L3382)
- [Session.c: session cleanup call site](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a/src/Cedar/Session.c#L650-L710)

## 5. Socket lifecycle and cancellation boundaries

### 5.1 TCP establishment before ConnectingSocks

`ClientAdditionalConnectToServer()` calls `ClientConnectGetSocket()` first. Only after it receives a connected `SOCK *` does it add the object to `ConnectingSocks` and take a list reference.

During raw TCP establishment, `BindConnectEx5()` resolves the hostname and creates IPv4/IPv6 connector workers. The child workers use a local `cancel_flag2`; the parent monitors the session/connection cancellation flag, sets `cancel_flag2`, waits for both children, releases their thread references, and only then returns. This wait is essential because child parameters and cancellation state are stack-owned by the parent connector.

The low-level IPv4 connect helper owns its raw socket descriptor locally and closes it itself if connect fails/cancels. There is no `SOCK *` in `ConnectingSocks` during that phase.

Sources:
- [Protocol.c: ClientConnectGetSocket](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Protocol.c#L6213-L6325)
- [Network.c: BindConnectEx5 and child-worker barrier](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a/src/Mayaqua/Network.c#L14910-L15135)
- [Network.c: IPv4 raw socket connect and local close](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a/src/Mayaqua/Network.c#L13987-L14055)

### 5.2 TLS and authentication after registration

Once the connected `SOCK *` is registered, TLS setup and the additional authentication exchange run while it is visible in `ConnectingSocks`. Teardown snapshots the list and calls `Disconnect()`; the worker later performs its own list removal and reference release if it still owns the entry.

SoftEther's `Disconnect(SOCK *)` is not merely a `shutdown()` request. For TCP it shuts down and closes the OS descriptor and frees SSL state while using the socket's internal locks. The `SOCK` object itself remains governed by reference counting. Do not equate this with a raw FD being closed by an arbitrary thread.

Sources:
- [Protocol.c: ConnectingSocks registration and TLS](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Protocol.c#L3877-L3945)
- [Network.c: Disconnect implementation](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a/src/Mayaqua/Network.c#L13334-L13520)

## 6. Concurrency audit candidates

These require targeted tests and, where possible, TSAN. They are not declared fixed or runtime-proven by this document.

| Field / path | Why it needs investigation | Next proof |
|---|---|---|
| `CONNECTION::Halt` | Declared `volatile bool`; read by connector workers and written during teardown. `volatile` alone is not C/C++ inter-thread synchronization. | TSAN on cancellation during DNS, IPv4/IPv6 connect, TLS and authentication; inspect project atomic conventions before changing ABI. |
| `AdditionalConnectionFailedCounter` | Multiple additional workers can update the same plain integer on completion. | Stress with several overlapping additional attempts and TSAN. |
| `LastCounterResetTick` | Read/written alongside the failure counter by multiple workers without an evident shared lock. | Same stress test; define one synchronization domain with the counter. |
| `SESSION::LastTryAddConnectTime` | Written by additional workers and read by the session timeout/health path. | TSAN plus deterministic concurrent completion tests. |
| `SESSION::SessionTimeOuted` | Set from additional socket/certificate/authentication failure paths and read by the session loop. | Inspect declaration and all writers/readers; TSAN. |
| `ConnectingThreads` reference transfer | Correctness depends on worker self-removal versus teardown `DeleteAll()`. | Deterministic barriers at pre-registration, post-registration, pre-self-removal and teardown snapshot. |
| `ConnectingSocks` reference transfer | Teardown may disconnect while the worker is in TLS/authentication and later attempts removal. | Deterministic barriers before/after list insertion, during TLS, and before cleanup. |
| Child IPv4/IPv6 workers | Parent owns stack parameters and local cancellation flag. | Force each child creation/connection outcome; prove both children finish before parent returns. |

## 7. Revised implementation direction

Do not implement the earlier single-thread pthread lifecycle manager for Cedar's additional-connect path.

Preferred sequence:

1. Keep the upstream `THREAD` pool and existing `ConnectingThreads`/ `ConnectingSocks` contracts.
2. Write deterministic tests around the current reference-transfer behavior before changing it.
3. Audit the plain shared fields listed above and establish the project's approved atomic/lock convention.
4. Audit whether the current cooperative cancellation checks provide bounded exit under DNS/connect/TLS/authentication.
5. Only if tests demonstrate a lifecycle gap, add a small multi-worker coordinator that wraps the existing Mayaqua `THREAD *` lifecycle and does not replace it with raw pthread operations.
6. Treat a raw-socket registry as a separate lower-level design. It must not duplicate ownership of the raw descriptors already locally owned by `BindConnectEx5` child workers.

## 8. Required deterministic test matrix

| ID | Scenario | Acceptance condition |
|---|---|---|
| AC-01 | Worker finishes before teardown snapshots registry | No stale list reference; no double release. |
| AC-02 | Teardown snapshots worker before natural completion | Exactly one owner releases the registry reference after completion. |
| AC-03 | Several additional workers overlap | All workers tracked independently; no single-slot overwrite. |
| AC-04 | Teardown begins before a worker reaches socket registration | Session/connection remains alive until the worker observes cancellation and exits. |
| AC-05 | Teardown during raw TCP connect | IPv4/IPv6 children observe cancellation and finish before parent returns. |
| AC-06 | Teardown during TLS | Registered socket is disconnected; worker exits and releases references safely. |
| AC-07 | Teardown during authentication | No use-after-free of connection/session/socket. |
| AC-08 | Two waiters observe one Mayaqua THREAD | Both completion waits finish; references are released exactly once per owner. |
| AC-09 | Concurrent worker failures/successes | Failure counters and timestamps are race-free. |
| AC-10 | Repeated connect/disconnect stress under TSAN | No data races, use-after-free, double release, or deadlock. |
| AC-11 | Child IPv4/IPv6 worker creation or connection failure | Parent releases events, lists, and child thread refs on every path. |
| AC-12 | Connection cleanup after worker registry drain | No worker can access freed CONNECTION, SESSION, or list objects. |

## 9. Stable-line comparison

The stable source at `ed17437af9719ac66acab30faa29e375d613c35f` also contains `ClientAdditionalThread`, `SessionAdditionalConnect`, `ConnectingThreads`, and `StopAllAdditionalConnectThread`. This lifecycle pattern is therefore present in both the pinned Developer Edition and the inspected Stable line; it is not an Android-only construct.

Comparison references:
- [Stable Session.c](https://github.com/SoftEtherVPN/SoftEtherVPN_Stable/blob/ed17437af9719ac66acab30faa29e375d613c35f/src/Cedar/Session.c)
- [Stable Connection.c](https://github.com/SoftEtherVPN/SoftEtherVPN_Stable/blob/ed17437af9719ac66acab30faa29e375d613c35f/src/Cedar/Connection.c)
- [Stable Protocol.c](https://github.com/SoftEtherVPN/SoftEtherVPN_Stable/blob/ed17437af9719ac66acab30faa29e375d613c35f/src/Cedar/Protocol.c)

## 10. Scope and status

This is a source-level audit note only. No C/C++ implementation, JNI behavior, production Gradle graph, or `main` branch was changed. The pinned upstream submodule remains source provenance and is not thereby approved for production adoption. Android instrumentation, TSAN, and real authenticated server/TUN data-plane evidence are still required.
