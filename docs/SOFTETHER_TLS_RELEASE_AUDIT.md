# SoftEther Android Native Runtime — TLS Release and Dependency Audit

Date: 2026-12-20
Branch: `feature/softether-native-engine`
Audited branch head: `450f8af51a7653f68a887b1c69aaa2aa810a06d9`
Pinned SoftEther source: `5be682bda753b65a24b9ee87edf336a105a9a87a`

## 1. Confirmed dependency provenance

The repository's `SoftEtherEngine/UPSTREAM.lock` records:

- SoftEther Developer Edition 5.02 at the exact commit above.
- vcpkg commit `c424a39c3297a88fd83c6c797fcc3be932afed2a`.
- OpenSSL 3.5.10, libsodium 1.0.22, and zlib 1.4.
- Android NDK 30.0.16248370, CMake 4.1.2, JDK 25.
- arm64-v8a as the primary ABI; the engine's declared minimum Android API is 24.

The official JNI CI workflow checks out the pinned vcpkg commit and passes the upstream checkout as `VCPKG_MANIFEST_DIR`. The Android runtime CMake uses `find_package(OpenSSL CONFIG REQUIRED)`; it does not itself specify a version. Therefore the lock + pinned vcpkg revision establish intended package provenance, but the final build must still archive the resolved vcpkg package metadata and inspect the linked shared objects. Do not infer the final runtime version from a CMake requirement alone.

## 2. Important OpenSSL 3.5.10 interpretation

The TLS architecture notes previously left the OpenSSL package version unresolved. The lock file resolves the intended package version to 3.5.10 for this pinned vcpkg snapshot.

That does **not** prove that post-quantum hybrid groups are negotiated in the APK. The Android runtime CMake explicitly forces `OQS_ENABLE=OFF`; the upstream TLS path may still attempt OpenSSL-native hybrid group names, but availability and negotiation must be proven from the exact built library and a real handshake. Record the negotiated group when the API exposes it. A compiled capability or accepted configuration call is not a negotiated session result.

## 3. TLS key logging — release blocker until disproven

The pinned-source audit recorded that `NewSSLCtx()` unconditionally installs `keylog_cb_func` through `SSL_CTX_set_keylog_callback()`, and that the callback forwards key-log text to Mayaqua `Debug()`.

The VpnM official JNI workflow configures the native runtime with `CMAKE_BUILD_TYPE=Release`; the CMake file defines `NDEBUG` and `VPN_SPEED` for non-Debug builds. It only defines `SE_DEBUG_LOG` for Debug builds. This is not sufficient evidence that the OpenSSL key-log callback is absent in Release: callback registration is a separate source path, and the Debug implementation's release behavior has not yet been proven by a source-level call-chain audit.

Required before production adoption:

1. Trace `Debug()` and every downstream sink in the exact pinned source, including Android logcat, files, crash/diagnostic export and compile-time guards.
2. Prefer compiling the callback registration and callback body out of Release builds using an explicit build macro; do not rely only on log filtering.
3. Add a host/source-contract test that fails if the Release configuration can register or emit the TLS key-log callback.
4. Add an Android Release artifact check that verifies the production library contains no active key-log registration path.
5. Keep diagnostic TLS secrets out of logs, crash reports, bug reports and exported support bundles.

Until these checks pass, classify TLS key logging as an unresolved release-security blocker. Do not claim that Release is safe merely because the build is optimized or `NDEBUG` is defined.

## 4. TLS policy that must remain invariant

- Secure certificate-chain and hostname validation remain enabled by default.
- A destination-IP override changes only the route/DNS result; it must not change SNI or certificate identity.
- Additional CA installation is explicit and occurs before connect.
- Any insecure mode is explicit, profile-scoped, visibly indicated and never an automatic fallback.
- No TLS key material, credentials or private keys may enter diagnostic output.

## 5. CI and branch status at audit time

- Android CI run `50637244775`, run number 3229, for the audited head was pending when inspected. No pass/fail conclusion is available yet.
- The branch was 682 commits ahead and 12 commits behind `main`. The 12 main-only commits include overlapping SoftEther-related files (including JNI, native crypto/RUDP, throughput tests and a new official-core POC workflow), plus app/Auto Mode changes. Do not fast-forward or merge blindly. Review the 12 commits and resolve/test overlaps before synchronizing.
- No production backend switch or merge to `main` is authorized by this audit.

## 6. Next engineering gates

1. Complete the pinned-source `Debug()` sink audit and implement a Release-only key-log exclusion patch in the disposable upstream build.
2. Add and run the Release key-log regression test before changing upstream code in the tracked submodule.
3. Export resolved vcpkg package metadata and inspect `libvpnm_softether_official.so`, `libcedar.so`, and `libmayaqua.so` dependencies/version strings.
4. Review the 12 main-only commits for safe, relevant SoftEther changes; do not merge unrelated Auto Mode/application work into the native-engine branch without a reason.
5. Continue native packet-path work only after the release-security gate is defined and testable.

This document records audit evidence and acceptance gates; it does not certify the engine for production.
