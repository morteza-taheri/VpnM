# Physical TUN Descriptor Probe Report — 2026-12-21

**Result: PASS — Gate B1 only.** The isolated Consumer instrumentation test established a real Android VPN TUN interface, passed the descriptor validity/ownership assertions, and closed the descriptor through the Kotlin Service owner.

## Device and artifacts

- ADB serial: `5585fecc`
- Android: SDK 33, ABI `arm64-v8a`
- Device properties previously captured for this serial: `ro.product.device=spes`, fingerprint `Redmi/spesn_global/spesn:13/TKQ1.221114.001/V14.0.2.0.TGKMIXM:user/release-keys`.
- The operator's report labels the handset “Redmi Note 10 / 2201117TG”. This conflicts with the model/codename evidence already captured: model `2201117TG` and codename `spes` correspond to Redmi Note 11. For technical tracking, use serial + device properties/codename, not the inconsistent marketing label.
- Consumer APK SHA-256: `503dcbf32fe4c154a407f0b57aa7412e37e1520098a3b080ee046e4b4ecd60f9`.
- AndroidTest APK SHA-256: `78ab8186bd777b9063279e34d3a4d5e4a83c8a35095c7fd037e37393fbfb2bb8`.
- Both match the CI-published artifact hashes.

## Installation and consent

The initial `adb install -r` attempts failed with `INSTALL_FAILED_UPDATE_INCOMPATIBLE` because the installed packages used different signing keys. After explicit user authorization, only these two packages were uninstalled and reinstalled:

- `vn.unlimit.softether.engine.consumer.api29`
- `vn.unlimit.softether.engine.consumer.api29.test`

Both installs returned `Success`; the expected instrumentation runner was registered. The first two test attempts correctly stopped because VPN consent had not yet been granted. Consent was then granted once through Android's standard UI. TLS policy remained **Standard validation**; certificate verification was not disabled.

## Final instrumentation result

Command:

```sh
adb shell am instrument -w -e class vn.unlimit.softether.engine.consumer.TunDescriptorProbeTest vn.unlimit.softether.engine.consumer.api29.test/androidx.test.runner.AndroidJUnitRunner
```

Complete final instrumentation output:

```text
vn.unlimit.softether.engine.consumer.TunDescriptorProbeTest:.

Time: 0.102

OK (1 test)
```

The test performs:
- `VpnService.Builder.establish()` with address `10.203.0.1/32`, route `10.203.0.2/32`, MTU 1400.
- Real descriptor validity check.
- `Os.fstat()` and `Os.fcntlInt(F_GETFD)`.
- Confirms the Service still owns its `ParcelFileDescriptor`.
- Closes through the Kotlin owner and verifies the borrowed descriptor becomes invalid.

## Logcat evidence

The final run records:
- `added vpn iface: tun0`
- `Address added on tun0: 10.203.0.1/32`
- `Established by vn.unlimit.softether.engine.consumer.api29 on tun0`
- `onInterfaceRemoved, iface: tun0`
- `removed vpn iface: tun0`
- TestRunner finished the test; instrumentation reports `OK (1 test)`.

Non-fatal `netd` messages report that `tun0` no longer exists while network-agent teardown catches up after the owner closes the descriptor. The test passed and the interface removal was logged. These messages should remain in the evidence bundle; they are not by themselves proof of a persistent netd defect.

## Separate observation — do not conflate with Gate B1

The supplied Logcat also contains an earlier, separate attempt to start `OfficialSoftEtherTestVpnService` (session 1, host `example.com`) at approximately 10:14. It logged four successful `SOCKET_PROTECT_CALLBACK` calls, followed by:

- `SERVICE_TUN_CLOSE_SKIP ... ownershipReleased=true ... reason=no_owned_descriptor`
- `SERVICE_NATIVE_START_RETURN success=false ownerState=FAILED`
- `IllegalStateException: Official SoftEther native session did not reach configured state`
- `SERVICE_FAILURE_CLEANUP_RESULT stopped=true`

This is **not** the isolated `TunDescriptorProbeTest` execution and does not invalidate its PASS. It is also not enough, on its own, to diagnose a production defect: the context says a dummy start request was stopped, and no complete native/session trace was supplied. Preserve it as a separate SoftEther service-start/ownership observation and investigate with a controlled reproduction before changing production code.

## Scope and limitations

Gate B1 is **PASS on this device/build**. It proves real TUN establishment, FD checks, Kotlin ownership, and owner-driven close in this isolated test fixture.

It does **not** prove:
- writing an IP packet into the TUN;
- exact local UDP delivery or packet count;
- syscall short-write behavior;
- JNI borrowed-FD behavior;
- packet-pump correctness or the need to change `pending_ofs`;
- a real SoftEther server connection.

No production Packet Pump or SoftEther runtime code was changed by this test. The next gate is a Kotlin-only single-packet injection + local UDP receive prototype, before introducing JNI.
