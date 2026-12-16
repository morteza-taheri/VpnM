# SoftEther Native Engine — TUN Integration Audit

**Date:** 2026-12-14  
**Branch:** `feature/softether-native-engine`  
**Status:** Source-level integration plan verified; runtime integration not started  
**Scope:** Reuse the official Android VLan/TUN bridge with VpnM's existing `SoftEtherVpnService` and TUN ownership.

## 1. Finding: the official core already owns the packet pump

The pinned upstream snapshot (`5be682bda753b65a24b9ee87edf336a105a9a87a`) includes:

- `src/Cedar/VLanAndroid.c/.h`: Android L3 adapter and packet pump.
- `SoftEtherVPN-Android/app/src/main/cpp/se_jni.c`: JNI lifecycle, Session, status, negotiated IPv4/IPv6 configuration, and TUN-FD attachment.
- `SoftEtherVPN-Android/app/src/main/java/org/softether/android/VpnEngine.kt`: reference Android service flow.

The adapter already translates between Cedar's packet adapter / IPC network stack and the Android TUN file descriptor. It handles DHCPv4 and IPv6 router advertisement inside the SoftEther-side IPC stack. VpnM should reuse this implementation rather than add another TUN packet-forwarding loop.

## 2. Verified upstream lifecycle and TUN-FD semantics

Source inspection of the pinned `VLanAndroid.c` confirms:

1. A new `VLAN_ANDROID` starts with `TunFd = -1`.
2. The VLan packet-pump worker waits while `TunFd < 0`; it does not read or write a missing descriptor.
3. SoftEther-side IPC/DHCP configuration is processed independently of the Android TUN read/write loop.
4. `VLanAndroidSetTunFd(v, fd)` sets the descriptor non-blocking, drains stale queued packets (bounded by the upstream constant), then stores the descriptor.
5. Once a descriptor is attached, the pump reads IPv4/IPv6 packets from TUN and sends them into IPC; packets received from IPC are written back to TUN.
6. `VLanAndroidFree(v)` stops and joins the VLan/IPv6 workers. The existing VpnM teardown patch preserves the Session and PacketAdapter until this join has completed.

This supports the upstream reference order: start the SoftEther Session with no TUN fd, wait for the hub's network configuration, establish the Android VPN interface using that configuration, then attach the resulting TUN fd with `nativeSetTunFd(handle, fd)`.

## 3. Existing VpnM integration points

The current production `SoftEtherVpnService` already provides important pieces that should be reused:

- A single existing `VpnService`; no second service should be introduced.
- `establishVpnInterface(config, session)` and `releaseVpnInterface(session)`, protected by `TunOwnershipCoordinator`.
- A selected validated physical underlay network, excluding VPN networks.
- `protectAndBindSocket(fd)`, which calls `VpnService.protect(fd)` first and then binds the same descriptor to the selected physical `Network`. Either failure is fail-closed.
- Network-change callbacks and the existing TUN/session teardown coordination.

The current official POC's `NativeSessionProbeService` is intentionally only a callback counter. It does **not** call `VpnService.protect()`, bind a real Network, establish a TUN, or forward packets. Do not treat that test service as the production adapter.

## 4. JNI facade gap closed in this checkpoint

The isolated `org.softether.android.SeNative` facade previously exposed Session start/stop/status but omitted several upstream methods required by a VpnM service integration. The facade now declares:

- `nativeGetIPv4Info(handle)`
- `nativeGetIPv6Config(handle)`
- `nativeSetTunFd(handle, fd)`
- `nativeGetConnInfo(handle)`
- `nativeResetAddressCache()`
- `nativeGetCoreVersion()`
- `nativeAddCaCert(der)`

The official JNI bridge already exports these methods in the pinned source. The official JNI CI symbol audit was expanded to require each corresponding export, so a Kotlin declaration without a matching native symbol cannot pass the build gate.

## 5. Required VpnM session sequence

The integration adapter should implement the following order under the existing process-wide native lifetime reservation:

1. Obtain the existing service's selected validated physical Network.
2. Install the socket-protection and DNS callback gates before any Cedar/Mayaqua worker can create sockets or resolve names.
3. Set hamcore/cache paths; initialize Mayaqua and Cedar exactly once for the process; create the Cedar runtime.
4. Build the account CFG from validated VpnM connection input, with explicit certificate policy. Do not inherit the upstream sample's insecure `CheckServerCert=false` default.
5. Call `nativeConnect(cfg, reuseInterface)`; retain the returned native handle immediately.
6. Poll native status until the Session is fully configured. On failure/cancellation, synchronously disconnect and join workers before clearing callback gates.
7. Read the negotiated IPv4/IPv6 values using `nativeGetIPv4Info` / `nativeGetIPv6Config`. Reject incomplete or malformed values rather than inventing a fallback address.
8. Translate those values, profile route policy and app exclusions into VpnM's existing `ConnectionConfig`.
9. Establish the TUN through `SoftEtherVpnService.establishVpnInterface(config, sessionId)`.
10. Pass the TUN descriptor's FD to `nativeSetTunFd(handle, fd)`. The service/TUN ownership coordinator remains the owner of the `ParcelFileDescriptor`; native code borrows its FD.
11. Keep the descriptor open for the whole native pump lifetime. On stop: `nativeDisconnect(handle)` must finish its Session stop and VLan/IPv6 worker joins before `releaseVpnInterface(sessionId)` closes the descriptor.
12. Only after native workers are confirmed stopped may the DNS/socket callback gates be cleared and their JNI global references released. Release Cedar/Mayaqua only when no other process-global owner or native operation remains.

## 6. Critical constraints and unresolved checks

- The unpatched upstream `nativeSetTunFd` directly dereferenced the handle and returned no result. The VpnM CI patch now validates the fd, verifies the handle is the current live adapter under the same native mutex used by disconnect, and returns a JNI boolean only after the TUN adapter accepts and publishes the descriptor. The Kotlin owner must still serialize attach vs disconnect and never attach a stale handle.
- The TUN FD is borrowed by native code. Do not close the service-owned `ParcelFileDescriptor` until `nativeDisconnect` has returned successfully.
- The current `ConnectionController` is designed around the legacy `SoftEtherClient` protocol and its own data-forwarding loops. The official engine must use a separate controller/adapter path; do not run both packet pumps against the same TUN.
- The existing service's `selectedPhysicalNetwork` is private. A narrow internal accessor or a service-owned callback registration is required; do not silently bind to the process default network.
- TUN builder behavior must be compared field-by-field with the official reference: IPv4/IPv6 addresses, default/split/manual/ignored routes, DHCP classless routes, DNS policy, MTU and per-app routing.
- The current official real-server test requests DHCP but does not attach TUN. The current lifecycle probe uses loopback and no external network. Neither proves packet forwarding.
- The upstream Android sample has certificate-verification defaults that VpnM must override through its explicit trust policy. The real-server test's self-signed test profile is not a production policy.
- A full native runtime owner must serialize process-global Cedar/Mayaqua initialization, session handle ownership, cancellation during connect, disconnect/join, and release. The existing `OfficialSoftEtherAndroidSessionOwner` is still a composition prototype and is not yet connected to `SoftEtherVpnService`.

## 7. Acceptance gates

1. CI verifies the newly exposed JNI declarations and exported symbols for API 24 and API 29.
2. Device test confirms the real `SoftEtherVpnService.protectAndBindSocket` callback is invoked for native TCP and ephemeral UDP sockets, with fail-closed behavior on protection/binding failure.
3. Real SoftEther server test reaches authenticated/configured status and obtains valid DHCP information.
4. Device integration establishes exactly one VpnM TUN and attaches its FD to VLanAndroid.
5. Bidirectional packet test verifies app-to-tunnel and tunnel-to-app traffic, DNS, split routing and app exclusions.
6. Stress tests cover connect cancellation before/after handle publication, TUN attach vs disconnect, network handover, repeated reconnect, service destruction, and native worker/resource census.

**No production integration, backend switch, or change to the production app source set is authorized by this audit.**


## 8. Isolated TUN adapter checkpoint — 2026-12-14

The latest validated CI checkpoint on this branch completed successfully before the adapter addition:

- Official JNI builds: API 24 and API 29 passed.
- Android Pro build: unit tests, split-routing/SoftEther tests, instrumentation-test compilation, and ARM64 Debug/Release APK builds passed.
- The lifecycle/TUN coordinator tests passed, including the concurrent attach-vs-stop barrier and retry behavior after disconnect/release failures.

A new platform-neutral `OfficialSoftEtherNativeTunOperationsAdapter` now bridges the existing TUN coordinator to a narrow JNI interface and a service-supplied TUN release callback. Its ownership rules are:

- It borrows the current service-owned FD; it never closes a descriptor.
- It rejects a stale FD before JNI attachment.
- It treats a normal return from synchronous `nativeDisconnect` as the native join barrier; an exception propagates so the coordinator retains the TUN and permits retry.
- The service release callback is reachable only after the coordinator's disconnect barrier.
- A partial/throwing JNI attach is still treated as an attempted publication; coordinator teardown disconnects before releasing the service descriptor.

Four adapter tests were added for borrowed-FD attachment, stale-FD rejection, disconnect retry, and partial attach failure. The new commit's CI runs are in progress; these new tests and adapter are **not yet certified** until those runs complete.

This adapter is still not instantiated by `SoftEtherVpnService`. The remaining integration blockers are unchanged: a concrete process-global Cedar/Mayaqua native-session owner, negotiated-network-to-`ConnectionConfig` mapping, a safe service accessor for the selected physical Network and session-owned TUN release, and real-device bidirectional packet-forwarding tests.


### Additional service-shutdown ordering blocker

A closer read of the current `SoftEtherVpnService.onDestroy()` exposed an important integration hazard: it currently calls `tunOwnership.releaseAll()` and unregisters the physical-network callback before asynchronously invoking the legacy controller's `destroyResources()`. That ordering belongs to the current legacy lifecycle and must **not** be reused unchanged for the official VLanAndroid engine.

Before the official engine is wired, service destruction must gain an awaited, bounded native-owner shutdown barrier on an IO dispatcher:

1. Stop/cancel new official-engine operations.
2. Run `nativeDisconnect` and wait for the patched VLan/IPv6 worker joins.
3. Clear DNS/socket callback gates only after native callback-capable workers have exited.
4. Release the service-owned TUN descriptor through its session owner.
5. Unregister/clear the selected physical Network and release process-global Cedar/Mayaqua only when no native owner remains.

If any native join cannot be confirmed, the service must retain the TUN and callback owners rather than closing resources underneath native workers. This requires a service-destruction policy that can represent unresolved retained ownership; it is not implemented by the current legacy `releaseAll()` path.


## 9. Checked TUN-FD publication checkpoint — 2026-12-14

A source audit found that upstream `nativeSetTunFd` returned `void` and silently accepted invalid/stale handles because `VLanAndroidSetTunFd` also returned `void`. That was not a sufficient success contract for the TUN coordinator: it could mark the interface attached even if native code had not accepted the descriptor.

The new isolated patch `SoftEtherEngine/patches/apply_android_tun_fd_validation.py` changes the pinned disposable upstream checkout as follows:

- `VLanAndroidSetTunFd` now returns a boolean and rejects null adapters, negative/already-published descriptors, failed `F_GETFL/F_SETFL`, interrupted reads are retried, and unexpected read failures do not publish the fd.
- JNI checks `F_GETFD`, confirms the supplied handle is still `g_v` while holding `g_lock` (the same lock used by `nativeDisconnect`), and returns `JNI_TRUE` only when the VLan adapter reports successful publication. The same patch changes `nativeDisconnect` to return `JNI_TRUE` only after `StopSession`, VLan/IPv6 worker joins, Session release and Account release complete; a stale/mismatched handle returns `JNI_FALSE` instead of looking like a successful no-op.
- Kotlin `SeNative.nativeSetTunFd` and `nativeDisconnect` now return Boolean. The platform-neutral adapter records the handle as attached only when JNI returns true and releases the service TUN only when JNI confirms the exact handle's teardown; false results and exceptions retain ownership for retry.
- Host patch tests verify the exact upstream anchors and fail-closed behavior. Kotlin tests cover native attach rejection, false disconnect results, exception retries, and descriptor-release ordering.

The patch is applied only in the isolated official JNI CI workspace; the pinned upstream submodule and production source remain unchanged. The JNI build workflow now runs the patch test and applies the patch before compiling both API 24 and API 29 variants. This does not yet prove real-device TUN packet forwarding.


## 10. Process-wide ownership requirement

The existing app already has `NativeLifetimeRegistry.process`, a process-wide, fail-closed reservation used by the legacy SoftEther `ConnectionController` to prevent overlapping native operations. The official engine must acquire the same registry before its first Cedar/Mayaqua or session JNI call and retain that lease through confirmed `nativeDisconnect` completion. It must not create a second independent native slot: otherwise a legacy attempt and the official engine could overlap even though each controller is internally serialized. The official owner must release the shared lease only after its exact native handle has returned a confirmed disconnect result and callback/TUN cleanup has completed. A timeout is not release evidence.


## 11. Shared process lease must be strict for the official runtime

The existing `NativeLifetimeRegistry.process` is the correct shared admission point, but its legacy `tryAcquire()` intentionally has two recovery soft-bounds (CONNECTING and TEARDOWN). Those bounds may release an unresolved legacy attempt after a long timeout because the legacy engine otherwise becomes permanently unusable. That policy is **not** safe for the official Cedar/Mayaqua owner: native callbacks, VLan/IPv6 threads, or process-global state may still be live after a Kotlin deadline.

A strict lease path has therefore been added to the same registry:

- `tryAcquireStrict()` refuses every existing owner, including a legacy owner that has crossed a legacy soft-bound; only confirmed teardown permits transfer to the official engine.
- While a strict lease is active, legacy `tryAcquire()`, explicit stale-teardown reclamation, and lease-less legacy teardown cannot evict it.
- The strict lease is released only by its own `confirmTeardown(lease)` after the official native disconnect has positively confirmed all worker joins and cleanup.
- Legacy acquisition/recovery semantics remain unchanged for non-strict leases.

The new registry tests exercise strict-vs-legacy admission in both directions, both timeout phases, explicit reclamation, and lease-less release. The official session owner is still not wired to this lease; that remains a required integration step before any service-level rollout.


## 12. Strict lease lifecycle contract — 2026-12-14

The isolated `OfficialSoftEtherLifecycleCoordinator` now accepts an `OfficialSoftEtherProcessLease` contract. Its ordering is explicit:

1. Acquire the process lease before installing either callback gate or entering native code.
2. Mark native entry immediately before `startNativeSession` and mark the lease connected only after startup succeeds.
3. Mark teardown before stopping native workers.
4. Require `stopAndJoinNativeWorkers` to succeed before clearing DNS/socket callback gates.
5. Confirm/release the process lease only after worker joins and both callback cleanups succeed.

A failed native join, callback cleanup, or lease release leaves the lifecycle in `FAILED_RETAINED` and retains ownership for retry. Failures in lease phase-marker calls also prevent reporting a successful start; a failed native-entry marker prevents JNI startup entirely. The Android composition `OfficialSoftEtherAndroidSessionOwner` now requires an explicit lease dependency; it has no default no-op lease. The coordinator has no default lease implementation: every caller, including tests, must pass an explicit lease implementation. The Android owner therefore cannot be accidentally instantiated with an implicit no-op reservation.

Lifecycle coordinator tests cover successful ordering, acquisition rejection before callback/native work, retained ownership after failed join, callback-clear retries, failed lease confirmation and retry, and concurrent start/stop. Three additional lease-ordering/admission/retry tests were added after the first CI checkpoint. The concrete `NativeLifetimeRegistryOfficialProcessLease` adapter now bridges the contract to `NativeLifetimeRegistry.process.tryAcquireStrict()` and has tests proving strict-vs-legacy admission and release-after-confirmed-teardown. The isolated Android owner still is not instantiated with that adapter by `SoftEtherVpnService`; the remaining module/composition and service-shutdown work is still a production integration blocker. This is a lifecycle/adapter checkpoint, not production integration.


## 13. Strict lease adapter and build verification — 2026-12-14

The Android-side bridge `NativeLifetimeRegistryOfficialProcessLease` is now implemented in `SoftEtherClient`. It uses the existing process singleton and strict admission path; it does not allocate a second registry. Its JVM tests cover: strict ownership surviving the legacy CONNECTING soft bound, strict acquisition refusing an unresolved legacy owner, and a second official owner being admitted only after the first owner's matching confirmed teardown.

Verification on commit `0955b2368a16882abeb42d07f0862f6f9c755057`:

- Main Android CI: **SUCCESS**. Both `Unit tests` and `Split-routing and SoftEther unit tests` passed; instrumentation test APKs compiled and were uploaded; Pro Debug and signed Pro Release APK assembly completed.
- Official JNI library build-inclusion POC: **SUCCESS** for API 24 and API 29; Cedar/Mayaqua/VpnM JNI build, native export verification, AAR packaging, and consumer APK packaging passed for both targets.
- Official Android compatibility probes: **SUCCESS** for API 24 and API 29.
- Isolated socket-protector, native DNS callback-gate, network-scoped DNS, and Android DNS adapter compilation steps passed in Android CI.

An earlier CI run failed while compiling the new adapter test because JUnit `assertNotNull` returns `Unit`, not the asserted value. The test now uses an explicit Elvis failure expression to obtain a non-null `Lease`; the subsequent complete Android CI run above passed. The failed run is retained as diagnostic history and is not the current branch status.

### Remaining hard blockers before any production/service wiring

1. There is still no real `OfficialSoftEtherNativeSessionLifecycle` backed by the official Cedar/Mayaqua `nativeConnect`/`nativeDisconnect` lifecycle. The current Android owner takes an injected interface and remains a prototype.
2. A shared `softEtherLeaseContract` Android library module now owns the public `OfficialSoftEtherProcessLease` interface. Both the root `SoftEtherClient` module and the standalone official-runtime POC depend on that same module, and the platform-neutral lifecycle tests compile the same contract source. This removes the prior duplicate-source/type-identity problem. The actual official runtime library is still a standalone POC rather than a dependency of the production app; its owner visibility and production composition must still be integrated deliberately. The registry adapter remains in `SoftEtherClient`, where the real process singleton lives.
3. `SoftEtherVpnService.onDestroy()` still releases legacy TUN ownership before asynchronous legacy controller destruction. This is not a valid shutdown order for the official VLanAndroid runtime. Do not route official ownership through that path.
4. No real server negotiation, TUN packet forwarding, DNS over the selected physical network, IPv6 traffic, network handover, or device shutdown/restart test has yet validated the combined official session owner.

Therefore the build/test results prove the adapter contract and isolated JNI packaging compile, but **do not** authorize enabling the official engine in the app. Keep the current production engine untouched until the real native session owner, module composition, service shutdown barrier, and device-level traffic tests are complete and explicitly approved.


## 14. Shared process-lease contract module — 2026-12-14

The previous module-boundary audit found that the process-lease interface was being compiled as a source copy in the standalone official-runtime POC and separately inside `SoftEtherClient`. Although the fully-qualified names matched, separate module compilations would create distinct Kotlin types and make a direct production composition brittle or impossible without duplicate classes.

A dedicated Android library module now owns the single public contract:

- `SoftEtherEngine/android/lease-contract` defines `vn.unlimit.softether.contract.OfficialSoftEtherProcessLease`.
- The root Gradle build includes it as `:softEtherLeaseContract` and `SoftEtherClient` depends on it.
- The standalone official-runtime POC includes the same module as `:lease-contract`; its runtime AAR no longer compiles a duplicate interface source.
- The platform-neutral lifecycle test build now compiles the contract from this shared module's source directory.
- `NativeLifetimeRegistryOfficialProcessLease` implements the shared public contract while continuing to reserve `NativeLifetimeRegistry.process` through `tryAcquireStrict()`.

This resolves the contract type-identity/module-boundary issue, but it does not yet make the official runtime part of the production app. The next validation gate is the CI run for the module refactor and the three additional lifecycle tests. After CI passes, the next engineering step is to define the production Gradle dependency direction for the official runtime facade and implement a concrete native session owner without changing `SoftEtherVpnService` startup/shutdown behavior prematurely.


## 15. Pro Release and next integration design — 2026-12-14

The push-triggered Android CI run for commit `cb51a18d4e4716e1e2acb25cb06659bc127c7117` has completed successfully (run `49308424971`). The `build-pro` job confirms:

- Unit tests and split-routing/SoftEther tests passed.
- SoftEther instrumentation APK compilation and artifact upload passed.
- Pro Debug APK assembly passed.
- ARM64-compatible Pro Debug APK assembly passed.
- Pro Release APK assembly and signed ARM64-compatible Pro Release APK build passed.
- Signed Pro APK artifact upload passed.

The run produced these non-expired artifacts: `vpnm-pro-arm64-android8-release-apk`, `apk-pro`, `vpnm-pro-debug-apk`, `vpnm-pro-arm64-android8-debug-apk`, `softether-instrumentation-apks`, and `unit-test-reports`. These are CI artifacts, not a published GitHub Release. This confirms the previously pending Release build is complete; it does not change the native-tunnel acceptance status.

A new architecture decision record, `docs/SOFTETHER_OFFICIAL_SESSION_TUN_DESIGN.md`, now specifies the single-owner model, start/stop ordering, Gradle dependency direction, TUN descriptor borrowing, service-destruction barrier, and required device test matrix.

### Additional lifecycle finding

The existing `OfficialSoftEtherLifecycleCoordinator` enforces strict process-lease acquisition, native worker stop/join, DNS/socket callback clearing, and lease confirmation. However, it currently has no explicit `releaseNativeRuntime` operation between callback clearing and process-lease confirmation. The official runtime facade exposes `nativeRelease()`, so this missing stage must be represented and tested before a concrete runtime owner is composed. It must be idempotent and must not run until the exact Session has stopped and both callback gates have cleared.

### Current gate

The next code change should be the lifecycle-contract extension for explicit Cedar/Mayaqua runtime release, with failure-retention and retry tests. Only after that contract passes should the native session implementation be composed into the Android owner. The root Gradle module boundary must be refactored one-way; the standalone POC cannot simply be included unchanged because it compiles selected `SoftEtherClient` sources into its own AAR.

No production service wiring, engine switch, or `main` change was made in this checkpoint.


### Runtime-release lifecycle contract implemented — 2026-12-14

The lifecycle contract now has an explicit `releaseNativeRuntime()` stage. The coordinator marks runtime release as pending before entering the native-start operation (so partial initialization and thrown startup are covered), then enforces:

`stop/join native workers → clear DNS callback → clear socket callback → release Cedar/Mayaqua runtime → confirm strict process lease`.

A failed runtime release leaves the lifecycle in `FAILED_RETAINED`, keeps the strict lease held, and permits a later retry without repeating already-confirmed worker joins or callback clears. The Android composition delegates this stage to the native-session lifecycle interface's required `releaseRuntime()` method. A focused test covers release failure, lease retention, and successful retry; the lease-ordering test now asserts runtime release occurs after both callback gates and before lease confirmation.

This is a lifecycle-contract implementation only. There is not yet a concrete `releaseRuntime()` implementation invoking `SeNative.nativeRelease()`, and no service integration has been added. The push-triggered CI matrix for the latest lifecycle-contract commits is running; certification is pending its result.


## 16. Native Session connection gate and TUN release barrier — 2026-12-14

The isolated `OfficialSoftEtherNativeSessionLifecycleImpl` now retains the native handle before polling `nativeGetStatus()` to a finite deadline. It reports startup success only after native status 1 and successful validation/mapping of the negotiated IPv4/IPv6 interface configuration. Native status 2/3, an unknown status, a timeout, or a malformed negotiated configuration fails closed while retaining any published handle for the lifecycle coordinator's disconnect/join cleanup. A guarded `attachTunFd(fd)` method is available only after the native session reaches the configured state; the descriptor remains borrowed and service-owned.

A further teardown gap was closed in `OfficialSoftEtherLifecycleCoordinator`: after native workers have positively joined, it now calls a session-scoped `releaseTunDescriptor()` barrier before clearing DNS/socket callbacks, releasing Cedar/Mayaqua, and confirming the strict process lease. A false/throwing TUN release retains the callbacks, native runtime obligation and strict lease; retry does not repeat a confirmed native join. `OfficialSoftEtherAndroidSessionOwner` now requires the host to supply the session-scoped TUN release callback explicitly rather than silently assuming descriptor cleanup.

JVM tests now assert the order `native join → TUN release → DNS clear → socket clear → native runtime release → strict lease confirmation`, including failed TUN release and retry.

This is still an isolated composition boundary. The service has not yet supplied its real `TunOwnershipCoordinator` callback, established the TUN, or invoked `attachTunFd()` from a session-scoped service path. No production service wiring or engine switch has occurred. CI for the current changes is pending.


## 17. Full Android CI result and start-cancellation audit — 2026-12-14

The push-triggered Android CI run for commit `aa3ca729f9c8f2f766a4013bac46051e7a4e11b2` (run `49362624157`) is now complete:

- Isolated socket-protector lifecycle tests: passed.
- Native DNS callback-gate lifecycle tests: passed.
- Network-scoped DNS tests and Android adapter compilation: passed.
- Unit tests and split-routing/SoftEther tests: passed.
- SoftEther Android instrumentation APK compilation and upload: passed.
- Pro Debug APK, ARM64-compatible Debug APK, Pro Release APK, and signed ARM64-compatible Pro APK: built and uploaded successfully.
- GitHub Release publishing, AAB bundling, and per-ABI release publishing steps were skipped. No release was published.

The run uploaded the following non-expired artifacts (all expire 2027-03-14):

- `softether-instrumentation-apks` — artifact ID `16797470245`.
- `vpnm-pro-arm64-android8-release-apk` — artifact ID `16797006262`.
- `vpnm-pro-arm64-android8-debug-apk` — artifact ID `16796755704`.
- `apk-pro` — artifact ID `16797736481`.
- `vpnm-pro-debug-apk` — artifact ID `16796595697`.
- `unit-test-reports` — artifact ID `16796375827`.

These are CI artifacts, not a public release and not evidence of a successful live VPN session.

### Newly identified cancellation race

A source-level review of `OfficialSoftEtherNativeSessionLifecycleImpl.start()` and `OfficialSoftEtherLifecycleCoordinator` found that startup currently holds the native-session monitor while calling `nativeConnect` and polling status. The coordinator also serializes `start()` under its own lock and explicitly returns false when `stop()` arrives in `STARTING`.

Consequently, a service stop/cancellation request during connection setup cannot currently request cancellation through the owner. It may be delayed until the startup operation returns (up to the configured connection deadline), and a naive concurrent stop must not be treated as successful teardown. This is a correctness gap for service destruction and reconnect races, even though the existing lifecycle unit tests pass.

Required correction before service composition:

1. Add a non-blocking cancellation signal that can be set while startup is in progress without acquiring the native-session monitor.
2. Check the signal before native initialization, immediately after `nativeConnect` publishes a handle, and during every status-poll iteration.
3. Ensure a published handle remains owned and is disconnected/joined by the normal cleanup path; cancellation must never clear callbacks or release TUN/runtime/lease early.
4. Give the lifecycle coordinator an explicit STARTING-cancellation transition. It must wait for the start operation to reach a safe checkpoint and then execute the ordinary teardown barriers; a false return from a concurrent stop is not a completed shutdown.
5. Add deterministic tests for cancellation before JNI entry, while polling, immediately after handle publication, and cancellation racing with a successful status transition.

### Test-host boundary reconfirmed

The consumer POC currently declares `NativeSessionProbeService`, an ordinary Android `Service` used only to expose a loopback callback counter. Its manifest does not declare a `VpnService`, VPN service permission, or foreground VPN service type. The real-server instrumentation test explicitly documents that it does not establish TUN. Thus the successful instrumentation APK compilation must not be described as VpnService/TUN integration.

The next implementation checkpoint is the cancellation-safe lifecycle transition and its tests. After that, build a dedicated test-only `VpnService` host in the isolated official-runtime module, with its own explicit test package and strict lease, and exercise negotiated address → `Builder.establish()` → borrowed FD attach → worker-join-before-close. Keep the existing production `SoftEtherVpnService`, production source sets, and `main` unchanged until real-device bidirectional traffic tests pass.


### Cancellation-signal implementation checkpoint

The first corrective implementation is now on this branch:

- `OfficialSoftEtherNativeSessionLifecycle` exposes `prepareForStart()` and a non-blocking `requestCancellation()`.
- `OfficialSoftEtherAndroidSessionOwner.stop()` raises the cancellation signal before entering the coordinator's serialized stop path. The signal does not acquire the native-session monitor.
- `OfficialSoftEtherNativeSessionLifecycleImpl` stores the signal in an `AtomicBoolean`, checks it before native startup, after CFG creation, immediately after publishing the native handle, and during each status-poll iteration.
- The cancellation flag is reset only when the owner has admitted a fresh start. A cancelled or partially initialized attempt still follows the normal coordinator cleanup sequence; no callback, TUN, runtime, or process lease is released by the signal itself.

Implementation commits: `99e41683834e7ccfc52a24d8e3a98c82bf9f582f` and `8e076e15d631d99b052bd8b23a07056101c7186b`.

CI for the latest commit is currently running: Android CI is pending allocation, while the official JNI build and API 24/API 29 compatibility probes are in progress. The cancellation change is **not certified yet**. The current JNI `nativeConnect` call itself remains synchronous; cancellation is observed as soon as that call returns, and a returned handle is retained for ordinary disconnect/join cleanup. A future native-level interrupt would be needed to abort a `nativeConnect` implementation that itself blocks for a long time.


## 18. Cancellation regression tests added — 2026-12-15

Added deterministic coordinator regressions in `OfficialSoftEtherLifecycleCoordinatorTest`:

- `cancellationDuringNativeStartFailsStartAndRunsFullCleanup`: blocks the fake native-start operation, raises a lock-free cancellation signal from the competing test thread, then verifies startup is rejected and cleanup proceeds in strict order through native join, DNS/socket callback clear, and runtime release.
- `cancellationDoesNotReleaseResourcesWhenNativeJoinFails`: models a cancelled/partially-started native attempt whose join cannot be confirmed; verifies the coordinator enters `FAILED_RETAINED` and does not clear either callback gate.

These tests validate coordinator cleanup behavior under cancellation and failed join. They do not execute the concrete JNI adapter or prove interruption of a blocking `nativeConnect`; that limitation remains. The latest code/test commit is `bc6f41d126d761446686c3671180558e8cd4bcfb`; CI result is pending.


### Real-server instrumentation teardown hardening

A source audit of `SoftEtherRealServerIntegrationTest` found that its previous `finally` block called `nativeDisconnect(handle)` twice and `nativeRelease()` twice, and released Cedar/Mayaqua before clearing the DNS/socket callback gates. This was unsafe and did not match the lifecycle contract.

The test now:
1. calls `nativeDisconnect` once and requires a positive worker-join result;
2. retains the service binding and callback gates if worker termination is not confirmed;
3. clears DNS and socket callback gates only after the worker join;
4. calls `nativeRelease` once, only after both callback gates have cleared;
5. fails explicitly if any ownership barrier or runtime release remains unresolved.

This is a source-level correction only. The real-server instrumentation test has not yet been executed against a live server/device, and CI for commit `a207b74a08e64b6259ca85f24f8da72b9c747dd3` is queued.

## 19. Test-only VpnService composition audit — 2026-12-15

The dedicated `OfficialSoftEtherTestVpnService` is now present on the isolated branch and is declared separately from the production service. A source review confirms the intended high-level sequence:

1. refuse startup unless Android VPN consent is already granted;
2. select a validated, non-VPN physical underlay;
3. acquire a session-scoped TUN ownership claim;
4. start the official native Session and require configured status plus a valid negotiated IPv4 address/prefix;
5. establish the Android TUN with the negotiated address and default IPv4 route;
6. borrow the service-owned descriptor for `nativeSetTunFd`;
7. on stop, join native workers before releasing the service descriptor, then clear callback gates, release Cedar/Mayaqua, and confirm the process lease.

The service uses `protectAndBindSocket` to protect each native outbound socket and bind that same socket to the currently selected physical `Network`. A missing underlay, failed protection/bind, absent VPN consent, failed TUN establishment, rejected native attachment, or unconfirmed cleanup fails closed. The TUN descriptor remains owned by the Android service; the native layer receives only its integer fd.

### Current CI result

For commit `1e7964a186fe924a0146a809815d55de4134e868`, all four push-triggered workflows completed successfully:

- Android CI: run `49485055076`.
- Official JNI build-inclusion POC (API 24 and API 29): run `49485055039`.
- API 29 compatibility probe: run `49485055016`.
- API 24 compatibility probe: run `49485055010`.

These results certify compilation and the configured automated test/probe matrix only. They do not certify VPN consent interaction, a live SoftEther server session, a successful Android TUN attach on a device, bidirectional packet flow, DNS reachability through the tunnel, or long-duration stability.

### Remaining service-level risks and acceptance gates

- `nativeConnect` remains a synchronous JNI call. The cancellation flag is lock-free and checked immediately after JNI returns, but cannot interrupt a native call that remains blocked. A native-side cancellation/timeout mechanism is still needed for a hard upper bound on stop latency.
- The network callback currently calls `owner.onSelectedPhysicalNetworkChanged()` while holding the service's `networkLock`. No lock cycle was demonstrated in this review, but the callback crosses into a synchronized owner while holding a service lock. Before production composition, move owner notification outside that lock and add a deterministic ordering/race test so a network callback cannot stall unrelated network-state operations during native startup.
- `onDestroy()` schedules teardown asynchronously on the service's single-thread executor and returns immediately. This is not yet a verified destruction barrier: if destruction occurs during a blocking startup or cleanup, Android may proceed with service destruction before the queued teardown confirms worker joins and resource release. Add a bounded, explicit destruction protocol and tests for destroy-during-connect, destroy-during-TUN-attach, and failed cleanup retention before any production wiring.
- The existing test-only service is IPv4-only (`useIpv6=false`, IPv4 default route). IPv6 routing, DNS, and leak-prevention acceptance remain out of scope and must not be inferred from the current IPv4 path.
- The service's `RUNNING` status currently means native session configured and TUN fd accepted by VLanAndroid. It is not proof of successful bidirectional application traffic. Add a packet-level acceptance probe (both directions, plus DNS and underlay-loss recovery) before calling the tunnel operational.

No production `SoftEtherVpnService` wiring, engine switch, merge to `main`, or real-server success claim is authorized by this checkpoint.

## 20. Service callback ordering and destruction protocol hardening — 2026-12-15

The isolated test-only `OfficialSoftEtherTestVpnService` received a focused concurrency correction:

- Physical-network candidate mutation and selection remain protected by `networkLock`, but owner notification and `setUnderlyingNetworks()` now run outside that lock.
- A monotonically increasing network revision rejects stale callback results. A separate notification lock serializes dispatch, so concurrent callbacks cannot deliver an older selected Network after a newer one.
- `onDestroy()` raises the native cancellation signal before scheduling teardown. It waits for at most two seconds on the service thread, then performs a graceful executor shutdown. The queued teardown is not interrupted or discarded and can continue after a synchronous `nativeConnect` returns.
- If the bounded destruction wait expires or cleanup fails, the service reports a retained failure and does not deliberately close the TUN or release the strict process lease ahead of confirmed native worker termination. The process lease remains the fail-closed reuse barrier.

### Important limitation — nativeConnect is still not interruptible

The cancellation flag is observed before JNI entry, immediately after `nativeConnect` publishes a handle, and throughout native status polling. It cannot interrupt the synchronous `nativeConnect` JNI call itself. If that call blocks longer than the two-second destruction wait, Android's service callback returns while the graceful executor task remains pending. This is safer than closing resources beneath a live native call, but it is **not** a hard native-call cancellation guarantee and must not be described as one.

A native-side cancellation primitive or a proven bounded native-connect timeout is still required before production composition. Do not try to solve this by abandoning a Java Future or interrupting the calling thread: JNI/native code may continue using Cedar/Mayaqua state and callback contexts after Java stops waiting.

### Validation status

The GitHub Actions run `49488454725` was inspected: its `build-pro` job completed successfully, including socket-protector lifecycle tests, native DNS callback-gate tests, network-scoped DNS tests, unit tests, split-routing/SoftEther tests, instrumentation APK compilation, and Debug/Release APK assembly. This run is a baseline result for the commit it tested; it does not certify the service changes above.

The service changes are committed on `feature/softether-native-engine`. A fresh CI run for the resulting source revision and deterministic tests for callback ordering plus destroy-during-connect / destroy-during-TUN-attach are still required. No live server/device packet-flow test has been run. No production service wiring, engine switch, or merge to `main` has occurred.

## 21. Sticky cancellation at the Android owner boundary — 2026-12-15

A further startup race was found during the post-CI source review. `OfficialSoftEtherAndroidSessionOwner.start()` called `nativeSession.prepareForStart()`, which resets the native cancellation flag. A stop/revoke/destroy signal arriving after the owner was published but immediately before this reset could therefore be erased, allowing startup to enter JNI despite the earlier cancellation request.

Correction: the owner now keeps a per-instance sticky `AtomicBoolean` cancellation flag. `requestCancellation()` sets this flag before forwarding the non-blocking signal to the native adapter. `start()` checks it both before and immediately after `prepareForStart()`. This closes the cancellation-before-reset window; a cancellation arriving after the second check is still forwarded to the native adapter and is observed by its pre-JNI guard or subsequent cancellation checks.

An owner instance is intentionally not restartable after cancellation. A retry must construct a fresh owner/session lifecycle rather than clearing a cancellation signal on an object whose teardown may already be queued.

Validation: this source correction is committed as `1a4d22776e1310b19e6d877ef10e7abad3c34dc5`. The API 24 probe (`49495011449`), API 29 probe (`49495011360`), and dual-API JNI build (`49495011315`) all completed successfully for the preceding service revision. They do **not** validate this new owner change. A fresh Android CI run and a deterministic regression test for cancellation immediately before/during `prepareForStart()` remain required. No production wiring or `main` merge has occurred.


## 22. Service-level sticky stop admission gate — 2026-12-15

A final service-boundary race remained after the owner-level sticky cancellation fix: onDestroy() or an explicit STOP could arrive while the service was waiting for a validated physical underlay, before an OfficialSoftEtherAndroidSessionOwner existed. In that interval, owner?.requestCancellation() was a no-op; the startup task could later wake and begin native connection after the service had been asked to stop.

Correction in the isolated test service:

- Added a service-lifetime sticky stopRequested atomic gate. Both explicit STOP and onDestroy() close startup admission before attempting owner cancellation.
- Both stop paths count down networkReady, so a startup task blocked on the underlay wait is woken immediately rather than sleeping until the full network timeout.
- startTunnel() checks the gate before doing work and again after the network wait.
- The newly constructed owner is published, then the service gate is checked again before owner.start(). This publication/recheck pattern closes both orderings: if stop wins before publication, startup sees the sticky gate; if stop wins after publication, the stop callback sees the owner and sends its sticky cancellation signal. If the callback lands between publication and the recheck, the owner's own sticky cancellation flag prevents the native prepare/reset from erasing it.
- Added host-side structural regression tests covering stop admission, network-wait wakeup, ordering before native start, and destroy before owner availability.

The gate is intentionally one-way for a service instance. A stopped service instance cannot be reused for another start; Android should create a fresh service lifecycle.

### Validation and remaining limits

The source and regression test are committed on feature/softether-native-engine as service commit 69b8119c7759d1d55bb27e4c71a91f1bd43c9439 and test commit 5901e25129c3cb50f400552911f933d5ea362bd5. A fresh CI run is still required to compile the Android service and execute the new test. These checks do not prove nativeConnect interruption, live server connectivity, TUN packet forwarding, DNS correctness, IPv6 behavior, or underlay-loss recovery.

No production service wiring, engine switch, merge to main, or real-server success claim has occurred.


## 23. Native connect cancellation checkpoints — initial implementation notes — 2026-12-15

The pinned upstream Android JNI implementation confirms that nativeConnect() performs synchronous setup and starts the SoftEther Session / VLan workers; the ongoing network negotiation then proceeds on native worker threads. A Java Future timeout or Thread.interrupt() cannot safely terminate code that may still own Cedar/Mayaqua objects, a SESSION, a VLAN_ANDROID adapter, or callback contexts.

A lock-free native cancellation flag was added at the JNI boundary:

- nativeBeginConnectCancellationWindow() opens a fresh one-shot cancellation window immediately before nativeConnect().
- nativeRequestConnectCancellation() sets the flag using compiler atomic built-ins and does not acquire the session teardown mutex. The lifecycle adapter forwards requestCancellation() to this JNI signal when the library is loaded; its managed AtomicBoolean remains authoritative if JNI is not yet available.
- nativeConnect() checks the flag on entry, after Account CFG parsing, before and after VLAN allocation, before Session creation, after taking the Session ownership reference, and after VLanAndroidStart() before publishing the handle.
- When cancellation is observed after partial allocation, the patch unwinds only the objects already created. For a started Session the dependency order is StopSession -> VLanAndroidFree (stop/join packet workers) -> ReleaseSession -> CiFreeAccount. Pre-Session paths free the VLAN adapter and account without attempting Session teardown.
- Kotlin checks cancellation immediately after opening the native cancellation window and again after nativeConnect() returns. This covers the reset/request race and the final native-handle publication window; if the handle was returned despite a late cancellation, normal coordinator teardown retains ownership and joins it.

This is deliberately a **safe-checkpoint cancellation mechanism**, not asynchronous interruption of arbitrary native instructions. If a specific native constructor or startup routine blocks internally without returning to a checkpoint, the atomic flag cannot preempt that call. In that case the Java owner must continue retaining the lifecycle and wait for the native call to return before cleanup. A hard upper bound on every upstream native startup call has not been established.

Regression coverage was added in SoftEtherEngine/tests/test_android_connect_cancellation_patch.py and wired into the API 24/API 29 probes and the standalone JNI consumer build. The API 24 probe's test stage and the standalone JNI workflow's source-level tests passed on the current branch revision; native compilation and APK packaging were still running at the time this section was recorded. No live server/device packet-flow test is implied.

No production service wiring, engine switch, merge to main, or real-server success claim has occurred.


## 24. JNI connect cancellation at native ownership boundaries — 2026-12-15

The pinned official Android JNI entry point is synchronous only for native setup and VLan startup; the subsequent server negotiation/configuration proceeds in Cedar/Session and VLan workers. Interrupting the Java executor or abandoning its Future is not a safe cancellation mechanism.

A new patcher, `SoftEtherEngine/patches/apply_android_connect_cancellation.py`, adds two lock-free JNI methods to the pinned Android shim: `nativeBeginConnectCancellationWindow()` resets the per-dial cancellation gate immediately before the call, and `nativeRequestConnectCancellation()` sets it without taking the session mutex. The patch inserts cancellation checks at ownership boundaries in `nativeConnect`: before parsing, after CFG/account creation, before/after VLan allocation, before session creation, after session reference ownership is established, and after VLan worker startup. At each post-allocation boundary it unwinds only resources already acquired. Once a Session exists, cleanup follows the audited dependency order: `StopSession` → `VLanAndroidFree` (join VLan/IPv6 workers while Session/PacketAdapter remain alive) → `ReleaseSession` → `CiFreeAccount`.

The Kotlin facade already exposes the two JNI declarations and forwards stop requests best-effort; the managed AtomicBoolean remains authoritative if the library is not yet loaded. The lifecycle opens the native cancellation window, then rechecks its managed cancellation flag and restores the JNI signal if stop raced with that opening. The JNI patch is now included in the API24 CI workflow before native compilation.

### Safety boundaries and validation status

This is cooperative cancellation at explicit checkpoints, not asynchronous interruption of arbitrary Cedar/Mayaqua instructions. If stop arrives while a non-interruptible allocation or function call is executing, it is observed only at the next checkpoint. A stop arriving after `nativeConnect` returns is handled by the existing owned-handle teardown path. The JNI cancellation flag is process-global, consistent with this isolated runtime's single Cedar instance; parallel simultaneous native dials are not supported and must remain excluded.

The patcher and workflow changes are committed on the isolated branch. They have not yet been validated by a fresh CI execution or NDK compilation. In particular, the patcher's exact source anchors, C/C++ compiler acceptance of the atomic builtins, cleanup behavior under injected cancellation at each checkpoint, and repeated start/stop cycles remain to be verified. No claim is made that the real server tunnel or packet forwarding now works.

## 25. Native connect cancellation — CI and NDK validation — 2026-12-15

The duplicate patch invocation in the API 24 probe workflow was removed in commit `40771f781ad29b9f6cb756ee47ffd77ece6de6bd`. The resulting fresh runs completed successfully:

- Official SoftEther API 24 probe: run `49544569170`, job `build-api24` — success.
  - Service cancellation admission regression tests passed.
  - The pinned official SoftEther source checkout and API 24 compatibility patch completed.
  - The native connect cancellation patcher applied successfully.
  - The outbound socket-protection hooks applied successfully.
  - The pinned Android native toolchain was installed.
  - The official Android sample compiled for `arm64-v8a` / API 24, minimum SDK packaging was verified, and the compatibility APK artifact was uploaded.
- Main Android CI: run `49544569269`, job `build-pro` — success.
  - Socket-protector, native DNS callback-gate, and network-scoped DNS lifecycle tests passed.
  - Unit tests and split-routing/SoftEther tests passed.
  - SoftEther instrumentation tests compiled.
  - Debug and signed ARM64 Release APK build/package steps completed successfully.

This validates the patcher's exact anchors against the pinned upstream source, the JNI patch's native compiler acceptance in the API 24 build, and the current Android build/test matrix. The earlier duplicate-invocation failure was a workflow composition issue; the corrected workflow now invokes the patcher once.

These CI results still do not exercise cancellation at every individual native checkpoint on a physical device, establish a live authenticated session to the user's SoftEther server, or prove bidirectional application packet flow through the Android TUN. The cancellation remains cooperative: a stop signal is observed at the next explicit checkpoint and cannot preempt a native function while that function is executing.

No production service wiring, engine switch, merge to `main`, or real-server success claim has occurred.


## 26. Native connect cancellation ownership-anchor correction — dual-API build verification — 2026-12-15

The cancellation patcher was tightened to fail closed against the pinned upstream JNI ownership sequence. Its pre-Session cancellation guard now anchors on the exact transfer:

```c
v->Account = acc;
s = NewClientSessionEx(...)
```

The guard is inserted after `v->Account = acc;` and before Session creation. This ensures the partial-allocation cleanup path is exercised only after the VLAN adapter has received the Account pointer, while the Session has not yet been created. The host regression fixture was corrected to preserve the upstream ordering of `v->Session = s;`, the ownership comment, and `AddRef(s->ref)`; the fixture now models the actual pinned source sequence rather than a synthetic near-match.

### CI verification for commit `0a340a9d2c6846fa68a4e614d11009d845f4ba2d`

The branch head was verified against GitHub and both workflow runs below point to this exact commit:

- Official JNI build-inclusion POC: run `49560039375` — **SUCCESS**.
  - API 24 / arm64 job `152596931501`: cancellation patch and Kotlin wiring tests, UTF-8 boundary tests, native teardown-order tests, checked TUN-FD attachment tests, partial runtime initialization cleanup tests, Kotlin partial-initialization guard tests, and socket-probe permission/callback-order tests all passed.
  - Official Cedar, Mayaqua and VpnM JNI bridge compiled for API 24.
  - Native debug sections were stripped and runtime exports verified.
  - Native library outputs and JNI exports verified.
  - Standalone Android library and consumer APK built; AAR/APK native packaging and isolated VpnService manifest/composition checks passed.
  - API 29 / arm64 job `152596932000`: the same regression suite, native compile, JNI export verification, standalone library/consumer APK build, and packaging checks all passed.
- Official Android API 24 compatibility probe: run `49560039718`, job `152596932841` — **SUCCESS**.
  - Service cancellation admission tests passed.
  - API 24 compatibility, safe-boundary nativeConnect cancellation and outbound socket-protection patches applied.
  - Official Android sample compiled for `arm64-v8a`; packaged minimum SDK verification passed.

### Retained CI artifacts

The successful runs uploaded the following artifacts (available until the listed expiry date):

- `softether-official-runtime-api24-arm64` — artifact `16891110743`.
- `softether-official-runtime-api29-arm64` — artifact `16888956797`.
- `softether-official-android-api24-probe-arm64` — artifact `16888004928`.

All three were reported unexpired when inspected; their configured expiry is 2026-12-29.

### What this checkpoint proves — and does not prove

This checkpoint proves that the corrected ownership-anchor patch passes its source regression tests and that the patched official JNI bridge compiles and packages for API 24 and API 29. It also verifies the separate API 24 compatibility APK build. It does **not** prove cancellation can preempt an arbitrary blocking native function, nor does it prove a live authenticated server session, a physical-device TUN attachment, bidirectional packet forwarding, DNS through the tunnel, IPv6 behavior, or underlay-loss recovery.

The runtime remains isolated on `feature/softether-native-engine`. No production service wiring, engine switch, or merge to `main` has occurred.


## 27. Upstream VLanAndroidFree ownership contract — cancellation cleanup review — 2026-12-15

The pinned upstream implementation of `VLanAndroidFree()` was re-read at commit `5be682bda753b65a24b9ee87edf336a105a9a87a` to validate the cancellation patch's cleanup sequence. The function:

- sets the adapter halt flag and disconnects its DHCP wakeup tubes;
- stops and joins the IPv6 gate thread;
- waits for and releases the main VLan worker thread, if one exists;
- frees the IPC object, socket reference, tube references and adapter-owned error string;
- finally frees the `VLAN_ANDROID` allocation.

It does **not** call `ReleaseSession()`, `CiFreeAccount()`, or free the `v->Session` / `v->Account` pointers. Those are separately owned by the JNI/session lifecycle. This confirms that the cancellation patch must keep both Session and Account alive while `VLanAndroidFree()` joins adapter workers, then release them afterwards.

The patched post-Session cancellation paths use the required order:

`StopSession(s) → VLanAndroidFree(v) → ReleaseSession(s) → CiFreeAccount(acc)`

The pre-Session path after `v->Account = acc` uses:

`VLanAndroidFree(v) → CiFreeAccount(acc)`

because no Session exists yet. The upstream `NewClientSessionEx()` failure path and the `VLanAndroidStart()` failure path were also compared: both already have their own explicit cleanup branches, and the new cancellation guards do not replace or bypass those failure branches.

This is a pinned-source ownership audit, not a runtime race test. The JNI cancellation remains cooperative at explicit checkpoints; native worker termination and object destruction still require successful `nativeDisconnect` / join confirmation. No physical-device or live-server acceptance is implied.


## 28. Non-blocking underlay callback regression — final CI verification — 2026-12-15

The owner/service lock-order correction and its structural regression suite are recorded at branch commit `cb171d126b3596bb0a7fcd78657f4b41a4b9bce4`.

The regression suite verifies:
- the physical-network callback does not acquire the owner monitor held across native startup;
- startup reads and publishes the selected Network while holding only the dedicated DNS-state lock, then enters the lifecycle start;
- DNS backend invalidation is serialized with physical-network updates;
- initial `VpnService.setUnderlyingNetworks()` metadata publication shares the callback serialization lock.

All four workflows for this exact commit completed successfully:

- JNI build-inclusion POC — run `49568635740`: API 24 and API 29 arm64 jobs succeeded, including the callback regression, official Cedar/Mayaqua/JNI build, JNI export checks, AAR and consumer APK packaging checks.
- API 24 compatibility probe — run `49568635652`: succeeded; official API 24 arm64 sample APK and minimum-SDK verification passed.
- API 29 comparison probe — run `49568635748`: succeeded; official API 29 arm64 sample APK and minimum-SDK verification passed.
- Android CI — run `49568635645`: succeeded.

The following artifacts were present and unexpired at inspection time (2026-12-15):

- `softether-official-runtime-api24-arm64` — `16895771396`, 18,641,200 bytes.
- `softether-official-runtime-api29-arm64` — `16895206305`, 18,515,984 bytes.
- `softether-official-android-api24-probe-arm64` — `16893454331`, 15,653,912 bytes.
- `softether-official-android-api29-probe-arm64` — `16893482934`, 14,794,800 bytes.

These artifacts establish reproducible CI build/package outputs, not successful runtime connectivity.

## 29. Underlay selection limitation retained for runtime acceptance

The isolated test service currently builds a candidate set from validated, non-VPN networks and selects the first entry in its insertion-ordered map. Callback delivery and state publication are now serialized and stale revisions are discarded, but this policy does not prove that the chosen candidate is Android's currently preferred/default physical underlay when multiple validated transports are simultaneously available.

This is intentionally retained as an explicit acceptance limitation rather than introducing an unverified Wi-Fi/cellular preference heuristic. Before production integration, the service needs a tested underlay-selection policy for simultaneous validated networks and default-route handover, plus device-level evidence that socket protection and `Network.bindSocket()` use the intended physical network while the VPN is active.

The existing DNS resolver is network-scoped through `Network.getAllByName()`; it invalidates stale in-flight results by generation and fails closed when no eligible selected Network exists. Those properties do not by themselves validate that the selection policy chose the correct physical Network.

No live-server, packet-forwarding, default-route handover, or physical-device acceptance is claimed. The branch remains isolated and has not been merged into `main`.


## 30. Network-scoped real-server DNS probe — instrumentation compile and CI verification — 2026-12-15

The real-server instrumentation probe was strengthened at commit `9f350ee7e1747de836b69babee80be20b31efc24`:

- It selects a validated non-VPN Android `Network` (preferring `ConnectivityManager.activeNetwork` when eligible) and resolves the configured server hostname through that Network's `getAllByName()` before native startup.
- The DNS callback installed for Cedar/Mayaqua now resolves the configured hostname through the same selected `Network`, returning IPv4/IPv6 address bytes instead of a fixed synthetic address.
- The test asserts that the selected Network resolves to the configured `dns_ipv4` value and later asserts that the native DNS callback was actually invoked.
- Existing fail-closed teardown remains in place: callback gates and process-global runtime are not released unless native worker termination is confirmed.

All four workflows for this exact commit completed successfully:

- Android CI — run `49576235631`, job `152664522381`: **SUCCESS**. Unit tests, SoftEther tests, isolated network-scoped DNS tests, and the **Compile SoftEther Android instrumentation tests** step all passed. The instrumentation APKs were collected and uploaded. Debug and release APK build steps also passed.
- SoftEther official JNI library build-inclusion POC — run `49576235702`: **SUCCESS**. API 24 job `152654949108` and API 29 job `152654948392` passed native cancellation, UTF-8, teardown-order, TUN descriptor, partial-init, socket callback and non-blocking underlay callback regression tests; official Cedar/Mayaqua/JNI builds, export checks, AAR/consumer APK packaging and VpnService composition checks passed.
- Official Android API 24 compatibility probe — run `49576235687`, job `152654947692`: **SUCCESS**. API 24 arm64 sample APK build and minimum-SDK verification passed.
- Official Android API 29 comparison probe — run `49576235693`, job `152654947319`: **SUCCESS**. API 29 arm64 sample APK build and minimum-SDK verification passed.

**Verification boundary:** this CI checkpoint proves that the network-scoped DNS instrumentation test compiles and is packaged, and that the isolated native builds/package checks pass. The real-server instrumentation test was **not executed against a configured server/account or on a physical device** in these workflows. It does not establish successful live authentication, DHCP negotiation, TUN attachment, bidirectional packet forwarding, DNS through the VPN, or default-underlay correctness. The existing simultaneous-network/default-route selection limitation in section 29 remains open.

The work remains isolated on `feature/softether-native-engine`; no production engine switch or merge to `main` has occurred.


## 31. Outbound socket protection path audit — callback ownership and probe coverage — 2026-12-15

A source-level pass traced the complete Android outbound-socket path across the Mayaqua patcher, native callback gate, JNI adapter and isolated VpnService:

- The patcher inserts the IPv4 and IPv6 TCP callbacks immediately after socket creation and before local bind/connect.
- It inserts IPv4 and IPv6 UDP callbacks only for ephemeral sockets (`port == 0`), before the socket is bound. Listener sockets, raw sockets and the IPv6 capability probe remain outside these hooks.
- `VpnMProtectOutboundSocket()` admits a callback only while a registration is live, increments an in-flight count before leaving its mutex, and never holds that mutex while calling Java. Any missing registration, closing gate or callback failure returns an error to Mayaqua; the patch closes the just-created socket and fails the operation rather than allowing an unprotected socket to continue.
- The JNI adapter retains a global reference to the callback Service. Its clear operation closes callback admission and waits for in-flight Java callbacks before deleting that reference. The lifecycle owner calls it only after native workers have stopped and joined.
- The Service duplicates the native descriptor with `ParcelFileDescriptor.fromFd()`, calls `VpnService.protect()`, then calls `Network.bindSocket()` on that descriptor before returning success. Both operations must succeed; exceptions and failures are fail-closed.

**Coverage gap retained:** the deterministic native instrumentation probe currently exercises the exact IPv4 TCP connector path (`ConnectTimeoutIPv4` / `BindConnectTimeoutIPv4`) and asserts that the JNI callback was reached. The patcher and CI verify the presence and placement of all four TCP/UDP family hooks, but there is not yet a dedicated runtime callback probe for IPv6 TCP, IPv4 UDP and IPv6 UDP. This is a test-coverage gap, not evidence that those three paths fail. Add explicit family-specific runtime probes before treating all four socket classes as device-accepted.

This source audit does not prove successful socket routing on a physical device, correct underlay choice during simultaneous Wi-Fi/cellular availability, or traffic forwarding through an established VPN. Section 29's underlay-selection limitation remains open. No production engine integration or merge to `main` has occurred.


## 32. Socket-family runtime callback probes — CI verification — 2026-12-16

The socket-probe coverage gap recorded in section 31 has been partially closed in commit `49da37ccf94cfbf121419bc29e93078332bbb41e`. The isolated instrumentation suite now has the following explicit probe coverage:

- **IPv4 TCP:** exercises the patched IPv4 connector path and verifies callback reachability.
- **IPv4 UDP and IPv6 UDP:** invoke the corresponding `NewUDP4(0, NULL)` / `NewUDP6(0, NULL)` ephemeral-socket constructors. The JNI probe now returns failure when socket creation returns null; previously that condition could incorrectly be reported as success.
- **IPv6 TCP:** a dedicated JNI probe creates an `AF_INET6 / SOCK_STREAM / IPPROTO_TCP` descriptor, passes it through `VpnMProtectOutboundSocket()`, and verifies that the registered Java callback count increases. This is a direct descriptor-to-callback-gate probe. It does **not** invoke the production IPv6 TCP connector callsite; that callsite remains covered by exact-source patch anchors and native compilation, not by this direct probe.

The Kotlin facade exposes the IPv6 TCP probe, the headless instrumentation test asserts its callback reachability, the JNI export workflow checks the new native symbol, and the host-side socket-probe contract test checks the JNI/Kotlin/workflow wiring and UDP fail-closed result.

### CI results for commit `49da37ccf94cfbf121419bc29e93078332bbb41e`

All four workflows associated with this checkpoint completed with conclusion **success**:

- Android CI — run `49715621656`: socket-protector lifecycle, native DNS callback-gate, network-scoped DNS, unit and SoftEther tests passed; instrumentation APKs compiled and were uploaded; Debug and signed ARM64 Release APK build/package steps passed.
- Official JNI build-inclusion POC — run `49715621613`: API 24 and API 29 arm64 jobs passed source regression tests, Cedar/Mayaqua/VpnM JNI compilation, native export checks, AAR and consumer APK packaging, and isolated VpnService composition checks.
- Official API 24 compatibility probe — run `49715621673`: official arm64 sample build and minimum-SDK verification passed.
- Official API 29 comparison probe — run `49715621730`: official arm64 sample build and minimum-SDK verification passed.

Unexpired artifacts were present when inspected:

- `softether-official-runtime-api24-arm64` — artifact `16962490124`.
- `softether-official-runtime-api29-arm64` — artifact `16961576982`.
- `softether-official-android-api24-probe-arm64` — artifact `16960639790`.
- `softether-official-android-api29-probe-arm64` — artifact `16960684992`.
- `softether-instrumentation-apks` — artifact `16962980809`.
- `vpnm-pro-arm64-android8-release-apk` — artifact `16962608960`.

The artifacts establish that the corresponding CI outputs were produced and retained at inspection time; they are not physical-device acceptance evidence.

### Acceptance boundary

The section 31 coverage-gap statement about the absence of dedicated IPv6 TCP and UDP runtime probes is superseded by this section for the isolated test harness. The new probes verify native callback invocation and fail-closed behavior in the test composition, whose Java callback is a deterministic stub. They do **not** verify real `VpnService.protect()`, `Network.bindSocket()`, correct physical-underlay selection, or packet routing on a device. The IPv6 TCP direct probe also does not execute the production IPv6 connector callsite.

No configured real-server instrumentation run, physical-device acceptance, TUN attachment, bidirectional packet forwarding, or DNS-through-tunnel result is claimed. The simultaneous-network/default-underlay selection limitation in section 29 remains open. The engine remains isolated on `feature/softether-native-engine`; no production service wiring, engine switch, or merge to `main` has occurred.


## 33. Underlay binding race review — 2026-12-16

A follow-up review of `OfficialSoftEtherTestVpnService` found that `protectAndBindSocket()` read `selectedNetwork` without sharing the lock used by `updateSelectedNetwork()` to publish candidate changes. A network-change callback could therefore publish a replacement underlay between the socket callback's snapshot and its `protect()` / `Network.bindSocket()` operations.

Commit `acacad04f7c0e98772f9f6c8b00458728485e57f` changes the socket callback to hold `networkLock` across:
1. reading the selected physical `Network`,
2. duplicating the native descriptor,
3. calling `VpnService.protect()`, and
4. binding that same socket to the selected `Network`.

Candidate mutation and publication use the same lock, so an underlay update cannot interleave between selection and completion of the protect/bind operation. The native callback gate itself still does not hold its C mutex while calling into Java. A host-side contract assertion was added in `test_android_socket_probe_contract.py` to guard the lock scope and operation order (commits `fbbcb601c9f3bf25404a0787fd4ccda00cc2ac2b` and `75c5d69bbdbccfa8ed4c9da5b566d38ec82612b1`).

### Remaining underlay-selection limitation

This serialization fixes a stale-snapshot race; it does **not** fix or prove the selection policy. The current candidate selection still uses `candidates.keys.firstOrNull()`, which is insertion order, not a demonstrated Android default-route or preferred-underlay decision. When multiple validated non-VPN networks coexist, the chosen candidate may not be the preferred/default physical network. No Wi-Fi/cellular preference heuristic has been introduced without device evidence.

### TUN and acceptance boundary

The isolated Service currently configures the native session, obtains negotiated IPv4 parameters, creates an Android TUN with an IPv4 default route, and then attaches the service-owned descriptor to the native VLan. The source-level ownership and attachment checks do not prove that packets traverse the full path. The existing real-server instrumentation test explicitly runs without establishing Android's TUN/VpnService; it is a real-session/socket/DNS probe, not end-to-end VPN acceptance.

Still required before considering the native engine accepted:
- a physical-device run that confirms the intended underlay on Wi-Fi and cellular, including handover and simultaneous availability;
- evidence that actual sockets are both protected and bound to the intended physical `Network` while the VPN is active;
- a real-server `VpnService` run that attaches the TUN and verifies bidirectional traffic through it (not merely Service status `RUNNING`);
- DNS resolution and packet routing checks through the established tunnel, plus stop/reconnect and failure cleanup.

The native engine remains isolated on `feature/softether-native-engine`; no production engine switch or merge to `main` has occurred.


## 34. Existing-session underlay handover review — 2026-12-16

The current network-change path was traced across `OfficialSoftEtherTestVpnService.updateSelectedNetwork()`, `OfficialSoftEtherAndroidSessionOwner.onSelectedPhysicalNetworkChanged()`, and `updateSelectedPhysicalNetwork()`.

Observed behavior:
- The Service updates its selected physical `Network` for subsequent socket callbacks.
- The owner callback updates the network-scoped DNS backend.
- It does not currently stop/recreate the native Cedar/Mayaqua Session, signal an explicit transport migration, or rebind sockets that were already protected and bound to the previous `Network`.
- Android's `Network.bindSocket()` is applied when a socket is created/protected; changing the Service's selected `Network` does not retroactively move an established socket to a different network.

Therefore the lock correction in section 33 prevents a stale selection race for **new socket callbacks**, but it does not establish continuity of an already-connected SoftEther transport across Wi-Fi/cellular handover. A native session may retain a transport associated with the old underlay until it fails or is explicitly restarted. No automatic reconnect policy is claimed.

### Required handover acceptance

Before production use, test at least:
1. Start a real SoftEther session over Wi-Fi and verify bidirectional traffic.
2. Remove Wi-Fi while cellular remains validated; record whether the existing transport survives or fails cleanly.
3. Verify whether the owner detects transport loss and performs a bounded, cancellation-safe reconnect using the newly selected underlay.
4. Repeat cellular-to-Wi-Fi and simultaneous validated-network scenarios.
5. Confirm that DNS callbacks use the new underlay and that no old callback/context survives teardown.

If the current Cedar/Mayaqua session cannot migrate safely, the implementation will need an explicit owner-level stop/join/recreate policy with a bounded retry strategy; it must not simply rebind an established descriptor or start a second native Session beside the first. This policy remains unimplemented pending physical-device evidence and lifecycle design review.

No production integration or merge to `main` has occurred.

## 35. Test VpnService TUN path — source-level boundary review — 2026-12-16

A fresh review of `OfficialSoftEtherTestVpnService.kt` and
`OfficialSoftEtherAndroidSessionOwner.kt` confirms that the isolated test
service now exercises a real Android `VpnService.Builder.establish()` path
and passes the service-owned descriptor to the native VLan adapter. This is
meaningful progress beyond the callback-counter probe, but the following
limits remain explicit:

- The service is a consumer-APK test harness. The owner KDoc still states
  that it is not instantiated by the production `SoftEtherVpnService`;
  no production source-set/backend wiring has been changed.
- The test builder currently installs only the negotiated IPv4 address,
  one IPv4 default route (`0.0.0.0/0`), a configured MTU, and an optional
  explicitly supplied IPv4 DNS literal. It disables IPv6 in its native
  session. This is a narrow smoke-test profile, not VpnM's full route,
  DNS, IPv6, split-tunnel, or per-app policy translation.
- `RUNNING` is assigned after successful TUN establishment and native FD
  attachment. That proves these setup calls returned successfully; it does
  not by itself prove packets traverse the adapter in both directions.
- The real-server instrumentation test remains a distinct protocol/DHCP
  test and explicitly does not establish Android TUN. It must not be cited
  as evidence of this service path or packet forwarding.
- Underlay selection still uses the first entry in the validated non-VPN
  candidate map. The service serializes selection with new socket protection
  and binding, but established transport sockets are not migrated when that
  selection changes. A Wi-Fi/cellular transition still needs a controlled
  reconnect policy and device evidence.

Next acceptance evidence must therefore include: service instrumentation on
the target Android device; confirmation that the established TUN descriptor
is attached to the native VLan; packet counters or a controlled bidirectional
traffic probe across the TUN; DNS and route-policy checks; and Wi-Fi/cellular
handover plus teardown/reconnect stress. Until those are complete, this
isolated test harness remains an integration checkpoint, not a production
VPN backend acceptance.


## 36. Atomic TUN-FD publication and latest CI verification — 2026-12-16

A source-level race review found that the VLan packet-pump worker could start before JNI attached the Android TUN descriptor. The original code published `v->TunFd` with an ordinary store while the packet pump read the same field without synchronization. The isolated patch now applies a consistent atomic publication contract:

- `VLanAndroidSetTunFd` checks the existing descriptor with `__atomic_load_n(..., __ATOMIC_ACQUIRE)`, validates the supplied descriptor with `F_GETFL/F_SETFL`, drains stale queued packets, and publishes the accepted descriptor with `__atomic_store_n(..., __ATOMIC_RELEASE)`.
- The packet pump takes one acquire-loaded local snapshot per iteration and uses that snapshot consistently for the availability check, `poll`, `read`, and `write`; it no longer directly accesses `v->TunFd` in those operations.
- The JNI attachment path validates the OS descriptor, verifies the handle is still the live adapter while holding the same `g_lock` used by disconnect, and reports success only after the VLan adapter accepts publication. This serializes attachment against object teardown.
- The stale/already-attached guard was also changed from a plain read to an acquire atomic load. A host regression test asserts this exact guard and checks that the packet pump uses only its local descriptor snapshot.
- The stale-queue drain retries interrupted reads but fails closed after more than 16 consecutive `EINTR` results; unexpected read errors do not publish the descriptor.

### CI results for exact branch head

The above patch/test checkpoint is commit `70559571288633ee455bcffa18a6c57f7e3c652f`. All four workflows associated with this exact commit completed with conclusion **success**:

- Official JNI library build-inclusion POC — run `49747404633`: API 24 and API 29 ARM64 builds passed, including the native Cedar/Mayaqua/JNI compilation, export verification, AAR and consumer APK packaging, and isolated VpnService manifest/composition checks.
- Official API 24 compatibility probe — run `49747404650`: ARM64 sample APK build and minimum-SDK verification passed.
- Official API 29 comparison probe — run `49747404617`: ARM64 sample APK build and minimum-SDK verification passed.
- Android CI — run `49747404639`: socket-protector lifecycle, DNS callback-gate, network-scoped DNS, unit tests, SoftEther tests, instrumentation APK compilation/collection, and ARM64 Debug/Release APK build steps passed.

Unexpired artifacts were present at inspection time:

- `softether-official-runtime-api24-arm64` — 18,645,495 bytes.
- `softether-official-runtime-api29-arm64` — 18,520,460 bytes.
- `softether-official-android-api24-probe-arm64` — 15,654,059 bytes.
- `softether-official-android-api29-probe-arm64` — 14,795,130 bytes.
- Android CI also uploaded `softether-instrumentation-apks`, `vpnm-pro-arm64-android8-release-apk`, and unit-test reports.

### Verification boundary

This checkpoint verifies host-side source-patch contracts, Android native compilation, JNI export checks, packaging, and instrumentation-test compilation. The Java callback used by the isolated socket instrumentation harness remains deterministic test behavior; these results do not establish actual `VpnService.protect()` / `Network.bindSocket()` acceptance on the target device. They also do not prove a real SoftEther server login, TUN packet forwarding in both directions, DNS-through-tunnel, or Wi-Fi/cellular handover.

The service-level official engine remains a test composition and is not wired into production `SoftEtherVpnService`. The underlay-selection and established-session handover limitations in sections 29 and 34 remain open. Physical-device acceptance is still required before any production integration. The branch remains isolated; no merge to `main` or production engine switch has occurred.


## 37. Physical-acceptance controls in isolated consumer APK — 2026-12-16

The isolated consumer Activity now provides a controlled manual acceptance path without changing the production VpnM application:

- Inputs for server host, port, virtual hub, username, password, optional IPv4 DNS and MTU are collected in the test-only consumer app. The password field is cleared after the service start request and is not written to the probe-stage file or emitted by the Activity to Logcat.
- The Activity requests the normal Android `VpnService.prepare()` consent before starting `OfficialSoftEtherTestVpnService`, and exposes an explicit stop action.
- The offline CFG/JNI smoke test is refused once the Activity has requested the VPN service or Android reports an active VPN. This prevents the offline smoke test from releasing process-global Cedar/Mayaqua while the test VPN may own it. Reopen the Activity after stopping the service before running the offline test again.
- The HTTPS traffic check opens the configured HTTPS URL in a separate browser application. The consumer app's own UID is excluded from its VPN tunnel; running the request inside the consumer Activity would therefore risk a false positive. The Activity first checks that Android reports a VPN as its active default network, then launches the browser, whose separate UID is routed by the test VPN. A successful page load is the user's observable bidirectional-traffic check; launching the browser alone is not reported as a pass.
- The default probe URL is `https://1.1.1.1/cdn-cgi/trace`. The user may replace it with another HTTPS endpoint reachable from the SoftEther hub's egress. This IP-literal default does not test DNS resolution.

### Build verification

The UI and test controls are committed on `feature/softether-native-engine` at `6ae35e55d8b9146d4a4a506b07e88901325d0977`.

The API 29 arm64 JNI workflow — run `49754570475`, job `153274219189` — completed with conclusion **success**. It passed the patched official Cedar/Mayaqua/JNI build, native export verification, standalone AAR and consumer APK build, native-library packaging checks, isolated VpnService manifest checks, and uploaded artifact `softether-official-runtime-api29-arm64` (artifact ID `16978261985`, 18,527,845 bytes). The API 29 consumer application ID is `vn.unlimit.softether.engine.consumer.api29`; its minimum SDK is 24.

The API 24 JNI build, API 24/29 upstream sample probes, and main Android CI for this exact commit were still running at the time of this entry. Their outcomes must be recorded separately when they complete.

### Physical acceptance still required

The API 29 APK has not yet been installed or run on a physical device. Its successful build and manifest checks do not prove real-server authentication, TUN traffic forwarding, DNS through the tunnel, or handover. The manual test service still uses a deliberately narrow IPv4-only profile with one IPv4 default route; it is not the production VpnM route/DNS/IPv6/split-tunnel policy. It also requires a server certificate trusted by the official Cedar configuration because the test account builder keeps certificate verification enabled.

For physical acceptance, install only the isolated consumer APK, grant the Android VPN consent, connect to a permitted test SoftEther server, verify the service reaches its TUN-attached state, open the HTTPS probe in a separate browser and confirm the page loads, then stop the service and verify teardown completes. Record Logcat tag `VpnMSoftEtherTestVpn` for service lifecycle and tag `VpnMSoftEtherPOC` for the Activity. No production source-set wiring, engine switch, or merge to `main` has occurred.


## 38. Expanded CI checkpoint for test harness — 2026-12-16

The remaining workflows associated with consumer-source commit `6ae35e55d8b9146d4a4a506b07e88901325d0977` have now reported:

- JNI build-inclusion run `49754570475`: **success** for both API 24 and API 29 ARM64 jobs. Both consumer APKs passed Kotlin/Android compilation, AAR/APK native packaging checks, and isolated VpnService manifest verification.
- API 24 upstream compatibility probe run `49754570553`: **success**.
- API 29 upstream comparison probe run `49754570506`: **success**.
- Android CI run `49754570742`: still **in progress**. Socket-protector lifecycle tests, native DNS callback-gate tests, network-scoped DNS tests, patched Hev native build, and OpenSSL header build completed successfully. Unit tests and split-routing/SoftEther tests had completed successfully; instrumentation APK compilation was still running at the time of this update.

The API 29 runtime artifact remains available at GitHub Actions artifact ID `16978261985` (18,527,845 bytes). The API 24 runtime artifact is also available at artifact ID `16977578903` (18,654,097 bytes). The API 29 package is the recommended first physical test on the Android 13 / API 33 target.

These results are build and CI evidence only. No real-server login, physical TUN attachment, bidirectional HTTPS page load, or physical teardown has yet been performed. The explicit manual test boundary in section 37 remains unchanged.
