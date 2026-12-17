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
