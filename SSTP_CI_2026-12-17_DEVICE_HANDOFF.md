# SSTP CI and Physical Device Handoff — 2026-12-17

Repository: `morteza-taheri/VpnM`  
Branch: `audit/sstp-module-wiring`  
CI run: https://github.com/morteza-taheri/VpnM/actions/runs/49984526864  
Verified run head: `dac3d19cb5ddb1a868acc4392e59ba7393bf4361`  
Status: CI SUCCESS; physical-device interoperability remains NOT TESTED.

## 1. Verified CI result

The latest attempt of workflow run `49984526864` completed successfully. Job `154078514086` (`build-pro`) has conclusion `success`.

Successful steps include:
- Unit tests.
- Dedicated split-routing, SSTP and SoftEther unit tests.
- Compilation of app Android instrumentation tests.
- Compilation and collection of SoftEther instrumentation APKs.
- Installable Pro Debug APK build.
- ARM64 Android 8+ Pro Debug APK build.
- Pro Release APK build and signed ARM64 Android 8+ Release APK build.
- Upload of all relevant artifacts and unit-test reports.

This validates compilation and automated tests only. It does not prove a live TLS/SSTP/PPP session or physical-device data plane.

## 2. Artifacts

Use the diagnostic ARM64 Debug artifact for the first physical investigation:

| Artifact | ID | Purpose |
|---|---:|---|
| `vpnm-pro-arm64-android8-debug-apk` | `17085558141` | Recommended first device test |
| `vpnm-pro-debug-apk` | `17085558121` | General Pro Debug |
| `vpnm-pro-arm64-android8-release-apk` | `17086040743` | Signed ARM64 Release |
| `apk-pro` | `17085877200` | Pro Release APK |
| `unit-test-reports` | `17085443623` | Automated test reports |
| `softether-instrumentation-apks` | `17085850686` | SoftEther instrumentation packages |

Debug artifact download:
https://github.com/morteza-taheri/VpnM/actions/runs/49984526864/artifacts/17085558141

Signed ARM64 Release artifact download:
https://github.com/morteza-taheri/VpnM/actions/runs/49984526864/artifacts/17086040743

Unit-test reports:
https://github.com/morteza-taheri/VpnM/actions/runs/49984526864/artifacts/17085443623

GitHub-reported SHA-256 values below are ZIP archive digests, not extracted APK hashes:
- Debug ARM64 Android 8+: `442efd04ecfd915b0a45424761af55acdfee1296c711e61074943120a845d17d`
- Signed Release ARM64 Android 8+: `d0fe96dc8c265ef500e427677fb340eef75ecfc430c49b8ef4c092f7f7c0a5b4`
- Unit test reports: `4ef155d18f5aa8f5c56c744c8da2dc35ba90d4f768ee229dc3e9661472f48d74`

Extract the Debug ZIP and calculate the APK's own SHA-256 locally before recording it in the test worksheet. The release APK build and artifact upload completed successfully.

## 3. Device installation precautions

Target test device on record: Xiaomi Redmi Note 10, Android 13 / API 33, arm64-v8a.

1. Download and extract the ARM64 Android 8+ Debug artifact.
2. Calculate the extracted APK hash:
   `certutil -hashfile VpnM-arm64-android8.apk SHA256`
3. Confirm the connected device:
   `adb devices`
4. Check the currently installed package before attempting installation:
   `adb shell dumpsys package vn.unlimit.vpngatepro`
5. Attempt an update install only if package/signature compatibility permits:
   `adb install -r VpnM-arm64-android8.apk`
6. If Android reports a signature mismatch or update incompatibility, STOP. Do not uninstall the production app or clear its data to force installation. Report the exact adb error; prepare a separately signed test build or use a dedicated test device.

Record APK SHA-256, app version, installed package identity and commit `dac3d19cb5ddb1a868acc4392e59ba7393bf4361` in the worksheet.

## 4. VPN Gate public SSTP candidates observed 2026-12-17

The live VPN Gate server directory search result displayed the following rows with explicit MS-SSTP / SSTP Hostname values. These are temporary candidates, not guaranteed live endpoints; re-open the directory immediately before each attempt and confirm the exact hostname and port.

Primary candidate:
- Thailand — `vpn984062575.opengw.net:1374`
- Displayed uptime: 3 days; sessions: 98; ping: 12 ms; line quality: 393.27 Mbps.

Fallback 1:
- Korea Republic of — `vpn978004814.opengw.net:1666`
- Displayed uptime: 4 days; sessions: 76; ping: 31 ms; line quality: 463.42 Mbps.

Fallback 2:
- Japan — `vpn375750715.opengw.net:1541`
- Displayed uptime: 3 days; sessions: 64; ping: 6 ms; line quality: 78.03 Mbps.

Authoritative directory: https://www.vpngate.net/en/  
SSTP guide: https://www.vpngate.net/en/howto_sstp.aspx

VPN Gate's SSTP guide specifies that the SSTP hostname must be copied exactly from the directory and that a non-default port is appended as `:port`. It also currently documents the public shared username/password as `vpn` / `vpn`; re-check the live guide before use and enter them only on-device.

The public API `/api/iphone/` is supplemental metadata only. Do not infer SSTP hostname or port from an OpenVPN profile, OpenVPN port, or API IP address. A TCP connection alone is not proof of TLS, SSTP, PPP authentication, IP negotiation, or routed traffic.

Because these are volunteer-operated public relays, their certificate identity and behavior may vary. Keep certificate and hostname validation enabled. Record a certificate mismatch as a failed identity check; do not bypass validation. Use only benign test traffic and avoid sensitive accounts/data.

## 5. First physical test sequence

After installation and endpoint revalidation:

1. Record device, app version, commit, APK SHA-256, network type and UTC timestamp.
2. Capture focused diagnostics:
   `adb logcat -c`
   `adb logcat -v threadtime -s SSLTerminal:E SSTPController:E SstpVpnService:D AutoMode:D > sstp-device-log.txt`
3. Start with manual SSTP connection to the primary published hostname/port.
4. Observe TLS handshake and certificate/hostname validation. Do not mark success merely because TCP connects.
5. Observe PPP authentication, IPv4 IPCP address, DNS and routes.
6. Verify bidirectional traffic using benign HTTPS browsing and a controlled test endpoint; confirm counters move in both directions.
7. Disconnect and verify service, TUN and routes are removed.
8. If the primary relay is unavailable or fails before TLS/PPP, record BLOCKED or the exact observed failure and try a fallback. Do not attribute a volunteer server outage to the client without evidence.
9. Continue with invalid credentials, network handover, Auto Mode retry/cancel, Quick Settings, at least 20 connect/disconnect cycles and a 30-minute traffic soak as applicable.

Use the full worksheet and evidence rules in `SSTP_REAL_DEVICE_TEST_PLAN.md`. Redact account details, authentication material and sensitive identifiers before sharing logs.

## 6. Qualification status

- CI build and automated tests: PASS for run `49984526864`, head `dac3d19cb5ddb1a868acc4392e59ba7393bf4361`.
- APK artifacts: uploaded and available.
- Physical installation: NOT TESTED.
- Live TLS identity: NOT TESTED.
- SSTP / PPP authentication and IPCP: NOT TESTED.
- DNS, routing and bidirectional data plane: NOT TESTED.
- Auto Mode and lifecycle stress on device: NOT TESTED.

No production-engine change, merge to `main`, or release qualification is authorized by this handoff.


---

## 7. Superseding CI and device handoff — 2026-12-17 (latest)

This section supersedes the older artifact and server-candidate references above.

Latest verified workflow:
- Run: [50019704168](https://github.com/morteza-taheri/VpnM/actions/runs/50019704168), run number 2868.
- Result: **SUCCESS**, job `154196614607` (`build-pro`).
- Branch: `audit/sstp-module-wiring`.
- Exact tested head: `9f6b2323a5be52c48d5815305b336e38a60a4220`.
- Head commit: `test(sstp): verify TLS plaintext buffer wiping`.
- The run completed Unit tests, Split-routing/SSTP/SoftEther unit tests, app and SoftEther instrumentation compilation, Pro Debug and ARM64 Android 8+ Debug builds, Pro Release and signed ARM64 Android 8+ Release builds, and artifact uploads.
- This run includes the plaintext-buffer wipe implementation from `89a36a921f1bd739af76a72fa6ad6f2dc776bdda` and regression test commit `9f6b2323a5be52c48d5815305b336e38a60a4220`.

Latest artifacts (all unexpired at handoff creation; GitHub ZIP digest, not extracted APK hash):

| Artifact | ID | ZIP SHA-256 |
|---|---:|---|
| `vpnm-pro-arm64-android8-debug-apk` | `17100344471` | `c847e61c50cfa5a72030571d05a44b97b77e3d973d40f1515b23927b161c5c2c` |
| `vpnm-pro-debug-apk` | `17101890063` | `5d0e32f4a240306d7650df0fc748cbd85ff53cb83a28e1b4f61b3e609fbd297e` |
| `vpnm-pro-arm64-android8-release-apk` | `17101072329` | `f7579e4d9231d6b88aeacb5664e497f12ecbc2de64c808b6407a78432f07e123` |
| `apk-pro` | `17102155116` | `23fe4190a37154ab07a7dbf17c3e345c457f226fd3c54d1bef468344e54bf29d` |
| `unit-test-reports` | `17100469115` | `6143abc3ad874e510ae6904ed3105da132bd06fdf7ee8c9818d78ddc6e50e1c0` |
| `softether-instrumentation-apks` | `17099919275` | `6e7bdf16ca841c60b64caeef360719ce6c804f6c84583b821175d73884f29733` |

Recommended first device artifact:
https://github.com/morteza-taheri/VpnM/actions/runs/50019704168/artifacts/17100344471

Signed ARM64 Release artifact:
https://github.com/morteza-taheri/VpnM/actions/runs/50019704168/artifacts/17101072329

Unit-test reports:
https://github.com/morteza-taheri/VpnM/actions/runs/50019704168/artifacts/17100469115

The earlier run 2867 (`50019525278`) also completed successfully, but run 2868 is authoritative because it includes the regression-test commit at the exact head above.

### Revalidated public SSTP candidates

The live VPN Gate directory was rechecked on 2026-12-17. These entries explicitly displayed an MS-SSTP link and an SSTP Hostname; they supersede the candidate list in section 4. Revalidate immediately before use because volunteer relays change.

- Primary — Japan: `public-vpn-105.opengw.net:443`; 92 sessions; 53 days uptime; 8 ms ping; 641.65 Mbps displayed line quality.
- Fallback 1 — Japan: `public-vpn-158.opengw.net:443`; 109 sessions; 53 days uptime; 12 ms ping; 320.12 Mbps displayed line quality.
- Fallback 2 — United States: `vpn420445663.opengw.net:1570`; 136 sessions; 3 days uptime; 3 ms ping; 62.71 Mbps displayed line quality.
- Additional live candidates observed: Japan `public-vpn-226.opengw.net:443`; Korea `vpn114841840.opengw.net:1585`; Korea `vpn392677180.opengw.net:1444`.

Sources:
- Live directory: https://www.vpngate.net/en/
- Official SSTP guide: https://www.vpngate.net/en/howto_sstp.aspx

The official guide says to copy the SSTP hostname exactly (not the IP), append a non-default port, and currently lists public credentials `vpn` / `vpn`. Recheck the guide before the test and enter credentials only on the device. Do not disable TLS identity validation.

### Current qualification state

- CI run 2867: PASS.
- CI run 2868 at head `9f6b2323a5be52c48d5815305b336e38a60a4220`: PASS.
- Latest ARM64 Android 8+ Debug artifact: AVAILABLE.
- Physical installation and live SSTP/TLS/PPP/data-plane testing: NOT TESTED.
- Auto Mode, network handover, repeated connect/disconnect and soak tests: NOT TESTED.
- No merge to `main` or production-engine replacement is authorized.


---

## 8. Superseding CI and device handoff — 2026-12-17 (run 2871)

This section supersedes the prior CI artifact references. The server candidates remain historical snapshots and must be revalidated in the live VPN Gate directory immediately before testing.

Latest verified workflow:
- Run: [50054455681](https://github.com/morteza-taheri/VpnM/actions/runs/50054455681), run number 2871.
- Result: **SUCCESS**, job `154308952818` (`build-pro`).
- Branch: `audit/sstp-module-wiring`.
- Exact tested head: `453f71892699446f9612ed142ceed62a755ac990`.
- Head change: `test(sstp): assert pending application buffer is wiped`.
- Unit tests: PASS.
- Split-routing, SSTP and SoftEther unit tests: PASS.
- App Android instrumentation compilation: PASS.
- SoftEther Android instrumentation compilation and artifact collection: PASS.
- Pro Debug, ARM64 Android 8+ Debug, Pro Release, signed ARM64 Android 8+ Release builds: PASS.
- Artifact uploads and unit-test report upload: PASS.

This run validates the added backing-buffer zeroization assertions in `PendingApplicationDataTest.kt`, including the post-drain wipe case. It does not establish live SSTP interoperability or physical-device data-plane behavior.

### Latest artifacts

GitHub-reported digests below are ZIP archive SHA-256 values, not extracted APK hashes.

| Artifact | ID | ZIP SHA-256 |
|---|---:|---|
| `vpnm-pro-arm64-android8-debug-apk` | `17117364240` | `0c055c21de6449f4e28045c4d830f5a1346ca888fb95561e1ab064581db783be` |
| `vpnm-pro-debug-apk` | `17118376318` | `7f409f7d73915cc0d1ddcaa3e665a05480ef36f542355f14cd2dd80b17a4ee49` |
| `vpnm-pro-arm64-android8-release-apk` | `17118901065` | `1b91d18d0a385875327b64d7d493cf9849c94e8efc1fb627c876ac90d6ee39cc` |
| `apk-pro` | `17117713485` | `73a2b35b324bd142f5b92280fa575f68a2fc116f1d5d57edc53e82a2a85472a7` |
| `unit-test-reports` | `17119085952` | `42991985d95cb97b3f0647c37eb38a925b4efafc95bdb0cd2ccc58fedd175650` |
| `softether-instrumentation-apks` | `17116884598` | `3366d4b0d949cd3e44f2aecfd88af4760db45180dd2b628a36dcad901d81cb42` |

Recommended first physical-test artifact (ARM64 Android 8+ Debug):
https://github.com/morteza-taheri/VpnM/actions/runs/50054455681/artifacts/17117364240

Signed ARM64 Release artifact:
https://github.com/morteza-taheri/VpnM/actions/runs/50054455681/artifacts/17118901065

Unit-test reports:
https://github.com/morteza-taheri/VpnM/actions/runs/50054455681/artifacts/17119085952

### Physical test status and install instructions

- Physical installation: NOT TESTED.
- TLS certificate/hostname validation: NOT TESTED.
- SSTP and PPP authentication: NOT TESTED.
- IPCP, DNS, routes and bidirectional data plane: NOT TESTED.
- Auto Mode, Quick Settings, network handover, 20-cycle lifecycle test and 30-minute soak: NOT TESTED.

Use the ARM64 Debug artifact above, extract it, and calculate the APK's own hash locally:
`certutil -hashfile VpnM-arm64-android8.apk SHA256`

Then check the connected device and installed package:
`adb devices`
`adb shell dumpsys package vn.unlimit.vpngatepro`

Attempt only an update install:
`adb install -r VpnM-arm64-android8.apk`

If signature mismatch or update incompatibility occurs, stop; do not uninstall the production app or clear its data. Report the exact error. Before live SSTP attempts, re-open the official VPN Gate directory and copy an explicitly listed SSTP hostname and port; do not derive either from OpenVPN metadata. Keep TLS identity validation enabled.

No merge to `main`, production-engine replacement, or release qualification is authorized by this handoff.


---

## 9. Latest branch-head CI and current device package — 2026-12-19 verification

The current branch head is documentation-only commit `c766efa466299223259c7e980c41054f80088e5e`. Its parent contains the application/test code at `453f71892699446f9612ed142ceed62a755ac990`; the commit changes only this handoff document. The exact current branch-head CI run is:

- Run [50061289346](https://github.com/morteza-taheri/VpnM/actions/runs/50061289346), run number 2875.
- Job `154332457594` (`build-pro`): **SUCCESS**.
- Unit tests and Split-routing/SSTP/SoftEther unit tests: **SUCCESS**.
- ARM64 Android 8+ Debug APK build/upload: **SUCCESS**.
- Signed ARM64 Android 8+ Release APK build/upload: **SUCCESS**.
- Instrumentation APK collection and unit-test report upload: **SUCCESS**.

Use these artifacts for the current handoff; they were verified unexpired on 2026-12-19 (GitHub expiry: 2027-03-17):

| Artifact | ID | ZIP SHA-256 |
|---|---:|---|
| `vpnm-pro-arm64-android8-debug-apk` | `17121705727` | `20b9ee16ca439a87878b3f8bac37ff407a176f9009108a5a8cc91c886b285771` |
| `vpnm-pro-arm64-android8-release-apk` | `17121716180` | `f86518bb786cad9f1500cc5e75f4c5586174b396185f1d61fc4be88903445685` |
| `vpnm-pro-debug-apk` | `17121960004` | `c702affe0607165f80fd3cf407b6b883f0a18fb416c93a347529dd1d8e724b5f` |
| `apk-pro` | `17121855886` | `0941ea819db99eec36f37cd06b26c9d69f27b9a77c3cbcf3addb6846850badf6` |
| `unit-test-reports` | `17121805272` | `26a7b86a3ed2848faa69984cec6c0aa239919ece3bc487fd78839fcbddce6e03` |
| `softether-instrumentation-apks` | `17121770257` | `fd6f85cde74ee98c8b7a3982dd0afe9ad6601c1a8e7aff55c8b41f4af88123cf` |

Current recommended ARM64 Debug package:
https://github.com/morteza-taheri/VpnM/actions/runs/50061289346/artifacts/17121705727

Signed ARM64 Release package:
https://github.com/morteza-taheri/VpnM/actions/runs/50061289346/artifacts/17121716180

Unit-test reports:
https://github.com/morteza-taheri/VpnM/actions/runs/50061289346/artifacts/17121805272

The SHA-256 values in this table are GitHub artifact ZIP digests, not hashes of the APK extracted from the ZIP. Calculate the extracted APK hash locally before installation/reporting.

The code tested by this documentation-only branch-head run includes the pending-application backing-buffer zeroization regression tests from commit `453f71892699446f9612ed142ceed62a755ac990`. Physical-device SSTP/TLS/PPP/data-plane testing remains **NOT TESTED**. No merge to `main` is authorized.
