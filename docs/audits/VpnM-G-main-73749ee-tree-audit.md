# VpnM-G main vs VpnM main / integration branch audit

Audit date: 2026-12-26 (UTC)
Scope: read-only source repository comparison and destination integration-branch comparison.
No source-repository writes were performed.

## Refs inspected

| Repository / ref | Commit |
|---|---|
| `morteza-taheri/VpnM-G:main` | `73749ee4dec1082b35b08348ddb5c1bee43a02dd` |
| `morteza-taheri/VpnM:main` | `30bd7c798ecf2a3606bc6ff29888da8761e09be5` |
| `morteza-taheri/VpnM:feature/ui-visual-refresh-test` | `f5d27962296af77eaa7272ded43fabb7f51c8a77` |

The source main head is commit `73749ee` (TLS certificate verification default change). Its parent is `fadc041`. The destination integration branch head is `f5d2796`. Destination main was inspected only as a reference and was not modified.

## Method and limits

The repositories were compared by recursively enumerating their Git trees at the exact refs above, comparing blob SHA values for every common path, and inspecting the source main commit history and commit diffs. The cross-repository compare endpoint was not available through the GitHub connection, so this is a tree/blob and per-commit audit, not a GitHub-generated cross-repository merge diff. Tree responses were not truncated.

This first audit pass establishes the complete path/hash inventory and identifies high-risk semantic divergences. It does **not** claim that all 93 differing common files have received a full line-by-line semantic review. Those files are classified below for follow-up review before any import.

## Tree inventory

| Metric | Count |
|---|---:|
| Source files at `VpnM-G/main` | 1,170 |
| Destination files at `VpnM/feature/ui-visual-refresh-test` | 1,120 |
| Destination files at `VpnM/main` | 1,109 |
| Paths present in both source and integration branch | 1,119 |
| Common paths with identical blob SHA | 1,026 |
| Common paths with different blob SHA | 93 |
| Source-only paths (not present in integration branch) | 51 |
| Integration-branch-only paths | 1 |

The 93 differing common paths are distributed as follows:

| Top-level area | Differing common paths |
|---|---:|
| `.github` | 1 |
| `SoftEtherClient` | 11 |
| `app` | 30 |
| `settings.gradle` | 1 |
| `sstpClient` | 2 |
| `vpnLib` | 48 |
| **Total** | **93** |

The 51 source-only paths are distributed as follows:

| Area | Paths | Initial disposition |
|---|---:|---|
| `.vite/deps` | 2 | Do not import; generated Vite cache/metadata |
| `SoftEtherClient/src` | 8 | Review individually; runtime telemetry, settings UI/test and ABI-specific native libraries |
| `app/src` | 1 | Review and likely integrate SoftEther settings section after dependency audit |
| `public/assets` | 1 | Screenshot/evidence asset; not runtime code |
| `vpnLib/src` | 39 | Do not bulk-copy; includes non-ARM64 native libraries and OpenVPN resources/classes whose compatibility must be checked |
| **Total** | **51** | |

The single destination-only path is `docs/audits/VpnM-G-fadc041-review.md`; retain it.

## Source main history reviewed

The source main history contains 19 commits in the fetched history. Their subjects and changed-path counts:

| Source commit | Subject | Changed paths |
|---|---|---:|
| `73749ee4` | feat(vpn): enable server certificate verification by default | 20 |
| `fadc0418` | feat(softether): add advanced connection settings and options | 13 |
| `3e0f9e69` | feat: optimize SoftEther performance and add runtime telemetry | 20 |
| `1d32bf05` | fix(sstp): rename notification title string resource to prevent conflicts | 4 |
| `2a207b3a` | refactor(ui): update app icons and vector drawables | 37 |
| `f51ab066` | refactor(ui): update NavigationBar styling and window insets | 4 |
| `9b96d041` | feat(vpn): track connection duration and remove active RTT sorting | 12 |
| `70e8135d` | fix(vpngate): improve thread safety and network resource cleanup | 13 |
| `99cb39f6` | feat(repository): add emergency tunnel routing and URL normalization support | 5 |
| `97d33ae9` | test: implement listAll in EmergencyDefaultSeedTest double | 1 |
| `39473c09` | feat(client): integrate official SoftEtherVPN 5.2.5192 JNI bridge | 17 |
| `b8ca7932` | feat(vpnLib): expand OpenVPN library implementation | 93 |
| `b5b87888` | refactor: streamline build configurations and native library loading | 22 |
| `f3218056` | refactor(ui): update compose components and layouts across screens | 9 |
| `b67f6b7b` | refactor(ui): support responsive layout metrics across UI screens | 13 |
| `7f77e157` | fix(connection): improve domain and IP resolution logic | 17 |
| `02ad8d5e` | feat(ci): add CI/CD workflows and project documentation | 300 |
| `bb48de0e` | feat: rewrite VpnM Android app as a React and TypeScript web client | 33 |
| `31afdb70` | Initial commit | 1 |

Note: changed-path counts are per commit and overlap across commits; they must not be summed as unique files.

## High-priority findings

### 1. SoftEther is not safe to replace wholesale

The destination has a materially different SoftEther native/build architecture:

- Destination CMake builds a `softether_legacy` target and its JNI loader explicitly falls back to `softether_legacy`; source CMake builds `softether`.
- Source and destination differ in `CMakeLists.txt`, `SoftEtherClient/build.gradle`, `SoftEtherClient.kt`, `ConnectionController.kt`, `OfficialSoftEtherEngine.kt`, `ConnectionConfig.kt`, `DuplexModeSelector.kt`, `TunTerminal.kt`, `SoftEtherVpnService.kt`, `SeConfig.kt`, and engine tests.
- Destination contains its own fingerprint/TOFU verification path and lifecycle/ownership work. These must be preserved and reconciled, not overwritten by source files.
- Source-only items include `SoftEtherRuntimeTelemetry.kt`, `SoftEtherSettingsSection.kt`, `SoftEtherSpeedTuningTest.kt`, plus six ABI-specific shared libraries for armeabi-v7a and x86_64. The latter must not be added to the ARM64-only phone APK without a deliberate ABI/size decision.
- The source performance commit changes release optimization from `-O2` to `-O3`, changes defaults to 16 connections and disables half-connection by default. These are performance hypotheses, not automatically safe defaults for all devices or servers.
- Source advanced settings include compression, NAT traversal, routing tracking, randomized MAC, keep-alive and additional connection interval. Each setting needs end-to-end tracing from preference to ConnectionConfig to native CFG/runtime behavior. In particular, a displayed keep-alive interval is not proof that native keep-alive packets are actually sent at that cadence.

**Disposition:** selective semantic port only. Preserve destination native target names, JNI loading, fingerprint/TOFU, lifecycle ownership, and existing routing protections. Validate each advanced option before exposing it as functional.

### 2. TLS certificate verification

The secure default is already present in the destination integration branch: source and destination `SeConfig.kt` have the same certificate-verification default/parser behavior in the compared file (the visible differences are the source's 16-connection/half-connection defaults versus the destination's conservative 1/half-connection defaults). The destination also has the preference/UI propagation and explicit warning work from the earlier selective integration.

**Disposition:** do not re-import source TLS files wholesale. Keep verification ON by default and retain the destination's explicit opt-out warning and TOFU/fingerprint handling. Re-test self-signed VPN Gate endpoints and confirm the trust decision occurs before TUN installation.

### 3. SSTP

The source has later SSTP notification-title resource changes and a changed SSTP manifest/preference constants file. The destination already contains the selectively imported SSTP settings implementation and tests, but two common SSTP paths differ and the latest source's resource rename needs a collision check.

**Disposition:** review the two changed common paths and notification string rename; merge only the non-conflicting resource correction. Do not replace destination lifecycle or server-identity handling.

### 4. OpenVPN vpnLib

48 common paths differ, and 39 source-only paths are under `vpnLib/src`. Source commit `b8ca7932` expands the OpenVPN module across 93 paths, while destination has its own modified OpenVPN service/profile/runtime code. Source-only items include `GlobalPreferences.java`, `LollipopDeviceStateListener.java`, `StatusListener.java`, legacy drawables/resources, and `libosslutil.so` for armeabi-v7a/x86/x86_64. The ARM64 native library paths are not among the source-only items.

**Disposition:** do not bulk-copy vpnLib. First map source classes/resources to destination call sites and current OpenVPN service/profile behavior; preserve destination-specific domain/IP, routing, lifecycle, and Auto Mode integration. For the user's ARM64 test build, do not add other ABI binaries unless explicitly needed.

### 5. Auto Mode and server-source logic

The source contains changes to `AutoModeController.kt`, `AutoModeHistory.kt`, `AutoModeNotifier.kt`, `TunnelStateWatcher.kt`, `AutoModeModuleLogTap.kt`, `HttpFetcher.kt`, `RedirectPolicy.kt`, `SourceIdentity.kt`, `EmergencyCsvParser.kt`, `ServerListUpdates.kt`, and `GlobalVpnTracker.kt`. Several of these differ substantially from destination, including the watcher and source update pipeline.

The source commit `7f77e157` specifically claims to improve domain/IP resolution, respect the "use domain to connect" setting, prevent stale IP overrides, bootstrap emergency server data on startup, and add log-level classification. Source commit `70e8135d` claims thread-safety and network-resource cleanup improvements.

**Disposition:** high priority for detailed semantic review, but not a wholesale import. Compare against the established Auto Mode requirements: persisted reconnect count, independent per-attempt timeout, session-scoped exclusions, explicit fresh-start clearing, module-reported state, verified tunnel success, and continuation policy. Preserve custom DNS and the destination's existing connection ownership/cleanup protections.

### 6. UI, build and CI

Source includes responsive layout, Compose component, icon, navigation inset, Gradle and CI workflow changes. The source's UI commits also touch application startup and OpenVPN global preferences. These changes may be useful but are not automatically required for protocol correctness.

**Disposition:** review UI changes separately from protocol behavior. Do not replace destination Gradle, manifest, CI, signing, flavor or version settings wholesale. Preserve the APK size limit (16 MB) and the mandatory monotonically increasing versionCode rule for every installable build.

## File-level divergence index (93 common paths)

All paths below have different blob hashes between source main and destination integration branch; each requires semantic review or a documented intentional-retain decision.

### SoftEtherClient (11)
- `SoftEtherClient/build.gradle`
- `SoftEtherClient/src/main/cpp/CMakeLists.txt`
- `SoftEtherClient/src/main/java/org/softether/android/SeConfig.kt`
- `SoftEtherClient/src/main/java/vn/unlimit/softether/SoftEtherVpnService.kt`
- `SoftEtherClient/src/main/java/vn/unlimit/softether/client/SoftEtherClient.kt`
- `SoftEtherClient/src/main/java/vn/unlimit/softether/controller/ConnectionController.kt`
- `SoftEtherClient/src/main/java/vn/unlimit/softether/controller/DuplexModeSelector.kt`
- `SoftEtherClient/src/main/java/vn/unlimit/softether/controller/OfficialSoftEtherEngine.kt`
- `SoftEtherClient/src/main/java/vn/unlimit/softether/model/ConnectionConfig.kt`
- `SoftEtherClient/src/main/java/vn/unlimit/softether/terminal/TunTerminal.kt`
- `SoftEtherClient/src/test/java/vn/unlimit/softether/controller/OfficialSoftEtherEngineTest.kt`

### app (30)
- `app/build.gradle`
- `app/src/main/AndroidManifest.xml`
- `app/src/main/java/vn/unlimit/vpngate/App.kt`
- `app/src/main/java/vn/unlimit/vpngate/activities/DetailActivity.kt`
- `app/src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt`
- `app/src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt`
- `app/src/main/java/vn/unlimit/vpngate/automode/AutoModeHistory.kt`
- `app/src/main/java/vn/unlimit/vpngate/automode/AutoModeModuleLogTap.kt`
- `app/src/main/java/vn/unlimit/vpngate/automode/AutoModeNotifier.kt`
- `app/src/main/java/vn/unlimit/vpngate/automode/TunnelStateWatcher.kt`
- `app/src/main/java/vn/unlimit/vpngate/data/remote/HttpFetcher.kt`
- `app/src/main/java/vn/unlimit/vpngate/data/remote/RedirectPolicy.kt`
- `app/src/main/java/vn/unlimit/vpngate/data/remote/SourceIdentity.kt`
- `app/src/main/java/vn/unlimit/vpngate/parser/EmergencyCsvParser.kt`
- `app/src/main/java/vn/unlimit/vpngate/repository/ServerListUpdates.kt`
- `app/src/main/java/vn/unlimit/vpngate/state/GlobalVpnTracker.kt`
- `app/src/main/java/vn/unlimit/vpngate/ui/AppRoot.kt`
- `app/src/main/java/vn/unlimit/vpngate/ui/screens/automode/AutoModeScreen.kt`
- `app/src/main/java/vn/unlimit/vpngate/ui/screens/settings/SettingsScreen.kt`
- `app/src/main/java/vn/unlimit/vpngate/ui/screens/status/StatusScreen.kt`
- `app/src/main/java/vn/unlimit/vpngate/ui/screens/status/StatusViewModel.kt`
- `app/src/main/java/vn/unlimit/vpngate/update/AppUpdateChecker.kt`
- `app/src/main/java/vn/unlimit/vpngate/utils/DataUtil.kt`
- `app/src/main/res/values-fa/strings.xml`
- `app/src/main/res/values-vi/strings.xml`
- `app/src/main/res/values/strings.xml`
- `app/src/test/java/vn/unlimit/vpngate/SoftEtherMaxConnectionsTest.kt`
- `app/src/test/java/vn/unlimit/vpngate/db/EmergencyDefaultSeedTest.kt`
- `app/src/test/java/vn/unlimit/vpngate/repository/EmergencyTunnelFirstRoutingTest.kt`
- `app/src/test/java/vn/unlimit/vpngate/ui/screens/home/ServerListSearchStateTest.kt`

### Build / CI / SSTP (4)
- `.github/workflows/android-ci.yml`
- `settings.gradle`
- `sstpClient/src/main/AndroidManifest.xml`
- `sstpClient/src/main/java/kittoku/osc/preference/constant.kt`

### vpnLib (48)
- `vpnLib/build.gradle`
- `vpnLib/src/main/AndroidManifest.xml`
- `vpnLib/src/main/aidl/de/blinkt/openvpn/api/ExternalCertificateProvider.aidl`
- `vpnLib/src/main/aidl/de/blinkt/openvpn/api/IOpenVPNAPIService.aidl`
- `vpnLib/src/main/aidl/de/blinkt/openvpn/core/IOpenVPNServiceInternal.aidl`
- `vpnLib/src/main/aidl/de/blinkt/openvpn/core/IServiceStatus.aidl`
- `vpnLib/src/main/assets/pie_openvpn.arm64-v8a`
- `vpnLib/src/main/assets/pie_openvpn.armeabi-v7a`
- `vpnLib/src/main/assets/pie_openvpn.x86`
- `vpnLib/src/main/assets/pie_openvpn.x86_64`
- `vpnLib/src/main/java/de/blinkt/openvpn/LaunchVPN.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/VpnProfile.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/api/ExternalAppDatabase.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/AppCustomControl.kt`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/CIDRIP.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/ConfigParser.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/DeviceStateReceiver.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/LogFileHandler.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/LogItem.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/NativeUtils.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/NetworkSpace.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/NetworkUtils.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVPNService.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVPNStatusService.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVPNThread.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVpnManagementThread.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/OrbotHelper.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/PasswordCache.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/ProfileManager.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/TrafficHistory.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/VPNLaunchHelper.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/VpnStatus.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/X509Utils.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/keepVPNAlive.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/utils/PropertiesService.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/utils/TotalTraffic.java`
- `vpnLib/src/main/jniLibs/armeabi-v7a/libopenvpn.so`
- `vpnLib/src/main/jniLibs/armeabi-v7a/libovpnutil.so`
- `vpnLib/src/main/jniLibs/x86/libopenvpn.so`
- `vpnLib/src/main/jniLibs/x86/libovpnutil.so`
- `vpnLib/src/main/jniLibs/x86_64/libopenvpn.so`
- `vpnLib/src/main/jniLibs/x86_64/libovpnutil.so`
- `vpnLib/src/main/res/layout/userpass.xml`
- `vpnLib/src/main/res/values/attrs.xml`
- `vpnLib/src/main/res/values/plurals.xml`
- `vpnLib/src/main/res/values/refs.xml`
- `vpnLib/src/main/res/values/strings.xml`
- `vpnLib/src/main/res/values/untranslatable.xml`

## Source-only path disposition

Do not import the following as runtime source without a specific need:

- `.vite/deps/_metadata.json`, `.vite/deps/package.json`: generated web build cache.
- `public/assets/aistudio/Screenshot_2026-12-26-12-55-40-837_vn.unlimit.vpngatepro_b0457cc7.jpg`: screenshot/evidence only.
- `SoftEtherClient/src/main/jniLibs/armeabi-v7a/libcedar.so`, `.../libmayaqua.so`, `.../libsoftether.so`, and corresponding `x86_64` libraries: non-ARM64 ABI payloads; exclude from ARM64-only test APK unless an explicit multi-ABI build is required.
- `vpnLib/src/main/jniLibs/armeabi-v7a/libosslutil.so`, `.../x86/libosslutil.so`, `.../x86_64/libosslutil.so`: non-ARM64 ABI payloads; do not add to the phone-specific build.

Review as potential imports, after call-site/dependency tracing:
- `SoftEtherClient/src/main/java/vn/unlimit/softether/SoftEtherRuntimeTelemetry.kt`
- `SoftEtherClient/src/test/java/vn/unlimit/softether/controller/SoftEtherSpeedTuningTest.kt`
- `app/src/main/java/vn/unlimit/vpngate/ui/screens/settings/SoftEtherSettingsSection.kt`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/GlobalPreferences.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/LollipopDeviceStateListener.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/StatusListener.java`
- Remaining `vpnLib/src/main/res` resources: determine whether destination code still references them before adding.

## Current transfer decision

No new source implementation was copied during this audit pass. This is intentional: the largest diffs are architectural (SoftEther native target/engine, OpenVPN service/library, Auto Mode lifecycle and server-source pipeline). Blind replacement could remove destination-specific security, connection ownership, or protocol fixes.

Next implementation order:
1. Complete semantic review of the 11 SoftEther common-file divergences and missing settings/telemetry component; integrate only compatible pieces while preserving TLS verification and fingerprint/TOFU.
2. Review the SSTP notification resource rename and preference constants against the already imported SSTP settings.
3. Review Auto Mode and server-source diffs against the user's persisted timeout/retry/exclusion/success-verification requirements.
4. Review OpenVPN vpnLib source changes against destination-specific profile/domain handling and service lifecycle; avoid importing unused ABI payloads.
5. Review UI/Gradle/CI changes separately.
6. Run unit tests/build only after code changes. Before any installable APK, read the current destination versionCode and increment it uniquely; keep APK at or below 16 MB and record versionName, versionCode, branch, commit and SHA-256.

## Protected refs and explicit non-actions

- `VpnM-G/main` was read only; no source branch, file, tag or commit was changed.
- `VpnM/main` was not changed.
- All future integration changes remain restricted to `VpnM/feature/ui-visual-refresh-test` until physical testing and the user's explicit merge approval.
- No installable APK was built in this audit pass.


## Phase 2 — SoftEther semantic review and selective integration (2026-12-26)

A deeper review was completed for the SoftEther-related source changes in commits `3e0f9e69`, `fadc0418`, and the earlier official-engine integration commit `39473c09`. The compatible tuning controls were selectively ported to the destination integration branch. The source repository and destination `main` remain unchanged.

### Verified architectural decisions

1. **Keep the destination CMake target name `softether_legacy`.** Source commit `3e0f9e69` changes this target back to `softether`, while source commit `39473c09` also adds the official SoftEther 5.2 JNI libraries under `jniLibs/<abi>/libsoftether.so`. The destination's two-engine layout is deliberate: the old VpnM JNI backend loads `softether_legacy`, while `SeNative` loads the official `mayaqua`, `cedar`, and `softether` libraries. Do not import the source CMake rename; it risks a same-name collision between the legacy CMake output and the official prebuilt library.
2. **Preserve the destination's `DuplexModeSelector`.** Source removes the network-quality gate and lowers the automatic full-duplex hardware threshold to 2 cores / 2 GB. Destination keeps its network-aware gate and 4-core / 4-GB threshold. The user's Redmi Note 11 meets the destination hardware threshold, but weak cellular-link behavior still warrants keeping the destination gate until measured.
3. **Keep fresh-install max connections at 8.** Source raises it to 16. Destination's documented 8-connection baseline is retained; 16/24/32 remain selectable for controlled throughput testing.
4. **Keep current UDP acceleration behavior as the default.** Source defaults to `AUTO`, which requests acceleration even on TCP-only endpoints. Destination now exposes `AUTO`, `ONLY_ADVERTISED_UDP`, and `OFF`, but defaults to `ONLY_ADVERTISED_UDP` to preserve the previous behavior until explicit user selection.
5. **Do not import the source's per-packet TUN flush removal yet.** This may reduce overhead, but it needs an actual device throughput/latency comparison and regression test before changing the destination data path.
6. **Do not claim native keep-alive packet cadence is user-controlled.** The current controller's `startKeepalive` loop updates the local `KeepAliveManager` and documents that packet keepalive is handled by the native layer. The settings description was corrected to say this is a local liveness-monitor interval and does not guarantee NAT keep-alive packets.
7. **TLS validation remains secure by default.** The new tuning mapper always copies the explicit `checkServerCert` preference into `SeConfig`; it does not silently disable validation. Endpoint fingerprint/TOFU checks and the destination's native lifecycle/ownership code remain intact.

### Selectively integrated files

| Destination path | Change |
|---|---|
| `SoftEtherClient/src/main/java/vn/unlimit/softether/model/ConnectionConfig.kt` | Added UDP policy, compression, NAT traversal, routing-tracking, random-MAC and additional-connection-interval fields; Parcelable read/write updated in matching order. Fresh defaults remain 8 connections, MTU 1400, advertised-UDP-only, TLS verification ON. |
| `SoftEtherClient/src/main/java/vn/unlimit/softether/controller/OfficialSoftEtherEngine.kt` | Added `applyTuningOptions` and `shouldEnableUdpAcceleration`; maps tuning fields into official `SeConfig`, keeps encryption and explicit TLS validation, uses stable MAC unless random MAC is explicitly selected. |
| `app/src/main/java/vn/unlimit/vpngate/utils/DataUtil.kt` | Added persisted getters/setters, validation ranges, constants and reset defaults for SoftEther tuning. Existing max-connection default 8 and TLS default true preserved. |
| `app/src/main/java/vn/unlimit/vpngate/activities/DetailActivity.kt` | Manual connection now passes MTU, connect timeout, monitor interval, duplex and advanced tuning settings. |
| `app/src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt` | Auto Mode passes the advanced settings while preserving its existing calculated native timeout budget (the per-attempt deadline is not replaced by the manual timeout preference). |
| `app/src/main/java/vn/unlimit/vpngate/ui/screens/status/StatusViewModel.kt` | Status-screen connection path passes the same persisted tuning options and split-routing config. |
| `app/src/main/java/vn/unlimit/vpngate/ui/screens/settings/SettingsScreen.kt` | Replaced the old max-connections and TLS-only rows/dialog with the consolidated SoftEther settings section. |
| `app/src/main/java/vn/unlimit/vpngate/ui/screens/settings/SoftEtherSettingsSection.kt` | Added source settings UI with presets, UDP/duplex/MTU, compression, NAT traversal, routing tracking, MAC, connection interval, monitor interval, connect timeout and explicit TLS validation control. |
| `app/src/main/res/values/strings.xml`, `values-fa/strings.xml`, `values-vi/strings.xml` | Corrected keep-alive description to distinguish local monitoring from native packet heartbeat behavior. |
| `SoftEtherClient/src/test/java/vn/unlimit/softether/controller/SoftEtherSpeedTuningTest.kt` | Added tests for conservative defaults, option mapping, UDP policy, random MAC, interval clamp and explicit TLS preference propagation. |

### Integration commits

- DataUtil: `129689d3c4a612ce9aff7589dedb9fc38a43c490`
- ConnectionConfig: `adee3fadabfdbd91db040c263674441483b8d73e`
- Official engine mapper: `a914ee3e344ca62bc00402756b489f71a0220ebd`
- DetailActivity: `5765a4ad1421662d65cd45d9786f4a0b923f1a36`
- Auto Mode adapter: `bc0857ce5e504137a2649e70e158f2f4d9e74961`
- StatusViewModel: `79e76031f631e17b3d4df58ae29b138f9b130371`
- SettingsScreen: `60bec59d238d5e2cdecb5b027255a162133bd6fd`
- SoftEtherSettingsSection: `65fa79e4b6b392f9b0888305db4dee9ba174646b`
- Locale semantics: `138f2179e7bbc4359317edf1515aace19b86e6c8`, `0f9db5f339d02cbc2760a7041a745abdbb990d9c`, `a51c5e196d490f06588698021adf359d05eeb534`
- SoftEther tuning tests: `b985c6013f9b16e347bd013de6b623220d7c578e`
- Version bump: `89f5b0da8cfd1880102d5f5342fe428c75ab732a` (`2.4.46`, versionCode `181`)

### Validation status

- Static review confirms the advanced settings methods used by `SoftEtherSettingsSection` exist in `DataUtil`.
- The TLS preference remains in `ConnectionConfig` and is explicitly mapped by the engine.
- The Auto Mode adapter retains its pre-existing native timeout fraction and does not substitute the manual timeout setting.
- The three locale resource files contain the keep-alive semantics correction.
- GitHub Actions run `51952900994` was triggered for the new `2.4.46` / versionCode `181` branch head. At the time of this update it was still running; no successful build, test result, APK size, or artifact is claimed yet.
- The earlier automatic run on versionCode 180 is not a candidate installable build and must not be distributed or installed as the new test build.

### Still not imported / still requires review

- Runtime telemetry UI and service-flow additions from source commit `3e0f9e69`; source fields remain nullable where the native API does not expose metrics, and requested settings must not be mislabeled as measured runtime state.
- Source's changed `SoftEtherVpnService.kt`, `ConnectionController.kt`, and `TunTerminal.kt` remain unmerged because destination has critical native ownership, timeout, teardown and TOFU protections.
- Source's modified OpenVPN, Auto Mode, server-source and SSTP files remain outside this SoftEther integration pass.
- Physical throughput comparison is still required before changing the 8-connection default, relaxing the duplex network gate, or enabling aggressive UDP acceleration by default.
