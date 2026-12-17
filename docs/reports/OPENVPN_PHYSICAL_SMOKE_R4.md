# OpenVPN physical smoke follow-up — execution 4

**Date:** 2026-12-17  
**Branch:** `audit/openvpn-native-reproducible-build`  
**Tested build:** `2.4.32 (166)`, ARM64 / Android 8+  
**Installed APK SHA-256:** `b5bfa087af358d704154b78954ab2d30f98c3f27653d314303b307638c570c7f`  
**Device:** Redmi Note 10 (2201117TG), Android 13 / SDK 33  
**Decision:** PASS for the tested OpenVPN 2 physical smoke scenarios, with Auto Mode follow-ups explicitly out of scope.

## Physical results

- Update installation succeeded without clearing app data; first-install time remained unchanged.
- OpenVPN UDP connected to VPN Gate relay `vpn578398512`; `tun0` was present and the app reported `Connected: SUCCESS`.
- Notification disconnect caused the OpenVPN tunnel to go down and the OpenVPN process to exit, but Auto-Reconnect in Auto Mode classified the loss as external/system-revoked and reconnected about two seconds later. This is not a failure of the OpenVPN teardown itself; it is an Auto Mode user-intent classification/policy issue requiring a separate Auto Mode audit.
- Disconnect from inside the app completed cleanly: disconnected state, OpenVPN process exit, `tun0` removal, service record removal, and notification removal.
- Immediate disconnect/reconnect completed without remaining stuck in Connecting. Two public relay attempts failed (timeout and AUTH_FAILED); a later UDP relay connected about 23 seconds after the user action.
- No crash, ANR, fatal exception, fatal signal, or tombstone was reported.
- Final device state: Disconnected, Auto-Reconnect restored to ON, no `tun0`, no OpenVPN service record, no notification.

## Interpretation of lifecycle logs

The report observed:
- `Teardown finished but NATIVE CLEANUP UNCONFIRMED (session=0, NATIVE_UNRESOLVED)`
- `Ignoring completion from a stale OpenVPN process thread`

These messages must not be conflated.

The Auto Mode adapter's shared disconnect path dispatches disconnect intents to SoftEther, OpenVPN, and SSTP. Its awaited `TeardownCompletion` identity is allocated by `SoftEtherVpnService.nextTeardownAttemptId()` and delivered through `TunnelStateWatcher`. Therefore, the `NATIVE_UNRESOLVED (session=0)` line is the SoftEther/native-slot teardown result observed by Auto Mode; by itself it does **not** prove that the OpenVPN child process failed to exit or that OpenVPN's own runner ownership was unresolved.

The stale OpenVPN process-thread message comes from the OpenVPN service's runner-identity guard. Ignoring a callback from a retired runner is intentional protection against stale teardown. The physical result (process exit, absent `tun0`, absent OpenVPN ServiceRecord after the manual disconnect) supports successful cleanup in the tested path. A deterministic Android service/handler ordering test is still needed to prove all interleavings.

## Scope separation / follow-ups

1. **Auto Mode — notification disconnect intent:** with Auto-Reconnect enabled, the notification disconnect is currently observed as an external/system loss and triggers reconnect. Decide and implement user-initiated disconnect semantics in the Auto Mode branch, not in this OpenVPN-only branch.
2. **Auto Mode — TCP retry/UI label:** the report observed repeated TCP_CONNECT attempts while Auto-Reconnect was OFF and a UI subtitle claiming automatic reconnect. Investigate separately whether this is OpenVPN's own reconnect loop, Auto Mode policy, or a stale presentation state. Do not change OpenVPN's native retry policy based only on this report.
3. **SoftEther native cleanup:** investigate the `session=0 / NATIVE_UNRESOLVED` result in the SoftEther/Auto Mode teardown audit. It is not an OpenVPN-specific failure verdict.
4. **OpenVPN service race:** continue with a real Android instrumentation test for the command Handler and startId ordering; local predicate tests and physical UI cycles are not a substitute.
5. **Always-on VPN:** remains untested.

## Isolation

This report records evidence only. No OpenVPN runtime code is changed by this documentation update. Do not modify `main`, SoftEther, SSTP, or Auto Mode from this OpenVPN branch. Do not merge without explicit approval.
