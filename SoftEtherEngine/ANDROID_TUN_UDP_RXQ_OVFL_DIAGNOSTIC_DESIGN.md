# Android TUN UDP Receiver Queue Overflow Diagnostic Design

**Status:** IMPLEMENTED / API24+API29 CI BUILDS VERIFIED / CORRECTED API29 DIAGNOSTIC ARTIFACT BUILT AND DEX-INSPECTED / FIRST PHYSICAL API33 RUN INCONCLUSIVE / CORRECTED API33 RERUN PENDING  
**Branch:** `feature/softether-native-engine`  
**Related physical evidence:** `PHYSICAL_TUN_UDP_RECEIVER_PRESSURE_REPORT_2026-12-21.md`

## 1. Why this diagnostic is needed

The 2026-12-21 receiver-pressure probe completed 336 full-length TUN writes, but the local UDP receiver observed only 21 datagrams (6.25%). The first seven datagrams of each tier arrived; later datagrams were absent. The socket's effective receive buffer was 8192 bytes. The probe did not enable `SO_RXQ_OVFL`, so it did **not** prove that the UDP socket receive queue was the exact loss point.

No production packet pump, JNI, TLS, or native SoftEther code was changed by that probe. Do not interpret its JUnit success as lossless delivery.

## 2. Diagnostic objective

Distinguish these possibilities without changing production code:

1. UDP socket receive-queue overflow;
2. packet loss elsewhere between TUN injection and UDP socket delivery;
3. receiver scheduling/drain-rate limitation;
4. an unsupported or unavailable kernel ancillary counter.

The test must report these separately:
- TUN writes requested/returned;
- expected, received, missing, duplicate, out-of-order, malformed sequence IDs;
- requested `SO_RCVBUF`; effective size is explicitly reported as `NOT_READABLE_PUBLIC_API` because `Os.getsockoptInt` is hidden from the public app SDK;
- whether `SO_RXQ_OVFL` was successfully enabled;
- cumulative overflow counter values observed in ancillary data;
- whether a post-drain sentinel exposed a final counter update;
- API level, kernel release, socket address/port, and exact test tier.

## 3. Platform API facts

- Android `Os.recvmsg(FileDescriptor, StructMsghdr, int)`, `StructMsghdr`, and `StructCmsghdr` were added in API 31. The Redmi Note 10 / Android 13 / API 33 target supports these APIs. API 24/29 compatibility runs must not execute code that resolves these API-31 classes.
- `StructMsghdr.msg_control` is the ancillary-data array. Each `StructCmsghdr` exposes `cmsg_level`, `cmsg_type`, and `cmsg_data`.
- Android libcore's `recvmsg` implementation converts kernel control messages into `StructCmsghdr[]`; the data bytes are copied from the native control message.
- Linux defines `SOL_SOCKET = 1` and `SO_RXQ_OVFL = 40` in the generic socket UAPI header. The option requests an unsigned 32-bit cumulative packet-drop count as ancillary data on received socket packets.
- Decode the 4-byte counter using `ByteOrder.nativeOrder()`; do not assume network byte order.
- The counter is only observed when a datagram is received. A final sentinel datagram after the drain phase should be used to make a post-overflow counter observable, while ensuring the sentinel itself is excluded from the data-sequence count.

## 4. Proposed test-only implementation

Use a raw UDP socket created with `android.system.Os.socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP)` and close it deterministically in `finally`.

1. On API 31+, set `SO_RCVBUF` to the tier's requested value. The public app SDK does not expose `Os.getsockoptInt`; the test reports the effective value as `NOT_READABLE_PUBLIC_API` rather than using a hidden API or guessing.
2. Enable `SO_RXQ_OVFL` with `Os.setsockoptInt(fd, SOL_SOCKET, 40, 1)`.
3. If enabling the option returns `ENOPROTOOPT` or another unsupported-option error, mark the overflow counter **UNSUPPORTED** and preserve the sequence-loss characterization; do not silently treat missing ancillary data as zero drops.
4. Bind to IPv4 loopback and discover the ephemeral port with `Os.getsockname`.
5. Inject deterministic IPv4/UDP packets through the real TUN descriptor, with unique sequence IDs and bounded counts.
6. Run three controlled receiver modes:
   - **Paused / small queue:** bind receiver but do not call recv during the burst; request 4096 bytes and record effective value.
   - **Paused / larger queue:** same burst and packet rate with a larger requested receive buffer (for example 64 KiB, subject to kernel cap).
   - **Concurrent drain:** same burst while a dedicated receiver thread drains with `Os.recvmsg` and a bounded `SO_RCVTIMEO`.
7. For each received datagram, parse the sequence ID and all returned ancillary messages. Record the latest unsigned 32-bit `SO_RXQ_OVFL` counter.
8. Send one uniquely marked sentinel after the data drain and receive it with `recvmsg`; capture the final cumulative counter if supplied.
9. Compare results across modes. Do not use timing sleeps as synchronization; use latches/barriers and monotonic deadlines.

## 5. API 24/29 safety

The API-31 helper is a separate class, loaded reflectively only after `Build.VERSION.SDK_INT >= 31`. The test entrypoint itself has no direct `StructMsghdr`/`StructCmsghdr` references. API24 and API29 compatibility builds completed successfully for this revision.

## 6. Interpretation rules

- **Confirmed socket queue loss:** the sequence IDs are missing and the cumulative `SO_RXQ_OVFL` counter increases by a compatible count. Report the exact observed counter and missing count; do not assume they must match perfectly if packets are lost before entering the socket queue.
- **Receiver scheduling/buffer sensitivity:** loss is materially reduced by larger effective receive buffer or concurrent draining. This supports a receiver queue/scheduling bottleneck, but only the overflow counter localizes kernel socket-queue drops.
- **Loss persists with zero overflow counter:** do not attribute loss to the UDP socket queue; investigate the TUN-to-stack path and packet format/routing next.
- **Counter unsupported or absent:** result is INCONCLUSIVE for exact loss point. Keep the sequence metrics and do not report zero overflow.
- A successful JUnit run means the diagnostic completed its configured measurements, not that delivery was lossless. Inspect each tier's `valid=true/false`; a completed run can still contain invalid/malformed observations and must then be reported as inconclusive for that tier.
- This is a local test harness only. It does not validate the production SoftEther packet pump, JNI, or native transport.

## 7. Production-change gate

Do not modify `VLanAndroidPacketPump.h`, JNI, or native SoftEther packet delivery based solely on the previous UDP receiver-pressure result. First obtain:
1. a physical API33 result with `SO_RXQ_OVFL` support status and counter;
2. a larger-buffer comparison;
3. a concurrent-drain comparison;
4. preserved TUN write and sequence evidence.

Only then choose a targeted production fix, if the evidence points to production code. If the diagnostic localizes loss to the test receiver's queue, fix the test/consumer drain behavior rather than changing the production TUN packet pump.

## 8. Implementation and CI evidence — 2026-12-21

Implemented in:
- `TunUdpRxqOverflowProbeTest.kt` — API guard and reflective helper loading.
- `TunUdpRxqOverflowApi31.kt` — raw UDP receiver, `SO_RXQ_OVFL`, three receiver modes, deterministic packet IDs, ancillary counter parsing, and sentinel observation.

Source commit: `3e6ace7679af7264a8b173a6bd95651c8bfbcfdb`.

CI:
- JNI/API matrix run `50783869671`: all three jobs succeeded (API24, API29 diagnostics, API29 standard).
- API24 compatibility run `50783869599`: success.
- API29 comparison run `50783869718`: success.

Verified API29 arm64 artifact:
- Artifact ID: `17429598624` (`softether-official-runtime-api29-arm64-diagnostics`).
- ZIP SHA-256: `3f80e960c5de4207450724153f19066bbc1eb3495c54a73148595e64aec91fc8`.
- Consumer APK SHA-256: `f3366008398d01a5c7d743ce411c8c6dd6b6247c3723c5961891943ea6de41d5`.
- AndroidTest APK SHA-256: `137587440420f15bfbb410e8803b08c90b023638004362d186ba1d4da8274e91`.
- DEX inspection confirmed both `TunLifecycleBarrierProbeTest.workerMustStopAndJoinBeforeOwnerClosesTunDescriptor` and `TunUdpRxqOverflowProbeTest.comparesSocketOverflowCounterAcrossReceiverModes`, plus the API31 helper and `RXQ_OVFL_DIAGNOSTIC_RESULT` marker.

The artifact includes the native arm64 SoftEther libraries and both APKs. CI/package verification is complete; **no new physical API33 result exists yet**. The physical test must determine whether `SO_RXQ_OVFL` is supported and whether its counter is actually returned by this device's kernel. A successful JUnit run is diagnostic completion, not proof of lossless delivery.

## 9. References

- Android `StructMsghdr` API (added API 31): https://developer.android.com/reference/android/system/StructMsghdr
- Android `StructCmsghdr` API (added API 31): https://developer.android.com/reference/android/system/StructCmsghdr
- Android `Os.recvmsg` API diff (API 31): https://developer.android.com/sdk/api_diff/31/changes/android.system.Os
- Android libcore native conversion of `msg_control`: https://android.googlesource.com/platform/libcore/+/refs/heads/main/luni/src/main/native/NetworkUtilities.cpp
- Linux `SO_RXQ_OVFL` semantics: https://man7.org/linux/man-pages/man7/socket.7.html
- Linux UAPI numeric constants (`SOL_SOCKET=1`, `SO_RXQ_OVFL=40`): https://github.com/torvalds/linux/blob/master/include/uapi/asm-generic/socket.h


## 10. Physical API33 result and parser defect — 2026-12-21

The first Redmi Note 10 / Android 13 run completed the lifecycle test but the
RXQ test stopped in `paused-small`:

- 256 full-length TUN writes;
- `rxqOption=ENABLED`;
- `rxqCounter=249`, `cmsgCount=1`;
- 8 receive operations were classified malformed, zero were accepted as
  payloads, and the sentinel was not recognized;
- `paused-large` and `concurrent-small` did not run.

Source inspection identified a deterministic parser defect in the API31 helper:
it called `buffer.flip()` after `Os.recvmsg()`. Android libcore's native
`recvmsg` implementation writes received bytes directly into the
`ByteBuffer` backing storage; it does not advance the Java buffer position.
Consequently, the position remained zero, `flip()` set the limit to zero, and
the subsequent copy produced an empty byte array for every received datagram.
This explains the eight malformed observations and the unrecognized sentinel;
it does not invalidate the kernel's separately delivered ancillary counter.

The implementation now copies exactly the syscall-returned byte count from
`buffer.array()`, without flipping the buffer. It also records bounded
malformed samples (length, source, flags, and payload prefix) if parsing still
fails. Malformed/duplicate observations no longer abort the first tier; all
three modes are allowed to complete and each summary includes `valid=true/false`.
This is still diagnostic-only code. No production packet pump, JNI, TLS, or
native SoftEther code was changed.

Relevant Android platform source:
- `NetworkUtilities.cpp`, especially `getScopedBytesFromByteBuffer` and
  `convertStructMsghdrAndmsghdr`: https://android.googlesource.com/platform/libcore/+/master/luni/src/main/native/NetworkUtilities.cpp
- `StructMsghdr` public API: https://developer.android.com/reference/android/system/StructMsghdr

The counter value 249 is consistent with 249 kernel socket-queue drops from
the 256 data datagrams plus one sentinel, with eight datagrams delivered to
the receiver (seven data datagrams and the sentinel). Because the first run's
payload parser was defective, treat that arithmetic as a strong consistency
check, not as a substitute for the corrected three-mode rerun.


## 11. Corrected diagnostic artifact — 2026-12-21

The parser fix (`57099fe16b0eed50ae778183a398cf5d54556ba0`) and the test-entrypoint change (`df1a47a3abec89f02878bff7f819264e6297731c`) were included in JNI/API matrix run `50789437897`; API24, API29 standard, and API29 diagnostics jobs all succeeded.

The API29 diagnostics artifact is `17432068444` (`softether-official-runtime-api29-arm64-diagnostics`), ZIP SHA-256:
`7ed7ca2f4c98154d143b5947d0a8257e8499f817102326b0a37a9c0d8dd8bd4d`.

Extracted APK hashes:
- Consumer: `629123a1fc627ac8d330cb8c58b66a67d8c27dbe4006298beb24dbdb6d70e2f3`
- AndroidTest: `7ac6ad8018c8c32336c9557fbe066796783ff14342dfb9b5aca0da675b410956`

The AndroidTest APK DEX was inspected and contains `TunUdpRxqOverflowApi31`, `TunUdpRxqOverflowProbeTest`, `TunLifecycleBarrierProbeTest`, the `paused-large` tier marker, and the explicit `NOT_READABLE_PUBLIC_API` effective-buffer marker. This establishes that the corrected diagnostic classes are packaged, not that the physical measurements are valid.

**Next gate:** install this matching APK pair on the API33 Redmi Note 10, run lifecycle and RXQ tests, and retain all three tier summaries plus full logcat. No VPN server is used by this local TUN diagnostic. Do not modify production packet pump/JNI/native SoftEther until the corrected measurements localize the loss.


## 12. Concurrent-tier timeout analysis and correction — 2026-12-21

The corrected physical API33 rerun produced valid `paused-small` and `paused-large` summaries but timed out in `concurrent-small`. Source inspection found that the receiver waited for the sentinel or a 12-second deadline, while the caller also joined for exactly 12 seconds. If the sentinel is dropped, the worker waits until its deadline; the caller can observe it still alive at the same deadline boundary. The previous code did not record the worker exit reason or partial concurrent metrics, so the physical log cannot distinguish a dropped sentinel from deadline/scheduler boundary behavior.

The diagnostic-only correction in commit `6634329f46c7cef22526737f1af7112ecf44832c`:
- signals producer completion independently of sentinel receipt;
- permits the receiver to exit after one bounded idle timeout after producer completion, even if the sentinel was lost;
- gives `join()` 2 seconds beyond the receiver deadline;
- records receiver stop reason and exact data/sentinel TUN write counts in tier summaries and failure messages.

This avoids treating sentinel delivery as the only completion signal and avoids sharing the exact same deadline between worker and join. The physical concurrent tier must be rerun to validate the correction. This remains a test-harness fix; it does not justify changing production packet pump/JNI/native SoftEther code.


## 13. Non-blocking receiver hardening

The first correction separated producer completion from sentinel receipt, but the worker still depended on a blocking `recvmsg()` timeout to observe the producer-completion latch. The follow-up hardening in commits `103a2f61849922ce0681101659d541542fcf231d` and `928fcc216f85a357405bf973649e6fcb62b58715` changes the receiver FD to `O_NONBLOCK` using `fcntl`. The worker polls without blocking, sleeps briefly between empty reads, and after producer completion requires a 150 ms quiet window; a late packet resets the window. The worker also has a 15-second hard deadline, with a longer caller join deadline.

The concurrent tier's validity now requires 256 full data writes, one full sentinel write, no malformed/duplicate datagrams, and a valid stop reason (`SENTINEL` or `IDLE_AFTER_PRODUCER_DONE`). This makes incomplete producer work or deadline termination explicitly invalid rather than silently treating the tier as a valid measurement.

This is a test-harness-only correction. API24/API29/API31 compilation and physical API33 rerun are pending.

## 14. Strict loss-accounting validity gate — 2026-12-21

A final source audit found that the previous `valid` calculation checked complete TUN writes, malformed/duplicate payloads, and receiver exit, but did not require the number of missing sequence IDs to agree with the kernel's `SO_RXQ_OVFL` drop counter. As a result, a tier could have been marked valid even when packets were missing but their loss location was not established.

Commits:
- `d4b1bdc3b146f5c8d9accb6b4b4137a4fcb09f77`: require missing data sequences to match the enabled socket overflow counter.
- `7b1d6ac3979833eb8c6859f35ecd074bb6c5d2ed`: account separately for a dropped sentinel and wait for a bounded 150 ms quiet window after sentinel write in paused tiers.

The revised validity contract is:
- all 256 data TUN writes and the sentinel TUN write must be complete;
- no malformed or duplicate datagrams;
- each numbered missing data datagram must be accounted for by `SO_RXQ_OVFL`;
- if the sentinel was not received, exactly one additional socket drop must be reflected in the overflow counter;
- the receiver must observe the sentinel or exit after the bounded post-producer/post-sentinel quiet window; a hard deadline is invalid.

Summaries now expose `lossAccounting=NO_LOSS`, `SO_RXQ_OVFL_CONFIRMED`, or `UNATTRIBUTED_OR_INCONSISTENT`. This intentionally prevents an unexplained missing packet from becoming a green `valid=true`. The changes remain confined to the diagnostic instrumentation helper; production packet pump, JNI, TLS, and upstream SoftEther sources remain untouched.

**Verification status:** source commits are present on `feature/softether-native-engine`; fresh CI and a physical API33 rerun are still required. Do not reuse the earlier APKs for this revision.

## 15. API24/API29 build verification for strict RXQ revision — 2026-12-21

The strict loss-accounting source revision is in commit
`7b1d6ac3979833eb8c6859f35ecd074bb6c5d2ed`. The branch tip
`00f3cea373b633c40f1ff37d186a75d99eadfdad` adds only this document's
verification/design record after that code commit; the RXQ helper and test
sources are unchanged between those two commits.

Dedicated workflow evidence for the code commit:

- JNI/API matrix run `50818127972`: all three jobs succeeded:
  - API24 / arm64 / normal native build;
  - API29 / arm64 / normal native build;
  - API29 / arm64 / diagnostic native build.
- API24 official sample run `50818127812`: success.
- API29 official sample comparison run `50818127877`: success.
- The API29 diagnostic job completed all steps, including native Cedar,
  Mayaqua and JNI build, standalone runtime/consumer build, AAR/APK native
  packaging checks, VpnService manifest checks, and compiled-class checks.
- The AndroidTest APK DEX was independently inspected after artifact download.
  It contains `TunUdpRxqOverflowApi31`,
  `TunUdpRxqOverflowProbeTest`,
  `comparesSocketOverflowCounterAcrossReceiverModes`,
  `paused-large`, and the
  `RXQ_OVFL_DIAGNOSTIC_RESULT` marker.

Matching API29 diagnostic artifact:

- Artifact ID: `17445976462`
  (`softether-official-runtime-api29-arm64-diagnostics`).
- ZIP SHA-256:
  `8ec2c2576321aa2de8e62a2275e214864dac151f639c2c152b6532b6e31fa252`.
- Consumer APK SHA-256:
  `9b7d378060e9f71050934b761287221010150e53ccaa6f79caf4d67fa934a82e`.
- AndroidTest APK SHA-256:
  `74c7835c51751207673f3c5d9935c75e02a4d884cd34c0e148c59700a627ffe9`.
- The ZIP contains the matching consumer APK, AndroidTest APK, release AAR,
  and arm64 `libvpnm_softether_official.so`, `libcedar.so`, and
  `libmayaqua.so`.

Separate root Android CI evidence:

- Run `50818156377` on documentation-only tip
  `00f3cea373b633c40f1ff37d186a75d99eadfdad` succeeded.
- Its JUnit report contains 1,645 tests, 0 failures, 0 errors, and 1 skipped.
- This root workflow's `:SoftEtherClient:assembleDebugAndroidTest` is a
  different project/test target; it is not the standalone RXQ consumer build.
  The standalone RXQ compilation/package proof comes from JNI/API matrix run
  `50818127972`, not from the root Android CI run.

**Execution boundary:** these workflows compile and package instrumentation;
they do not execute Android instrumentation tests on a device. No corrected
physical API33 run is established by these CI results.

### Physical API33 execution

Use the matching consumer + AndroidTest APK pair from artifact
`17445976462` on the Redmi Note 10 / Android 13 / API33. The consumer package
is built with `softetherPocApiLevel=29`, so its application ID is
`vn.unlimit.softether.engine.consumer.api29`; the instrumentation runner is
`vn.unlimit.softether.engine.consumer.api29.test/androidx.test.runner.AndroidJUnitRunner`.

1. Install the consumer APK, then the matching AndroidTest APK. Do not mix APKs
   from different workflow runs or artifact IDs.
2. Run `TunDescriptorProbeTest` first. If VPN consent is not yet granted, the
   test opens Android's system consent screen and intentionally fails. Approve
   the prompt and rerun the test; require it to pass before continuing.
3. Run `TunLifecycleBarrierProbeTest` and require the worker-stop/join
   assertion to pass.
4. Run `TunUdpRxqOverflowProbeTest`. It must emit exactly three tier
   summaries — `paused-small`, `paused-large`, and `concurrent-small` —
   and every summary must contain `valid=true`.
5. Preserve the complete instrumentation output and Logcat entries under
   `VpnMTunRxqOvflProbe` and `VpnMTunLifecycleProbe`. Verify all 256 full
   data writes, one full sentinel write, missing sequence IDs, overflow
   counter, `lossAccounting`, and receiver stop reason for each tier.
6. Verify the probe TUN is closed after the test and no test service/worker
   remains active.

This diagnostic uses a local test TUN and loopback UDP receiver; it does not
require a VPNGate or real SoftEther server. Keep production packet-pump,
JNI, TLS, and upstream Cedar/Mayaqua unchanged until the physical result
localizes any remaining loss. CI success is build/package evidence only, not
physical acceptance or proof of lossless delivery.


## 16. Latest API29 RXQ artifact and JNI-handle revision — 2026-12-21

The branch now includes the opaque nonzero JNI-handle correction:
- `a5280b20b6b98a1cd96de0bb741dfb0b28106777`: helper guards reject only
  `0L`, not all negative `jlong` values; unit tests cover sign-bit-set
  nonzero handles and the zero sentinel.
- `596ad43dc2a3c654b2c7b7f373c050e884cce15a`: documents the opaque-handle
  contract at the coordinator boundary.

Fresh dedicated build evidence for the revision:
- JNI/API matrix run `50830429133`: all three jobs succeeded — API24 arm64
  normal, API29 arm64 normal, and API29 arm64 diagnostic.
- API24 official sample rerun `50830429136` (attempt 2): succeeded.
- API29 official sample run `50830429235`: succeeded.
- These jobs establish native compilation and consumer/instrumentation
  packaging. They do not execute instrumentation on a physical device.

Latest API29 diagnostic artifact:
- Artifact ID: `17451531110`
  (`softether-official-runtime-api29-arm64-diagnostics`).
- Artifact ZIP SHA-256:
  `fbff20220c00fe6b8c3ebe0197b4309126703b01960c69b44319e377cec55404`.
- Consumer APK SHA-256:
  `5aec575ba5c162e6ff39610acd4527692921d863d478d498311da1072d607b65`.
- AndroidTest APK SHA-256:
  `0a7ddde9f581a6c2ed54886ffca93643fcc0cd121b8be09554f7121536381500`.
- ZIP includes the release AAR, consumer APK, AndroidTest APK and arm64
  `libcedar.so`, `libmayaqua.so`, and `libvpnm_softether_official.so`.
- The AndroidTest DEX contains `TunUdpRxqOverflowProbeTest` and the RXQ
  diagnostic markers. The Kotlin helper handle unit tests belong to the
  separate root `dns-tests` suite and are not expected inside this consumer
  instrumentation APK.

A matching physical test kit was assembled from this exact artifact:
`VpnM-SoftEther-API29-RXQ-physical-test-kit-latest.zip`. Its README carries
the artifact ID, source commit, install/instrumentation commands and APK hashes.
Do not mix these APKs with the earlier artifact `17445976462`.

Root Android CI run `50830429110` initially failed at the app unit-test stage:
`MirrorValidationTest.mirrorDiscoveryAcceptsTheDirectoryPageAndItsOneValidLink`
threw `NoSuchElementException` at line 673. The preceding
`Split-routing and SoftEther unit tests` step succeeded. This is not evidence
of a SoftEther native-build failure. The failed job was rerun as job
`156891838364`; its rerun was still in progress when this section was written.
Do not mark root CI green until that rerun completes.

**Physical execution remains outstanding.** The Redmi Note 10 / Android 13 /
API33 descriptor, lifecycle-barrier and strict RXQ tests have not been run
from this environment. The artifact and test kit are ready for that device
execution, but CI packaging is not a substitute for it.
