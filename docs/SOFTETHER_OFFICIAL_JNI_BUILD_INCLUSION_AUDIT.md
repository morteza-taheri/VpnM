# Official SoftEther JNI Build-Inclusion Audit

**Date:** 2026-12-10  
**Branch:** `feature/softether-native-engine`  
**Scope:** Verify whether the pinned official Android JNI API is actually part of the VpnM Android runtime build.

## Finding

The official CFG/session JNI API is **not currently available in the VpnM app runtime**. The successful API 24/API 29 probes compile the official Android sample in disposable CI checkouts; they do not compile that official JNI bridge into the `SoftEtherClient` AAR or VpnM APK.

This is a build-inclusion boundary, not a Kotlin adapter implementation detail. Do not implement a production-looking Kotlin wrapper that declares the upstream methods unless the corresponding JNI symbols and native library are packaged in the same runtime artifact.

## Repository evidence

1. Root `settings.gradle` includes `:SoftEtherClient`, `:app`, `:vpnLib`, `:sstpClient` and `:routingCore`. It does not include `SoftEtherEngine/android/dns-tests` or `dns-android-check`; those are standalone validation projects.
2. `SoftEtherClient/build.gradle` builds its own CMake project at `SoftEtherClient/src/main/cpp/CMakeLists.txt`.
3. That CMake project compiles `jni/softether_jni.c` into `libsoftether.so`.
4. The current JNI exports belong to `vn.unlimit.softether.client.SoftEtherClient`: `nativeCreate`, `nativeDestroy`, `nativeConnect`, `nativeConnectWithHub`, `nativeSend`, `nativeReceive`, and related legacy operations.
5. The current JNI source does not export the official sample methods `nativeCfgDefault`, `nativeCfgParse`, `nativeCfgCompose`, `nativeHashPassword`, `nativeEncryptPassword`, `nativeInit`, `nativeRelease`, `nativeGetStatus`, or `nativeSetTunFd`.
6. The root app can therefore load the existing VpnM library, but it cannot safely call the official sample's `SeNative` declarations merely because the isolated official sample builds successfully in CI.

## Consequence for the next implementation step

The new official engine needs an explicit, reproducible native build-inclusion plan before its Kotlin adapter can be wired:

- Build the pinned Cedar/Mayaqua Android core and the official Android VLAN/session adapter for each supported ABI from the exact pinned upstream revision.
- Apply and test the VpnM socket-protection and forward-DNS hooks in that same native build.
- Package the resulting official runtime under a distinct library identity initially (do not overwrite the current `libsoftether.so`).
- Add a dedicated VpnM-owned Kotlin/JNI facade whose declarations exactly match the symbols exported by that new library.
- Verify APK/AAR contents and exported JNI symbols in CI, including API 24 and API 29 arm64 probes and the app's supported ABI matrix.
- Only then bind `OfficialSoftEtherAccountCfgFactory` to the real official CFG functions and proceed to Cedar process ownership/session cancellation.

Do not copy the upstream `SeNative.kt` class into the app as a declaration-only shortcut. Do not rename or replace the legacy JNI library while the existing backend remains the production fallback.

## Validation boundary

On commit `392dd6928b903a38ec6d97c86bc3719ccdaee36d`, the following CI runs completed successfully:

- [VpnM Android CI](https://github.com/morteza-taheri/VpnM/actions/runs/48524335864)
- [Official API 29 arm64 sample build](https://github.com/morteza-taheri/VpnM/actions/runs/48524336105)
- [Official API 24 arm64 sample build](https://github.com/morteza-taheri/VpnM/actions/runs/48524336218)

The Android CI includes the pure Kotlin account-CFG factory/mapper tests and app builds. The API probes establish that the pinned official sample can be built and packaged at those API levels. None of these runs proves that the official JNI library is packaged into VpnM, that a device can load it, or that a live SoftEther connection works.

## Decision

Keep the official engine isolated. The next coding milestone is the **native build and packaging integration**, not a runtime service switch. The current `SoftEtherClient` library, production source sets, and `main` branch remain untouched.

## Follow-up: upstream Android CMake integration shape

The pinned upstream build files were inspected directly after the initial audit. The official Android sample is not just a small JNI CMake target:

- Gradle's `:app` is an **Android application** module, not an Android library.
- Its `externalNativeBuild` points to `SoftEtherVPN-Android/CMakeLists.txt` (the Android build entry point), not to `app/src/main/cpp/CMakeLists.txt`.
- That CMake entry point adds the upstream repository root as a CMake subproject, resolves OpenSSL/libsodium/zlib through the pinned vcpkg manifest/triplet, and builds the upstream `mayaqua` and `cedar` targets.
- It then builds the official `softether` JNI shared library from `app/src/main/cpp/se_jni.c` and `se_cfg.c`, linking it to `cedar`, `mayaqua` and Android system libraries.
- The official Kotlin facade loads `System.loadLibrary("softether")`; its declarations cover process runtime, CFG conversion, status/configuration, TUN fd attachment and session disconnect.

### Integration consequence

Do not try to solve this by adding the upstream `:app` Gradle project to VpnM's `settings.gradle`, or by copying only `se_jni.c`. That would introduce a second Android application identity and manifest/service ownership, or produce unresolved Cedar/Mayaqua dependencies.

The appropriate next build experiment is a **dedicated Android library module** (kept out of the production app dependency graph initially) with a VpnM-owned CMake entry point that:

1. Reuses the pinned upstream root as a CMake subdirectory and resolves the exact pinned vcpkg dependencies/toolchain.
2. Builds the upstream core targets and a VpnM-owned JNI bridge as a distinct shared library (for example, `vpnm_softether_official`, not `softether`).
3. Includes the existing VpnM socket-protection and DNS callback adapters and the corresponding Mayaqua hooks in the same native target.
4. Exposes a small Kotlin facade whose `System.loadLibrary` name and `external` signatures match the new bridge exactly.
5. Produces an AAR and verifies its `jni/<abi>/*.so` contents, JNI dynamic symbols, and a consuming test APK before the library is added to the app.

This is a build architecture proposal based on the pinned upstream CMake/Gradle layout; it has not yet been implemented or validated. In particular, CMake target reuse, upstream global compile definitions, hamcore asset/path handling, and Android library packaging still need a dedicated proof build.


## Follow-up: isolated native build and AAR packaging POC

The first dedicated VpnM-owned CMake build-inclusion workflow was added at
`.github/workflows/softether-official-jni-poc.yml`, with its CMake entry point at
`SoftEtherEngine/android/official-runtime/CMakeLists.txt`.

On commit `b528bab3a80e45706fa5eab7416c56cc415ee5a1`, both native build matrix legs
completed successfully:

- [Official JNI API 24/API 29 native build](https://github.com/morteza-taheri/VpnM/actions/runs/48538507416)
- [Android CI for the same commit](https://github.com/morteza-taheri/VpnM/actions/runs/48538507407)

The workflow built the pinned upstream Cedar and Mayaqua libraries plus the distinct
`libvpnm_softether_official.so` bridge for arm64-v8a. It verified the official CFG
JNI exports and the VpnM socket-protector/DNS-resolver adapter exports. Artifact inspection
also confirmed the three outputs are Android AArch64 ELF shared objects and that the
JNI bridge's direct shared-library dependencies resolve to `libcedar.so`,
`libmayaqua.so`, and Android system libraries.

The downloaded artifact initially contained a ZIP nested inside GitHub's artifact ZIP.
This was an artifact-layout issue, not a native build failure. The workflow was changed
to upload the staged `jni/arm64-v8a` directory directly.

A separate standalone Gradle project has now been added under
`SoftEtherEngine/android/official-runtime-library`. It contains an Android Library
module with a deliberately narrow CFG-only `org.softether.android.SeNative` facade,
plus a tiny consumer application. It is intentionally not included in VpnM's root
`settings.gradle` and is not a dependency of `:app`. The next CI run attempts to
prove that the three native libraries are packaged into both the AAR and a consuming
APK. This packaging proof is pending; it must pass before considering any runtime
integration.

The facade intentionally does not expose native session, TUN, Cedar init/release, or
disconnect methods. Those APIs remain blocked until process-global Cedar ownership,
session lifetime, worker joining, and cancellation-during-connect have a safe owner.


## Follow-up: AAR/APK packaging verified and offline JNI smoke-test entry point (2026-12-10)

The standalone Android Library and consumer APK packaging gate is now green on commit
`7f4c5cd3ed3d16096886aaff75e2dfffebfee9c5`:

- [API 24 + API 29 native/AAR/consumer packaging workflow](https://github.com/morteza-taheri/VpnM/actions/runs/48573239864): both matrix jobs passed every step, including AAR/APK verification and artifact upload.
- Artifact IDs: API 24 `16419276636`, API 29 `16417214049`.
- Both downloaded artifacts were inspected locally. Each AAR contains exactly the expected arm64-v8a native runtime entries under `jni/arm64-v8a/`, and each consumer APK contains the corresponding entries under `lib/arm64-v8a/`: `libvpnm_softether_official.so`, `libcedar.so`, and `libmayaqua.so`. The three libraries' presence and non-zero sizes were verified in both package types for both API legs.

The consumer activity now invokes an offline CFG JNI smoke-test sequence through
`SeNative.runCfgSmokeTest()`: load the distinct bridge, generate an official default
profile, parse its path/type/value triples, compose them back to CFG text, and parse
the result again. This test does not initialize a Cedar session, open sockets, attach
a TUN descriptor, or connect to a VPN server. It is intended to turn the consumer APK
into a direct runtime probe when installed on a compatible arm64 Android device.

**Runtime result is still pending.** The green CI run above built and inspected the APK
before the activity was changed to execute the smoke test. The next CI run must rebuild
the updated consumer APK. After that, the APK must be installed and launched on an
arm64 Android device/emulator; a successful package check alone is not evidence that
`System.loadLibrary` or the CFG JNI calls execute successfully at runtime.

The official sample's `nativeCfgDefault()` emits `CheckServerCert=false` by default.
That upstream default is not accepted as VpnM's security policy: the future account-CFG
factory/adapter must explicitly enforce certificate verification and must never silently
downgrade certificate/key authentication. The smoke test is only checking serialization
and JNI reachability, not approving the generated profile for production use.

The standalone module remains outside root `settings.gradle` and the production app
dependency graph. The legacy `SoftEtherClient`, production service, and `main` branch
remain unchanged.


## Follow-up: rebuilt consumer APK and artifact inspection (2026-12-10)

The next CI run rebuilt the consumer application with the activity-level CFG JNI smoke test included:

- [API 24 + API 29 native/AAR/consumer build](https://github.com/morteza-taheri/VpnM/actions/runs/48580140738): both matrix jobs passed all 16 build and verification steps.
- Commit: `78b2388f4632d52764bb7ee6cdf086d2d6174391`.
- Artifact IDs: API 24 `16422910574`; API 29 `16421876717`.
- Both downloaded ZIP artifacts were inspected. Each contains the release AAR and debug consumer APK. The AAR contains `jni/arm64-v8a/libcedar.so`, `libmayaqua.so`, and `libvpnm_softether_official.so`; the APK contains the corresponding three entries under `lib/arm64-v8a/`. All entries have non-zero sizes.
- The consumer APK DEX payloads contain the `runCfgSmokeTest`, `VpnM JNI smoke test`, and `PASS` strings, confirming that the updated activity and smoke-test call are present in both API artifacts.

**Device execution remains pending.** The artifacts are arm64-v8a only. Install and launch the consumer APK on a compatible arm64 Android device to verify actual library loading and CFG JNI execution. This is an offline serialization/JNI probe only; it does not validate Cedar lifecycle, VPN session creation, TUN routing, socket protection under live traffic, or a SoftEther connection. The official runtime remains isolated from the production app and `main`.


## Follow-up: device smoke-test failure analysis and corrected bootstrap (2026-12-10)

The first device run installed both API 24 and API 29 consumer APKs, but launching each showed a blank screen briefly and then the process closed. This is **not** a passing runtime test.

Inspection of the pinned upstream `SeNative.kt` explicitly documents that the CFG text bridge requires `nativeInit()` to have run. The initial VpnM smoke-test facade called `nativeCfgDefault/Parse/Compose` without initializing Mayaqua/Cedar. The upstream Android initialization path also extracts `hamcore.se2`, calls `nativeSetPaths(hamcore, cacheDir)`, and only then calls `nativeInit()`. The POC omitted that prerequisite asset and initialization sequence. This is a confirmed harness defect and is the leading explanation for the observed process exit; a native crash can bypass Kotlin's `runCatching` handler.

The isolated harness has been corrected to:
- build the official `hamcore.se2` using the pinned upstream `hamcorebuilder` and package it in the consumer APK;
- copy the asset into app-private storage and call `nativeSetPaths` before `nativeInit()`;
- execute CFG default/parse/compose/parse only after initialization;
- call `nativeRelease()` in a `finally` block after successful initialization;
- display stage-by-stage progress and log failures under `VpnMSoftEtherPOC`;
- include an explicit launcher icon;
- verify the native JNI exports for `nativeSetPaths`, `nativeInit`, and `nativeRelease` in CI.

The rebuilt API 24/API 29 artifacts are pending CI validation. Do not interpret the previous device run as evidence that the official runtime works. Even a successful corrected CFG smoke test will validate only hamcore setup, runtime init/release, and offline CFG JNI calls—not VPN session lifecycle, socket protection, TUN routing, or live connectivity.


### Follow-up: valid API-matrix package identifiers (2026-12-10)

The first CI attempt for the corrected hamcore/bootstrap consumer APK successfully built
hamcore and all native libraries, but both API matrix jobs failed during Android resource
linking. The generated application IDs ended in numeric package segments
(`vn.unlimit.softether.engine.consumer.24` and `.29`), which Android rejects because
a package-name segment cannot begin with a digit.

The consumer Gradle configuration now uses the valid distinct suffixes
`.api24` and `.api29`. This preserves side-by-side installation while satisfying
Android package-name rules. The corrected build must pass the next API 24/API 29 CI run
before new APKs are distributed for device testing. No corrected device-runtime result
is available yet.


### Follow-up: corrected bootstrap build and package inspection (2026-12-10)

The package-suffix fix was validated by a fresh CI run on commit
`23543a31754ec060ba8c2130b90734ff86aeac1d`:

- [Official JNI build-inclusion POC](https://github.com/morteza-taheri/VpnM/actions/runs/48602747531): API 24 and API 29 jobs passed.
- [API 24 compatibility probe](https://github.com/morteza-taheri/VpnM/actions/runs/48602747423): passed.
- [API 29 comparison probe](https://github.com/morteza-taheri/VpnM/actions/runs/48602747614): passed.
- [Android CI](https://github.com/morteza-taheri/VpnM/actions/runs/48602747797): passed.
- Artifact IDs: API 24 `16433396378`; API 29 `16433321115`.

Both GitHub artifact ZIPs were downloaded and inspected. Each contains a release AAR
and a consumer debug APK. Both APKs contain non-empty
`lib/arm64-v8a/libcedar.so`, `libmayaqua.so`, and
`libvpnm_softether_official.so`, plus `assets/hamcore.se2` (2,988,145 bytes).
Both AARs contain the three expected native libraries under
`jni/arm64-v8a/`. APK DEX inspection confirms the stage-reporting smoke-test activity
and `runCfgSmokeTest` entry point are packaged; the launcher icon resource is also
present. The Gradle configuration sets distinct valid application ID suffixes
`.api24` and `.api29`.

**What this proves:** reproducible native build, AAR/APK packaging, hamcore inclusion,
and presence of the corrected JNI smoke-test code for both API matrix legs.

**What this does not prove:** that either APK launches successfully on a physical
device, that `nativeInit/nativeRelease` and CFG JNI calls complete without a native
crash, or that any VPN session/TUN/socket-protection path works. The prior device
failure remains unresolved at runtime until the user installs and launches these new
artifacts. The artifacts expire on 2026-12-24.

The successful Android CI run was triggered by the preceding POC commit; a later
documentation-only commit records this inspection. Production integration and merge
to `main` remain out of scope.


### Follow-up: CFG smoke-test lifecycle and round-trip hardening (2026-12-10)

A source-level comparison against the pinned upstream se_cfg.c found that the
flattened triple order is not a stable serialization invariant: the reconstruction
routine creates folders in a first pass and items in a second pass, while flattening
emits items before folders. Therefore a direct array-order equality check would
incorrectly reject a semantically unchanged CFG.

The isolated facade now performs an order-independent comparison of the complete
(path, type, value) triples after compose/parse. It preserves duplicate entries while
sorting the triples, so it detects changed, missing, or added CFG entries without
depending on folder/item traversal order.

The smoke-test operation is also synchronized at the facade boundary because the
upstream JNI bridge owns a process-global static Cedar pointer. Diagnostic stage
callbacks are best-effort and cannot prevent the finally cleanup path. Hamcore
extraction now writes to a temporary file and renames it into place only after a
non-empty copy is complete, avoiding a partially copied asset being mistaken for a
valid cache file on the next launch.

#### Lifecycle limitation retained

The pinned upstream nativeInit() JNI signature returns void and stores its
process-global Cedar pointer only after Mayaqua/Cedar initialization and NewCedar.
The Kotlin facade cannot independently distinguish every partial native-init failure
from success. A native signal/crash also cannot be caught by Kotlin. The current
initialized flag means only that nativeInit() returned to Kotlin; it is not a
proof that all internal initialization stages succeeded. Physical-device execution
and native Logcat/tombstone inspection remain mandatory. Do not expand this facade
to live sessions until a dedicated lifecycle owner and native failure contract have
been designed and tested.
