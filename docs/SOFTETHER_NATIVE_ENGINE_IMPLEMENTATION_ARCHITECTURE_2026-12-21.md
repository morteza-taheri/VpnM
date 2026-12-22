# VpnM Official SoftEther Engine — Implementation Architecture

**Date:** 2026-12-21  
**Target branch:** `feature/softether-native-engine`  
**Upstream:** `SoftEtherVPN/SoftEtherVPN` at `5be682bda753b65a24b9ee87edf336a105a9a87a`  
**Status:** Architecture is now implementation-oriented. A Gradle source-build path and disposable upstream preparation pipeline have been started. Production backend integration remains disabled.

## 1. Executive architecture decision

Build the official Cedar/Mayaqua client as a real Android Library (AAR) from the pinned official source. Keep all VpnM changes outside the tracked upstream submodule. Compile the official core and VpnM JNI adapters into the same Android native build, then package the JNI library and its shared dependencies into the AAR.

The existing `SoftEtherClient` remains the live/reference backend until the new engine passes the full acceptance gates. The new AAR must not register a second `VpnService`; only the existing VpnM service may own the VPN permission, TUN descriptor, routing policy, notifications and foreground-service lifecycle.

No changes to `main`, no merge/rebase of the diverged feature branch, and no production backend switch are part of this phase.

## 2. Physical module and responsibility map

```text
VpnM application
  UI / Auto Mode / server selection / profile storage
                       |
             SoftEtherBackend API
                       |
          Existing SoftEtherVpnService
          - sole VpnService owner
          - Builder / split routes / allowed apps
          - selected physical Network
          - NativeLifetimeRegistry lease
          - TunOwnershipCoordinator / PFD
                       |
            OfficialSoftEtherEngine AAR
            - Kotlin engine/session adapter
            - account-CFG mapping
            - lifecycle coordinator
            - negotiated address projection
            - DNS + socket callback owners
                       |
             JNI: libvpnm_softether_official.so
             - native session handles
             - cancellation / status / TUN fd
             - socket and DNS callback bridges
                       |
             libcedar.so + libmayaqua.so
             - official SoftEther protocol core
             - official Android VLan packet pump
                       |
       one VpnService-owned TUN descriptor (borrowed by VLanAndroid)
```

The native data plane is deliberately not a series of Kotlin packet copies. Once the official backend owns a session, the official `VLanAndroidThread` is the only packet pump for that TUN. The legacy `TunTerminal` / `ConnectionController` packet pump must not be started for the same session.

### 2.1 Repository module ownership

| Path | Responsibility | Must not do |
|---|---|---|
| `SoftEtherEngine/upstream` | Immutable, pinned upstream source provenance | Receive direct VpnM patches or be built as a moving branch |
| `SoftEtherEngine/patches` | Anchor-checked patch scripts and source preparation | Silently edit the tracked submodule |
| `SoftEtherEngine/android/official-runtime/CMakeLists.txt` | Native Android target: Cedar, Mayaqua and VpnM JNI | Build a second VPN service or a second packet pump |
| `SoftEtherEngine/android/kotlin-core` | Platform-neutral CFG, lifecycle, lease and address contracts | Depend on Android framework types |
| `SoftEtherEngine/android/kotlin` | Android DNS, socket and native-session adapters | Own a second service/TUN |
| `SoftEtherEngine/android/lease-contract` | Process-wide native ownership contract | Implement app-specific service policy |
| `SoftEtherEngine/android/official-runtime-library/official-runtime` | Production-intended AAR module and native artifact packaging | Contribute a competing `VpnService` declaration |
| `SoftEtherEngine/android/official-runtime-library/consumer` | Test-only host APK, instrumentation and VPN fixtures | Become a runtime dependency of VpnM |
| `SoftEtherClient` | Existing implementation, fallback and behavioral reference | Run alongside official VLan pump on the same TUN |

## 3. Native build and packaging pipeline

### 3.1 Source provenance and patch isolation

1. Read the exact commit from `SoftEtherEngine/UPSTREAM.lock`.
2. Verify the checked-out submodule HEAD equals that commit.
3. Copy the source to a disposable directory under the Gradle module's `build/` directory. Exclude Git metadata and generated build state.
4. Apply the ordered VpnM patch set to that disposable copy. Each patcher must fail if an expected source anchor is missing or duplicated.
5. Write `vpnm-softether-prepared.json` with the source commit, patch order and hashes of important patched source files.
6. Build only from the disposable copy. Never build a patched tree from the tracked submodule path.

The initial preparation script is `SoftEtherEngine/patches/prepare_android_runtime_source.py`. It deliberately rejects an upstream pin mismatch before deleting or writing the generated output directory.

### 3.2 Ordered Android patch set

The source preparation pipeline currently composes these already-audited patches in a fixed order:

1. API 24 UTF-8 / OpenSSL CMake compatibility.
2. Disable TLS traffic-secret key logging.
3. Copy and install fail-closed socket and forward-DNS callback gates; patch Mayaqua socket/DNS call sites.
4. Correct VLan-before-SESSION teardown ordering.
5. Validate TUN fd attachment and return explicit JNI success/failure.
6. Replace the Android IPC-to-TUN drain with the production-shared, host-tested packet-pump helper while preserving IPv4 preference, partial-write offsets, EINTR retry, EAGAIN backpressure and fatal/detach cleanup.
7. CFG banner and official account-load bridge adjustments.
8. Make partial Mayaqua/Cedar initialization safely releasable.
9. Add safe-boundary native connect cancellation.
10. Add bounded native diagnostics (only compile-gated diagnostics where intended).
11. Fix DHCP broadcast UDP pseudo-header checksum and half-connection client floor.
12. Add DHCP and native cleanup diagnostics.

The individual patch scripts and fixture tests remain the source of truth for each patch. Do not replace them with one opaque source diff. The pipeline manifest makes the exact order and patched-source hashes reviewable.

### 3.3 Toolchain and dependency lock

| Input | Initial target |
|---|---|
| Official source | commit `5be682bda753b65a24b9ee87edf336a105a9a87a` |
| Primary ABI | `arm64-v8a` |
| Minimum supported Android | API 24 |
| API matrix | API 24 and API 29 native compile/package |
| Android NDK | `30.0.16248370` |
| CMake | `4.1.2` |
| JDK | 25 in current official JNI CI |
| vcpkg | commit `c424a39c3297a88fd83c6c797fcc3be932afed2a` |
| Native dependencies | OpenSSL 3.5.10, libsodium 1.0.22, zlib 1.4 |
| vcpkg overlays | `SoftEtherEngine/vcpkg-triplets` |

API 24 and API 29 use distinct triplets. Additional ABIs are not enabled until their vcpkg triplets, build artifacts and device/emulator tests are available.

### 3.4 Native outputs

The VpnM-owned CMake entry point builds:

- `libvpnm_softether_official.so` — JNI bridge, official JNI session API and VpnM callback bridges;
- `libcedar.so` — official Cedar protocol/session core;
- `libmayaqua.so` — official Mayaqua transport, TLS and platform layer.

The AAR must package all required shared libraries for the selected ABI. CI must inspect ELF dependencies and dynamic symbols, not merely check that three files exist. Every JNI symbol used by Kotlin must be present in the packaged JNI library. Release outputs must not contain TLS key-log markers or diagnostic-only code unless explicitly built for diagnostics.

The official `hamcorebuilder` generates `hamcore.se2` from the same pinned source. That asset must be included in the AAR (not only in the consumer APK), because a consuming application must be able to initialize the runtime without depending on the test app.

### 3.5 Gradle boundary

The standalone build is `SoftEtherEngine/android/official-runtime-library`. The `:official-runtime` module is an Android Library with `externalNativeBuild.cmake` pointing to the VpnM-owned CMake entry point. It must compile the prepared pinned source during the Gradle build rather than consume manually staged/prebuilt `jniLibs`.

The `:consumer` application is a test harness only. Test-only services, including `OfficialSoftEtherTestVpnService`, are declared by the consumer manifest. The AAR manifest contributes only network permissions required by the library and does not declare a VPN service or special-use foreground service.

## 4. Runtime lifecycle and ownership

### 4.1 Process runtime

Cedar/Mayaqua initialization is process-global, not per VPN session. A process-wide runtime owner must:

- acquire the same process lease used by VpnM's existing native lifetime registry;
- load the JNI library and configure the hamcore/cache paths;
- initialize Mayaqua, then Cedar, then create the Cedar instance;
- seed the effective Android platform trust anchors before creating sessions;
- retain ownership while any session, native worker, callback or borrowed TUN fd exists;
- release Cedar/Mayaqua only after every session and callback gate has been fully torn down.

A normal disconnect must not call `nativeRelease()` if the process runtime is still intended to serve a later session.

### 4.2 Session start

The required start sequence is:

1. Existing VpnM service validates the request and selects a validated non-VPN underlay `Network`.
2. Acquire the process-wide native lease; refuse overlap with a legacy/native owner.
3. Prepare runtime and verify hamcore.
4. Install socket-protection callback and DNS callback before native connection startup.
5. Build a validated official SoftEther account CFG from VpnM's selected server/profile. Anonymous authentication must use the official anonymous mode; password modes must use the official CFG parser/hash/encryption routines.
6. Preserve the DNS hostname as the TLS identity while resolving the destination through the selected physical Network. Do not invent an upstream `ServerIPv4` option.
7. Call `nativeConnect()` on a cancellable worker. Keep the returned native handle owned even if cancellation races the return.
8. Poll status with a bounded deadline. Do not treat mere TCP/TLS establishment as a configured VPN session.
9. Project Cedar-negotiated IPv4/IPv6 addresses, masks/prefixes, gateways, DNS and routes into VpnM's existing Builder policy.
10. Establish exactly one TUN through the existing service's TUN ownership coordinator.
11. Attach the borrowed TUN fd to the native VLan adapter. The Java `ParcelFileDescriptor` remains the owner.
12. Mark the backend connected only after TUN attach and all required configuration succeed.

### 4.3 Socket and DNS callbacks

**Socket protection:** the native callback must call VpnService.protect(fd) and bind that exact socket to the currently selected physical Network before the first network operation. Both steps must succeed. No callback or no selected underlay means fail closed. Never hold the callback-gate mutex while entering JNI/Kotlin or performing Android network operations.

**DNS:** forward DNS must use the selected physical Network's `getAllByName()` equivalent through a bounded executor and deadline. A network-generation token is checked before dispatch and before accepting the result. Results from a previous Wi-Fi/mobile network are discarded. No libc fallback and no process-wide `bindProcessToNetwork()`.

Callback gates are lifetime barriers, not worker-stop operations. Native worker stop/join must happen first.

### 4.4 Session stop

The required stop sequence is:

1. Stop new application/session work and mark teardown requested.
2. Request native cancellation if connect is still in progress.
3. Call native disconnect and confirm Cedar Session worker stop.
4. Stop/join VLanAndroid packet-pump and IPv6 workers while their SESSION/PacketAdapter dependencies remain alive.
5. Confirm the JNI disconnect barrier returned success.
6. Clear DNS callback gate and wait for in-flight DNS callbacks.
7. Clear socket callback gate and wait for in-flight socket callbacks.
8. Close resolver/executor and release callback global references only after successful clear.
9. Release the service-owned TUN descriptor only after native packet-pump join.
10. Release the native session handle and process lease only after all preceding ownership obligations are satisfied.
11. Release process-global Cedar/Mayaqua only when the runtime owner is shutting down and no session remains.

Any failed join/clear/close confirmation enters a retained failure state. It must retain the objects that a native thread could still reference; it must not close the TUN early or permit a second native session to overlap.

## 5. TUN and packet path

The official `VLanAndroidThread` is the packet pump:

- TUN fd → VLanAndroid → Cedar IPC/PacketAdapter → SoftEther session → protected underlay sockets.
- SoftEther session → Cedar IPC/PacketAdapter → VLanAndroid → same TUN fd → Android routing.

The VpnM service owns the PFD. Native code borrows only the integer fd. Native `VLanAndroidFree()` must join the worker but must not close the Java-owned descriptor.

The existing service's Builder remains authoritative for:
- split routes and bypass routes;
- allowed/disallowed applications;
- VPN DNS servers;
- MTU and IPv4/IPv6 enablement;
- underlying network behavior and service state.

The first adapter release should use one native packet pump and preserve the existing service's route policy. It must not start legacy send/receive loops on the official session. It must not create a second TUN to make the POC easier.

## 6. TLS and identity policy

- `CheckServerCert=true` is mandatory for normal and custom-CA sessions.
- The effective Android platform trust anchors are copied into Cedar before session creation.
- Explicit user-selected custom CA certificates are validated before insertion.
- The VpnM endpoint fingerprint remains the stable identity reference; exact full-certificate pinning can be used with the official core's saved-certificate mechanism once the certificate mapping is reviewed.
- A self-signed/untrusted first-use endpoint requires an explicit user action. Auto Mode must never silently trust a new certificate.
- The DNS hostname used for TLS identity remains separate from a numeric destination IP used for physical-network resolution.
- No insecure TLS mode is supported, including in the acceptance consumer. Both standard and custom-CA modes must keep `CheckServerCert=true`; custom CA only adds a trust anchor and never disables chain or hostname validation.
- TLS key logging must be absent from Release libraries.

## 7. Engine API boundary

The production-facing Kotlin API should be independent of the legacy SoftEtherClient controller and UI models. A minimal target contract is:

```kotlin
interface SoftEtherEngine {
    suspend fun prepareRuntime(): RuntimeResult
    suspend fun connect(request: SoftEtherConnectRequest): SoftEtherSession
    suspend fun disconnect(sessionId: SessionId): TeardownResult
    fun observe(sessionId: SessionId): Flow<SoftEtherSessionSnapshot>
}

interface SoftEtherSession {
    val id: SessionId
    val state: StateFlow<SoftEtherSessionState>
    suspend fun awaitConfigured(): NegotiatedVpnConfiguration
    suspend fun attachTun(tun: BorrowedTunDescriptor): AttachResult
    suspend fun stop(): TeardownResult
}
```

The exact API should be finalized against VpnM's existing controller and service contracts before the first production call site is changed. The API must not expose raw native pointers as ordinary positive integers; opaque native handles are valid whenever nonzero and must be wrapped in an owned session object.

The engine reports protocol phase and structured failure; VpnM owns retries and server rotation. Set the native retry count to zero where required so there is one retry owner. Auto Mode remains the owner of server selection.

## 8. Test architecture and release gates

| Gate | Test target | Evidence required |
|---|---|---|
| Source preparation | Python patcher tests | Exact pin, deterministic patch order, fail on anchor mismatch, tracked submodule unchanged |
| Native compile | CMake + NDK + vcpkg | API24/API29 arm64 builds from generated source |
| JNI/package | AAR and consumer APK | all shared libraries, JNI exports, hamcore asset, manifest ownership |
| CFG bridge | instrumentation/offline native parser | anonymous/password modes, CFG round-trip, secret handling |
| Lifecycle | Kotlin + native tests | partial init failure, connect cancellation, worker joins, callback barriers, retained cleanup |
| Socket protection | native + device tests | TCP4/TCP6 and ephemeral UDP4/UDP6 callbacks before network use; protect+bind same fd |
| DNS | JVM + Android + device | network generation, bounded queue, timeout, handover, no libc fallback |
| TUN | instrumentation + physical device | attach success, borrowed fd, exactly one packet pump, no premature close |
| Real server | configured SoftEther test endpoint | certificate validation, authentication, DHCP/configuration and status=connected |
| Data plane | physical Android | bidirectional TCP/UDP traffic, DNS, IPv4/IPv6, split routing and no leaks |
| Reliability | physical stress | cancellation at every phase, reconnect, handover, repeated start/stop, process death |
| Performance | matched release builds | Android legacy vs official vs official desktop, repeated throughput/latency/CPU/memory/thermal data |
| Rollout | app integration | feature flag, same VpnService, rollback, no main merge before acceptance |

A successful compile, APK packaging, offline CFG probe or one successful native connection is not evidence of an end-to-end VPN. Physical device routing and bidirectional traffic remain mandatory.

## 9. Current implementation checkpoint (2026-12-21)

Implemented in the feature branch:

- The official source remains pinned at `5be682b...`.
- A VpnM-owned CMake entry point already builds the separate `vpnm_softether_official` JNI target against official Cedar/Mayaqua.
- The isolated Kotlin session owner, lifecycle coordinator, account CFG mapper, negotiated-address mapper, DNS and socket callback adapters exist as prototype components.
- The official JNI CI previously built API24/API29 arm64 native outputs, packaged an AAR/consumer APK and verified JNI exports.
- On 2026-12-21, the new Gradle-driven source build completed successfully for both API24 and API29: the AAR, consumer debug APK and instrumentation APK were built; AAR native-library/hamcore checks and JNI-export checks passed; Release TLS-keylog exclusion passed. This is source-build/package evidence, not runtime or VPN data-plane acceptance.
- A new `prepare_android_runtime_source.py` pipeline now verifies the submodule commit, copies it to a disposable build tree, applies the existing patch scripts in order and emits a source manifest.
- The `:official-runtime` Gradle module now uses `externalNativeBuild` from the prepared pinned source; prebuilt `jniLibs` are explicitly excluded.
- The Gradle source pipeline also generates `hamcore.se2` with the host `hamcorebuilder` and packages it as a generated AAR asset.
- The packet-pump patcher and native helper are included in the prepared source; a native harness is part of the CI gate.
- The test VPN service declaration has been moved out of the AAR manifest and into the consumer test application manifest. The AAR manifest check passed in the latest CI run.
- The API24/API29 jobs at commit `f871be65` built the AAR, consumer APK and instrumentation APK successfully (Gradle `BUILD SUCCESSFUL`; 146 tasks). Native libraries and `hamcore.se2` were present, all required JNI exports were found, and Release TLS-keylog exclusion passed. Both jobs then failed exactly at the AAR class-boundary gate: `classes.jar` contained `NativeLifetimeRegistry`, `NativeLifetimeRegistryOfficialProcessLease`, `TunOwnershipCoordinator` and `OfficialSoftEtherTestVpnService`. This confirmed a source-set leak, not a packaging or multidex problem. Artifact upload was skipped.
- In commits `e8237ebe` and `1651a217`, the AAR source set was narrowed to `SeNative` plus the CFG/negotiated-address primitives it directly depends on. Android service/lifecycle orchestration and the `SoftEtherClient` process/TUN fixtures were moved to the isolated consumer source set; the consumer now depends on `:lease-contract` directly. The runtime AAR no longer includes `SoftEtherClient/src/main/java` as a source root. The workflow scans every consumer DEX for the test service and rejects the service and app-owned fixture classes from AAR `classes.jar`.

**Production-integration blocker:** before adding this AAR to VpnM, move the test service and its legacy-registry/TUN fixture dependencies into the consumer test application (or a dedicated test-support module), remove the `SoftEtherClient` source roots from the AAR, and expose only a small intentional engine API. Do not resolve this by renaming or duplicating the production registry; the official backend must use the existing process-wide lease implementation when it is finally composed by the app.

Not yet established:

- The Gradle-driven source build and AAR/APK packaging passed CI for API24 and API29; the class-boundary verification is still blocked and artifact upload was skipped.
- The hamcore asset was verified inside the AAR in both matrix jobs.
- The new source-preparation pipeline and native packet-pump harness passed in CI; the native harness reported 10/10.
- The existing test service remains a test fixture and is not wired to the production `SoftEtherVpnService`.
- A security audit found that the isolated test service previously exposed an `INSECURE` TLS mode that set `CheckServerCert=false`. This contradicted the project TLS invariant even though it was not a production path. Commit `f1d9ae4d` removed the insecure service mode and hard-coded certificate verification on for both anonymous and password CFGs; commit `e52a0503` removed the corresponding UI warning/confirmation path and option; commit `91414836` updated the static TLS contract to require secure-only behavior. The revised contract must pass CI before this is considered verified.
- No real-server authentication/DHCP, physical TUN data path, or physical-device bidirectional traffic has been certified.
- No production backend switch is authorized.

## 10. Immediate implementation sequence

1. Keep the now-working Gradle source build, hamcore generation and API24/API29 packaging reproducible.
2. Move `OfficialSoftEtherTestVpnService` plus its test-only support into the consumer app or a dedicated test-support module.
3. Remove the `SoftEtherClient/src/main/java` source root from the runtime AAR. The consumer harness may compile its own fixture dependencies, but the AAR must not bundle the app's `NativeLifetimeRegistry`, process-lease adapter or `TunOwnershipCoordinator`.
4. Keep the process lease as an explicit integration contract: the production app must supply its existing process-wide registry; do not fork or rename it.
5. Make the new CI class-boundary gate pass for both API levels and upload the verified AAR/consumer/instrumentation artifacts.
6. Prove consumer test-service lifecycle, native startup, real-server TLS/authentication and bidirectional physical-device traffic.
7. Only then create a production adapter around the existing VpnM service contracts. Do not yet change the production connection path.

## 11. Branch and safety policy

All implementation remains on `feature/softether-native-engine`. The feature branch has historically diverged significantly from `main`; do not merge, rebase, force-push or sync it as part of this task. Keep `main`, `SoftEtherClient` and the existing production packet path unchanged until explicit acceptance gates pass.

## CI follow-up: consumer compile boundary (2026-12-21)

Android CI run `50887301933` checked out `aae1ad518eecd9963da0bb44f51a66dddd90f61b`. Both API 24 and API 29 Gradle jobs completed upstream source preparation and generated `hamcore.se2` (SHA-256 `6c2bcce6bc17ddaa856c4a37f05b22fc119a384a9627122f51be1660a6b4e9b8`), and the release AAR bundle task ran. Both consumer builds then failed at `:consumer:compileDebugKotlin`.

Root causes observed in the compiler output:
- `OfficialSoftEtherNegotiatedAddresses` and `OfficialSoftEtherNegotiatedAddressMapper` were declared Kotlin `internal` in the AAR module, so their properties and mapper were inaccessible to the consumer module. This is a module-visibility contract issue exposed by the intended AAR boundary, not a reason to move the consumer orchestration back into the AAR.
- The test service called `VpnService.Builder.addRoute(String, Int)`; the portable API24-compatible overload is the `InetAddress` form.

Corrective commits on `feature/softether-native-engine`:
- `544b133809eff2bfa01090e74d85d020d4a2c081`: expose the negotiated-address value contract and mapper as public AAR API.
- `ae37ca464e0434d084b01248ad12b57864afb6c8`: pass numeric route literals through `InetAddress` to the API-compatible Builder overload.

These fixes are awaiting a fresh CI result. The prior run does **not** establish a successful consumer APK or instrumentation APK build, nor does hamcore generation establish JNI runtime or tunnel correctness. Keep the AAR/consumer boundary in place and re-run both API levels before any physical test. TLS certificate validation remains mandatory (`checkServerCert=true)); no production VpnService/TUN integration is authorized by this CI fix.

## API 24/29 compatibility probes and route-contract correction (2026-12-21)

The rerun at commit `ae37ca464e0434d084b01248ad12b57864afb6c8` completed successfully:
- API 24 official SoftEther Android sample compatibility probe: 19/19 steps passed; artifact `softether-official-android-api24-probe-arm64`, SHA-256 `defe51d847bc9a5b7d3a09e55f62e169e8c73c6be8a8c36cf5d5b8ac79f33fd5`.
- API 29 comparison probe: 19/19 steps passed; artifact `softether-official-android-api29-probe-arm64`, SHA-256 `b8721a4fa456ae5d0ab4ca6557f3a54d84f4d1c07cc2350a7df3ef1186d857ef`.

These are upstream SoftEther sample APK compatibility artifacts, not the VpnM consumer APK and not proof of tunnel interoperability.

The isolated JNI workflow reached its contract-test stage, then failed because `test_android_tun_service_contract.py` still asserted the old string overload for `VpnService.Builder.addRoute`. Updated the test to assert the new `InetAddress.getByName(...)` overload in commit `beae00da30b24416b40f45eba6df0f91ae4008f5`. This is a test expectation correction only; it does not relax the TUN ownership assertions.

Await fresh JNI/Android CI runs on the corrected test. The consumer AAR/APK packaging and DEX boundary checks remain outstanding until those jobs pass. Physical-device, real-server, certificate-chain, and bidirectional packet-flow acceptance remain separate gates.


## JNI pointer-type audit and successful packaging evidence (2026-12-22)

The corrected route-contract revision `beae00da30b24416b40f45eba6df0f91ae4008f5` completed all four relevant workflows successfully:

- Android CI run `50893368890`: `build-pro`, API 24 AAR build and API 29 AAR build all succeeded.
- API 24 compatibility probe `50893368887` and API 29 comparison probe `50893368902` succeeded.
- JNI build-inclusion POC `50893368858`: API 24, API 29 diagnostics-enabled and API 29 non-diagnostics jobs all succeeded.

The Gradle AAR jobs verified the required native libraries (`libcedar.so`, `libmayaqua.so`, `libvpnm_softether_official.so`) and generated `assets/hamcore.se2`; checked the AAR manifest; rejected the test service and app-owned lifecycle/TUN fixture classes from AAR `classes.jar`; and checked that the test service is present in consumer DEX. The successful Android CI rerun `50893407481` on documentation commit `284b9eab8a6b8d339b6706f6087863155f222a20` independently completed both API 24/API 29 Gradle AAR jobs and `build-pro`. This remains build/package evidence, not real-server, device lifecycle or VPN data-plane acceptance.

A review of the successful JNI job's compiler output found a VpnM-owned JNI type warning in `SoftEtherEngine/android/vpnm_dns_resolver_jni.c`: Android's `AttachCurrentThread` call was passed `(void **)&env`, while the Android NDK declaration expects `JNIEnv **`. The separate `JavaVM::GetEnv` call correctly retains `void **`. Corrected only the attach argument in commit `41652c99e795e4f5c32339c70ae60183e47dfb06`; added a source-contract regression in `SoftEtherEngine/tests/test_prepare_android_runtime_source.py` in commit `2a32385c39767dce54720f6072d6641fb33eef6a`. Fresh API24/API29 compatibility, JNI and Android CI workflows were triggered for the test commit; their final conclusions must be recorded after completion, not inferred from the earlier green runs.

Other compiler warnings in the same JNI build included const-qualification warnings in the pinned upstream Android `se_cfg.c` and legacy assignment-condition warnings in Cedar. These are not the VpnM DNS JNI adapter warning fixed above; do not silence or patch upstream warnings without a source-level correctness review. The DNS JNI pointer correction does not change callback ownership, thread-attach/detach policy, DNS fail-closed behavior or the native clear lifetime barrier.

All existing acceptance restrictions remain: TLS certificate validation stays enabled (`CheckServerCert=true`); no production VpnService/TUN path was changed; no claim is made for real-server authentication, DHCP, physical device routing or bidirectional tunnel traffic.


### Follow-up: production socket-protector JNI had the same pointer mismatch

The full Android CI log for run `50901974119` exposed a second, independent occurrence outside the official-runtime DNS adapter: `SoftEtherClient/src/main/cpp/jni/softether_jni.c:61`. Its background-thread socket-protection upcall used `(void **)&env` for Android `AttachCurrentThread`, although the Android NDK declaration expects `JNIEnv **`. This is VpnM-owned production socket-protection code, not an upstream SoftEther warning, and therefore required a direct fix rather than being classified with legacy upstream warnings.

- Source correction: commit `8957470bf87102d770f788b595e9db29ce6e127c`; only the `AttachCurrentThread` output cast changed to `(JNIEnv**)&env`. The `GetEnv` call correctly remains `(void**)&env`.
- Regression guard: commit `f8e4596024b26a3cbf90281ebbf23d4bf666656c`; asserts both the production socket-protector and official-runtime DNS JNI sites use the Android attach signature and retain the correct GetEnv signature.
- The socket-protector's existing fail-closed result, mutex/local-reference lifetime, attach-only-if-detached behavior and detach-before-return behavior are unchanged.
- Fresh Android CI is required to establish that the warning disappears in the production build. The prior run `50901974119` did build all jobs successfully, but its log still contained this warning and cannot be used as proof that the production JNI issue was fixed.

The remaining `se_cfg.c` warnings in the official upstream Android sample are const-qualification mismatches in the pinned upstream configuration code. They are distinct from the two VpnM-owned AttachCurrentThread mismatches. They remain open for targeted source review; do not globally suppress them or make speculative upstream edits.


### Upstream warning triage from API 24/29 native compiler output

The API 24/29 upstream sample builds completed successfully, but their compiler output contains warnings that should not be collapsed into one category:

1. **Read-only const-qualification warnings in the upstream Android CFG bridge** (`SoftEtherVPN-Android/app/src/main/cpp/se_cfg.c`): `SeCfgJoinPath(const char *path, const char *name)` passes those source strings to legacy `StrCpy`/`StrCat` declarations whose source parameter is non-const. Inspection of the pinned `src/Mayaqua/Str.c` implementations shows these functions read `src` via `StrLen` and `Copy`; they write only to `dst`. The warning is an API const-annotation mismatch at these call sites, not evidence that the source string is modified. No broad upstream signature change or cast suppression is justified by this finding.

2. **Pointer-width warnings in Cedar server-farm management code** (`src/Cedar/Server.c`, `SiCalledDeleteIpTable`): the task handler obtains `Key` via `PackGetInt` into a `UINT`, then casts it to `IP_TABLE_ENTRY *`. The corresponding farm RPC sender `SiCallDeleteIpTable` also accepts `UINT key` and serializes it with `PackAddInt`. This is a real pointer-width hazard if that server-farm deletion path is executed in a 64-bit process; it is not a harmless const warning. Source call-chain inspection shows it is the server-side `deleteiptable` task handler, not the Android client VPN session/TUN path. Do not patch it as part of this Android client work without a separate upstream-compatible redesign of the farm RPC key representation (for example, a stable integer object ID rather than a pointer encoded in a 32-bit field). Keep it tracked as an upstream server-side issue and avoid claiming that all upstream native warnings are harmless.

3. **Other Cedar warnings** include assignment-in-condition style warnings and const/pointer-sign mismatches in generic source. They require individual call-site and execution-path triage before any modification; do not disable warning classes globally.

This triage is based on the pinned upstream source revision `5be682bda753b65a24b9ee87edf336a105a9a87a`. It does not change or weaken the VpnM TLS certificate-verification requirement, socket-protection fail-closed behavior, or single-owner TUN architecture.


## Production JNI pointer correction: verified Android CI and API matrix (2026-12-22)

The production socket-protector JNI correction and regression guard are now verified by a complete Android CI run on documentation commit `b423099244fe92b5b3332ce89c466e7e95108821`:

- Android CI run `50959624523`: `build-pro`, API 29 Gradle AAR/consumer/instrumentation build, and API 24 Gradle AAR/consumer/instrumentation build all completed successfully.
- API 24 official Android compatibility probe run `50959197057`: 19/19 steps passed.
- API 29 comparison probe run `50959197019`: 19/19 steps passed.
- Official JNI build-inclusion POC run `50959197106`: API 24, API 29 non-diagnostics, and API 29 diagnostics configurations all completed successfully (46 steps each).

The latest Android CI native compiler logs for the two Gradle AAR jobs contain no warnings at either VpnM-owned JNI attach site (`SoftEtherClient/src/main/cpp/jni/softether_jni.c` or `SoftEtherEngine/android/vpnm_dns_resolver_jni.c`). This verifies that the earlier `AttachCurrentThread` pointer-type diagnostics are absent from those builds. It does not imply that all upstream warnings are eliminated: the Kotlin deprecation warning for `ConnectivityManager.allNetworks` and AGP's "Unable to strip" notices for the three packaged native libraries remain visible and are not compile failures.

Artifacts from Android CI run `50959624523` (all on branch `feature/softether-native-engine`, commit `b423099...`):

| Artifact | Artifact ID | Size | SHA-256 of artifact archive |
|---|---:|---:|---|
| API 24 official Gradle AAR + consumer/instrumentation bundle | `17505814406` | 20,815,055 bytes | `7d67feffef5dbc7d7b058ad036ce3f1e25344aae27c5a00924d2492692a6224c` |
| API 29 official Gradle AAR + consumer/instrumentation bundle | `17506669059` | 20,672,641 bytes | `b965c6cfbd484984c355d647aee1dfae893b6947dc0fc134523eabdf4c54c845` |
| SoftEther instrumentation APK pair | `17507776272` | 25,431,359 bytes | `01660348784d3f21064c03077baf3c005c38205c334566a24214e883ad4f9234` |
| VpnM arm64 Android 8+ release APK | `17508250321` | 14,196,559 bytes | `f455264830a670f64d6240d7542b625a4b389e226c0f3929f7d36f04a93c9204` |

The API 24 and API 29 AAR jobs re-verified the three ARM64 libraries, `hamcore.se2`, absence of the VpnM-owned service/lifecycle fixture classes from AAR `classes.jar`, and presence of the probe service in consumer DEX. The instrumentation APK bundle was produced, but these are build/package checks; no instrumentation test was executed on a physical device by these workflows.

### Physical real-server probe readiness and remaining acceptance

The checked-in runner `SoftEtherEngine/tools/run_real_server_probe.ps1` and `SoftEtherEngine/REAL_SERVER_PROBE.md` define the next physical-device test. The integration test requires a reachable TCP listener, exact hub and disposable password user, numeric reachable IPv4 injected for the TLS hostname, and either (a) a matching custom DER CA or (b) a chain trusted by Android's effective platform trust store. `CheckServerCert=true` and hostname verification remain enabled. The password is transferred over ADB stdin into the debuggable consumer app's private files, not passed as an instrumentation argument.

Important test boundary: the current real-server probe's bound callback Service acknowledges the socket-protection callback but does not itself call `VpnService.protect()` or bind a socket to a selected Android Network. The probe also establishes no Android TUN. Its PASS markers can prove native session authentication, negotiated IPv4 DHCP configuration, callback invocation and teardown only; they cannot prove production socket protection, TUN ownership, routed user traffic, DNS leak prevention or bidirectional tunnel traffic.

The negative TLS probe separately requires both an untrusted-chain rejection (native error 85) and a trusted-chain hostname-mismatch rejection (native error 149), with teardown markers. Do not run the positive real-server test against a private-CA server in platform mode, or pass a custom CA in platform mode.

No physical-device execution result is available yet. Keep the SoftEther module isolated and do not merge it into `main` or alter production VpnService/TUN ownership until real-server TLS/authentication/DHCP, negative TLS, callback lifecycle, physical TUN traffic and production adapter gates have independently passed.


## VPN Gate public relay: anonymous real-server probe support (2026-12-22)

The operator supplied a currently TCP-connected VPN Gate public relay endpoint: IPv4 `219.100.37.185`, TCP `443`, virtual hub `VPNGATE`, username `vpn`, anonymous authentication, and no proxy. The listing also reports DDNS `public-vpn-227.opengw.net` and machine hostname `public-vpn-12-09.vpngate.v4.open.ad.jp`. These are operator-supplied values, not independently re-probed from the Android device.

Source review found that the CFG mapper and `SeNative.buildAnonymousAccountCfg` already support anonymous auth (`AuthType=0`, no password hash/encrypted password), but the real-server instrumentation test and PowerShell runner had been hard-wired to password authentication. The isolated probe now supports `-AuthMethod anonymous` without requesting or staging a password:

- instrumentation commit `d017abfa4636fb507728d2e7286444af83e4fd41`: select `buildAnonymousAccountCfg`, assert `AuthType=0`, `HashedPassword=0`, and `EncryptedPassword=0`; password mode remains unchanged.
- runner commit `1d1dc5ae8d92bb2406f9d5ca76f071262ea0670b`, followed by syntax correction `4feaff9914cf0be5c55813e3bfaf5125b46a4872`: add `-AuthMethod password|anonymous`; anonymous mode never prompts or stages a password; negative-TLS remains password-only.
- regression contract commit `0b8b65d8e49dd94ca7a76e1179053b39afb77311`.
- public-relay instructions commit `b8cb44512df1506bfc72828f88d4f7bc920a64af`.
- documentation contract commit `5219d31ac65b5c032550355e0b7bb4d8bbb28d8a`.

The candidate invocation is documented in `SoftEtherEngine/REAL_SERVER_PROBE.md`: `-HostName public-vpn-227.opengw.net -ServerIPv4 219.100.37.185 -Port 443 -Hub VPNGATE -Username vpn -AuthMethod anonymous -TlsTrustSource platform`. The DDNS name is only a candidate TLS identity. The alternate machine hostname may be used only if it is the exact certificate SAN identity. The numeric IP is solely the injected destination; it must not replace the TLS hostname.

Credential clarification from official sources: VPN Gate's public landing page advertises generic username/password `vpn`/`vpn`, and its L2TP/IPsec instructions use both. For this SoftEther SSL-VPN probe, use hub `VPNGATE` and anonymous username `vpn`; the SoftEther manual explicitly says Anonymous Authentication requires only a username, so the password is not part of this authentication exchange. Keep CFG `AuthType=0`; use `AuthType=1` only if an observed SoftEther server response proves password authentication is required. VpnM's probe keeps `CheckServerCert=true` and hostname validation enabled; a platform trust or hostname mismatch must be reported as a TLS rejection, not bypassed. The supplied endpoint's advertised TCP support does not prove phone-side reachability, platform CA trust, certificate SAN identity, anonymous authentication acceptance or DHCP. No device test has been run by this source update.

Fresh CI workflows were triggered for the new anonymous-mode test and runner changes. Their pending/running/completed results must be inspected before treating the feature as build-verified. No production VpnService/TUN code or `main` branch was changed. Even a successful anonymous session/DHCP probe will not prove production socket protection, Android TUN traffic, DNS leak prevention or bidirectional routing.


### Anonymous-probe implementation review and CI correction

The first JNI POC run on the anonymous-mode test commit exposed a defect in the newly added Python source-contract assertion (it looked for a PowerShell conditional in the Kotlin instrumentation file). The implementation itself had reached the contract-test stage; the assertion was corrected in `4fc3ee8b372c1028c4498e6a4f84c5159556da00`. A subsequent source review caught and removed a stale reference to the old function-scoped password file in the instrumentation teardown (`c0b261921fe47eeba23e65705bdb732a70ab5b0c`). The actual compile and test result must come from the latest workflow, not from these source edits alone.

The runner and probe were also reviewed after correction:
- PowerShell builds the instrumentation argument list without an empty nested array.
- Password mode retains the existing secure stdin handoff and private-file cleanup.
- Anonymous mode does not request, stage, or pass a password; it supplies `auth_method=anonymous`.
- The instrumentation only requires `password_file` in password mode and validates the resulting anonymous CFG's three auth fields.
- The final source changes on this path are in commits `d017abf`, `1d1dc5a`, `4feaff9`, `0b8b65d`, `4fc3ee8`, and `c0b2619`; the operator-specific example and safety limitations are recorded in `SoftEtherEngine/REAL_SERVER_PROBE.md`.

A complete fresh workflow matrix is running for the corrected source commit `c0b261921fe47eeba23e65705bdb732a70ab5b0c`: API24 compatibility, API29 comparison, JNI build-inclusion (API24 and API29 diagnostics/non-diagnostics), and Android CI. These results must be polled before describing anonymous probe support as build-verified. The user-provided VPN Gate relay has not yet been tested from the Redmi Note 10. Its client profile's disabled certificate verification is not an acceptable setting for VpnM; only a matching certificate SAN and trusted chain under `CheckServerCert=true` can proceed to authentication/DHCP acceptance.


### VPN Gate anonymous probe: CI outcome (2026-12-22)

For commit `46717e0536ec0dab0ec69ab11940f28bfc4cb517`, the dedicated official-source Android builds completed successfully:
- API24 Gradle AAR + consumer APK + instrumentation APK: workflow `50974050865`, job `157371838652`, 17/17 steps successful. Artifact `softether-official-gradle-api24-arm64`, ID `17513550291`, SHA-256 `99e7b00a1d47509a5057ae0059d365bff90308bd84c8e2605d0bfd88c77bb6ee`.
- API29 Gradle AAR + consumer APK + instrumentation APK: same workflow, job `157371838682`, 17/17 steps successful. Artifact `softether-official-gradle-api29-arm64`, ID `17513365365`, SHA-256 `e7f1a0993c73816fd3a31e0c193457e9f4101ad7226ce033fa31d74d470b3568`.

The same Android CI workflow's unrelated `build-pro` job failed before executing the scoped DNS unit tests: Gradle could not resolve plugin marker `org.jetbrains.kotlin.jvm:2.4.0` from Google, Maven Central, or Gradle Plugin Portal. The C DNS lifecycle test immediately before it passed. This is a dependency-resolution/build configuration gate, not evidence of an anonymous-auth test failure. Do not mark the overall Android CI green until the Kotlin plugin resolution issue is independently resolved or the job is rerun successfully.

The three dedicated JNI matrix jobs (API24; API29 diagnostics off; API29 diagnostics on) completed successfully on parent source commit `c0b261921fe47eeba23e65705bdb732a70ab5b0c`, 46/46 steps each (workflow `50973641960`). API24 and API29 compatibility probes also passed 19/19 steps each. These validate build/source integration, not a live VPN Gate session.

No real-server run has yet been executed on the Redmi Note 10. The VPN Gate endpoint, TLS SAN/chain, anonymous-auth acceptance and DHCP remain pending physical-device verification. No production VpnService/TUN changes or main-branch changes were made.


### Physical VPN Gate probe: harness assertion correction (2026-12-22)

Operator-reported Redmi Note 10 / Android 13 / API 33 run against VPN Gate `219.100.37.185:443` reached the instrumentation harness but failed before `REAL_SERVER_NATIVE_CONNECT_BEGIN`. Two attempts produced the same assertion at `SoftEtherRealServerIntegrationTest.kt:246`: the test required normalized CFG `HashedPassword == "0"` and `EncryptedPassword == "0"` for Anonymous auth. No TCP/TLS/auth/Hub/DHCP attempt occurred in the app. Device-side prerequisite checks reported DNS resolution to the supplied IP and TCP/443 reachability; those checks are not evidence of a SoftEther session.

Root cause: `SeCfgFromTriples` omits zero-length BYTE items when composing normalized CFG. Therefore an explicit zero sentinel may be absent (`null`) after parse/compose/parse. This is consistent with Cedar's anonymous client-auth serialization, which emits no password credential fields. The original assertion incorrectly treated absence as a retained password.

Correction committed as `c15b21cef3bec4e53b7ab69eabfa5d3b8f14dfd1`: the instrumentation contract accepts only `null` or `"0"` for both password fields and continues to reject any non-empty value. `AuthType == "0"`, certificate verification, platform CA seeding, IPv4/DHCP profile checks and native CFG loading assertions remain unchanged. No production authentication code, TLS policy, VpnService/TUN owner or `main` branch was changed.

The operator reports that the failed pre-connect attempt reached `nativeRelease` cleanup and produced Mayaqua counters with zero memory blocks and balanced thread/lock/ref creation and release. Because no native session handle was created, this does not validate teardown of a live server session.

Rebuild/CI triggered by the correction: Android CI `50988337011`, JNI POC `50988337144`, API24 compatibility `50988337068`, API29 comparison `50988337205`. At documentation time these runs were queued. Physical real-server retest remains pending; do not claim TCP/TLS/auth/Hub/DHCP success or a live-session teardown pass until the new instrumentation APK runs on-device and emits the corresponding markers.


### Rebuild completed after anonymous CFG harness fix (2026-12-22)

All four workflows triggered by `c15b21cef3bec4e53b7ab69eabfa5d3b8f14dfd1` completed successfully:
- Android CI `50988337011`: API24 Gradle job 17/17, API29 Gradle job 17/17, `build-pro` 32/32.
- JNI POC `50988337144`: API24, API29 diagnostics-off, API29 diagnostics-on each 46/46.
- API24 compatibility `50988337068`: 19/19.
- API29 compatibility `50988337205`: 19/19.

The API29 JNI POC artifact `softether-official-runtime-api29-arm64` (artifact ID `17517831596`, GitHub SHA-256 `295f651f69ce0a0e933c87c1f2303753325d1f911d4e1720c1d44d2ddace146d`) was downloaded and inspected. It contains all three required files: `official-runtime-release.aar`, `consumer-debug.apk`, and `consumer-debug-androidTest.apk`. Extracted APK SHA-256:
- consumer app: `d76be6c471c6a2bfeb408f3fecad072e8e6f3edc3a2aa227d2d59cc466ffe6f0`
- instrumentation APK: `92a502c0d06f7b3976eda5ea676a503d59891e9bb5dd8ea8fad94fe7d64d289c`

The separate Gradle API29 artifact `17516758747` contains the AAR and consumer app APK only; it does not contain the instrumentation APK. The separate `softether-instrumentation-apks` artifact `17518002380` contains a 56.7 MB `SoftEtherClient-debug-androidTest.apk`, not the matching consumer instrumentation APK. For the physical retest, use the matched app + instrumentation pair from artifact `17517831596`, not a cross-workflow mix.

The checked-in PowerShell runner was re-read at blob `4aa82f100c00a8910270316e5a2fb8fe4d9d254b`; it expects `API29/consumer-debug.apk` and `API29/consumer-debug-androidTest.apk` under `-BundleRoot`, and supports the supplied VPN Gate invocation with `-Port 443`, `-AuthMethod anonymous`, and `-TlsTrustSource platform`. TLS verification remains enabled. These CI/build results do not establish a real-server session; device retest and both runtime markers remain pending.

## 2026-12-22 physical real-server evidence and TUN integration boundary

### Real-server protocol evidence (user-reported physical runs)

Three consecutive Redmi Note 10 / Android 13 API 33 runs against `vpn868315099.opengw.net` (numeric destination override `220.126.212.97:995`) passed TCP, TLS with hostname verification enabled, anonymous authentication, `VPNGATE` hub session, DHCP ACK/IPv4 configuration, and native teardown. Each run emitted `REAL_SERVER_AUTH_DHCP_PASS` and `REAL_SERVER_SESSION_TEARDOWN_PASS`; assigned addresses were `10.211.1.66/16`, `10.211.1.67/16`, and `10.211.1.8/16`; no DHCP NAK or native memory leak was reported. This is user-provided physical evidence, not CI evidence. See the detailed run table in `SOFTETHER_VPNGATE_REAL_SERVER_DHCP_NAK_ANALYSIS_2026-12-22.md`.

### TUN evidence boundary re-audit

Inspection of the current consumer instrumentation sources confirms that existing TUN probes must not be described as native SoftEther production data-path validation:

- `TunDescriptorProbeTest` establishes and inspects a real Android `VpnService` descriptor, but does not attach that descriptor to the native SoftEther VLan packet pump.
- `TunPacketDeliveryProbeTest` writes one synthetic IPv4/UDP packet to the isolated fixture TUN and verifies local UDP delivery. Its own class documentation explicitly says no JNI or production packet-pump code is involved.
- `TunLifecycleBarrierProbeTest` validates worker-stop-before-close behavior with fixture-created Java threads and a fixture service; its own documentation says it does not exercise the production SoftEther packet worker or native packet pump.
- `OfficialSoftEtherTunCoordinator` and `OfficialSoftEtherNativeTunOperationsAdapter` encode the intended ordering and failure-retention contract (native disconnect/join before service-owned TUN close), but source-level coordinator tests and fixture probes are not proof that a live real-server session is wired through this adapter in the production VpnService.

Accordingly, current evidence supports the SoftEther control/session plane and separate Android TUN fixture/ownership contracts. It does **not** yet establish end-to-end native packet forwarding, VpnService socket protection, DNS forwarding for application traffic, or production VpnService lifecycle integration. No production service wiring is approved by this audit.

### Required next integration gates (keep isolated until passed)

1. Build a consumer-only integration harness that uses the existing VpnM-owned TUN descriptor owner and the exact native session handle from the real-server connection; do not introduce a competing VpnService or second TUN owner.
2. Prove native attach success and verify that the attached FD is the descriptor owned by the service. Fail closed if descriptor validation or socket protection fails.
3. Exercise bidirectional traffic with a deterministic local/remote test endpoint: app-originated packet through TUN/native SoftEther and return packet back to the app. Capture packet counts, lengths, checksums, and sequence identifiers at both boundaries.
4. Verify DNS resolution and application traffic independently; native DNS callback counts alone are not proof of application DNS forwarding.
5. Inject stop/disconnect races and prove VLan/IPv6 worker join completes before the service owner closes the descriptor. On timeout/failure, retain descriptor/handle ownership rather than closing a descriptor still visible to native workers.
6. Repeat on API 24 and API 29 build variants, then on physical API 33; record artifact hashes and device logs. Only after all gates pass should a separate production adapter proposal be considered.

No production VpnService, TUN owner, packet-pump, or `main` changes were made as part of this audit.

## 2026-12-22 clarification: isolated real-session-to-TUN composition exists

A source re-audit found that the isolated consumer already contains a composed real-session-to-TUN test path; it is more advanced than the standalone fixture probes summarized above. This corrects the earlier evidence description without changing the production boundary.

The exact test-only composition is:
`OfficialSoftEtherTestVpnService` → `OfficialSoftEtherAndroidSessionOwner` → `OfficialSoftEtherNativeSessionLifecycleImpl` → `SeNative.nativeSetTunFd(handle, fd)` → patched official `VLanAndroidSetTunFd` / VLan packet pump.

The service establishes its own Android `VpnService.Builder` interface using the negotiated address, borrows the session-owned descriptor under `TunOwnershipCoordinator.withHandle`, and does not close it itself. Native socket callbacks call the actual `VpnService.protect(fd)` and bind the socket to the selected validated physical `Network`; the DNS resolver is installed before native startup. Stop follows the native worker join and callback barriers before releasing the service-owned descriptor.

This path is packaged only in the isolated consumer APK. The release-intended AAR excludes `OfficialSoftEtherTestVpnService`, `TunOwnershipCoordinator`, and the process-lifetime registry classes; the consumer DEX contains the test service. The API29 Gradle workflow run [51029416577](https://github.com/morteza-taheri/VpnM/actions/runs/51029416577) completed successfully, compiled both consumer and instrumentation APKs, checked the AAR class boundary, and uploaded artifact [17533749215](https://github.com/morteza-taheri/VpnM/actions/runs/51029416577/artifacts/17533749215), SHA-256 `da13c1995797a702fabb6f4c7a1e503645d9245c10f27e34e050ced12f99f20d`.

**Evidence status:** source composition and packaging are verified; physical TUN attach plus real browser traffic through the real server has not yet been run/reported. The physical sequence and validated VPN Gate endpoint are recorded in `SoftEtherEngine/ANDROID_TUN_PHYSICAL_ACCEPTANCE_PLAN.md`. This remains a test-only consumer service; no production `SoftEtherVpnService` or `main` wiring is approved.
