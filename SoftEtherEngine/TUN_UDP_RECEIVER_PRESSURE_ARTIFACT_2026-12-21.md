# TUN UDP receiver-pressure probe — API29 artifact handoff

**Date:** 2026-12-21  
**Branch:** `feature/softether-native-engine`  
**Source commit:** `99116a1b496ea0a01f014232785c374403f44a84`  
**Workflow:** [SoftEther official JNI build](https://github.com/morteza-taheri/VpnM/actions/runs/50767861441)  
**Workflow result:** SUCCESS — API24 arm64, API29 arm64, and API29 diagnostics jobs completed successfully.

## Artifact identity

- Name: `softether-official-runtime-api29-arm64`
- Artifact ID: `17424021294`
- Artifact ZIP SHA-256: `358c4b47d047a64e218e861231fe4a107560bf03abc7432c4ffc5f7d536544ce`
- Expires: 2027-01-04 09:20:42 UTC
- ZIP contents include `consumer-debug.apk`, `consumer-debug-androidTest.apk`, `official-runtime-release.aar`, and arm64 native libraries.

Extracted APK hashes:

- Consumer APK: `25c1b9efc6c78b6df53ad3c488fb39403a7ca63b952506ba589c7645353548ef`
- AndroidTest APK: `5a56605850437ac1a3a6efadb04ea1ee9d1c0ee22199cafe8380570a678f8a26`

The AndroidTest APK was inspected after extraction. DEX `classes3.dex` contains:

- `vn/unlimit/softether/engine/consumer/TunUdpReceiverPressureProbeTest`
- `characterizesPausedUdpReceiverAtThreeFiniteBatchSizes`
- Log tag `VpnMTunPressureProbe`

The API29 main build job and all its steps completed successfully, including official Cedar/Mayaqua/JNI build, APK/AAR packaging checks, manifest verification, and artifact upload.

## Install and run

Use only the two test packages:

- `vn.unlimit.softether.engine.consumer.api29`
- `vn.unlimit.softether.engine.consumer.api29.test`

Verify both APK hashes locally before installation. If installation reports `INSTALL_FAILED_UPDATE_INCOMPATIBLE`, stop and report it. Do not uninstall either package unless separately and explicitly authorized for this new artifact. Do not clear VpnM Pro data or remove unrelated packages.

If Android requests VPN permission, approve only through the standard Android VPN consent UI. Keep all TLS certificate-validation settings unchanged; this probe does not use TLS or a VPN server.

Run the filtered instrumentation test:

```powershell
adb -s 5585fecc shell am instrument -w -e class vn.unlimit.softether.engine.consumer.TunUdpReceiverPressureProbeTest vn.unlimit.softether.engine.consumer.api29.test/androidx.test.runner.AndroidJUnitRunner
```

Capture the complete instrumentation output and Logcat filtered for `VpnMTunPressureProbe`, plus TUN interface establishment/removal lines.

## How to interpret the result

The test characterizes three bounded receiver-paused batches (16, 64, 256 packets). It records every full TUN write and independently records the UDP datagrams observed, including arrival order and exact missing sequence IDs.

A missing datagram is a measured delivery deficit, not proof of a specific kernel socket-queue overflow point. There is no `SO_RXQ_OVFL` counter in this probe. `OK (1 test)` means the characterization completed without malformed, duplicate, unexpected datagrams or incomplete TUN writes; it does **not** imply zero missing datagrams. Read each `PRESSURE_TIER_SUMMARY`.

This is Kotlin instrumentation only. It does not test JNI, production packet-pump behavior, positive short writes, sustained high-rate load, repeated lifecycle, or a real VPN server. Do not change production code based on this result alone.

## Physical result — 2026-12-21

Physical execution completed on device `5585fecc` (Android SDK 33, `arm64-v8a`) with the verified APKs above. The final filtered instrumentation result was:

```text
vn.unlimit.softether.engine.consumer.TunUdpReceiverPressureProbeTest:.

Time: 0.932

OK (1 test)
```

This is a characterization PASS, not a lossless-delivery PASS. Requested receive buffer was `4096` bytes and effective buffer was `8192` bytes in every tier. Every TUN write returned `156/156` bytes; no short or failed writes were logged.

| Tier | Expected | Full writes | Received | Missing | Arrival order |
|---|---:|---:|---:|---:|---|
| 1 | 16 | 16 | 7 | 9 (`8..16`) | `[1..7]` |
| 2 | 64 | 64 | 7 | 57 (`24..80`) | `[17..23]` |
| 3 | 256 | 256 | 7 | 249 (`88..336`) | `[81..87]` |

Across all tiers: 336 packets written, 21 received, 315 missing. Duplicates, out-of-order, malformed, and unexpected datagrams were all `0`. Every observed datagram had source `10.203.0.2:42004` and payload length `128`.

The first install attempt failed with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`; installation stopped until separate explicit authorization limited to the two API29 test packages was provided. Consent was granted only through the standard Android VPN consent UI. TLS policy remained Standard validation. No VPN server was used.

Full report: [PHYSICAL_TUN_UDP_RECEIVER_PRESSURE_REPORT_2026-12-21.md](PHYSICAL_TUN_UDP_RECEIVER_PRESSURE_REPORT_2026-12-21.md)

**Status:** SOURCE COMMITTED / API24+API29 CI SUCCESS / API29 ARTIFACT DOWNLOADED AND HASHED / TEST CLASS AND METHOD VERIFIED IN DEX / PHYSICAL RUN COMPLETE — JUnit PASS, CHARACTERIZATION COMPLETE, DELIVERY NOT LOSSLESS (315/336 missing). No production code changed; lifecycle barrier remains the next gate.
