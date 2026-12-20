# Android Packet Pump Native Test Harness

## Status and scope

This document defines the first native test-harness increment for the official SoftEther Android packet pump at upstream pin `5be682bda753b65a24b9ee87edf336a105a9a87a`.

The target is the production logic in `src/Cedar/VLanAndroid.c`, primarily `VLanAndroidThread` and the TUN descriptor handover in `VLanAndroidSetTunFd`. The current Python source-contract tests are useful guards, but they do not execute the C packet-pump state machine, exercise BLOCK ownership, or detect C data races.

**Implementation status (2026-12-20):** the first shared helper and host C harness are now present. `VLanAndroidPacketPump.h` contains the production state machine; `apply_android_packet_pump.py` copies that exact header into the pinned upstream `src/Cedar` tree and replaces the production IPC-to-TUN loop with calls to it. The host test includes the same header directly. This removes the risk of testing a separately reimplemented algorithm. The production-shared host harness, upstream patch application, and all three Android native build/package matrix jobs passed in workflow run `50671124179`. Real-device TUN semantics and physical disconnect/FD-close tests remain acceptance gates.



**CI evidence:** workflow run `50671124179` on commit `14a52b130578888c089b822032c92df664b27520` completed the production-shared host packet-pump test step successfully in all three matrix jobs. The upstream patch-application step also passed in the API 24, API 29 and API 29 diagnostics jobs. All three Android build jobs subsequently completed successfully, including Cedar/Mayaqua/JNI compilation and AAR/consumer APK packaging. This still does not exercise a live Android VpnService TUN descriptor.

## 1. Source-derived state machine

The pump currently maintains:

- `pending`: at most one IPC `BLOCK *` owned by the pump;
- `pending_ofs`: byte offset into that block;
- `tun_bytes`, `tun_pkt`, and `tun_dbytes`: inbound TUN packet/burst accounting;
- `v->TunFd`: descriptor shared between the setter thread and the pump thread.

The IPC-to-TUN loop behaves as follows:

1. If no block is pending, dequeue IPv4 first; dequeue IPv6 only when IPv4 returned NULL and IPv6 is enabled.
2. Free zero-sized blocks immediately.
3. Write the remaining bytes from `pending_ofs`.
4. On positive progress, advance the offset and free/reset the block when the full size has been written.
5. On `EAGAIN/EWOULDBLOCK`, stop this inner loop but retain the pending block and offset.
6. On `EINTR`, retry.
7. On other write outcomes, leave the inner loop. The pending block remains owned until a later path frees it.
8. If the next outer pass sees `TunFd < 0`, it frees and resets any pending block before waiting.
9. On final pump exit, the function's cleanup path frees any remaining pending block.

This creates a critical test requirement: a write error followed by FD detach must release the pending block exactly once. A successful partial write followed by `EAGAIN` must preserve the offset and object identity until completion or detach.

## 2. Harness architecture

### 2.1 Required seam

Add a small internal packet-pump operations interface around the narrow operations needed by the extracted state-machine helper:

- IPv4 dequeue;
- IPv6 dequeue;
- BLOCK size/data access and release;
- TUN write;
- TUN descriptor snapshot/readiness.

The production adapter must call the existing Cedar/IPC and POSIX operations. The test adapter supplies deterministic queues, BLOCK identities, scripted write results and errno values.

The helper must own the pending pointer and offset as one state object. The current short-write offset-resume behavior is preserved only because it is what upstream does; it is not yet a claim that splitting one TUN packet across multiple writes is valid on every Android kernel. The test must compile and execute this same helper used by production. A second hand-maintained implementation in the test is not acceptable.

Do not introduce a public JNI API or alter SoftEther's public headers for this seam. Keep it internal to the Android VLan implementation or a private header. Compile the seam out of release builds if the selected implementation requires test-only instrumentation; the production helper itself must remain the same code in both builds.

### 2.2 Deterministic controls

The fake adapter must support:

- ordered IPv4 and IPv6 queues;
- unique BLOCK IDs and allocation/free counters;
- scripted write outcomes: positive full, positive short, `-1/EAGAIN`, `-1/EINTR`, zero, and fatal error;
- barriers before dequeue, before write, and before FD snapshot/publication;
- a fake FD state that can transition from detached to attached and back;
- trace events with monotonically increasing sequence numbers.

Avoid sleeps as synchronization. Tests must use barriers/condition variables and bounded watchdog timeouts only to detect deadlock.

## 3. Test matrix

| Test | Injected sequence | Required result |
|---|---|---|
| PP-01 | One IPv4 BLOCK; full write | One dequeue, one write completion, exactly one free |
| PP-02 | One IPv6 BLOCK; IPv4 queue empty | IPv6 is dequeued and freed exactly once |
| PP-03 | Zero-sized BLOCK | Freed once; no write attempted |
| PP-04 | Short positive write, then EAGAIN, then remaining positive write | Same BLOCK identity retained; offset advances correctly; one final free |
| PP-05 | EINTR, then full positive write | Retry without changing offset or freeing early |
| PP-06 | Fatal write error, then FD detach observed by next outer pass | Pending BLOCK is released exactly once |
| PP-07 | FD detached while a BLOCK is pending | Pending BLOCK is released once and offset resets to zero |
| PP-08 | Finite four-packet IPv4 burst while one IPv6 BLOCK is queued | Confirm current strict IPv4 preference; IPv6 follows only after the IPv4 queue reports empty (not an unbounded-starvation proof) |
| PP-09 | IPv4 and IPv6 both queued with intermittent IPv4 gaps | IPv6 is serviced when IPv4 dequeue returns NULL |
| PP-10 | Pump exits with a pending BLOCK | Exit cleanup releases it exactly once |
| PP-11 | FD publication races with pump descriptor snapshot | ThreadSanitizer reports no data race after the synchronization fix |
| PP-12 | FD detach/disconnect races with a write attempt | No write uses a closed/reused descriptor; ownership is joined before close |

PP-08 is a finite-burst characterization, not a requirement to change scheduling. The 10-case host harness now covers PP-01..PP-10; PP-11 and PP-12 remain outstanding concurrency/real-FD tests.

## 4. TUN FD publication, ownership and close ordering

The pinned Android path and VpnM patch now use one explicit ownership protocol:

1. VLanAndroidNew initializes TunFd = -1 before the pump thread is started. This is a pre-publication initialization, not a concurrent access.
2. JNI validates the incoming descriptor with fcntl(F_GETFD), then takes the process-global g_lock and checks that the supplied adapter is still g_v.
3. VLanAndroidSetTunFd refuses a negative or already-published descriptor. It checks both F_GETFL and F_SETFL, requires non-blocking mode, drains stale packets up to a 512-packet budget, then performs one additional read to prove quiescence; if a 513th packet is still queued, it fails closed without publishing the FD. It retries EINTR up to 16 consecutive times and fails closed on other read outcomes.
4. Only after preparation does the setter publish with __atomic_store_n(..., __ATOMIC_RELEASE).
5. The packet-pump worker takes one __atomic_load_n(..., __ATOMIC_ACQUIRE) snapshot per outer pass and uses that local tun_fd for poll/read/write. No concurrent plain TunFd reads remain in the pump.
6. nativeDisconnect takes the same g_lock, removes g_v admission, stops the Session, and frees the Android VLAN. VLanAndroidFree joins the pump and IPv6 workers before returning.
7. Kotlin owns the ParcelFileDescriptor and must keep it open until nativeDisconnect(handle) returns. Only then may Kotlin close it.

The important safety property is the combination, not the atomic integer alone: g_lock serializes attach against disconnect; the worker uses a stable snapshot; teardown joins the worker; and the Java owner closes only after the join. The setter is intentionally one-shot for each VLAN_ANDROID instance: a second live descriptor is rejected rather than replacing an FD that a worker might still be using. A reconnect creates a new native adapter while the Android VpnService may retain its descriptor.

**Drain-budget hardening (2026-12-20):** the previous implementation could publish after dropping exactly 512 packets without proving the queue was empty. The setter now probes once beyond the 512-packet drop budget; a further packet causes attach failure instead of silently publishing a descriptor with an unknown stale backlog. The source-contract test asserts this guard occurs before the release-store. The policy has an intentional fail-closed tradeoff: a continuously busy queue can cause attach failure, and the extra probe packet is consumed before rejection; callers must tear down/retry rather than assume the descriptor was published.

**CI acceptance evidence (2026-12-20):** commit `0317a1256c36a222898f4741cbb5e7ca8bc133e6`, workflow run [50672409651](https://github.com/morteza-taheri/VpnM/actions/runs/50672409651), completed with conclusion `success`. All three matrix jobs passed: API 24 arm64, API 29 arm64, and API 29 arm64 diagnostics. Each job completed the standalone Android library/consumer APK build, AAR and APK native-packaging verification, isolated VpnService manifest/composition verification, and artifact upload. This supersedes the earlier pending status. It is CI/build evidence only; it does not establish physical-device TUN packet-boundary, live descriptor-close race, or Android ThreadSanitizer coverage.

**Evidence boundary:** source-contract tests verify the lock/atomic/ordering anchors, and CI compiles this patched code. This does not yet replace a physical test that deliberately delays a write while disconnect occurs and verifies that the Android-owned descriptor remains open until all native workers have joined. ThreadSanitizer has not yet been run against the full JNI/FD ownership path.

## 5. TUN write semantics must be measured independently

The current code advances `pending_ofs` after any positive short `write()`. That is a source fact, not proof that splitting one packet over multiple writes preserves the Android TUN packet boundary.

Before changing this behavior:

1. Build a minimal native probe around a real `VpnService.Builder().establish()` descriptor on Android.
2. Send a deliberately sized packet and control the reader so the write path can be observed.
3. Record the return value, errno, packet count and received packet boundaries.
4. Repeat with representative MTUs and buffer pressure.
5. Keep host `/dev/net/tun` results separate from Android results; they are not interchangeable evidence.

If Android TUN writes are packet-atomic and never return a positive short count for the tested configuration, preserve that as measured behavior but retain a defensive test for the helper's scripted short-write path. If short writes are possible, verify whether a second write creates a separate packet before accepting the current offset-resume behavior.

## 6. TUN FD setter tests

The setter currently makes the descriptor non-blocking, drains up to 512 reads, and publishes it. The next harness increment should add a separate injected syscall seam for:

- `fcntl(F_GETFL)` failure;
- `fcntl(F_SETFL)` failure;
- drain `read()` returning `EINTR`;
- drain ending with `EAGAIN/EWOULDBLOCK`;
- exactly 512 queued packets;
- more than 512 queued packets;
- invalid or already-closed descriptor.

The intended contract should be explicit: do not publish an FD if non-blocking setup failed; retry drain on `EINTR`; stop normally on `EAGAIN/EWOULDBLOCK`; and report whether the bounded drain reached quiescence. Do not silently claim that a 512-read cap guarantees an empty queue.

These tests must be introduced only after the setter and pump use one coherent descriptor synchronization/ownership model. A mutex around the setter alone is insufficient if pump reads remain unsynchronized. An atomic integer alone is insufficient if the old descriptor can be closed and reused while the pump is using it.

## 7. Build and sanitizer strategy

### Host-native stage

- Build the production-shared helper and fake adapter with Clang/GCC using `-std=c11 -Wall -Wextra -Werror`.
- Run all deterministic PP tests without Android or a real VPN server.
- Run AddressSanitizer and UndefinedBehaviorSanitizer on the same binary.
- Run ThreadSanitizer on publication/detach race tests where the host toolchain supports it.
- Emit a concise machine-readable summary with test IDs, counts, and failure details.

### Android stage

- Compile the same helper into the Android native library.
- Add an instrumentation entry point that uses a real `VpnService` TUN descriptor for packet-boundary and lifecycle checks.
- Keep fake-adapter tests separate from real-descriptor tests in reports.
- Repeat on the supported API 29+ arm64 configuration and the Redmi Note 10 Android 13 target when a physical device is available.

### CI stage

Add a dedicated host-native harness step to `.github/workflows/softether-official-jni-poc.yml`. It must build and execute the harness before the Android cross-build matrix. Preserve the existing source-contract tests; they complement, but do not replace, native execution.

Do not make CI claim physical Android TUN validation or Android TSAN coverage unless those exact tests are actually run on a supported device/runtime.

## 8. Implementation order and gates

1. Extract the smallest production-shared pending-BLOCK state-machine helper without changing scheduling or FD synchronization.
2. Add fake adapter and PP-01..PP-07, PP-09..PP-10.
3. Run host tests plus ASAN/UBSAN; inspect ownership traces.
4. Add PP-08 characterization and decide whether fairness change is justified.
5. Add the FD syscall seam and setter tests.
6. Design and implement one synchronization model for FD publication, use, detach and close.
7. Run TSAN on the host-shared synchronization path, then Android instrumentation for real descriptor behavior.
8. Only after these gates, consider production behavior changes.

**Non-goals for the first increment:** broad refactoring of Cedar IPC, changing IPv4/IPv6 scheduling, changing packet framing, introducing atomics without a complete close/join proof, or modifying the TLS/session lifecycle. Keep each risk independently reviewable.
