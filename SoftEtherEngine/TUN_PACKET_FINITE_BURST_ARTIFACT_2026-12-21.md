# TUN Finite-Burst Probe — API29 CI Artifact and Physical Test Instructions

**Source commit:** `15d24bff6555248efa31e1a27a022f52c0f7049c`  
**Branch:** `feature/softether-native-engine`  
**Physical status:** PASS on device `5585fecc` (1 test); full result and limits: [physical report](PHYSICAL_TUN_PACKET_FINITE_BURST_REPORT_2026-12-21.md).

## CI evidence

Workflow run [50756535208 — SoftEther official JNI library build-inclusion POC](https://github.com/morteza-taheri/VpnM/actions/runs/50756535208) completed successfully. Its API29 build job `build-official-jni (29, arm64-android-api29, false)` passed all steps, including the standalone Android library and consumer APK build, AndroidTest packaging, manifest verification, and artifact upload.

The API29 comparison workflow [50756535235](https://github.com/morteza-taheri/VpnM/actions/runs/50756535235) also passed; it is not the VpnM instrumentation artifact and must not be used for this test.

Selected VpnM artifact:

- Name: `softether-official-runtime-api29-arm64`
- Artifact ID: `17418877830`
- Workflow run: `50756535208`
- GitHub artifact digest: `sha256:f795e0e43913305c08e803839fdd578eb8e2ed20310bdf47f5a7fefe75efb209`
- Download: open the [workflow run](https://github.com/morteza-taheri/VpnM/actions/runs/50756535208), then download `softether-official-runtime-api29-arm64`.
- Expiration reported by GitHub: 2027-01-04 08:08:34 UTC.

The downloaded ZIP's SHA-256 was independently calculated in the inspection environment and matched GitHub's artifact digest:

```text
f795e0e43913305c08e803839fdd578eb8e2ed20310bdf47f5a7fefe75efb209
```

## Extracted APK hashes

| File | SHA-256 |
|---|---|
| `consumer-debug.apk` | `f64342f4091304ee76213c147bb90f86f96da5aacdefa676bdd208445d2b0a82` |
| `consumer-debug-androidTest.apk` | `c4384caba0a130643d7c0fd91ca37a8fccc2aed42a553ea25b3eda75595e9ce6` |

Both APKs were extracted from the selected ZIP. The AndroidTest APK contains `classes.dex`, `classes2.dex`, and `classes3.dex`. DEX string inspection confirmed the exact class descriptor:

```text
Lvn/unlimit/softether/engine/consumer/TunPacketFiniteBurstProbeTest;
```

The test method is:

```text
pausedReceiverGetsAllSixteenPacketsInOrderAfterFiniteBurst
```

The artifact also contains the official runtime AAR and arm64 native libraries (`libcedar.so`, `libmayaqua.so`, `libvpnm_softether_official.so`).

## Physical device procedure

Target previously used for these probes: ADB serial `5585fecc`, Android SDK 33, `arm64-v8a`. Reconfirm the connected device before installation.

1. Download the selected artifact from the workflow run and extract the two APKs.
2. Verify both APK hashes against the table above before installing.
3. Install Consumer first, then AndroidTest:

```sh
adb -s 5585fecc install -r consumer-debug.apk
adb -s 5585fecc install -r consumer-debug-androidTest.apk
```

**Signature safety:** if either install reports `INSTALL_FAILED_UPDATE_INCOMPATIBLE`, stop immediately. Do not uninstall or clear data for either package unless the operator separately authorizes the exact package names. The expected package names are `vn.unlimit.softether.engine.consumer.api29` and `vn.unlimit.softether.engine.consumer.api29.test`.

4. If the instrumentation reports that VPN consent is not granted, obtain consent only through Android's standard `VpnService.prepare()` / `Connection request` UI. Do not bypass the platform prompt. Keep TLS certificate policy unchanged; this local TUN test does not require a VPN server or TLS connection.
5. Run only the filtered test:

```sh
adb -s 5585fecc shell am instrument -w -e class vn.unlimit.softether.engine.consumer.TunPacketFiniteBurstProbeTest vn.unlimit.softether.engine.consumer.api29.test/androidx.test.runner.AndroidJUnitRunner
```

6. Capture the complete instrumentation output and Logcat for tag `VpnMTunBurstProbe`, plus Android VPN interface lifecycle messages.

## What the test does

- Binds a local UDP receiver before TUN establishment.
- Leaves the receiver paused until all 16 packets have been injected.
- Requests a 256 KiB UDP receive buffer and logs the effective buffer size reported by Android.
- Sends 16 IPv4/UDP packets with 128-byte deterministic, sequence-tagged payloads.
- Performs exactly one `Os.write()` per full IP packet and logs requested/returned byte counts and monotonic timestamps.
- Resumes the receiver and checks all 16 datagrams in order, including exact payload, length, source address, and source port.
- Checks for an extra datagram during a 300 ms duplicate-observation window.

This is a deliberately conservative finite burst (not a high-pressure stress test). It characterizes whether a small batch survives while the app-level UDP receiver is not draining its socket. It does not establish queue capacity under stress, general losslessness, positive short-write behavior, JNI descriptor handling, production packet-pump correctness, or repeated lifecycle safety.

No production packet pump, JNI, TLS, or native SoftEther behavior is exercised by this Kotlin-only test.


## Physical execution result — 2026-12-21

The operator verified the ZIP and both APK hashes above, confirmed the filtered test class/method in `classes3.dex`, and executed the test on ADB serial `5585fecc` (Android SDK 33 / arm64-v8a).

The first install attempt reported `INSTALL_FAILED_UPDATE_INCOMPATIBLE` and was stopped. After explicit authorization limited to the two named Consumer packages, both were uninstalled and reinstalled successfully. No other package was removed and VpnM Pro data was not touched. The first instrumentation attempt failed only because VPN consent had not yet been granted; consent was then granted through Android's standard UI. TLS validation remained Standard.

Final instrumentation output:

```text
vn.unlimit.softether.engine.consumer.TunPacketFiniteBurstProbeTest:.

Time: 0.407

OK (1 test)
```

The physical log records 16 one-shot TUN writes (156 requested / 156 returned), followed by 16 ordered UDP datagrams from `10.203.0.2:42003`, each with 128-byte payload, and a clear 300 ms duplicate window. The receiver's requested/effective buffer sizes were 262144/524288 bytes. TUN interface establishment and teardown were observed.

**Interpretation:** this is a PASS for the conservative 16-packet paused-receiver batch only. It is not a high-pressure queue-capacity test and does not prove general losslessness, short-write behavior, JNI, production packet-pump correctness, or repeated lifecycle safety. No production code was changed. See the linked physical report for complete operator evidence and hashes.
