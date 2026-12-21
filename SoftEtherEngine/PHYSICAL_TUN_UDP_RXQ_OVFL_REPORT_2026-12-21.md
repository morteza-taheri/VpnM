# Physical TUN UDP SO_RXQ_OVFL Diagnostic Report — 2026-12-21

**Physical run disposition:** INCOMPLETE / INCONCLUSIVE for three-mode comparison  
**Lifecycle test:** PASS  
**UDP test:** FAIL in the first tier because the diagnostic parser classified received datagrams as malformed  
**Device:** ADB serial `5585fecc`, Redmi Note 10, Android 13 / SDK 33, arm64-v8a  
**Branch:** `feature/softether-native-engine`

## 1. Artifact integrity and installation

The operator reported that both APK hashes matched the expected artifact:

| Artifact | SHA-256 |
|---|---|
| `consumer-debug.apk` | `f3366008398d01a5c7d743ce411c8c6dd6b6247c3723c5961891943ea6de41d5` |
| `consumer-debug-androidTest.apk` | `137587440420f15bfbb410e8803b08c90b023638004362d186ba1d4da8274e91` |

Only the two previously authorized test package IDs were uninstalled/reinstalled on device `5585fecc`. VPN consent was granted through Android's standard UI. TLS remained Standard validation. No VPN server was used.

## 2. Lifecycle barrier result

**PASS — fixture-only lifecycle contract.**

- Phase A: worker stopped while parked; `ops=0`.
- Phase B: one 28-byte TUN write completed; worker remained alive at the barrier.
- Both legacy and guarded owner-close calls were rejected while the worker was alive.
- PFD and borrowed FD remained valid after rejected close attempts.
- Worker exited and was joined; final owner close then invalidated the descriptor.

This proves the fixture's stop/join/close ordering only. It does not exercise the production SoftEther worker or packet pump.

## 3. UDP RXQ first-run measurements

The run stopped during `paused-small`; the other two modes were not executed.

| Metric | paused-small |
|---|---:|
| Expected data datagrams | 256 |
| Full-length TUN writes | 256 |
| Parsed valid datagrams | 0 |
| Parser malformed count | 8 |
| Missing sequence IDs (as parsed) | 1–256 |
| Duplicates | 0 |
| `SO_RXQ_OVFL` | ENABLED |
| Overflow ancillary counter | 249 |
| Ancillary message count | 1 |
| Sentinel recognized | false |
| Requested `SO_RCVBUF` | 4096 |
| Effective `SO_RCVBUF` | NOT_READABLE_PUBLIC_API |

The operator reported no remaining TUN or worker after the run and confirmed `tun0` was removed.

## 4. Root cause found in the diagnostic parser

The API31 helper used this sequence:

1. `Os.recvmsg(fd, header, 0)` filled the receive buffer.
2. The code called `buffer.flip()`.
3. It copied `buffer.remaining()` bytes.

Android libcore's native `recvmsg` implementation writes into the backing storage of the supplied ByteBuffer but does not advance its Java position. With the position still zero, `flip()` set the limit to zero. The parser therefore copied an empty array and classified every received datagram as malformed. The sentinel could not be recognized for the same reason.

The eight malformed receive operations are consistent with seven data datagrams plus the sentinel being delivered to the receiver. Together with the reported cumulative socket overflow counter of 249, this is arithmetically consistent with 249 drops among 256 data datagrams plus one sentinel. It is a strong consistency check, but the corrected rerun is required before treating the sequence accounting as fully verified.

Platform references:
- https://android.googlesource.com/platform/libcore/+/master/luni/src/main/native/NetworkUtilities.cpp
- https://developer.android.com/reference/android/system/StructMsghdr

## 5. Diagnostic-only correction committed

Commit: `57099fe16b0eed50ae778183a398cf5d54556ba0`

File:
`SoftEtherEngine/android/official-runtime-library/consumer/src/androidTest/java/vn/unlimit/softether/engine/consumer/TunUdpRxqOverflowApi31.kt`

Changes:
- Removed `flip()` and copy exactly `count` bytes from the heap buffer backing array.
- Added bounded malformed samples containing length, source, flags, and payload prefix.
- Malformed/duplicate observations no longer abort the first tier; the three receiver modes can all complete.
- Each tier summary now includes `valid=true/false`.

No production packet pump, JNI, TLS, or native SoftEther code was changed. This commit has not yet been physically tested. CI/build verification must precede issuing the corrected APKs.

## 6. Required next step

Build and verify the updated API31 diagnostic artifact, then rerun both:
- `TunLifecycleBarrierProbeTest`
- `TunUdpRxqOverflowProbeTest`

The corrected UDP run must emit summaries for `paused-small`, `paused-large`, and `concurrent-small`. Preserve the complete instrumentation output and logcat. Do not infer production packet-pump failure from this isolated socket-pressure probe.
