# SoftEtherEngine (isolated native-engine POC)

This directory is reserved for VpnM's new Android-native SoftEther engine.

## Direction

The engine will use the official SoftEtherVPN Cedar/Mayaqua core and provide a VpnM-owned Android/JNI adapter. It will reuse VpnM's existing `VpnService`, TUN, split-routing, DNS, and application lifecycle rather than introducing a second VPN service.

The current `SoftEtherClient` submodule remains intact as a reference and fallback during development. No production backend switch is implied.

## Current state

**Isolated native-engine POC; no production integration or backend switch.** The official Developer Edition source is pinned in `UPSTREAM.lock`; CI applies compatibility and integration probes only to disposable upstream checkouts. Official API 24 and API 29 arm64 sample builds/package checks pass, and the VpnM Android regression workflow passes on the current feature branch.

The isolated VpnM-owned components now include:
- fail-closed outbound socket callback gate and JNI adapter, with Mayaqua TCP/ephemeral-UDP hooks in the disposable build;
- forward-DNS callback gate and JNI adapter, plus a network-scoped Android resolver prototype with bounded execution and network-generation invalidation;
- a retryable lifecycle coordinator that retains callback ownership until native stop/join and callback clearing are confirmed;
- a pure Kotlin official account-CFG mapper with regression tests for anonymous, hashed-password and encrypted-password modes, endpoint/transport settings, explicit certificate policy, and IPv4/IPv6 configuration.

The official JNI consumer instrumentation now contains two distinct levels of validation. The offline CFG probe uses the official parser, serializer, password hash and `SeCfgLoadAccount` to validate VpnM-generated account profiles. A separate real-server test now calls `nativeConnect()`, requires an explicit IPv4 DHCP profile, waits for native status `1` (fully configured), and asserts DNS and outbound-socket callbacks plus teardown. The real-server test is compiled into the API 24/API 29 instrumentation APKs, but it has **not yet been executed against a configured reachable SoftEther server**; therefore authentication and DHCP are not yet proven. Its test Service only acknowledges/counts the socket callback—it does not call `VpnService.protect()` or bind the descriptor to Android `Network`, and it creates no TUN. The native session owner remains an isolated composition prototype: Cedar process-runtime ownership, negotiated configuration projection, TUN fd attachment and native worker stop/join are not integrated with `SoftEtherVpnService`.

Latest official JNI verification (2026-12-20):
- Workflow run [50639322200](https://github.com/morteza-taheri/VpnM/actions/runs/50639322200), tested source commit `b3cf99cc61646d6a2c4667efa54b3c55412dcfb2`: **API 24, API 29 consumer, and API 29 diagnostics all passed**.
- Each job completed native build, standalone AAR and consumer APK packaging checks, isolated `VpnService` manifest/composition checks, and artifact upload.
- Uploaded artifacts: `softether-official-runtime-api24-arm64`, `softether-official-runtime-api29-arm64`, and `softether-official-runtime-api29-arm64-diagnostics`.
- The data-plane source audit was extended in commit `faebb0db3f7a0504203ad2660fe96b9217af86fc`; this is a documentation-only commit after the verified build.
- The full VpnM Android regression workflow is a separate CI gate and is not implied by this official JNI workflow.

These results establish reproducible native build/package success for the isolated API 24/API 29 targets. They do **not** establish real-server authentication, DHCP completion, physical-device VPN routing, protected transport sockets, TUN traffic, or production readiness. The mapper's validation and official JNI CFG bridge are now exercised by the offline instrumentation probe. The existing `SoftEtherClient`, production source sets and `main` remain unchanged.
## Native session teardown ordering audit (2026-12-12)

The pinned upstream Android JNI disconnect path previously called `StopSession()`, then `ReleaseSession()`, and only afterwards `VLanAndroidFree()`. Source inspection shows that these are different worker lifetimes: `StopSession()` waits for Cedar's client Session thread, while `VLanAndroidFree()` sets the VLan halt flag and joins the VLan packet-pump and IPv6 gate threads. The VLan worker retains pointers to both `VLAN_ANDROID` and its associated `SESSION`; the Session's PacketAdapter also stores the VLan pointer in `Param`. Releasing the Session before joining the VLan workers therefore creates a credible use-after-free window.

A VpnM-owned disposable-checkout patch is now maintained at `patches/apply_android_session_teardown.py`. It changes both normal disconnect and the partial-start failure path to:

1. Abort a pending DHCP wait.
2. Stop the Cedar Session and wait for its client thread.
3. Call `VLanAndroidFree()` to halt and join the VLan/IPv6 workers while the Session and PacketAdapter remain alive.
4. Release the Session/PacketAdapter.
5. Free the separately owned Account.

The patch is anchor-checked and fails the build if the pinned upstream source no longer matches. Host tests verify both teardown paths and reject unknown source layouts. The official JNI POC workflow runs these tests and applies the patch only to its disposable pinned upstream checkout. No tracked upstream submodule, production source set, production VPN service, or `main` branch is changed.

This is a source-level lifetime correction, not by itself physical-device proof of a real VPN. API 24/API 29 native builds and offline lifecycle checks now pass. The next runtime gate is the separate real-server authentication/DHCP probe; after that, implement and test a real `VpnService.protect()` plus selected-`Network` binding path and TUN ownership. The TUN descriptor must remain alive until `nativeDisconnect()` has stopped and joined the upstream VLan packet-pump workers.

## Architecture, audit and roadmap

- [Architecture Decision & Development Roadmap](../docs/SOFTETHER_NATIVE_ENGINE_ARCHITECTURE.md)
- [Official SoftEther Android Client — Technical Audit](../docs/SOFTETHER_OFFICIAL_ANDROID_AUDIT.md)

## Candidate upstream snapshot

The initial Android integration candidate is the official Developer Edition repository `SoftEtherVPN/SoftEtherVPN`, pinned at commit `5be682bda753b65a24b9ee87edf336a105a9a87a` (version 5.02 at audit time). This is **not** the separate Stable 4.44 repository.

See [UPSTREAM.lock](UPSTREAM.lock) for the exact source/toolchain/dependency snapshot and [the official Android audit](../docs/SOFTETHER_OFFICIAL_ANDROID_AUDIT.md) for the reasons and open risks. The pin is imported for isolated development and reproducibility only; production adoption is not approved.

## Rules

- Keep upstream Cedar/Mayaqua changes minimal and traceable.
- Keep VpnM-specific code outside the upstream source tree.
- Pin upstream and dependency revisions.
- Do not weaken certificate verification or socket protection for performance.
- Do not replace the existing backend until the acceptance gates in the roadmap pass.

## Native build probe status

- API 24: successful arm64 APK build and packaged `sdkVersion:24` verification in [CI run 48278243347](https://github.com/morteza-taheri/VpnM/actions/runs/48278243347).
- API 29: successful arm64 native build, APK packaging and packaged min-SDK verification after correcting the disposable probe's custom-triplet ABI mapping; see [CI run 48291529346](https://github.com/morteza-taheri/VpnM/actions/runs/48291529346).
- Existing VpnM Android CI also passed on this branch, including unit tests, SoftEther/Split Routing tests and APK builds ([run 48291529357](https://github.com/morteza-taheri/VpnM/actions/runs/48291529357)). These are compile/package/regression checks only, not runtime certification or permission to replace the current engine.

## API 24 compatibility investigation

The official Android sample declares API 29 as its minimum, while VpnM supports API 24. A CI-only patch candidate is maintained at `patches/apply_android_api24_compat.py`; it replaces Android's API-28+ Bionic iconv calls with UTF-8 conversion code while leaving non-Android Unix iconv behavior intact. The patch is not applied to the tracked upstream submodule or production app. It must pass the pinned-source API 24 native build and conversion/runtime tests before adoption.


### Isolated outbound socket-protection path

The VpnM-owned C callback gate, JNI adapter and Kotlin contract wrapper are under `android/`. The disposable upstream patcher adds outbound TCP and ephemeral UDP hooks in Mayaqua and compiles the JNI adapter into the official Android sample. API 24 and API 29 builds, APK packaging and min-SDK checks passed in [API 24 run 48329159124](https://github.com/morteza-taheri/VpnM/actions/runs/48329159124) and [API 29 run 48329158461](https://github.com/morteza-taheri/VpnM/actions/runs/48329158461). The complete VpnM regression workflow passed in [run 48329158796](https://github.com/morteza-taheri/VpnM/actions/runs/48329158796). These remain isolated compile/package checks, not proof of runtime socket routing or complete socket/DNS coverage.

### Isolated socket-protector lifecycle primitive

A platform-neutral C callback gate lives in `android/vpnm_socket_protector.{h,c}`. The disposable upstream patcher copies it into Mayaqua, inserts fail-closed hooks at outbound TCP IPv4/IPv6 and ephemeral UDP IPv4/IPv6 socket creation sites in `Network.c`, and compiles the VpnM JNI adapter into the official Android sample. The Android build defines `UNIX_ANDROID`, and the API 24/API 29 CI jobs confirm that the patcher and native build complete.

This is isolated POC wiring only: it is not part of the production app backend. The first physical-device Session probe reached the DNS callback but did **not** reach the socket-protection callback on two repeat runs. Therefore runtime Session socket protection remains **unproven**. A follow-up instrumentation check now calls Mayaqua's exact `ConnectTimeoutIPv4()/BindConnectTimeoutIPv4()` path against `127.0.0.1:1` and verifies that the Java callback is reached independently of Cedar Session scheduling; the Session callback remains a separate assertion. A green build or direct hook probe must not be described as end-to-end VPN readiness.

### Isolated network-scoped DNS test target

The forward resolver core has been separated from the Android Network adapter. The pure Kotlin core is under android/kotlin-core/; the Android adapter remains under android/kotlin/. A standalone Gradle/JVM test project at android/dns-tests/ is invoked by Android CI without being included in the production Gradle settings or app source sets.

The tests cover IPv4/IPv6 mapping and de-duplication, empty/error responses, invalid names, timeout behavior, selected-network generation changes, executor shutdown, and bounded-queue saturation. The generation token is checked before dispatch and again before accepting a result, so a response obtained for a previous physical network is discarded. The pure Kotlin core suite passed in [Android CI run 1091](https://github.com/morteza-taheri/VpnM/actions/runs/48464675944). A second standalone Android library target at android/dns-android-check/ compiles the same core and Android adapter sources against compileSdk 37/minSdk 24; it is not included in production Gradle settings or app source sets. It passed in Android CI run [1096](https://github.com/morteza-taheri/VpnM/actions/runs/48471557278), commit `e70a82aa8a3ede905f85073c335f798247430ae4`. This compile check does not certify Android resolver runtime behavior, JNI lifetime, reverse DNS, or runtime routing.

## Latest native socket/DNS integration probe (2026-12-10)

The disposable upstream patcher now applies both the fail-closed outbound socket callback and the Android forward-DNS callback gate. It compiles the VpnM socket and DNS JNI adapters into the official Android sample, routes Android forward lookups through the VpnM callback (with no libc fallback), disables Android libc PTR lookup, and excludes the IPv4 NetBIOS fallback for the client build.

The VpnM-owned DNS callback gate and JNI/Kotlin wrapper are isolated under `android/`. The network-scoped Kotlin resolver uses the selected Android `Network` through `Network.getAllByName()`, a bounded executor, a deadline, and a network-generation check. The wrapper and resolver are compiled by the standalone Android check target, not included in production app source sets and not registered by the live VPN service.

Validation on commit `ce748f827b6bc33dc793fbb0033a4d73eca80ea7`:
- API 24 official arm64 sample build, APK packaging and min-SDK verification: passed ([run 48485570897](https://github.com/morteza-taheri/VpnM/actions/runs/48485570897)).
- API 29 official arm64 sample build, APK packaging and min-SDK verification: passed ([run 48485570899](https://github.com/morteza-taheri/VpnM/actions/runs/48485570899)).
- VpnM Android CI: passed ([run 48485570904](https://github.com/morteza-taheri/VpnM/actions/runs/48485570904)), including socket and DNS callback-gate C lifecycle tests, network-scoped DNS JVM tests, isolated Android resolver/JNI-wrapper compilation, existing unit and Split Routing/SoftEther tests, instrumentation APK compilation, and Debug/Release APK builds.

These results prove patch application, native compilation/package compatibility and isolated contract tests only. They do not prove runtime socket routing, Android DNS behavior on a physical device, JNI callback installation in a live session, native worker stop/join ordering, TUN integration, or end-to-end VPN traffic. The current production backend, app source sets and `main` remain unchanged.

## Isolated session lifecycle coordinator (2026-12-10)

`android/kotlin-core/OfficialSoftEtherLifecycleCoordinator.kt` now provides a platform-neutral, testable lifecycle state machine. It serializes start/stop, requires socket and DNS callback installation before native startup, treats a failed native start as potentially partial startup, and requires native stop plus worker join before clearing DNS and socket callbacks. If stop/join or callback clear cannot be confirmed, it retains the remaining callback registrations and ownership state so cleanup can be retried.

The coordinator is not connected to the app service, Cedar session, TUN descriptor, or production backend. Its operations are an adapter contract, not proof that the current native client can yet satisfy stop/join semantics. The socket JNI clear method now returns a Boolean so the future owner can detect a failed lifetime barrier.

Validation at commit `072d7a649d19b1998152f63681cfc3f794e643c3`:
- [API 24 official native build and APK/min-SDK verification](https://github.com/morteza-taheri/VpnM/actions/runs/48489139403): passed.
- [API 29 official native build and APK/min-SDK verification](https://github.com/morteza-taheri/VpnM/actions/runs/48489139292): passed.
- [VpnM Android CI](https://github.com/morteza-taheri/VpnM/actions/runs/48489139345): passed. Its Gradle `test` task compiled and ran the DNS resolver tests and lifecycle coordinator tests; native socket/DNS C gate tests, isolated Android adapter compilation, existing unit/Split Routing/SoftEther tests, instrumentation compilation, and Debug/Release builds also passed.

Follow-up regression tests are now being added for cleanup retry after partial installation failure and concurrent start/stop serialization. Until that follow-up CI completes, the above green result validates the original lifecycle test set, not the newest test additions.

## Latest lifecycle retry validation and TUN audit (2026-12-10)

The lifecycle coordinator now permits a new start from FAILED only when the previous attempt completed cleanup and all callback ownership flags are clear. FAILED_RETAINED remains non-restartable until stop/join and callback cleanup can be retried. The Android session owner also refuses to consume a lifecycle start attempt when there is no selected validated physical network, recreates the DNS resolver after a successful clear, and serializes start/network-selection updates.

Regression tests now cover clean retry after socket-install failure, DNS-install failure and native-start failure, retry of failed socket clear after retained ownership, rejection of start while FAILED_RETAINED, and concurrent stop during native start. The Android session owner remains an isolated composition prototype, not a production service integration.

Latest CI on commit 968e8f8425232b3fb9417b05d3244025492ecd97:
- API 24 official arm64 build, APK packaging and min-SDK verification: passed ([run 48498750355](https://github.com/morteza-taheri/VpnM/actions/runs/48498750355)).
- API 29 official arm64 build, APK packaging and min-SDK verification: passed ([run 48498750267](https://github.com/morteza-taheri/VpnM/actions/runs/48498750267)).
- VpnM Android CI: passed ([run 48498750157](https://github.com/morteza-taheri/VpnM/actions/runs/48498750157)), including C socket/DNS lifecycle tests, network-scoped DNS and lifecycle coordinator JVM tests, Android adapter compilation, existing unit/Split Routing/SoftEther tests, instrumentation compilation, and Debug/Release APK builds.

The source audit in section 22 below establishes that upstream VLanAndroidThread owns the TUN packet pump. The official backend must therefore not run the existing VpnM TunTerminal/ConnectionController packet pump on that same descriptor. The Java service owns the TUN descriptor and must keep it open until nativeDisconnect() has joined the upstream worker. See also audit section 44.

These checks validate builds and isolated contracts, not live JNI routing, physical-device DNS, TUN data plane, account-CFG conversion, or end-to-end connectivity. No production backend switch or main-branch merge is authorized by these results.


## Verified official JNI build-inclusion audit (2026-12-10)

A repository/build inventory confirms that the successful official API 24/API 29 sample probes do not yet place the official JNI bridge in the VpnM runtime. Root `settings.gradle` includes the existing `:SoftEtherClient` module, whose CMake build compiles VpnM's legacy `jni/softether_jni.c` and exports the `SoftEtherClient` API. It does not export the official `SeNative` CFG/runtime/session methods. The standalone `SoftEtherEngine/android/dns-tests` and `dns-android-check` projects are validation targets, not production app source sets.

This means the account-CFG factory currently has only its tested fake/native boundary; no real official JNI implementation is available to instantiate in the app. Do not add declaration-only Kotlin wrappers or alias the legacy library. The next implementation milestone is to build/package the pinned official Cedar/Mayaqua + Android VLAN/session runtime as a separate library, include the VpnM socket/DNS hooks in that same build, and verify exported JNI symbols and APK contents across supported ABIs before connecting the factory.

Detailed evidence and the required sequence are recorded in [Official SoftEther JNI Build-Inclusion Audit](SOFTETHER_OFFICIAL_JNI_BUILD_INCLUSION_AUDIT.md).

Latest validation on commit `392dd6928b903a38ec6d97c86bc3719ccdaee36d`:
- [VpnM Android CI](https://github.com/morteza-taheri/VpnM/actions/runs/48524335864): passed, including account-CFG factory/mapper tests and app Debug/Release builds.
- [Official API 24 arm64 sample probe](https://github.com/morteza-taheri/VpnM/actions/runs/48524336218): passed.
- [Official API 29 arm64 sample probe](https://github.com/morteza-taheri/VpnM/actions/runs/48524336105): passed.

These are build and isolated-test results only. They do not prove official JNI inclusion in VpnM, device loading, or end-to-end VPN connectivity.


## Split native runtime initialization cleanup (2026-12-12)

The CFG probe initializes the official runtime through three separate JNI boundaries: Mayaqua, Cedar, and the Cedar instance. A source audit found that the original release function returned immediately when the Cedar instance pointer was null. That left a partial-initialization gap: if startup stopped after Mayaqua initialization but before creating the Cedar instance, the release path did not call `FreeMayaqua()`.

The disposable-upstream patch `patches/apply_android_runtime_lifecycle.py` now tracks successful Mayaqua and Cedar initialization independently. Release first destroys a created Cedar instance, then conditionally frees Cedar and Mayaqua in reverse initialization order, resetting each state flag. Repeated init/release calls are guarded. The patch is applied after the existing split-init JNI patch and fails closed if the pinned upstream anchors change.

Host tests cover the patch's state guards, partial Mayaqua-only cleanup, reverse-order release and fail-closed source matching. The headless Android instrumentation matrix now exercises, in one process and without opening a network connection:

1. Release without prior initialization.
2. Complete Init → CFG smoke test → Release.
3. Deliberate stop after Mayaqua initialization but before Cedar initialization, followed by Release.
4. Two further complete Init → Release cycles.

The instrumentation APK is built and uploaded by the official JNI POC workflow for both API 24 and API 29. A successful build or host patch test is not device-runtime evidence: the matrix still needs to be executed on an Android device/emulator and checked for crashes, native alerts and thread growth. No Session, TCP/TLS socket, VPN permission or TUN descriptor is created by these tests. The existing production SoftEther backend and `main` remain unchanged.


A follow-up Kotlin facade audit found that `runCfgSmokeTest()` previously armed its `finally` cleanup only after `nativeCreateCedar()` completed. This skipped the release call if Mayaqua or Cedar initialization failed partway through. The facade now sets `releaseRequired` immediately before entering the first native initializer and calls `nativeRelease()` from `finally` whenever initialization was attempted. A host-side CI guard verifies the cleanup flag is armed before `nativeInitMayaqua()` and consumed in the `finally` block.

The latest API 24/API 29 artifacts were also inspected: each contains a consumer APK and an Android instrumentation APK; the instrumentation DEX includes `SoftEtherHeadlessRuntimeTest` and all four lifecycle case markers. These checks prove packaging and test inclusion only. They do not mean the instrumentation matrix has been executed on a device.


## Official VLan/TUN integration audit (2026-12-14)

The pinned upstream already contains the Android `VLanAndroid` L3 packet adapter and TUN pump. Its worker waits while the TUN fd is unset; the official Android reference flow first establishes the SoftEther Session and obtains DHCP/IPv6 configuration, then establishes the Android VPN interface and calls `nativeSetTunFd(handle, fd)`. VpnM should reuse this native packet pump and its existing `SoftEtherVpnService` TUN ownership rather than introduce a second VPN service or a second packet-forwarding loop.

The isolated `SeNative` facade now exposes the upstream negotiated IPv4/IPv6 getters, TUN-FD attachment, connection diagnostics, address-cache reset, core-version and CA-anchor JNI methods. The official JNI workflow now checks their exported symbols. This is an API-surface/build gate only; no service integration or TUN attachment has been performed.

See [SoftEther Native Engine — TUN Integration Audit](../docs/SOFTETHER_NATIVE_ENGINE_TUN_INTEGRATION_AUDIT.md) for the verified call order, ownership constraints and remaining acceptance gates.


## Project end goal — complete Android-native SoftEther module

This branch is a complete-module development project, not a permanent JNI proof of concept. The isolated consumer APKs, disposable upstream builds, and instrumentation probes are intermediate validation tools only. The intended deliverable is a reusable Android library/engine built from the pinned official SoftEther Cedar/Mayaqua source, with a VpnM-owned Kotlin/JNI adapter and production-quality lifecycle, security, networking, and TUN integration.

The module is not complete until all of the following are implemented and verified:
- Build and package the official native runtime for the supported Android ABIs and the app's minimum API level, with pinned toolchains/dependencies and a reproducible build.
- Expose a stable Kotlin API for configuration, connect, state/events, cancellation, disconnect, diagnostics, and error mapping; keep credentials and native handles out of logs.
- Own Cedar/Mayaqua process initialization and teardown safely, including concurrent callers, retries, callback lifetime, worker joins, and partial-start failure.
- Implement fail-closed protection and selected-physical-network binding for every native outbound TCP/UDP path, plus network-scoped DNS without VPN recursion.
- Integrate the official Android VLan/TUN packet path with VpnM's existing single VpnService and TUN ownership; do not create a competing service or second tunnel.
- Map negotiated IPv4/IPv6 addresses, routes, DNS, MTU and split-routing behavior into the existing VpnM service, and verify bidirectional traffic and no leaks.
- Enforce the approved TLS policy (secure validation by default, explicit additional CA, separately gated insecure exploration only); never silently downgrade and do not claim certificate pinning without implementation and tests.
- Exercise real authentication, DHCP/configuration, data traffic, reconnect, handover, cancellation, stress and teardown on physical Android devices, then compare performance against the current engine and official desktop client.

**Current boundary:** a passing POC/consumer build, JNI packaging check, offline CFG test, or callback unit test does not mean the full Android module is integrated or accepted. Until the gates above pass and the user explicitly approves rollout, keep this branch isolated, leave `main` and the production SoftEther backend unchanged, and treat the existing engine as the production implementation.

## SoftEther UDP acceleration and VPN Gate test rule

The authoritative transport/port-negotiation requirements are recorded in [the architecture roadmap](../docs/SOFTETHER_NATIVE_ENGINE_ARCHITECTURE.md#softether-udp-acceleration-and-port-negotiation-note-2026-12-20). In particular, a missing `SE_UDP_Port` value in VPN Gate data must not be treated as disabling SoftEther's native UDP acceleration/NAT-T path. The initial published TCP listener is used to start the session; the official core owns subsequent UDP/NAT-T negotiation and socket selection. Do not hard-code or infer a UDP port, and distinguish TCP session success from proven UDP acceleration in diagnostics and test reports.
