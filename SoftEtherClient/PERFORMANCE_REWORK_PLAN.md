# SoftEther performance and architecture rework

## Goal

Bring Android SoftEther connection-establishment time and sustained data-path performance as close as practical to the official desktop client on the same server and network, without weakening protocol compatibility, tunnel correctness, or security.

This is an investigation and replacement track. The current implementation remains the reference backend until a candidate proves equivalent or better through repeatable tests.

## Baseline

- Repository: `morteza-taheri/VpnM`
- Baseline branch: `main`
- Baseline commit: `9e45ac64f53cbaf821ddb38c71da99635b85c8b2`
- Current module: `SoftEtherClient/`
- Current implementation: independent C/JNI/Kotlin protocol implementation; it is not the official SoftEther C core.
- Official candidate: `https://github.com/SoftEtherVPN/SoftEtherVPN`, especially its Android integration and `src/Mayaqua` + `src/Cedar` core.
- Working branch: `audit/softether-performance-rework`

## Non-negotiable constraints

1. Never merge experimental backend work into `main` until compatibility, security, performance and device acceptance tests pass.
2. Preserve current manual server configuration, VPN Gate server records, authentication options and TCP/RUDP selection semantics.
3. Never silently route VPN transport sockets through the TUN being created. Socket protection/binding failures must abort before TUN establishment.
4. Apply automatic Trust On First Use (TOFU): on first contact, accept the presented certificate fingerprint and persist it; on every later connection, verify the stored fingerprint after TLS and **before any SoftEther authentication PACK or credential-bearing protocol message is sent**. A first-use MITM remains an accepted residual risk under this user-approved unattended-connection policy.
5. Do not assume VPN Gate's `SEUdpPort` proves that a direct RUDP listener exists.
6. Do not optimize only for a successful handshake. Measure useful throughput, latency, packet loss, CPU, battery and stability after the tunnel is up.
7. Keep secrets, credentials, private endpoint identifiers and raw user logs out of commits and CI artifacts.

## Workstreams

### A. Reproducible performance baseline

Capture the following separately for Android VpnM and the official desktop SoftEther client, against the same endpoint, account/hub, transport and physical network:

- DNS/endpoint resolution time (when applicable)
- TCP connect time
- TLS handshake time
- SoftEther protocol negotiation time
- Authentication time
- DHCP/configuration time
- Time to first successful tunneled packet
- Time to first useful bidirectional application response
- Sustained download and upload throughput
- RTT and jitter under idle and loaded conditions
- Packet loss/retransmissions where observable
- CPU utilization, memory and battery/thermal impact
- Disconnect/reconnect time and recovery after underlay changes

Use at least 10 repeated runs per configuration, report median and p90, and keep the raw measurements with device/OS, desktop OS/client version, server build, endpoint, transport and network conditions. Compare TCP with TCP and UDP/RUDP with UDP/RUDP; do not compare unlike transports.

### B. Current implementation: correctness and hot-path audit

**High-priority performance hypothesis found in the TLS data path:** the current module bundles OpenSSL 3.5.8. In `aes_wrapper.c`, `ssl_read()` and `ssl_write()` take process-global locks around OpenSSL record I/O. In particular, every `ssl_write()` takes the global `g_tls_use_lock` write lock, which excludes every reader and writer across all TLS contexts; `g_openssl_lock` is also held while `SSL_read()` / `SSL_write()` executes. A blocking or slow TLS operation on one transport can therefore delay unrelated connections. The source comments say these locks were added to contain observed OpenSSL 3.5.8 provider/multiblock concurrency corruption, so removing them blindly would risk memory corruption. Debug builds now collect average wait/hold time for both the global OpenSSL mutex and the global TLS lifetime read/write lock, emitted as `[TLS_LOCK_STATS]` on disconnect. This profiling is diagnostic only and its clock/counter overhead means Debug APK throughput is not a release-performance result. Reproduce concurrency behaviour first; compare against the official POC's newer OpenSSL dependency (the pinned vcpkg baseline resolves OpenSSL 3.5.10), then evaluate non-blocking I/O, per-SSL lifetime locks, or an upstream fix.


Trace the complete lifecycle from `ConnectionController` through `SoftEtherClient`, JNI and the native protocol core. Specifically profile:

- Socket creation, physical-network binding and `VpnService.protect()`
- TLS handshake and certificate fingerprint decision ordering
- PACK serialization and protocol round trips
- Authentication and session setup
- RUDP V1/V2 negotiation, retransmission, congestion/window behaviour and NAT-T
- Additional TCP connection creation and negotiated connection count
- Packet framing, compression, encryption, copies, allocations and JNI crossings
- Global TLS lock contention: wait/hold time for `g_tls_use_lock` and `g_openssl_lock`; distinguish time spent blocked on network I/O from CPU time
- TUN read/write batching, buffer sizing, polling/timeouts and thread scheduling
- Keepalive cadence, receive batching and idle wakeups
- Native locks, shared OpenSSL locks and contention across data and control paths

Every optimization must be backed by a before/after benchmark and a regression test. Avoid speculative tuning of thread counts or buffer sizes without measurements.

### C. Security and reliability gates

- Move peer-certificate fingerprint verification into the native TLS-handshake boundary so it runs before SoftEther login/authentication messages. The current Kotlin post-connect check is too late to protect credentials.
- First-use policy decision (user-approved 2026-12-09): automatic TOFU, with no interactive confirmation, to preserve unattended Auto Mode and VPN Gate usability. The first presented certificate is accepted and pinned; subsequent handshakes must match before authentication. This does **not** authenticate the first connection and leaves first-use MITM risk. Because the current Kotlin store persists the first pin after `nativeConnectWithHub()` completes, first-use credentials may be exposed to an active MITM; this is a consciously accepted security trade-off, not a guarantee of first-connection identity.
- Fail closed if the primary TCP/RUDP/NAT-T transport socket cannot be protected and bound to the intended physical underlay.
- Check every OpenSSL/CSPRNG return value before using generated keys, IVs, cookies or nonces; propagate a bounded, actionable failure.
- Bound all waits and retry loops; no infinite retry on entropy or transport failure.
- Keep TLS compatibility evidence-driven. Do not raise the minimum TLS version until tested against the target SoftEther/VPN Gate population; never re-enable obsolete protocols just to hide a negotiation defect.
- Ensure teardown cannot race with native callbacks, socket protection or active data-path workers.

### D. Official-core proof of concept

Build an isolated candidate backend using the official SoftEther source tree and its Android integration. Do not transplant selected source files piecemeal into the current custom core.

The proof of concept must establish:

- Supported ABIs and Android API levels
- NDK/CMake/toolchain requirements and reproducible CI build
- JNI/service lifecycle and VpnService socket protection
- TCP and UDP/RUDP compatibility with the same test servers
- Authentication and hub-selection parity
- Split routing and per-app routing compatibility
- Cancellation, reconnect, network handover and teardown safety
- License/notices and upstream update strategy

The official Android path may be experimental or have a different release cadence. It is a candidate, not an automatic replacement.

### E. Decision gates

1. **Baseline gate:** reproducible Android-vs-desktop measurements are available.
2. **Security gate:** no credentials are sent before peer identity policy is satisfied; required transport sockets fail closed.
3. **Compatibility gate:** existing supported server/auth/transport cases pass.
4. **Performance gate:** candidate is not materially slower than desktop on matched conditions and demonstrates a measured improvement over the current Android baseline.
5. **Stability gate:** extended traffic, reconnect, underlay changes and teardown pass on physical devices.
6. **Release gate:** CI, instrumentation and manual device acceptance are green; only then propose a controlled backend switch.

## Working-branch progress

- [x] Create an isolated branch and draft PR; `main` remains unchanged.
- [x] Add native monotonic timing for DNS, TCP connect, UDP transport race/fallback, TLS handshake, protocol login, session setup and total native connect. These timings currently stop at native connection completion; DHCP, TUN establishment and first useful traffic still need separate measurements.
- [x] Add Debug-only global TLS lock wait/hold diagnostics emitted as `[TLS_LOCK_STATS]` at disconnect; no synchronization was removed.
- [x] Pass stored peer pins through the serialized JNI/native connect API, enforce them before login on primary and NAT-T fallback TLS sessions, and bind additional TLS channels to the primary peer identity.
- [x] Enforce the same stored pin on reconnect; primary TCP sockets now invoke the registered protector callback before dialing.
- [x] Apply the pre-connect protector callback to direct RUDP, NAT-T rendezvous, NAT-T RUDP, DNS and ICMP sockets. Newly created sockets are protected before bind/send; failure closes the socket and aborts the transport. Reused NAT-T rendezvous sockets are protected at creation. CI compilation and physical-device validation are still pending.
- [x] Make transport socket protection fail closed before TUN installation. The check accepts a valid fallback transport descriptor rather than assuming the requested UDP mode must produce a direct RUDP socket.
- [ ] Add focused regression tests for missing descriptors and `VpnService.protect()` failure.
- [x] Add native pin-comparison tests covering match, mismatch, malformed/short fingerprints and overlong stored pins; expose them as an Android instrumentation test (latest CI compile is pending; physical-device execution remains required).
- [x] Move existing endpoint-pin comparison into Native immediately after the selected TLS handshake and before the first SoftEther login PACK; repeat the check after NAT-T fallback creates a new TLS session.
- [x] Reject missing peer certificates and malformed/mismatched stored pins before login; add a distinct native/Kotlin error code.
- [x] Select first-use policy: automatic TOFU (user-approved 2026-12-09) to support unattended Auto Mode. The first certificate is trusted automatically and pinned for later sessions; first-use MITM and potential credential exposure remain accepted residual risks. Any later pin mismatch is rejected before authentication.
- [x] Move peer-certificate verification to the native TLS boundary before login/authentication.
- [ ] Run Android CI and physical-device tests for TCP, direct RUDP and NAT-T. The benchmark instrumentation now supplies the required empty first-use pin and uses normal JUnit teardown (no process-level exit); CI compilation is pending.
- [x] Build the standalone official SoftEther Android POC for arm64-v8a (toolchain/core build gate passed); integration and performance benchmarking remain open.

## Current confirmed issues to investigate first

- The native layer enforces an existing stored fingerprint immediately after TLS and before authentication. For a first-use endpoint with no stored pin, the selected automatic TOFU policy permits the first certificate; Kotlin persists that fingerprint only after `nativeConnectWithHub()` returns. Thus the first connection is not authenticated and may expose credentials to an active MITM. This is the accepted consequence of the selected unattended TOFU policy.
- TLS context currently disables OpenSSL certificate-chain verification and allows TLS 1.0 as the minimum, with TLS 1.2 as the maximum. Self-signed VPN Gate certificates require a deliberate pinning/trust policy, not simply disabling all verification.
- The original Kotlin path logged failed `VpnService.protect()` calls and continued. The working branch now aborts before TUN installation when no transport descriptor is available or protection of any discovered transport socket fails; this change still requires CI and physical-device validation.
- The native engine is an independent protocol implementation, so parity with desktop behaviour and performance must be demonstrated rather than assumed.
- The current CI evidence includes native/JVM tests and APK builds, but instrumentation compilation is not equivalent to running end-to-end tests on physical Android hardware.

## Initial implementation sequence

1. Add phase timing and structured, privacy-safe diagnostic events without logging credentials or raw packet contents.
2. Add a repeatable benchmark protocol and baseline result template.
3. Design and implement a native pre-authentication peer-identity callback/decision boundary.
4. Make required transport socket protection fail closed, with explicit transport-aware tests.
5. Audit native hot paths and profile before tuning.
6. Build the official-core Android proof of concept in isolation.
7. Compare results and recommend whether to optimize the existing core or replace it.

## Benchmark result template

| Field | Value |
|---|---|
| Date/time | |
| Device / Android version | |
| Desktop OS / official client version | |
| VpnM commit / candidate backend | |
| Server endpoint / server version | |
| Transport (TCP / RUDP / NAT-T) | |
| Physical network / ISP | |
| Authentication mode | |
| Run count | |
| TCP connect median / p90 | |
| TLS median / p90 | |
| Protocol + auth median / p90 | |
| Time to first tunneled packet median / p90 | |
| Download median / p90 | |
| Upload median / p90 | |
| RTT / jitter / loss | |
| CPU / memory / thermal notes | |
| Failures / observations | |
