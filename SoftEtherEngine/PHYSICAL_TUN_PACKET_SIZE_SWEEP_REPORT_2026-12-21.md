# Physical TUN Packet-Size Sweep Probe Report — 2026-12-21

**Result: PASS — Kotlin-only packet-size sweep across five legal IPv4/UDP sizes, including the configured MTU boundary.**

## Device and verified artifacts

- ADB serial: `5585fecc`
- Android SDK: 33
- ABI: `arm64-v8a`
- Reported full ZIP SHA-256: `4e32847256fd41e556a189649580c80dbab4040d877d120030799ec7b4c12670`
- Consumer APK SHA-256: `a888a1a62ce552847d8953cb10c13c21570180da00a8dde0c316e8497daf3081`
- AndroidTest APK SHA-256: `7949c0d0a63cf9097609019defbeab59524717deff482a12115613a1c5baefb9`

The operator verified that the downloaded ZIP and both extracted APK hashes match these values. The AndroidTest APK DEX inspection found `TunPacketSizeSweepProbeTest` in `classes3.dex`; the tested method is `oneWritePerPacketDeliversExactPayloadAcrossLegalSizesIncludingMtu`.

Artifact source: workflow run [50752232976](https://github.com/morteza-taheri/VpnM/actions/runs/50752232976), artifact ID `17417580477`.

## Installation and consent sequence

The initial Consumer install attempt stopped with:

```text
INSTALL_FAILED_UPDATE_INCOMPATIBLE: Existing package signatures do not match
```

No package was uninstalled during that failed attempt. After explicit authorization, only these two packages were removed and reinstalled:

- `vn.unlimit.softether.engine.consumer.api29`
- `vn.unlimit.softether.engine.consumer.api29.test`

Both uninstall operations and both subsequent installs returned `Success`. No other package was removed.

The first instrumentation attempt stopped at the test's VPN-consent precondition:

```text
VPN consent is not granted; run TunDescriptorProbeTest consent flow first
```

The operator then granted consent through Android's standard `Connection request` UI. The supplied test connection hints were populated with the operator's values (TLS hostname/SNI `vpn.example.net`, Virtual Hub `VPNGATE`, username `vpn`, anonymous authentication, port 443). TLS policy remained **Standard validation**; certificate verification was not disabled. The temporary app-started tunnel was stopped before the final instrumentation run.

No remote VPN server was required for this local TUN test; supplied server profiles and server screenshot were not used.

## Test invocation and final result

```sh
adb shell am instrument -w -e class vn.unlimit.softether.engine.consumer.TunPacketSizeSweepProbeTest vn.unlimit.softether.engine.consumer.api29.test/androidx.test.runner.AndroidJUnitRunner
```

Final output:

```text
vn.unlimit.softether.engine.consumer.TunPacketSizeSweepProbeTest:.

Time: 0.429

OK (1 test)
```

The earlier consent-precondition failure is retained as an environment/setup event, not counted as the final test result. The final run after standard consent passed.

## Packet sizes and assertions

The test injected five valid IPv4/UDP packets with UDP payload lengths:

| UDP payload | IPv4 total length | Classification |
|---:|---:|---|
| 16 bytes | 44 bytes | Small |
| 64 bytes | 92 bytes | Small |
| 512 bytes | 540 bytes | Mid-sized |
| 1200 bytes | 1228 bytes | Near MTU |
| 1372 bytes | 1400 bytes | Exactly configured MTU |

The fixture configured TUN MTU 1400. Each packet was submitted with exactly one `Os.write()`; the test did not retry or write a suffix. The test's assertions cover:

- full-packet write return for every packet;
- exact UDP payload content and length;
- expected source address and source port;
- ordered receipt of all five datagrams;
- no extra datagram during the bounded 300 ms duplicate-observation window.

The operator's final `OK (1 test)` means none of these assertions failed. The test does not print the payload bytes to Logcat, so this report does not claim independently displayed payload values.

## Corroborating Logcat

The supplied final-run Logcat records:

```text
11:27:09.178 TestRunner: started: oneWritePerPacketDeliversExactPayloadAcrossLegalSizesIncludingMtu(...)
11:27:09.195 EthernetTracker: onInterfaceAdded, iface: tun0
11:27:09.204 VpnJni: Address added on tun0: 10.203.0.1/32
11:27:09.208 ConnectivityService: registerNetworkAgent ... MTU: 1400 ... sessionId=VpnM TUN descriptor probe
11:27:09.211 Vpn: Established by vn.unlimit.softether.engine.consumer.api29 on tun0
11:27:09.551 EthernetTracker: onInterfaceRemoved, iface: tun0
11:27:09.559 PowerKeeper.Vpn: removed vpn iface: tun0
11:27:09.601 TestRunner: finished: oneWritePerPacketDeliversExactPayloadAcrossLegalSizesIncludingMtu(...)
11:27:09.605 TestRunner: run finished: 1 tests, 0 failed, 0 ignored
```

This corroborates TUN establishment at MTU 1400 and teardown around the passing instrumentation run. The detailed supplied Logcat also records the VPN network agent moving to CONNECTED and then DISCONNECTED.

## Scope and limitations

**Disposition: physical packet-size sweep PASS for the five tested legal packet sizes, including an IPv4 total length exactly equal to MTU 1400.**

This evidence does not establish:

- behavior for packets larger than MTU;
- receiver queue pressure or burst behavior;
- repeated attach/write/detach lifecycle safety;
- positive short-write behavior or whether it can occur on this descriptor/kernel;
- JNI borrowed-FD behavior;
- production packet-pump correctness or whether its offset-resume branch should change;
- a real SoftEther server connection.

No production packet pump, SoftEther JNI, production service, or TLS implementation was changed. Keep production packet-pump semantics unchanged pending evidence from the separate pressure/lifecycle/JNI gates.

## Evidence retained by operator

The operator reports retaining the evidence under:

`C:\SoftEtherTest\tun-packet-size-sweep-2026-12-21\`

- `tun-packet-size-sweep-report.txt`
- `instrumentation-final.txt`
- full and filtered Logcat files
- install/authorization logs
- first instrumentation attempt output
- consent screenshot

Reported SHA-256 values:

| Evidence file | SHA-256 |
|---|---|
| blocked-install-report.txt | `c362f22b4f034e24be48b2283d35d54a880b5eb9f0e48cab662617ffeeb2bc06` |
| full-logcat.txt | `bc8968fc836de316cf77b7a851897e2c208172d33453c6a31d1401bc60e92e4c` |
| install-after-authorization.txt | `7ed8077e18ea1232bc80f6cf16f0e955db5bfc14dab4220ae2251853311aa9fb` |
| install-consumer.txt | `65b5e881ce1590d34f4f4e555276f5d44b77c5f80a4ba3e5c7159975b5513995` |
| instrumentation-attempt-1.txt | `81aefa20cda0e3bf53cfb6b64de4017fa04125b419fb967c14afaa491db81a5d` |
| instrumentation-final.txt | `19886abbeeaaa41ecbcc46bee4f8590fe64c416a193172bfc47621743f2b2d40` |
| tun-size-logcat.txt | `af2b530d055c73e6daf31ebf9e362f9b3a1db23dfb5a2c20f9049407873c6280` |
| tun-size-wide-logcat.txt | `2508afe89e6193be80c18ea996a39d5b6f74668c6920f1cc842aed08a0f02c64` |
| uninstall-authorized.txt (operator-supplied value is 62 hex characters; incomplete SHA-256) | `40db05e6ad620e56fd613981af018edb5bfc14dab4220ae2251853311aa9fb` |

The raw evidence remains on the operator's workstation. This repository report records the supplied results and hash strings; it does not claim that the raw files were uploaded to the repository. **Hash integrity note:** the supplied `uninstall-authorized.txt` digest contains only 62 hexadecimal characters, so it is not a complete SHA-256 value and has not been represented as a verified 64-character digest. The operator can provide the corrected digest if exact hash verification is required.
