# SoftEther Android vs Desktop Performance Benchmark Plan

**Status:** benchmark protocol and source-audit baseline; no performance result claimed and no runtime tuning approved.  
**Branch:** `feature/softether-native-engine`  
**Pinned official SoftEther source:** `5be682bda753b65a24b9ee87edf336a105a9a87a`  
**Primary objective:** explain and eliminate the Android performance gap versus a computer when both use the same SoftEther server and fixed network.

## 1. Why this is a release-level objective

The native Android engine was started in part because the existing Android SoftEther module delivered substantially lower speed than the computer client under an otherwise fixed server/network setup. A successful handshake, stable TUN, or passing lifecycle test does not resolve that original problem.

Acceptance must cover both:
- **Correctness:** stable, leak-free bidirectional tunnel with correct routing and certificate validation.
- **Performance:** repeatable useful goodput and latency approaching the desktop reference under controlled, equivalent conditions.

Do not call the module complete based only on connection success.

## 2. Fair comparison requirements

Use one controlled server and one physical underlay at a time. Keep the following identical wherever the clients permit:

- Same SoftEther server instance, listener/port, hub, account, authentication and server-side policy.
- Same physical network, access point/router, ISP path and test endpoint.
- Same address family (IPv4 or IPv6), protocol/transport and UDP-acceleration state.
- Same test direction, payload, duration, concurrency and remote test host.
- Same TUN/virtual MTU where comparable; record any unavoidable client difference.
- Compression disabled for the primary baseline (`UseCompress=false`), matching the current Android account builder.
- TLS certificate verification enabled on both clients. Do not disable validation to improve a benchmark result.
- Same server load window; alternate Android and desktop runs rather than measuring one device only during a quiet period.

Record client build/version, upstream SoftEther commit, Android build fingerprint/API, desktop OS/client version, CPU model, network link speed, signal strength, battery level, thermal state, server CPU/load, and all connection settings.

The desktop reference should use the same pinned upstream SoftEther version when possible. If it cannot, explicitly record the version difference rather than treating the comparison as perfectly equivalent.

## 3. Workload and run matrix

Run each test at least five times after one warm-up run. Use a fixed duration (suggested 60 seconds per direction) and report median plus min/max; retain raw per-second samples.

| Workload | Direction | Purpose |
|---|---|---|
| Single TCP download | Server/test host → client | Bulk receive goodput |
| Single TCP upload | Client → server/test host | Bulk send goodput |
| Bidirectional TCP | Both directions | Full-duplex contention |
| Multiple TCP flows | Both directions | Parallel-flow scaling / queue behavior |
| UDP fixed-rate sweep | Both directions | Loss, jitter and saturation point |
| Idle + small request/response | Both directions | Baseline latency and responsiveness |

Run the matrix separately for:
1. UDP acceleration active and confirmed ready.
2. UDP acceleration unavailable/disabled, with the TCP fallback path confirmed.
3. IPv4 and IPv6 only when the server and network genuinely support both.

Never label a run “UDP accelerated” merely because a UDP socket exists. Record the native connection diagnostics and confirm the accelerator is in the ready state. Keep fallback runs separate.

## 4. Required metrics

### User-visible network performance
- Useful application goodput (Mbit/s), separately for upload and download.
- Median, p95 and p99 RTT; jitter (state the exact calculation).
- UDP loss and reordering; TCP retransmissions where observable.
- Time to first useful payload and time to reach steady state.
- Connection drops/reconnects during the run.

### Android resource cost
- App/native process CPU time and utilization, split by core where available.
- CPU time per GiB transferred (more comparable than a single utilization snapshot).
- Peak and steady-state RSS/PSS.
- Allocation/GC activity on the managed side.
- Battery/energy delta and thermal throttling indicators.

### Data-plane diagnostics
- Bytes and packets at TUN ingress/egress and native transport.
- Packet size distribution, MTU/fragmentation/ICMP-too-big observations.
- UDP accelerator state transitions and TCP/R-UDP fallback duration.
- Queue occupancy/high-water marks, queue admission failures and drops by reason.
- TUN read/write counts, EAGAIN/EINTR/fatal errors, and packet-pump scheduling delay.
- JNI/native callback counts and time spent in DNS/socket-protection callbacks (sampled, not per-packet logging).

Counters must distinguish original payload bytes from compressed/wire bytes. Do not add synchronous per-packet log output to a throughput benchmark.

## 5. Existing source-audit findings to correlate with measurements

These are source-level observations, not proof that any one is the measured bottleneck:

1. **UDP accelerator packet sizing:** the pinned source derives its UDP payload budget from a fixed 1454-byte PPPoE-oriented baseline (1426 bytes IPv4 outer, 1406 bytes IPv6 outer). The calculated encrypted inner TCP MSS is 1309/1289 bytes. This is not a measured path MTU and must not be increased without capture/loss testing.
2. **Send-queue congestion behavior:** the inspected Cedar sender can drain/free all blocks in a selected connection queue when its socket FIFO quota is reached. Correlate any throughput collapse with queue occupancy and exact drop counters before considering a policy change.
3. **Receive budgets:** Cedar's global queue budget counts blocks rather than bytes; its FIFO budget is byte-based. Queue-budget pressure and FIFO read throttling are different events and must have separate telemetry.
4. **Compression:** the current Android CFG builder requests `useCompress=false`. Keep that as the baseline. Compression ON is a separate experiment, not a speculative speed optimization; it can add per-packet zlib CPU/allocation cost for HTTPS/QUIC/media traffic.
5. **TUN packet pump:** the current isolated packet-pump helper retains partial-write offsets and can call `write_tun` again with a suffix. Android TUN is packet-oriented; this is already tracked as TUN-06 and must be resolved with descriptor evidence before production integration. Do not benchmark around a packet-integrity ambiguity.
6. **Integration boundary:** the official Cedar/Mayaqua runtime and packet pump remain in the isolated consumer/test path. They are not yet the production `SoftEtherVpnService` engine. Isolated consumer measurements must not be presented as production-app performance.

References:
- `docs/SOFTETHER_DATA_PLANE_AUDIT.md`
- `docs/SOFTETHER_CEDAR_MEMORY_BUDGET_AUDIT.md`
- `docs/SOFTETHER_COMPRESSION_PERFORMANCE_AUDIT.md`
- `SoftEtherEngine/SOFTETHER_NEXT_STAGE_BUILD_AND_TUN06_AUDIT_2026-12-21.md`

## 6. Bottleneck-isolation sequence

Use the following order so that a tuning change is tied to evidence:

1. **Underlay control:** measure the same endpoint without VPN on desktop and Android. If the raw underlay differs materially, stabilize it before attributing the gap to SoftEther.
2. **Server control:** capture server CPU, NIC utilization, per-session throughput and concurrent load. Rule out server saturation.
3. **Transport comparison:** compare confirmed UDP acceleration with TCP fallback using the same client/device/server.
4. **TUN boundary:** measure packet/byte rates and time at TUN read/write; verify packet boundaries and no unexplained short writes.
5. **Cedar queues:** correlate throughput/latency dips with queue occupancy, backpressure, drop reason and worker scheduling.
6. **JNI/managed boundary:** quantify copies, callback frequency and thread handoffs. Optimize only a measured hot path.
7. **MTU/MSS:** use packet capture and path-MTU evidence; test one value at a time and watch fragmentation, retransmits and loss.
8. **CPU/compression:** compare compression OFF/ON only as a separate controlled experiment, measuring goodput, CPU/GiB, p95 latency and energy.

Do not change several variables in one commit. Preserve a known-good baseline build and publish raw result files with each experiment.

## 7. Comparison and acceptance reporting

For each metric, report Android and desktop side by side, plus the Android/desktop ratio. Do not compress upload and download into one score.

A report must include:
- Exact build and device identities.
- Exact server/network and transport settings.
- Raw samples and summary statistics.
- Android/desktop ratios for download, upload, RTT and CPU/GiB.
- Any invalid or discarded run and the reason.
- A conclusion separating measured bottlenecks from hypotheses.

No fixed percentage threshold is assigned yet: first obtain a reproducible baseline and quantify the current gap. Then set an explicit target with the project owner based on those measurements.

## 8. Current evidence gap / next gate

As of this document, CI has built and packaged the isolated API29 arm64 official runtime and diagnostic consumer, but no physical Android RXQ/TUN acceptance result or controlled Android-versus-desktop throughput benchmark has been recorded. The Redmi Note 10 / Android 13 / API 33 remains the intended physical Android target.

**Next gate:** pass the local TUN descriptor, lifecycle-barrier and strict RXQ diagnostics on the physical Android device; then establish the same-server/same-network desktop and Android baseline before changing Cedar queues, MSS, compression, or packet-pump behavior.


## 9. Newly isolated high-priority candidate: downlink wake-up latency

A direct read of the pinned upstream Android VLAN loop adds one important candidate to the performance investigation:

- `VLanAndroid.h` defines `ANDROID_GETNEXT_TIMEOUT_MS = 10`.
- In `VLanAndroid.c`, the data-plane worker calls `poll()` with a one-entry pollfd array containing only `v->TunFd` and `POLLIN`.
- The loop then reads one TUN packet (if present), drains the Cedar IPC-to-TUN receive queues, and yields with `SleepThread(0)`.
- A downlink packet arriving into the Cedar IPC receive queue does not itself make the TUN fd readable. The one-fd `poll()` therefore has no direct wake-up source for that event.

**Implication:** during a downlink-only or mostly-downlink workload, a packet that arrives just after the worker enters `poll()` can wait for the timeout (up to 10 ms) before the next queue-drain pass. This is a scheduling/latency hypothesis from the source control flow, not a measured 10 ms floor for every packet and not proof of a hard throughput cap. Queue batching may still sustain high average goodput, but can increase burstiness and queue residence time.

This deserves priority because the original complaint is low Android speed relative to desktop and this behavior is directionally asymmetric: uplink TUN traffic can wake the poll immediately, while Cedar downlink arrivals cannot.

### Required proof before changing the loop

1. Instrument (sampled counters, no per-packet log spam) time spent in `poll()`, timeout returns, TUN-readable wakeups, IPC queue depth before/after drain, blocks/bytes drained per pass, and time from IPC enqueue to TUN write.
2. Compare downlink-only, uplink-only and full-duplex goodput/RTT on the same server/network.
3. Add a controlled test that injects downlink blocks at known phases relative to the poll wait and measures enqueue-to-write latency distribution.
4. If the delay is confirmed, evaluate a wake-up mechanism that can signal the packet worker when IPC receives downlink data (for example, a dedicated eventfd/pipe integrated with the queue producer), or a carefully bounded adaptive wait. Preserve the TUN read readiness path and avoid a permanent busy loop.
5. Re-run lifecycle, RXQ, packet-integrity, CPU/GiB, battery and throughput tests. A latency improvement that causes high idle CPU or worse sustained goodput is not acceptable.

Do not simply set the timeout to zero or remove the yield as a guessed optimization. The worker's wait strategy must be evaluated for both directions, CPU cost, and fairness.
