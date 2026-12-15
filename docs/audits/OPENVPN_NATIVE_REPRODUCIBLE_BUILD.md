# OpenVPN native reproducible-build experiment

Status: bootstrap / source-provenance inventory only  
Branch: `audit/openvpn-native-reproducible-build`  
Production impact: none  
Baseline VpnM commit: `319c667e6101c0808b013646e32ccd8c42c03c6f`  
Upstream Android app tree: `schwabe/ics-openvpn@406ca60e28a6a927064539c32f97a0b6839f8d3f`  
Upstream release reference: `v0.7.69` -> `f669267e2547fddca04d0bc699739137085eb633`

## 1. Safety boundary

This branch is an isolated build experiment. Do not merge it into `main`, `feature/softether-native-engine`, or any production/release branch. Do not change `vpnLib/src/main/jniLibs` or the runtime engine as part of source acquisition. The checked-in native binaries remain the production baseline until a separate, reviewed acceptance decision.

No upstream Android application module, manifest, UI, profile store, service declarations, package identity, or app versioning is to be imported wholesale.

## 2. Confirmed upstream native source pins

The `.gitmodules` file at the reviewed upstream tree identifies these source repositories. The exact gitlink commits below were read from the upstream Git tree (mode 160000), not inferred from a moving branch:

| Component | Upstream repository | Pinned commit |
|---|---|---|
| OpenVPN 2 | `schwabe/openvpn` | `c29ee42e48df0de5993f7b256829196e67e76006` |
| OpenVPN 3 | `schwabe/openvpn3` | `29f38575603890ca908551d3240406d089b0f4d0` |
| OpenSSL | `schwabe/platform_external_openssl` | `b280e0c0c81ce6f8d5291c1f8efb6712c357c28a` |
| mbedTLS | `ARMmbed/mbedtls` | `b1c8e41ae3b36a9a88e0cbee10ed38a577b54726` |
| standalone Asio | `chriskohlhoff/asio` | `8806a6803cde7054c3049d3666d3ec36786568c5` |
| LZ4 | `lz4/lz4` | `5ff839680134437dbf4678f3d0c7b371d84f4964` |
| fmt | `fmtlib/fmt` | `1be298e1bd68957e4cd352e1f676f00e07dcfb57` |

These are seven pinned Git submodules. LZO is an additional native input: upstream carries its source in the Android C++ tree and builds it through its own `lzo.cmake`; it is not one of the seven Git submodules listed above. The CMake helper for OpenSSL is supplied within the pinned OpenSSL source tree, so that path must be inspected at the pinned OpenSSL commit rather than assumed to be a top-level file in ics-openvpn.

These pins describe the source baseline only. They do not yet prove that a local build is reproducible or equivalent to the binaries shipped by VpnM.

## 3. Upstream build facts verified

From upstream `main/src/main/cpp/CMakeLists.txt` and `main/build.gradle.kts`:

- Native build is driven by CMake and uses C++23.
- Upstream Android Gradle configuration pins NDK `30.0.14904198`.
- Upstream config currently declares compileSdk 37, minSdk 23 and targetSdk 37.
- CMake builds OpenVPN 2 as shared library `openvpn`, OpenVPN 3 as `ovpn3`, utility libraries, and a PIE OpenVPN executable. The `libovpnexec.so` target is an executable target, not an ordinary shared library.
- OpenVPN 2 is linked with OpenSSL by default; mbedTLS is an optional alternative. OpenVPN 3 is configured for OpenSSL in the reviewed CMake configuration.
- The CMake build uses generated SWIG bindings for OpenVPN 3 and copies the architecture-specific PIE executable into generated assets.
- Linker build IDs are disabled in the upstream CMake file for reproducible-build support. This alone is not sufficient to guarantee byte-for-byte reproducibility.
- The upstream CMake helper `lzo.cmake` compiles LZO sources directly; `lz4.cmake` compiles LZ4's `lib/lz4.c`; `tools.cmake` provides a source-list prefix helper.

Do not transplant upstream Gradle values blindly. VpnM's current min/target SDK, AGP, Gradle, NDK, ABI filters, packaging, and app-level build constraints must be reconciled first.

## 4. VpnM native baseline inventory

At baseline commit `319c667e6101c0808b013646e32ccd8c42c03c6f`, `vpnLib` contains the following checked-in native objects. The values below are Git blob object IDs (not SHA-256 file digests); compute SHA-256 from the actual downloaded artifacts before binary comparison.

| ABI | File | Size (bytes) | Git blob |
|---|---|---:|---|
| arm64-v8a | libopenvpn.so | 6,661,536 | `fc6e8167cb07675286f8c14cb607c0f035f5f482` |
| arm64-v8a | libovpnexec.so | 4,032 | `57b339944cededa2e8333d45c8b6d3609675dffa` |
| arm64-v8a | libovpnutil.so | 4,496 | `ab87aab4ea18d05f69f3f067338d79251f613d50` |
| armeabi-v7a | libopenvpn.so | 4,423,804 | `2901d2b1ccd1fdc21aaaf578bae747bb22ead1fe` |
| armeabi-v7a | libovpnexec.so | 2,844 | `d4093a5cd91294793dbd410159bf03cf43b50522` |
| armeabi-v7a | libovpnutil.so | 3,316 | `3f7871ff52bf89d36009e1c14729d5e4d004f88a` |
| x86 | libopenvpn.so | 6,261,516 | `1b7993eb9878df051ad6f00a6a9fec264e97ba0d` |
| x86 | libovpnexec.so | 2,876 | `38da921749de2fe83c4c3ca2927a68ea901eb5d3` |
| x86 | libovpnutil.so | 3,716 | `c1055416995ca74e15e79d00d910ef86eaf88b2e` |
| x86_64 | libopenvpn.so | 7,618,368 | `b376917332ae80690df65dc073af04341591fcd7` |
| x86_64 | libovpnexec.so | 3,944 | `557fd44b063da2125f1f7bf4fb912e2d11deec74` |
| x86_64 | libovpnutil.so | 4,544 | `72ace4970a1ba06e57f79871a87f2d76beceb76d` |

## 5. Required experiment stages

1. **Freeze baseline:** download every existing native object from the baseline commit; record SHA-256, ELF class, machine, SONAME, NEEDED entries, exported symbols, build IDs, and file type. Keep an immutable copy and manifest.
2. **Pin sources:** add only the seven native source dependencies at the exact commits in section 2, and record the vendored LZO source snapshot. Do not use floating branches or tags for build inputs.
3. **Reconstruct toolchain:** record JDK, Gradle wrapper, AGP, NDK, CMake, Ninja, host OS, environment variables, compiler/linker flags, and ABI matrix. Determine whether upstream's NDK 30 / CMake setup is compatible with VpnM's actual Android build before adopting it.
4. **Build in isolation:** produce outputs under a dedicated experiment/build directory. Do not write into `vpnLib/src/main/jniLibs` and do not package experiment outputs into the consumer APK.
5. **Compare:** compare ELF metadata, symbol tables, dependencies, exported JNI/API surface, and runtime behavior. Byte-for-byte mismatch is expected unless all build inputs and flags match; explain differences rather than treating hashes alone as a pass/fail criterion.
6. **Runtime qualification:** run existing parser/configuration tests plus real-process start/stop, management LocalSocket boundary/overflow, descriptor cleanup, TCP and UDP connection, IPv4/IPv6, reconnect/network handover, and API 24 / 29 / 33+ device tests.
7. **Promotion gate:** only a separate reviewed change with test evidence and explicit approval may replace any production binary.

## 6. Open questions / blockers

- Establish the actual historical source revisions and compiler flags used to create VpnM's currently shipped native binaries. If unavailable, document that exact binary reproduction is not provable.
- Inspect upstream's CMake helper files and all native build scripts, not just the top-level CMake file, before writing a VpnM-specific build integration.
- Verify ABI support against VpnM's current Gradle filters and actual supported device population.
- Resolve the GPLv2-with-additional-terms notices, the GPLv3 text currently present in `vpnLib/LICENSE`, and licenses of all native dependencies with a component-level inventory before redistribution.
- Keep the known TCP startup/hang and traffic-leak acceptance blockers independent. A successful native compile does not resolve either issue.

## 7. Evidence links

- Upstream reviewed tree: https://github.com/schwabe/ics-openvpn/tree/406ca60e28a6a927064539c32f97a0b6839f8d3f
- Upstream CMake: https://github.com/schwabe/ics-openvpn/blob/406ca60e28a6a927064539c32f97a0b6839f8d3f/main/src/main/cpp/CMakeLists.txt
- Upstream submodule manifest: https://github.com/schwabe/ics-openvpn/blob/406ca60e28a6a927064539c32f97a0b6839f8d3f/.gitmodules
- Upstream Android Gradle config: https://github.com/schwabe/ics-openvpn/blob/406ca60e28a6a927064539c32f97a0b6839f8d3f/main/build.gradle.kts
- Prior VpnM upstream review: https://github.com/morteza-taheri/VpnM/blob/319c667e6101c0808b013646e32ccd8c42c03c6f/docs/reports/OPENVPN_UPSTREAM_REVIEW_ICS_OPENVPN.md

## 8. VpnM toolchain compatibility findings

The VpnM baseline branch's root Gradle configuration and wrapper were inspected:

| Setting | VpnM baseline | ics-openvpn reviewed baseline |
|---|---|---|
| Gradle wrapper | 9.7.0 | Not adopted from upstream |
| Android Gradle Plugin | 9.1.1 | Its module uses the version catalog; do not transplant |
| Kotlin Gradle plugin | 2.4.0 | Not adopted from upstream |
| compileSdk | 37 | 37 |
| minSdk | 24 | 23 |
| targetSdk | 37 | 37 |
| NDK | Not established from the inspected VpnM root files | 30.0.14904198 |

This confirms the Android SDK levels are close, but it does not establish native toolchain compatibility. VpnM currently requires API 24 or newer; upstream's reviewed application configuration allows API 23. The native experiment must preserve VpnM's API 24 minimum unless a separately justified product decision changes it.

The VpnM Gradle wrapper is newer than the upstream build's wrapper setup may be, and the VpnM project uses AGP 9.1.1. The upstream module build script must therefore be treated as a native-build reference, not copied as a module build script. The NDK version used by VpnM still needs to be read from its Android Gradle configuration/CI environment.

## 9. Evidence still to collect

- Download the actual baseline ELF objects and calculate SHA-256; inspect them with `llvm-readelf`, `llvm-nm`, and `file`.
- Inspect all upstream CMake helpers and the pinned OpenSSL submodule's build scripts; the top-level CMake file alone is not a complete build recipe.
- Inspect VpnM CI workflows and Android Gradle configuration to identify the actual NDK/CMake versions and ABI filters.
- Establish whether the VpnM binaries came from this exact upstream source family or from another build lineage. Similar names and layouts are not proof of identical provenance.

This document records a source/build inventory and experiment plan. No native source submodule has yet been added, no native binary has been rebuilt or replaced, and no production behavior has been changed.

## 10. VpnM CI, module provenance, and packaging findings (2026-12-14)

Additional inspection was performed against the frozen baseline commit `319c667e6101c0808b013646e32ccd8c42c03c6f`.

### 10.1 Actual VpnM build environment

- Gradle wrapper: **9.7.0** (`gradle/wrapper/gradle-wrapper.properties`).
- Android Gradle Plugin: **9.1.1**.
- Kotlin Gradle plugin: **2.4.0**.
- JDK: the CI workflow's container tag is `ghcr.io/hoang-rio/docker-linux-android-sdk:ndk-jdk21`; workflow explicitly runs `java --version`.
- Both GitHub Actions and GitLab CI use that same mutable image tag and recursively check out submodules.
- The workflow does **not** explicitly install or pin NDK or CMake, and it does not pin the container by immutable image digest. Therefore the actual NDK/CMake versions used by a particular historical build are **not yet established**. The image tag name suggests JDK 21 and an NDK-containing image, but it is not sufficient evidence of exact NDK/CMake revisions.
- VpnM's application packaging uses four ABI directories: `arm64-v8a`, `armeabi-v7a`, `x86`, and `x86_64`. The optional ARM64 fallback build packages both ARM ABIs. The experiment must initially cover the four baseline ABIs or explicitly document any deliberate reduction.

The Android CI workflow also builds SoftEther and OpenSSL-header preparation steps, but those are not evidence of the OpenVPN native toolchain. No native OpenVPN CMake invocation is present in the inspected workflow; the OpenVPN native objects are already checked into `vpnLib/src/main/jniLibs`.

### 10.2 vpnLib source lineage

The checked-in `vpnLib/README.md` states that the module was built from **ics-openvpn v0.7.65**, not the currently reviewed v0.7.69 release. This establishes a documented Java/module lineage, but does not prove that the 12 checked-in ELF objects were compiled from the same source revision or with matching flags.

The baseline root `.gitmodules` lists `vpnLib` as a submodule, while the baseline Git tree response exposes `vpnLib` as a normal tree (mode `040000`), not a gitlink (mode `160000`). The audit therefore treats the committed tree contents as the actual baseline snapshot and does not assume that a recursive submodule checkout alone identifies its provenance.

The `vpnLib/LICENSE` file is GPLv3. Its README describes the embedded OpenVPN for Android source as GPLv2. This mismatch is a release-compliance blocker requiring a file/component-level copyright and license review; it must not be resolved by simply replacing one license file or assuming the whole module has a single license.

### 10.3 Native object retrieval attempt

The 12 baseline paths and sizes were independently confirmed from the Git tree. An attempt to download the raw binary objects from this execution environment failed because outbound DNS resolution was unavailable. Consequently:
- No SHA-256 file digest has been claimed.
- No ELF header, SONAME, NEEDED, symbol, or build-ID result has been fabricated.
- Git blob IDs in section 4 remain object identifiers only, not SHA-256 checksums.

This is an environment limitation, not a clean result. Binary metadata collection remains a required gate and should be performed in a network-enabled runner or by a maintainer-provided archive with independently verified checksums.

### 10.4 CMake helper inspection

The following pinned upstream helper behavior is now confirmed directly from source:
- `tools.cmake` defines a `PREPEND` helper that prefixes each source path with a source-root directory.
- `lzo.cmake` enumerates LZO source files from the vendored `lzo/src` directory, exposes `lzo/include`, and applies `-O0` specifically to `armeabi-v7a`.
- `lz4.cmake` compiles `lz4/lib/lz4.c` and exports `lz4/lib` as an include directory.
- The OpenSSL CMake integration is supplied by the pinned OpenSSL submodule, not by a top-level ics-openvpn helper. It enables ASM and explicitly enumerates crypto source files; it must be kept paired with the exact OpenSSL gitlink commit.

These helper scripts are part of the build recipe and must be included in the experiment's source snapshot and provenance manifest.

## 11. Updated gate status

| Gate | Status | Evidence / remaining work |
|---|---|---|
| Upstream source pins | Confirmed | Seven gitlink commits recorded in section 2 |
| Upstream CMake helper behavior | Partially confirmed | tools/LZO/LZ4 inspected; OpenSSL helper is pinned but full build integration still needs normalization and audit |
| VpnM Gradle / Android SDK compatibility | Confirmed | Gradle 9.7.0, AGP 9.1.1, Kotlin 2.4.0, SDK 37 / min 24 |
| VpnM exact NDK and CMake versions | Blocked / unknown | CI uses mutable `ndk-jdk21` image tag without explicit version output or digest pin |
| Baseline ABI matrix | Confirmed | Four ABI directories in committed JNI tree |
| Baseline binary SHA-256 and ELF metadata | Blocked by environment | Raw binary download failed due DNS; no digest/ELF claims made |
| Binary source/compiler provenance | Unknown | vpnLib README documents v0.7.65 source lineage only |
| License inventory | Open blocker | GPLv3 module license vs GPLv2 upstream notice; transitive native dependencies still require inventory |
| Runtime / traffic-leak qualification | Not started in this experiment | TCP and traffic-leak acceptance remain separate blockers |

No production native object or runtime code was modified. No native source was added to the application build, and no experiment output is packaged by VpnM.


## 12. Component-level license findings (pinned upstream revisions)

License files and source headers were inspected at the exact commits in section 2. This is a technical inventory, not a legal opinion; per-file notices and any third-party code nested inside a component still need to be retained and checked before redistribution.

| Component / compiled area | License evidence at pinned revision | Practical implication for this build |
|---|---|---|
| OpenVPN for Android Java/app code | `doc/LICENSE.txt` in ics-openvpn: GPL-2.0-or-later with explicit additional terms defining derivative work; separate OpenSSL and Apache-2.0 linking exceptions | The upstream Android app/module is not a permissively licensed drop-in. VpnM's copied Java class hierarchy remains within this licensing review. |
| OpenVPN 2 native core | `openvpn/COPYING`: GPL-2.0 with OpenSSL linking exception and Apache-2.0 linking exception; `COPYRIGHT.GPL` contains GPL-2.0 text | Preserve the exact exception text and copyright notices. Do not reduce the licensing statement to a bare GPL-2.0 label. |
| OpenVPN 3 native core | `openvpn3/LICENSE.md` says AGPL-3.0-only or MPL-2.0; inspected `client/ovpncli.cpp` header is `MPL-2.0 OR AGPL-3.0-only WITH openvpn3-openssl-exception` | OpenVPN 3 introduces a distinct licensing path. If relying on MPL-2.0, verify every compiled source file and its header, plus generated SWIG output. If relying on AGPL-3.0-only, include the OpenSSL exception and its corresponding-source obligations. Never assume the OpenVPN 2 exception automatically applies to OpenVPN 3. |
| OpenSSL | Pinned tree's `NOTICE` contains Apache License 2.0 text | Retain Apache-2.0 text and attribution notices. Confirm the actual OpenSSL source subset and all included third-party notices in the final source bundle. |
| LZO (vendored by ics-openvpn) | `main/src/main/cpp/lzo/COPYING`: GPL-2.0; OpenVPN 2 `COPYING` also contains an LZO/OpenSSL special exception | Treat the vendored LZO source as GPL-2.0 and preserve the applicable exception/attribution. It is not a permissive dependency. |
| standalone Asio | `COPYING` points to Boost Software License 1.0; `LICENSE_1_0.txt` supplies the terms | Retain the copyright and Boost license notice. |
| LZ4 | Repository `LICENSE` distinguishes `lib/` (BSD-2-Clause) from other files (generally GPL-2.0); upstream CMake compiles `lz4/lib/lz4.c` | The compiled LZ4 library source is in the BSD-2-Clause area. Preserve the per-file notices and verify no GPL-only LZ4 program/test sources are pulled into the target. |
| fmt | Pinned root `LICENSE`: MIT | Retain the copyright and permission notice. |
| mbedTLS | Pinned tree `LICENSE`: Apache-2.0 | It is an optional path in the reviewed CMake configuration, not the default OpenSSL build. Do not bundle it unless the selected configuration actually compiles/ships it; if enabled, include its Apache notice and inspect its 3rd-party components. |

### 12.1 OpenVPN 3 licensing decision required before integration

The upstream CMake configuration builds `ovpn3` and links it with OpenSSL by default. The source's SPDX header explicitly offers two alternatives:
- MPL-2.0; or
- AGPL-3.0-only with the named OpenSSL exception.

This means the project cannot simply mark the entire native engine "GPLv2" or reuse the OpenVPN 2 exception. Before enabling OpenVPN 3 in VpnM, the implementation must choose and document a compliant licensing route, preserve all per-file SPDX/copyright notices, and include the correct license texts and source-offer/source-publication materials. The source bundle should include the exact OpenVPN3 license files and OpenSSL source required by the selected route.

### 12.2 VpnM-specific release blocker remains

The existing `vpnLib/LICENSE` is GPLv3, while its README says its OpenVPN for Android base is GPLv2 and references the upstream project. The upstream's own `doc/LICENSE.txt` also has additional terms about derivative works and linking exceptions. This cannot be reconciled by changing only the top-level LICENSE file. A file-by-file origin and notice audit of the current VpnM `vpnLib` snapshot is still required, including locally modified files and copied Java classes.

## 13. Next implementation constraints

1. Do not import the upstream Android app module. Build a minimal native-only experiment that consumes only the required native source graph.
2. Decide whether VpnM actually needs OpenVPN 3 in this experiment. The current VpnM runtime inventory lists `libopenvpn.so`, `libovpnexec.so`, and `libovpnutil.so`, but no `libovpn3.so`; this suggests the first reproducibility experiment should target the existing OpenVPN 2/native utility footprint only, unless runtime code proves otherwise.
3. Keep OpenVPN 3 source pins and licensing analysis documented, but exclude its compilation and SWIG generation from the first OVPN2-only experiment. This avoids adding an AGPL/MPL licensing branch and unrelated SWIG toolchain until a demonstrated product requirement exists.
4. Preserve all four existing ABIs and VpnM minSdk 24. Do not change packaging or replace the checked-in objects.
5. Pin the build container by immutable digest and explicitly install/verify NDK, CMake, Ninja, SWIG (only if later required), JDK, and Gradle. The existing mutable `ndk-jdk21` image tag is not a reproducibility pin.
6. Produce a machine-readable SBOM/license manifest with component commit, compiled file list, license expression, required notice files, and build flags. Validate it against the actual CMake target graph, not merely the list of available submodules.

No runtime code, native binary, or production build configuration was changed by this license audit.


## 14. Correct historical source baseline: ics-openvpn v0.7.65

The VpnM `vpnLib/README.md` explicitly identifies its source as `schwabe/ics-openvpn/tree/v0.7.65`. The exact tag ref resolves to commit:

`ee574f6ff65703e09c1a1f6c2d9243d7940f3f8d`

The tag's actual Git tree was inspected. Its seven native source gitlinks are:

| Component | Repository path in v0.7.65 | Exact gitlink commit |
|---|---|---|
| OpenVPN 2 | `schwabe/openvpn` | `566ebc9f23259f5d55a8cc763c761073090f0595` |
| OpenVPN 3 | `schwabe/openvpn3` | `c4f61851e119dbe4cd57521a7ff4b0e5805fa65e` |
| OpenSSL | `schwabe/platform_external_openssl` | `19a1b558a09892381199b2d1484fe1c0ba6d76cf` |
| mbedTLS | `Mbed-TLS/mbedtls` | `b1c8e41ae3b36a9a88e0cbee10ed38a577b54726` |
| standalone Asio | `chriskohlhoff/asio` | `8806a6803cde7054c3049d3666d3ec36786568c5` |
| LZ4 | `lz4/lz4` | `5ff839680134437dbf4678f3d0c7b371d84f4964` |
| fmt | `fmtlib/fmt` | `1be298e1bd68957e4cd352e1f676f00e07dcfb57` |

Important correction to the experiment strategy: section 2's v0.7.69 dependency pins remain a useful newer upstream comparison, but they are **not** the historical dependency set documented by VpnM's vpnLib. Reconstructing VpnM should start from v0.7.65 and its gitlinks above, not from v0.7.69. The shared Asio, mbedTLS, LZ4, and fmt commits happen to match; OpenVPN 2, OpenVPN 3, and OpenSSL do not.

### 14.1 v0.7.65 build configuration

The v0.7.65 `main/build.gradle.kts` confirms:
- NDK version: `30.0.14904198`.
- compileSdk 37, minSdk 23, targetSdk 37.
- CMake is enabled through `externalNativeBuild`, but no explicit CMake version is set in that module script.
- ABI split includes `x86`, `x86_64`, `armeabi-v7a`, and `arm64-v8a`.
- Java source/target compatibility is 17.
- It defines separate `ovpn23` and `ovpn2` product flavors. The `ovpn2` flavor sets `BuildConfig.openvpn3=false`.
- SWIG generation is registered for variants and creates OpenVPN 3 Java bindings. The native CMake file can build `ovpn3` when the non-skeleton variant is selected, but the OpenVPN 2 flavor is a distinct app implementation path.

This aligns with VpnM's three checked-in native library names and its process-based `OpenVPNThread` execution path. VpnM's `NativeUtils` loads `ovpnutil`, exposes OpenVPN 2 and OpenVPN 3 version metadata methods, while the baseline JNI directory contains no `libovpn3.so`. The current runtime inventory therefore supports an **OpenVPN 2-first** experiment: `libopenvpn.so`, the PIE executable `libovpnexec.so`, and `libovpnutil.so`. The version metadata method alone is not evidence that OpenVPN 3 core is shipped or used.

### 14.2 Source reconstruction priority

1. Freeze v0.7.65 and its exact seven gitlinks as the historical reconstruction target.
2. Build only the `ovpn2` native footprint initially; do not compile OpenVPN 3 or generate SWIG bindings unless VpnM runtime evidence demonstrates a dependency.
3. Inspect the old pinned OpenSSL CMake helper at `19a1b558a09892381199b2d1484fe1c0ba6d76cf`; do not reuse the newer v0.7.69 OpenSSL helper.
4. Record the exact CMake binary/version from a pinned build image or an explicit Gradle/CI installation. v0.7.65 itself pins the NDK but does not set a CMake version in the inspected module script.
5. Preserve VpnM's minSdk 24, even though upstream v0.7.65 permits API 23.
6. Keep the current binary SHA-256 and ELF inspection gate open. The v0.7.65 source lineage is now documented, but no evidence yet ties the currently checked-in binary bytes to that source commit or to a specific compiler/linker configuration.

The v0.7.69 pin set in section 2 is retained as a forward-upgrade comparison baseline only. No production files or native binaries were changed.


## 15. Historical v0.7.65 OpenSSL and native target details

The OpenSSL submodule from the v0.7.65 gitlink was inspected separately (not the newer v0.7.69 pin).

- Its `include/openssl/opensslv.h` identifies **OpenSSL 4.0.2**, release date 2026-08-25.
- Its `openssl.cmake` enables ASM and builds static `crypto` and `ssl` targets from explicitly enumerated source lists (`SSLLIBTYPE=STATIC` in the parent CMake).
- The helper applies architecture-specific assembly/feature definitions for all four Android ABIs, including ARM, x86, and x86_64 paths. It also defines `OPENSSL_THREADS`, `OPENSSL_PIC`, `OPENSSL_BUILDING_OPENSSL`, and other target flags.
- The OpenVPN 2 target sets `OPENSSL_API_COMPAT=0x11000000L`, then links `crypto`, `ssl`, LZO, and LZ4. This API compatibility macro is not a substitute for actually compiling against the pinned OpenSSL 4.0.2 headers.
- The OpenSSL CMake helper contains a long explicit source inventory, including provider and legacy-provider sources. It must be preserved as a pinned upstream input rather than replaced by a system OpenSSL package or a floating package-manager version.

The v0.7.65 CMake graph also defines `osslutil` and `osslspeedtest` targets in addition to the three JNI files currently present in VpnM's baseline directory. The first isolated build must record all generated targets and then explain why any generated target is or is not part of the packaged VpnM runtime. Do not silently discard extra outputs or add them to VpnM packaging.

### 15.1 Source-lock artifact

A machine-readable lock manifest was added:

`docs/audits/openvpn-v0.7.65-source-lock.json`

It records the exact v0.7.65 source commit, seven submodule commit pins, vendored LZO parent snapshot, first-phase OpenVPN 2 scope, four-ABI matrix, NDK pin, OpenSSL version, and still-unmeasured binary integrity fields. It is an audit lock only; it does not yet change the app build or check out source into production paths.

### 15.2 Updated next gate

The correct next engineering step is now a disposable, isolated checkout/build of the v0.7.65 source graph using NDK 30.0.14904198 and a newly pinned CMake version. The build should target the OpenVPN 2 native outputs only, retain all four ABIs, and produce a full artifact manifest (compiler identity, CMake/Ninja/JDK versions, exact commands, environment, output SHA-256, ELF headers, SONAME/NEEDED, symbols, and build IDs). Compare this to the VpnM baseline only after the baseline binaries can be obtained and hashed. No app integration or runtime replacement is authorized by this audit step.


## 16. Isolated upstream source checkout and build automation

The audit branch now contains a read-only Git submodule reference:

- Path: `third_party/openvpn-upstream-v0.7.65`
- Repository: `https://github.com/schwabe/ics-openvpn.git`
- Pinned commit: `ee574f6ff65703e09c1a1f6c2d9243d7940f3f8d`

The root Git tree was checked and confirms this entry is mode `160000` (a Git submodule/gitlink), not a copied source directory. Its own nested `.gitmodules` resolves the seven pinned dependency commits recorded in the source-lock JSON. The root VpnM `.gitmodules` change adds only this audit-specific path; existing application submodule entries are preserved.

An isolated build script was added at `scripts/audit/openvpn/build-v0765-ovpn2.sh`. It:
- verifies the exact upstream and nested submodule commit IDs before building;
- requires NDK `30.0.14904198`, CMake `3.31.6`, and Ninja `1.12.1`;
- configures Android API 24 and the four existing ABIs;
- intentionally uses the upstream CMake skeleton output-path condition to omit the OpenVPN 3/SWIG and speed-test targets from this first OVPN2-only experiment;
- builds `openvpn`, `libovpnexec.so`, and `ovpnutil`, plus the upstream PIE asset dependency;
- records build logs, toolchain/source details, SHA-256, ELF headers/dynamic sections/notes, and exported dynamic symbols under `build/audits/openvpn-v0.7.65/`;
- never writes to `vpnLib/src/main/jniLibs`.

A separate GitHub Actions workflow was added at `.github/workflows/openvpn-native-audit.yml`. It initializes only the new upstream submodule path (not the application's other root submodules), uses action commits pinned by SHA, installs the exact NDK/CMake packages and pinned Ninja version, runs the script, and uploads the evidence directory.

The first workflow run is in progress at the time of this update:
- Run: `49248495238`
- Trigger commit: `f5964d31cc769ec8e7f51cec8fa7624d3037b85a`
- Workflow: `OpenVPN native audit (v0.7.65)`

This workflow has not yet established a successful build. Its result and any compiler/CMake failures must be reviewed before treating the script or native source integration as accepted.


## 17. VpnLib Java/Kotlin source provenance comparison

A path-and-Git-blob comparison was completed between VpnM baseline `vpnLib/src/main/java` and upstream `ics-openvpn v0.7.65` at `ee574f6ff65703e09c1a1f6c2d9243d7940f3f8d`.

| Result | Count |
|---|---:|
| VpnM Java/Kotlin files inspected | 45 |
| Byte-identical to upstream at the same relative path | 27 |
| Same relative path, modified from upstream | 15 |
| No matching upstream path | 3 |

All 15 sampled modified upstream-matched files retain the GPLv2-with-additional-terms header. The inspected `OrbotHelper.java` also contains Apache-2.0 notices for portions of that file; those notices must remain. The three unmatched files are:
- `de/blinkt/openvpn/core/ProfileEncryption.kt` — explicitly carries the GPLv2-with-additional-terms header.
- `de/blinkt/openvpn/utils/PropertiesService.java` — no explicit copyright/license header found in the inspected file prefix; origin and license remain unresolved.
- `de/blinkt/openvpn/utils/TotalTraffic.java` — no explicit copyright/license header found in the inspected file prefix; origin and license remain unresolved.

A machine-readable inventory with exact Git blob IDs for all 45 files is stored at `docs/audits/vpnlib-java-provenance.json`. This establishes that the GPLv3 top-level `vpnLib/LICENSE` does not accurately describe the provenance notices present in the copied upstream source. The discrepancy is substantive: 42 files map to upstream v0.7.65, including 27 byte-identical files and 15 modified files, and their headers point to GPLv2 with additional terms.

Do not replace the top-level license file as a cosmetic fix. Before release, determine the actual licensing of the combined module, retain upstream `doc/LICENSE.txt`, provide corresponding source and required notices, resolve the two unmarked extra files, and review all bundled native and third-party components. This remains a release blocker, not a build blocker.


## 18. CI bootstrap corrections and current run state (2026-12-14)

The first CI attempts exposed environment/setup assumptions before any native compilation:

1. Run `49248495238` failed because the Android setup action passed a newline-separated SDK package list to `sdkmanager` as one package argument. The workflow now passes the NDK and CMake package IDs as a space-separated list.
2. Run `49248830214` reached the Ninja installation step but PyPI did not provide the requested `ninja==1.12.1` package. The workflow now uses the Ninja executable bundled inside the pinned Android SDK CMake 3.31.6 package and records its actual version instead of assuming a PyPI release.
3. Run `49249510541` installed the NDK and CMake packages and reached the build script, but the installed NDK's `source.properties` reported `30.0.14904198-beta1`, while the script expected the Gradle package ID `30.0.14904198`. The script and source-lock manifest now distinguish the SDK package ID from the resolved NDK revision and verify the actual `-beta1` revision.

The script also now computes SHA-256 and ELF metadata for the frozen VpnM baseline binaries and compares each rebuilt output byte-for-byte with its baseline counterpart. The baseline files remain read-only.

Latest run:
- Run ID: `49250033804`
- Commit: `18359b297a6865493618d652cc1d5a8b0a9f4c87`
- Status at the latest check: source checkout, JDK setup, NDK/CMake installation, and Ninja setup all completed successfully; the four-ABI native build/inspection step is running. Final compile outcome and artifacts are still pending.

No failed bootstrap attempt modified production source or native binaries. A successful compile and its artifact evidence are still required before this audit can pass.


## 19. First completed four-ABI native build (2026-12-14)

The isolated build completed successfully in GitHub Actions:

- Workflow run: [49250033804](https://github.com/morteza-taheri/VpnM/actions/runs/49250033804)
- Build commit: `18359b297a6865493618d652cc1d5a8b0a9f4c87`
- Job: `151517632630`
- Result: `success`
- Upstream checkout: `ics-openvpn@ee574f6ff65703e09c1a1f6c2d9243d7940f3f8d`
- NDK package: `ndk;30.0.14904198`; resolved revision: `30.0.14904198-beta1`
- CMake: `3.31.6`; Ninja is the executable bundled in that SDK CMake package.
- Artifact: `openvpn-v0765-ovpn2-native-audit`, ID `16733322268`, 189,137,248 bytes.
- Artifact SHA-256: `5a5f598589efc548e45322a75c57e1756637193a039ac015bf161623d2eb53be`.
- Artifact retention expires: 2026-12-28.

The artifact contains all expected outputs for all four ABIs: `libopenvpn.so`, `libovpnexec.so`, `libovpnutil.so`, and the architecture-specific `pie_openvpn.*` executable asset. It also contains baseline and rebuilt ELF/hash reports plus CMake build evidence.

### 19.1 Baseline integrity and comparison

The build script successfully hashed and inspected all 12 checked-in VpnM baseline objects. Full SHA-256 values and ELF reports are preserved in the artifact under `baseline/<ABI>/elf-and-hash-report.txt`; rebuilt outputs and reports are under `artifacts/<ABI>/`.

All 12 rebuilt files are byte-different from their corresponding baseline files. This is not treated as a pass. However, independent comparison of the recorded ELF reports found, for every ABI and all three corresponding library objects:

- ELF class and machine match.
- `libopenvpn.so` and `libovpnutil.so` SONAMEs match.
- The complete ordered `DT_NEEDED` dependency lists match.
- The dynamic exported symbol-name sets match exactly (10,280 / 10,208 / 10,212 / 10,253 symbols for `libopenvpn.so` on arm64-v8a / armeabi-v7a / x86 / x86_64; five symbols for each `libovpnutil.so`; no dynamic exports for the executable target).
- `libovpnexec.so` is an ELF PIE executable despite its historical `.so` filename; its dynamic dependency list matches the baseline.

### 19.2 Important output-size/debug finding

The rebuilt files are substantially larger than the checked-in baseline. Direct ELF section inspection of the rebuilt files found retained `.debug_*`, `.symtab`, and `.strtab` sections. The current experiment has therefore not yet established a packaging-equivalent stripped output. This likely explains a material portion of the size difference, but it must be verified rather than assumed.

The next build iteration must preserve the current unstripped outputs as audit evidence while also producing separate stripped candidates using the pinned NDK `llvm-strip`. Compare stripped candidate sizes, SHA-256, ELF metadata, and exported dynamic symbols to baseline. Do not replace baseline files even if the stripped candidates appear equivalent.

### 19.3 Reproducibility and acceptance status

One successful build proves that the pinned source graph and toolchain can compile the selected OVPN2 targets for all four ABIs. It does **not** prove byte-for-byte reproducibility, source-to-binary provenance of the historical baseline, runtime correctness, or permission to integrate.

A second clean build with the same source pins and toolchain is required. Its output hashes must be compared against the first build. If hashes differ, inspect build paths, timestamps, generated files, compiler/linker flags, build IDs, and other nondeterministic inputs.

No production JNI binary, runtime wiring, or `main` / SoftEther branch was changed by this experiment.


## 20. Independent clean rebuild and byte-for-byte reproducibility (2026-12-14)

A second clean GitHub Actions execution completed successfully:

- Workflow run: [49256552762](https://github.com/morteza-taheri/VpnM/actions/runs/49256552762)
- Build commit: `8d671989edfdb2be933db39d1c6c283a953d53c8`
- Job: `151539588623`
- Result: `success`
- Artifact: `openvpn-v0765-ovpn2-native-audit`, ID `16735813038`, 189,137,259 bytes.
- Artifact SHA-256: `8ac09ef8a86ff8ad101f817546fc842b47d5ba61d22fba0c8638525ff9e8be2c`.
- Source, nested submodule commits, JDK, NDK revision, CMake and Ninja package were the same as the first run.
- The two GitHub-hosted build runners had different host kernel/runner identities.

The two ZIP artifacts were downloaded and compared locally. All 16 generated binary outputs (four outputs for each of four ABIs) have identical SHA-256 values between the first and second clean runs. This is direct byte-for-byte evidence of reproducibility for the current pinned build procedure. Artifact ZIP hashes differ because archive metadata and packaging differ; the comparison is over each extracted binary, not the ZIP container.

### 20.1 Per-ABI binary hashes (same in both runs)

| ABI | Output | SHA-256 |
|---|---|---|
| arm64-v8a | libopenvpn.so | `a9a73b177de9e128720653e78db48071ca092ec6173e8ff192ad355500a9d169` |
| arm64-v8a | libovpnexec.so / pie_openvpn.arm64-v8a | `adcbb986383bbaa7e4b4147d9dfaff59d4e0a293ad6e3905438913aa1de0c2b2` |
| arm64-v8a | libovpnutil.so | `88e8cab4b967e94ee268996bb321c9cfa1d84313bd8309bee0c2be81f30c2b4e` |
| armeabi-v7a | libopenvpn.so | `8a3a06613d4ea48f6a5fa146fc977996a0507c208e7196b528062f88a13580f9` |
| armeabi-v7a | libovpnexec.so / pie_openvpn.armeabi-v7a | `abd0d9a36adb22439841cfeb9e0c3ce817d76bccf2f0bc46efd1bdb4ccf06007` |
| armeabi-v7a | libovpnutil.so | `578fa83e325103e4e9aff8f9221e4e1953350288d2609511d2d0460686350157` |
| x86 | libopenvpn.so | `cee4c416603492ab008c5b7bb634b494e65bf5683804f6b63a6ad3950d2ad355` |
| x86 | libovpnexec.so / pie_openvpn.x86 | `83df44df1c769e9d40a14cf503e4cd11076f1c8eba8701ea101efea87e5c815c` |
| x86 | libovpnutil.so | `ebb7d37d13b44f1ff4d07c89ed45fd29b7773aa5ba9f58b4a9697e59c08f7084` |
| x86_64 | libopenvpn.so | `401ad66496f39de19fd77e0334a6f065ab6f884456587b1dd9f1b0d17ea5c907` |
| x86_64 | libovpnexec.so / pie_openvpn.x86_64 | `9ca0282261eaad1baa8799dcf9e245bf2c7c05aaa9e075804df6baccc710b724` |
| x86_64 | libovpnutil.so | `56b9529e09d19acfaac00eda88a89de71b6a4442d7a6ce54ab2dd887d53186df` |

The architecture-specific `pie_openvpn.*` asset and `libovpnexec.so` are byte-identical for each ABI, as expected from the upstream build rule.

### 20.2 Stripped packaging-candidate experiment

The next build-script revision creates a separate `stripped/<ABI>/` output set using the exact NDK's `llvm-strip --strip-unneeded`. Original unstripped files remain untouched under `artifacts/<ABI>/`; no output is written to production `vpnLib/src/main/jniLibs`.

The stripped candidates will be assessed against baseline for file size, ELF header/dynamic metadata and exact dynamic exported symbol lists. A stripped candidate is not accepted merely because its size is smaller. Any missing or changed dynamic symbol, SONAME, dependency, architecture, or required runtime section is a failure.

### 20.3 Updated acceptance status

- Four-ABI compilation: PASS.
- Clean-build byte-for-byte reproducibility: PASS (16/16 outputs).
- Historical baseline byte identity: NOT MET.
- Packaging-equivalent stripped comparison: PENDING.
- Java/Kotlin provenance and licensing blockers: OPEN.
- Device/runtime connectivity and traffic-leak tests: NOT RUN.
- Production integration: NOT AUTHORIZED / NOT PERFORMED.

## 21. Stripped candidate inspection and audit-script correction (2026-12-14)

The first stripped-candidate CI run completed successfully:

- Workflow run: [49260890664](https://github.com/morteza-taheri/VpnM/actions/runs/49260890664)
- Commit: `fcffa9eccde17060a447fb76c3ac80d3cdcd449b`
- Artifact ID: `16737829725`
- Artifact size: 201,197,599 bytes
- Artifact SHA-256: `81aabe7650e67fd04cbd081231dc75080b3f237d9b8785ab8aacf4cefbe1a5df`

The artifact was downloaded and inspected. All four ABIs contain separate stripped copies for the three native objects and the PIE executable. The following checks were independently performed on the extracted files:

- Exported dynamic symbol identity (symbol type + name, deliberately ignoring relocated symbol addresses): exact match for all 12 baseline/candidate object pairs. Counts for `libopenvpn.so`: 10,280 / 10,208 / 10,212 / 10,253 for arm64-v8a / armeabi-v7a / x86 / x86_64; `libovpnutil.so`: five each; `libovpnexec.so`: no defined dynamic exports.
- ELF class, machine, SONAME (where present), and ordered `DT_NEEDED` entries: match on all 12 pairs.
- Stripped candidate files contain no `.debug_*`, `.symtab`, or `.strtab` sections.
- The `libovpnexec.so` / `pie_openvpn.*` pair remains an ELF PIE executable, not a shared library.

### 21.1 Stripped file sizes versus frozen baseline

| ABI | Object | Baseline bytes | Stripped candidate bytes | Difference |
|---|---|---:|---:|---:|
| arm64-v8a | libopenvpn.so | 6,661,536 | 6,983,424 | +4.83% |
| arm64-v8a | libovpnexec.so | 4,032 | 4,032 | 0.00% |
| arm64-v8a | libovpnutil.so | 4,496 | 4,488 | -0.18% |
| armeabi-v7a | libopenvpn.so | 4,423,804 | 4,558,444 | +3.04% |
| armeabi-v7a | libovpnexec.so | 2,844 | 2,840 | -0.14% |
| armeabi-v7a | libovpnutil.so | 3,316 | 3,312 | -0.12% |
| x86 | libopenvpn.so | 6,261,516 | 6,296,012 | +0.55% |
| x86 | libovpnexec.so | 2,876 | 2,872 | -0.14% |
| x86 | libovpnutil.so | 3,716 | 3,648 | -1.83% |
| x86_64 | libopenvpn.so | 7,618,368 | 7,810,824 | +2.53% |
| x86_64 | libovpnexec.so | 3,944 | 3,944 | 0.00% |
| x86_64 | libovpnutil.so | 4,544 | 4,536 | -0.18% |

This confirms that retained debug/symbol sections explained much of the unstripped size increase, but not all of it. The stripped `libopenvpn.so` remains 0.55% to 4.83% larger than the frozen baseline. The historical baseline's exact source/compiler/linker provenance is still unknown, so the remaining difference cannot yet be attributed to one cause. The pinned source uses OpenSSL 4.0.2; source-level and linker-layout differences remain subjects for the next comparison. Matching exported names and dependencies is necessary but not sufficient to establish behavioral equivalence.

### 21.2 Comparison-script correction and artifact hygiene

The first comparison report printed full `nm` lines, including symbol addresses, and consequently labeled files DIFFERENT even when the exported symbol identities were identical. This was a comparator defect, not a missing-symbol result. The build script was corrected to compare normalized symbol type/name pairs and to report ELF identity/dependency comparison separately:

- Script correction commit: `5471073595aa505af7b8db374ff3c89388455119`
- Workflow artifact packaging correction commit: `f85d44e159e84ebba63b6daa2636b738a881c39b`

The first artifact also included the entire CMake intermediate/object tree, unnecessarily inflating the ZIP to about 201 MB. The workflow now uploads only native outputs, stripped outputs, baseline reports, toolchain evidence, and relevant build/configure logs. The corrected script and reduced artifact packaging are being re-run in CI; that run must pass before the revised report generator is considered validated.

### 21.3 Licensing origin follow-up

The two Java files without upstream path matches were first added to VpnM in commit `3cc7b8aae6b1ab8aa0e8d7c0f76e7ebcaba3b895`. Further source-history research found a strong provenance match to `hoang-rio/vpnLib`:

- `PropertiesService.java` is byte-identical to `hoang-rio/vpnLib/src/main/java/de/blinkt/openvpn/utils/PropertiesService.java` at its initial commit `c168f05d9fcc9fb6f78a398ad2825e83899ac20e` (Git blob `58a6bb172f20654b5aff8e4a30d755901a222a22`).
- `TotalTraffic.java` is derived from the same path in that source commit (source blob `80df91fbe37bc6a351981fbc64ed2a6686092667`); the VpnM copy is modified (blob `3f8b4d346a51598a0f0a1f2fbe958569b155e1d9`).
- The source repository's top-level `LICENSE` at that commit is GPL-3.0.
- Neither file contains an explicit copyright/license header.

This is strong evidence for source/derivation provenance, but it does not independently establish copyright ownership or any separate permission. The two files should therefore be treated as GPL-3.0-origin material unless documentary evidence establishes otherwise. The existing VpnM module license and the upstream OpenVPN Android GPLv2-with-additional-terms notices still require a deliberate compatibility and distribution review. No license file was changed; this remains a release-compliance blocker.

The upstream `doc/LICENSE.txt` at v0.7.65 describes the OpenVPN for Android code as GPL version 2 with additional terms concerning derivative works, plus separate linking exceptions. The VpnM module's GPLv3 file does not erase those per-file upstream notices.

### 21.4 Current gate status

- Stripped dynamic symbol identity: PASS (12/12).
- Stripped ELF architecture and runtime dependency identity: PASS (12/12).
- Debug/symbol-section removal: PASS (all stripped candidates).
- Stripped `libopenvpn.so` size parity: NOT MET (all four ABIs remain larger).
- Corrected comparator and reduced-artifact workflow: PASS (workflow run `49289357697`; four ABIs).
- Two unmatched Java file origins/licenses: UNRESOLVED.
- Runtime/JNI/device connectivity and traffic-leak qualification: NOT RUN.
- Production integration or replacement: NOT AUTHORIZED / NOT PERFORMED.

### 21.5 Java-to-JNI declaration cross-check

The v0.7.65 `NativeUtils.java` declarations were checked against the actual exported symbols in all four stripped `libovpnutil.so` outputs and against repository-wide code-search results:

- `getJNIAPI()`, `getOpenVPN2GitVersion()`, and `getOpenVPN3GitVersion()` each have corresponding exported JNI symbols in all four ABIs.
- `getIfconfig()` and `jniclose(int)` have declarations in `NativeUtils.java`, but no corresponding exported symbols were found in the rebuilt native objects. Repository-wide code search finds only their declarations in both VpnM and the upstream Android tree; no Java call sites or native definitions were found.
- These two methods are therefore stale/unreferenced declarations in the inspected source snapshot, not current required exports. Keep them out of the required JNI export acceptance set unless a future code path begins calling them.
- `NativeUtils` loads `ovpnutil`; the OpenVPN 2 engine itself is launched as a separate PIE process through the `libovpnexec.so` packaged executable. This distinction must be preserved in runtime qualification.

This is a static contract check only. It does not replace a device test that loads `ovpnutil`, invokes the three used JNI methods, launches the PIE executable, and verifies process/descriptor lifecycle.

## 22. Corrected four-ABI stripped build — final artifact verification (2026-12-14)

The corrected build script and reduced artifact workflow completed successfully:

- Workflow: [49289357697](https://github.com/morteza-taheri/VpnM/actions/runs/49289357697)
- Build commit: `0349a4e24157b5f9c55040aafc65f04d9b22776f`
- Artifact ID: `16751962158`
- Artifact name: `openvpn-v0765-ovpn2-native-audit`
- Artifact size: `49,109,630` bytes
- Artifact SHA-256: `55bc53ad40e22cffcab0c77365dd46c61067fbbca98ab8c85f9efb6a5f3b93c3`

The downloaded ZIP was independently opened and inspected. It contains 61 entries, all four ABI directories, unstripped outputs, stripped outputs, per-ABI ELF/hash reports, corrected baseline-comparison reports, toolchain/source evidence, and build/configure logs. The artifact contains no full CMake object/intermediate tree. Artifact SHA-256 matches the GitHub artifact digest.

### 22.1 Corrected comparison results

All 12 stripped candidate pairs report both `DYNAMIC_SYMBOL_IDENTITY=PASS` and `ELF_ABI_AND_DEPENDENCIES=PASS`. This covers three native objects for each of four ABIs. The comparison script now normalizes dynamic symbols to type/name and correctly matches the ELF `DT_NEEDED` / `SONAME` entries. All four per-ABI reports were inspected after extraction.

| ABI | Object | Baseline bytes | Stripped candidate bytes | Difference |
|---|---|---:|---:|---:|
| arm64-v8a | libopenvpn.so | 6,661,536 | 6,983,424 | +4.83% |
| arm64-v8a | libovpnexec.so | 4,032 | 4,032 | 0.00% |
| arm64-v8a | libovpnutil.so | 4,496 | 4,488 | -0.18% |
| armeabi-v7a | libopenvpn.so | 4,423,804 | 4,558,444 | +3.04% |
| armeabi-v7a | libovpnexec.so | 2,844 | 2,840 | -0.14% |
| armeabi-v7a | libovpnutil.so | 3,316 | 3,312 | -0.12% |
| x86 | libopenvpn.so | 6,261,516 | 6,296,012 | +0.55% |
| x86 | libovpnexec.so | 2,876 | 2,872 | -0.14% |
| x86 | libovpnutil.so | 3,716 | 3,648 | -1.83% |
| x86_64 | libopenvpn.so | 7,618,368 | 7,810,824 | +2.53% |
| x86_64 | libovpnexec.so | 3,944 | 3,944 | 0.00% |
| x86_64 | libovpnutil.so | 4,544 | 4,536 | -0.18% |

The stripped candidates have no debug, `.symtab`, or `.strtab` sections. The executable remains ELF PIE. The `libopenvpn.so` size mismatch remains open and requires a source/compiler/linker comparison; matching symbols and dependencies does not prove runtime equivalence.

### 22.2 Stripped output SHA-256

| ABI | Object | SHA-256 |
|---|---|---|
| arm64-v8a | libopenvpn.so | `249704aaaa5feec59134b0f95aa14cf01d37a0fd22d036ce26d42d260c218cdf` |
| arm64-v8a | libovpnexec.so | `af06754cc2a3f544e0f43be7ce29a09b8cd920e2b9992a71de31e84b0821efd2` |
| arm64-v8a | libovpnutil.so | `995f489373291b34412694bf3ead10cbd5804b5c081c6bf8411e0a40a240e4e0` |
| armeabi-v7a | libopenvpn.so | `b3920b9b477e7b7c091a83fb9b6fb6950f95a24d478ec0794f4b9a9b8e75b1ba` |
| armeabi-v7a | libovpnexec.so | `066d28470c9e797e5b2c3191555286633cfe807f7869d4191c602dab3b019711` |
| armeabi-v7a | libovpnutil.so | `e6d0cc4f60f5c2bd9549e075d95088582d02b4729def037d770d6d30813dd37b` |
| x86 | libopenvpn.so | `572bbcf09ad34aab5d55332fc29523de82dc179195f4b53ce66f9b5ff666c742` |
| x86 | libovpnexec.so | `00ee2ebe683e1e189942977b474719235b500e96515202fcf26b63627a5126d7` |
| x86 | libovpnutil.so | `9bee627503c253e68c70967f5e21d0c0988ba36d5a8645ce1a947fa7730c5793` |
| x86_64 | libopenvpn.so | `9eec5c56ee837c4937fe401d55abace5dcc1dc789a8762840ea5d0799bcc0b8a` |
| x86_64 | libovpnexec.so | `afb369eda4c7908931fa9ef13b7e719d4fba3727b0364220ba2dce3989acd916` |
| x86_64 | libovpnutil.so | `27e7bb99be3719da7582a8bccfb8064906393319ddd90eb557c1597a5f1befbd` |

### 22.3 Gate status after final artifact

- Four-ABI clean native build: PASS.
- Four-ABI stripped output generation: PASS.
- Dynamic symbol identity: PASS (12/12).
- ELF architecture and runtime dependency identity: PASS (12/12).
- Reduced artifact contents and digest: PASS.
- Stripped `libopenvpn.so` size parity: NOT MET (4/4).
- Exact historical baseline compiler/linker provenance: UNRESOLVED.
- Two unmatched Java source origins/licensing: UNRESOLVED.
- Runtime/JNI/device connectivity, TUN, reconnect, and traffic-leak tests: NOT RUN.
- Production integration/replacement: NOT AUTHORIZED / NOT PERFORMED.

The stripped-candidate generation and static ELF comparison gate is now complete. The overall OpenVPN acceptance audit is not complete; licensing, binary size/provenance, and device runtime qualification remain blocking gates.


## 23. Compiler evidence and controlled MinSizeRel probe (2026-12-14)

Workflow run [49303678976](https://github.com/morteza-taheri/VpnM/actions/runs/49303678976) completed successfully on commit `879d3caab54f0cf0f07c20d73155d8276ea7325c`.

- Artifact ID: `16759839480`
- Artifact SHA-256: `8e66829de7f3e7401d8814f622e18d7f0242d8e57ced63161e742974f5ce6ee7`
- Artifact was downloaded and its SHA-256 independently verified.
- The archive includes per-ABI `compile_commands.json` and `openvpn-ninja-commands.txt`, plus baseline/candidate ELF section and program-header reports.
- All four ABIs use the pinned NDK `30.0.14904198-beta1` and Clang 21.0.0. OpenVPN, OpenSSL crypto/ssl, LZO and LZ4 compile commands show `-O3` in the Release configuration; the OpenVPN link command uses `--gc-sections`.
- The current Release link command is recorded in full. The exact historical baseline compile/link command lines are not present in the available baseline evidence, so no causal attribution of the remaining stripped-size delta is justified.
- The `.comment` sections contain more than one Clang build identifier in both baseline and candidate. These strings are provenance clues, not proof by themselves of a compiler mismatch or optimization setting.

A separate, non-production arm64-v8a `MinSizeRel` experiment (`-Os`) has been added to the audit script in commit `7b2af5ff56fe73bc22063a2a67b852c3f74321af`. It builds in a separate output tree and records stripped/unstripped sizes and dynamic-symbol identity. It is not copied into application JNI directories and cannot become a candidate without runtime/performance qualification.

The first run [49308244018](https://github.com/morteza-taheri/VpnM/actions/runs/49308244018) was superseded while the probe was still running. A loop-boundary issue was corrected in commit `4b27ce1f813cf3e06e22b8ecfea04adef0f293ab` so the one-ABI probe runs once after the four-ABI Release matrix, not once per ABI. The corrected experiment is running in workflow [49308531968](https://github.com/morteza-taheri/VpnM/actions/runs/49308531968); its outcome is pending.


## 24. Controlled arm64-v8a MinSizeRel result (2026-12-14)

The corrected evidence-packaging workflow completed successfully:

- Workflow run: [49332942138](https://github.com/morteza-taheri/VpnM/actions/runs/49332942138)
- Commit: `04e10a51e39c7672ad330faec11d32691d6f0fb1`
- Artifact ID: `16781925415`
- Artifact size: 61,057,760 bytes
- Artifact SHA-256: `52fb0f9c6de79cabd5d9e6da005ab98641145b3aa441c1a6cc664ee59345f86b`
- The downloaded ZIP digest was independently verified against the artifact digest.
- The archive now contains the isolated `size-probe/arm64-v8a/` outputs, compile database, Ninja commands, report, and configure/build logs.

### 24.1 Actual optimization verification

The arm64-v8a probe contains 1,195 compile database entries. All 1,195 commands explicitly contain `-Os`; none of those entries uses `-O3`. The Ninja command log also shows `-Os -DNDEBUG` on the OpenVPN compile invocations. This confirms the experiment actually used the intended size-optimization flag rather than relying only on the CMake configuration name.

### 24.2 Size result

| arm64-v8a libopenvpn.so | Bytes |
|---|---:|
| Release unstripped | 29,963,888 |
| MinSizeRel unstripped | 27,020,352 |
| Release stripped | 6,983,424 |
| MinSizeRel stripped | 6,450,768 |
| Frozen baseline stripped | 6,661,536 |

The MinSizeRel stripped output is 532,656 bytes (7.63%) smaller than the stripped Release candidate and 210,768 bytes (3.16%) smaller than the frozen baseline. Its SHA-256 is `d9d486b199380027ce488b772b2304bfa497e903d4939fa7deb1dd79fe041b3d`. The report records dynamic symbol identity as IDENTICAL to the Release candidate.

This is a promising size result for arm64-v8a, but it is not a production acceptance. The current probe report does not by itself establish full ELF metadata equivalence, runtime behavior, throughput, latency, CPU use, or stability. Before considering MinSizeRel beyond this isolated experiment, compare its ELF header, SONAME, DT_NEEDED, program headers and relevant sections against Release, then run the same device-level functional and performance matrix on both builds. Extend the experiment to the other three ABIs only after this arm64 qualification is complete.

### 24.3 Gate status

- Corrected workflow and evidence packaging: PASS.
- Four-ABI Release native build: PASS.
- arm64-v8a MinSizeRel compile-flag verification: PASS (1,195/1,195 commands use `-Os`).
- arm64-v8a MinSizeRel stripped size reduction: PASS as a size experiment (7.63% vs Release; 3.16% vs frozen baseline).
- Dynamic symbol identity vs Release: PASS per probe report.
- Full ELF metadata equivalence for MinSizeRel: NOT YET VERIFIED.
- Device/runtime/performance qualification: NOT RUN.
- Licensing/provenance blockers: OPEN.
- Production integration/replacement: NOT AUTHORIZED / NOT PERFORMED.


### 24.4 Independent ELF inspection of the two stripped arm64 files

After extracting the artifact, both the stripped Release file and the MinSizeRel file were independently inspected with `readelf`:

- Both are ELF64, little-endian, AArch64, type DYN.
- Both have SONAME `libopenvpn.so`.
- Both have the same ordered dependencies: `libm.so`, `libdl.so`, `libc.so`.
- Both expose the same program-header classes and flags (PHDR, three LOAD segments, DYNAMIC, GNU_RELRO, GNU_EH_FRAME, GNU_STACK and NOTE); segment offsets and sizes differ with the changed code/data layout.
- Key section sizes differ, including `.text`, `.rodata`, `.eh_frame` and `.eh_frame_hdr`, as expected from a distinct optimization build. The probe's dynamic-symbol identity result remains IDENTICAL.

This establishes matching architecture, loader identity, dependency set and broad segment structure, not byte-level or full semantic ELF equivalence. The different code and unwind sections make device execution and stack-unwind/error-path testing mandatory before any adoption.


## 24. Controlled MinSizeRel probe — artifact verified (2026-12-15)

The corrected workflow, including the previously omitted probe paths, completed successfully:

- Workflow run: [49332942138](https://github.com/morteza-taheri/VpnM/actions/runs/49332942138)
- Commit: `04e10a51e39c7672ad330faec11d32691d6f0fb1`
- Artifact ID: `16781925415`
- Artifact SHA-256: `52fb0f9c6de79cabd5d9e6da005ab98641145b3aa441c1a6cc664ee59345f86b`
- The downloaded ZIP SHA-256 was independently recomputed and matched the GitHub artifact digest.
- The archive contains the separate arm64-v8a `size-probe` outputs, compile database, Ninja command record, build log, and configure log. It contains 76 entries; no CMake object/intermediate tree was included.

### 24.1 Optimization flag verification

The arm64-v8a `size-probe/compile_commands.json` contains 1,195 compile commands. All 1,195 commands contain exactly `-Os` among the standard optimization-level flags checked (`-O0`, `-O2`, `-O3`, `-Os`, `-Oz`). No compile command in this database uses `-O3` or another checked optimization level.

The recorded OpenVPN shared-library link command also contains `-Os`, `-DNDEBUG`, and `-Wl,--gc-sections`. This verifies the actual compiler and linker command lines for this isolated arm64-v8a probe; it does not establish what flags were used to produce the historical frozen baseline.

### 24.2 Size comparison

| arm64-v8a `libopenvpn.so` | Release (`-O3`) | MinSizeRel (`-Os`) | Change |
|---|---:|---:|---:|
| Unstripped | 29,963,888 B | 27,020,352 B | -9.82% |
| Stripped | 6,983,424 B | 6,450,768 B | -7.63% |
| Stripped versus frozen baseline | 6,983,424 B | 6,450,768 B | MinSizeRel is 3.16% smaller than the 6,661,536 B baseline |

The stripped MinSizeRel output is 532,656 bytes smaller than the stripped Release output. Its SHA-256 is `d9d486b199380027ce488b772b2304bfa497e903d4939fa7deb1dd79fe041b3d`; the stripped Release SHA-256 remains `249704aaaa5feec59134b0f95aa14cf01d37a0fd22d036ce26d42d260c218cdf`.

### 24.3 ELF and section comparison

The probe report marks the dynamic symbol identity as `IDENTICAL` between the Release and MinSizeRel arm64-v8a objects. The ELF remains ELF64/AArch64, type DYN, with SONAME `libopenvpn.so` and the same three direct dependencies (`libm.so`, `libdl.so`, `libc.so`). The principal section-size changes include:

| Section | Release bytes | MinSizeRel bytes | Change |
|---|---:|---:|---:|
| `.text` | 3,442,112 | 2,950,512 | -14.28% |
| `.eh_frame` | 648,348 | 598,292 | -7.72% |
| `.rodata` | 833,350 | 831,374 | -0.24% |
| `.rela.dyn` | 614,736 | 613,632 | -0.18% |
| `.rela.plt` | 142,248 | 146,112 | +2.72% |
| `.eh_frame_hdr` | 117,364 | 120,732 | +2.87% |

This is a meaningful size reduction, with the largest contribution coming from `.text`. Dynamic symbol identity and ELF dependency parity are positive static checks, but they do not establish equivalent behavior, performance, or compatibility. The slightly larger PLT/relocation-related sections also show that the resulting layout is not a byte-for-byte or section-for-section substitute.

### 24.4 Decision and remaining gates

- Corrected workflow and artifact upload: PASS.
- Artifact digest verification: PASS.
- Actual `-Os` compile/link flag verification: PASS (1,195/1,195 compile commands).
- arm64-v8a dynamic symbol identity versus Release: PASS.
- arm64-v8a ELF class/machine/type, SONAME, and direct dependencies: PASS.
- arm64-v8a stripped size improvement versus Release: PASS (-7.63%).
- MinSizeRel reproducibility across independent clean builds: NOT YET TESTED.
- MinSizeRel builds for the other three ABIs: NOT YET TESTED.
- Device runtime, throughput/latency, CPU/battery, reconnect, and traffic-leak qualification: NOT RUN.
- Historical baseline compiler/linker provenance and Java/Kotlin license compatibility: UNRESOLVED.
- Production integration or replacement: NOT AUTHORIZED / NOT PERFORMED.

**Disposition:** retain MinSizeRel as a promising isolated size-optimization experiment only. Do not promote it to production. Next, repeat the isolated MinSizeRel build independently to establish deterministic output, then extend it to the remaining ABIs and design device/runtime performance comparisons. Licensing and runtime acceptance remain separate release blockers.

## 25. Four-ABI MinSizeRel matrix and reproducible build-date control (2026-12-15)

The four-ABI MinSizeRel guard and build-date pin completed successfully:

- Workflow run: [49465925928](https://github.com/morteza-taheri/VpnM/actions/runs/49465925928)
- Commit: `27e071ddd48eeb5ccee58e3451067c8bd45a6c34`
- Artifact ID: `16844258772`
- Artifact size: 94,291,070 bytes
- Artifact SHA-256: `46cf356182b48b92a4ff602a848fb5ac8c52f87438bbf21f879ae2b683142a9a`
- Downloaded archive SHA-256 was independently recomputed and matched the GitHub artifact digest.
- The archive contains 98 entries, including MinSizeRel reports, compile databases, Ninja command records, and matrix summary for all four ABIs.

### 25.1 Actual effective optimization flags

The audit parses each compile command with shell tokenization and checks the last effective optimization-level option, rather than merely searching for the presence of `-Os`.

| ABI | Compile entries | Effective `-Os` | Documented `-O0` LZO exception | Unexpected optimization |
|---|---:|---:|---:|---:|
| arm64-v8a | 1,195 | 1,195 | 0 | 0 |
| armeabi-v7a | 1,182 | 1,115 | 67 | 0 |
| x86 | 1,182 | 1,182 | 0 | 0 |
| x86_64 | 1,203 | 1,203 | 0 | 0 |

The 67 ARMv7 LZO entries are explicitly assigned `-O0` by the pinned upstream `lzo.cmake`; the audit permits only this documented exception. All remaining entries have effective `-Os`. The generated matrix summary reports PASS for all four ABIs.

### 25.2 Four-ABI size results

| ABI | Release stripped | MinSizeRel stripped | Reduction |
|---|---:|---:|---:|
| arm64-v8a | 6,983,424 B | 6,450,768 B | 7.63% |
| armeabi-v7a | 4,558,444 B | 4,248,656 B | 6.80% |
| x86 | 6,296,012 B | 5,691,788 B | 9.60% |
| x86_64 | 7,810,824 B | 7,193,976 B | 7.90% |

All four probe reports mark dynamic symbols and ELF header/direct-dependency checks as IDENTICAL against the corresponding Release object. The matrix guard independently requires these exact report statuses before the job can pass. This is static compatibility evidence, not proof of runtime equivalence.

### 25.3 Build-date normalization

The build script now exports `SOURCE_DATE_EPOCH` from the immutable pinned upstream commit timestamp (OpenVPN Android v0.7.65 commit `ee574f6ff65703e09c1a1f6c2d9243d7940f3f8d`). The build log records both the epoch and its UTC representation.

A byte-level comparison of the earlier arm64 Release artifact (run 21) and this artifact (run 28) found exactly four differing bytes in `libopenvpn.so`, both unstripped and stripped. All four bytes belong to the embedded OpenSSL build-date string: `Dec 14 2026` became `Sep  5 2026`, matching the pinned source commit date. The remaining bytes of these arm64 files were identical. This confirms the date source has been normalized in the newer build, and explains the earlier hash instability. It does not yet prove independent reproducibility after the pin: a second clean build of the same commit is still required.

### 25.4 Android application CI

The Android workflow triggered by the audit-script change also completed successfully:

- Workflow run: [49465925979](https://github.com/morteza-taheri/VpnM/actions/runs/49465925979)
- Unit tests: PASS
- Split-routing and SoftEther unit tests: PASS
- Android instrumentation test compilation: PASS
- SoftEther instrumentation test compilation: PASS
- Pro Debug APK assembly and upload: PASS
- ARM64-compatible Pro Debug APK assembly and upload: PASS
- Pro Release APK assembly and upload: PASS
- Signed ARM64-compatible Pro Release APK build and upload: PASS

These are application CI/build checks. They do not exercise the newly built audit MinSizeRel libraries on a physical device; no audit binary was copied into the app.

### 25.5 Gate status

- Four-ABI MinSizeRel build and report matrix: PASS.
- Effective optimization flag validation: PASS, including the documented ARMv7 LZO exception.
- Four-ABI stripped size reduction versus Release: PASS (6.80%–9.60%).
- Four-ABI dynamic symbol identity and ELF header/dependency checks: PASS.
- Artifact digest verification: PASS.
- Build-date normalization: PASS; earlier arm64 hash delta isolated to the embedded build-date string.
- Independent same-commit clean-build reproducibility after date pin: NOT YET VERIFIED.
- Device runtime, network/TUN, performance, reconnect, and traffic-leak qualification: NOT RUN.
- Historical baseline toolchain provenance and Java/Kotlin license compatibility: UNRESOLVED.
- Production integration/replacement: NOT AUTHORIZED / NOT PERFORMED.

**Disposition:** retain MinSizeRel as an evidence-backed, four-ABI size candidate only. Do not promote or copy it into production JNI directories. The next build must repeat the same commit independently and compare all output hashes; runtime/device qualification and licensing remain separate acceptance blockers.

## 26. Java/Kotlin provenance and license cross-check (2026-12-15)

A targeted follow-up checked the previously identified fork-origin files against the public source history.

### 26.1 Direct source matches

- `vpnLib/src/main/java/de/blinkt/openvpn/utils/PropertiesService.java` is byte-for-byte identical to `hoang-rio/vpnLib` at its initial commit `c168f05d9fcc9fb6f78a398ad2825e83899ac20e` (2024-07-12).
- `TotalTraffic.java` in VpnM retains the same package, public traffic API, persistence helper calls, and substantial structure as the corresponding file in that same upstream fork commit. VpnM adds synchronization, saturated arithmetic, immediate persistence, and stale-lifetime repair logic. It is a modified descendant, not a byte-identical copy.
- The VpnM file history places `PropertiesService.java` in the initial imported library snapshot (commit `3cc7b8aae6b1ab8aa0e8d7c0f76e7ebcaba3b895`, 2026-09-08); the `TotalTraffic.java` file was subsequently modified in traffic-accounting work (merge commit `9e45ac64f53cbaf821ddb38c71da99635b85c8b2`, 2026-12-08).

### 26.2 License text comparison

The pinned OpenVPN for Android source at `ee574f6ff65703e09c1a1f6c2d9243d7940f3f8d` contains `doc/LICENSE.txt`. It states GPL version 2 **or, at the recipient's option, any later version**, and includes specific additional permissions for linking with OpenSSL and Apache-2.0-licensed libraries.

The `hoang-rio/vpnLib` repository includes a GPL-3.0 license, and VpnM's `vpnLib/LICENSE` is also GPL-3.0. Because the upstream OpenVPN Android license permits a later GPL version, the mere presence of GPL-3.0-covered fork files does not by itself establish a GPLv2-versus-GPLv3 version conflict. That is a narrower and more accurate conclusion than treating the license versions alone as incompatible.

However, this does not complete the compliance review. The exact origin and applicable notices for every copied/modified file still need to be represented accurately; the upstream OpenSSL/Apache linking exceptions and third-party component licenses must be retained where applicable. A repository-level GPL-3.0 file is not, by itself, a substitute for per-component attribution, modification notices, source-offer obligations, and a review of the distributed APK's complete dependency/license set.

### 26.3 Current disposition

- Exact `PropertiesService.java` origin: IDENTIFIED (hoang-rio/vpnLib initial commit).
- `TotalTraffic.java` lineage: STRONG SOURCE-LINEAGE MATCH; modified in VpnM.
- Upstream OpenVPN Android license: GPL-2.0-or-later with explicit linking exceptions.
- VpnM vpnLib license declaration: GPL-3.0.
- Obvious GPL version-number conflict: NOT ESTABLISHED by the evidence reviewed.
- Complete file-by-file attribution, exception preservation, third-party license inventory, and distribution compliance: STILL OPEN; requires a complete notice/SBOM review.

This section records technical provenance evidence, not legal advice or a legal determination. Do not remove or rewrite license notices as a shortcut. Preserve the upstream license text and exceptions while completing the component inventory.
