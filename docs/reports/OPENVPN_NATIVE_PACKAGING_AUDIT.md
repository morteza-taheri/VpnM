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

## Upstream build graph cross-check (pinned v0.7.65)

A direct inspection of the official `schwabe/ics-openvpn` tag `v0.7.65` (tag commit `ee574f6ff65703e09c1a1f6c2d9243d7940f3f8d`) resolves the origin of both Java native methods:

- `main/src/main/cpp/CMakeLists.txt` defines `add_library(ovpnutil SHARED ovpnutil/jniglue.c)`.
- The same CMake file separately defines `add_library(osslutil SHARED ovpnutil/osslutil.cpp)`.
- It also defines `add_library(osslspeedtest SHARED ovpnutil/sslspeed.c)`.
- `ovpnutil/jniglue.c` exports the JNI API/ABI and OpenVPN 2/3 version methods.
- `ovpnutil/osslutil.cpp` exports `NativeUtils_getOpenSSLVersionString`.
- `ovpnutil/sslspeed.c` exports `NativeUtils_getOpenSSLSpeed`.

This means the APK is missing **two distinct optional JNI artifacts**, not one:
1. `libosslutil.so` — required by `getOpenSSLVersion()`, which explicitly calls `System.loadLibrary("osslutil")`.
2. `libosslspeedtest.so` — required by `getOpenSSLSpeed()`; the Java declaration has no explicit loader for it in `NativeUtils`, so unless another code path loads it, invoking the method will also fail with `UnsatisfiedLinkError`.

The shipped `libovpnutil.so` is not a substitute: its source and exports are only the JNI glue methods listed above.

### Why CI does not catch this today

The current VpnM `vpnLib/build.gradle` contains no `externalNativeBuild` CMake configuration. Its native files are supplied from `vpnLib/src/main/jniLibs/<abi>/`, and those directories contain only `libopenvpn.so`, `libovpnexec.so`, and `libovpnutil.so` for each ABI. There is no `vpnLib/src/main/cpp/CMakeLists.txt` in the checked tree.

The Android CI checks out submodules recursively, but its native build steps are for the separate SoftEther/HEV module and OpenSSL headers used there. It does not invoke the pinned ics-openvpn CMake build. Consequently, a successful VpnM Android CI run does not validate or regenerate `osslutil` / `osslspeedtest`, and there is no task that asserts those optional libraries are packaged.

The root `.gitmodules` still declares `vpnLib` as a submodule, while the audited branch's Git tree contains `vpnLib` as an ordinary directory rather than a gitlink. This is another reason to avoid assuming the current CI checkout reconstructs the upstream native source graph.

### Corrective direction

Do not immediately add two binaries from an arbitrary upstream build. First establish whether these optional APIs are used by any production code, reflection, or external API. Then choose one of two safe outcomes:

- If supported: restore the exact pinned native source and its OpenSSL submodule at the revisions recorded by v0.7.65; build `osslutil` and `osslspeedtest` for all four shipped ABIs using the matching NDK/toolchain; load each library deliberately; verify JNI symbols and package contents; add instrumentation tests.
- If dead code: remove or safely deprecate the unused Java declarations/methods and their UI/API exposure only after call-site and compatibility review. Do not leave a public method that predictably throws at runtime.

The `osslutilloaded` flag ordering defect remains: set the loaded flag only after `System.loadLibrary("osslutil")` returns successfully. This should be covered by a retry-after-load-failure test if the API is retained.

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


## Additional reachability and source-pin checks (2026-12-12)

### Focused Java/Kotlin call-site trace

The following app entry points and user-facing screens were fetched and searched for `NativeUtils`, `getOpenSSLVersion`, `getOpenSSLSpeed`, `OpenSSL`, and `osslutil`:

- `app/src/main/java/vn/unlimit/vpngate/App.kt`
- `app/src/main/java/vn/unlimit/vpngate/activities/MainActivity.kt`
- `app/src/main/java/vn/unlimit/vpngate/activities/DetailActivity.kt`
- `app/src/main/java/vn/unlimit/vpngate/ui/AppRoot.kt`
- `app/src/main/java/vn/unlimit/vpngate/ui/screens/about/AboutScreen.kt`
- `app/src/main/java/vn/unlimit/vpngate/ui/screens/detail/DetailScreen.kt`
- `app/src/main/java/vn/unlimit/vpngate/ui/screens/settings/SettingsScreen.kt`
- `app/src/main/java/vn/unlimit/vpngate/ui/screens/status/StatusScreen.kt`
- `app/src/main/java/vn/unlimit/vpngate/ui/screens/status/StatusViewModel.kt`

No matching reference was found in those files. Within the vpnLib source files examined in the same pass, the only non-declaration use found was `VpnProfile` calling `NativeUtils.getNativeAPI()`; that call resolves to the already-exported `libovpnutil.so` method and is unrelated to OpenSSL. The two optional OpenSSL JNI methods remain declarations plus their own wrapper/loader in `NativeUtils.java`.

**Important limitation:** this is a focused reachability check, not yet a complete whole-repository proof. It does not rule out reflection, generated code, Java/Kotlin call sites in app files not in the list above, or external consumers of the library API. Therefore no API removal is authorized by this evidence alone. The safe present conclusion is that the missing libraries are not referenced by the principal app entry points and screens inspected, while repository-wide dead-code status remains open.

### Exact upstream submodule pins

The official v0.7.65 superproject tree records these gitlink revisions:

| Component | Pinned commit |
|---|---|
| OpenVPN 2 source | `566ebc9f23259f5d55a8cc763c761073090f0595` |
| OpenVPN 3 source | `c4f61851e119dbe4cd57521a7ff4b0e5805fa65e` |
| OpenSSL source | `19a1b558a09892381199b2d1484fe1c0ba6d76cf` |
| mbedTLS source | `b1c8e41ae3b36a9a88e0cbee10ed38a577b54726` |
| asio | `8806a6803cde7054c3049d3666d3ec36786568c5` |
| lz4 | `5ff839680134437dbf4678f3d0c7b371d84f4964` |
| fmt | `1be298e1bd68957e4cd352e1f676f00e07dcfb57` |

The v0.7.65 `.gitmodules` file confirms that OpenSSL is a distinct submodule at `main/src/main/cpp/openssl`, not merely a set of headers supplied by the VpnM SoftEther build. The CMake file links `osslutil` and `osslspeedtest` against the OpenSSL `crypto` and `ssl` targets. This pins the source graph needed for a reproducible repair; it does **not** yet prove that the current VpnM native binaries were built from this OpenSSL revision.

### Build implication

The upstream CMake defines `osslutil` independently and defines `osslspeedtest` outside the skeleton-output configuration. A correct restoration must preserve the upstream configuration and build conditions, not simply copy two outputs from an unrelated build. The OpenSSL gitlink above is now the required provenance anchor for any future native build experiment.


### OpenSSL source identity behind the pinned CMake build

The pinned OpenSSL submodule is `schwabe/platform_external_openssl` at commit `19a1b558a09892381199b2d1484fe1c0ba6d76cf`. Its tracked `openssl.version` declares **OpenSSL 4.0.2**. Its `openssl.cmake` defines `crypto` and `ssl` as static targets under the upstream project's `SSLLIBTYPE=STATIC` setting; the v0.7.65 parent CMake links both into the separate JNI shared objects `osslutil` and `osslspeedtest`.

This is a more precise native-build requirement than “use OpenSSL headers”: a repair must use the pinned fork/revision and its CMake source list/configuration, including the provider sources required by `sslspeed.c`. Substituting a system OpenSSL, an arbitrary NDK package, or a different OpenSSL release would not reproduce the official v0.7.65 build graph.

**Still unverified:** the exact OpenSSL build configuration and compiler flags embedded in the already-shipped `libopenvpn.so` artifacts have not been independently reproduced. The pinned source graph is a provenance target for the missing optional JNI artifacts, not proof that a newly built pair will be binary-compatible until tested against the app's shipped core and all four ABIs.


### CI naming collision resolved: existing “Build OpenSSL headers” is not the OpenVPN JNI build

The current `.github/workflows/android-ci.yml` step named **Build OpenSSL headers** runs:

```sh
cd SoftEtherClient/src/main/cpp && ./build-openssl-android.sh --headers-only
```

This builds headers for the separate `SoftEtherClient` native module. It does not enter `vpnLib`, does not configure the pinned `ics-openvpn v0.7.65` CMake project, and does not produce or validate `libosslutil.so` or `libosslspeedtest.so`. The same CI job successfully builds the app and packages APKs while those two libraries remain absent, confirming that the current build has no packaging-time gate for these optional JNI entry points.

### Loader-state defect in NativeUtils

`NativeUtils.loadOsslUtil()` currently sets `osslutilloaded = true` **before** calling `System.loadLibrary("osslutil")`. If loading throws (as it will when the library is absent), the flag remains true and later calls skip the loader attempt. This does not create the missing library, but it makes the failure state sticky for the process and prevents a later retry if the library becomes available through a corrected packaging/test environment.

A minimal defensive correction is to set the flag only after `System.loadLibrary` returns successfully, and to make the state safely published if calls can occur from multiple threads (e.g. synchronize the loader or use a suitable atomic/volatile state). No code change is made yet because the complete caller/reachability and compatibility review remains open; the missing JNI library is still the primary defect.

### CI result for the reachability/source-pin documentation

The documentation commit `0f4366a552e5367ae097db6a4ba7765ce6792ab0` completed Android CI successfully (run `48948757411`). The job ran the app unit tests, routing/SoftEther tests, Android test APK compilation, and debug/release APK builds. This verifies that the documentation-only change does not break the project build; it does **not** validate the missing OpenVPN JNI libraries or the OpenSSL native build described above.


### Additional linkage issue: speed-test JNI library has no loader in NativeUtils

The inspected `NativeUtils.java` static initializer loads only `ovpnutil`; `loadOsslUtil()` loads only `osslutil`. There is no corresponding `System.loadLibrary("osslspeedtest")` in this class, despite the declaration of native `getOpenSSLSpeed(String, int)`. The APK also lacks `libosslspeedtest.so` for all inspected ABIs. Therefore simply adding that shared object to `jniLibs` would not, by itself, guarantee that its JNI symbols become available: the library must be explicitly loaded (or its JNI code intentionally linked/loaded through another verified mechanism) before invoking the native method.

This is a second independent integration requirement beyond compiling the target. Before any fix, the repository-wide caller search must establish whether the speed-test method is used at all. If retained, the implementation should add a deterministic loader with the same success-only state handling and thread-safety as the `osslutil` loader, then test both JNI methods on every supported ABI. If truly unused and not part of a supported public API, deprecation/removal can be evaluated separately after compatibility review.


### ABI packaging review (2026-12-12)

The application packaging configuration was checked to determine whether the absent optional OpenVPN JNI libraries could be explained by ABI filtering:

- The default app variant does not declare an ndk.abiFilters restriction.
- The opt-in abiSplits configuration explicitly includes armeabi-v7a, arm64-v8a, x86, and x86_64, and retains a universal APK.
- The opt-in arm64Fallback configuration intentionally packages both arm64-v8a and armeabi-v7a; it is a release compatibility fallback, not the default configuration.
- vpnLib/build.gradle has no externalNativeBuild configuration and no custom JNI source-set mapping. The native payload continues to come from the checked-in src/main/jniLibs/<abi>/ directories.

**Conclusion:** ABI selection does not account for the missing libosslutil.so and libosslspeedtest.so. Those libraries are absent from each ABI's checked-in native payload, so they cannot appear in universal, split, or ARM fallback APKs unless the source payload or build pipeline is corrected. This is independent of the earlier finding that the current CI does not build the pinned ics-openvpn CMake targets.

This review does not establish that every ABI split artifact was independently inspected in this pass; the conclusion follows from the Gradle configuration and the previously inspected per-ABI jniLibs tree.


### Whole app production-source reachability pass (2026-12-12)

A file-by-file scan was completed for all 141 Kotlin/Java files under app/src/main/java at the audited branch head. The scan looked for NativeUtils, getOpenSSLVersion, getOpenSSLSpeed, osslutil, osslspeedtest, Class.forName, java.lang.reflect, and loadLibrary patterns. No matches were found in the app production source tree. In particular, no UI, application startup, connection adapter, profile manager, or repository code calls either optional OpenSSL JNI API.

The vpnLib Java/Kotlin review remains consistent with the earlier focused trace: NativeUtils contains the two optional OpenSSL JNI entry points and the osslutil loader; VpnProfile uses getNativeAPI(), which is supplied by the present ovpnutil library. No application production call site was found for the optional OpenSSL methods. A targeted additional pass through Auto Mode and collector tests also found no such references, but this was not a complete scan of every test/resource/generated/external-consumer surface.

### Reachability conclusion and safe disposition

The repository evidence now strongly indicates that getOpenSSLVersion(), getOpenSSLSpeed(), and openSSLlengths are not used by the VpnM application itself. However, NativeUtils and these members are declared public in the vpnLib module. Before removing them, check whether vpnLib is consumed outside this repository or whether a supported downstream integration relies on that public surface. The current project configuration includes vpnLib as a local Gradle project dependency; no publication configuration was identified in the Gradle files examined. This is not proof that no downstream consumer exists.

Recommended order if the API is confirmed internal-only: (1) mark the optional methods/constants deprecated for one compatibility cycle or document their unsupported status; (2) remove the broken optional JNI API surface in a separate, reviewable commit; (3) add a static test that rejects accidental reintroduction of calls to these removed methods; (4) retain the required ovpnutil JNI methods and verify the APK still packages them for each supported ABI. If downstream compatibility is required, retain the methods and instead rebuild/package/load both exact pinned JNI targets with JNI-symbol and device tests. Do not silently leave the current methods callable while their native libraries are absent.

**Scope limitation:** the 141-file app production Kotlin/Java pass and the previously inspected vpnLib source are now covered, with targeted test-file checks. The scan is not a formal proof over every test file, XML/resource asset, generated source, reflection from third-party dependencies, or external consumer. No production code or native binaries were changed as part of this reachability pass.


### Complete app test and vpnLib source reachability pass (2026-12-12)

The previous note that only targeted tests had been checked is superseded by this pass:

- All **152** Kotlin/Java files under `app/src/test` and `app/src/androidTest` were fetched and scanned for the exact optional API/library names: `getOpenSSLVersion`, `getOpenSSLSpeed`, `openSSLlengths`, `osslutil`, `osslspeedtest`, and `NativeUtils`. No matches were found.
- All **66** tracked source/resource files under `vpnLib/src/main/java`, `aidl`, and `res` were scanned. No call to either optional OpenSSL method was found outside the declarations/wrapper in `NativeUtils.java`. The only runtime uses of `NativeUtils` found are `getNativeAPI()` from `VpnProfile`, `VPNLaunchHelper`, and `VpnStatus`; this is provided by the packaged `libovpnutil.so`.
- A broader reflection scan found unrelated reflection in database tests and Android compatibility code. `OpenVPNService` has a reflective attempt to instantiate `OpenVPNThreadv3`, but no such class exists in the tracked tree and the branch is unreachable in the current configuration: `VpnProfile.doUseOpenVPN3()` returns `false` unconditionally. This is not a reflective caller of the optional OpenSSL JNI API.
- The vpnLib resource table still contains legacy OpenSSL speed-test strings (including `osslspeedtest`), but no corresponding OpenSSL speed-test activity/layout or Java/Kotlin call site was found in the scanned vpnLib tree. Treat these as possible stale resource strings, not proof of a live feature.

The only reflection caveat remaining is code outside the scanned repository source, such as third-party dependencies or external downstream applications. The repository's own production Java/Kotlin, all app test Java/Kotlin, and vpnLib Java/Kotlin/AIDL/resources have now been covered for the exact optional API identifiers.

### Gradle module exposure and compatibility boundary

A fresh review of the root, app, settings, and vpnLib Gradle files found:

- `app` consumes `vpnLib` using `implementation project(path: ':vpnLib')`, not an `api` dependency.
- `vpnLib` is included as a local Android library project in `settings.gradle`.
- No `maven-publish`, `publishing`, `apiElements` customization, or external artifact publication configuration was found in the Gradle files inspected.
- `vpnLib/build.gradle` does not configure `consumerProguardFiles` or `proguardFiles`; the existing `vpnLib/proguard-rules.pro` is not referenced by that build file. No `consumer-rules.pro` file exists at the module root.

This makes the optional methods appear to be internal implementation surface for the current app rather than a deliberately published Maven/AAR API. It still cannot rule out someone consuming the module by copying source or using an unpublished locally built AAR. Consequently, the audit can now recommend removal as an internal dead-code cleanup, but the change should remain isolated and explicitly documented as a compatibility-affecting cleanup if any external consumers are later identified.

### Updated reachability conclusion

Within the tracked VpnM repository at this branch head, there is no caller for `getOpenSSLVersion()`, `getOpenSSLSpeed()`, or `openSSLlengths` in app production code, app tests, or vpnLib source. The OpenSSL speed-test resource labels appear orphaned. The remaining live `NativeUtils` dependency is `getNativeAPI()`, plus its private JNI implementation in the already-packaged `libovpnutil.so`.

This is now sufficient evidence to prepare a separate, narrow Java-side cleanup of the dead optional API and stale UI resources, while retaining all required OpenVPN runtime JNI entry points. It is **not** a reason to remove or alter `libovpnutil.so`, `libopenvpn.so`, or `libovpnexec.so`. No such cleanup has been applied in this documentation update; source modification should be a distinct commit with focused regression tests and APK/ABI verification.


### Java-side dead optional JNI cleanup (2026-12-12)

Following the completed repository-wide reachability pass and the Gradle exposure review above, a narrowly scoped cleanup was applied:

- Removed the unused OpenSSL version JNI declaration/wrapper, the osslutil loader and its sticky loaded flag, the unused OpenSSL speed JNI declaration, and the unused openSSLlengths constant from vpnLib/.../NativeUtils.java.
- Retained getNativeAPI(), getJNIAPI(), getIfconfig(), jniclose(), and both OpenVPN source-version JNI declarations. In particular, the required ovpnutil load remains unchanged.
- Added NativeUtilsOptionalJniSurfaceTest in the app unit-test source set. It verifies that the unsupported optional OpenSSL JNI names do not return to NativeUtils.java and that the required ovpnutil API/load path remains present.
- No native binaries, C/C++ sources, VPN connection flow, OpenVPN profile behavior, or SoftEther code were changed.
- Legacy OpenSSL speed-test string resources were intentionally left untouched in this commit. They are not JNI call sites; removing them should be a separate resource cleanup after a full resource-reference sweep.

This is an internal source cleanup based on the absence of in-repository callers and the lack of a configured publication pipeline. It does not claim compatibility for an unknown external consumer that may have copied the module or built an unpublished AAR. Such a consumer would need to migrate away from the removed optional methods.

Commits: 7c884efdee4c181250be4803cc4f256867595c82 (NativeUtils cleanup) and 97e89c86256e74ba3eb7116289017de4e0146af6 (regression test).

Android CI for the regression-test commit was queued as run 48957370898 at the time of this report update; its final result must be checked before treating the patch as verified.


### Corrected JNI regression test and CI verification (2026-12-12)

The first CI run after adding the JNI surface regression test (run `48957441245`) completed with 1 failure among 1702 tests. The failure was in the new test's source-text assertion: it expected `public String getNativeAPI()`, while the actual required method is declared `public static String getNativeAPI()`. The optional-OpenSSL-API absence assertion passed; the failure did not indicate a JNI runtime or OpenVPN regression.

The assertion was corrected to match the actual static signature in commit `62ded2a6fb8db38545cca5c9772430d49b3d9c4e` (`test(openvpn): assert static NativeUtils API signature`).

Android CI run `48959055951`, built from that exact commit on `audit/openvpn-module-wiring`, completed successfully. All job steps completed successfully, including:
- Unit tests
- Split-routing and SoftEther unit tests
- App Android instrumentation-test compilation
- SoftEther Android instrumentation-test compilation
- Pro Debug APK assembly and upload
- ARM64-compatible Android 8+ Debug APK assembly and upload
- Pro Release APK assembly
- Signed ARM64-compatible Pro Release APK assembly
- Unit-test report upload

The workflow did not publish a GitHub Release or build per-ABI release APKs in this run; those steps were skipped by workflow configuration.

### Fresh APK artifact inspection (run 48959055951)

The artifacts were fetched from this exact workflow run and inspected as ZIP/APK files, rather than inferred from Gradle configuration.

**Universal Pro Debug APK**:
- Artifact: `vpnm-pro-debug-apk`, ID `16610776623`
- APK entry: `app-pro-debug.apk`
- SHA-256 of downloaded APK: `59fb5813b20f2d09dcee272dde89f87924fc3208d149e85d4586817005bdac11`
- Contains the OpenVPN runtime libraries `libopenvpn.so`, `libovpnexec.so`, and `libovpnutil.so` for all four ABIs: `arm64-v8a`, `armeabi-v7a`, `x86`, and `x86_64`.
- `libosslutil.so` and `libosslspeedtest.so` are absent, as expected after removal of the unused Java-side optional JNI API.

**ARM64-compatible Android 8+ Pro Debug APK**:
- Artifact: `vpnm-pro-arm64-android8-debug-apk`, ID `16610696996`
- APK entry: `VpnM-debug-arm64-android8.apk`
- SHA-256 of downloaded APK: `7a8f79d09df4a16f51bf14736745f5b2c2311368440f0b30721a1c82e3ec7c0b`
- Contains `arm64-v8a` and `armeabi-v7a` native libraries, consistent with the workflow's ARM64 compatibility fallback packaging.

For all four ABI variants of `libovpnutil.so` in the universal APK, ELF symbol inspection confirmed:
- `JNI_OnLoad`
- `Java_de_blinkt_openvpn_core_NativeUtils_getJNIAPI`

The same four variants have direct ELF dependencies only on Android platform libraries (`liblog.so`, `libm.so`, `libdl.so`, and `libc.so`). No dependency on either removed optional OpenSSL JNI library was observed. The ARM64 and ARMv7 variants in the compatibility APK were independently checked and expose the same required JNI symbols and platform-only direct dependencies.

**Verification boundary:** this validates the packaged JNI utility bridge and required symbols for all four ABIs in the universal Debug APK. It is not a device-level VPN connection test, and it does not replace runtime tests of OpenVPN tunnel establishment on physical devices. The release APK artifact was produced successfully by CI but was not separately downloaded and inspected in this pass.

### Resource-reference sweep status

The 27 Android XML resource files and all four AndroidManifest files were reviewed. No OpenSSL speed-test Activity is registered in the manifests. The legacy speed-test-related resource names (`title_activity_open_sslspeed`, `openssl_cipher_name`, `osslspeedtest`, `openssl_error`, and generic test labels) remain candidates for cleanup, but were deliberately not deleted in this pass because a complete resource-reference proof was not established. Security/certificate and legacy-provider strings, copyright text, and general OpenSSL descriptions are retained. Unreferenced resource entries are harmless at runtime; avoiding an uncertain deletion is preferable to removing a resource that may be used indirectly.

### Current disposition

The required OpenVPN JNI packaging path is now verified by a successful CI run and direct ELF inspection of the resulting universal Debug APK for all four ABIs. The optional OpenSSL JNI surface has been removed from the in-repository Java wrapper and protected by a passing unit test. No native binaries or OpenVPN runtime behavior were modified.

All changes remain on `audit/openvpn-module-wiring`. No PR or merge was created, and neither `main` nor `feature/softether-native-engine` was changed.


### OpenVPN 2 runtime execution-path audit (2026-12-12)

A source-level trace was started across `VPNLaunchHelper`, `LaunchVPN`, `OpenVPNService`, `OpenVPNThread`, and `OpenVpnManagementThread`. This section records findings for follow-up; it does not claim device-level reproduction.

#### High-priority lifecycle finding: replacement-process marker is not wired

In `OpenVPNService`, the field `mOpenVPNThread` is declared as a `Runnable` and is passed to `stopOldOpenVPNProcess(mManagement, mOpenVPNThread)` during a new connection start. A complete source scan of this class finds assignments only to `null` (field declaration and service teardown); the newly created `processThread` is not assigned to `mOpenVPNThread`. Consequently, the `setReplaceConnection()` call inside `stopOldOpenVPNProcess` is not reached for the previous process thread. In `OpenVPNThread.run()`, `mNoProcessExitStatus` therefore remains false and the old process thread can call `mService.openvpnStopped()` from its finally block while a replacement session is being started. This is a credible service-lifecycle race during server switching and should be fixed with a carefully synchronized ownership/identity model, not by a blind field assignment.

#### Process-stop null-safety finding

In `OpenVPNThread.startOpenVPNThreadArgs`, an `IOException` from `ProcessBuilder.start()` is caught and the catch block calls `stopProcess()`. `stopProcess()` unconditionally calls `mProcess.destroy()`, although `mProcess` is still null if process creation failed. This can replace the original launch error with a `NullPointerException`. The same method is also called after stream-read errors, where the process may already have exited. Add null-safe, idempotent process termination and preserve the original failure as the primary diagnostic.

#### Management-thread cleanup finding

In `OpenVpnManagementThread.run()`, the EOF branch returns directly from inside the try block, while removal from the static `active` vector occurs after the try/catch rather than in a `finally` block. The EOF path therefore skips removal and can leave a stale management-thread entry. The IOException handler also dereferences `e.getMessage()` without a null check. Cleanup should be moved to `finally`, closing owned socket resources and removing the instance exactly once; exception classification should be null-safe.

#### Follow-up verification required before code changes

- Trace and test rapid profile/server replacement, including old-process exit racing with new-session initialization.
- Test executable-launch failure (missing/unexecutable binary) and verify the original IOException is retained without a secondary NPE.
- Test management-socket EOF, peer reset, and null-message IOException; verify no stale entries remain in the active registry.
- Review management protocol framing and ancillary FD ownership before changing socket handling.
- Add deterministic JVM tests around extracted lifecycle/cleanup helpers where feasible; reserve actual VPN/TUN and descriptor-passing validation for Android instrumentation or physical devices.

These findings are isolated to the OpenVPN 2 runtime lifecycle and management path. No runtime code was changed as part of this source-audit pass.


### Lifecycle audit — serialized starts and stale-session callback risk (2026-12-12)

A second pass traced the service command dispatch and teardown synchronization around the previously identified replacement-thread defect.

- onStartCommand() posts startOpenVPN(intent, startId) to the single OpenVPNServiceCommandThread handler. This serializes start requests with each other, but it does not serialize process-thread completion callbacks against a later start.
- startOpenVPN() sets mStarting = true, calls stopOldOpenVPNProcess(mManagement, mOpenVPNThread), then clears mStarting before constructing and starting the replacement process thread.
- mOpenVPNThread still has no non-null assignment anywhere in OpenVPNService; the new processThread is only stored indirectly as the target of mProcessThread = new Thread(processThread, ...). Therefore the old OpenVPNThread.setReplaceConnection() marker is not applied.
- OpenVPNThread.run() calls the no-argument OpenVPNService.openvpnStopped() from its finally block whenever its local replacement marker is false. That callback unconditionally enters endVpnService().
- endVpnService() synchronizes only the assignment mProcessThread = null; after leaving the lock it clears shared service state, including mOpenVPNThread, profile-connected state, listeners, and receiver registration. There is no session token or runner-identity check. An old runner's delayed callback can therefore clear state belonging to a newer session.
- forceStopOpenVpnProcess() interrupts the currently stored process thread and waits up to one second while holding mProcessLock, but it does not join() the thread or prove that its finally callback has completed before the new session proceeds. The lock protects the pointer update, not session ownership.
- onDestroy() calls mManagement.stopVPN(true) when mProcessThread != null, without a null guard on mManagement. The normal OpenVPN 2 startup path assigns management before assigning the process thread, but this ordering assumption should be retained or made explicit if startup paths are refactored.

**Correction design required before implementation:** treat each process launch as a distinct session with an immutable owner/generation token. A completion callback must identify its originating runner/session, and service teardown must be conditional on that session still being current. Keep the process Thread and its Runnable target together as one session record under mProcessLock; apply replacement suppression to the old OpenVPNThread before requesting its stop. Do not let a stale callback call the global teardown path. Preserve the OpenVPN 3 interface path with an explicit type-safe branch rather than casting an arbitrary Runnable to OpenVPNThread.

**Management-thread follow-up:** OpenVpnManagementThread.stopVPN(boolean) currently delegates to a static stopOpenVPN() that iterates the global active vector and signals/closes every active management socket. This global behavior is inherited by the current implementation and means an instance-level stop request is not scoped to the receiver object. It should be reviewed together with active-list lifecycle cleanup; changing it without understanding the single management socket path and ancillary FD delivery could break replacement/shutdown behavior.

No runtime code change is made in this pass. The above evidence narrows the race and supplies a safer design boundary; deterministic tests and Android lifecycle validation are still required before a patch.


### First runtime hardening patch — process-start failure and management EOF cleanup (2026-12-12)

Two narrowly scoped defects from the runtime audit have now been corrected on the audit branch.

#### Process termination after failed launch

`OpenVPNThread.stopProcess()` now delegates to a package-private `destroyProcess(Process)` helper that checks for null before calling `destroy()`. This prevents a `ProcessBuilder.start()` IOException from being obscured by a secondary NullPointerException when no child process was created. The helper preserves the existing behavior for a real process and avoids introducing API-level-dependent calls such as `Process.isAlive()`.

A JVM unit test was added under `app/src/test/java/de/blinkt/openvpn/core/OpenVPNThreadStopProcessTest.java` to cover both a null process and a process whose `destroy()` method must be invoked. This tests the exact cleanup seam without starting an OpenVPN executable.

#### Management-thread cleanup

`OpenVpnManagementThread.run()` now removes its exact instance from the synchronized `active` registry in a `finally` block. This covers EOF returns as well as I/O exceptions. Exception classification now uses constant-first string comparisons, so a null IOException message cannot trigger a secondary NullPointerException. The finally block also closes the accepted LocalSocket and listening LocalServerSocket defensively; already-closed sockets are tolerated.

Ancillary file descriptors are deliberately not closed or removed by this cleanup patch. Their ownership and transfer semantics remain with the existing management protocol path; changing that behavior without a dedicated FD-ownership test would be unsafe.

#### Remaining lifecycle issue

The session replacement race is not fixed by these changes. `mOpenVPNThread` is still not assigned, and stale OpenVPN runner completion can still call the service-wide teardown callback. The next patch must introduce session identity and conditional teardown while preserving the reflected OpenVPN 3 path. The new management cleanup also does not change the global semantics of `stopOpenVPN()` iterating all active management instances.

Commits:
- `d0c37c079dc6302013d8a0f36145934af0f63e46` — null-safe process destruction.
- `840a16f03ec16fa5983628db2d6332a902add139` — initial JVM regression test (followed by import cleanup in `8b6f744d6dde969f287b4c3df88e9136f96857ff`).
- `46150c619c1d2d0eca93025eb4c87a879895305c` — guaranteed management-thread cleanup.

These changes have not yet been validated by CI at the time of this report update. They remain isolated to `audit/openvpn-module-wiring`; no PR or merge was created.


### Second runtime hardening patch — OpenVPN 2 runner ownership (2026-12-12)

The classic OpenVPN 2 runner completion path now carries the identity of the exact `OpenVPNThread` instance that finished.

- `OpenVPNService` stores the runner `Runnable` alongside its executing `Thread` before starting it. The runner reference is volatile for safe cross-thread publication and is cleared under `mProcessLock` during teardown.
- `OpenVPNThread.run()` reports completion with `openvpnStopped(this)` instead of the unscoped callback.
- The service queues this completion callback on the same `mCommandHandler` used by start requests. When processed, it checks that the completing runner is still the active runner; stale completions are logged and ignored. Because start and completion work is serialized on this handler, an old runner cannot pass the identity check and then race a new start task before teardown.
- Replacement suppression is now applied only when the old runnable is actually an `OpenVPNThread`. This removes the previous unsafe cast for a non-OpenVPNThread implementation and leaves its own `OpenVPNManagement.stopVPN(true)` contract in control.
- `mNoProcessExitStatus` is now volatile so the replacement marker written by the service thread is visible to the process runner thread before its finally block decides whether to emit a normal disconnect callback.

**Compatibility boundary:** the no-argument `openvpnStopped()` callback remains for the optional reflected OpenVPN 3 implementation, whose source implementation was not present at the inspected path and whose callback ownership could not be verified in this pass. The currently selected production path is OpenVPN 2 (`VpnProfile.doUseOpenVPN3()` returns false). The OpenVPN 3 callback should be converted to an identity-bearing callback before that engine is enabled. The OpenVPN 2 identity guard is not presented as proof of OpenVPN 3 lifecycle safety.

**Tests and validation:** the null-safe process destruction JVM tests were added. The latest full Android CI build that includes all these changes is queued behind the active workflow run; no successful CI result for the final runner-ownership commits is claimed yet. A physical-device test is still required for rapid server replacement, failed process launch, repeated start/stop, and actual TUN continuity.

Commits:
- `109d0c9ba264836865e9428824312ce814285681` — store runner identity, guard stale completion, and avoid unsafe replacement cast.
- `a660643b37b43866caa1019969993192fa3bbaa1` — pass the completing OpenVPN 2 runner identity.
- `1653e72979e18a0a33f3e9008ede8693823bbed7` — publish replacement marker across threads.
- `a3b4e265b6e6c9f9f4a420a0708a38d9d77a6e67` — safely publish active runner identity.

All changes remain on `audit/openvpn-module-wiring`. No PR or merge was created; `main` and `feature/softether-native-engine` remain untouched.


### Management listener cancellation hardening

A further lifecycle review found that the management worker can block in
`LocalServerSocket.accept()` before OpenVPN has connected to its management
interface. Closing only the accepted `mSocket` does not release that worker
because `mSocket` is still null in this state.

The stop path now closes both the accepted management socket (when present)
and the listening `LocalServerSocket`. Closing the listener releases a
pending `accept()`, allowing the worker to reach its `finally` cleanup and
remove itself from the active registry. The existing ownership comment is
preserved: `mServerSocketLocal` is transferred to `LocalServerSocket`, so
the cleanup deliberately does not independently close that wrapper and risk
double-closing the transferred file descriptor.

Validation:
- Change: `148bbc2a6c2af25239c8bea1ae5f8eaa41123fbc`.
- Android CI run `48968442309` was pending at the time of this update.
- Device-level validation is still required to confirm that closing the
  listener interrupts `accept()` on the supported Android API levels.


### Service teardown and VPN permission revocation

A review of the service lifecycle found two additional edge cases:

- `onRevoke()` previously queued `stopVPN(false)` but immediately called
  `endVpnService()` on the caller thread. That could clear runner ownership
  before the management stop ran, and it did not serialize revocation with
  pending start commands. Revocation now performs management stop and service
  teardown together on the command handler, in queue order.
- `onDestroy()` assumed `mManagement` was non-null whenever a process thread
  existed. Startup failures can leave a process runner without a fully
  initialised management object, so teardown now checks the reference before
  stopping it. The management reference is volatile because it is published
  by the command thread and can be read by lifecycle callbacks.

Validation:
- Code change: `7bdc5deab8f03c4d91bd229a581eb6bfa3aee4fa`.
- The preceding listener-cancellation commit passed Android CI run
  `48968480049` (all build-pro steps, unit tests, instrumentation compilation,
  Debug and Release APK assembly succeeded).
- CI for this service-lifecycle change must complete before it is considered
  build-verified. Device-level revocation and rapid-reconnect testing remains
  outstanding.


### Permission-revocation race closure (2026-12-12)

A follow-up trace of `onStartCommand()`, its queued `startOpenVPN()` work, and
`onRevoke()` identified two cases not fully covered by the previous
serialization change:

- A start request queued after the revocation callback could run after the
  cleanup task and create a new session in the same service instance.
- `onRevoke()` captured `mManagement` before posting cleanup. If a start
  already executing on the command thread replaced that field before the
  cleanup task ran, the task could stop the old management object rather than
  the newly-created one.

The service now publishes a volatile `mVpnPermissionRevoked` flag immediately
when `onRevoke()` is entered. `startOpenVPN()` rejects queued/later requests
when the flag is set, and checks it again after old-session replacement but
before creating a new management interface or process. The revocation task
now reads the current `mManagement` on the command thread immediately before
stopping it, so it targets the latest session created by any start that was
already in progress.

Change:
- `ab6270d87fc1c064fae321a63c1071c809746c12` —
  `fix(openvpn): prevent restart after VPN permission revocation`.

Validation boundary:
- Android CI run `48986440927` was queued/in progress immediately after this
  commit; it must complete successfully before this patch is considered
  build-verified.
- No dedicated JVM test currently drives Android's `VpnService.onRevoke()`
  and the command Handler together. The volatile gate and queue ordering are
  source-reviewed; revoke-during-start and post-revoke-start still require
  instrumentation/device coverage.

### Optional OpenVPN 3 implementation inventory

A recursive tree inventory of the exact audit-branch HEAD found no
`OpenVPNThreadv3` source file. The service still contains a reflective lookup
for `de.blinkt.openvpn.core.OpenVPNThreadv3`, but the current production
selection remains OpenVPN 2 (`VpnProfile.doUseOpenVPN3()` returns false).
Therefore the no-argument `openvpnStopped()` compatibility callback is not
evidence of a working or tested OpenVPN 3 engine. Treat OpenVPN 3 as unavailable
and unverified until its implementation is actually supplied, wired, and
covered by lifecycle tests.


### Management shutdown isolation between replacement sessions (2026-12-12)

A deeper review of the management lifecycle found that
`OpenVpnManagementThread.active` was a process-wide static registry and
`stopOpenVPN()` iterated every registered management thread. During a slow
replacement, the previous management thread can still be unwinding while a
new session is being prepared. A stop requested through one management object
could therefore send `SIGINT` to, and close the sockets of, another session.

The registry was unnecessary for the service's ownership model: each
`OpenVpnManagementThread` represents one OpenVPN process and the service
already holds the current management instance. Shutdown is now instance-scoped:
it signals and closes only that object's accepted socket and listener. The
static registry and its add/remove bookkeeping were removed. The socket and
shutdown-state references read across the management and service threads are
now volatile to make the stop/accept hand-off visible.

Change:
- `ee5285c78b4822242503279ff3275e015ddab384` —
  `fix(openvpn): preserve management signal newline` (contains the final
  instance-scoped shutdown implementation and correct management command
  newline framing).

Validation:
- Android CI for the final management isolation commit is pending and must
  pass before this change is build-verified.
- Runtime replacement under delayed process shutdown still needs device or
  instrumentation validation. In particular, test that stopping session A
  cannot interrupt session B while A's management thread is still exiting.


### Management listener bind failure and interruption handling (2026-12-12)

Review of `openManagementInterface()` found two startup failure-path defects:
- After all bind attempts failed, the method still tried to construct a
  `LocalServerSocket` from the unbound local socket's descriptor.
- An interrupted retry sleep was silently ignored, allowing startup retries
  to continue despite cancellation.

The method now stops after the final bind failure, restores the thread's
interrupted status and aborts when interrupted, and closes the local socket
when descriptor ownership has not transferred. It explicitly checks
`isBound()` before constructing the server socket. Once construction
succeeds, the descriptor remains owned by `LocalServerSocket` and the
cleanup helper is not used on that success path.

Changes:
- `364d4c21607fec4a665f88547fd5733c2ac40e74` — remove stale global
  management registry references left after instance-scoped shutdown.
- `c81de47f56550e73eb801b99579ce8e865aa80bc` — handle management socket
  bind failures and interruption.

Validation:
- CI run 1529 passed unit tests, Split-routing/SoftEther unit tests,
  Android instrumentation-test compilation, and Debug APK assembly. At the
  time of this report update, Release packaging was still running.
- CI run 1530 for the bind-failure/interruption change is pending; this
  change is not yet build-verified.
- Device validation is still required for bind contention, cancellation
  during retry sleep, listener accept cancellation, and replacement-session
  isolation.


### Orbot callback dispatch and shutdown lifecycle hardening (2026-12-12)

A focused review of the Orbot integration found three related callback-lifecycle hazards:

- OrbotHelper iterated its mutable HashSet<StatusCallback> while callbacks were allowed to unregister themselves. The OpenVPN onOrbotReady() callback does exactly that, which can invalidate the iterator and raise ConcurrentModificationException during Orbot's ready broadcast. Dispatch now uses a synchronized snapshot, so self-removal and concurrent registration/removal do not mutate the active iteration.
- Both the Orbot-ready callback and the timeout runnable could attempt to remove the same callback. The old removal method unregistered the receiver whenever the set was empty, even if the callback had already been removed. Removal now unregisters only when that call actually removed the final callback, and clears the stored application context at that point.
- Stopping a management session did not cancel its delayed Orbot timeout or pending hold runnable, and the timeout/ready callback could still try to send a proxy command after shutdown. The stop path now marks the instance as shutting down first, removes both handler callbacks, unregisters its Orbot callback, and then closes only its own management sockets. Late timeout and ready callbacks remove themselves but do not send commands once shutdown has begun.

Changes:
- 2b5634b73b0695ac837ca3c9eda60619d7a03715 — cancel Orbot/handler callbacks during management shutdown.
- 023f942658d6c075fdc717241265fbd392053d27 — snapshot Orbot callbacks and make removal idempotent.
- 1c993d0baac985491f8607c99f3904c097e7c5d3 — ignore late Orbot callbacks after shutdown.

Validation boundary:
- The previous CI run for commit 3fa157b passed completely, including unit tests and Debug/Release APK assembly.
- The three changes above have triggered a newer CI run; its result must be checked before treating them as build-verified.
- Android instrumentation/device validation is still required for Orbot-ready broadcast dispatch, simultaneous timeout-vs-ready removal, session stop while waiting for Orbot, and replacement while an old callback is pending.


### Orbot singleton publication and delayed hold-release guard (2026-12-12)

The Orbot lifecycle pass was extended to cover concurrent first use and queued hold-release work:

- OrbotHelper.get() now synchronizes singleton initialization. The helper can be reached from management/session threads as well as the main-thread broadcast callback; the previous unsynchronized lazy initialization could theoretically create multiple helper instances and register duplicate receivers during concurrent first use.
- The delayed HOLD-release runnable and releaseHoldCmd() now check the management instance shutdown flag. Removing a Handler callback cannot stop one that has already begun executing; the explicit guard prevents a late hold release from sleeping or attempting management commands after shutdown.

Changes:
- 9c0fe98a6a28c865d99bbf20a223c72e25909960 — synchronize Orbot helper singleton access.
- 264f3ac303b4518dc5229ff3f54649420bcffab5 — prevent delayed hold release after shutdown.

Validation: CI for these follow-up changes is pending. Device/instrumentation checks remain required for concurrent helper initialization and stop-vs-HOLD callback races.


### Management ancillary file-descriptor ownership (2026-12-12)

The management socket receives file descriptors through Android LocalSocket ancillary data (SCM_RIGHTS). The reader queues them in mFDList and consumes one when OpenVPN emits PROTECTFD. A review found that descriptors still queued when the management stream ended were not explicitly closed. In addition, protectFileDescriptor() closed the descriptor only on the successful reflection/protect path; if obtaining the integer descriptor failed, the received descriptor could leak.

The management reader now drains and closes every unconsumed descriptor in its finally block. protectFileDescriptor() now closes its owned descriptor in a finally block, regardless of whether reflection or VpnService.protect() succeeds. The existing queue ownership remains confined to the management reader thread.

Change:
- dac8da4f9f541ebc8cd6f8cb8c0a79854d13276a — close unconsumed management file descriptors.

Validation: CI has been triggered for this change. Runtime validation should include normal PROTECTFD handling, descriptor-protection failure, peer disconnect with queued ancillary descriptors, and management shutdown with pending descriptors. These require Android instrumentation/device coverage; no device result is claimed here.


### Partial-session cleanup when config streaming fails (2026-12-12)

The OpenVPN 2 process and management listener are started before the generated profile is streamed to the process stdin. The IOException/ExecutionException/InterruptedException path previously called endVpnService() directly. That method clears service references and listeners but does not itself destroy the just-started native process or stop its management listener. A failed or interrupted config write could therefore leave a process waiting for stdin and a management thread blocked in accept/read after the service had discarded its references.

The failure path now explicitly destroys the partially started OpenVPNThread process and stops the associated management instance before calling endVpnService(). This is limited to the failure path after the new runner has been created; normal replacement and completion identity checks remain unchanged.

Change:
- 2732ac47eb99dd05ebb6a50f4067ceaf3050fdd3 — stop partial session when config streaming fails.

Validation: CI is pending for this change. Add/execute a deterministic failure-injection test for profile config streaming (IOException, failed Future, and interruption) and verify process termination plus management listener release on an Android device or instrumentation environment.


The ancillary-descriptor cleanup was additionally hardened so RuntimeException failures from descriptor lookup or VpnService.protect() are logged and contained while the finally block still closes the received descriptor. This avoids an unexpected runtime exception terminating the management reader and bypassing normal socket-loop cleanup.

Follow-up change:
- 1e6d45202cc1e24c1805ea43c2b6eef04aef8c43 — contain runtime failures during fd protection.


### Non-blocking management HOLD rate limiting (2026-12-12)

The management Handler is constructed with OpenVPNService.getMainLooper(). The previous releaseHoldCmd() applied its 3-second rate-limit delay with Thread.sleep(), so a HOLD release triggered from the Handler could block Android's main/UI thread. The delay is now represented by a dedicated cancellable Handler runnable. Management commands are sent after the deferred interval without sleeping; shutdown and SIGUSR1 paths cancel the deferred callback, and the callback itself checks the session shutdown flag.

Changes:
- 944dd83399e96d5279ee5ab85ba95344b4040302 — defer rate-limited HOLD release without blocking main thread.
- 3334fe52c49fe134705135c3d7591670d178bf48 — preserve exact management command newline framing after the refactor.

Validation: CI is pending. Runtime checks should verify the UI remains responsive during repeated HOLD releases, the 3-second deferral preserves expected reconnect behaviour, and stop/SIGUSR1 cancels deferred writes.


### Management command serialization and cross-thread state visibility (2026-12-12)

The management reader thread processes OpenVPN events while Android service, network, and pause callbacks can issue management commands from other threads. The command writer previously had no serialization, allowing concurrent command writes to share the same LocalSocket output stream. managmentCommand() is now synchronized and writes each complete command through one captured OutputStream using explicit UTF-8 encoding. The pause callback, last pause reason, and HOLD-waiting flag are also volatile because they are written and read across the management and Android callback threads.

Change:
- 9fcb9d0603fd3e3816cd7aaa9a5ae34782476c39 — serialize management writes and publish shared state.

Validation: CI is pending. Device stress validation should issue concurrent network-change, pause/resume, challenge-response, and stop commands while management events are arriving, checking that commands remain line-framed and no stale HOLD state is observed.


### Malformed management-line containment (2026-12-12)

The management parser handles native-process lines that feed several parsers with assumptions about delimiters and numeric fields (for example LOG, HOLD, and PROXY). An unexpected or truncated line could raise an unchecked parsing exception and terminate the management reader, bypassing its normal EOF/socket cleanup path. processInput() now isolates each complete line with a RuntimeException boundary, logs the failure without echoing the raw command (which could contain password material), and continues processing subsequent lines. Socket EOF and I/O failures still use the existing outer cleanup path.

Change:
- 4e01f78ab53f03db3169fb387b41a4e1fc7be46e — contain malformed management command failures.

Validation: CI is pending. Add parser tests for truncated LOG/HOLD/PROXY messages, invalid numeric fields, and a malformed line followed by a valid command; verify no credential-bearing raw line is written to logs.


A follow-up review preserved the prior HOLD semantics: signalusr1() cancels the original retry timer but does not cancel a rate-limited HOLD release already deferred by releaseHoldCmd(). Only session shutdown cancels that deferred release. This avoids leaving OpenVPN in HOLD when a signal arrives during the non-blocking delay.

Follow-up change:
- 5c59d9c47f7223d0d0c2e1b355857595d8825c6d — preserve deferred HOLD release across signal handling.


### Atomic TUN descriptor handoff and failed-startup Future handling (2026-12-12)

A further management-channel review found that LocalSocket ancillary descriptors are
attached to the next socket write. The previous TUN handoff configured the descriptor
and then called the shared management writer without holding one lock across both
operations. A concurrent management command could therefore consume the pending
descriptor instead of the intended OPENTUN response. The handoff is now serialized
on the management instance for the complete descriptor-attach/write/reset sequence.
Its cleanup path clears the one-shot ancillary descriptor and closes the
ParcelFileDescriptor even when descriptor setup or the write fails.

The same review found that OpenVPNThread cancels its stdin FutureTask when process
startup fails. FutureTask.get() then throws CancellationException, which was not in
OpenVPNService's checked startup-failure catch list. The stdin accessor now translates
that cancellation into ExecutionException so the existing partial-session cleanup
path stops the management listener/process and ends the failed start normally. A unit
test covers the cancelled-future translation.

Changes:
- 6f8fc92793ac6776911a79a6d30f3ebde643a0a8 — serialize TUN descriptor handoff,
  always reset ancillary-send state, close the TUN descriptor on failure, and
  suppress raw management-line logging.
- This commit — translate cancelled OpenVPN stdin futures and test the failure
  mapping.

Validation boundary:
- Android CI for the TUN handoff commit is queued behind an earlier workflow run
  whose Unit tests step is still in progress. The FutureTask regression test is
  included in this commit and has not yet run in CI.
- Device validation remains required for a real OPENTUN handoff, concurrent
  management command traffic, descriptor cleanup after socket write failure, and
  an induced OpenVPN executable startup failure.


### OpenVPN process-log flag parsing (2026-12-12)

The OpenVPN process stdout parser used a capturing group repeated around a
single hexadecimal digit: `([0-9a-f])+`. In Java regex matching, the group
retains only the final capture, so parsing the flags field silently discarded
all preceding nibbles. That could suppress fatal/warning/debug flag handling
and misclassify process log messages. The timestamp separator was also an
unescaped wildcard. The pattern now captures the complete hexadecimal field
and requires the literal decimal point. A unit test verifies the complete
`18000002` flags value and rejects a malformed timestamp separator.

Change:
- This commit — correct OpenVPN stdout log pattern and add regression coverage.

Validation:
- Regression test is committed but awaits the queued Android CI run. The
  parser test validates Java regex behaviour; actual process-log integration
  still needs a runtime log capture from an OpenVPN 2 process.


The process-log flag parser was also hardened for the full unsigned 32-bit
hexadecimal range. The flags field is now parsed as a long before applying the
low-bit verbosity and severity masks, avoiding signed-int overflow when the
high bit is set. Uppercase hexadecimal output is accepted as well. Regression
coverage uses the high-bit value `F8000002`.


### Management command log redaction (2026-12-12)

OpenVPN management command echoes are intentionally assigned verbosity level 4,
but the message text was still retained in the in-app log buffer and log file.
A command echo can contain credentials or challenge responses. The process
stdout parser and management LOG-event parser now replace every
`MANAGEMENT: CMD` payload with a fixed redacted marker before it reaches
VpnStatus, optional logcat mirroring, minidump output, or log-file persistence.
Other diagnostic log messages are unchanged. A regression test verifies that a
password-bearing command echo is redacted and ordinary TLS diagnostics survive.

Change:
- This commit — redact management command payloads in both OpenVPN 2 log paths.


### Final management shutdown, HOLD concurrency, and Orbot callback guards (2026-12-12)

A final lifecycle pass added a command-dispatch guard so buffered management
events are ignored once a session enters shutdown. This prevents late NEED-OK
events from opening a new TUN descriptor and late PROXY events from registering
new Orbot callbacks after the session has stopped. The pending ancillary
descriptors remain owned by the reader and are closed by its existing finally
cleanup.

HOLD release scheduling and the actual release operation now synchronize on the
management instance so concurrent network/service callbacks cannot race the
five-second rate-limit timestamp or schedule duplicate immediate releases.
Orbot status handling tolerates a broadcast with no extras, and the start/status
broadcast becomes a no-op if a concurrent final callback removal has cleared the
application context.

Management command redaction now also covers malformed/unstructured process
stdout lines that fall back to the generic `P:` log path, not only well-formed
timestamped lines and management LOG events. Regression coverage includes a
prefixed command echo.

Change:
- This commit — ignore buffered commands after shutdown, serialize HOLD release
  state, guard Orbot context/extras races, and redact command echoes in fallback
  stdout logging.


### DeviceStateReceiver cross-thread state and screen-off traffic window (2026-12-12)

The OpenVPN management reader dispatches byte-count callbacks on its own thread,
while screen/network broadcasts are delivered on the main thread. DeviceStateReceiver
shared its screen/network/pause state without cross-thread visibility guarantees and
mutated a LinkedList traffic window from both callback paths. This could produce
stale pause decisions or concurrent list access during screen-off traffic monitoring.

The three connection-state fields are now volatile. A dedicated lock protects the
screen transition and the sliding traffic-window list; the pause command is sent
after releasing that lock so management I/O is not performed while holding the
traffic-data monitor. The pruning loop also explicitly handles an empty window.

Validation boundary: the source change awaits Android CI. Runtime verification is
still required for screen-off traffic threshold behavior, simultaneous network loss,
screen-on resume, and rapid screen/network transitions.


### CI correction and final lifecycle pass (2026-12-12)

The first CI compile attempt for the TUN descriptor handoff found that
`LocalSocket.setFileDescriptorsForSend()` does not declare `IOException` in the
Android API used by this project. The checked-exception alternatives were
removed from those two catch clauses in commit
`330bc3003869946e054e7c77d7b26e330561a81b`. The failed run is retained as a
real compile failure, not classified as an environment issue. A subsequent
workflow for the corrected branch head is required before the TUN handoff and
follow-up changes can be marked build-verified.

The latest source pass also adds shutdown command-dispatch guards, serializes
HOLD release state, hardens Orbot callback context/extras handling, redacts
management command echoes even on the generic process-log fallback path, and
synchronizes DeviceStateReceiver's cross-thread traffic window. The screen-off
pause command is posted to the main looper and re-checks state so it cannot
overtake a screen-on resume. All these changes await the final queued CI run;
Android device validation remains outstanding.
