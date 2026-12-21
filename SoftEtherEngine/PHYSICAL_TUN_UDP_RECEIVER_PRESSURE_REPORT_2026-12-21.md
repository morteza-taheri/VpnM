# Physical TUN UDP Receiver-Pressure Probe Report — 2026-12-21

**Result: JUnit PASS (1 test) / characterization completed; delivery was NOT lossless**  
**Device:** ADB serial `5585fecc`, model `2201117TG`, Android SDK 33, `arm64-v8a`  
**Test:** `vn.unlimit.softether.engine.consumer.TunUdpReceiverPressureProbeTest`  
**Method:** `characterizesPausedUdpReceiverAtThreeFiniteBatchSizes`

## 1. Artifact integrity

The operator verified all three hashes before installation:

| Artifact | SHA-256 | Result |
|---|---|---|
| API29 ZIP | `358c4b47d047a64e218e861231fe4a107560bf03abc7432c4ffc5f7d536544ce` | Match |
| Consumer APK | `25c1b9efc6c78b6df53ad3c488fb39403a7ca63b952506ba589c7645353548ef` | Match |
| AndroidTest APK | `5a56605850437ac1a3a6efadb04ea1ee9d1c0ee22199cafe8380570a678f8a26` | Match |

`classes3.dex` contained `TunUdpReceiverPressureProbeTest`, `characterizesPausedUdpReceiverAtThreeFiniteBatchSizes`, `VpnMTunPressureProbe`, and `PRESSURE_TIER_SUMMARY`.

## 2. Installation and consent

The first Consumer install attempt failed with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`. Installation was stopped immediately and no package was removed at that point.

After separate explicit authorization limited to these two packages on device `5585fecc`, they were uninstalled in this order and reinstalled successfully:

1. `vn.unlimit.softether.engine.consumer.api29.test` — uninstall `Success`
2. `vn.unlimit.softether.engine.consumer.api29` — uninstall `Success`
3. `consumer-debug.apk` — `Performing Streamed Install` / `Success`
4. `consumer-debug-androidTest.apk` — `Performing Streamed Install` / `Success`

No other package was removed and VpnM Pro data was not touched.

The first instrumentation attempt failed its precondition because VPN consent had not been granted. Consent was obtained only through Android's standard `Connection request` UI. The temporary app-started tunnel was stopped before the final run. TLS certificate policy remained **Standard validation**; certificate verification was not disabled. No VPN server or supplied server profile was used because this is a local TUN test.

## 3. Final instrumentation result

Command:

```sh
adb -s 5585fecc shell am instrument -w -e class vn.unlimit.softether.engine.consumer.TunUdpReceiverPressureProbeTest vn.unlimit.softether.engine.consumer.api29.test/androidx.test.runner.AndroidJUnitRunner
```

Final output:

```text
vn.unlimit.softether.engine.consumer.TunUdpReceiverPressureProbeTest:.

Time: 0.932

OK (1 test)
```

The earlier consent-precondition failure is setup history, not the final result.

## 4. Per-tier measurements

The test used three fresh local UDP receivers, one per tier. Requested receive buffer was `4096` bytes for every tier; Android reported an effective receive buffer of `8192` bytes for every tier. All packets used one synchronous `Os.write()` with requested `156` bytes; every write returned `156` bytes. No `PRESSURE_TUN_WRITE_FAILED` record was emitted, so short writes = 0 and failed writes = 0 for all tiers.

| Tier | Packets | Full writes | Received | Missing | Delivery | Arrival order | Missing sequence IDs | Duplicates | Out of order | Malformed | Unexpected |
|---|---:|---:|---:|---:|---:|---|---|---:|---:|---:|---:|
| 1 | 16 | 16 | 7 | 9 | 43.75% | `[1, 2, 3, 4, 5, 6, 7]` | `8..16` | 0 | 0 | 0 | 0 |
| 2 | 64 | 64 | 7 | 57 | 10.94% | `[17, 18, 19, 20, 21, 22, 23]` | `24..80` | 0 | 0 | 0 | 0 |
| 3 | 256 | 256 | 7 | 249 | 2.73% | `[81, 82, 83, 84, 85, 86, 87]` | `88..336` | 0 | 0 | 0 | 0 |

Totals across all three tiers: 336 packets written, 21 received, **315 missing** (6.25% end-to-end delivery).

Receiver ports and sources:

| Tier | Receiver port | Observed source | Payload length |
|---|---:|---|---:|
| 1 | `37349` | `10.203.0.2:42004` | 128 |
| 2 | `37061` | `10.203.0.2:42004` | 128 |
| 3 | `49833` | `10.203.0.2:42004` | 128 |

For every tier, only the first seven sequence numbers of the batch were observed, in order, with zero duplicates, zero out-of-order records, zero malformed datagrams, and zero unexpected/cross-tier datagrams. The tier summaries reported `missing` and exact `missingSeq` values as recorded in `pressure-logcat.txt`.

## 5. TUN lifecycle evidence

The same run's system Logcat records:

- `tun0` added;
- address `10.203.0.1/32`;
- MTU `1400`;
- VPN established by `vn.unlimit.softether.engine.consumer.api29`, OwnerUid `10356`;
- `tun0` removed and VPN state changed to `DISCONNECTED`;
- instrumentation completed with `1 tests, 0 failed, 0 ignored`.

## 6. Interpretation and disposition

**JUnit / characterization disposition: PASS.** The bounded characterization completed without malformed, duplicate, unexpected datagrams or incomplete TUN writes, and emitted all three tier summaries.

**Delivery disposition: NOT lossless.** Every packet was accepted by the TUN write path with a full-length return, yet only 7 of 16, 7 of 64, and 7 of 256 packets reached the paused local UDP receiver after resume. This is an end-to-end delivery deficit measurement under the configured paused-receiver and 8192-byte effective-buffer conditions. It does not identify the exact loss point and is not proof of a specific kernel socket-queue overflow count; this probe has no `SO_RXQ_OVFL` counter.

**Scope limits:** this is Kotlin instrumentation only. It does not test JNI, production packet-pump behavior, positive short-write recovery, sustained/unbounded load, repeated lifecycle, or real SoftEther server connectivity. No production packet pump, JNI, TLS, or native SoftEther code was changed.

## 7. Evidence

Local evidence directory:

`C:\SoftEtherTest\tun-udp-pressure-2026-12-21\`

| File | SHA-256 |
|---|---|
| `blocked-install-report.txt` | `7dbf26dd401b8f257f4ada6d90040f2da20c8503419fca131bab4fae02a67637` |
| `full-logcat.txt` | `549d2d9ac75d282df99068cf96d77b89631c560ba4d28d7dfcacedff3765fc2f` |
| `install-consumer-after-authorization.txt` | `c4aa470acafcf8576c15b0f0b5ae7e852d1ec5413372d0e6a9272e788e1306d3` |
| `install-consumer.txt` | `6ed4344fbafe5e28168583f85c17fdc0d2320e5efcb1267184e7fc6765390f66` |
| `install-test-after-authorization.txt` | `c4aa470acafcf8576c15b0f0b5ae7e852d1ec5413372d0e6a9272e788e1306d3` |
| `instrumentation-attempt-1.txt` | `2ec38d7459648fea73d9297bc0555b87ded44f79933ad2a2f451b401c2d63e69` |
| `instrumentation-final.txt` | `8570fe5367bd4abe3172b6fc0b75c386154e1bc095c6d6eef8f62635c5f2fb27` |
| `pressure-logcat.txt` | `426926a2871bd10edae36144893772c477a83b9bcb1ee38a6ec68d7d7d383a17` |
| `pressure-wide-logcat.txt` | `85d5a4741fa4711bc81366b90905234cc279ba4a2f7706a45f681eb0e3f38784` |
| `uninstall-consumer-authorized.txt` | `df5f678c3e897e8db27b8c5de5ae1938a25aa084aeee89a1a44958f104316b3d` |
| `uninstall-test-authorized.txt` | `df5f678c3e897e8db27b8c5de5ae1938a25aa084aeee89a1a44958f104316b3d` |

These hashes are operator-supplied evidence metadata; the raw workstation files were not uploaded into the repository.

## 8. Next gate

The separate lifecycle barrier gate remains next: request worker stop, wake a waiting worker, join the worker, and only then close the TUN descriptor, with real latch/barrier synchronization rather than timing sleeps. Do not change production packet-pump behavior based on this pressure characterization alone.
