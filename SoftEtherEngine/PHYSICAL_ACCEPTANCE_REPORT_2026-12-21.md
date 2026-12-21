# SoftEther Official Runtime — Physical Acceptance Report

Test date: 2026-12-21 (device local time)
Target: Redmi Note 10 / 2201117TG, device serial `5585fecc`, Android SDK 33, ABI `arm64-v8a`
Runtime source commit: `03e644bf5752f581d239c6c4675b6c782de4b35c`
Artifact workflow run: `50680285804`
Artifact: `softether-official-runtime-api29-arm64`

## Executive result

**Limited physical acceptance: PASS for one real Android TUN connect → HTTPS traffic → normal disconnect cycle.**

This is the first supplied device evidence that the official SoftEther native runtime can negotiate a real server session, establish Android's VPN TUN, attach its descriptor to the native packet path, carry HTTPS traffic through the active VPN, and complete the normal stop path on Android 13 / arm64-v8a.

This is not full release acceptance. Repeated cycles, cancellation during Connecting, network handover, and the TUN-06 short-write boundary test remain unexecuted or unimplemented. The test used the isolated consumer POC, not the production VpnM app integration.

## 1. Artifact and device verification

The downloaded ZIP SHA-256 matched the published artifact digest exactly:

`05b14e5da867a9a1d28d64c8b10261f7ba23f7aaa5ad97a36ac540ce6532a229`

Extracted APK hashes:
- `consumer-debug.apk`: `b717b541c4bd67a13c199d212171fb948bf63586143eddc9eb1bcf7b542653d3`
- `consumer-debug-androidTest.apk`: `b5db0085a86ebd4c249e5f8ccdad1e0a7806d73c9d566725fe01e50b359b9eea`

The initial `install -r` was rejected because both package IDs were installed with different signing keys. After explicit user authorization, only these two packages were uninstalled and reinstalled:
- `vn.unlimit.softether.engine.consumer.api29`
- `vn.unlimit.softether.engine.consumer.api29.test`

Both new APK installations succeeded. No other package was removed.

## 2. Headless native lifecycle

Instrumentation:
`vn.unlimit.softether.engine.consumer.SoftEtherHeadlessRuntimeTest#nativeSessionLoopbackStartStopJoinsWorkers`

Result: **PASS — `OK (1 test)`**, elapsed 1.956 seconds.

This verifies the headless native loopback start/stop and worker-join test only. It does not establish real-server connectivity or TUN data-plane correctness.

## 3. Successful real-server configuration

- TLS hostname / SNI: `public-vpn-120.opengw.net`
- Destination IPv4 override: blank (normal DNS resolution)
- Port: `443`
- Virtual Hub: `VPNGATE`
- Authentication: Password
- Username: `vpn` (entered as an actual field value)
- Password: entered directly on the device by the user; intentionally not recorded
- TLS policy: Standard certificate validation (recommended)

TLS validation was never disabled.

The earlier hostname `public-vpn-120.softether.net` failed certificate hostname validation (149); the certificate SAN covered `opengw.net` and `*.opengw.net`. The `DEFAULT` and `VPN` hubs were rejected as nonexistent (8). `VPNGATE` was accepted. Anonymous authentication then failed (9); the successful attempt used Password authentication with an explicitly populated username and the user-entered password.

These were configuration-discovery failures before TUN establishment, not evidence of a packet-pump or TUN failure. The app also rejected a Password-auth form while the username was only placeholder text, correctly requiring a real username value.

## 4. Real Android TUN establishment

Observed ordered markers on the successful attempt:

```text
SERVICE_NATIVE_START_BEGIN session=1 ... authMethod=PASSWORD tlsMode=STANDARD
SERVICE_NATIVE_START_RETURN success=true ownerState=RUNNING
SERVICE_NEGOTIATED_ADDRESSES_READ_BEGIN
SERVICE_ANDROID_TUN_ESTABLISH_BEGIN ipv4=true ipv6=false mtu=1400
SERVICE_NATIVE_TUN_ATTACH_BEGIN fd=126
Official SoftEther test VPN is running; session=1 fd=126 tlsMode=STANDARD
```

The Android VPN key icon was visible while connected.

This is direct device evidence of native session success, negotiated IPv4 configuration, Android TUN establishment, and native attachment of FD 126.

## 5. HTTPS data-plane probe

The app's built-in HTTPS probe returned:

`No browser is available to open the HTTPS traffic probe.`

Chrome was installed and could resolve the VIEW intent. The tester therefore opened the same probe URL directly in Chrome while the VPN was active:

`https://1.1.1.1/cdn-cgi/trace`

The page loaded and returned a normal Cloudflare trace response, with an exit address in the `219.100.37.x` range and TLS enabled. This supports a **PASS for one HTTPS request through the active tunnel**.

The built-in probe's browser/package-visibility behavior remains a separate app-level defect or compatibility limitation. Direct Chrome launch bypassed that UI path but still exercised HTTPS traffic while the VPN was active.

## 6. Normal disconnect

Observed:

```text
SERVICE_TUN_CLOSE_BEGIN session=1 fd=126 ... phase=owner_teardown
SERVICE_TUN_CLOSE_RETURN session=1 fd=126 ownershipReleased=true ... phase=owner_teardown
SERVICE_TUN_CLOSE_SKIP session=1 ownershipReleased=true ... phase=normal_stop reason=no_owned_descriptor
```

The VPN key icon disappeared after stop. No `FAILED_RETAINED` marker appeared.

Interpretation boundary: `ownershipReleased=true` reports that the coordinator released its ownership record; it is not, by itself, a kernel-level proof that a file descriptor was closed successfully. The observed close-return marker and disappearance of Android's VPN key icon support the normal stop result, but do not replace a dedicated FD/kernel lifecycle assertion.

## 7. Acceptance matrix

| Test | Result | Evidence / boundary |
|---|---|---|
| Artifact ZIP integrity | PASS | SHA-256 exact match |
| APK install | PASS | Both target packages installed after authorized replacement |
| Headless native lifecycle | PASS | `OK (1 test)` |
| Real server negotiation | PASS | Native state RUNNING |
| Android TUN establishment | PASS | IPv4 TUN, MTU 1400 |
| Native TUN FD attach | PASS | FD 126 |
| HTTPS through active VPN | PASS | Cloudflare trace loaded in Chrome |
| Normal disconnect | PASS | Close markers; VPN key icon disappeared |
| Built-in HTTPS probe intent | FAIL / limitation | Browser not found by app's intent resolution |
| 10 repeated connect/disconnect cycles | NOT RUN | Awaiting separate test authorization |
| 5 stop-during-Connecting attempts | NOT RUN | Awaiting separate test authorization |
| Wi-Fi ↔ mobile handovers | NOT RUN | Awaiting separate test authorization |
| TUN-06 short-write packet boundary | NOT IMPLEMENTED / NOT RUN | Separate engineering task |

## 8. Evidence custody and privacy

The operator reported the following local evidence directory:

`C:\SoftEtherTest\official-runtime-2026-12-20\`

Evidence SHA-256 values:
- `headless-instrumentation.txt`: `4cca3c92e82cce57b8660dd2c00ac7d13b4849cfae06372303d5a4026409fcef`
- `softether-device-log.txt`: `e0e6a5633c8a9bdf96111d64137835519f843f90112f345d041687559fea7dda`
- `failure-wide-log.txt`: `4750c6af73e8f694c11c9be516833dcd08549c0e493a51b599b412d1afe137ce`
- `failure-2-native-log.txt`: `91c134b9fd34a7b859b64b4045f5293192e541fd6fd9bd65b31462970f7bb172`
- `uninstall-install-verify.txt`: `5e0add1a8e1e5686763ebdad1cec856832150a03bef798259464e6f0aa7ac89d`

No password value is included in this report. The password was entered on-device only. The raw logs and screenshots remain in the operator's local evidence directory and were not uploaded by this report commit.

## 9. Engineering follow-ups

1. Keep the physical status explicitly limited to one successful end-to-end cycle; do not label the runtime fully accepted.
2. The consumer manifest now declares an HTTPS VIEW intent query so Android package visibility can expose installed browsers to the existing `resolveActivity()` check (commit `50c012757a6374ee8726ea069d5ff7541411e6a4`). This is a source-level fix only; rebuild, instrumentation, and device re-test are still required before marking the built-in probe PASS.
3. Run repeated lifecycle, cancellation-during-connect, and network handover tests as a separate controlled test session.
4. Implement and test TUN-06: deterministic short-write/EAGAIN behavior at the Android TUN packet boundary. Existing host packet-pump tests are not a substitute.
5. Continue reviewing FD close semantics and worker teardown; the current log's `ownershipReleased` field is coordinator ownership state, not kernel-close proof.
6. Do not merge this feature branch into `main` on the basis of this limited POC result.

## Scope statement

This report records user-supplied physical test evidence for the artifact built from runtime commit `03e644bf5752f581d239c6c4675b6c782de4b35c`. No VpnM runtime code was changed as part of the physical test. This documentation update does not claim that the current branch head was rebuilt or physically tested.
