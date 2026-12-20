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

The official JNI CI workflow checks out the pinned vcpkg commit and passes the upstream checkout as `VCPKG_MANIFEST_DIR`. The Android runtime CMake uses `find_package(OpenSSL CONFIG REQUIRED)`; it does not itself specify a version. The lock + pinned vcpkg revision establish intended package provenance, but the final build must still archive the resolved vcpkg package metadata and inspect the linked shared objects. Do not infer the final runtime version from a CMake requirement alone.

## 2. OpenSSL 3.5.10 and hybrid groups

The lock file declares OpenSSL 3.5.10 for this pinned vcpkg snapshot. The Android runtime CMake explicitly forces `OQS_ENABLE=OFF`; the upstream TLS path may still attempt OpenSSL-native hybrid group names, but availability and negotiation must be proven from the exact built library and a real handshake.

Record the negotiated group when the API exposes it. A compiled capability or accepted configuration call is not a negotiated session result. Archive the resolved vcpkg package metadata, compile-time OpenSSL version, linked library identity and runtime version for each API/ABI build.

## 3. TLS key logging — source hardening implemented; latest build gate not yet green-verified

The pinned-source audit found that upstream `NewSSLCtx()` registered `keylog_cb_func` through `SSL_CTX_set_keylog_callback()`, and that the callback forwarded key-log text to Mayaqua `Debug()`. This was a security-sensitive surface because TLS traffic secrets can decrypt a packet capture.

The current VpnM branch now contains an explicit fail-closed Android patch:

- `SoftEtherEngine/patches/apply_android_tls_keylog_disable.py` removes both the callback definition and its registration from the pinned upstream `src/Mayaqua/Network.c`.
- The patch requires exactly one occurrence of each upstream anchor. A changed or missing anchor aborts the patch.
- `SoftEtherEngine/tests/test_android_tls_keylog_disable.py` verifies that the callback and registration are absent after patching and that reapplying the patch fails closed.
- `SoftEtherEngine/tests/verify_android_tls_keylog_absent.py` scans C/C++ files under upstream `src/` for the callback, registration and key-log markers.
- `.github/workflows/softether-official-jni-poc.yml` runs the contract test, applies the patch to the pinned checkout, runs the source-tree verifier, builds the Release native libraries, and scans the JNI/Cedar/Mayaqua shared libraries with NDK `llvm-strings` for key-log markers.

The official runtime CMake defines `-D_DEBUG -DDEBUG` only for Debug builds; non-Debug builds receive `-DNDEBUG -DVPN_SPEED`. The JNI target receives `SE_DEBUG_LOG` only for Debug. These flags are useful but are not the security boundary. The source-removal patch is the security boundary and must remain mandatory for every Android Release configuration, including diagnostic variants.

### Evidence boundary

The patch, contract test, full source-tree verifier, workflow wiring and post-build binary scan are present in the branch. However, the latest workflow run discoverable for documentation commit `450f8af51a7653f68a887b1c69aaa2aa810a06d9` is Android CI run `50637244775`, which is cancelled. It is not evidence of a successful dedicated SoftEther JNI build. Therefore key-log removal is **implemented and statically guarded**, but the latest branch-head native Release build is **not yet Build-Verified**. Inspect or rerun the dedicated `SoftEther official JNI library build-inclusion POC` workflow and require successful API 24 and API 29 Release jobs before closing this gate.

## 4. TLS protocol and cipher negotiation

The pinned source audit in architecture section 25.25 establishes:

- The client uses OpenSSL's version-negotiating client method and explicitly disables SSLv3 in the inspected path.
- The inspected client path does not explicitly set a TLS minimum or maximum version. Do not claim a TLS 1.2 minimum or TLS 1.3-only behavior from this source alone.
- The legacy cipher list is applied conditionally when a requested cipher list is present. `SSL_set_cipher_list()` does not configure TLS 1.3 cipher suites; the inspected path does not call `SSL_set_ciphersuites()`.
- OpenSSL 3 hybrid group negotiation is attempted with classical fallbacks, but actual availability depends on the OpenSSL package and runtime build.
- The Android CMake uses `find_package(OpenSSL CONFIG REQUIRED)`; a CMake configure success alone does not establish the resolved OpenSSL version or negotiated TLS properties.

Measure handshake protocol, cipher, group (when available), certificate result and handshake duration on controlled endpoints. Keep those separate from steady-state throughput and latency measurements.

## 5. TLS trust policy remains invariant

- Secure certificate-chain and hostname validation remain enabled by default.
- A destination-IP override changes only the route/DNS result; it must not change SNI or certificate identity.
- Platform roots and any user-selected CA must be installed before Session creation/connect.
- Additional CA installation is explicit and occurs before connect.
- Any insecure mode is explicit, profile-scoped, visibly indicated and never an automatic fallback.
- No TLS key material, credentials or private keys may enter diagnostic output.
- CA injection is not certificate/SPKI pinning.

## 6. Branch and CI status at audit time

- Comparison against `main`: branch status is diverged, 740 commits ahead and 12 commits behind.
- The 12 main-only commits must be reviewed before synchronization. Do not fast-forward or merge blindly; review overlapping SoftEther, JNI, native crypto/RUDP, throughput-test, and application files, then resolve/test overlaps deliberately.
- Android CI run `50637244775`, run number 3229, is cancelled; it cannot be counted as a pass.
- No production backend switch or merge to `main` is authorized by this audit.

## 7. Next engineering gates

1. Inspect or rerun the dedicated official JNI workflow at the current branch head; confirm API 24 and API 29 Release builds and all source/binary key-log gates.
2. Export resolved vcpkg package metadata and inspect `libvpnm_softether_official.so`, `libcedar.so`, and `libmayaqua.so` dependencies/version strings.
3. Add a native handshake integration matrix for TLS 1.2 and TLS 1.3 where supported, recording negotiated values rather than assuming them.
4. Keep TLS handshake measurements separate from data-plane throughput, packet loss, latency percentiles, CPU and battery.
5. Review the 12 main-only commits for safe, relevant SoftEther changes; do not merge unrelated Auto Mode/application work into the native-engine branch without a reason.
6. Continue native packet-path work only while preserving secure TLS defaults, bounded queues, fail-closed socket protection and a single TUN owner.

This document records audit evidence and acceptance gates; it does not certify the engine for production.
