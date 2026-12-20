# Official Android Session Ownership and Teardown Proof

**Status:** source-level ownership analysis; runtime race reproduction still required
**Upstream:** SoftEtherVPN/SoftEtherVPN
**Pinned revision:** 5be682bda753b65a24b9ee87edf336a105a9a87a
**VpnM branch:** feature/softether-native-engine

## 1. Purpose

This audit follows the exact official JNI bridge, Cedar session reference counter, Android packet-adapter workers and the existing VpnM teardown patch. It separates source-proven facts from high-confidence race candidates and from questions that still require deterministic instrumentation. No physical-device result is claimed.

## 2. Pinned source evidence

| Component | Pinned file | Blob SHA |
|---|---|---|
| JNI bridge | [se_jni.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/SoftEtherVPN-Android/app/src/main/cpp/se_jni.c) | 8495e08469c4adc147f022b85372fcd8a8b88ca0 |
| Android bridge workers | [VLanAndroid.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/VLanAndroid.c) | 15394f08e3e1d30abc1cd2e35d579b9472b674ae |
| Adapter ownership fields | [VLanAndroid.h](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/VLanAndroid.h) | b6fc31e5eccbbee4482f4bef9638cec5906d8f45 |
| Session create/stop/ref release | [Session.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Session.c) | e0bb58a6e0d4029c46d9cb4f5ffcd5f43224e7b9 |
| Session fields | [Session.h](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Session.h) | 8056446a0a4f234dcb18f0a71342c712ded33de9 |
| Reference counter | [Object.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Mayaqua/Object.c) | bec76aea3988deee06d92c09012e20ad9c00819b |
| Thread initialization barrier | [Kernel.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Mayaqua/Kernel.c) | 2fa371854fa05ee8e6f0b0b8eacbc326ce2cbe43 |
| Kotlin native wrapper | [SeNative.kt](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/SoftEtherVPN-Android/app/src/main/java/org/softether/android/SeNative.kt) | 76f688b4d26a2a84e539bf1fa030a33b0e0e6f81 |
| Android service | [VpnEngine.kt](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/SoftEtherVPN-Android/app/src/main/java/org/softether/android/VpnEngine.kt) | 07f4199645d07d317320771890519b0492ec6fef |

## 3. Ownership graph

The official Android session is a graph of separately owned resources:

- Process owns the Mayaqua/Cedar runtime, JNI globals, g_v and g_lock.
- JNI owns VLAN_ANDROID and calls VLanAndroidFree.
- JNI owns the parsed ACCOUNT and calls CiFreeAccount.
- SESSION owns its PACKET_ADAPTER wrapper; CleanupSession calls FreePacketAdapter, which only frees the wrapper.
- SessionConnect invokes the adapter's pa->Free(s) callback at the end of a connection attempt when pa_inited is true (Session.c around line 684). VLanAndroidPaFree is currently empty and explicitly leaves tubes/IPC to VLanAndroidFree. StopSession waits for the Cedar client thread, so this callback has completed before VpnM proceeds to VLanAndroidFree.
- SESSION.Account is a borrowed pointer. NewClientSessionEx clones option/auth/certificate material but assigns s->Account = account.
- VLAN_ANDROID owns IPC, in-process SOCK, TUBE references and its two Android worker threads.
- The TUN fd is borrowed from Android VpnService; Kotlin owns the ParcelFileDescriptor. JNI nativeSetTunFd currently forwards the raw VLAN_ANDROID pointer directly to VLanAndroidSetTunFd without taking g_lock.
- The main pump and IPv6 gate have independent lifetimes. StopSession does not join either Android bridge worker.

## 4. Direct source proof of the teardown dependency

### 4.1 Bridge workers dereference SESSION

In pinned VLanAndroid.c:
- VLanIPv6GateThread reads v->Session->Halt and v->Session->ForceStopFlag at line 475.
- VLanAndroidThread snapshots s = v->Session at line 543.
- The main worker reads s->ConnectSucceed at line 557 and then reads s->ForceStopFlag, s->ClientStatus, s->Halt and s->RetryFlag.
- The same s is used in the IPv6 wait and main data loop around lines 757-824.
- These workers do not take a SESSION reference before storing/using the pointer. The packet-adapter Free callback is a separate path: SessionConnect invokes it on the Cedar client thread, and the Android implementation is empty in this pin.

### 4.2 StopSession is not a bridge-worker join

Pinned Session.c lines 1190-1230 show StopSessionEx sets session cancellation/halt flags, stops the active CONNECTION, and waits for s->Thread (the Cedar client thread). It does not know about VLAN_ANDROID.Thread or Ipv6GateThread.

### 4.3 VLanAndroidFree is the bridge-worker lifetime barrier

Pinned VLanAndroid.c lines 1101-1140 show VLanAndroidFree sets v->Halt, disconnects DHCP halt tubes, stops and joins the IPv6 gate, waits/joins the main v->Thread, and only then frees IPC, socket, tubes and v.

Therefore SESSION and VLAN_ANDROID must both remain allocated until these bridge workers have exited.

### 4.4 Official order versus VpnM order

Official se_jni.c lines 1470-1485 currently perform: Abort DHCP -> StopSession -> ReleaseSession -> CiFreeAccount -> VLanAndroidFree. This releases the object the bridge workers dereference before the join barrier that proves those workers have exited. If ReleaseSession reaches zero, CleanupSession frees SESSION and its packet-adapter wrapper. A bridge worker still running can then dereference freed SESSION memory.

**Conclusion:** this is a high-confidence source-level use-after-free race in the official disconnect order. It is not a claim that a crash was reproduced; manifestation depends on scheduling and worker state.

The existing VpnM patch at SoftEtherEngine/patches/apply_android_session_teardown.py changes the order to: Abort DHCP -> StopSession -> VLanAndroidFree (join both bridge workers while SESSION is alive) -> ReleaseSession -> CiFreeAccount. The same order is applied to the partial-startup failure path after VLanAndroidStart has been attempted. Both paths must remain consistent.

## 5. SESSION reference-count arithmetic

Pinned Object.c establishes that NewRef creates a counter at one. AddRef increments it and Release decrements it; ReleaseSession invokes CleanupSession only when the count reaches zero.

| Event | Refcount effect | Explanation |
|---|---:|---|
| NewClientSessionEx allocates s->ref | 1 | NewRef initial reference |
| ClientThread starts | +1 | thread calls AddRef(s->ref) |
| JNI returns from NewClientSessionEx and calls AddRef(s->ref) | +1 | additional long-lived bridge reference |
| ClientThread exits with non-null s->Account | -1 | account-associated reference release in ClientThread |
| ClientThread exits | -1 | unconditional thread reference release |
| JNI disconnect after bridge join | -1 | final JNI-held reference; may invoke CleanupSession |

The intended arithmetic is 1 -> 2 -> 3 -> 2 -> 1 -> 0, provided JNI's additional AddRef runs before the client thread reaches its two exit releases.

### 5.1 Newly identified reference-acquisition window

NewClientSessionEx starts ClientThread, waits only for WaitThreadInit(t), releases the thread handle and returns s. In the pinned Kernel.c, NoticeThreadInit only signals init_finished_event (lines 1095-1105) and WaitThreadInit only waits for that event (lines 1107-1121); it does not wait for thread completion or reserve the caller's SESSION reference. ClientThread signals this event at Session.c line 1429, then continues into connection work. JNI performs its additional AddRef(s->ref) only after NewClientSessionEx returns.

Because the init event is not a lifetime handoff, the caller and worker can run concurrently after the signal. In principle, a very fast failure/stop could let the worker reach its two ReleaseSession(s) calls before JNI performs its post-return AddRef. If that happens, the returned pointer may already be freed when JNI dereferences s->ref.

The pinned upstream tree has two production callsites for NewClientSessionEx:
- Desktop: src/Cedar/Client.c around line 6537, under r->lock; it assigns the returned pointer to r->ClientSession after the constructor returns.
- Android: SoftEtherVPN-Android/app/src/main/cpp/se_jni.c around line 793; it assigns v->Session and performs its extra AddRef after the constructor returns.

A critical detail from the desktop path: ClientThread's exit block at Session.c around lines 1795-1804 writes s->Account->ClientSession = NULL and releases the account-associated reference without acquiring r->lock. The desktop caller holds r->lock around NewClientSessionEx and the later assignment, but that lock does not serialize the worker's exit write because the worker does not take it at this site. Therefore the desktop lock alone is not proof of a safe publication handoff. If the worker exits in the interval after NoticeThreadInit and before the caller stores the pointer, it can clear the field and release the initial account reference; the caller can then publish a stale pointer after the worker's clear. This is a second manifestation of the same constructor/publication contract problem, not an Android-only concern.

The Android callsite has an analogous but slightly different exposure: it publishes v->Session and calls AddRef only after the constructor returns. Its g_lock is not acquired by ClientThread around the two ReleaseSession calls, so g_lock does not close the reference acquisition window.

The initial NewRef reference is relied upon as the account-associated lifetime reference when account != NULL; ClientThread releases it when it clears Account->ClientSession. The additional reference acquired at ClientThread entry is its thread reference. Android then adds another reference after return to represent the bridge/JNI owner. This ownership contract explains why moving an AddRef is not a local edit: a corrected API must explicitly define separate account-publication, caller-return, and thread references, and update both production callsites plus all failure/stop paths.

**Classification:** high-priority cross-platform reference-publication race candidate, not yet a reproduced UAF. The pinned source does not show a common lock or pre-reserved caller reference spanning thread start through caller publication. Do not blindly add/remove AddRef or Release calls. Preferred fix direction, if proven: change the constructor contract to reserve a caller-owned reference before starting ClientThread, then require each caller to either publish/transfer or release that reference; separately preserve the account-owned reference and thread-owned reference. Audit both production callsites and startup-failure paths together.

## 6. ACCOUNT and TUN lifetime

NewClientSessionEx retains s->Account = account. ClientThread may access Account while it is alive and writes s->Account->ClientSession = NULL at exit. Thus the safe order is: StopSession (join Cedar client thread) -> VLanAndroidFree (join Android bridge workers while SESSION is alive) -> ReleaseSession -> CiFreeAccount.

The Android pump performs poll/read/write on v->TunFd. VLanAndroidFree does not close this fd. Kotlin owns the ParcelFileDescriptor and must not close/replace it until the native pump has joined.

## 7. Runtime and connect admission observations

JNI uses one static CEDAR pointer, one g_v and one g_lock. nativeInit and nativeRelease themselves do not use g_lock or enforce that no session is active. nativeRelease calls ReleaseCedar, FreeCedar and FreeMayaqua. The pinned Kotlin wrapper serializes initOnce with synchronized(this), and VpnEngine uses one worker thread for session attempts. The wrapper/service path does not call nativeRelease during normal operation.

nativeConnect publishes g_v only after it has created the adapter, started the Cedar session, taken the extra session reference and started the Android bridge worker. The single Kotlin worker reduces concurrent calls in the sample, but the JNI entry point is not independently safe for concurrent nativeConnect callers. VpnM's process-wide connect admission remains necessary.

### 7.1 Official Kotlin worker and stop-thread boundary

Pinned VpnEngine.kt starts one dedicated worker thread for workerMain() when a connection is admitted. The normal connect, status/configuration polling and steady-state monitoring are performed from this worker. Its finally block disconnects any remaining native handle before closing the retained TUN descriptor. This establishes a useful ownership rule: the TUN descriptor must outlive the native bridge reader, and cleanup belongs to one worker exit path.

However, ACTION_STOP and ACTION_REVOKE are handled on the Android service command thread. They set stopRequested/generation and call SeNative.disconnectOnce(), which can enter nativeDisconnect from that command thread while workerMain is polling or sleeping. Thus the sample is not a literal single-thread-only JNI model: it relies on the native g_lock serialization and the Kotlin disconnectOnce monitor for the relevant shared state. WorkerMain also has direct nativeDisconnect paths, so the exact lock/handle contract must be preserved during any refactor.

**Architecture implication:** VpnM should model the session as a serialized actor/state machine with one lifecycle owner and explicit commands (CONNECT, INTERRUPT, DISCONNECT, REVOKE), rather than assuming Android Service callbacks and the native worker execute on the same thread. The actor may accept an interrupt signal from another thread, but only the owner should perform final destroy/release after all native and adapter workers have joined. TUN close is a later phase, never an immediate side effect of ACTION_STOP.

## 7.2 TUN descriptor publication is a separate synchronization problem

Pinned official se_jni.c implements nativeSetTunFd as a direct call to VLanAndroidSetTunFd((VLAN_ANDROID *)handle, fd); it does not take g_lock or verify that the handle still equals g_v. In pinned VLanAndroid.c, VLanAndroidSetTunFd drains the newly supplied fd and then writes v->TunFd = fd.

The Android main pump is already started by VLanAndroidStart before nativeConnect returns. Its loop reads v->TunFd at several sites (around VLanAndroid.c lines 882, 903, 909 and 984): it checks whether the descriptor is negative, copies it into pollfd, calls read(v->TunFd), and writes through v->TunFd. The field is a plain int in VLAN_ANDROID, and the pinned source shows no common lock or atomic access around these reads and the setter write.

Therefore the first TUN attachment can race with the running pump's reads. This is not merely the handle-versus-disconnect issue: even if Kotlin serializes nativeSetTunFd against nativeDisconnect, the pump thread is an independent concurrent reader. Under the C memory model, unsynchronized concurrent read/write of this field is a data race. A narrow attach-vs-disconnect race is also possible for any caller that does not serialize the raw handle, because nativeSetTunFd does not validate g_v under g_lock.

**Classification:** source-proven unsynchronized access pattern when the descriptor is attached after VLanAndroidStart; runtime impact and manifestation still require native instrumentation. The current VpnM Kotlin lifecycle implementation serializes attachTunFd and stopAndJoinWorkers through its lifecycle lock, which protects against those two JNI calls racing each other, but it does not by itself synchronize the native pump's reads of v->TunFd.

**Fix direction to evaluate:** either (a) make TunFd an explicitly atomic descriptor field and use acquire/release loads/stores consistently at every read/write site, with a documented single-assignment/no-close-before-join contract; or (b) add a dedicated descriptor lock and take a stable fd snapshot under that lock at every pump use, while ensuring the fd cannot be closed/replaced until the pump has stopped using the snapshot. Do not mix atomic and non-atomic accesses. If future reconnects replace the fd while the pump is active, an atomic integer alone is not sufficient to prevent close/reuse of an fd number; use a stronger ownership/handoff barrier.

The setter's stale-queue drain should remain before publication, so the pump cannot consume old queued packets before the drain completes. Test first attachment while the pump repeatedly checks/waits on TunFd, attachment during poll, and stop racing with attach. Add TEARDOWN-12 for these barriers before choosing the implementation.

## 8. Required deterministic tests

| ID | Scenario | Required assertion |
|---|---|---|
| TEARDOWN-01 | Main pump paused before reading s->ConnectSucceed; disconnect begins | SESSION remains allocated until pump is released and joined |
| TEARDOWN-02 | IPv6 gate paused before reading v->Session->Halt; disconnect begins | SESSION and VLAN remain allocated until gate exits |
| TEARDOWN-03 | Main pump blocked in DHCP wait; disconnect | halt tubes wake it and join completes |
| TEARDOWN-04 | Pump in TUN poll/read/write; disconnect/revoke | worker exits before Kotlin closes TUN fd |
| TEARDOWN-05 | Session thread stopped while pump remains active | ReleaseSession is deferred until pump and gate joins finish |
| TEARDOWN-06 | Startup failure immediately after VLanAndroidStart | partial-start cleanup follows the same safe order |
| TEARDOWN-07 | Android Session connect fails immediately after NoticeThreadInit | caller/bridge reference is reserved before ClientThread can perform its final releases |
| TEARDOWN-08 | Repeat connect/disconnect 100+ cycles | no UAF, double-free, leaked threads or refcount drift |
| TEARDOWN-09 | Disconnect races with status polling | getter sees either a live object or disconnected state, never freed memory |
| TEARDOWN-10 | Runtime release requested with active/connecting session | release is rejected or waits for all sessions and callback workers |
| TEARDOWN-11 | Desktop NewClientSessionEx returns while ClientThread exits before r->ClientSession publication | account field is never republished with a freed SESSION; account lock and worker exit are coordinated by a real shared ownership protocol |
| TEARDOWN-12 | Attach TUN fd while Android pump is running; race attach with disconnect | all pump reads observe a valid published fd or the pre-attach sentinel; no data race, stale fd use or close-before-join |

For host-native runs, use ASAN and TSAN where supported. Android instrumentation should add explicit worker barriers and event logs; a high-volume loop without barriers is stress testing, not deterministic proof.

### 8.1 Existing test coverage versus the required race proof

The current `SoftEtherEngine/tests/test_android_session_teardown_patch.py` is a Python source-transformation contract test. It checks that the Android teardown patch places VLanAndroidFree before ReleaseSession and CiFreeAccount, and that patching fails closed if the expected upstream text changes. It does not compile or execute Cedar's ClientThread, does not manipulate the SESSION reference counter, and cannot reproduce TEARDOWN-07 or TEARDOWN-11.

The current `.github/workflows/softether-official-jni-poc.yml` runs this Python test and applies the patch to a pinned upstream checkout before Android native builds. That proves patch shape/build integration only. The existing CI job does not provide a deterministic reference-publication race test, nor does the available evidence show an ASAN/TSAN build of this race path.

A useful deterministic seam should be placed at the ownership boundary, not as a sleep:
1. Add a test-only hook after ClientThread has acquired its thread reference and immediately before/after NoticeThreadInit.
2. Add a caller-side barrier after WaitThreadInit returns but before the caller publishes the returned pointer or takes its owner reference.
3. Force ClientThread down an immediate terminal path while the caller is held at the barrier.
4. Record every refcount transition and assert that the caller-owned reference remains alive until explicit transfer/release.
5. Run both Android and Desktop caller contracts, including the desktop account-field publication/clear ordering, under ASAN. Use TSAN as an additional check for unsynchronized field access, not as a substitute for lifetime proof.

Prefer a small test-only constructor wrapper or explicit ownership API over arbitrary delays. The test should fail deterministically against the unmodified contract and pass after a narrowly scoped ownership fix. Keep production logging and test hooks disabled in release builds.

## 9. Decisions

1. Keep VpnM teardown order: StopSession -> VLanAndroidFree/join -> ReleaseSession -> CiFreeAccount.
2. Keep the same order in normal disconnect and startup-failure cleanup.
3. Do not close the TUN descriptor until the native bridge pump has joined.
4. Preserve PACKET_ADAPTER until the Cedar session thread has stopped; preserve VLAN until its bridge workers have joined.
5. Investigate the post-return AddRef race separately; do not change refcount behavior until a deterministic test demonstrates the failing interleaving.
6. Treat native runtime init/release as a process-wide serialized lifecycle.
7. Keep this work on feature/softether-native-engine; do not merge to main.

## 10. Verification limits

This document is based on pinned upstream source and VpnM's current patch/test source. It does not claim a reproduced UAF crash, completed ASAN/TSAN run, Android physical-device race test, proof of the post-return AddRef race, or equivalence between a textual Python test and native concurrency validation.

The next engineering task is to implement deterministic native barriers for TEARDOWN-01, TEARDOWN-02 and TEARDOWN-07, then prove reference handoff before broadening protocol/performance work.

## 7.3 Packet-pump BLOCK ownership and TUN handover

The pinned `VLanAndroidThread` main data loop has one local `BLOCK *pending` and one `pending_ofs`. The ownership path is explicit in the source:

- When no block is pending, the pump obtains one from `IPCRecvIPv4()`; only if that returns NULL and IPv6 is enabled does it try `IPCIPv6Recv()`.
- A zero-sized block is freed immediately and the loop retries.
- A non-empty block becomes the pump-owned pending block. If `write(TunFd, ...)` returns a positive count smaller than the block size, `pending_ofs` advances and the same block remains owned by the pump for the next pass.
- On full completion, the pump calls `FreeBlock(pending)` and clears the pointer/offset.
- On `EAGAIN/EWOULDBLOCK`, the inner write loop stops but retains the block and offset for a later pass.
- On `EINTR`, it retries the write without dropping ownership.
- When the outer data loop exits, it calls `FreeBlock(pending)` once. Thus the inspected normal paths do not show a double-free or a leak of the one retained pending block.

This is a useful local ownership invariant, but it does not prove the IPC queues themselves are race-free or that every TUN write is atomic at packet granularity. In particular, the source treats a positive short write as a resumable byte stream. The Linux Android TUN contract and the actual descriptor behavior should be checked with a focused native/device test before changing this logic; do not silently assume that a short write can safely be resumed as a second write without packet truncation/fragmentation implications.

There is also a scheduling property worth testing: the pump always polls IPv4 first and asks IPv6 for a block only when IPv4 returns NULL. If the IPv4 receive queue remains continuously non-empty, the IPv6 receive queue can be delayed indefinitely. This is a starvation candidate, not a demonstrated production failure. A deterministic test should keep both queues populated and measure bounded service for each family before any fairness change is considered.

### 7.4 TUN FD attach/drain edge cases

The descriptor starts at `-1` in `VLanAndroidNew()`. `VLanAndroidStart()` creates the bridge pump before `nativeConnect()` returns; the Kotlin service calls `nativeSetTunFd(h, tun.fd)` later, after it has established/reused the Android interface and applied its configuration. The intended initial state is therefore that the pump repeatedly sees the not-yet-attached sentinel, then begins I/O after the setter publishes the descriptor. This confirms that the setter/pump synchronization issue in §7.2 is on the normal production path, not only an unusual reconnect path.

The setter's stale-packet drain has three additional edge cases:

1. It stops after `ANDROID_TUN_STALE_DRAIN_MAX` (512) positive reads. If more than 512 packets were queued, it publishes the fd with older packets still queued. The cap bounds handover work, but the code/comment should not be described as guaranteeing a fully empty queue in that case.
2. Any `read()` result less than or equal to zero ends the drain. That includes `EINTR` and errors other than `EAGAIN/EWOULDBLOCK`; those cases are not distinguished or retried. A signal during the drain can therefore end it early.
3. The results of `fcntl(F_GETFL)` and `fcntl(F_SETFL)` are not checked. If either fails, the code still proceeds to drain and finally publishes the fd. This can leave the pump operating on a descriptor that was not successfully made non-blocking, potentially changing its shutdown/blocking behavior.

These are source-observed robustness gaps, not evidence that they have occurred on a device. A safer future setter should validate the descriptor and non-blocking transition, retry `EINTR`, stop only on `EAGAIN/EWOULDBLOCK`, and make the bounded-drain policy explicit (either report residual backlog or reject/retry handover). Any such change must be coordinated with the pump's descriptor ownership and must not close an fd still in use.

### 7.5 Additional deterministic packet-pump tests

| ID | Scenario | Required assertion |
|---|---|---|
| TEARDOWN-13 | IPv4 and IPv6 receive queues both remain populated | IPv6 receives bounded service; no unbounded starvation under sustained IPv4 traffic |
| TEARDOWN-14 | TUN write returns EAGAIN after a partial progress sequence | The pending BLOCK remains owned exactly once, resumes at the correct offset, and is freed exactly once on completion or shutdown |
| TEARDOWN-15 | More than 512 stale packets are queued before TUN attachment | The handover contract explicitly reports or handles residual packets; it does not claim a fully drained queue |
| TEARDOWN-16 | TUN drain read is interrupted by EINTR | Drain retries and does not publish early solely because of the signal |
| TEARDOWN-17 | F_GETFL/F_SETFL fails for the supplied descriptor | The setter fails closed or returns a surfaced error; the pump is not allowed to block unexpectedly |
| TEARDOWN-18 | TUN fd is attached while the pump is in its pre-attach wait | Publication is synchronized; the pump observes a valid fd without a C data race |

For TEARDOWN-14, inject write outcomes through a test seam rather than relying on timing or a real TUN buffer filling at a convenient moment. Record BLOCK allocation/free identity and offsets. For TEARDOWN-13, instrument dequeue counts and assert a finite maximum service gap for both families. For TEARDOWN-15..18, use a fake descriptor/adapter harness where possible, then repeat the critical cases on Android instrumentation.

**Decision:** preserve the existing single-pending-BLOCK ownership model until a deterministic test finds a defect. Do not combine fairness, partial-write, drain-policy and atomic-FD changes into one patch. First add native test seams and establish the exact Android TUN write semantics; then address each issue independently.
