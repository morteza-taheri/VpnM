# Android TUN UDP Receiver Queue Overflow Diagnostic Design

**Status:** DESIGN COMPLETE / IMPLEMENTATION PENDING / NO NEW PHYSICAL RESULT  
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
- requested and effective `SO_RCVBUF`;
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

1. On API 31+, set `SO_RCVBUF` to the tier's requested value and read back the effective value.
2. Enable `SO_RXQ_OVFL` with `Os.setsockoptInt(fd, SOL_SOCKET, 40, 1)`.
3. If enabling the option returns `ENOPROTOOPT` or another unsupported-option error, mark the overflow counter **UNSUPPORTED** and preserve the sequence-loss characterization; do not silently treat missing ancillary data as zero drops.
4. Bind to IPv4 loopback and discover the ephemeral port with `Os.getsockname`.
5. Inject deterministic IPv4/UDP packets through the real TUN descriptor, with unique sequence IDs and bounded counts.
6. Run three controlled receiver modes:
   - **Paused / small queue:** bind receiver but do not call recv during the burst; request 4096 bytes and record effective value.
   - **Paused / larger queue:** same burst and packet rate with a larger requested receive buffer (for example 64 KiB, subject to kernel cap).
   - **Concurrent drain:** same burst while a dedicated receiver loop drains using `Os.poll` + `Os.recvmsg`.
7. For each received datagram, parse the sequence ID and all returned ancillary messages. Record the latest unsigned 32-bit `SO_RXQ_OVFL` counter.
8. Send one uniquely marked sentinel after the data drain and receive it with `recvmsg`; capture the final cumulative counter if supplied.
9. Compare results across modes. Do not use timing sleeps as synchronization; use latches/barriers and monotonic deadlines.

## 5. API 24/29 safety

The API-31 classes must not be referenced from a test class that the API-24/29 runner eagerly verifies. Prefer a separate API-31-only helper loaded reflectively after checking `Build.VERSION.SDK_INT >= 31`, or an equivalent isolated source-set arrangement. Keep existing API24/API29 builds compiling and ensure their test discovery does not resolve `StructMsghdr` / `StructCmsghdr`.

## 6. Interpretation rules

- **Confirmed socket queue loss:** the sequence IDs are missing and the cumulative `SO_RXQ_OVFL` counter increases by a compatible count. Report the exact observed counter and missing count; do not assume they must match perfectly if packets are lost before entering the socket queue.
- **Receiver scheduling/buffer sensitivity:** loss is materially reduced by larger effective receive buffer or concurrent draining. This supports a receiver queue/scheduling bottleneck, but only the overflow counter localizes kernel socket-queue drops.
- **Loss persists with zero overflow counter:** do not attribute loss to the UDP socket queue; investigate the TUN-to-stack path and packet format/routing next.
- **Counter unsupported or absent:** result is INCONCLUSIVE for exact loss point. Keep the sequence metrics and do not report zero overflow.
- A successful test run means the diagnostic completed and collected valid measurements, not that delivery was lossless.
- This is a local test harness only. It does not validate the production SoftEther packet pump, JNI, or native transport.

## 7. Production-change gate

Do not modify `VLanAndroidPacketPump.h`, JNI, or native SoftEther packet delivery based solely on the previous UDP receiver-pressure result. First obtain:
1. a physical API33 result with `SO_RXQ_OVFL` support status and counter;
2. a larger-buffer comparison;
3. a concurrent-drain comparison;
4. preserved TUN write and sequence evidence.

Only then choose a targeted production fix, if the evidence points to production code. If the diagnostic localizes loss to the test receiver's queue, fix the test/consumer drain behavior rather than changing the production TUN packet pump.

## 8. References

- Android `StructMsghdr` API (added API 31): https://developer.android.com/reference/android/system/StructMsghdr
- Android `StructCmsghdr` API (added API 31): https://developer.android.com/reference/android/system/StructCmsghdr
- Android `Os.recvmsg` API diff (API 31): https://developer.android.com/sdk/api_diff/31/changes/android.system.Os
- Android libcore native conversion of `msg_control`: https://android.googlesource.com/platform/libcore/+/refs/heads/main/luni/src/main/native/NetworkUtilities.cpp
- Linux `SO_RXQ_OVFL` semantics: https://man7.org/linux/man-pages/man7/socket.7.html
- Linux UAPI numeric constants (`SOL_SOCKET=1`, `SO_RXQ_OVFL=40`): https://github.com/torvalds/linux/blob/master/include/uapi/asm-generic/socket.h
