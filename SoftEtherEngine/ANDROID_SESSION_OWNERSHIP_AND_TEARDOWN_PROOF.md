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
- The TUN fd is borrowed from Android VpnService; Kotlin owns the ParcelFileDescriptor. The pinned upstream baseline lacked JNI handle admission and synchronized TunFd publication; the current VpnM branch adds g_lock validation, checked non-blocking setup, bounded fail-closed stale drain, release/acquire publication, worker snapshots, and close-after-join ownership.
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

## 7.2 TUN descriptor publication: upstream defect and current VpnM mitigation

The pinned upstream baseline implements nativeSetTunFd as a direct call to VLanAndroidSetTunFd((VLAN_ANDROID *)handle, fd), without taking g_lock or validating that the handle still equals g_v. The pinned VLanAndroid.c baseline drains the supplied fd and writes v->TunFd as a plain int while the already-started pump can read the same field. This is the original source-level race that motivated the VpnM patch; it must not be mistaken for the current patched branch behavior.

The current VpnM patch changes the setter/pump contract:

1. The JNI setter validates the descriptor with fcntl(F_GETFD), takes g_lock, and verifies that the adapter is still the published g_v.
2. It rejects a negative descriptor or a second descriptor for the same VLAN_ANDROID instance. It checks F_GETFL and F_SETFL and requires O_NONBLOCK.
3. Before publication it drains stale packets, retrying EINTR up to 16 consecutive times and stopping normally only on EAGAIN/EWOULDBLOCK. It may drop at most 512 queued packets; after that it probes once more. If another packet is present, attach fails closed and the descriptor is not published. EOF or other read failures also fail closed.
4. Only after preparation does the setter publish TunFd with __atomic_store_n(..., __ATOMIC_RELEASE).
5. The packet-pump worker obtains one __atomic_load_n(..., __ATOMIC_ACQUIRE) snapshot per outer pass and uses that local fd for poll/read/write. No concurrent plain TunFd reads remain in the pump.
6. nativeDisconnect takes the same g_lock, removes g_v admission, stops the Session, and VLanAndroidFree joins the packet-pump and IPv6 workers before returning.
7. Kotlin retains ownership of ParcelFileDescriptor and closes it only after nativeDisconnect/owner teardown confirms the native workers have joined.

The safety argument is the combination of handle admission under g_lock, release/acquire publication, a stable worker snapshot, worker join, and close-after-return. An atomic integer alone would not protect against close/reuse of a descriptor while a worker still uses it. The setter is intentionally one-shot for each VLAN_ANDROID instance; reconnect creates a new native adapter rather than replacing an in-use fd.

**Drain-budget tradeoff:** if the queue remains continuously busy and a 513th stale packet is observed, that probe packet is consumed and the attach is rejected. The caller must tear down/retry. This is intentionally fail-closed but may cause attach failure under sustained traffic; device testing must measure whether that condition occurs in practice.

**Validation status:** source-contract tests and the Android API24/API29 arm64 CI build passed for commit 0317a1256c36a222898f4741cbb5e7ca8bc133e6 (workflow run 50672409651). The native host packet-pump harness passed its 10 deterministic cases. This does not yet constitute ThreadSanitizer coverage of the full JNI/FD path or physical proof of descriptor lifetime on Android. See ANDROID_PACKET_PUMP_NATIVE_TEST_HARNESS.md and ANDROID_TUN_PHYSICAL_ACCEPTANCE_PLAN.md.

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

### 7.4 TUN FD attach/drain edge cases — current branch disposition

The upstream baseline starts the Android bridge pump before nativeConnect returns, so TUN attachment happens after the worker exists. This made synchronized publication necessary on the normal production path.

The current VpnM setter now addresses the source-observed gaps:
- descriptor validity is checked before use;
- F_GETFL and F_SETFL failures prevent publication;
- O_NONBLOCK is required;
- EINTR is retried up to 16 consecutive times;
- EAGAIN/EWOULDBLOCK is the normal drain-complete condition;
- the 512-packet drop budget is followed by a quiescence probe;
- a further queued packet, EOF, or unexpected read error fails closed before the release-store.

The extra probe packet is consumed before attach rejection. This is an explicit fail-closed tradeoff, not a guarantee of zero packet loss during attach. Under a continuously busy descriptor the attach can be rejected; the service must unwind and retry rather than treating it as attached.

The source-contract test guards the publication ordering and stale-drain budget. CI run 50672409651 compiled the patched native code and packaged API24/API29 arm64 artifacts successfully. Remaining evidence gaps are physical attach under realistic packet load, Android TUN write packet-boundary behavior, a real attach-vs-stop race on device, and ThreadSanitizer coverage of the complete JNI/FD lifecycle.

### 7.5 Additional deterministic packet-pump tests and disposition

| ID | Scenario | Current disposition |
|---|---|---|
| PP-01..PP-10 | BLOCK ownership, IPv4/IPv6 dequeue characterization, short-write/EAGAIN/EINTR/fatal/detach/cleanup | Host-native harness implemented and passed; see ANDROID_PACKET_PUMP_NATIVE_TEST_HARNESS.md |
| TEARDOWN-13 | IPv4 and IPv6 queues both populated | PP-08/PP-09 characterize finite scheduling cases; unbounded starvation under sustained load is not proven |
| TEARDOWN-14 | Android TUN packet boundary under positive short write | Open; host fake-writer coverage is not Android TUN evidence |
| TEARDOWN-15 | More than 512 stale packets before attach | Setter now fails closed after the additional quiescence probe; source contract and Android CI passed |
| TEARDOWN-16 | Drain read interrupted by EINTR | Setter retries up to 16 consecutive EINTR results; source contract and Android CI passed |
| TEARDOWN-17 | F_GETFL/F_SETFL failure | Setter fails closed before publication; source contract and Android CI passed |
| TEARDOWN-18 | Attach while pump is in pre-attach wait | Release/acquire publication and per-pass fd snapshot are implemented; physical race test and full JNI TSAN remain open |

For TEARDOWN-14, the required next test seam must use a real Android VpnService TUN descriptor and verify packet count, length, and boundaries while recording write return values and errno. Do not infer this behavior from desktop /dev/net/tun or the fake host adapter.

**Decision:** the deterministic host packet-pump and Android compile/package milestone is closed. Physical TUN attach/disconnect, packet-boundary behavior, and full JNI/FD race instrumentation remain separate acceptance gates.
