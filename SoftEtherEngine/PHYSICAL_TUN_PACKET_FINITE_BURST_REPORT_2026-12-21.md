# Physical TUN Finite-Burst Probe Report — 2026-12-21

**Result: PHYSICAL PASS (1 test)**  
**Device:** ADB serial `5585fecc`, Android SDK 33, `arm64-v8a`  
**Test:** `vn.unlimit.softether.engine.consumer.TunPacketFiniteBurstProbeTest`  
**Method:** `pausedReceiverGetsAllSixteenPacketsInOrderAfterFiniteBurst`

## 1. Artifact integrity

The operator verified all three hashes:

| Artifact | SHA-256 | Result |
|---|---|---|
| API29 ZIP | `f795e0e43913305c08e803839fdd578eb8e2ed20310bdf47f5a7fefe75efb209` | Match |
| Consumer APK | `f64342f4091304ee76213c147bb90f86f96da5aacdefa676bdd208445d2b0a82` | Match |
| AndroidTest APK | `c4384caba0a130643d7c0fd91ca37a8fccc2aed42a553ea25b3eda75595e9ce6` | Match |

The exact test class descriptor and method were found in `classes3.dex`.

## 2. Installation and consent

The first Consumer install attempt failed with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`. The operator stopped immediately; no package was removed at that point.

After explicit authorization limited to these two packages on device `5585fecc`, both were uninstalled successfully and reinstalled successfully:

- `vn.unlimit.softether.engine.consumer.api29`
- `vn.unlimit.softether.engine.consumer.api29.test`

No other package was removed and the main VpnM Pro app data was not touched.

The first instrumentation attempt failed its precondition because VPN consent had not yet been granted. The operator approved only Android's standard VPN `Connection request` UI, stopped the temporary test tunnel, and reran the filtered test. TLS policy remained **Standard validation**; certificate verification was not disabled. No VPN server or supplied server profile was used because this is a local TUN test.

## 3. Final instrumentation result

Command:

```sh
adb -s 5585fecc shell am instrument -w -e class vn.unlimit.softether.engine.consumer.TunPacketFiniteBurstProbeTest vn.unlimit.softether.engine.consumer.api29.test/androidx.test.runner.AndroidJUnitRunner
```

Final output:

```text
vn.unlimit.softether.engine.consumer.TunPacketFiniteBurstProbeTest:.

Time: 0.407

OK (1 test)
```

The earlier consent-precondition failure is setup history, not the final test result.

## 4. Packet evidence

- UDP receiver bound on port `42655`.
- Requested receive buffer: `262144` bytes.
- Effective receive buffer reported by Android: `524288` bytes.
- Sixteen IPv4/UDP packets were injected while the application receiver was paused.
- Every packet used one `Os.write()`: requested length `156`, returned length `156`.
- After receiver resume, all sequence numbers `1..16` were received in order.
- Every received datagram had source `10.203.0.2:42003` and payload length `128`.
- The 300 ms duplicate-observation window completed with `BURST_DUPLICATE_WINDOW_CLEAR`.

The test assertions also checked deterministic payload contents, exact length, source address/port, ordering, and absence of an extra datagram. The passing instrumentation result means those assertions did not fail. Payload bytes were not printed to Logcat.

## 5. TUN lifecycle evidence

The final-run system log records:

- `tun0` added;
- address `10.203.0.1/32`;
- MTU `1400`;
- VPN established by `vn.unlimit.softether.engine.consumer.api29`, OwnerUid `10354`;
- `tun0` removed and VPN state changed to DISCONNECTED;
- instrumentation completed with `1 tests, 0 failed, 0 ignored`.

The uploaded full Logcat evidence is available in the conversation attachment; the operator's complete local evidence directory is:

`C:\SoftEtherTest\tun-finite-burst-2026-12-21\`

The operator supplied these raw evidence-file SHA-256 values:

| File | SHA-256 |
|---|---|
| `blocked-install-report.txt` | `c4fbb5ad80796fc6062daf3a0320cbae007bd4cb8ec14832c9c9aba7bcd3bdb6` |
| `burst-tag-logcat.txt` | `d0fccf3d7d27260d461713231a15d512028a9bebb3365d4cce3e1a60986ce2d2` |
| `burst-wide-logcat.txt` | `9f7e8e5d9fc7a9e1a2ceaaaa9aaa649aed6d0f4e237bacf150be77a5c4188c65` |
| `full-logcat.txt` | `1a5a0fdcfc50fc88bb04c3f3f33361ee929b55dc709cf0dd2796830711800b86` |
| `install-consumer-after-authorization.txt` | `c4aa470acafcf8576c15b0f0b5ae7e852d1ec5413372d0e6a9272e788e1306d3` |
| `install-consumer.txt` | `fd677b5a89d12ea5d3d57b83aa4cee0d42628857a32d1524b641ec583fcf3b59` |
| `install-test-after-authorization.txt` | `c4aa470acafcf8576c15b0f0b5ae7e852d1ec5413372d0e6a9272e788e1306d3` |
| `instrumentation-attempt-1.txt` | `fe8dcdd5f411dced55a04d911586f2bc2b1fb2c75a2f734b6fb92d49e5b95545` |
| `instrumentation-final.txt` | `f3a02a7d30a3427863f77343ef1560ded39648e42c7286e6146f3ddb032af9dd` |
| `uninstall-consumer-authorized.txt` | `df5f678c3e897e8db27b8c5de5ae1938a25aa084aeee89a1a44958f104316b3d` |
| `uninstall-test-authorized.txt` | `df5f678c3e897e8db27b8c5de5ae1938a25aa084aeee89a1a44958f104316b3d` |

These hashes are operator-supplied evidence metadata; the raw workstation files were not uploaded into the repository.

## 6. Scope and limitations

**What this PASS establishes:** on this device and configuration, a conservative finite batch of 16 complete IPv4/UDP packets survived a temporarily paused app-level UDP receiver. All 16 TUN writes returned their full requested length; all 16 datagrams were subsequently received in order and matched the test's content/source/length assertions, with no extra datagram in the 300 ms observation window.

**What it does not establish:**

- UDP receive-queue capacity under high pressure or stress;
- general or unbounded losslessness;
- TUN write backpressure;
- positive short-write semantics;
- JNI descriptor handling;
- production packet-pump correctness;
- repeated attach/write/detach lifecycle safety;
- real SoftEther server connectivity.

No production packet pump, JNI, TLS, or native SoftEther code was changed by this test.

## 7. Next gate

Proceed to a separately attributable, bounded receiver-pressure characterization only after reviewing this result. Keep packet-write results and UDP delivery/drop observations separate. The later lifecycle barrier test remains its own gate. Do not alter production packet-pump behavior based on this finite-burst PASS alone.
