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
