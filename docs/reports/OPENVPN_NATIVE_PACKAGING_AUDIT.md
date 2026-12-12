# OpenVPN native packaging audit

Date: 2026-12-12
Repository: `morteza-taheri/VpnM`
Audit branch: `audit/openvpn-module-wiring`
Artifact inspected: Pro Debug APK from Android CI run `48939725053` (built from commit `9cf340817bae6769b5cf2790f1a3ada084831eb2`; artifact `vpnm-pro-debug-apk`, ID `16602795187`).
Scope: APK native-library inventory and Java/JNI linkage. No native code or binaries changed.

## Executive summary

The packaged OpenVPN runtime is not a single JNI-loaded shared library:

- `libopenvpn.so` is the OpenVPN core shared library and carries the OpenVPN 2.7 / ics-openvpn v0.7.65 source identity previously matched against the pinned OpenVPN source revision.
- `libovpnexec.so` is an Android PIE executable (not a conventional shared library). It dynamically depends on `libopenvpn.so`. `VPNLaunchHelper.writeMiniVPN()` uses it directly from `nativeLibraryDir` on Android P+; older Android versions extract the corresponding `pie_openvpn.<abi>` executable asset.
- `libovpnutil.so` is the JNI utility library loaded by `NativeUtils`. It exports the JNI methods for native API, OpenVPN 2 revision, and OpenVPN 3 revision.
- No `libosslutil.so` exists in the inspected APK. `NativeUtils.loadOsslUtil()` nevertheless calls `System.loadLibrary("osslutil")`, and the declared OpenSSL version/speed JNI methods are not exported by `libovpnutil.so`. The call-site reachability of those optional methods remains unproven; do not treat this as a confirmed startup failure.

## APK inventory

The Pro Debug APK contains the following OpenVPN runtime components for all four supported ABIs:

| ABI | `libopenvpn.so` | `libovpnexec.so` | `libovpnutil.so` | `libosslutil.so` |
|---|---:|---:|---:|---:|
| arm64-v8a | present | present | present | absent |
| armeabi-v7a | present | present | present | absent |
| x86 | present | present | present | absent |
| x86_64 | present | present | present | absent |

The APK also packages `libsoftether.so`, `libsoftether_test.so`, `libc++_shared.so`, and AndroidX graphics native libraries. They are separate components and are not substitutes for `libosslutil.so`.

## Active runtime selection

`VpnProfile.doUseOpenVPN3(Context)` currently returns `false` unconditionally (its source comment says `Never use OpenVPN3`). Thus `OpenVPNService` selects the classic OpenVPN 2 process and starts `OpenVpnManagementThread` for the audited app path. The `getOpenVPN3GitVersion()` JNI method and its embedded version string are present in the utility library, but this does not mean the app currently selects the OpenVPN 3 engine.

## ELF observations

### `libovpnexec.so`

For each ABI, ELF identifies this as a PIE executable with an Android linker interpreter, not a normal JNI shared object. Its dynamic dependencies include `libopenvpn.so`, `libm.so`, `libdl.so`, and `libc.so`. This matches the Java launch design:

- Android P and newer: execute `<nativeLibraryDir>/libovpnexec.so`.
- Older Android: extract the ABI-specific `pie_openvpn.<abi>` asset into cache and mark it executable.

This is expected packaging, not a malformed `.so` file. The executable is intentionally named with the `.so` suffix because it is stored in Android's native-library directory.

### `libovpnutil.so`

All four ABI variants export:
- `JNI_OnLoad`
- `android_openvpn_log`
- `Java_de_blinkt_openvpn_core_NativeUtils_getJNIAPI`
- `Java_de_blinkt_openvpn_core_NativeUtils_getOpenVPN2GitVersion`
- `Java_de_blinkt_openvpn_core_NativeUtils_getOpenVPN3GitVersion`

Embedded strings include:
- `icsopenvpn/v0.7.65-0-g566ebc9f2`
- `icsopenvpn/v0.7.65-0-gc4f61851`

The first agrees with the OpenVPN 2 source identity already confirmed in the four `libopenvpn.so` binaries. The second is the reported OpenVPN 3 revision string. The utility library is a small JNI bridge, not the OpenSSL implementation itself.

### `libopenvpn.so`

The four ABI core binaries were already byte-for-byte matched to their tracked Git blob IDs and contain the same OpenVPN 2.7 / v0.7.65 build identity. They expose the management and socket functions used in the PROTECTFD audit, including `management_android_control`, `management_query_user_pass`, `openvpn_connect`, and `link_socket_init_phase2`.

### Toolchain and dependency note

The inspected ELF metadata reports NDK r30-beta1 for OpenVPN core and its executable/JNI companions, while unrelated SoftEther and AndroidX native artifacts report different NDK versions. This is not automatically an incompatibility: each ELF's ABI, minimum Android API and DT_NEEDED set must be evaluated independently. The OpenVPN core's direct dependencies do not include `libosslutil.so`; the missing library concern is the explicit Java `System.loadLibrary` call, not a missing ELF DT_NEEDED dependency.

## OVN-03 — unresolved optional OpenSSL JNI library reference

`vpnLib/src/main/java/de/blinkt/openvpn/core/NativeUtils.java` declares:
- `getOpenSSLVersionString()` as a native method;
- `getOpenSSLSpeed(...)` as a native method;
- `getOpenSSLVersion()`, which calls `loadOsslUtil()` before invoking `getOpenSSLVersionString()`;
- `loadOsslUtil()`, which calls `System.loadLibrary("osslutil")`.

The inspected APK has no `libosslutil.so` for any ABI. `libovpnutil.so` does not export either OpenSSL version/speed JNI entry point; it exports only the utility methods listed above. Therefore, if `getOpenSSLVersion()` is invoked in this build, the library load is expected to fail with `UnsatisfiedLinkError`. The speed method likewise has no matching export in `libovpnutil.so` and does not itself call `loadOsslUtil()`.

There is also a small state-management defect in `loadOsslUtil()`: it sets `osslutilloaded = true` before calling `System.loadLibrary`. If the load throws, the flag remains true and a later call will skip the load attempt. This matters only if the optional API is actually invoked.

**Disposition:** keep this as an unresolved optional-API/package mismatch until all call sites and UI reachability are proven. Do not add a guessed or empty `libosslutil.so`; either restore the correct source-built library for all ABIs, or remove/guard the dead API only after confirming no external or reflective caller depends on it. Add an instrumentation test for the intended public API if it is meant to be supported.

## Provenance limits

- The APK inspection proves the contents of the selected CI artifact, not an independently reproducible native build.
- The OpenVPN core's embedded revision string and byte-for-byte Git blob match are strong identity evidence, but do not attest every build input.
- No device test was performed for the optional OpenSSL JNI methods.
- No changes were made to `main`, `feature/softether-native-engine`, Java runtime behavior, or native binaries. No PR or merge was created.

## Sources inspected

- `vpnLib/src/main/java/de/blinkt/openvpn/core/NativeUtils.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/VPNLaunchHelper.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVPNThread.java`
- `vpnLib/build.gradle`
- Pro Debug APK native library entries and ELF dynamic symbols/strings for all four ABIs.
