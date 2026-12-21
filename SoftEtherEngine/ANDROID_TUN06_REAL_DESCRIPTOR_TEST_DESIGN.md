# TUN-06 — Real Android TUN Descriptor Packet-Boundary Test Design

**Status:** Gate B1 PASS; Gate B2 single-packet Kotlin TUN-to-local-UDP delivery PASS; Gate B3 packet-size sweep PASS through MTU 1400; finite-burst PASS; bounded UDP receiver-pressure characterization PHYSICAL PASS (JUnit) with measured delivery deficits (315/336 missing); lifecycle and JNI gates remain pending  
**Target device:** Redmi Note 11 (model 2201117TG, codename `spes`) / Android 13 / SDK 33 / arm64-v8a  
**Related acceptance evidence:** `PHYSICAL_ACCEPTANCE_REPORT_2026-12-21.md`  
**Scope:** measure real Android `VpnService.Builder().establish()` descriptor write semantics; do not infer them from the host fake adapter.

## 1. Why this test exists

The production-shared `VpnmPacketPumpDrain()` helper retains a BLOCK and advances an offset after a positive short `write()`. The deterministic host harness verifies that state machine under scripted writes. The physical B2 probe has now shown one tested small packet taking a full-length write and arriving as exactly one UDP datagram. That single observation does not establish whether other packet sizes or conditions can produce a positive short count, or whether a subsequent write would be interpreted as a second packet.

The separate physical TUN descriptor report now records one successful real descriptor establishment/close instrumentation run. This still does not exercise controlled packet sizes, packet delivery, native syscall return values, or a short-write boundary.

**Gate:** TUN-06 is partially implemented. Gate B1 (real descriptor establishment/ownership) and the initial Gate B2 one-packet Kotlin injection/delivery case have passed on the physical target. The passing B2 case proves one full-length `Os.write()` delivered exactly one matching local UDP datagram within the test's bounded duplicate window. It does not cover MTU boundaries, pressure, repeated lifecycle, JNI syscall measurement, or short-write behavior.

## 2. Relevant Linux/Android semantics to validate

A VPN TUN descriptor is a packet interface, not an ordinary byte stream. A userspace write injects an IP packet into the kernel network stack. The test must therefore record the exact return value and errno for each single packet write, and independently verify what packet(s) the receiving local socket observes.

Do not assume that POSIX stream-socket short-write rules apply. Do not assume a host `/dev/net/tun` result is identical to Android's VPNService descriptor. Do not split one packet into multiple writes in the test merely to force a condition: that would alter the behavior being measured.

## 2A. Kernel-source research update

The recorded model number `2201117TG` identifies the **Redmi Note 11**, not Redmi Note 10. Xiaomi's own Redmi Note 11 user guide lists model 2201117TG. Device references identify the product codename as `spes`; do not use the Redmi Note 10 / `mojito` kernel tree for this device.

A public Android 13 kernel source tree for `android_kernel_xiaomi_spes` was inspected:
- Source tree: https://github.com/parixxshit/android_kernel_xiaomi_spes/tree/13.0
- Kernel Makefile: Linux `4.19.157` (`VERSION=4`, `PATCHLEVEL=19`, `SUBLEVEL=157`).
- TUN implementation: https://github.com/parixxshit/android_kernel_xiaomi_spes/blob/13.0/drivers/net/tun.c

In that reference `tun.c`, `tun_chr_write_iter()` calls `tun_get_user()`. Successful packet paths return the original `total_len`; packet-copy paths use `copy_from_iter_full()`; validation/copy/allocation failures return negative errors. No positive-short success return was found in the inspected function. This supports the expectation that a normal successful packet write on this kernel family is all-or-error, not stream-style partial progress.

**Handset identity is now captured (2026-12-21):** `ro.product.device=spes`; fingerprint `Redmi/spesn_global/spesn:13/TKQ1.221114.001/V14.0.2.0.TGKMIXM:user/release-keys`; `uname -r=4.19.157-perf-g6f616c5d6762`; `/proc/version` reports the same release, vendor builder `builder@pangu-build-component-vendor-91402-cggt2-wj5t0-g376b`, clang 10.0.7, and build timestamp `Sat May 27 12:14:46 UTC 2023`. This matches the `spes` device family and Linux 4.19.157 base version of the inspected public tree. **It does not prove exact source provenance:** the vendor `-perf-...` release suffix has not been mapped to a public Git commit/configuration or reproducible build. The source analysis therefore remains family-level corroboration, not proof of the exact installed kernel implementation or real descriptor syscall result. The device identity capture gate is complete. The real TUN descriptor probe and one small-packet delivery case have passed; packet-size boundaries, pressure, and short-write behavior remain unmeasured. The previously requested identity commands were:

```sh
adb shell uname -r
adb shell cat /proc/version
adb shell getprop ro.product.device
adb shell getprop ro.build.fingerprint
```

TUN-06 should therefore assert full-length success or a negative error for each single packet write, and treat any positive short result as an unexpected high-priority failure. It must preserve that result and stop; it must not write the remainder as a second packet. The production-shared helper's offset-resume branch remains unchanged until the exact device kernel and real descriptor behavior are verified.

## 3. Proposed test topology

Use a dedicated instrumentation-only `VpnService` in the isolated consumer package, not the production VpnM service and not the existing SoftEther native session.

1. Request VPN consent through the standard Android flow.
2. Establish a minimal TUN with a private test address (for example `10.203.0.1/32`) and only the route needed for the test destination.
3. Bind a local UDP receiver socket on the device to a dedicated port and wait on a bounded latch.
4. Construct valid IPv4 + UDP packets with unique sequence IDs and deterministic payload lengths. Include:
   - small packet;
   - packet near a representative MTU;
   - packet at the configured MTU boundary;
   - packet above MTU (expected rejection/error path, not a partial success).
5. For each packet, call exactly one native `write(fd, packet, packet_length)` against the real ParcelFileDescriptor's borrowed FD. Record return value, errno (only meaningful when return is -1), requested length, packet ID, and monotonic timestamp.
6. Verify the UDP receiver gets exactly one datagram with the matching sequence ID and exact payload length for every successful full-packet write.
7. Repeat under bounded receive pressure: deliberately pause the UDP receiver while sending a finite batch, then resume it. Record each syscall independently; do not assume this necessarily creates TUN write backpressure.
8. Disconnect only after native/test worker completion, then close the Java-owned ParcelFileDescriptor.

The exact address/route and packet direction must be validated in a small prototype before treating this topology as executable. If local delivery through the test VPN route is blocked by Android routing or UID policy, use a separate controlled peer on the same device/network and document the alternate topology; do not weaken TLS or production VPN settings to make the test pass.

## 4. Native probe interface

Add a narrow JNI method to the test-only consumer runtime, not to the production SoftEther public JNI API. Suggested contract:

```text
writeTunPacketForTest(fd, packetBytes) -> {
  requestedLength,
  returnedLength,
  errno,
  elapsedRealtimeNanos
}
```

Requirements:
- Validate `fd >= 0`, byte-array length bounds, and that the service still owns the active test descriptor.
- Use one `write()` call per packet; no retry loop and no offset advancement inside the probe.
- Capture errno immediately only when `write()` returns -1.
- Do not log packet payloads or credentials.
- Do not close the descriptor in native code; Kotlin remains its sole owner.
- Serialize probe writes or explicitly tag concurrent calls; first implementation should be single-writer.
- Return structured results to instrumentation; emit a compact log line with packet ID, requested length, returned length, errno, and monotonic time.

The native test entry point must not be exported in the release app or the official SoftEther AAR. Prefer a test-only JNI source/target compiled only into `consumer-debug` / androidTest harness packaging. Verify the release artifact does not contain the symbol.

## 5. Packet construction and validation

Use a deterministic packet builder in Kotlin or native test code with:
- IPv4 version/IHL = 4/5;
- total length exactly matching bytes written;
- unique source/destination addresses from the isolated test subnet;
- UDP length matching IP payload;
- correct IPv4 header checksum;
- UDP checksum either correctly calculated or zero for IPv4;
- a sequence marker and payload length in the UDP payload.

The receiver validates source, destination, sequence, and exact payload length. A duplicate sequence, truncated payload, or unexpected second datagram is a failure. A packet rejected by MTU must be reported as an expected negative case only if the observed errno/result matches the platform contract; never count it as a successful packet-boundary pass.

## 6. Required result matrix

| Case | Input / condition | Required evidence |
|---|---|---|
| T06-01 | Small valid IPv4 UDP packet | One write result; one exact receiver datagram |
| T06-02 | MTU-sized valid packet | Full-length result or documented error; exact receiver outcome |
| T06-03 | Several packet sizes around MTU | Per-call result and per-packet receiver accounting |
| T06-04 | Receiver paused during finite batch | No missing, duplicated, merged, or truncated packet after resume |
| T06-05 | Packet larger than configured MTU | Explicit negative result; no false PASS |
| T06-06 | Stop requested after a write barrier | Native/test writer joins before ParcelFileDescriptor close |
| T06-07 | Repeated attach/write/detach | No stale FD use, crash, or retained owner |

For each successful write, a full packet-boundary pass requires:
- `returnedLength == requestedLength`;
- exactly one received datagram with the matching sequence;
- exact payload length and content;
- no additional datagram for that sequence.

A positive short return is a high-priority finding. Stop the test after preserving the result; do not immediately retry the remainder as another write. Determine whether the kernel accepted a partial packet, rejected it, or exposed different semantics before changing the production pump.

## 7. Lifecycle and descriptor ownership

The test Service owns the `ParcelFileDescriptor`. JNI borrows its integer FD. The owner must:
1. stop admitting new probe writes;
2. signal the probe worker to stop;
3. join the worker;
4. confirm no in-flight write remains;
5. only then close the `ParcelFileDescriptor`.

Never call `close(fd)` from the JNI probe. Never close/reopen a descriptor while a worker may hold its numeric value; descriptor-number reuse could turn a race into writes against an unrelated file.

The test should include an injected barrier immediately before the syscall and immediately after it, so stop ordering can be checked deterministically without sleeps.

## 8. Failure handling and privacy

- Keep the probe independent of SoftEther authentication and server credentials.
- Do not use a public VPN server for this test; the test only needs Android's local TUN stack.
- Do not disable TLS checks in the main SoftEther test app.
- Preserve raw syscall result and receiver evidence; redact device identifiers if publishing outside the project.
- If a retained-owner or worker-join failure occurs, stop further cycles and preserve logs.

## 9. Implementation sequence

1. Prototype TUN address/route + local UDP delivery using Kotlin instrumentation only.
2. Verify one small packet and one MTU-sized packet can be delivered exactly.
3. Add test-only JNI single-write probe and structured result.
4. Add deterministic packet builder and receiver assertions.
5. Add pressure and stop barriers.
6. Add package/build checks proving probe JNI is absent from release artifacts.
7. Run instrumentation on API 33 / arm64 target; separately run on API 29 if available.
8. Only after measured evidence, decide whether production `pending_ofs` behavior should change. Do not modify production packet-pump semantics based solely on theory.

## 10. Acceptance status

This file began as a test design. Gate B1 and the initial one-packet Gate B2 case have both passed on the physical device (see §11.3, §11.6, and the two physical reports). The wider packet-size, pressure, lifecycle, JNI and short-write matrix remains untested.


## 11. First implementation slice — real descriptor ownership fixture

Implemented on `feature/softether-native-engine` as a test-only Consumer fixture:

- `consumer/src/main/java/vn/unlimit/softether/engine/consumer/TunDescriptorProbeService.kt` declares a dedicated `VpnService` that establishes a minimal TUN (`10.203.0.1/32`, route `10.203.0.2/32`, MTU 1400), retains the `ParcelFileDescriptor`, exposes a borrowed `FileDescriptor` handle to instrumentation without transferring ownership, and closes it from the Kotlin owner.
- `consumer/src/androidTest/java/vn/unlimit/softether/engine/consumer/TunDescriptorProbeTest.kt` requires prior VPN consent for the Consumer package, binds the fixture, calls the real `Builder.establish()`, validates the live FD with `Os.fstat()` and `F_GETFD`, then asks the Service owner to close it.
- Consumer manifest declares the fixture with `BIND_VPN_SERVICE` and the standard `android.net.VpnService` action.

**Scope boundary:** this is only Gate B1 (real TUN establishment + descriptor validity + owner close). It does not yet write packets, prove packet delivery, test short writes, add JNI, or alter the production packet pump. The instrumentation test has been added but has **not** been built or run in this environment. The test opens the standard Android VPN consent screen if consent is missing; approve the prompt on-device and rerun instrumentation. It never attempts to bypass or auto-grant VPN consent.


### 11.1 Follow-up hardening and verification boundary — 2026-12-21

The initial fixture was tightened before handing it to device testing:

- `establishProbeTun()` no longer returns the raw integer FD. Instrumentation receives a borrowed `java.io.FileDescriptor` handle only; the service retains the owning `ParcelFileDescriptor`.
- The test now checks the live descriptor with `Os.fstat()` and `Os.fcntlInt(F_GETFD)`, then closes through the service owner and verifies the borrowed handle becomes invalid.
- If VPN consent is missing, the test launches Android's standard VPN consent UI and stops with an explicit instruction to approve it and rerun. No consent bypass is attempted.
- Manifest service declaration is isolated under `BIND_VPN_SERVICE`; no production SoftEther service or packet pump code was changed.

Relevant latest commits on `feature/softether-native-engine`:
- Service fixture: `6125ab46c9b94ea50b7c6197aa9c915cee3c84cc`.
- Instrumentation probe: `07767e5af5eda54d3a21d54aa236545a1d3d2fcd`.
- Manifest declaration: `98c0802946a740469e6a4b8c73dbe74a757bcb51`.

**Verification status at implementation commit:** source files were re-fetched from GitHub; CI was still pending at that point. Subsequent CI and physical evidence are recorded in §11.2 and §11.3. Gate B1 is now **IMPLEMENTED / BUILT / PHYSICAL PASS**.


### 11.2 CI build verification and API29 test artifact — 2026-12-21

The Consumer fixture and instrumentation source at commit `07767e5af5eda54d3a21d54aa236545a1d3d2fcd` were included in the API29 standalone runtime build. All five relevant GitHub Actions jobs completed successfully:

| Workflow run | Job(s) | Result |
|---|---|---|
| [SoftEther official JNI](https://github.com/morteza-taheri/VpnM/actions/runs/50739121282) | API24 arm64; API29 arm64; API29 diagnostics | SUCCESS (3/3) |
| [Android compatibility API24](https://github.com/morteza-taheri/VpnM/actions/runs/50739121276) | API24 | SUCCESS |
| [Android compatibility API29](https://github.com/morteza-taheri/VpnM/actions/runs/50739121292) | API29 | SUCCESS |

The API29 standalone runtime workflow uploaded artifact `softether-official-runtime-api29-arm64` (artifact ID `17412675112`; expires 2027-01-04). Its ZIP contains:
- `consumer-debug.apk` — debug Consumer app, 14,894,128 bytes.
- `consumer-debug-androidTest.apk` — instrumentation APK, 924,937 bytes.
- `official-runtime-release.aar` and arm64 native libraries.

The AndroidTest APK was inspected after extraction; its DEX includes `TunDescriptorProbeTest` and `TunDescriptorProbeService`. This verifies that the test class is packaged in the generated instrumentation APK, not that Android has run it.

SHA-256:
- Consumer APK: `503dcbf32fe4c154a407f0b57aa7412e37e1520098a3b080ee046e4b4ecd60f9`.
- AndroidTest APK: `78ab8186bd777b9063279e34d3a4d5e4a83c8a35095c7fd037e37393fbfb2bb8`.

**What CI proves:** successful workflow completion and production of the API29 Consumer and AndroidTest artifacts with the probe test class packaged.

**What CI does not prove:** installation, VPN consent, `VpnService.Builder.establish()` on the Redmi Note 11, FD validity/owner-close assertions at runtime, packet injection/delivery, syscall return behavior, or any change in production packet-pump correctness. The workflows build/package instrumentation; they do not execute this test on the user's phone.

Gate B1 is now physically PASS. Do not infer packet semantics from this result or alter the production packet pump; proceed to the Kotlin-only packet injection + UDP receiver prototype described in §9.


### 11.3 Physical Gate B1 result — 2026-12-21

The operator executed `TunDescriptorProbeTest` on ADB serial `5585fecc`, Android SDK 33 / arm64-v8a. Both APK SHA-256 values matched the CI artifact hashes. After the user explicitly authorized uninstalling only the two conflicting-signature test packages, both APKs installed successfully. Android VPN consent was granted through the standard UI; TLS validation was not weakened.

Final instrumentation output:

```text
vn.unlimit.softether.engine.consumer.TunDescriptorProbeTest:.

Time: 0.102

OK (1 test)
```

Logcat records creation of `tun0`, assignment of `10.203.0.1/32`, establishment by `vn.unlimit.softether.engine.consumer.api29`, interface removal, and VPN interface removal. The instrumentation assertions cover live FD validity, `fstat`, `F_GETFD`, continued Service ownership, owner-driven close, and invalidation of the borrowed descriptor.

Full operator evidence and SHA-256 values are recorded in [PHYSICAL_TUN_DESCRIPTOR_PROBE_REPORT_2026-12-21.md](PHYSICAL_TUN_DESCRIPTOR_PROBE_REPORT_2026-12-21.md).

**Disposition:** Gate B1 = **PASS on physical device**. This is not a packet-write test and does not establish UDP delivery, one-write-per-packet semantics, short-write behavior, JNI FD borrowing, or production packet-pump correctness. No production code changed.

The supplied Logcat additionally contains a separate earlier `OfficialSoftEtherTestVpnService` start attempt that failed to reach configured state after a dummy start/stop action. It is documented separately in the physical report and must be reproduced in a controlled test before diagnosing or modifying production lifecycle code.


### 11.4 Gate B2 — Kotlin-only single-packet delivery prototype committed

Added `consumer/src/androidTest/java/vn/unlimit/softether/engine/consumer/TunPacketDeliveryProbeTest.kt` in commit `a752be010597f32da6fbc61f2cedffa6ac243d16`.

The prototype:
- Reuses the isolated `TunDescriptorProbeService` and requires already-granted VPN consent.
- Opens a local UDP receiver on `0.0.0.0` with a bounded receive timeout.
- Constructs one valid IPv4/UDP packet: source `10.203.0.2`, destination TUN-local address `10.203.0.1`, correct IPv4 header checksum, IPv4-legal zero UDP checksum, and a unique payload marker.
- Calls `Os.write(fd, packet, 0, packet.size)` exactly once. There is no retry, suffix write, JNI helper, or production packet-pump involvement.
- Requires full-length write result, exact source address/port and payload at the UDP receiver, then checks a bounded quiet window for an immediate duplicate.
- Closes the TUN only through the Kotlin Service owner.

This is intentionally a small topology-validation prototype, not yet the complete TUN-06 matrix. It does not test MTU boundaries, pressure, repeated lifecycle cycles, or positive short writes. Its API29 AndroidTest APK was subsequently built, inspected, installed, and run successfully on the physical handset; see §11.5 and §11.6.

CI runs triggered by this commit were observed in progress:
- API29 comparison probe: [50747046287](https://github.com/morteza-taheri/VpnM/actions/runs/50747046287)
- Official JNI API24/API29 build matrix: [50747046305](https://github.com/morteza-taheri/VpnM/actions/runs/50747046305)
- API24 compatibility probe: [50747046312](https://github.com/morteza-taheri/VpnM/actions/runs/50747046312)
- Root Android CI: [50747046266](https://github.com/morteza-taheri/VpnM/actions/runs/50747046266)

**Acceptance boundary:** do not install a new artifact or claim B2 success until the dedicated API29 build has successfully compiled and packaged `consumer-debug-androidTest.apk`. Do not change production code based on the B2 prototype until physical packet-delivery evidence is captured.


### 11.5 Gate B2 CI build and APK inspection — 2026-12-21

The dedicated official JNI workflow for commit `a752be010597f32da6fbc61f2cedffa6ac243d16` completed successfully in run [50747046305](https://github.com/morteza-taheri/VpnM/actions/runs/50747046305). The API29 arm64 job ran the standalone Gradle task:

```sh
:official-runtime:assembleRelease :consumer:assembleDebug :consumer:assembleDebugAndroidTest
```

The job also completed the official Cedar/Mayaqua/JNI build, release symbol and TLS-keylog checks, AAR/APK packaging checks, and artifact upload. The API29 non-diagnostic artifact is:

- Name: `softether-official-runtime-api29-arm64`
- Artifact ID: `17414293489`
- Workflow run: [50747046305](https://github.com/morteza-taheri/VpnM/actions/runs/50747046305)
- Artifact SHA-256: `07ff650329d834ab5afde843668e59bb51eeafc2cbe3575e6d0c809ad31e9891`
- Expiration: 2027-01-04

The downloaded ZIP was inspected locally. It contains the consumer APK, AndroidTest APK, release AAR, and all three arm64 native libraries. The AndroidTest APK DEX was inspected and explicitly contains:
- `vn.unlimit.softether.engine.consumer.TunPacketDeliveryProbeTest`
- `TunPacketDeliveryProbeTest$oneTunWriteDeliversExactlyOneLocalUdpDatagram$connection$1`

Extracted APK SHA-256:
- Consumer APK: `dca152299f27e5d82c126755e280006ada9e3b5fc88a54785d9fcac17203b750`
- AndroidTest APK: `7fe81b8d95aae1f0236cdff6a218ed76549b454eabfcb2d9ffde4690be3c8b4d`

The API29 comparison build [50747046287](https://github.com/morteza-taheri/VpnM/actions/runs/50747046287) also succeeded. Root Android CI run [50747046266](https://github.com/morteza-taheri/VpnM/actions/runs/50747046266) was cancelled and is not counted as a pass.

**Updated acceptance boundary at CI completion:** Gate B2 was **SOURCE COMMITTED / API29 ANDROIDTEST COMPILED / APK CONTENT VERIFIED**. The subsequent physical run and result are recorded in §11.6.


### 11.6 Physical Gate B2 result — 2026-12-21

The operator installed the API29 Consumer and AndroidTest APKs on ADB serial `5585fecc` (Android SDK 33 / arm64-v8a), after explicitly authorizing removal of only the two packages whose signatures conflicted. Both installs succeeded. VPN consent was granted through the standard Android UI; TLS validation remained Standard.

Artifact SHA-256 values verified by the operator:

- Consumer APK: `dca152299f27e5d82c126755e280006ada9e3b5fc88a54785d9fcac17203b750`
- AndroidTest APK: `7fe81b8d95aae1f0236cdff6a218ed76549b454eabfcb2d9ffde4690be3c8b4d`
- Full ZIP: `07ff650329d834ab5afde843668e59bb51eeafc2cbe3575e6d0c809ad31e9891`

The final instrumentation command was:

```sh
adb shell am instrument -w -e class vn.unlimit.softether.engine.consumer.TunPacketDeliveryProbeTest vn.unlimit.softether.engine.consumer.api29.test/androidx.test.runner.AndroidJUnitRunner
```

Final result:

```text
vn.unlimit.softether.engine.consumer.TunPacketDeliveryProbeTest:.

Time: 0.415

OK (1 test)
```

The test uses one `Os.write()` for a valid IPv4/UDP packet and asserts full-length return, exact local UDP payload, source address `10.203.0.2`, source port `42001`, exact payload length, and no second datagram during its 300 ms duplicate window. All assertions passed. Logcat independently records creation of `tun0`, address `10.203.0.1/32`, VPN establishment by the isolated Consumer package, interface removal, and a zero-failure instrumentation completion.

The first instrumentation attempt failed only because VPN consent had not yet been granted. After standard UI consent, the final run passed. A separate dummy `OfficialSoftEtherTestVpnService` start against `example.com` failed earlier in the wider Logcat capture; it is not part of this test and remains a separate lifecycle investigation item.

Full operator evidence and reported evidence-file hashes are recorded in [PHYSICAL_TUN_PACKET_DELIVERY_PROBE_REPORT_2026-12-21.md](PHYSICAL_TUN_PACKET_DELIVERY_PROBE_REPORT_2026-12-21.md).

**Disposition:** Gate B2 initial single-packet local delivery = **PHYSICAL PASS**. This establishes only the tested one-packet topology and assertions. It does not prove MTU behavior, packet pressure, JNI FD borrowing, repeated lifecycle safety, positive short-write behavior, or production packet-pump correctness. No production packet-pump or SoftEther runtime code was changed.

## 12. Next gates — keep production packet pump unchanged

Proceed in this order:

1. Add a size sweep with multiple legal IPv4/UDP payload sizes below MTU, including small, mid-sized, and near-MTU packets. Each packet gets a unique sequence ID and exactly one write.
2. Test exact MTU boundary and above-MTU behavior as separately classified cases. Do not assume the result; record syscall return/exception and receiver observation.
3. Add a finite burst with receiver paused/resumed. Treat receiver queue pressure separately from TUN write backpressure; capture each write result and every received sequence.
4. Add deterministic write/stop barriers and repeated attach/write/detach cycles. Assert worker join precedes owner close; never close the borrowed FD from native code.
5. Only after Kotlin topology is robust, add a test-only JNI one-write probe if native syscall/errno evidence is still needed. Verify the JNI symbol is absent from release AAR/APK.
6. Compare measured results with the production `pending_ofs`/offset-resume behavior. Do not change it unless evidence demonstrates a real packet-boundary defect or an explicit contract mismatch.

The Kotlin size-sweep implementation and physical result are recorded in §13. The next implementation slice is the conservative finite-burst ordering probe described in §14.2, still isolated from production code and still using one write per packet.


## 13. Kotlin packet-size sweep implementation — CI and APK verified; physical run pending

Added `TunPacketSizeSweepProbeTest.kt` in commit `2082a44989ea7c1387cfe252be48f3154b4ef208`.

The new instrumentation test is isolated in the Consumer androidTest source set and:
- establishes the same test-only TUN fixture (MTU 1400);
- sends five valid IPv4/UDP packets with payload lengths 16, 64, 512, 1200, and 1372 bytes (the final packet has an IPv4 total length exactly equal to the configured 1400-byte MTU);
- uses one `Os.write()` call per packet, with no retry/suffix write;
- assigns distinct IPv4 IDs and deterministic sequence-tagged payloads;
- checks full-length write return, source address/port, exact payload length/content, ordered receipt of all five datagrams, and no additional datagram during a bounded 300 ms quiet window;
- closes the TUN through the Kotlin Service owner.

### 13.1 CI results and artifact verification — 2026-12-21

The following workflows for commit `2082a44989ea7c1387cfe252be48f3154b4ef208` completed:

| Workflow | Run | Result |
|---|---:|---|
| SoftEther official Android API24 compatibility | [50752233139](https://github.com/morteza-taheri/VpnM/actions/runs/50752233139) | SUCCESS |
| SoftEther official Android API29 comparison | [50752232974](https://github.com/morteza-taheri/VpnM/actions/runs/50752232974) | SUCCESS |
| SoftEther official JNI build matrix | [50752232976](https://github.com/morteza-taheri/VpnM/actions/runs/50752232976) | SUCCESS — API24, API29, and API29 diagnostics jobs |
| Root Android CI | [50752233040](https://github.com/morteza-taheri/VpnM/actions/runs/50752233040) | CANCELLED; not counted as a pass |

The API29 standalone runtime artifact is:
- Name: `softether-official-runtime-api29-arm64`
- Artifact ID: `17417580477`
- Workflow run: [50752232976](https://github.com/morteza-taheri/VpnM/actions/runs/50752232976)
- ZIP SHA-256: `4e32847256fd41e556a189649580c80dbab4040d877d120030799ec7b4c12670`
- Expiration: 2027-01-04

The downloaded ZIP was inspected and contains:
- `consumer-debug.apk`
- `consumer-debug-androidTest.apk`
- `official-runtime-release.aar`
- arm64 `libcedar.so`, `libmayaqua.so`, and `libvpnm_softether_official.so`

Extracted APK SHA-256:
- Consumer APK: `a888a1a62ce552847d8953cb10c13c21570180da00a8dde0c316e8497daf3081`
- AndroidTest APK: `7949c0d0a63cf9097609019defbeab59524717deff482a12115613a1c5baefb9`

The AndroidTest APK DEX was inspected; `TunPacketSizeSweepProbeTest` is present in `classes3.dex`. This confirms the filtered test class is packaged in the instrumentation APK. The API29 comparison artifact (ID `17417701011`) is a separate upstream SoftEther app APK and is **not** the VpnM Consumer instrumentation package; do not use it for this test.

### 13.2 Physical execution handoff

The test is now **SOURCE COMMITTED / API24+API29 CI SUCCESS / API29 CONSUMER AND ANDROIDTEST APK VERIFIED**. Physical execution has not yet been reported. This remains a Kotlin-only measurement and does not test above-MTU behavior, receiver pressure, JNI, short writes, or production packet-pump behavior.

Run only this filtered test on the already-consented API29 Consumer package:

```sh
adb shell am instrument -w -e class vn.unlimit.softether.engine.consumer.TunPacketSizeSweepProbeTest vn.unlimit.softether.engine.consumer.api29.test/androidx.test.runner.AndroidJUnitRunner
```

Before installation, compare the downloaded APK hashes with the values above. If Android reports a signature conflict, stop and report it; do not uninstall either package without explicit authorization. If the package installs cleanly, no VPN consent reset should be necessary, but if Android presents the standard consent UI, approve it normally. Keep TLS certificate validation unchanged.

On execution, preserve the complete instrumentation output and Logcat covering TUN establishment, all five writes/receives, and interface teardown. A pass requires all five packet assertions and the duplicate quiet window to succeed. Any positive short write, missing/reordered/duplicated/truncated datagram, timeout, or owner-close failure is a failure to investigate—not a reason to retry packet suffixes or alter production code.

No production packet-pump, SoftEther runtime, or TLS validation code was changed in this slice.


## 14. Next implementation design — finite burst, receiver pressure, and lifecycle

This section is a design checkpoint only. Do not add these tests to the APK currently being used for the physical size-sweep run. Keep the size-sweep result attributable to commit 2082a44989ea7c1387cfe252be48f3154b4ef208.

### 14.1 Separate the three questions

The next work must not conflate:
1. **Finite burst ordering:** can a bounded set of packets be injected while the UDP receiver is not actively draining, then received in order after it resumes?
2. **Receiver queue pressure:** at what point does the local UDP socket queue drop datagrams, and are those drops distinguishable from failed TUN writes?
3. **Descriptor lifecycle:** can the test worker be stopped and joined before the Kotlin owner closes the TUN descriptor, without a stale-FD write?

A UDP receive-queue overflow is not proof of TUN write backpressure. Record write return/exception and receiver delivery as separate observations.

### 14.2 Conservative finite-burst prototype

Start with a bounded, deliberately non-saturating batch:
- 16 IPv4/UDP datagrams, each with a unique sequence and 128-byte payload.
- Bind the receiver before TUN establishment; record the effective SO_RCVBUF returned by the platform.
- Keep the receiver thread paused while the instrumentation thread performs one Os.write() per packet.
- Record each write's sequence, requested IP length, returned byte count (or exception/errno), and monotonic timestamp.
- Resume the receiver only after all write calls finish; drain with a bounded timeout and validate exact order, payload, source, and absence of extras.
- Repeat a small number of times with fresh sequence ranges; never retry a packet or suffix after a write result.

The first batch is a topology/ordering check, not a stress claim. If it loses a datagram, preserve the full write and receive trace and stop before increasing the batch.

### 14.3 Explicit receiver-pressure characterization

Only after the conservative batch is stable, run separate bounded tiers (for example 16, 64, then 256 datagrams) with payload size and effective receive-buffer size recorded. Do not make a universal no-loss assertion for a deliberately undersized socket queue. For each tier, report:
- attempted packet count and unique sequence range;
- each TUN write result/exception;
- effective UDP receive-buffer size;
- received sequence set and order;
- missing and duplicate sequence IDs;
- elapsed time and whether the receiver was paused or draining.

Interpretation:
- full-length TUN writes plus missing UDP datagrams indicate a downstream delivery/receiver-queue loss candidate, not a positive short write;
- a TUN write exception or non-full return is a separate syscall result and must be preserved independently;
- no loss at a tier only establishes that tier on this device/configuration, not a general queue-capacity guarantee.

### 14.4 Lifecycle barrier test

Use one dedicated writer thread and deterministic latches/barriers, not sleeps:
1. Establish the test TUN and obtain the borrowed FD.
2. Start a writer that signals beforeWrite, waits on a release latch, performs exactly one packet write, records its result, then signals afterWrite.
3. Request stop while the writer is paused before the syscall.
4. Release the writer and wait for its completion with a bounded timeout.
5. Assert the worker has terminated before calling the Service owner's closeProbeTun().
6. Verify the borrowed descriptor is invalid after owner close; unbind only after cleanup.

Add a second barrier immediately after the syscall to verify that stop waits for result publication and worker exit, not merely syscall return. Repeat attach/write/stop/close with fresh service instances and unique packet IDs. A test must never close the PFD while a writer may still use the borrowed descriptor; intentionally racing close against a live syscall would violate the ownership contract rather than validate it.

### 14.5 Evidence and stop conditions

For all burst/lifecycle tests:
- emit one structured log record per attempted packet and per received packet;
- capture TUN establish/teardown and worker start/join/owner-close events;
- stop on first missing, duplicate, reordered, truncated packet, non-full write, timeout, or failed join;
- do not retry writes, suppress a failure, or modify the production packet pump to make the test pass.

Only after the Kotlin-only burst and lifecycle evidence is stable should a test-only JNI single-write probe be considered. The JNI probe remains a separate gate and must never own or close the Java descriptor.

## 13.3 Physical Gate B3 result — 2026-12-21

The operator executed `TunPacketSizeSweepProbeTest` on ADB serial `5585fecc`, Android SDK 33 / `arm64-v8a`. The downloaded ZIP and both APK SHA-256 values matched the CI artifact recorded in §13.1. The AndroidTest APK DEX contains the filtered test class in `classes3.dex`.

Artifact hashes verified by the operator:

- ZIP: `4e32847256fd41e556a189649580c80dbab4040d877d120030799ec7b4c12670`
- Consumer APK: `a888a1a62ce552847d8953cb10c13c21570180da00a8dde0c316e8497daf3081`
- AndroidTest APK: `7949c0d0a63cf9097609019defbeab59524717deff482a12115613a1c5baefb9`

The first install attempt stopped on `INSTALL_FAILED_UPDATE_INCOMPATIBLE`; no package was removed at that point. After explicit authorization, only `vn.unlimit.softether.engine.consumer.api29` and `vn.unlimit.softether.engine.consumer.api29.test` were uninstalled and reinstalled. The first instrumentation attempt then stopped because VPN consent was not granted. The operator approved Android's standard `Connection request` UI and reran the test. TLS policy remained **Standard validation**; certificate verification was not disabled.

Final instrumentation command:

```sh
adb shell am instrument -w -e class vn.unlimit.softether.engine.consumer.TunPacketSizeSweepProbeTest vn.unlimit.softether.engine.consumer.api29.test/androidx.test.runner.AndroidJUnitRunner
```

Final output:

```text
vn.unlimit.softether.engine.consumer.TunPacketSizeSweepProbeTest:.

Time: 0.429

OK (1 test)
```

The five UDP payload lengths were 16, 64, 512, 1200, and 1372 bytes. With 20-byte IPv4 and 8-byte UDP headers, the largest packet has total IP length 1400 bytes, exactly the configured TUN MTU. The test makes one `Os.write()` per packet and asserts full-length writes, exact payload and length, expected source address/port, ordered receipt, and no additional datagram in the 300 ms duplicate window. The passing result means these assertions did not fail for this run.

Final-run Logcat records `tun0` creation, address `10.203.0.1/32`, VPN establishment with MTU 1400, interface removal, and instrumentation completion with one test and zero failures. The full operator report and evidence-file hashes are in [PHYSICAL_TUN_PACKET_SIZE_SWEEP_REPORT_2026-12-21.md](PHYSICAL_TUN_PACKET_SIZE_SWEEP_REPORT_2026-12-21.md).

**Disposition:** Gate B3 = **PHYSICAL PASS** for the five tested legal packet sizes through the exact MTU boundary on this device. The initial consent-precondition failure is recorded as setup, not the final result. This does not test above-MTU rejection, receiver pressure, burst ordering, repeated lifecycle, JNI borrowed-FD behavior, positive short writes, or production packet-pump correctness. No production code changed.



### 14.6 Conservative finite-burst probe implementation — committed; CI/physical run pending

Added `TunPacketFiniteBurstProbeTest.kt` in commit [15d24bff6555248efa31e1a27a022f52c0f7049c](https://github.com/morteza-taheri/VpnM/commit/15d24bff6555248efa31e1a27a022f52c0f7049c).

The test implements the first conservative batch from §14.2:

- Binds a local UDP receiver before TUN establishment and does not call `receive()` until all writes complete.
- Requests a 256 KiB receive buffer and records the effective value reported by the platform.
- Injects 16 IPv4/UDP packets, each with a 128-byte payload, unique IPv4 identification and sequence-tagged deterministic content.
- Makes exactly one `Os.write()` call per complete packet; records requested/returned lengths and monotonic timestamps in Logcat.
- Resumes the receiver after the batch and verifies all 16 datagrams in sequence, including exact payload, length, source address and source port.
- Uses a bounded receive timeout and a 300 ms post-drain duplicate window.
- Remains Kotlin-only and isolated from JNI, SoftEther native runtime, and production packet-pump code.

Instrumentation filter:

```sh
adb shell am instrument -w -e class vn.unlimit.softether.engine.consumer.TunPacketFiniteBurstProbeTest vn.unlimit.softether.engine.consumer.api29.test/androidx.test.runner.AndroidJUnitRunner
```

The source commit is verified on `feature/softether-native-engine`. Matching CI completed successfully for source commit `15d24bff6555248efa31e1a27a022f52c0f7049c`: API29 native build job and API29 compatibility job passed; the API29 AndroidTest APK was extracted and the exact `TunPacketFiniteBurstProbeTest` class was found in `classes3.dex`. Artifact hashes and the physical-run instructions are recorded in [TUN_PACKET_FINITE_BURST_ARTIFACT_2026-12-21.md](TUN_PACKET_FINITE_BURST_ARTIFACT_2026-12-21.md). Status is now **SOURCE COMMITTED / API29 CI PASS / ARTIFACT CONTENT VERIFIED / PHYSICAL RUN PENDING**. If installation reports a signature mismatch, stop; do not uninstall packages without explicit authorization. If consent is required, use only Android's standard consent UI and retain Standard TLS validation.

A pass will establish only that this 16-packet bounded burst is fully written and received in order on the tested device/configuration while the application receiver is paused. It will not establish queue capacity under stress, general losslessness, TUN write backpressure, JNI behavior, or production packet-pump correctness.


### 14.7 Physical finite-burst result — 2026-12-21

The operator executed `TunPacketFiniteBurstProbeTest` on ADB serial `5585fecc`, Android SDK 33 / `arm64-v8a`. All three artifact hashes matched §14.6 and the exact test class/method were present in `classes3.dex`.

The first install stopped on `INSTALL_FAILED_UPDATE_INCOMPATIBLE`; no package was removed at that point. After explicit authorization, only `vn.unlimit.softether.engine.consumer.api29` and `vn.unlimit.softether.engine.consumer.api29.test` were uninstalled and reinstalled. The initial instrumentation attempt then stopped because VPN consent was missing. The operator approved Android's standard VPN consent UI, stopped the temporary test tunnel, and reran the filtered test. TLS certificate policy remained Standard validation. No VPN server was used.

Final output:

```text
vn.unlimit.softether.engine.consumer.TunPacketFiniteBurstProbeTest:.

Time: 0.407

OK (1 test)
```

Physical evidence:
- Receiver bound on UDP port `42655`; requested receive buffer 262144 bytes, effective buffer 524288 bytes.
- Sixteen IPv4/UDP packets, each 128-byte payload, were written while the receiver was paused.
- Each of the 16 one-shot `Os.write()` calls requested 156 bytes and returned 156 bytes.
- After resume, datagrams 1 through 16 arrived in order, each with source `10.203.0.2:42003` and payload length 128; deterministic payload assertions passed.
- No additional datagram appeared during the 300 ms duplicate window.
- System Logcat records `tun0`, address `10.203.0.1/32`, MTU 1400, VPN establishment under OwnerUid 10354, and interface teardown; instrumentation ended with one test and zero failures.

The full physical report, operator-supplied evidence hashes, installation history, and scope limitations are recorded in [PHYSICAL_TUN_PACKET_FINITE_BURST_REPORT_2026-12-21.md](PHYSICAL_TUN_PACKET_FINITE_BURST_REPORT_2026-12-21.md).

**Disposition:** conservative finite-burst gate = **PHYSICAL PASS** for this 16-packet batch on this device/configuration. This does not measure high-pressure queue capacity, general losslessness, TUN backpressure, positive short writes, JNI behavior, production packet-pump correctness, repeated lifecycle safety, or real server connectivity. No production code changed.

Next: design and implement a separate bounded receiver-pressure characterization. Keep syscall results and UDP delivery accounting independent. The lifecycle barrier remains a separate gate. Do not change production packet-pump behavior based on this result alone.


## 15. Bounded UDP receiver-pressure characterization — source committed

Added `TunUdpReceiverPressureProbeTest.kt` on `feature/softether-native-engine`:

`SoftEtherEngine/android/official-runtime-library/consumer/src/androidTest/java/vn/unlimit/softether/engine/consumer/TunUdpReceiverPressureProbeTest.kt`

The test is deliberately scoped to the **local UDP receiver queue / downstream delivery observation**, not to production packet-pump pressure or proof of TUN write backpressure.

### 15.1 Test shape

- Uses the existing isolated `TunDescriptorProbeService` and a real Android `VpnService` TUN descriptor (MTU 1400).
- Requires prior Android VPN consent; it does not bypass consent or connect to a VPN server.
- Creates a fresh local UDP receiver for each tier and requests a 4096-byte receive buffer. It records the effective value reported by Android; the requested value must not be mistaken for the actual kernel setting.
- Keeps the receiver bound but does not call `receive()` during each tier's write batch.
- Runs three bounded tiers: 16, 64, and 256 IPv4/UDP packets. Each packet has a deterministic 128-byte payload and a unique sequence marker / IPv4 ID.
- Performs exactly one synchronous `Os.write()` per complete IP packet and records requested/returned length plus monotonic start/end timestamps.
- A negative write exception or positive short return fails immediately. The test never retries, splits, or resumes a packet.
- After the batch, drains the receiver for up to a 5-second overall bound, ending after a 250 ms idle window. It records each received sequence, arrival order, source, payload length, and per-tier summary including missing sequence IDs.
- Duplicate, malformed, or unexpected/cross-tier datagrams invalidate the observation. Missing datagrams are intentionally recorded as a measurement rather than automatically failing the test.

### 15.2 Interpretation boundary

The primary independent counters are:
1. complete TUN writes (per syscall); and
2. UDP datagrams observed by the local receiver (per datagram).

A successful full-length TUN write does **not** prove the corresponding UDP datagram was enqueued or delivered to the receiver. Conversely, an observed delivery deficit does not by itself identify the exact loss point. This Kotlin-level probe has no kernel `SO_RXQ_OVFL` counter and therefore cannot claim a definitive socket-queue overflow count; it measures the end-to-end difference between successful TUN injection and local UDP reception under the configured receiver pause/buffer conditions.

A test runner result of `OK (1 test)` means the bounded characterization completed without malformed, duplicate, unexpected datagrams or incomplete TUN writes. It does **not** mean that all datagrams were delivered: missing counts are part of the result and must be interpreted from `PRESSURE_TIER_SUMMARY` for each tier.

This test does not exercise JNI, the production packet pump, native SoftEther, positive short-write handling, sustained/high-rate traffic, or repeated descriptor lifecycle. The writer is synchronous on the instrumentation thread; there is no background writer to race descriptor close in this gate.

### 15.3 Physical run safety

- Keep TLS settings untouched; this test has no TLS or VPN-server dependency.
- If VPN consent is missing, obtain it only through Android's standard consent UI, then rerun the filtered test.
- If APK installation reports `INSTALL_FAILED_UPDATE_INCOMPATIBLE`, stop. Do not uninstall either package without separate explicit authorization naming the exact packages.
- Do not clear VpnM Pro data or remove unrelated packages.
- Capture the complete instrumentation output, `VpnMTunPressureProbe` Logcat, and TUN interface add/remove lines.
- Stop and preserve evidence on any install failure, TUN write error, positive short write, malformed packet, duplicate, unexpected packet, or timeout.

**CI and artifact verification — 2026-12-21:** source commit `99116a1b496ea0a01f014232785c374403f44a84` completed the [SoftEther official JNI workflow](https://github.com/morteza-taheri/VpnM/actions/runs/50767861441) successfully. API24 arm64, API29 arm64, and API29 diagnostics jobs all succeeded. The API29 main job completed official native compilation, JNI exports/runtime checks, Consumer APK/AAR packaging, isolated VpnService manifest checks, and artifact upload.

The API29 artifact `softether-official-runtime-api29-arm64` (ID `17424021294`) was downloaded and inspected:
- ZIP SHA-256: `358c4b47d047a64e218e861231fe4a107560bf03abc7432c4ffc5f7d536544ce`
- Consumer APK SHA-256: `25c1b9efc6c78b6df53ad3c488fb39403a7ca63b952506ba589c7645353548ef`
- AndroidTest APK SHA-256: `5a56605850437ac1a3a6efadb04ea1ee9d1c0ee22199cafe8380570a678f8a26`
- DEX inspection confirmed `TunUdpReceiverPressureProbeTest`, method `characterizesPausedUdpReceiverAtThreeFiniteBatchSizes`, and Logcat tag `VpnMTunPressureProbe` in `classes3.dex`.

See [TUN_UDP_RECEIVER_PRESSURE_ARTIFACT_2026-12-21.md](TUN_UDP_RECEIVER_PRESSURE_ARTIFACT_2026-12-21.md) for the complete install/run handoff and interpretation rules.

### 15.4 Physical pressure characterization result — 2026-12-21

Physical execution completed on device `5585fecc` with the verified APKs above. The final filtered instrumentation result was:

```text
vn.unlimit.softether.engine.consumer.TunUdpReceiverPressureProbeTest:.

Time: 0.932

OK (1 test)
```

The initial install failed with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`; installation stopped until separate explicit authorization limited to the two API29 test packages was provided. Consent was obtained only through the standard Android VPN consent UI. TLS policy remained Standard validation, and no VPN server was used.

Measured tier results:

| Tier | Expected | Full writes | Received | Missing | Arrival order | Duplicates / out-of-order / malformed / unexpected |
|---|---:|---:|---:|---:|---|---|
| 1 | 16 | 16 | 7 | 9 (`8..16`) | `[1..7]` | `0 / 0 / 0 / 0` |
| 2 | 64 | 64 | 7 | 57 (`24..80`) | `[17..23]` | `0 / 0 / 0 / 0` |
| 3 | 256 | 256 | 7 | 249 (`88..336`) | `[81..87]` | `0 / 0 / 0 / 0` |

- Requested receive buffer: `4096` bytes; Android-reported effective buffer: `8192` bytes in every tier.
- Every TUN write returned `156/156` bytes. No short or failed write was logged.
- Observed source for every received datagram: `10.203.0.2:42004`; payload length: `128`.
- Totals: 336 packets written, 21 received, 315 missing (6.25% end-to-end delivery).
- System Logcat records `tun0`, `10.203.0.1/32`, MTU `1400`, VPN establishment under OwnerUid `10356`, interface removal, and `1 tests, 0 failed, 0 ignored`.

**Disposition:** bounded receiver-pressure characterization = **PHYSICAL PASS for JUnit/measurement completion**, with **delivery NOT lossless** (9/16, 57/64, and 249/256 missing per tier). This is an end-to-end delivery deficit under the configured paused-receiver and effective-buffer conditions, not proof of a specific kernel socket-queue overflow count; no `SO_RXQ_OVFL` counter exists in this probe. It does not test JNI, production packet-pump behavior, positive short writes, sustained/unbounded load, repeated lifecycle, or real server connectivity. No production code changed.

Full report: [PHYSICAL_TUN_UDP_RECEIVER_PRESSURE_REPORT_2026-12-21.md](PHYSICAL_TUN_UDP_RECEIVER_PRESSURE_REPORT_2026-12-21.md)

**Current state:** SOURCE COMMITTED / API24+API29 CI SUCCESS / API29 ARTIFACT DOWNLOADED AND HASHED / TEST CLASS AND METHOD VERIFIED IN DEX / PHYSICAL PRESSURE CHARACTERIZATION COMPLETE — JUnit PASS, DELIVERY NOT LOSSLESS (315/336 missing). Next gate: lifecycle worker-stop/join/descriptor-close with latch/barrier synchronization. No production code or JNI was changed.


## 16. Lifecycle barrier gate — design committed

The physical UDP receiver-pressure characterization is complete: JUnit PASS, with 315/336 datagrams missing under the paused-receiver condition. This does not identify the exact loss point and does not exercise a background writer.

The next independent gate is specified in [ANDROID_TUN06_LIFECYCLE_BARRIER_TEST_DESIGN.md](ANDROID_TUN06_LIFECYCLE_BARRIER_TEST_DESIGN.md). It defines two deterministic latch/barrier phases, an owner-guarded close contract, finite join timeouts, and explicit PASS/FAIL/INCOMPLETE criteria.

**Current lifecycle status:** DESIGN COMMITTED; implementation, CI, artifact, and physical execution are pending. No production packet-pump, JNI, TLS, or SoftEther source was changed.
