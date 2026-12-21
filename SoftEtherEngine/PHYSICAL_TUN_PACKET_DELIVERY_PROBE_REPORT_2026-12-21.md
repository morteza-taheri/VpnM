# Physical TUN Packet Delivery Probe Report — 2026-12-21

**Result: PASS — Gate B2, one-packet Kotlin-only delivery case.**

## Device and verified artifacts

- ADB serial: `5585fecc`
- Android SDK: 33
- ABI: `arm64-v8a`
- Consumer APK SHA-256: `dca152299f27e5d82c126755e280006ada9e3b5fc88a54785d9fcac17203b750`
- AndroidTest APK SHA-256: `7fe81b8d95aae1f0236cdff6a218ed76549b454eabfcb2d9ffde4690be3c8b4d`
- Full ZIP SHA-256: `07ff650329d834ab5afde843668e59bb51eeafc2cbe3575e6d0c809ad31e9891`
- The operator verified these hashes against the published prefixes and confirmed that `TunPacketDeliveryProbeTest` is present in `classes3.dex` of the AndroidTest APK.

## Installation and consent sequence

The first install attempt for both packages returned `INSTALL_FAILED_UPDATE_INCOMPATIBLE` because installed package signatures differed. No package was removed during that attempt. After explicit authorization, only these two packages were uninstalled and reinstalled:

- `vn.unlimit.softether.engine.consumer.api29`
- `vn.unlimit.softether.engine.consumer.api29.test`

Both installs returned `Success`; instrumentation was registered.

The first test execution stopped because VPN consent had not been granted. The operator granted consent through Android's standard UI. TLS policy remained `Standard validation`; certificate verification was not disabled. No VPN server profile or remote server was needed for this local TUN packet-injection test.

## Test invocation and result

```sh
adb shell am instrument -w -e class vn.unlimit.softether.engine.consumer.TunPacketDeliveryProbeTest vn.unlimit.softether.engine.consumer.api29.test/androidx.test.runner.AndroidJUnitRunner
```

Final output:

```text
vn.unlimit.softether.engine.consumer.TunPacketDeliveryProbeTest:.

Time: 0.415

OK (1 test)
```

The passing test method was `oneTunWriteDeliversExactlyOneLocalUdpDatagram`.

## What the passing assertions establish

The test source performs exactly one `Os.write(fd, packet, 0, packet.size)` call for a single IPv4/UDP packet, with no retry and no suffix write. It asserts:

- returned write length equals requested packet length;
- a UDP datagram arrives at the local receiver;
- source address is `10.203.0.2`;
- source port is `42001`;
- payload length matches;
- payload bytes match exactly;
- no second datagram arrives during the 300 ms duplicate observation window.

Because the instrumentation test passed, these assertions did not fail for this run. The test does not print the payload bytes to Logcat.

## Corroborating Logcat

Operator-provided final-run lines:

```text
10:54:13.272 TestRunner: started: oneTunWriteDeliversExactlyOneLocalUdpDatagram(...TunPacketDeliveryProbeTest)
10:54:13.293 PowerKeeper.Vpn: added vpn iface: tun0
10:54:13.294 EthernetTracker: onInterfaceAdded, iface: tun0
10:54:13.310 VpnJni: Address added on tun0: 10.203.0.1/32
10:54:13.316 ConnectivityService: registerNetworkAgent ... MTU: 1400 ... OwnerUid: 10350
10:54:13.321 Vpn: Established by vn.unlimit.softether.engine.consumer.api29 on tun0
10:54:13.642 EthernetTracker: onInterfaceRemoved, iface: tun0
10:54:13.654 PowerKeeper.Vpn: removed vpn iface: tun0
10:54:13.680 TestRunner: finished: oneTunWriteDeliversExactlyOneLocalUdpDatagram(...)
10:54:13.685 TestRunner: run finished: 1 tests, 0 failed, 0 ignored
```

The log confirms the isolated VPN interface was established and removed around the passing instrumentation test.

## Separate service-start observation

The wider capture contains an earlier, separate dummy start of `OfficialSoftEtherTestVpnService` against `example.com`, which failed to reach configured state and was cleaned up. It is not part of this Kotlin-only TUN packet test and must not be conflated with Gate B2. Preserve it as a separate lifecycle investigation item; it is not sufficient by itself to diagnose a production failure.

The earlier first B2 attempt also failed before test setup because VPN consent was missing. That is an environment precondition failure, not the final run result; the subsequent consent-approved run passed.

## Scope and limitations

Gate B2 is **PASS for one small IPv4/UDP packet on this physical Android device using the isolated Kotlin test fixture**.

It does not establish:
- packet behavior at, near, or above MTU;
- behavior under receiver pressure or burst traffic;
- repeated attach/write/detach lifecycle safety;
- a positive short-write outcome or whether such an outcome is possible;
- JNI borrowed-FD behavior;
- production packet-pump correctness or whether its offset-resume branch should change;
- a real SoftEther server connection.

No production packet pump, SoftEther JNI, TLS policy, or production service code was changed by this test.

## Evidence files retained by operator

The operator reports retaining the raw files under:

`C:\SoftEtherTest\tun-packet-delivery-2026-12-21\`

- `tun-packet-delivery-report.txt`
- `instrumentation-final.txt`
- `tun-packet-logcat.txt`
- `tun-packet-wide-logcat.txt`
- `instrumentation-attempt-1.txt`
- `install-result.txt`
- `uninstall-install-verify.txt`
- `consent-approved.png`

Reported SHA-256 values:

| Evidence file | SHA-256 |
|---|---|
| install-result.txt | `d97c0931a00b92c113aba055d628e769d7c7b02018b5aadc1ae544bb6efceb5e` |
| uninstall-install-verify.txt | `71ae22e767d7f669afe083a9b54291e93a33832cbeb6195057da2c9f498e8687` |
| instrumentation-attempt-1.txt | `54f81eca67f4519dc370d63cd1ec22f9f12dc5fd6a5f9883e154ed483d7010ac` |
| instrumentation-final.txt | `6b2664ef21cfca4c7c828fa8d238ec605a366e8c8d9bb0583953762e61ef389d` |
| tun-packet-logcat.txt | `08636bdaf1a71e8e5215fecac807fd32deef424bcdd53e2471037702010f3433` |
| tun-packet-wide-logcat.txt | `27f4a39401498ce647eb60aa3e5480a0435eae0d061b549377de1ab3bbc29e6a` |

These files remain on the operator's workstation; this repository report records the supplied evidence and hashes, it does not claim those raw files were uploaded here.
