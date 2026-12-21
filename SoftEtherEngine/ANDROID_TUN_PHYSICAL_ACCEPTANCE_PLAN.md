# SoftEther Android TUN Physical Acceptance Plan

**Status:** ready for device execution; not yet physically executed  
**Target:** Redmi Note 10, Android 13 / SDK 33, arm64-v8a  
**Consumer package:** vn.unlimit.softether.engine.consumer.api29  
**Official upstream pin:** SoftEtherVPN/SoftEtherVPN 5be682bda753b65a24b9ee87edf336a105a9a87a  
**Branch:** feature/softether-native-engine

This plan distinguishes successful CI/native compilation from proof that a real Android VpnService TUN descriptor can be attached, used, and safely released. Host packet-pump tests, headless loopback tests, and real-server tests without a TUN descriptor are not physical TUN acceptance.

## 1. Source-verified implementation

The isolated consumer includes OfficialSoftEtherTestVpnService in SoftEtherEngine/android/kotlin/OfficialSoftEtherTestVpnService.kt. Its startup path:

1. Waits for a validated non-VPN underlay and installs native socket/DNS callbacks before native session startup.
2. Starts the official Cedar Session and reads negotiated interface addresses.
3. Builds Android VpnService routes and calls Builder.establish().
4. Stores the resulting ParcelFileDescriptor in TunOwnershipCoordinator.
5. Calls OfficialSoftEtherAndroidSessionOwner.attachOwnedTunFd(); native code receives a borrowed integer FD.
6. On startup failure or normal stop, tears down the owner first and releases the service-owned TUN descriptor only after native workers have stopped.
7. If teardown cannot be confirmed, fails closed and retains the owner/TUN rather than closing a descriptor potentially still used by native workers.

The official-runtime library manifest declares the service with BIND_VPN_SERVICE and the android.net.VpnService intent action.

## 2. Evidence boundary

SoftEtherRealServerIntegrationTest explicitly does not establish Android TUN. It proves real-server TCP/TLS/authentication and negotiated DHCP data over Cedar, not packet forwarding through VpnService.

The host packet-pump harness proves deterministic helper behavior, including scripted short writes. It does not prove Android kernel TUN write atomicity or real-device descriptor close timing. Neither test may be reported as physical TUN acceptance.

## 3. Device prerequisites

- Redmi Note 10, Android 13, arm64-v8a, USB debugging enabled.
- API29 arm64 consumer APK from workflow run 50672409651 or a later branch build.
- Reachable SoftEther test server and disposable test account. Certificate chain and TLS hostname must validate. Do not use insecure TLS for acceptance.
- A browser available for the separate-UID HTTPS probe.
- Stable Wi-Fi for baseline; mobile data or another validated underlay for handover.
- ADB on the host.

Confirm package installation and ABI:
- adb shell getprop ro.build.version.sdk — expected 33.
- adb shell getprop ro.product.cpu.abi — expected arm64-v8a.
- adb shell pm path vn.unlimit.softether.engine.consumer.api29 — expected non-empty package path.

## 4. Capture logs and launch

Start capture before launch:
- adb logcat -c
- adb logcat -v threadtime -s VpnMSoftEtherTestVpn:I VpnMSoftEtherPOC:I '*:S'\n\nRetain `SERVICE_TUN_CLOSE_BEGIN` and `SERVICE_TUN_CLOSE_RETURN` lines; their monotonic timestamps are emitted by the service.

Launch:
- adb shell am start -n vn.unlimit.softether.engine.consumer.api29/vn.unlimit.softether.engine.consumer.MainActivity

In the test Activity enter server TLS hostname, port, hub, authentication, optional DNS and MTU. Use a numeric destination override only when deliberately testing hostname/IP separation. Keep Standard TLS validation selected. Request VPN permission and approve Android's consent dialog.

## 5. TUN attach and traffic (TUN-01)

Start the tunnel and preserve complete Logcat. Required ordered markers:

1. SERVICE_NATIVE_START_BEGIN
2. SERVICE_NATIVE_START_RETURN success=true
3. SERVICE_NEGOTIATED_ADDRESSES_READ_BEGIN
4. SERVICE_ANDROID_TUN_ESTABLISH_BEGIN
5. SERVICE_NATIVE_TUN_ATTACH_BEGIN
6. Official SoftEther test VPN is running

The final marker must report STANDARD or CUSTOM_CA TLS mode, never insecure validation.

Then confirm Android reports a VPN as the active default network. Tap Open HTTPS probe through VPN. The Activity launches the URL in a separate browser UID because the VPN app's own UID is excluded from its own tunnel. Confirm the page loads and save the browser result and Logcat excerpt.

**Pass:** all six markers appear in order, service reaches running state, and separate-UID HTTPS succeeds.

**Fail:** marker missing/out of order, FAILED_RETAINED appears, or browser probe fails while VPN is active. Preserve logs; do not repeatedly restart after retained-cleanup failure.

## 6. Disconnect and FD lifetime (TUN-02)

While active, record app PID and FD number printed by SERVICE_NATIVE_TUN_ATTACH_BEGIN. Request stop using the Activity's Stop test tunnel button. Wait for native teardown; confirm VPN notification disappears and Android no longer reports this VPN as active.

If the build is debuggable and Android permits inspection, inspect /proc/<pid>/fd/<fd> while active and after stop. Access denial is inconclusive, not a pass/fail. Never close the descriptor manually.

**Pass:** stop completes, VPN route is removed, no FAILED_RETAINED appears, and any accessible FD observation is consistent with close-after-native-join.

**Close-boundary instrumentation (added in the current branch):** the service now emits `SERVICE_TUN_CLOSE_BEGIN` immediately before `TunOwnershipCoordinator.releaseIfOwnedOrAbsent()` and `SERVICE_TUN_CLOSE_RETURN` immediately after it returns. Each line includes the session ID, descriptor number, monotonic `elapsedRealtimeNanos`, release result, and whether release was initiated by owner teardown, normal stop, or the service fallback. Capture the matching `BEGIN`/`RETURN` pair for the same session. If the owner already released the descriptor before a later idempotent cleanup call, the service emits `SERVICE_TUN_CLOSE_SKIP` rather than reporting a second close. The `ownershipReleased` field means the coordinator cleared its session ownership record; it is not a report of the return value of `ParcelFileDescriptor.close()`. The coordinator currently catches close-callback exceptions while clearing ownership, so this trace proves the release path was entered and the ownership record was cleared, but not that the kernel closed every descriptor successfully. The interval is the coordinator's release operation, not a kernel-level proof that every duplicated descriptor has vanished; combine it with the native teardown result and, when permitted, `/proc/<pid>/fd/<fd>` observations. These logs improve timing evidence but do not replace device execution.

## 7. Repeated lifecycle and stop-during-connect (TUN-03 / TUN-04)

- Perform 10 consecutive start → browser HTTPS probe → stop cycles.
- For each, capture all six startup markers and confirm the VPN route disappears after stop.
- Separately request stop while connection is still in progress; repeat 5 times.
- Never start a second tunnel while a prior stop is unresolved.

**Pass:** all 10 normal cycles complete without crash, stale route, stuck notification, or retained-cleanup error; all 5 stop-during-connect attempts settle to stopped without premature native-owner/FD release.

Record each outcome, duration, and error marker. FAILED_RETAINED is a failure requiring diagnostics, not something to clear by force-stopping the app.

## 8. Underlay handover (TUN-05)

With a working tunnel and browser probe, switch Wi-Fi to mobile data (or reverse), repeat the HTTPS probe, switch back, and repeat. Capture SOCKET_PROTECT_CALLBACK lines and interruption details.

**Pass:** tunnel remains usable or performs a documented reconnect, and no socket-protection callback reports failure. Record transient packet loss separately from persistent outage.

## 9. Real Android packet-boundary and short-write test (TUN-06)

This test is not yet implemented. The host helper injects positive short writes, EAGAIN, EINTR, fatal errors, and detach; that does not establish how Android's real TUN descriptor behaves on a positive short write.

A valid device proof needs a dedicated test seam that uses a real VpnService.Builder().establish() descriptor, sends a known packet under controlled reader pressure, records native write() result and errno, reads on the peer side, and verifies packet count, length, and boundaries across multiple MTUs and buffer pressure.

Do not infer Android packet atomicity from desktop /dev/net/tun, the fake host adapter, or a successful browser page load. This remains an open gate until the probe is implemented and run on Android.

## 10. Report template

| Field | Value |
|---|---|
| Device / Android / ABI | |
| APK versionCode / SHA-256 | |
| Server identity (no password) | |
| TLS trust mode | |
| TUN-01 attach and browser traffic | |
| TUN-02 disconnect / FD observation / close-boundary markers | |
| TUN-03 10 lifecycle cycles | |
| TUN-04 5 stop-during-connect cycles | |
| TUN-05 underlay handover | |
| TUN-06 packet-boundary probe | |
| Logcat file / notes | |

Never include passwords, private keys, or credential-bearing instrumentation arguments in the report.

## 11. Current acceptance decision (refreshed 2026-12-21)

- **Official SoftEther JNI build matrix: PASS** — source/test commit `03e644bf5752f581d239c6c4675b6c782de4b35c`, workflow run [50680285804](https://github.com/morteza-taheri/VpnM/actions/runs/50680285804). All three jobs succeeded: API24 arm64, API29 arm64, and API29 arm64 diagnostics. All source-contract checks, production-shared packet-pump host tests, pinned official Cedar/Mayaqua/JNI builds, Release TLS-keylog checks, AAR/consumer packaging checks, and isolated VpnService manifest/composition checks passed.
- **Current API29 physical-test package: available** — artifact [softether-official-runtime-api29-arm64](https://github.com/morteza-taheri/VpnM/actions/runs/50680285804/artifacts/17388670376), 18,599,547 bytes; artifact ZIP SHA-256 `05b14e5da867a9a1d28d64c8b10261f7ba23f7aaa5ad97a36ac540ce6532a229`. This artifact belongs to commit `03e644bf5752f581d239c6c4675b6c782de4b35c`; the later commits up to branch head `6770ba6355029a769c55d017a01f100571d5b5ad` changed documentation only, not the tested runtime code.
- **API24 compatibility probe: PASS** — workflow run [50680285795](https://github.com/morteza-taheri/VpnM/actions/runs/50680285795), one job succeeded.
- **API29 comparison probe: PASS** — workflow run [50680286215](https://github.com/morteza-taheri/VpnM/actions/runs/50680286215), one job succeeded.
- **Latest full Android CI: PASS** — branch-head commit `6770ba6355029a769c55d017a01f100571d5b5ad`, workflow run [50680501472](https://github.com/morteza-taheri/VpnM/actions/runs/50680501472). The build-pro job passed isolated socket/DNS lifecycle tests, split-routing and SoftEther unit tests, full Unit tests, instrumentation APK compilation, and Pro Debug/Release ARM64 APK packaging. Instrumentation artifact: [softether-instrumentation-apks](https://github.com/morteza-taheri/VpnM/actions/runs/50680501472/artifacts/17388143759), 25,431,359 bytes; SHA-256 `9c59c348c1ebb431b2504a8e1101071b13bd94de85009a41aab1d346d066a1db`. This is the main app's instrumentation artifact; use the dedicated consumer artifact above for isolated SoftEther TUN acceptance.
- **Host packet-pump harness: PASS** — 10 deterministic PP cases recorded in ANDROID_PACKET_PUMP_NATIVE_TEST_HARNESS.md. This is not Android kernel packet-boundary proof.
- **Physical TUN attach, browser traffic, repeated stop and FD close timing: NOT RUN** — ready for the Redmi Note 10 Android 13 / SDK 33 / arm64-v8a.
- **Real Android TUN packet-boundary behavior under short writes: NOT RUN / NOT IMPLEMENTED** — a dedicated real-TUN test seam remains required; do not mark this gate passed based on browser traffic or host tests.

The API24/API29 native build milestone, latest trace-label contract recheck, and full Android CI are closed as PASS. Physical Android TUN acceptance remains open until the device report is completed. This document does not authorize merging to main.

## 12. Device execution package and operator sequence

Use the dedicated API29 consumer artifact from run 50680285804, not the older artifact from run 50678515856 and not the main VpnM app APK. Extract the ZIP and identify the consumer APK and its matching androidTest APK. Install both on the target arm64 device. Expected package IDs are `vn.unlimit.softether.engine.consumer.api29` and `vn.unlimit.softether.engine.consumer.api29.test`; instrumentation runner is `androidx.test.runner.AndroidJUnitRunner`.

Before connecting to a server, run the offline native lifecycle instrumentation test. Then launch the consumer Activity and perform TUN-01/TUN-02. Use a permitted disposable test account, standard TLS validation, and a TLS hostname that matches the server certificate. Never pass or log a password in a shell command or report; enter it only in the test Activity UI. The real-server instrumentation test is a separate no-TUN test and requires `host`, `dns_ipv4`, `port`, `hub`, `username`, and a private one-time password handoff file named `vpnm-real-server-password.tmp`; do not run it with incomplete arguments or a real account password in command history.

Recommended offline instrumentation command (after both APKs are installed):
```powershell
adb shell am instrument -w -r -e class vn.unlimit.softether.engine.consumer.SoftEtherHeadlessRuntimeTest vn.unlimit.softether.engine.consumer.api29.test/androidx.test.runner.AndroidJUnitRunner
```

For the TUN test, open the consumer Activity and fill the server fields locally on the device. Keep TLS mode at **Standard validation**. Approve Android VPN consent, wait for the six ordered startup markers in section 5, then use **Open HTTPS probe through VPN**. Stop only through **Stop test tunnel** and retain the matching close-boundary logs. Do not run repeated cycles after any `FAILED_RETAINED` marker; stop and preserve diagnostics.

The exact current device commands and pass criteria are in sections 3–8 above. TUN-06 remains a separate open engineering task and must not be represented as passed by this sequence.
