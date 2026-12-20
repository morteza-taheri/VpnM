# SoftEther Native Engine — Architecture Decision & Development Roadmap

**Status:** Approved direction; isolated native-engine POC and regression coverage implemented; production integration not started  
**Target branch:** `feature/softether-native-engine`  
**Baseline:** `main` at branch creation (2026-12-09)  
**Scope:** A new Android-native SoftEther engine designed for VpnM, based on the official SoftEtherVPN codebase.

## Current implementation checkpoint (2026-12-10)

The branch now contains isolated socket/DNS callback gates, a network-scoped DNS resolver prototype, a retryable lifecycle coordinator, an Android session-owner composition prototype, and a pure Kotlin official-account CFG mapper. The mapper's strict validation covers IPv4/IPv6 literals, contiguous IPv4 masks, gateway/DNS literals, endpoint syntax and static-address family compatibility. Its JVM regression suite passed in Android CI run [48521612584](https://github.com/morteza-taheri/VpnM/actions/runs/48521612584), commit `a94c64f1b42134b06a90036b1184365f496ef315`.

The mapper is not yet connected to the official CFG JNI API. Cedar process-global ownership, real native session cancellation, negotiated configuration projection, TUN descriptor attachment and worker stop/join remain unimplemented. All work remains isolated from the production service and app source sets. CI build/test success is not physical-device or end-to-end VPN certification.

## 1. Executive decision

Build a new, VpnM-owned Android integration layer around the **official SoftEtherVPN core** (Cedar and Mayaqua), rather than continuing to evolve the current independent protocol reimplementation as the long-term backend.

The official core should remain as close to upstream as practical. VpnM-specific behavior belongs in a separately maintained Android adapter and engine layer. The current `SoftEtherClient` implementation remains available as a reference implementation, compatibility fallback during development, and a source of test cases and operational findings.

This is a staged replacement project, not an immediate backend switch. The existing SoftEther implementation must remain usable until the new engine passes security, compatibility, reliability, and matched-performance acceptance tests.

## 2. Why this decision was made

The primary trigger is the observed performance gap: SoftEther connections on Android are substantially slower than the desktop client on the same server. The current implementation has also required increasingly complex protocol, TLS, transport, threading, and lifecycle work.

The project therefore needs a maintainable route to:
- use the protocol implementation maintained by the SoftEther project;
- reduce divergence from upstream protocol behavior;
- isolate Android/VpnM integration concerns from protocol internals;
- measure and optimize transport, packet processing, and lifecycle behavior independently;
- preserve VpnM's existing VPN service, split-routing rules, server selection, and user experience.

A full rewrite of the SoftEther protocol from scratch is **not** the selected strategy. We should reuse the official protocol core and write the Android/VpnM-specific integration ourselves.

## 3. Non-negotiable architectural principles

1. **Upstream-first core:** Do not fork or rewrite Cedar/Mayaqua without a demonstrated blocker. Keep local patches small, documented, and suitable for upstreaming where possible.
2. **One VPN service owner:** Reuse VpnM's existing Android `VpnService` and TUN lifecycle. Do not start a second competing `VpnService` or create a second TUN interface.
3. **Stable engine boundary:** Keep protocol internals behind a Kotlin/JNI-facing engine interface so the backend can be tested and replaced without rewriting UI, Auto Mode, or server ranking.
4. **Fail-closed security:** Certificate validation, peer identity, socket protection, and tunnel lifecycle failures must stop connection establishment rather than silently downgrade security.
5. **No unprotected sockets:** Every network socket must be protected from VPN recursion at the correct point in its lifecycle. Failure to protect must abort that transport path.
6. **No performance-by-security-disablement:** Never disable certificate verification, weaken cryptography, or bypass routing protections to improve speed.
7. **Concurrency with explicit ownership:** Every native thread, callback, socket, buffer, and JNI reference must have a documented owner and shutdown rule. Avoid global locks around blocking network I/O.
8. **Evidence-based optimization:** Do not accept performance claims from synthetic microbenchmarks alone. Use matched Android/desktop server and network tests.
9. **Backward-compatible rollout:** Keep the current backend available behind the same engine contract until the new backend is proven.
10. **Reproducible upstream integration:** Pin the official upstream revision and all native dependency revisions; record build tools and ABI configuration.

## 4. Target architecture

The intended dependency direction is:

```text
VpnM UI / Auto Mode / Server Ranking
                 |
          SoftEther Engine API
                 |
       VpnM SoftEther Engine
       - connection lifecycle
       - session and reconnect policy
       - diagnostics and metrics
       - error mapping
                 |
       Android / JNI Adapter
       - JNI ownership and callbacks
       - socket protection
       - Android network binding
       - VpnService integration
                 |
       Official SoftEther Core
       - Cedar
       - Mayaqua
       - protocol and crypto primitives
                 |
       Existing VpnM VpnService / TUN
       - routes and split tunneling
       - DNS and app exclusions
       - packet forwarding
```

The diagram is a logical responsibility map, not a requirement that packets pass through each box as an extra copy. The implementation must avoid unnecessary packet copies and context switches.

### 4.1 Proposed source layout

The exact layout will be adjusted after inspecting upstream's Android client and build system. The initial VpnM-owned layout should separate upstream source from local code:

```text
SoftEtherEngine/
├── upstream/                 # pinned official SoftEther source/submodule
├── android/
│   ├── jni/                  # JNI bridge and native lifecycle
│   ├── transport/            # Android socket and network adaptation
│   └── service/              # VpnService integration contracts
├── engine/
│   ├── api/                  # stable Kotlin-facing interface
│   ├── connection/           # connect/disconnect/reconnect
│   ├── session/              # session state and lifecycle
│   └── diagnostics/          # timings, counters, structured errors
├── security/
│   ├── certificates/         # trust and certificate verification
│   └── identity/             # optional pinned peer identity policy
├── tests/
│   ├── native/
│   ├── android/
│   └── integration/
├── cmake/
└── README.md
```

Do not copy the upstream source into a VpnM-owned directory and then silently diverge. Prefer a pinned submodule or another reproducible upstream import mechanism, with local adapter code kept outside the upstream tree.

## 5. Responsibilities and reuse decisions

| Area | Decision |
|---|---|
| Cedar / Mayaqua protocol core | Use official upstream implementation |
| Android JNI boundary | Implement and own in VpnM |
| Android `VpnService` and TUN | Reuse existing VpnM service |
| Split routing / per-app routing | Preserve existing VpnM behavior; do not reimplement in SoftEther core |
| Connection lifecycle | New VpnM engine layer, reusing proven app contracts where appropriate |
| Current `SoftEtherClient` native protocol code | Reference and comparison backend; not the default source for new protocol internals |
| Current Kotlin controller and models | Audit and selectively reuse behind a stable engine API |
| Current fingerprint store | Reuse only after its policy is reconciled with official TLS certificate verification |
| Current RUDP / NAT-T implementation | Use as a behavioral reference and benchmark baseline; do not port blindly |
| Existing diagnostics and regression tests | Preserve, adapt, and expand |

## 6. Security requirements

Security is a release gate, not a later optimization task.

### 6.1 TLS and peer identity
- Enable real certificate-chain and hostname/identity validation according to the official core's supported verification model.
- Never ship with a permissive setting such as `CheckServerCert=false` as the effective production policy.
- Define trust behavior for VPNGate servers that may use self-signed or otherwise non-publicly trusted certificates. The policy must be explicit, visible, testable, and resistant to silent first-use interception.
- If pinning is used, compare the expected identity immediately after the TLS peer certificate is available and **before sending authentication/session credentials**.
- Define pin rotation, server identity changes, missing certificates, malformed fingerprints, and recovery behavior.
- Ensure secondary/additional channels are authenticated as the same intended peer as the primary channel.

### 6.2 Socket protection and routing
- Protect every TCP, UDP, NAT-T, rendezvous, and auxiliary socket from VPN recursion.
- Protect sockets before the first network operation that could route them through the VPN, wherever Android's socket lifecycle permits.
- A protection failure must fail the relevant connection attempt; never continue on an unprotected socket.
- Callback/context lifetime must be safe for detached or asynchronous native workers. No JNI callback may outlive its owning service or native handle.
- Verify behavior across Wi-Fi/mobile handover, reconnect while TUN is active, and service shutdown.

### 6.3 Native safety
- Audit JNI local/global references, thread attachment/detachment, callbacks, exception propagation, and native handle ownership.
- Use bounded queues and explicit backpressure for packet I/O.
- Validate all lengths and allocation arithmetic at JNI and native boundaries.
- Test cancellation and teardown during DNS, connect, TLS handshake, authentication, session setup, and active data transfer.

## 7. Performance and correctness strategy

The reported Android-vs-desktop speed gap must be measured before and after each meaningful change. A successful build or connection is not evidence of a throughput improvement.

### 7.1 Baseline measurements
Capture the current backend on Android and the official desktop client using:
- the same server and hub;
- the same account/authentication mode;
- the same physical network and test window;
- the same test endpoint and payload size;
- repeated runs, reporting median and spread rather than a single best result.

Record:
- DNS duration;
- TCP connect and transport negotiation;
- TLS handshake;
- protocol authentication and session setup;
- VPN/TUN establishment and DHCP/configuration;
- time to first useful packet;
- sustained download and upload throughput;
- latency under idle and load;
- packet loss/retransmissions where measurable;
- CPU, memory, battery impact, and thermal behavior.

### 7.2 Instrumentation
Use structured, low-overhead release-safe metrics. Debug lock profiling may be used to diagnose contention, but debug-build throughput must not be presented as release performance.

### 7.3 Acceptance targets
Numeric targets will be set after a reliable baseline is captured. At minimum:
- no regression in successful server compatibility for the agreed test set;
- no security downgrade relative to the approved trust policy;
- no VPN traffic leak during connect, reconnect, handover, or teardown;
- no native crashes, hangs, or unbounded resource growth in stress tests;
- Android throughput and connection time must be materially closer to the desktop baseline, with exact thresholds agreed from measured baseline data.

## 8. Development phases and exit criteria

### Phase 0 — Repository, upstream, and license audit
- [ ] Inspect current VpnM service, SoftEther integration points, and module boundaries.
- [ ] Pin an official SoftEtherVPN revision and inspect its Android client implementation.
- [ ] Inventory all upstream and transitive dependency licenses, notices, and attribution requirements.
- [ ] Confirm how the official core and its dependencies can be distributed within the GPL-3.0 VpnM application.
- [ ] Document any required source-offer, notice, or packaging changes before shipping binaries.

**Exit:** A reproducible source/dependency plan and a reviewed license/notice matrix.

### Phase 1 — Minimal official-core Android build
- [ ] Build the official core for the required Android ABI(s), starting with arm64-v8a.
- [ ] Keep the build independent from production app integration.
- [ ] Pin NDK, CMake, JDK, vcpkg/dependency revisions, and upstream commit.
- [ ] Produce CI artifacts and capture binary size and build reproducibility.

**Exit:** CI builds the official native core reproducibly. This phase does not imply VPN compatibility or production readiness.

### Phase 2 — VpnM engine contract and adapter
- [ ] Define a stable Kotlin engine interface and lifecycle state machine.
- [ ] Implement JNI ownership, callbacks, cancellation, error translation, and diagnostics.
- [ ] Reuse the existing VpnM `VpnService` and TUN.
- [ ] Integrate Android network selection and socket protection.
- [ ] Keep UI, Auto Mode, and server ranking independent from the native backend.

**Exit:** The new engine can establish and tear down a controlled test session without creating a second VPN service.

### Phase 3 — Secure connection and data path
- [ ] Integrate certificate verification and explicit trust policy.
- [ ] Map VpnM connection configuration to official SoftEther configuration.
- [ ] Establish protocol session and pass packets through the existing TUN.
- [ ] Validate DNS, IPv4/IPv6 behavior, MTU, routing, and split tunneling.
- [ ] Exercise TCP and official-core-supported UDP/NAT-T paths.

**Exit:** End-to-end traffic works with security checks enabled and no routing leaks in the test matrix.

### Phase 4 — Reliability and protocol compatibility
- [ ] Test anonymous, password, and other supported authentication modes.
- [ ] Test server/hub variations and supported transport combinations.
- [ ] Test network changes, reconnect, cancellation, and concurrent lifecycle calls.
- [ ] Run native sanitizers or equivalent diagnostics where Android toolchains permit.
- [ ] Add deterministic native and instrumentation regression tests.

**Exit:** Agreed compatibility and stress suites pass on physical Android devices.

### Phase 5 — Performance optimization and comparison
- [ ] Run matched Android/current-backend/official-desktop benchmarks.
- [ ] Identify bottlenecks with profiling before changing code.
- [ ] Optimize packet copies, scheduling, locks, buffers, and transport only when evidence supports it.
- [ ] Re-run security, stability, and throughput suites after each optimization.

**Exit:** Measured improvement against the baseline without security or compatibility regression.

### Phase 6 — Controlled rollout
- [ ] Place old and new backends behind the same engine abstraction.
- [ ] Add a developer/test-only backend selector initially.
- [ ] Run a limited internal test period and collect diagnostics.
- [ ] Make the new backend default only after explicit acceptance.
- [ ] Keep a rollback path until production behavior is established.

**Exit:** The new engine is accepted as VpnM's SoftEther backend; removal of the old backend is a separate decision.

## 9. Benchmark protocol

Every comparison report should include:
- device model, Android version, ABI, app build type, and engine revision;
- desktop OS and client revision;
- server address/port, hub, protocol/transport, and authentication mode (secrets must never be logged);
- Wi-Fi/mobile network type and signal/quality context;
- test endpoint, duration, payload, and number of repetitions;
- median, minimum, maximum, and variability;
- logs with credentials, private keys, tokens, and sensitive user data removed.

Do not compare an Android Debug build with a desktop Release build and call the result a product performance comparison. Use comparable release configurations for final claims.

## 10. Repository and branch policy

- This work is isolated on `feature/softether-native-engine`, created from the current `main` baseline.
- Do not modify `main` directly.
- Keep the existing `audit/softether-performance-rework` branch and its PR independent. Do not merge it as part of this work.
- Do not replace or delete the current `SoftEtherClient` submodule during early phases.
- New official-core source must be pinned to an exact upstream commit; never track a moving branch in release builds.
- Keep documentation, CI, native source, and Kotlin integration changes in reviewable commits.
- No backend switch or PR merge is implied by this architecture approval.

## 11. Known risks and open decisions

| Topic | Required resolution |
|---|---|
| License compatibility | Audit every upstream and transitive dependency and required notices before distribution |
| First-use trust for VPNGate | Agree a secure, understandable trust/onboarding policy |
| Official Android sample assumptions | Treat sample code as reference only; audit certificate defaults and service ownership |
| UDP/RUDP/NAT-T parity | Confirm exact features in the pinned official core; do not infer support from protocol names |
| TUN integration | Reuse VpnM service without duplicate ownership or packet loops |
| ABI coverage | Start with arm64-v8a; add other ABIs only with CI and device coverage |
| Upstream updates | Define a periodic update and regression process |
| Performance target | Establish baseline before setting numeric acceptance thresholds |

## 12. Definition of done

The new engine is not considered complete merely because it compiles or connects to one server. Completion requires:
1. reproducible CI builds from pinned sources;
2. reviewed license and attribution compliance;
3. verified TLS trust and peer identity behavior;
4. protected sockets and demonstrated absence of VPN recursion/leaks;
5. correct integration with VpnM TUN, DNS, and split routing;
6. compatibility and lifecycle tests on physical devices;
7. matched Android/desktop performance reports;
8. a controlled rollout and documented rollback path.

## 13. Initial execution checklist

- [ ] Confirm the branch baseline and keep the current audit branch untouched.
- [ ] Inspect current VpnM service and module integration points.
- [ ] Inspect the official SoftEther Android client and identify reusable code versus sample-only code.
- [ ] Complete upstream and transitive license audit.
- [ ] Record exact upstream revision and native toolchain.
- [ ] Create a minimal isolated arm64 build workflow.
- [ ] Only then begin the VpnM adapter implementation.

---

**Decision summary:** VpnM will develop its own Android SoftEther engine around the official Cedar/Mayaqua core. Official protocol code stays upstream-oriented; Android/VpnM integration is owned by VpnM. The existing implementation remains a reference and fallback until the new engine has passed security, reliability, compatibility, and measured-performance gates.


## 14. Official Android source audit update (2026-12-09)

The initial source audit is recorded in [SOFTETHER_OFFICIAL_ANDROID_AUDIT.md](SOFTETHER_OFFICIAL_ANDROID_AUDIT.md). It establishes an important upstream distinction:

- The official Developer Edition repository `SoftEtherVPN/SoftEtherVPN`, pinned for investigation at `5be682bda753b65a24b9ee87edf336a105a9a87a` (version 5.02), contains `SoftEtherVPN-Android/` and the official `src/Cedar/VLanAndroid.c/.h` adapter.
- The separate Stable repository at v4.44-9807-rtm does not contain the Android adapter in its inspected source tree. The Android sample therefore must not be described as a Stable 4.44 client.
- The official Android sample uses its own `VpnEngine : VpnService`; VpnM must reuse its existing `SoftEtherVpnService` and TUN ownership instead.
- The official `VLanAndroid` adapter is the preferred candidate for native TUN packet pumping and the Cedar packet-adapter bridge.
- The official sample seeds Android CA anchors, but its default CFG sets `CheckServerCert=false`. VpnM must define and enforce a real certificate-trust policy.
- The official sample does not show a `VpnService.protect()` callback for native-created outbound sockets. The new backend must add a fail-closed Android hook in the Mayaqua socket layer before outbound bind/connect/send operations.
- VpnM already has `SoftEtherVpnService.protectAndBindSocket(fd)`, physical-network selection, TUN ownership, and process-wide native lifetime coordination. These are integration assets to reuse.
- Official Android build inputs include NDK 30.0.16248370, CMake 4.1.2 and vcpkg (OpenSSL, libsodium, zlib); its sample minSdk is 29, while VpnM's baseline minSdk is 24. API 24 compatibility must be proven.
- Apache-2.0 applies to the official SoftEther core, but the complete transitive dependency/submodule license and NOTICE inventory remains an exit criterion.

**Current decision:** the pinned official Developer Edition source is now tracked as an isolated Git submodule at `SoftEtherEngine/upstream` for the integration POC. It is not linked into the production app. Complete socket coverage, physical-network DNS, certificate policy, stable-line compatibility, API-level and license audits before adding VpnM adapter code or switching a connection path.


## 15. Connection retry ownership

The official Android JNI adapter deliberately sets `CLIENT_OPTION.NumRetry = 0` and documents that its Kotlin worker owns retries. This avoids two independent retry loops inside the same connection attempt.

VpnM should preserve that principle:
- Cedar performs one bounded native session attempt and reports its phase/result.
- The VpnM SoftEther engine/controller owns retry and reconnect policy, cancellation, backoff and error classification.
- Auto Mode owns server selection and rotation; it must not be duplicated inside the native core.
- A reconnect creates a new native session using the existing service/TUN ownership rules. Reuse the TUN only when its address/routes/app-filter fingerprint remains valid.
- The native core must not silently retry a failed server in the background while Auto Mode believes the attempt has completed or is ready to move to another candidate.

The exact per-session timeout and backoff values will be derived from existing VpnM settings and measured behavior; they must not be hardcoded from the official sample.


## 16. Official-core TLS performance finding (2026-12-09)

The official source-level audit found that Cedar/Mayaqua protects each SSL socket with its own `ssl_lock` around `SSL_read()` and `SSL_write()`. The global OpenSSL lock is used for setup/certificate operations and is released before blocking TLS data I/O.

This differs from the current independent VpnM implementation, where the audit identified global locking around blocking SSL reads/writes and a global TLS lifetime writer lock. The official architecture is therefore a promising candidate to remove cross-channel TLS contention, especially when multiple TCP channels are active.

This is only a source-level architectural observation. It does not establish higher throughput, lower latency, or better connection times. Matched release-build Android/desktop measurements remain mandatory.


## 17. Certificate trust integration decision

The preferred first implementation is to reuse the official core's built-in `Account->ServerCert` pin mechanism and avoid a custom TLS verification patch unless tests expose a blocker.

The Android adapter should:
1. Keep VpnM's existing endpoint-scoped SHA-256 fingerprint as the stable trust identity.
2. Add storage for the corresponding full X.509 DER certificate, while retaining the SHA-256 value for display and integrity checks.
3. Run a certificate-only preflight over the same selected transport (TCP or direct R-UDP). It performs TLS handshake only and sends no SoftEther authentication/session data.
4. If the endpoint already has a VpnM fingerprint, compare the preflight certificate SHA-256 with it. A match permits migration to the official full-certificate pin; a mismatch blocks.
5. If no pin exists and normal CA/identity validation succeeds, allow the connection under system trust.
6. If no pin exists and the certificate is self-signed/untrusted, require explicit user approval before persisting the certificate and reconnecting with `CheckServerCert=true`.
7. Never let Auto Mode silently accept a new self-signed certificate. It may use already trusted endpoints and CA-valid endpoints; first-use confirmation is an interactive action.

The official core's `SavedCert` check requires an exact certificate match and rejects expired certificates. This gives VpnM strong pin enforcement without forking the core's TLS verification path. Numeric IP SAN verification must still be corrected or independently validated; a saved exact certificate pin is not a reason to disable hostname/IP identity checks globally.


## 18. Physical-network DNS requirement

Socket protection alone is not enough. During reconnect, the TUN may remain active while the official core resolves a DNS hostname. A libc resolver query does not expose an fd that VpnM can pass to `VpnService.protect()`, so it can recurse through the VPN.

The Android adapter must resolve peer hostnames on VpnM's selected physical `Network` (for example, via `Network.getAllByName()`) and pass resolved addresses to the core while retaining the original hostname for TLS identity checks. Do not use process-wide `bindProcessToNetwork()`.

This is a release gate for reconnect and Wi-Fi/mobile handover, even though many VPNGate entries are numeric IP addresses.


## 19. Reverse-DNS compatibility gate (2026-12-10)

The pinned-source audit now confirms that PTR behavior is not entirely cosmetic. Mayaqua uses reverse lookup for remote-host metadata and EtherIP logging, but the SecureNAT DNS proxy also answers client `.in-addr.arpa` requests using `GetHostName()`. When lookup fails, its current response is NXDOMAIN. IPv4 has an additional NetBIOS fallback in `GetHostName()`; Android must not inherit that fallback until its transport/routing behavior is audited.

VpnM integrates Cedar in client role, not as a SoftEther server. The SecureNAT reverse-query path is server-side and is not part of the first client-only release. For client peer metadata, a failed PTR lookup can safely fall back to the configured hostname or numeric IP without changing TLS identity. Therefore, a native PTR transport is deferred unless server/SecureNAT support enters scope. Android must not fall back to libc reverse lookup or NetBIOS UDP probing; the disposable patcher now excludes the latter. Forward DNS remains mandatory and must be explicitly scoped to the selected physical Network.

See [official Android audit §40](SOFTETHER_OFFICIAL_ANDROID_AUDIT.md#40-reverse-dns-usage-and-android-behavior-impact-pinned-source-call-site-audit). This remains a blocking acceptance item; no production backend or `main` changes are authorized by this finding.

## 20. Isolated Android DNS bridge and current validation (2026-12-10)

The DNS architecture has advanced from a design-only requirement to an isolated implementation, without changing the production integration decision.

### Components

- A platform-neutral C DNS callback gate validates input/output, limits address count and family, fails closed when no resolver is registered, and provides an in-flight callback barrier on clear.
- A JNI adapter retains a global reference to the Kotlin resolver, safely attaches native threads, marshals IPv4/IPv6 packed addresses, clears Java exceptions and releases the reference only after the native gate has cleared successfully.
- The Kotlin wrapper exposes explicit install/clear methods. Its resolver delegate is closed only after successful native clear.
- The network-scoped resolver uses a snapshot of the selected physical Android Network, a bounded executor and timeout, and checks the selected-network generation before accepting results.
- The disposable upstream patcher routes Android Mayaqua forward DNS through this callback and removes Android libc forward/reverse resolver fallback. Android client PTR metadata falls back to the original hostname or numeric IP; the IPv4 NetBIOS probe is also excluded.

### Mandatory lifetime ordering

The callback gate does not stop Cedar/Mayaqua workers. The session owner must:
1. stop accepting new session work;
2. cancel and stop the Cedar/Mayaqua session;
3. join every native worker that can perform DNS or create outbound sockets;
4. clear the DNS and socket callback gates;
5. only after successful clear, release JNI global references and close resolver/service-owned resources;
6. release the TUN descriptor only after the native packet pump has stopped.

Any failed stop/join/clear step must retain callback context and dependent resources rather than freeing memory that a native worker may still access. DNS clear must not be called from inside a DNS callback.

### CI evidence (commit `ce748f827b6bc33dc793fbb0033a4d73eca80ea7`)

- API 24 official arm64 sample build/package/min-SDK check: [run 48485570897](https://github.com/morteza-taheri/VpnM/actions/runs/48485570897), passed.
- API 29 official arm64 sample build/package/min-SDK check: [run 48485570899](https://github.com/morteza-taheri/VpnM/actions/runs/48485570899), passed.
- VpnM Android CI: [run 48485570904](https://github.com/morteza-taheri/VpnM/actions/runs/48485570904), passed. It includes C lifecycle tests for both callback gates, JVM tests for network-scoped DNS, isolated Android adapter/wrapper compilation, existing unit and Split Routing/SoftEther tests, instrumentation APK compilation and app Debug/Release builds.

This evidence does not establish physical-device DNS routing, callback registration during a live connection, native stop/join correctness, socket routing, TUN data flow, or release readiness. All new sources remain outside production app source sets. No backend switch or main-branch change is authorized.

### Next implementation milestone

Build an isolated session-owner/lifecycle harness that binds together: physical-network generation snapshots, resolver construction, socket and DNS callback installation, native session start/stop, worker join, callback clear, and TUN descriptor ownership. Add deterministic tests for partial installation failure, concurrent stop, network handover during DNS, callback exceptions, timeout/late resolver completion, and teardown races. Only after that harness is reliable should the adapter be connected to a test-only app service path.

## 21. Isolated session lifecycle coordinator (2026-12-10)

A platform-neutral coordinator now formalizes the callback and native-worker ordering described in section 20. Its operations contract requires callback installation to be atomic (a failed install must leave no live registration), and requires `stopAndJoinNativeWorkers()` to be idempotent and return success only when every worker that can call DNS or create outbound sockets has exited.

The state machine serializes start and stop. It installs socket protection, then DNS, then starts the native session. A failed native start is treated as potentially partial startup and therefore still triggers stop/join before callback cleanup. During teardown it clears DNS first and socket protection second. Any uncertain stop/join or clear result moves the coordinator to `FAILED_RETAINED`; resources still registered remain owned and cleanup can be retried. JNI clear functions must report whether their lifetime barrier actually succeeded.

The coordinator and its fake-operation tests live in the isolated Kotlin core/JVM test project. They are not wired to the Android VPN service, native session APIs, or TUN lifecycle. Therefore the tests prove state-machine ordering and retry behavior against a deterministic fake, not that Cedar/Mayaqua currently offers a complete worker-join primitive. Before production integration, the real adapter must demonstrate atomic installs, cancellation, complete worker inventory, stop/join semantics, TUN pump termination, and resource ownership under service destruction and network handover.

CI evidence on commit `072d7a649d19b1998152f63681cfc3f794e643c3`:
- [API 24 native build/package/min-SDK probe](https://github.com/morteza-taheri/VpnM/actions/runs/48489139403): passed.
- [API 29 native build/package/min-SDK probe](https://github.com/morteza-taheri/VpnM/actions/runs/48489139292): passed.
- [Android CI](https://github.com/morteza-taheri/VpnM/actions/runs/48489139345): passed, including Gradle compilation/execution of the isolated coordinator and DNS tests, native C callback-gate tests, Android adapter compilation, app unit/Split Routing/SoftEther tests, instrumentation compilation, and Debug/Release APK builds.

The concurrent start/stop and cleanup-retry regression cases have now been added and passed in Android CI run 48498750157. The latest exact validation is recorded in section 23.

## 22. Official Android client integration boundary and TUN ownership (2026-12-10)

A source-level comparison against the pinned upstream Android sample changes the integration plan materially. The official Android bridge is not a drop-in replacement for VpnM's current SoftEtherClient API.

### 22.1 Different connection and packet-pump model

The pinned upstream sample exposes a session-oriented JNI surface in SoftEtherVPN-Android/app/src/main/cpp/se_jni.c:
- nativeInit() initializes process-global Mayaqua/Cedar and creates the Cedar instance.
- nativeConnect(cfg, reuseIface) parses a SoftEther account CFG, creates a VLAN_ANDROID, creates a Cedar client SESSION, and starts the Android VLAN worker.
- nativeGetStatus(handle) and the IP/config getters expose asynchronous connection/configuration progress.
- nativeSetTunFd(handle, fd) hands a TUN descriptor to the Android VLAN adapter.
- nativeDisconnect(handle) aborts pending DHCP, stops/releases the Cedar session, then calls VLanAndroidFree().
- nativeRelease() releases the process-global Cedar/Mayaqua runtime; it is not a per-session destroy call.

The official VLanAndroidThread is itself the packet pump: it polls/reads IP packets from TunFd, passes them to Cedar's IPC layer, receives packets from IPC, and writes them back to the same descriptor. VLanAndroidFree() sets the halt flag, wakes DHCP, joins the VLAN worker, and releases its IPC/socket/tube resources. It does not close the Java-owned TUN descriptor. The Java service must keep that descriptor alive until nativeDisconnect() has returned, and only then release it through the service's TUN owner.

This is incompatible with starting VpnM's existing TunTerminal / ConnectionController send-receive loops on the same descriptor. There must be exactly one packet-pump owner per TUN session:
- legacy backend: ConnectionController + TunTerminal + legacy nativeSend/nativeReceive;
- official backend: Cedar VLanAndroidThread after nativeSetTunFd, with no legacy packet pump for that session.

Do not run both paths concurrently and do not feed the official engine through the old nativeSend/nativeReceive API.

### 22.2 Reuse service ownership, not service packet transport

The official backend should reuse the existing VpnM service's:
- validated non-VPN physical-network selection and protectAndBindSocket(fd) callback;
- NativeLifetimeRegistry admission lease and process-wide single-native-operation policy;
- TunOwnershipCoordinator / establishVpnInterface(config, sessionId) / releaseVpnInterface(sessionId) ownership protocol;
- existing VPN Builder policy for allowed/disallowed apps, split routing, bypass routes, and underlying networks;
- foreground-service, cancellation, teardown identity and notification/state reporting.

It must not instantiate a second VpnService, create a second network callback/selection policy, or introduce a second TUN owner. The Android session owner currently under android/kotlin/OfficialSoftEtherAndroidSessionOwner.kt is only a composition prototype and is not wired to these service contracts yet.

### 22.3 Required official-session sequence

The future test-only backend adapter should implement the following order:

1. Acquire the existing process-wide NativeLifetimeRegistry lease before native work. Initialize Cedar/Mayaqua once under a process-wide runtime owner; seed Android system CA anchors once before sessions.
2. Install VpnM socket-protection and network-scoped DNS callback gates before nativeConnect, because Cedar session startup can create outbound sockets and perform hostname resolution.
3. Generate/validate the official SoftEther account CFG from the selected server/profile. Do not reconstruct authentication semantics by guessing from VpnM's legacy username/password fields; preserve hub, port, authentication type, certificate, cipher, retry and protocol settings.
4. Call nativeConnect(cfg, reuseIface) on a cancellable worker. Poll status/config using a bounded deadline while preserving the returned handle as owned even if cancellation races the call.
5. Read the negotiated IPv4/IPv6 configuration and route information. Derive the VPN Builder inputs while preserving VpnM's existing split-routing and per-app policy.
6. Establish the TUN exactly once through SoftEtherVpnService.establishVpnInterface(config, sessionId). Pass its fd to nativeSetTunFd(handle, fd) only after the descriptor is registered with TunOwnershipCoordinator.
7. Let only VLanAndroidThread move packets for this session. The legacy TunTerminal and legacy ConnectionController packet pump must remain inactive.
8. On teardown, revoke TUN installation permission first, request nativeDisconnect(handle) and wait for its Cedar session and VLAN worker joins, then release the TUN through releaseVpnInterface(sessionId). Only after all sessions and callback-capable native workers are confirmed stopped may DNS/socket callback gates be cleared.
9. Call nativeRelease() only at process-level engine shutdown after no session handle, worker, callback, or TUN attachment remains. Never call it from an ordinary disconnect or reconnect.
10. Release the process-wide native lease only after the session handle is destroyed and all owned resources have been confirmed released.

The precise ordering between disconnect and TUN close is deliberate: upstream's VLAN worker reads/writes the borrowed fd until VLanAndroidFree() joins it. Closing the PFD earlier can terminate the worker unpredictably; retaining it after the native worker exits leaks a live VPN interface.

### 22.4 Adapter and configuration gaps before implementation

The next implementation unit is a VpnM-owned OfficialSoftEtherNativeApi/session adapter with explicit operations for process runtime initialization, account-CFG input, asynchronous connect handle, status/config retrieval, TUN fd attachment, disconnect/join, and process runtime release. It must not be shaped as the old nativeCreate/nativeConnectWithHub/nativeSend/nativeReceive/nativeDestroy interface.

Open issues to resolve before a test-service path:
- A deterministic, tested conversion from VpnM server/profile data to official SoftEther account CFG, including password authentication variants and certificate-based profiles.
- A route/config projection from Cedar's negotiated IPv4/IPv6 data into VpnM's existing Builder and split-routing policy.
- The exact ownership and cancellation boundary for nativeConnect() if the JNI call is interrupted while native work is still creating a handle.
- A process-wide Cedar runtime owner, since nativeInit/nativeRelease are global and cannot be independently managed by per-session owners.
- A native test proving nativeDisconnect() returns only after the session and VLanAndroidThread are joined, plus a test proving the borrowed TUN fd is not closed by VLanAndroidFree().
- End-to-end tests proving only one packet pump is active and that socket/DNS callbacks remain installed until every Cedar worker has stopped.

No production source set, live SoftEtherVpnService path, legacy backend, or main branch is changed by this architecture decision.

## 23. Latest lifecycle retry validation (2026-12-10)

The lifecycle coordinator now permits restart from FAILED only after confirmed cleanup and only when no callback ownership remains. FAILED_RETAINED remains non-restartable until cleanup can be retried. The Android owner refuses to consume a start attempt without a selected physical network, recreates the DNS resolver after successful clear, and serializes start/network-selection updates.

Regression tests cover clean retry after socket-install, DNS-install and native-start failures; retry after a failed socket clear; rejection of start while FAILED_RETAINED; and concurrent stop during native start.

Latest CI on commit 968e8f8425232b3fb9417b05d3244025492ecd97:
- API 24 official arm64 build/package/min-SDK: passed ([run 48498750355](https://github.com/morteza-taheri/VpnM/actions/runs/48498750355)).
- API 29 official arm64 build/package/min-SDK: passed ([run 48498750267](https://github.com/morteza-taheri/VpnM/actions/runs/48498750267)).
- Android CI: passed ([run 48498750157](https://github.com/morteza-taheri/VpnM/actions/runs/48498750157)), including C callback-gate tests, DNS/lifecycle JVM tests, Android adapter compile, existing unit/Split Routing/SoftEther tests, instrumentation compilation and Debug/Release APK builds.

These are build and isolated-contract validations only; live JNI routing, device DNS, TUN data plane, account-CFG mapping and end-to-end connectivity remain unvalidated.

### 22.5 Account CFG conversion findings

The pinned upstream Android sample already contains a reusable reference implementation in SeConfig.kt and se_cfg.c. Its supported bridge is:
- nativeCfgDefault(accountName) to obtain a valid SoftEther account CFG;
- nativeCfgParse(cfg) to convert the CFG into flat (path, type, value) triples;
- controlled updates to ClientOption, ClientAuth and AndroidOptions paths;
- nativeCfgCompose(triples) to serialize the final account CFG;
- SeCfgLoadAccount() on the native side to load ClientOption/ClientAuth and the Android-specific network options.

The current VpnM ConnectionConfig is not itself an account CFG and does not preserve the full upstream account tree. It has server endpoint, hub, username/password, AuthMethod, IP/route policy and transport flags, but does not carry the imported account CFG triples or client certificate/key material. The conversion must therefore start from the official native default CFG and explicitly map the fields VpnM actually owns; it must not pass an ad-hoc key=value string to nativeConnect().

The existing AuthMethod enum gives an initial mapping:
- ANONYMOUS: AuthType 0, no password bytes.
- PASSWORD: AuthType 1, derive HashedPassword using the official nativeHashPassword(username, password) routine.
- PLAIN_PASSWORD: AuthType 2, encode the password with the official nativeEncryptPassword routine into EncryptedPassword.
- AUTO: preserve current VpnM semantics (password empty means anonymous; otherwise hashed-password authentication).

The upstream SeConfig implementation preserves AuthType 3 certificate authentication only when an existing CFG triple tree already contains the certificate/key entries. VpnM ConnectionConfig has no certificate/key fields, so certificate authentication cannot be claimed as supported by the first adapter. The account-CFG mapper must reject unsupported auth/profile inputs explicitly rather than silently downgrade them.

Also map Hostname, Port, HubName, UseEncrypt, UseCompress and AndroidOptions IPv4/IPv6 enable/mode values. Do not copy upstream AndroidOptions app filters or routes blindly: VpnM's existing service Builder remains authoritative for app filtering, split routing and bypass policy. Negotiated Cedar addresses and routes must be projected into VpnM's Builder config after the session reaches configuration-ready status.

A pure Kotlin mapper with injected password hash/encryption/CFG-compose functions should be tested for every AuthMethod, empty/non-empty password, hub/port preservation, invalid endpoint, unsupported certificate material, and round-trip preservation of unknown triples before it is connected to JNI.


## 24. Pure Kotlin account-CFG mapper implemented (2026-12-10)

The isolated mapper is now implemented at `SoftEtherEngine/android/kotlin-core/OfficialSoftEtherAccountCfgMapper.kt`. It starts from the official native default CFG triple list and updates only VpnM-owned fields, preserving unknown upstream triples and collapsing duplicate instances of fields it owns.

Implemented mappings:
- Endpoint: Hostname, Port and HubName.
- Transport: UseEncrypt and UseCompress.
- Authentication: anonymous (AuthType 0), official hashed password (AuthType 1), and official encrypted/plain-password mode (AuthType 2). AUTO retains VpnM semantics: empty password selects anonymous; non-empty password selects hashed-password authentication.
- Certificate policy: CheckServerCert is always set explicitly from input. Existing certificate/key material is rejected because the current VpnM connection model cannot preserve it; no silent downgrade to password or anonymous authentication is allowed.
- Android address configuration: IPv4/IPv6 enable flags, DHCP/static IPv4 mode, router-advertisement/static IPv6 mode, and static address fields.

The pure mapper injects the pinned native hash, password-encryption and CFG-compose operations. It does not implement SoftEther cryptography or serialize a made-up CFG format itself.

Regression tests are in `SoftEtherEngine/android/dns-tests/src/test/kotlin/vn/unlimit/softether/engine/OfficialSoftEtherAccountCfgMapperTest.kt`. They cover all currently representable authentication modes, clearing stale password bytes, preservation of unknown triples, duplicate owned-key collapse, explicit certificate-policy behavior, invalid endpoint/credentials, transport/IP-family flags, static-address required fields, malformed triple input and failed serialization.

Validation at branch head `73fffe23ddb82aca1ce573e7e88e179f8ef9de01`:
- [Android CI run 48506934858](https://github.com/morteza-taheri/VpnM/actions/runs/48506934858): passed.
- [Official API 24 probe run 48506934836](https://github.com/morteza-taheri/VpnM/actions/runs/48506934836): passed.
- [Official API 29 probe run 48506935177](https://github.com/morteza-taheri/VpnM/actions/runs/48506935177): passed.

These results include the branch's current account-CFG mapper test suite plus the existing isolated native build/package checks. They do not establish that the mapper has been connected to the JNI bridge or that a real SoftEther session can connect.

### Remaining adapter work

The next implementation boundary is the real official-session JNI adapter. Before a test-service integration, it must:
1. Call the official native CFG-default/parse/compose/hash/encrypt functions and pass only the resulting official CFG to `nativeConnect`.
2. Own the process-global `nativeInit/nativeRelease` lifecycle separately from individual session handles.
3. Preserve a handle if cancellation races asynchronous `nativeConnect`; a cancelled caller must not orphan a partially created Cedar session.
4. Expose status and negotiated network configuration without starting VpnM's legacy packet pump.
5. Attach the already-owned VpnM TUN fd to the upstream VLAN worker, then disconnect and join that worker before releasing the TUN fd or clearing callback gates.

The mapper currently validates presence/ranges for static addressing but does not yet perform strict syntactic validation of IPv4/IPv6 literals, masks, gateways or DNS addresses. Add those checks and corresponding tests before accepting arbitrary imported/static network profiles. The production service, source sets, legacy engine and `main` remain unchanged.

## SoftEther UDP acceleration and port-negotiation note (2026-12-20)

This section records an important transport distinction for implementation and VPN Gate testing.

- The initial SoftEther session is established through the server's reachable TCP listener (the TCP port published for the server is the initial endpoint).
- SoftEther UDP acceleration / NAT Traversal is not to be modeled as a second, universally fixed UDP listener port copied from a VPN Gate CSV field. UDP sockets and the usable peer-facing path are established through the protocol's own session/NAT-T negotiation and the platform's socket/NAT behavior; the actual local/remote UDP socket details may be runtime-dependent.
- Therefore, a VPN Gate record with `SE_UDP_Port=0` is **not sufficient evidence** that SoftEther UDP acceleration is unsupported. It only says that this field contains no UDP port value.
- Do not invent, hard-code, or infer a UDP port from `SE_TCP_Port`, SSTP port, OpenVPN port, or an unrelated CSV field. Use the official SoftEther core's transport implementation and negotiated behavior.
- Do not confuse SoftEther UDP acceleration/NAT-T over a session initially reached via TCP with a separately advertised standalone UDP listener. These are different concepts.
- If UDP acceleration cannot be established (for example, due to NAT/firewall restrictions), the session may continue using the supported TCP path; this must be verified from native status/diagnostics rather than assumed.
- The Android adapter must route **every** native-created TCP and UDP socket through the fail-closed protect-and-bind callback before its first network operation. This includes ephemeral UDP, NAT-T, rendezvous, DNS, and auxiliary sockets. The callback must not impose a fixed UDP port.
- Diagnostics should distinguish: (1) initial TCP connection, (2) UDP/NAT-T negotiation attempt, (3) successful UDP acceleration / active UDP socket, and (4) fallback or continued TCP-only operation. Never report “UDP connected” merely because the initial TCP session succeeded.

### Implementation and test requirements

1. Keep the official SoftEther transport implementation authoritative; do not reimplement port selection or NAT traversal in Kotlin.
2. Inspect the pinned upstream source at `UPSTREAM.lock` and identify the exact UDP/NAT-T socket creation and negotiation paths before changing transport code.
3. Confirm that the existing JNI socket hook covers all such sockets and that protection/binding occurs before `bind()`, `connect()`, or send.
4. In real-server testing, use the published TCP endpoint to start the session, keep certificate verification enabled, then observe whether the official core negotiates and activates UDP acceleration. Record the result separately from TCP authentication/DHCP success.
5. A server-side UDP acceleration failure must not be mislabeled as a failed TCP SoftEther session if the core successfully falls back to TCP. Conversely, a successful TCP session is not proof that UDP acceleration works.
6. VPN Gate CSV `SE_UDP_Port` is informational input only; `0` must not disable the official core's UDP acceleration path.

**Evidence boundary:** The rules above capture the protocol/implementation model to preserve. The exact socket/port behavior for the pinned upstream revision still requires source-level confirmation and physical-device observation. Do not state a particular negotiated UDP port or claim that UDP acceleration is active until the native diagnostics prove it.

### Pinned-source trace and Android socket-hook audit (2026-12-20)

The following details were confirmed by reading the exact pinned source revision `5be682bda753b65a24b9ee87edf336a105a9a87a` (not a moving upstream branch):

- `src/Cedar/Protocol.c` (client-side session setup, around the `NewUdpAccel(..., true, true, ...)` call) initializes UDP acceleration after the TCP control session negotiates support. The client-side UDP acceleration object is created with `client_mode=true` and `random_port=true`.
- `src/Cedar/UdpAccel.c` (`NewUdpAccel`) selects `NewUDPEx3(0, ip)` for client mode / random-port mode. A local UDP port of zero is therefore requested; the OS assigns the local ephemeral port when the socket is bound.
- `src/Mayaqua/Network.c`: `NewUDPEx3` dispatches to `NewUDP4` or `NewUDP6`; `NewUDP4` / `NewUDP6` create and bind the datagram socket. The Android socket-protector patch inserts the fail-closed protect callback for `port == 0` in both functions before bind. This covers the normal client UDP-acceleration socket creation path, including IPv4 and IPv6.
- The peer UDP endpoint is not inferred from VPN Gate's `SE_UDP_Port` CSV field. The negotiated peer address/port are supplied to the UDP acceleration state by the protocol setup and may subsequently be updated by NAT-T information carried in the session keepalive/control path (`src/Cedar/Connection.c`).
- `src/Cedar/Connection.c` exposes the runtime distinction: it evaluates `UdpAccelIsSendReady(...)` and updates `Session.IsUsingUdpAcceleration`; this is the meaningful “currently using UDP acceleration” state, not merely the presence of a UDP socket or successful TCP login.
- `src/Cedar/Client.c` exports both `IsUdpAccelerationEnabled` and `IsUsingUdpAcceleration` in the client status structure. Future Android diagnostics should expose these separately if the JNI status surface is extended.

**Audit boundary / follow-up:** the patch intentionally protects ephemeral UDP sockets (`port == 0`) and outbound TCP sockets. It does not protect every UDP socket created for unrelated features, listeners, raw sockets, or sockets bound to explicit nonzero ports. Before production integration, enumerate every UDP socket path reachable in the Android client role and classify it as required outbound, listener/server-only, raw/diagnostic, or unused. Do not broaden the hook indiscriminately: protect required client sockets before bind/connect/send, while preserving listener and raw-socket semantics. Add a regression test that asserts the client UDP-acceleration path reaches the protect callback for both address families and that callback failure aborts socket creation (fail closed).

**Terminology correction:** in this path the local ephemeral port is selected by the OS when the client binds its UDP socket; the remote peer endpoint is provided/updated by SoftEther's control/NAT-T exchange. Thus “the port is negotiated” must not be read as saying that both local and remote UDP ports are selected in the same way. The TCP listener remains the published initial endpoint.


## 25. Protocol research: control transport, UDP acceleration and NAT traversal (2026-12-20)

This section separates concepts that are often conflated. It combines (a) the pinned-source trace above, (b) the official SoftEther protocol/feature documentation, and (c) implementation conclusions that still require runtime verification.

### 25.1 Protocol layers and initial connection

The official protocol specification describes SoftEther VPN as a hybrid TCP/IP and UDP/IP transport under TLS, supporting IPv4 and IPv6. The published server TCP listeners (commonly 443, 992 and 5555 by default, but configurable) are connection entry points; they are not a universal UDP-acceleration port assignment. The Android client must therefore treat the configured server TCP endpoint as the initial control/session endpoint, then let the official core establish any auxiliary UDP path.

The official specification also describes WAN optimization using multiple parallel TCP connections. This is a separate optimization from UDP acceleration and must not be represented by the same status flag or inferred from UDP socket existence. Source: https://www.softether.org/spec

### 25.2 UDP acceleration is distinct from NAT Traversal

Use these terms precisely:

- **UDP acceleration**: an optional data-path optimization for an established SoftEther session. When a usable UDP path is available, the core can send VPN data over UDP rather than relying only on the TCP transport.
- **NAT Traversal (NAT-T)**: mechanisms that help establish/reach a peer path across NAT/firewall boundaries. It can involve address/port discovery and UDP hole punching; it is not itself proof that VPN payload is currently flowing over UDP.
- **TCP fallback**: if the UDP path cannot be established or is not currently usable, the VPN session may remain operational over TCP. A successful login or DHCP configuration does not prove UDP acceleration.
- **VPN Azure / relay behavior**: a separate connectivity fallback described by the official project for restrictive networks. Do not silently equate it with direct UDP acceleration or assume that every session uses it.

The official feature documentation says UDP acceleration is selected when both sides detect that a UDP channel can be established; direct UDP is preferred when possible, and UDP hole punching is used when NAT/firewall obstacles exist. The project's NAT Traversal documentation describes a punched hole and explains that the server can be behind NAT without a manually configured inbound port mapping. These statements describe capability and design intent, not a guarantee that every public VPN Gate server or every client network will obtain a direct UDP data path.

References:
- https://www.softether.org/1-features/1._Ultimate_Powerful_VPN_Connectivity
- https://www.softether.org/4-docs/2-howto/6.VPN_Server_Behind_NAT_or_Firewall/1.Dynamic_DNS_and_NAT_Traversal
- https://www.softether.org/spec

### 25.3 What the pinned source establishes about ports

For pinned upstream revision `5be682bda753b65a24b9ee87edf336a105a9a87a`, the source trace in §24 establishes:

1. Client-side UDP acceleration is created after the TCP control/session negotiation.
2. The client calls `NewUdpAccel(..., client_mode=true, random_port=true, ...)`.
3. `NewUdpAccel` requests `NewUDPEx3(0, ip)`; zero is the requested **local** port, allowing the OS to assign an ephemeral port at bind time.
4. The peer endpoint is a separate value. `UdpAccelInitClient` receives the detected peer IP, reported peer IP, and a nonzero peer port; it stores peer endpoint state separately from the local socket port.
5. NAT-T state includes local externally observed address/port fields (for example `MyIpNatT` and `MyPortNatT`) and change tracking. Keepalive/NAT-T updates can therefore change the externally observed mapping; this is not a fixed port copied from the server's TCP listener.
6. The `SE_UDP_Port` value in a VPN Gate CSV is not the source of the client ephemeral port and must not be used to synthesize a UDP endpoint.

This makes the wording “UDP port is negotiated” incomplete unless it identifies which endpoint is meant: the client local bind port is OS-assigned; the peer and externally observed NAT mapping are learned/updated through the protocol's control and NAT-T mechanisms.

### 25.4 Security and cryptographic boundary

The official protocol specification lists TLS as the upper underlying protocol and describes session-key-based protection. The pinned UDP acceleration implementation maintains separate send/receive key state and, in newer acceleration versions, uses ChaCha20-Poly1305; older version handling differs. Do not implement an independent UDP cipher, derive keys in Kotlin, or treat the existence of a UDP socket as evidence that packets are authenticated/encrypted correctly. The official Cedar implementation remains authoritative for negotiation, key derivation, packet protection, replay/sequence handling and transport switching.

The protocol specification page currently describes TLS 1.0–1.3 at a general product level. That broad product statement is not a guarantee that a particular pinned server/client negotiation uses a specific TLS version or cipher. Record the negotiated version/cipher from the actual TLS/native diagnostics when available. Keep certificate-chain and hostname validation enabled in Android tests.

Reference: https://www.softether.org/spec

### 25.5 Android socket protection implications

The existing Android hook's coverage of the normal client ephemeral UDP-acceleration socket is a useful confirmed path, not a blanket proof that every socket Cedar can create is protected. The audit must continue to enumerate socket creation reachable from Android client mode, including:
- TCP control/data sockets and parallel TCP channels;
- client UDP acceleration socket(s), IPv4 and IPv6;
- NAT-T / rendezvous / query-related UDP traffic, including any sockets created through alternate helpers;
- DNS resolution sockets and any network-scoped resolver path;
- proxy, relay, VPN Azure or other fallback sockets if enabled by the selected configuration.

For each path, record the exact upstream creation helper, whether it is client-reachable, whether it binds/connects/sends, and whether the Android protect callback runs before the first network operation. Do not classify a server listener or raw socket as covered merely because NewUDP4/NewUDP6 has one hook. Do not widen the hook in a way that changes listener or raw-socket semantics without a specific call-site audit.

### 25.6 Required runtime evidence and diagnostics

Expose separate states rather than one ambiguous “UDP connected” boolean:

- configured/enabled: the account/session permits UDP acceleration;
- attempted: the core has created/initialized its UDP acceleration state;
- ready: the peer endpoint and required handshake/keepalive state permit sending;
- active/in-use: Cedar reports `Session.IsUsingUdpAcceleration` (or the client status equivalent);
- fallback/not active: TCP session continues but UDP is unavailable, not ready, or not selected.

Capture, without logging keys or authentication secrets:
- session identifier and selected server FQDN;
- negotiated protocol/UDP acceleration version;
- IPv4/IPv6 family;
- local ephemeral port (diagnostic only);
- peer endpoint and NAT-observed endpoint when available;
- timestamps for negotiation, first valid UDP receive, transition to active, and fallback;
- Cedar's enabled/using status;
- packet counters or transport-specific byte counters if exposed by the pinned API.

A local socket being bound, a NAT-T query succeeding, or TCP login succeeding must not independently set the “active/in-use” state. The authoritative state is Cedar's own runtime usage signal plus corroborating packet evidence.

### 25.7 Open research questions (do not guess)

The following remain explicit audit tasks before production integration:
1. Trace all pinned-revision call sites that create UDP sockets beyond the normal `NewUdpAccel` client path, including NAT-T query/relay and any super-relay paths.
2. Determine whether every relevant socket is created through `NewUDPEx3` / `NewUDP4` / `NewUDP6`, or whether any alternate raw/socket helper bypasses the current Android hook.
3. Trace how the server-provided UDP peer address/port and cookies are delivered to `UdpAccelInitClient`, and which keepalive/NAT-T messages update the observed mapping.
4. Confirm the exact conditions under which the client reports `IsUsingUdpAcceleration`, including temporary loss/recovery and fallback behavior.
5. Establish whether the pinned Android build includes any optional relay/query services and which remote endpoints they contact; do not assume current public infrastructure is always available.
6. Validate IPv4 and IPv6 independently on a physical device and distinguish network policy/firewall blocking from implementation defects.
7. Determine whether the selected VPN Gate server actually supports/permits UDP acceleration; the CSV `SE_UDP_Port=0` field alone cannot answer this.
8. Record actual TLS and UDP acceleration versions/ciphers from a controlled test. Do not infer negotiated values from current upstream documentation or source defaults.

### 25.8 Evidence classification

- **Confirmed by pinned source**: client random-port UDP socket request; local port zero; separate peer endpoint initialization; Cedar's enabled/using status fields; existing hook coverage for the audited NewUDP4/NewUDP6 ephemeral path.
- **Confirmed by official product documentation**: hybrid TCP/IP + UDP/IP protocol model; configurable TCP listeners; UDP acceleration selection when a usable UDP channel is detected; NAT traversal/hole-punching design; VPN Azure as a separate restrictive-network option.
- **Not yet demonstrated on VpnM Android**: successful UDP acceleration against a real VPN Gate server; exact peer/NAT endpoint sequence on-device; all-socket protection completeness; live UDP fallback/recovery transitions; negotiated cipher/version for a real session.
- **Implementation rule**: never promote a documented capability or source-level path into a physical-test PASS without device/runtime evidence.



### 25.9 Important port-topology refinement from the pinned source

A deeper read of the same pinned revision adds a fourth port category. Do not collapse these into one “UDP port”:

1. **Client local UDP bind port**: client mode calls `NewUDPEx3(0, ip)`; the OS assigns the local ephemeral port.
2. **SoftEther server-side UDP acceleration socket**: server mode tries the configured Cedar UDP port range `UDP_SERVER_PORT_LOWER..UDP_SERVER_PORT_HIGHER` (40000–44999 in this pinned source), and falls back to OS port assignment if none is available. This is not the public TCP listener port.
3. **NAT Traversal service endpoint**: `Mayaqua/Network.h` in this pinned revision defines `UDP_NAT_T_PORT = 5004` and DNS names under `nat-traversal.softether-network.net` (with an alternate domain). `UdpAccelPoll` sends NAT-T requests to the resolved NAT-T service IP on that service port and accepts replies from that endpoint. This is a rendezvous/mapping-discovery service port, not the peer's UDP acceleration port and not the client's local bind port.
4. **Peer UDP acceleration endpoint**: client initialization receives a peer IP and nonzero peer port from the TCP control exchange (`Protocol.c` reads `udp_acceleration_server_ip` and `udp_acceleration_server_port` and passes them to `UdpAccelInitClient`). The UDP acceleration object tracks current, reported, and NAT-T-observed peer endpoint candidates separately.

The NAT-T response is parsed into the client's externally observed public IP/port (`MyIpNatT`, `MyPortNatT`); the object tracks changes and can send keepalives to alternative peer endpoint candidates. Thus the NAT-T service helps discover the mapping, while the control exchange supplies initial peer endpoint information and subsequent NAT-T/control updates may refine the candidate set. The peer endpoint is not simply “the NAT-T server port”.

The server-side range and NAT-T service port above are source facts for the pinned revision only. They must not be used as hard-coded Android client destination ports. Android must protect the client UDP socket before it sends either peer traffic or NAT-T requests through that socket. The DNS lookup for the NAT-T service is also part of the socket/network audit.

Additional pinned-source files:
- `src/Mayaqua/Network.h`: `UDP_NAT_T_PORT`, NAT-T DNS service names, and the NAT-T DNS lookup intervals.
- `src/Cedar/UdpAccel.c`: NAT-T request to `nat_t_ip:UDP_NAT_T_PORT`, parsing of externally observed address/port, and alternate peer-endpoint keepalive attempts.
- `src/Cedar/UdpAccel.h`: server UDP acceleration port range and separate local/peer/NAT-observed endpoint fields.
- `src/Cedar/Protocol.c`: server-side port allocation and client-side peer endpoint/key/cookie initialization from the negotiated control exchange.

**Correct mental model:** TCP control negotiation supplies the initial peer UDP endpoint and acceleration parameters; the client binds its own ephemeral UDP port; the NAT-T service (UDP/5004 in this pinned revision) reports the externally observed client mapping; the core uses keepalives and endpoint candidates to establish/maintain a usable peer UDP path. None of these values should be inferred from VPN Gate's `SE_UDP_Port` field.


### 25.10 Control-plane negotiation and active-state semantics confirmed in Protocol.c / Connection.c

The pinned source confirms the control-plane sequence more specifically than a generic “UDP negotiation” description:

- After the server accepts the SoftEther control session, it creates/initializes its UDP acceleration endpoint and prepares the peer-facing UDP acceleration parameters.
- The client-side control response is checked for `use_udp_acceleration`. When enabled, the client reads the negotiated acceleration version, peer server IP and port, server key material (V1/V2), client/server cookies, encryption flag and fast-disconnect-detection option.
- The client then calls `UdpAccelInitClient` with the peer endpoint, selected key, and cookies. A nonzero peer port is required by this initializer. The local UDP socket had already been created independently by `NewUdpAccel`.
- The session's `UseUdpAcceleration` is set after successful client initialization, but this still means the acceleration facility is initialized/enabled—not necessarily that a stable bidirectional UDP path is currently usable.
- In the connection processing loop, Cedar updates `IsUsingUdpAcceleration` from `UdpAccelIsSendReady(..., true)`. The client status RPC exports both `IsUdpAccelerationEnabled` and `IsUsingUdpAcceleration` separately.

Therefore:
- `IsUdpAccelerationEnabled=true` means negotiated/configured acceleration state exists.
- `IsUsingUdpAcceleration=true` is the stronger current-use signal, based on Cedar's send-readiness/keepalive logic.
- Neither status alone proves sustained payload throughput; packet/byte counters and observed UDP payload are useful corroboration.
- Do not expose or log the negotiated key material or cookies. Log only protocol version, booleans, endpoint metadata where safe, and state transitions.

This also corrects a subtle timing point: peer IP/port and key/cookie parameters are supplied by the TCP control-plane exchange before the UDP path is confirmed ready. NAT-T then discovers the client's externally observed mapping and helps the core maintain/reconcile peer endpoint candidates. It is not accurate to say the peer port is first learned solely from the NAT-T service.



### 25.11 Android hook audit: exact normal UDP Acceleration + NAT-T socket chain

A direct read of the pinned `UdpAccel.c`, `UdpAccel.h` and `Mayaqua/Network.c` confirms the normal Android client path:

1. `NewUdpAccel(..., client_mode=true, ...)` calls `NewUDPEx3(0, ip)`.
2. `NewUDPEx3` dispatches to `NewUDP4(0, ip)` or `NewUDP6(0, ip)` based on the selected address family.
3. Both functions create an ordinary datagram socket when `IS_SPECIAL_PORT(port)` is false. With port zero this is the normal UDP datagram path, not the raw-socket branch.
4. The current Android patch invokes `VpnMProtectOutboundSocket(fd)` for `port == 0` in both `NewUDP4` and `NewUDP6`, immediately after socket creation and before address setup/bind. Failure closes the fd and returns NULL (fail closed).
5. `UdpAccelPoll` sends the NAT-T request using `SendTo(a->UdpSock, ..., UDP_NAT_T_PORT, ...)`. It does not create a second NAT-T UDP socket. The peer UDP packets and NAT-T requests therefore share the same already-protected `UdpSock` in this normal path.

**Confirmed conclusion:** the current hook covers both IPv4 and IPv6 normal client UDP-acceleration sockets, and NAT-T requests sent through that same socket. It is not necessary (and would be wrong) to invent a separate Android NAT-T socket for this path.

**Still outside this conclusion:** explicit nonzero-port UDP sockets, server/listener sockets, raw sockets selected through `IS_SPECIAL_PORT`, direct socket creation outside `NewUDP4/6`, and any optional relay/query implementation that creates a different socket. These require their own call-site tracing before being marked covered.

### 25.12 DNS boundary: resolver callback versus raw socket protection

The Android patch also changes the pinned `Mayaqua/DNS.c` resolver path. On Android, forward resolution is routed through the VpnM DNS callback gate; a missing/failing callback does not fall back to libc `getaddrinfo`. Reverse PTR lookup is intentionally disabled in this VPN-client integration, and the `Network.c` NetBIOS reverse-name fallback is excluded on Android. This is deliberate: the Android VPN client should not emit unprotected NetBIOS name probes, and optional reverse-name metadata must not block connection setup.

This is separate from the UDP socket hook:
- The NAT-T hostname lookup uses the Android forward-DNS callback path.
- The actual NAT-T UDP request is sent through the protected `UDP_ACCEL.UdpSock`.
- Resolver callback correctness still needs runtime testing on the active Android network (including before VPN establishment and during network changes).
- DNS callback coverage in these two functions does not prove that every other library or third-party component in the full application uses the same resolver.

### 25.13 Socket audit matrix (current evidence only)

| Socket/path | Pinned creation path | Android treatment | Current conclusion |
|---|---|---|---|
| Client UDP acceleration IPv4 | `NewUdpAccel -> NewUDPEx3 -> NewUDP4(port=0)` | protect callback before bind | Source-level covered |
| Client UDP acceleration IPv6 | `NewUdpAccel -> NewUDPEx3 -> NewUDP6(port=0)` | protect callback before bind | Source-level covered |
| NAT-T request | `SendTo(UDP_ACCEL.UdpSock, nat_t_ip, 5004, ...)` | reuses protected client UDP socket | Source-level covered through shared socket |
| Peer UDP acceleration packets | `UdpAccelSend/SendTo(UDP_ACCEL.UdpSock, peer endpoint, ...)` | reuses protected client UDP socket | Source-level covered through shared socket |
| Outbound TCP IPv4/IPv6 | `Network.c` outbound TCP creation paths | protect callback before bind/connect | Source-level covered by patch anchors |
| Forward DNS in Mayaqua | `DNS.c::DnsResolver` | Android VpnM DNS callback; fail closed | Source-level routed; runtime pending |
| Reverse PTR / NetBIOS fallback | `DNS.c::DnsResolverReverse`, `Network.c::GetHostName` | disabled on Android | Intentionally excluded |
| IPv6 capability probe | `IsIPv6Supported` temporary TCP socket | no protect callback; no bind/connect/send | Probe only; no traffic path |
| TCP listeners / explicit server UDP ports | server-side creation functions | intentionally not hooked | Not part of client outbound path; re-audit if server role is ever built |
| Raw sockets | special-port branch in `NewUDP4/6` | not covered by ephemeral-UDP hook | Not approved for Android client role; enumerate any reachable caller before production |

This matrix is deliberately scoped to the normal Android client integration. It is not a claim that every socket in the complete upstream repository or every optional SoftEther feature is protected.



### 25.14 Direct socket call-site review beyond Mayaqua/Network.c

A targeted pinned-revision review of the direct UDP socket creation hits found two additional Cedar files. They must be classified by purpose rather than mechanically passed through the VPN socket protector:

- `src/Cedar/VLanUnix.c`: `UnixCreateTapDeviceEx` creates an `AF_INET/SOCK_DGRAM` descriptor only to issue local interface-control `ioctl` operations (for example setting a TAP MAC address and interface flags), then closes it. This is a local configuration/control descriptor, not a remote UDP transport socket. The Android VPN implementation uses its Android VpnService/TUN adapter path rather than this Unix TAP setup; do not route this descriptor through the outbound network protector.
- `src/Cedar/BridgeUnix.c`: direct `PF_PACKET/SOCK_RAW` sockets and interface-enumeration sockets belong to Ethernet bridge / raw packet capture functionality. These are server/bridge facilities, not the normal Android VPN client data path. They are not covered by the client socket hook and must remain disabled/unreachable in the Android client configuration; if bridge mode is ever enabled in an Android build, it requires a separate privileged packet-capture design and explicit audit.

The upstream code-search index may point to a newer default-branch commit; these conclusions above were checked against the project's exact pinned revision, not inferred from current default-branch excerpts.

**Scope correction:** the socket matrix in §25.13 describes outbound network transports used by the Android VPN client. It intentionally excludes local ioctl-control descriptors and server-side Ethernet bridge/raw packet facilities. This distinction avoids both false positives (“every socket must be protected”) and false negatives (“an unhooked local ioctl descriptor leaks VPN traffic”).



### 25.15 UDP path liveness, endpoint changes, and the separate R-UDP recovery feature

A further trace of the pinned `UdpAccel.c`, `Protocol.c`, `Connection.c`, and `Session.c` separates three mechanisms that must not be conflated.

**A. UDP Acceleration liveness and endpoint candidate probing**

- `UdpAccelIsSendReady(a, true)` requires the accelerator to be initialized, a nonzero peer port and peer IP, and a recent receive timestamp. The peer must also have remained continuously responsive for `UDP_ACCELERATION_REQUIRE_CONTINUOUS`. The timeout uses the normal or fast-detect constant depending on the negotiated fast-detect option.
- `Connection.c` updates `IsUsingUdpAcceleration` from this readiness check. This is a receive/liveness-based state, not merely “the UDP socket was created”.
- `UdpAccelPoll` schedules peer keepalives. When the NAT-T-observed client mapping changes, it causes a keepalive to be sent again.
- When the current peer endpoint has not replied recently, `UdpAccelSend` sends keepalives to alternative endpoint candidates derived from the control-plane-reported peer endpoint and NAT-T-observed endpoint. It stops probing once the readiness check succeeds.
- NAT-T query retry timing is bounded/backed off using the failure counter. After a mapping has been learned, the code uses a randomized interval for subsequent queries.
- A non-ignored UDP receive/send socket error sets `FatalError`. This is an error signal in the accelerator; it is not, by itself, proof that Cedar has transparently recreated the UDP socket or restored acceleration.

**B. What happens when the NAT mapping or network changes**

The pinned implementation records a changed NAT-T-observed address/port and marks the mapping as changed; the poller then sends a fresh keepalive. It also retains multiple candidate peer destinations and probes them. This is endpoint-reconciliation behavior on the existing accelerator socket.

This source trace does **not** establish that every Android Wi-Fi/mobile handover is automatically rebound to the new Android `Network`, nor that a stale UDP socket is recreated after the underlying network changes. The Android adapter must explicitly test and define socket/network rebinding and reconnection behavior. Do not describe NAT-T mapping refresh as equivalent to Android network migration support.

**C. “UDP recovery” is a separate R-UDP session capability**

The `support_udp_recovery` / `enable_udp_recovery` negotiation in `Protocol.c` is gated on the first connection being an R-UDP socket (`IsRUDPSocket`). It is not the same feature as the normal TCP-session UDP Acceleration path described above.

For an R-UDP session:
- If UDP recovery is not enabled, a disconnection causes the session to fail; additional-connection attempts are also suppressed.
- If enabled, the session is allowed to use its additional-connection/reconnect machinery, subject to the normal limits and retry counters.
- This is session/connection recovery behavior. It must not be represented as “UDP Acceleration silently falls back to TCP” without tracing and proving that separate path.

The ordinary SoftEther client session in this Android design starts from a TCP control connection and may add UDP Acceleration. Therefore the R-UDP recovery negotiation should not be assumed to govern that ordinary client path.

**D. Relay terminology and scope**

VPN Azure relay is another distinct mechanism. In the pinned `AzureClient.c`, the Azure relay handler receives a relay request, opens a separate TCP connection to the Azure server endpoint, starts TLS, checks the relay certificate digest against the configured Azure certificate hash, and injects the accepted reverse socket into the server-side accept path. This is a server-side VPN Azure relay flow, not the client's UDP Acceleration peer socket and not the NAT-T UDP/5004 service.

The inspected `UdpAccel.c` contains `UseSuperRelayQuery` / `UseUdpIpQuery` flags, but the corresponding branch in `UdpAccelPoll` is empty in this pinned revision. This inspection therefore does not establish an active Android client Super Relay data path. Do not claim that Super Relay is a guaranteed UDP fallback or that it is active in the Android client build based only on those flags.

**Android integration consequences**

1. Report separate states for: UDP Acceleration negotiated/enabled, UDP peer path currently ready/in use, and TCP/session connectivity.
2. On readiness loss, keep the control/session state distinct from data-path state; do not immediately label the entire VPN disconnected solely because UDP readiness became false.
3. Do not invent an automatic UDP-to-TCP fallback guarantee. Confirm the actual packet-routing behavior in the pinned Cedar code and test it before relying on it.
4. Add Android physical tests for Wi-Fi-to-mobile handover, mobile-to-Wi-Fi handover, NAT public-port change, UDP peer silence/loss, and recovery after the underlying Android Network changes.
5. Keep VPN Azure relay, NAT Traversal, normal UDP Acceleration, and R-UDP session recovery as separate diagnostic categories.

Pinned-source references:
- [UdpAccel.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/UdpAccel.c)
- [Protocol.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Protocol.c)
- [Connection.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Connection.c)
- [Session.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Session.c)
- [AzureClient.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/AzureClient.c)



### 25.16 Confirmed data-plane behavior when UDP Acceleration loses readiness

A direct read of the pinned `Connection.c` send and receive loops resolves an important previously open question: for the ordinary TCP-based session with UDP Acceleration negotiated, Cedar has an explicit per-send fallback to the TCP data path.

**Send selection (Connection.c, around the send-queue drain):**

- If `UseUdpAcceleration` is true, the UDP accelerator exists, and `UdpAccelIsSendReady(..., true)` returns true, queued blocks are sent using `UdpAccelSendBlock`.
- Otherwise, for a normal non-in-process session, the same send queue is serialized into the selected TCP socket's send FIFO using `WriteSendFifo`.
- The R-UDP bulk-transfer branch is a separate condition and must not be confused with this ordinary TCP-session fallback.
- Thus, when UDP is not currently ready, Cedar does not need to terminate the TCP session merely because the accelerated path is unavailable: outgoing queued data takes the TCP branch, provided the TCP connection itself remains healthy.

**Receive path:**

- The connection loop polls the UDP accelerator and drains its receive queue into Cedar's normal received-block queue.
- Independently, it continues processing data arriving on the TCP sockets.
- Therefore the normal session has both a UDP receive path and a TCP receive path; UDP readiness is not the same thing as session liveness.

**Important precision / limitation:**

- This is a send-path selection/fallback, not proof of lossless migration for packets already transmitted over UDP. A packet sent just before readiness expires may still be lost; the source trace here does not establish exactly-once delivery or retransmission semantics across the UDP/TCP boundary.
- It is also not proof that the Android UDP socket automatically rebinds to a newly active Android Network. The TCP fallback can preserve traffic while TCP remains alive, but restoration of UDP acceleration after a network handover remains a separate test.
- Do not log “UDP disconnected” as “VPN disconnected”. Report the data-plane mode transition while retaining the TCP/session state independently.
- The TCP fallback is conditional on the existing TCP socket(s) being connected and writable; it does not rescue a dead TCP control/data transport.

**Recommended Android diagnostics state machine**

| Session/TCP | UDP negotiated | UDP ready | Reported state |
|---|---|---|---|
| Connected | No | No | Connected over TCP |
| Connected | Yes | No | Connected over TCP; UDP acceleration waiting/unavailable |
| Connected | Yes | Yes | Connected; UDP acceleration active |
| Disconnected | Either | Either | VPN session disconnected |

Use separate timestamps/counters for UDP-ready transitions and session disconnects. Do not infer UDP readiness from the negotiated flag alone.

Pinned source: [Connection.c at the exact submodule revision](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Connection.c), particularly the send-queue selection around lines 1176–1291 and UDP/TCP receive processing around lines 1752–1816.


### 25.17 Additional TCP channels: per-channel failure versus session failure

A pinned-source trace of `Connection.c`, `Session.c` and `Protocol.c` clarifies how SoftEther treats WAN-optimization/additional TCP channels. This mechanism is separate from UDP Acceleration.

**A. An established TCP channel is removed individually**

In the TCP connection worker, when a particular `TCPSOCK` reports a disconnected socket or reaches its receive timeout, Cedar jumps to `DISCONNECT_THIS_TCP`. That path:
- increments `Session.NumDisconnected`;
- removes only that `TCPSOCK` from `TcpSockList`;
- frees that channel object and decrements `CurrentNumConnection`;
- continues the connection loop rather than directly tearing down the entire `SESSION`.

The send-side loop also removes an individually disconnected TCP socket from the list and decrements the connection count. This is direct source evidence that failure of one established additional TCP channel is not, by itself, an unconditional whole-session teardown.

**B. Additional channels are replenished by a separate retry mechanism**

For a normal client TCP session, `SessionMain` periodically calls `ClientAdditionalConnectChance` (unless the global session-reconnect-disable flag is set). The routine checks the current connection count against the negotiated `MaxConnection` and the configured `AdditionalConnectionInterval`, then starts `SessionAdditionalConnect` in a worker thread.

The additional-channel handshake is not a blind TCP connect: `ClientAdditionalConnectToServer` opens a new socket, starts TLS using the existing server name, and compares the new peer certificate with the certificate on the primary connection. `ClientAdditionalConnect` then performs the signature/hello/authentication exchange and adds the new `TCPSOCK` to the connection list only after the server accepts it. A fatal session-timeout or invalid-protocol response marks the session as timed out.

Failed attempts decrement the in-progress connection counter and increment `AdditionalConnectionFailedCounter`; successful attempts reset that counter. The retry counter is periodically reset. In the pinned code, the explicit “stop retrying after too many failures” guard in `ClientAdditionalConnectChance` is conditional on `IsRUDPSession`; do not generalize that R-UDP-specific guard to ordinary TCP sessions.

**C. When can TCP channel loss still terminate the whole session?**

Individual-channel removal does not mean that the session is immortal or that every partial-channel state is acceptable. The session loop has separate whole-session failure conditions:
- If there is no communication for the session timeout interval, the session is marked timed out.
- When the global `GSF_DISABLE_SESSION_RECONNECT` flag is active, a TCP session is terminated immediately once `CurrentNumConnection` reaches zero.
- For an ordinary client TCP session with additional channels enabled, the loop checks whether the expected TCP-channel population can be maintained within its connection-establishment/retry timing window. In particular, after the relevant establishment window, a zero-channel state is fatal; with a configured local bind port, failure to maintain the expected channel count can also trigger timeout.
- A fatal protocol/session error (for example, the additional-connection response `ERR_SESSION_TIMEOUT` or `ERR_INVALID_PROTOCOL`) can mark the session timed out independently of a single socket's transport failure.

Consequently, the correct statement is conditional: **one additional TCP channel can fail and be removed while the session continues on remaining channels; Cedar may retry to replenish it. The session is terminated when its independent session-liveness, minimum/expected-channel, protocol, or shutdown conditions say it can no longer continue.** Do not implement an Android rule that disconnects the VPN whenever any auxiliary TCP socket closes, and do not promise survival if the primary/only channel is lost.

**D. Additional TCP channels are not UDP Acceleration**

The additional TCP mechanism establishes more TLS-authenticated TCP sockets and distributes TCP data queues across them (including direction handling for half-connections). It is the separate WAN-optimization/multi-TCP feature. UDP Acceleration remains the optional UDP data path attached to the TCP-based session. Diagnostics must therefore report these independently:
- primary/session TCP connectivity;
- established additional TCP channel count and target `MaxConnection`;
- additional-channel connect attempts/failures;
- UDP acceleration negotiated/enabled;
- UDP acceleration currently ready/in use.

Do not interpret `CurrentNumConnection` as a UDP socket count, and do not interpret an additional TCP reconnect as UDP recovery.

**Android integration implications**
1. Preserve Cedar's per-channel lifecycle and let the official core decide whether an individual channel loss is recoverable.
2. Surface channel-count and retry diagnostics without exposing authentication material, session keys, or cookies.
3. Treat a session-level timeout/disconnect separately from an auxiliary-channel loss.
4. Test at least: loss of one additional channel while another remains; loss of the only TCP channel; repeated additional-channel handshake failures; fatal additional-channel protocol response; and global reconnect-disable behavior.
5. Verify the effective `MaxConnection` and `AdditionalConnectionInterval` values from the negotiated session/options before interpreting a channel deficit as abnormal.

Pinned-source references (exact upstream revision `5be682bda753b65a24b9ee87edf336a105a9a87a`):
- [Connection.c — per-socket removal and connection cleanup](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Connection.c#L1328-L1347)
- [Connection.c — DISCONNECT_THIS_TCP path](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Connection.c#L1999-L2019)
- [Session.c — session timeout and expected TCP-channel checks](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Session.c#L572-L626)
- [Session.c — additional-channel retry scheduling](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Session.c#L909-L970)
- [Session.c — failed/successful attempt counters](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Session.c#L1010-L1078)
- [Protocol.c — additional-channel TLS and peer-certificate check](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Protocol.c#L3876-L3946)
- [Protocol.c — additional-channel authentication and registration](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Protocol.c#L4020-L4150)
- [Protocol.c — negotiated MaxConnection and R-UDP-specific limits](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Protocol.c#L4717-L4770)

**Evidence boundary:** this is a source-level description of the pinned Cedar implementation. It does not establish how a particular VPN Gate server negotiates its channel count, whether a given network permits parallel TCP connections, or the exact timing observed on Android. Those require runtime diagnostics and physical testing.


### 25.18 Protocol architecture: control plane, authenticated session, and Ethernet data plane

This section combines the current official specification/manual with the Android-client scope of the pinned upstream implementation. It is intended to prevent several common protocol-layer mix-ups.

**A. SoftEther SSL-VPN is an Ethernet-over-TLS protocol, not merely a generic TLS tunnel**

The protocol transports virtual Ethernet frames between a client-side virtual network adapter/session and a server-side Virtual Hub. The Virtual Hub behaves as a software Ethernet switch; a VPN session is the logical cable connecting the client-side endpoint to that hub. The payload is therefore Ethernet (Layer 2), even when an Android product exposes an IP-oriented `VpnService` TUN interface to applications. The Android adapter boundary and the SoftEther wire protocol are different layers; they must not be conflated.

The current official specification describes:
- Ethernet frames as the encapsulated payload;
- TLS as the security/transport layer;
- TCP/IP plus optional UDP/IP acceleration, on IPv4 and IPv6;
- zlib compression;
- parallel TCP connections for WAN optimization;
- separate authentication methods including anonymous, password, RADIUS/AD and X.509 certificate authentication.

Official references:
- https://www.softether.org/spec
- https://www.softether.org/1-features
- https://www.softether.org/4-docs/1-manual/1._SoftEther_VPN_Overview/1.6_VPN_Communication_Details

**B. Connection establishment has distinct phases**

The documented logical sequence is:
1. Establish the underlying TCP connection to a configured server listener.
2. Establish the TLS-protected channel and authenticate the server certificate.
3. Negotiate the SoftEther protocol/session parameters over that protected channel.
4. Select the target Virtual Hub and perform the configured user authentication.
5. Only after successful authentication and session establishment does ordinary VPN Ethernet-frame traffic begin.
6. Optional features such as additional TCP channels and UDP Acceleration are negotiated/initialized as separate transport capabilities.

The official manual explicitly says that Ethernet-frame VPN traffic does not begin while the client is still connecting to the Virtual Hub and performing user authentication. This matters for Android status reporting: TCP connected or TLS established is not equivalent to VPN connected; successful authentication/session establishment is a later milestone.

**C. Server listener port is not a protocol-internal data port**

The official server defaults include TCP 443, 992 and 5555, but administrators can add/remove listener ports. These are TCP entry points for the SoftEther protocol. The chosen port does not change the protocol semantics after the session is established.

Keep these values distinct in code and diagnostics:
- server TCP listener port: configured destination for initial TCP/TLS connection;
- local ephemeral UDP port: client-side OS-assigned source port for the UDP accelerator socket;
- peer UDP endpoint: server/peer IP and UDP port negotiated by the control plane;
- NAT-Traversal service endpoint: separate discovery service (the pinned source uses UDP 5004);
- additional TCP channels: extra TLS-authenticated sockets belonging to the same logical session.

Never derive one of these values from another, and never assume that a VPN Gate CSV's `SE_UDP_Port` field is the negotiated SoftEther UDP-acceleration peer port.

**D. TLS server identity and user authentication are separate security checks**

TLS server-certificate validation authenticates the endpoint the client reached. User authentication then authorizes the client to enter a particular Virtual Hub. One cannot replace the other:
- a correct username/password does not authenticate the server;
- a trusted server certificate does not authorize a user or prove that the requested hub accepts the account;
- anonymous authentication is still an explicit authentication mode with a username/account identity; it is not “skip TLS verification”.

For VpnM, keep certificate verification enabled by default and fail closed when the configured trust material or hostname identity is invalid. Do not silently downgrade to an unverified connection after a certificate error. A UI option to disable certificate verification, if ever exposed for controlled diagnostics, must carry a clear security warning and must not become the default.

**E. Be careful with old manual pages and cipher claims**

The current official specification page lists TLS 1.0–1.3 as underlying versions and describes TLS-1.3-based strong ciphers. Some older manual pages still describe SSL 3.0/TLS 1.0–1.2 and legacy cipher suites such as RC4/MD5. Those pages are historically useful for architecture, but they are not a safe source for claiming the negotiated TLS version or cipher suite of the pinned source build.

For this Android implementation, the actual TLS capabilities are determined by the pinned source revision, its TLS library/build configuration, and the server's negotiation. The official high-level specification is not proof that every version/cipher is enabled in this particular Android binary. Record the negotiated TLS version and cipher suite from the actual TLS session where the library exposes them; never log keys or authentication secrets.

**F. Compression and multi-TCP are optional performance features, not prerequisites for a valid tunnel**

The official specification lists zlib compression. The manual notes that compression can increase CPU usage and may reduce throughput on faster links or already-compressed traffic. Therefore:
- preserve the upstream negotiated/default behavior rather than forcing compression globally;
- measure CPU, throughput, latency and battery on Android before changing compression policy;
- keep multi-TCP/WAN optimization separate from UDP Acceleration and from session reconnect;
- do not increase parallel TCP count merely because the specification allows up to 32; the optimum depends on bandwidth, RTT, loss, server policy and network middleboxes.

**G. Status model recommended for Android**

Expose distinct internal milestones rather than one coarse “connected” boolean:
- `TCP_CONNECTING`: underlying socket is not yet established;
- `TLS_ESTABLISHED`: TLS channel exists and server identity was validated;
- `SOFTETHER_NEGOTIATING`: protocol options and hub/authentication exchange are in progress;
- `AUTHENTICATED_SESSION`: the server accepted the account and created the VPN session;
- `TUN_CONFIGURING`: Android TUN and IP configuration are being applied;
- `CONNECTED_TCP`: data plane works over the TCP session, UDP acceleration is not currently in use;
- `CONNECTED_UDP_ACCELERATED`: the Cedar readiness state says UDP acceleration is currently usable;
- `RECONNECTING_CHANNELS`: one or more auxiliary TCP channels are being replenished while the session remains alive;
- `DISCONNECTED`: the core session is no longer usable and the TUN must be closed.

The precise public UI can simplify these states, but diagnostics should preserve them. In particular, never display “Connected” solely because TCP/TLS succeeded, and never display “UDP active” solely because UDP acceleration was negotiated.

**Evidence boundary:** official documentation describes product capabilities and logical architecture. Exact behavior for this Android build must be verified against pinned upstream revision `5be682bda753b65a24b9ee87edf336a105a9a87a`, the Android patches, and runtime instrumentation. The older manual's legacy TLS/cipher text must not override the pinned build's actual TLS configuration.


### 25.19 Android L3 TUN bridge: packet direction, scheduling, and backpressure

A focused review of the pinned upstream `src/Cedar/VLanAndroid.c` and `.h` adds the following source-level details. These findings describe the Android adapter in upstream revision `5be682bda753b65a24b9ee87edf336a105a9a87a`; they must not be generalized to other SoftEther builds without checking their source.

**A. The Android TUN is an L3 boundary; the SoftEther session remains Ethernet-oriented**

The Android adapter does not pass raw TUN IP packets directly as the SoftEther session's wire payload. It dispatches packets read from TUN by IP version:
- IPv4 packets enter `IPCSendIPv4()`.
- IPv6 packets enter `IPCIPv6Send()`.
- Non-IPv4/IPv6 input is ignored.

The IPC/L2 machinery then performs the Ethernet-side work required by the Virtual Hub, including ARP and IPv6 Neighbor Discovery/Router Advertisement handling. In the reverse direction, the adapter obtains IPv4 packets from `IPCRecvIPv4()`, then IPv6 packets from `IPCIPv6Recv()`, and writes those IP packets to the TUN descriptor. This is the explicit L2/L3 adaptation boundary; the TUN is not an Ethernet TAP.

**B. One native pump owns both directions**

The adapter's worker loop:
1. processes IPC L3 events (including ARP/DHCP/IPv6 control work);
2. reads outbound IP packets from the non-blocking TUN descriptor when needed;
3. passes IPv4/IPv6 packets into the corresponding IPC send path;
4. drains inbound IPC receive queues and writes packets to TUN;
5. retains a partially written inbound block and its byte offset when the TUN reports `EAGAIN`/`EWOULDBLOCK`, resuming it on a later pass.

This means the VpnM integration must not run a second Kotlin packet pump against the same TUN FD. The native adapter is the data-path owner once the descriptor is attached. A TUN write that would block is backpressure, not an immediate packet-loss condition: the pending block is retained. Other fatal descriptor errors end the pump.

**C. Bounded batching is deliberate**

The pinned header defines:
- `ANDROID_TUN_READ_BUF = 2048` bytes;
- `ANDROID_TUN_DRAIN_PKTS = 128` packets;
- `ANDROID_TUN_DRAIN_BYTES = 128 * 1024` bytes;
- `ANDROID_GETNEXT_TIMEOUT_MS = 10` milliseconds.

During a long outbound burst, after either the packet or byte batch threshold is reached, the adapter explicitly processes the hub-side IPC queues so that return traffic can continue flowing. It does not simply consume outbound TUN traffic indefinitely. The TUN is polled with a 10 ms timeout when no outbound packet is already buffered; the descriptor is non-blocking.

These are implementation constants of this pinned Android adapter, not protocol-wide MTU values or guarantees. In particular, the 2048-byte read buffer is not evidence that the configured Android TUN MTU is 2048. The actual Builder MTU and maximum packet behavior must be audited separately in the VpnM service and tested with IPv4/IPv6 and fragmentation/PMTU scenarios.

**D. Reusing a TUN across reconnects has explicit stale-queue handling**

When a TUN FD is assigned, `VLanAndroidSetTunFd()` sets it non-blocking and drains up to `ANDROID_TUN_STALE_DRAIN_MAX = 512` queued packets before publishing it to the reader thread. The source comment explains the reason: if Java retains the same VPN interface while the SoftEther session is redialled, packets queued while no session was reading belong to the previous session and may arrive before the new inner ARP state is ready. The adapter therefore drops this bounded stale burst at handover.

This is an important reconnect semantic: preserving the same TUN interface does not mean preserving every packet queued during the session gap. VpnM should document this as a deliberate bounded loss boundary, not promise lossless reconnect. The native worker must not read from the FD until the stale drain and FD publication are complete.

**E. DHCP and IPv6 configuration can dominate perceived connect time**

The same adapter performs L3 configuration through the SoftEther IPC machinery rather than relying on Android to obtain an address from the physical underlay:
- IPv4 configuration uses the hub-side DHCP exchange unless static configuration or a validated cached lease is supplied.
- Cached IPv4 data is tied to the same inner MAC address because the hub's DHCP lease table is keyed by client MAC. A cache for a different inner MAC must not be reused.
- DHCP lease maintenance is scheduled from the granted lease duration, using approximately one third of the lease with bounded minimum/maximum intervals in this adapter.
- IPv6 uses Router Solicitation and Router Advertisement processing. The Android adapter initializes the client EUI-64 from its inner MAC because the IPC IPv6 path otherwise has no usable client EUI value for Router Solicitation.
- A cached IPv6 router/prefix answer is only a provisional seed and is reconciled against the current session's hub advertisement. A cached prefix is only reusable with the same inner MAC.

Consequently, connection diagnostics must separate TCP/TLS/session authentication time from IPv4 DHCP acquisition and IPv6 RA/SLAAC readiness. A delay after successful authentication may be an L3 configuration wait rather than a transport or authentication failure. Do not report the VPN as fully configured merely because Cedar authenticated the session.

**F. Android integration requirements derived from this source**

1. Keep the native TUN pump as the only packet reader/writer for the official adapter.
2. Keep the service-owned `ParcelFileDescriptor` open until native disconnect has stopped and joined the pump.
3. Ensure the TUN MTU is consistent with the service route/configuration and the actual native packet buffers; validate maximum-size IPv4 and IPv6 packets.
4. Add metrics for DHCP start/complete, IPv6 RS/RA progress, first outbound packet, first inbound packet, TUN write backpressure, stale packets dropped at attach, and native pump termination reason.
5. Test reconnect with a reused TUN separately from reconnect with a newly established TUN. Expect the bounded stale-queue drain to discard old queued packets.
6. Test high-rate bidirectional traffic to verify that the 128-packet/128-KiB fairness flush prevents outbound bursts from starving return traffic.
7. Do not infer a 2048-byte TUN MTU from the read-buffer constant.

Pinned-source references:
- [VLanAndroid.h — buffer, batch and stale-drain constants and adapter state](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/VLanAndroid.h)
- [VLanAndroid.c — TUN read dispatch to IPv4/IPv6 IPC](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/VLanAndroid.c#L815-L955)
- [VLanAndroid.c — IPC receive queues and partial TUN writes](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/VLanAndroid.c#L945-L1024)
- [VLanAndroid.c — TUN FD non-blocking setup and stale-queue drain](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/VLanAndroid.c#L1146-L1195)
- [VLanAndroid.c — IPv4 cached lease and IPv6 cache setup](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/VLanAndroid.c)

**Evidence boundary:** these are code-path findings for the pinned upstream source. They do not prove the current VpnM TUN Builder MTU, real-world packet loss under load, DHCP/RA timing against a particular VPN Gate server, or Android network-handover behavior. Those require separate source checks and physical-device tests.


### 25.20 Underlay network changes: what the pinned Cedar code does and does not guarantee

This section is based on the pinned upstream revision `5be682bda753b65a24b9ee87edf336a105a9a87a`, principally `Cedar/Session.c`, `Cedar/Connection.c`, `Cedar/UdpAccel.c`, and `Mayaqua/Network.c`. It deliberately distinguishes source-proven recovery from Android network handover, which is not established by these code paths.

**A. The session retry loop is a session-level redial, not transparent migration of an existing TCP flow**

The client session main loop clears the cached server/local IP values and protocol detail fields before a new connection attempt, invokes the normal session connection path, and waits according to the configured retry interval after failure/disconnection. The retry interval can grow with retry count (with a cap in the relevant cascade-client path). A fresh `ClientConnect()` creates a new connection and re-enters the TCP/TLS/protocol negotiation path.

Implications:
- a failed underlay TCP connection is not magically moved to a new Android Network while retaining the same TCP 4-tuple;
- recovery can happen by creating a new connection/session attempt through the normal dial path;
- DNS/server address resolution and socket protection must work again for that new attempt;
- this is session reconnection, not packet-preserving seamless handover.

**B. Additional TCP channels are redundancy/parallelism inside the current session, not a network migration API**

For TCP sessions, Cedar periodically considers additional channels while the current channel count is below `MaxConnection`. An additional connection is established through its own TCP connect and TLS/session acceptance sequence. A failed individual TCP worker can remove only that channel, and the session may create a replacement channel later. The SessionMain timeout logic can nevertheless terminate the whole session if the required connection state cannot be restored within its configured windows, or if all channels are gone in cases covered by the timeout conditions.

This is valuable resilience against a single channel failure, but it does not prove that the replacement channel will use a different Android Network. The socket creation path must be explicitly bound/protected by the Android integration if a particular Network is required.

**C. UDP acceleration has candidate-endpoint probing, but not proof of socket rebind after a route change**

The UDP accelerator keeps multiple candidate peer address/port combinations (the negotiated endpoint, reported endpoint, and NAT-T-observed endpoint when distinct). When the peer stops responding, keepalive logic can send probes to alternative candidates. NAT-T-observed public mapping changes also trigger a TCP keepalive path and additional UDP liveness work.

However:
- all these probes use the existing UDP socket object;
- the source reviewed here does not show that Cedar closes and recreates the UDP socket on Android `onAvailable()`, `onLost()`, or a Wi-Fi/mobile transition;
- it does not show a call that rebinds that socket to a new Android `Network`;
- an underlay address or NAT mapping change is not the same thing as a change of Android Network binding.

Therefore alternative endpoint probing may recover from some peer/NAT endpoint changes while the original UDP socket remains viable, but it must not be described as guaranteed Wi-Fi-to-cellular UDP migration.

**D. UDP socket send errors can escalate to session failure**

In the reviewed path, if `SendTo()` fails and the socket's `IgnoreSendErr` flag is false, `UdpAccelSend()` sets `FatalError`. SessionMain observes this fatal UDP accelerator error and marks the packet adapter/session failed. This is materially different from a guaranteed transparent UDP socket recreation. The data send path may use TCP while UDP is not currently send-ready, but a fatal UDP socket error can still cause the session to fail rather than merely leaving acceleration disabled.

This nuance should be reflected in diagnostics:
- `UDP acceleration negotiated`;
- `UDP socket alive / send errors`;
- `UDP currently send-ready`;
- `TCP data path currently available`;
- `session fatal / reconnecting`.

Do not collapse these into one Boolean called “UDP connected”.

**E. What Android must provide outside Cedar**

The pinned native source does not itself implement Android `ConnectivityManager.NetworkCallback` policy. The Android service/controller layer must own underlay network lifecycle and make an explicit decision when the active network changes:
1. identify the active Android Network and its capabilities;
2. ensure new protected TCP and UDP sockets are routed through the intended underlay;
3. decide whether the existing sockets are still usable or should be retired;
4. if a socket is retired, coordinate a native reconnect/reinitialization rather than attempting concurrent unsynchronized use;
5. preserve the TUN descriptor only if the selected reconnect strategy requires it, and respect the stale-queue behavior documented in section 25.19;
6. report whether the session recovered on the same underlay or was redialled on a different underlay.

The existing Android socket-protector patch is necessary to avoid routing the VPN transport sockets back into the VPN TUN, but `VpnService.protect()` alone does not select a particular Wi-Fi or cellular Network. If explicit per-Network routing is required, it needs Android Network-aware socket binding at the service/socket integration boundary, with a clear policy for the VPN's own transport sockets. Do not bind VPN transport sockets to the VPN's own TUN Network, which would create a routing loop.

**F. Recommended handover state machine and test matrix**

Suggested states:
- `UNDERLAY_STABLE`
- `UNDERLAY_CHANGED`
- `TCP_CHANNELS_DEGRADED`
- `UDP_ACCEL_DEGRADED`
- `REDIAL_REQUIRED`
- `SESSION_REAUTHENTICATING`
- `L3_RECONFIGURING`
- `RECOVERED_SAME_UNDERLAY`
- `RECOVERED_NEW_UNDERLAY`
- `RECOVERY_FAILED`

Suggested tests on a physical Android device:
1. Wi-Fi remains active while cellular is enabled (no default-network change): verify no accidental transport rebinding.
2. Wi-Fi is disabled and cellular becomes default: record whether old TCP channels fail, whether a new TCP dial succeeds, and which Network carries it.
3. Cellular-to-Wi-Fi transition with a new local/private address.
4. UDP acceleration active before transition: distinguish UDP readiness loss from TCP session loss.
5. UDP acceleration unavailable before transition: verify TCP data path recovery independently.
6. transition during DHCP/IPv6 configuration, before the UI reports fully connected.
7. repeated transitions and rapid toggling: verify no duplicate TUN pump, stale FD, leaked native session, or overlapping reconnect.
8. test IPv4 and IPv6 underlay separately where supported.

For each test capture Android active Network identity/capabilities, protected socket creation/bind events, native TCP channel count, UDP readiness/fatal error, session state, DHCP/RA completion, TUN FD lifecycle, and first successful bidirectional packet after recovery.

**Evidence boundary:** the upstream source proves session retry, additional TCP channel attempts, UDP alternative endpoint probing, and fatal UDP error handling. It does not prove Android NetworkCallback integration, socket migration, socket rebinding, or seamless Wi-Fi/mobile handover. Those claims require inspection of VpnM's Android service/controller and a physical device test.

Pinned-source references:
- [Session.c — session loop and additional-channel retry](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Session.c#L240-L300)
- [Session.c — TCP channel recovery timeout conditions](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a/src/Cedar/Session.c#L580-L635)
- [Session.c — additional TCP connection scheduling](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a/src/Cedar/Session.c#L900-L970)
- [UdpAccel.c — UDP send errors and alternate endpoint probes](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a/src/Cedar/UdpAccel.c#L450-L520)
- [UdpAccel.c — UDP send readiness](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a/src/Cedar/UdpAccel.c#L520-L580)
- [Connection.c — per-channel send selection and UDP/TCP data path](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a/src/Cedar/Connection.c#L1020-L1215)


### 25.21 VpnM Android underlay coordinator: implementation found in the application integration

A follow-up inspection of the VpnM feature branch found Android network-handover logic in `SoftEtherClient/src/main/java/vn/unlimit/softether/SoftEtherVpnService.kt` and `SoftEtherClient/src/main/java/vn/unlimit/softether/controller/ConnectionController.kt`. This is application integration code, not upstream Cedar behavior, and must be kept distinct from the official native engine's own guarantees.

**A. Physical network selection is explicit**

The service registers a `ConnectivityManager.NetworkCallback` and tracks physical networks that have INTERNET, NOT_VPN, and VALIDATED capabilities, excluding VPN transport. Eligible transports are Wi-Fi, Ethernet, and cellular. It retains the current selected network while it remains eligible to avoid flapping; when selecting initially or after loss, the priority is Wi-Fi, Ethernet, then cellular. It updates `VpnService.setUnderlyingNetworks()` and informs the controller when the selected underlay changes.

**B. Existing sockets are not migrated; the controller deliberately rebuilds the transport**

`ConnectionController.onUnderlyingNetworkChanged()` explicitly documents that already-connected native sockets cannot migrate to the new Network. If the tunnel is connected, it triggers a reconnect. The reconnect path stops the TUN forwarding terminal, closes the previous VPN interface, claims/destroys the old native handle, waits the configured reconnect delay, creates a fresh native handle, and then performs connect, DHCP, and VPN interface establishment again.

This is a full transport/session rebuild, not seamless socket migration. It may create a short traffic interruption and, depending on the implementation path, a fresh L3 configuration cycle. This strategy is consistent with the upstream evidence boundary in section 25.20.

**C. New native sockets are protected and bound before connect**

The service's JNI callback `protectAndBindSocket(fd)` first calls `VpnService.protect(fd)`, then duplicates the descriptor and calls `selectedPhysicalNetwork.bindSocket()`. If there is no validated selected physical network, protection fails, or binding throws, it returns false. The callback contract states that protection must succeed before binding, and binding must succeed before native `connect()`. The controller arms the native socket protector before starting the connection, so newly created additional TCP sockets can be protected/bound at creation time rather than relying only on later FD polling.

The native patch also hooks outbound TCP before bind/connect and ephemeral outbound UDP sockets before bind. Its documented scope excludes listeners, raw sockets, and explicit nonzero-port UDP sockets. This is a fail-closed socket-protection/binding design for the patched call sites, not proof that every socket creation path in all upstream features is covered.

**D. Important audit points still open**

1. Confirm the initial control TCP socket and UDP acceleration/NAT-T sockets all pass through the intended callback before any network I/O, not merely through a later `protect()` safety pass.
2. Verify that the native callback is installed before *every* socket-producing worker can start, including additional TCP channel attempts and UDP acceleration initialization.
3. Verify callback ordering under simultaneous `onLost`, `onCapabilitiesChanged`, and reconnect events. A callback that selects a new Network while an old reconnect is in flight must not let the new native handle bind to a stale selection.
4. Verify the `ParcelFileDescriptor.fromFd()` duplicate lifetime and native FD ownership; close only the duplicate after `bindSocket()`, never the native-owned original descriptor.
5. Test whether a network change during native connect or DHCP cancels/restarts the in-flight attempt safely, rather than establishing a TUN on an obsolete underlay.
6. Check whether the selected-network priority policy (retain current eligible network, otherwise Wi-Fi > Ethernet > cellular) matches desired user behavior. It intentionally does not switch to cellular merely because cellular becomes available while Wi-Fi remains validated.
7. Confirm all production SoftEther paths use this service/controller implementation. The separate official-core test service is a test harness and is not evidence that the production app is already wired to the same callback.

**E. Correct product-level claim**

The defensible claim for this branch is: *VpnM tracks validated physical underlay networks, protects and binds newly created native sockets to the selected physical Network at the patched socket hooks, and requests a full native transport reconnect when the selected underlay changes. It does not migrate existing TCP/UDP sockets transparently.*

Pinned VpnM source references:
- [SoftEtherVpnService.kt — physical network callback and selection](https://github.com/morteza-taheri/VpnM/blob/feature/softether-native-engine/SoftEtherClient/src/main/java/vn/unlimit/softether/SoftEtherVpnService.kt#L373-L475)
- [ConnectionController.kt — network change policy](https://github.com/morteza-taheri/VpnM/blob/feature/softether-native-engine/SoftEtherClient/src/main/java/vn/unlimit/softether/controller/ConnectionController.kt#L234-L265)
- [ConnectionController.kt — install socket protector before native connect](https://github.com/morteza-taheri/VpnM/blob/feature/softether-native-engine/SoftEtherClient/src/main/java/vn/unlimit/softether/controller/ConnectionController.kt#L450-L500)
- [ConnectionController.kt — full reconnect lifecycle](https://github.com/morteza-taheri/VpnM/blob/feature/softether-native-engine/SoftEtherClient/src/main/java/vn/unlimit/softether/controller/ConnectionController.kt#L1290-L1410)
- [apply_android_socket_protector.py — native TCP and ephemeral UDP hook placement](https://github.com/morteza-taheri/VpnM/blob/feature/softether-native-engine/SoftEtherEngine/patches/apply_android_socket_protector.py)

**Evidence boundary:** the inspected files prove that this implementation exists in the feature branch. They do not prove it is race-free under physical network transitions, that all socket call sites are covered, or that a real Wi-Fi/cellular handover succeeds on the target device. Those remain audit and device-test items.


### 25.22 Socket-protection coverage audit: official-engine adapter versus current production client

This section separates three pieces that are easy to conflate: (1) the VpnM production SoftEtherClient implementation, (2) the Android socket-protection patch applied to a disposable official upstream checkout, and (3) the isolated Kotlin/JNI callback adapter used by the official-engine POC.

**A. What the official-core patch actually hooks**

SoftEtherEngine/patches/apply_android_socket_protector.py patches the pinned Mayaqua Network.c at four socket-creation sites:

- outbound IPv4 TCP socket creation, before optional local bind and connect();
- outbound IPv6 TCP socket creation in the serial-connect worker, before bind/connect;
- NewUDP4(port == 0), after socket creation and before address setup/bind;
- NewUDP6(port == 0), with the same ephemeral-port restriction.

Each hook calls VpnMProtectOutboundSocket(fd). A callback failure closes the newly created descriptor and aborts socket construction/connection. This is fail-closed behavior: it does not intentionally fall back to an unprotected socket.

The patch explicitly does not hook TCP/UDP listeners, raw sockets, the IPv6 capability probe, or UDP sockets created with an explicit nonzero local port. It also disables the Android NetBIOS reverse-name fallback and replaces the Android forward resolver path with the VpnM DNS callback gate. These exclusions are intentional, but they make call-site coverage—not just callback correctness—a required part of acceptance.

**B. Callback lifetime and JNI behavior**

The C callback gate admits one registered callback, tracks in-flight calls, and rejects calls when no callback is installed or clearing has begun. VpnMClearSocketProtectCallback() first closes admission, waits for admitted callbacks to return, and only then releases the callback/context. The JNI adapter keeps the Android service alive with a global reference, attaches native worker threads to the JVM when needed, invokes protectAndBindSocket(fd), clears Java exceptions, and maps every exception or unsuccessful result to failure.

This lifetime barrier protects the callback object; it does not stop Cedar/Mayaqua workers. The caller must stop and join every worker capable of creating sockets before nativeClear(). Calling clear too early or clearing from inside the callback would violate the documented contract. A mutex/condition-variable failure is deliberately fail-closed and can retain the registration rather than free a context that might still be in use.

**C. Critical production-integration distinction**

The Kotlin OfficialSoftEtherSocketProtector class explicitly says it is isolated from the production SoftEtherClient module until the official engine lifecycle is implemented. Its source provides install/clear methods and loopback probes, but the inspected production SoftEtherVpnService does not itself call this class's nativeInstall() or nativeClear().

The production service does expose protectAndBindSocket(fd): it calls VpnService.protect(fd), then binds a duplicate descriptor to selectedPhysicalNetwork, and fails if no validated physical network exists or binding fails. However, the existence of this method does not prove that the official-core global callback is installed in the production process. Separately, the current production SoftEtherClient has a per-handle setSocketProtector(handle, protector) API for its own additional-connection path; that is not the same mechanism as the official-core process-global VpnMInstallSocketProtectCallback() gate.

Therefore section 25.21 must not be interpreted as proof that the official Cedar/Mayaqua engine is already integrated into the production VPN service. The evidence supports:
- production service has Android underlay selection and a protectAndBindSocket(fd) method;
- production SoftEtherClient has its own per-handle additional-socket protector;
- official Cedar/Mayaqua has a separate patched callback gate and isolated Kotlin/JNI adapter;
- production installation/teardown wiring between these components remains unproven and is not complete in the inspected source.

**D. Coverage conclusion by socket class**

| Socket class | Patch evidence | Current conclusion |
|---|---|---|
| Outbound IPv4 TCP | Hook before bind/connect | Covered at this exact patched creation site |
| Outbound IPv6 TCP worker | Hook before bind/connect | Covered at this exact patched creation site |
| Ephemeral IPv4 UDP | Hook when local port is zero | Covered at this exact patched creation site |
| Ephemeral IPv6 UDP | Hook when local port is zero | Covered at this exact patched creation site |
| Explicit nonzero-port UDP | Excluded by patch condition | Not covered by this hook |
| TCP/UDP listeners | Explicitly excluded | Not applicable to ordinary client dial path; audit any feature that creates them |
| Raw sockets / IPv6 capability probe | Explicitly excluded | Must remain unreachable or separately justified for Android client |
| DNS | Separate Android resolver callback gate | Requires its own install-before-workers and clear-after-workers proof |
| Production current SoftEtherClient sockets | Separate per-handle mechanism | Do not infer official-core callback coverage from it |

The exact source anchors in the patch script make the patch fail if expected upstream code shape changes, which is useful protection against silently patching the wrong code. It does not prove there are no other socket creation paths in future upstream revisions or in optional features. Any upstream update must rerun the patch and enumerate all socket constructors/callers again.

**E. Required next implementation and test gates**

Before claiming production socket protection for the official engine:
1. Add an explicit owner that installs both socket-protection and DNS callbacks before the first Cedar/Mayaqua worker can resolve or create a socket.
2. Make callback ownership part of the same native-session lifetime owner that stops and joins all workers; clear callbacks only after worker shutdown is proven.
3. Wire the owner to the production service only when the official engine is actually selected, without altering the current production backend as an accidental side effect.
4. Test initial control TCP, additional TCP channels, UDP acceleration, NAT-T, IPv4 and IPv6, DNS, callback failure, selected-Network loss, and teardown while callbacks are in flight.
5. Add assertions/diagnostics that identify socket family/type/local-port class and callback outcome without logging credentials or sensitive packet data.
6. Verify all socket-producing paths in the pinned source and all enabled Android build features, not only the four patched constructors.

**Decision:** keep this as an isolated, fail-closed official-core integration primitive. Do not mark the official engine production-ready or claim complete socket coverage until the production owner/wiring and full call-site audit are implemented and tested.

Source references:
- [VpnM socket patch](https://github.com/morteza-taheri/VpnM/blob/feature/softether-native-engine/SoftEtherEngine/patches/apply_android_socket_protector.py)
- [C callback gate](https://github.com/morteza-taheri/VpnM/blob/feature/softether-native-engine/SoftEtherEngine/android/vpnm_socket_protector.c)
- [JNI adapter and lifecycle contract](https://github.com/morteza-taheri/VpnM/blob/feature/softether-native-engine/SoftEtherEngine/android/vpnm_socket_protector_jni.c)
- [Kotlin isolated adapter](https://github.com/morteza-taheri/VpnM/blob/feature/softether-native-engine/SoftEtherEngine/android/kotlin/OfficialSoftEtherSocketProtector.kt)
- [Production service callback](https://github.com/morteza-taheri/VpnM/blob/feature/softether-native-engine/SoftEtherClient/src/main/java/vn/unlimit/softether/SoftEtherVpnService.kt)
- [Production client per-handle protector](https://github.com/morteza-taheri/VpnM/blob/feature/softether-native-engine/SoftEtherClient/src/main/java/vn/unlimit/softether/client/SoftEtherClient.kt)


### 25.23 MTU, packet sizing, and the L3 TUN boundary

This audit is pinned to SoftEther upstream commit 5be682bda753b65a24b9ee87edf336a105a9a87a. It distinguishes the Android TUN MTU from native read-buffer size, SoftEther's Ethernet-oriented packet model, and the separate UDP-acceleration packet budget.

**A. Android TUN bridge does not define the interface MTU**

In src/Cedar/VLanAndroid.h, ANDROID_TUN_READ_BUF is 2048 bytes. In VLanAndroid.c the pump reads at most that many bytes per read() into a temporary buffer and dispatches IPv4 packets to IPCSendIPv4() and IPv6 packets to IPCIPv6Send(). This is a read-buffer limit, not a call to set the Android interface MTU and not evidence that the tunnel MTU is 2048.

The reverse direction obtains IP blocks from IPCRecvIPv4()/IPCIPv6Recv() and writes them to the TUN descriptor. A partial write is retained with an offset and resumed; EAGAIN/EWOULDBLOCK pauses that block rather than discarding it. This is flow-control behavior, not IP fragmentation or MTU negotiation.

The bridge has fairness limits (128 packets or 128 KiB per outbound drain batch) so an outbound TUN burst does not indefinitely starve hub-to-device processing. Those are scheduling budgets, not packet-size limits.

**B. Android Builder MTU and core packet handling are separate responsibilities**

The isolated OfficialSoftEtherTestVpnService reads an MTU extra, validates 576..9000, and applies it with VpnService.Builder.setMtu(mtu). It then adds negotiated IPv4/IPv6 addresses and default routes. This is evidence for the test service only; it is not proof that the production VpnM service or future official-engine integration has selected a safe MTU policy.

The official VLanAndroid pump does not derive a TUN MTU from ANDROID_TUN_READ_BUF and the inspected bridge code does not perform an Android-side path-MTU negotiation. Therefore the application must choose a TUN MTU compatible with the expected underlay and ensure oversized packets are handled by the OS/IP stack and the native bridge without truncation.

**C. UDP acceleration has its own payload budget**

UdpAccelCalcMss() starts from MTU_FOR_PPPOE and subtracts the outer IP header (IPv4 or IPv6), UDP header, UDP-acceleration metadata, optional encryption IV/verification fields, and the encapsulated Ethernet/IP/TCP overhead. This is an acceleration-specific conservative calculation; it is not the Android TUN MTU and should not be copied as a universal interface MTU.

Connection.c calculates UdpAccelMss lazily after UDP acceleration is in use. UDP receive blocks are also rejected if they exceed MAX_PACKET_SIZE. The code therefore has separate constraints for the outer UDP datagram and the inner packet/data path.

The UDP acceleration packet budget should be evaluated separately for IPv4 and IPv6 outer transport, encrypted and plaintext modes where supported, and the actual negotiated protocol version. Do not infer the effective MTU solely from the default constant or from one test result.

**D. MSS and fragmentation findings**

The inspected Android bridge routes complete IP packets into the IPC L3 machinery. The audited call sites do not show an Android TUN-specific TCP MSS clamp, nor do they show a general-purpose fragmentation/reassembly layer in VLanAndroid.c. That is not proof that the full IP stack never fragments: fragmentation/PMTU behavior may be performed by Android's IP stack, the remote hub/router, or other core code. A full claim requires tracing the complete IPC IPv4/IPv6 paths and observing packet behavior.

The UDP MSS calculation is an explicit overhead budget for the acceleration encapsulation. It must not be confused with clamping TCP MSS in inner client traffic. No evidence in this audit establishes a universal inner TCP MSS clamp for the Android TUN path.

**E. Required validation before selecting a production MTU**

1. Trace IPv4 and IPv6 packet-size validation in IPCSendIPv4()/IPCIPv6Send() and their receive paths, including oversized and malformed packet handling.
2. Inspect Android VpnService MTU policy in the production service and the planned official-engine owner; keep the two paths distinct until integrated.
3. Test several MTU candidates over Wi-Fi and cellular, with TCP, UDP, DNS, IPv4, and IPv6; include large downloads/uploads and PMTU-sensitive traffic.
4. Capture whether IPv4 fragmentation, IPv6 Packet Too Big, and TCP retransmission/black-hole symptoms occur. Do not assume IPv6 routers fragment packets in transit.
5. Exercise UDP acceleration separately from TCP-only mode and compare packet loss, throughput, latency, CPU, and battery.
6. Ensure the TUN pump handles a packet larger than its current temporary read buffer safely. If Android can deliver such packets under a selected MTU, a single 2048-byte read buffer is insufficient unless the OS guarantees segmentation or the bridge explicitly supports a multi-read packet framing model. Verify the actual TUN read semantics before changing this buffer.
7. Do not tune MTU upward based only on throughput; a value that works on Wi-Fi may black-hole packets on cellular or encapsulated paths.

**Decision:** keep MTU as an explicit Android service configuration and treat UDP acceleration's MSS budget as an independent transport calculation. The 2048-byte TUN buffer is not an MTU. No production MTU change is justified by source inspection alone; physical multi-network tests and packet-level evidence are required.

Source references:
- [Pinned upstream VLanAndroid.h](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/VLanAndroid.h)
- [Pinned upstream VLanAndroid.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/VLanAndroid.c)
- [Pinned upstream IPC.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/IPC.c)
- [Pinned upstream UdpAccel.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/UdpAccel.c)
- [Pinned upstream Connection.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Connection.c)
- [Isolated Android test service](https://github.com/morteza-taheri/VpnM/blob/feature/softether-native-engine/SoftEtherEngine/android/kotlin/OfficialSoftEtherTestVpnService.kt)


### 25.24 Transport tuning dependencies: TCP channels, UDP acceleration, QoS, compression, and crypto build

This section is pinned to upstream commit 5be682bda753b65a24b9ee87edf336a105a9a87a. It records source facts that affect performance tuning and explicitly separates verified behavior from settings that still need measurement.

**A. TCP channel count is a policy and resource trade-off**

- Session.c initializes the session's MaxConnection from the client option and uses it when deciding whether to create additional TCP connections. The reconnect/maintenance path also compares the current connection count against MaxConnection.
- The server-side protocol path bounds the negotiated maximum using policy and client limits, clamps it to MAX_TCP_CONNECTION, and enforces a lower bound. Half-connection mode has a separate minimum rule. A client-side requested value therefore does not guarantee that many active channels.
- Connection.c divides MAX_SEND_SOCKET_QUEUE_SIZE by MaxConnection when calculating a per-channel send quota. Raising the channel count can therefore change queue allocation/fairness as well as socket count; it is not a free throughput multiplier.
- Session.c also has an explicit path that forces MaxConnection to 1 when DisableQoS is selected. This is a material interaction: channel-count tuning must be tested with the actual QoS mode, not in isolation.

**Tuning implication:** do not raise MaxConnection by default. Measure one channel versus the supported multi-channel configuration under high-latency, low-latency, lossy, and bandwidth-limited links. Record aggregate throughput, per-flow throughput, latency, CPU, memory, reconnect behavior, and fairness. Verify the negotiated count from runtime diagnostics rather than assuming the requested value was accepted.

**B. UDP acceleration is readiness-gated and can become session-fatal**

- Connection.c sends eligible data over UDP acceleration only when UdpAccelIsSendReady() reports readiness; otherwise the TCP path remains available for the relevant send branch.
- UdpAccel.c sets FatalError on selected socket/send failures. Session.c checks the UDP accelerator FatalError state and treats it as a session-level failure condition in the audited path. Therefore UDP acceleration failure must not be described as universally isolated to the accelerator or guaranteed to fall back harmlessly to TCP.
- UdpAccelCalcMss() is a separate encapsulation budget (documented in 25.23). It is not the Android TUN MTU or a general inner TCP MSS clamp.

**Tuning implication:** benchmark TCP-only and UDP-accelerated modes separately, and include UDP-not-ready, NAT rebinding, packet loss, socket error, and underlay transition cases. Capture whether the session stays alive, redials, or fails. Do not equate an enabled UDP setting with an active/ready UDP data path.

**C. QoS and compression affect different dimensions**

- Session.c classifies selected high-priority packets for QoS and marks packet blocks with PriorityQoS. The send path applies QoS behavior to TCP connections when QoS is enabled.
- Session.c reports compression rate in session diagnostics, and Connection.c contains a compression stage in the data path. The existence of compression does not establish that it improves throughput for all traffic.
- Compression can consume CPU and may provide little benefit for already-compressed or encrypted application payloads. Its net effect must be measured on representative traffic rather than assumed.

**Tuning implication:** measure QoS enabled/disabled with latency-sensitive and bulk traffic; measure compression enabled/disabled with compressible and incompressible payloads. Track CPU utilization and battery alongside throughput. Preserve QoS semantics where latency/fairness matters; do not optimize only peak bulk throughput.

**D. OpenSSL is a build dependency; TLS protocol policy needs separate tracing**

- Pinned src/Mayaqua/CMakeLists.txt requires OpenSSL when OpenSSL targets are not already available and links Mayaqua against OpenSSL::Crypto and OpenSSL::SSL.
- The same CMake file contains conditional logic for OpenSSL 3.x and optional OQS-provider/post-quantum support. That build-time feature logic does not prove that a given Android artifact includes OQS, nor that a TLS connection negotiates a post-quantum key exchange.
- Encrypt.c includes OpenSSL SSL/crypto headers and implements cryptographic primitives and certificate-related operations. This alone does not establish the exact TLS minimum/maximum version or cipher-suite list used by the client connection.
- Cedar's server-side CEDAR structure has a CipherList and a default server cipher-list assignment. That server configuration must not be mistaken for proof of the client's TLS cipher policy.

**Tuning/security implication:** do not weaken TLS or select a cipher solely for a speed claim. Before documenting supported TLS versions or cipher suites for Android, trace the exact client SSL context creation, protocol bounds, cipher configuration, SNI and hostname verification, and the OpenSSL build actually packaged in the Android artifact. Benchmark handshake time and steady-state data encryption separately.

**E. Authentication capabilities must be distinguished by direction and role**

- Cedar.h defines server-side user authentication types including anonymous, password, user certificate, and root-certificate authentication. It separately defines client authentication modes including anonymous, password, plain password, certificate, secure device, and OpenSSL engine.
- Account.c copies and frees server user authentication data according to the selected server-side type. Protocol.c serializes client authentication types and handles client certificate/password branches. The existence of a constant does not guarantee every server supports that type or that the isolated Android account mapper implements it.
- The Android POC's current explicit Anonymous and Password paths are documented in the TLS policy file. Certificate-based client authentication remains a separate integration item until the Android credential/key lifecycle and server interoperability are verified.

**Tuning implication:** authentication mode is primarily a compatibility/security and connection-establishment concern, not a bulk data throughput knob. Do not claim certificate-auth support from the upstream enum alone.

**F. Parameter matrix required for controlled performance experiments**

| Parameter | Source-grounded dependency | Measurement required |
|---|---|---|
| Android TUN MTU | Android Builder policy; independent of 2048-byte read buffer | TCP/UDP/DNS, IPv4/IPv6, Wi-Fi/cellular, PMTU and loss |
| TUN read buffer | Native read() buffer capacity, not interface MTU | Verify full packet delivery for every selected MTU |
| UDP acceleration MSS | Outer IP/UDP + acceleration + inner encapsulation overhead | IPv4/IPv6 outer path, encryption mode, actual negotiated readiness |
| MaxConnection | Client request, server policy clamp, queue quota, QoS interaction | Negotiated channels, throughput, fairness, CPU, memory, recovery |
| QoS | Priority marking and TCP send behavior | Interactive latency under bulk load and packet loss |
| Compression | Data-path CPU/byte trade-off | Compressible vs incompressible data, CPU, battery, throughput |
| TLS policy | OpenSSL build and exact SSL context configuration | TLS version/cipher, certificate validation, handshake time, CPU |
| Authentication | Client/server role-specific auth types | Interoperability and setup latency; no assumed throughput gain |

**Decision:** retain conservative, secure defaults until the exact Android build and real network behavior are measured. Expose a tuning control only when its semantics, bounds, compatibility, diagnostics, and rollback behavior are clear. Never use one peak-throughput result to justify a global default.

Source references:
- [Pinned upstream Mayaqua CMakeLists.txt](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Mayaqua/CMakeLists.txt)
- [Pinned upstream Encrypt.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Mayaqua/Encrypt.c)
- [Pinned upstream Cedar.h](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Cedar.h)
- [Pinned upstream Session.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Session.c)
- [Pinned upstream Connection.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Connection.c)
- [Pinned upstream Protocol.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Protocol.c)
- [Pinned upstream UdpAccel.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/UdpAccel.c)
- [Android TLS security policy](https://github.com/morteza-taheri/VpnM/blob/feature/softether-native-engine/SoftEtherEngine/TLS_SECURITY_POLICY.md)


### 25.25 TLS negotiation policy, identity verification, and key-log audit

Pinned upstream: 5be682bda753b65a24b9ee87edf336a105a9a87a. Primary source: src/Mayaqua/Network.c and src/Mayaqua/Network.h.

**A. The client does not set an explicit TLS min/max in the inspected path**

- NewSSLCtx() creates an SSL_CTX with SSLv23_method(), then selects SSLv23_client_method() for client mode. In modern OpenSSL these compatibility names select a version-negotiating method; the name does not mean SSLv2/SSLv3 is enabled.
- NewSSLCtx() explicitly disables SSLv3 when the corresponding OpenSSL option exists. The inspected client path does not call SSL_CTX_set_min_proto_version(), SSL_CTX_set_max_proto_version(), or set protocol-disable options for TLS 1.0/1.1/1.2. The per-version Tls_Disable flags in StartSSLEx3() are applied only in server mode.
- Consequently, this pinned code path does not establish a fixed client TLS minimum or maximum. Effective protocol availability depends on the OpenSSL version/build defaults and security policy. Do not claim TLS 1.2 minimum or TLS 1.3 only without inspecting the exact Android OpenSSL build and observing a handshake.
- TIMEOUT_SSL_CONNECT is 15 seconds when no explicit SSL timeout is supplied. This is a handshake timeout, not a steady-state throughput control.

**B. Cipher configuration is conditional and has a TLS 1.3 distinction**

- Network.h defines DEFAULT_CIPHER_LIST as ECDHE+AESGCM:ECDHE+CHACHA20:DHE+AESGCM:DHE+CHACHA20:ECDHE+AES256:DHE+AES256:RSA+AES.
- StartSSLEx3() applies SSL_set_cipher_list() only when sock->WaitToUseCipher is non-null. If that requested list is rejected, it retries with DEFAULT_CIPHER_LIST. If WaitToUseCipher is null, this function does not explicitly apply that list.
- SSL_set_cipher_list() configures the pre-TLS-1.3 cipher list; TLS 1.3 cipher suites use a separate OpenSSL API, SSL_set_ciphersuites(), which is not called in the inspected client handshake path. Do not describe DEFAULT_CIPHER_LIST as a complete TLS 1.3 cipher policy.
- For OpenSSL 3.x, StartSSLEx3() first configures classical groups X25519:P-256:P-384:P-521, then attempts hybrid post-quantum groups X25519MLKEM768:SecP256r1MLKEM768:SecP384r1MLKEM1024: followed by classical fallbacks. If unavailable, it logs that classical groups remain in use. The Android official-runtime CMake currently forces OQS_ENABLE=OFF; native availability still depends on the packaged OpenSSL version (the CMake comment says OpenSSL >=3.5 may provide algorithms natively).
- The Android official-runtime CMake uses find_package(OpenSSL CONFIG REQUIRED), but the inspected triplet alone does not pin an OpenSSL version. The actual resolved package version and runtime artifact must be recorded before making claims about TLS 1.3 or PQ support.

**C. Client certificate trust and hostname verification are separate gates**

- Session.c creates SSL_VERIFY_OPTION for an account only when CheckServerCert is true. It sets VerifyPeer=true and VerifyHostname=true, carries AddDefaultCA and user/server certificate material, and clones Cedar's trusted CA list.
- StartSSLEx3() in client mode adds platform default trust paths only when AddDefaultCA is true (the non-Windows path uses SSL_CTX_set_default_verify_paths), adds configured CA certificates to the X509 store, enables partial-chain validation, and calls X509_VERIFY_PARAM_set1_host() when VerifyHostname and a non-empty SNI hostname are present.
- The same SNI hostname is passed to SSL_set_tlsext_host_name(). The TCP destination can be independently resolved by the VpnM Android DNS override while this DNS hostname remains the TLS identity; this preserves the intended separation of destination IP from certificate identity.
- After SSL_connect(), the code checks SSL_get_verify_result(). A saved certificate match that is currently date-valid can override a verification error; this is a certificate-equality exception and must be documented/tested distinctly from CA validation. Do not call it SPKI pinning.
- Android system trust-store integration is not proven merely by SSL_CTX_set_default_verify_paths(); the actual OpenSSL build and Android CA path configuration must be tested. The isolated POC's explicit DER CA injection is a separate, controlled trust path.

**D. Security-sensitive TLS key logging requires an explicit release audit**

- NewSSLCtx() unconditionally registers keylog_cb_func using SSL_CTX_set_keylog_callback().
- keylog_cb_func() passes the OpenSSL key-log line to Debug(). These lines can contain TLS traffic secrets sufficient for decryption when combined with a packet capture.
- Whether those values reach user-accessible logs depends on the Debug implementation, build flags, and runtime logging configuration. Nevertheless, registration is unconditional in this source path and is a security-sensitive diagnostic surface.
- Before any production integration, prove that release builds cannot emit TLS key material to logcat, files, crash reports, or exported diagnostics. Prefer compiling the callback out of release builds or making it an explicit developer-only build option; do not rely solely on obscurity or log filtering. Add a regression test that verifies no key-log callback output is possible in the production configuration.

**E. Performance policy: separate handshake from data-plane tuning**

- Cipher/group selection and certificate verification primarily affect handshake CPU, compatibility, and setup latency; they should not be casually changed to tune bulk throughput.
- Measure handshake duration and negotiated TLS version/cipher/group (where exposed) separately from steady-state tunnel throughput, packet latency, CPU, and battery.
- Keep secure certificate and hostname validation enabled during performance tests. Never trade away peer authentication to improve connection speed.
- Record the actual negotiated protocol, cipher, group (where exposed), certificate verification result, and OpenSSL version in sanitized diagnostics. Never record secrets, private keys, passwords, or TLS key-log lines.

**Required next checks**
1. Identify and pin the exact OpenSSL package version used by each Android ABI/API build; inspect the final shared-library dependencies and compile-time version macros.
2. Trace the Android client account CFG and ensure CheckServerCert=true remains the default in every real/TUN path.
3. Add a native/source-contract test for TLS key-log callback exclusion from release builds.
4. Add interoperability tests for TLS 1.2 and TLS 1.3 where the chosen OpenSSL build supports them; record actual negotiated values rather than inferring them from source.
5. Test hostname mismatch, untrusted chain, custom CA, saved-certificate behavior, and destination-IP override independently.
6. Measure handshake time and steady-state transfer separately over Wi-Fi and cellular.

Source references:
- [Pinned upstream Network.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Mayaqua/Network.c)
- [Pinned upstream Network.h](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Mayaqua/Network.h)
- [Pinned upstream Session.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Session.c)
- [VpnM Android official-runtime CMake](https://github.com/morteza-taheri/VpnM/blob/feature/softether-native-engine/SoftEtherEngine/android/official-runtime/CMakeLists.txt)
- [VpnM TLS security policy](https://github.com/morteza-taheri/VpnM/blob/feature/softether-native-engine/SoftEtherEngine/TLS_SECURITY_POLICY.md)


### 25.26 Queue limits, backpressure, and socket scheduling

Pinned upstream: 5be682bda753b65a24b9ee87edf336a105a9a87a. Primary sources: src/Cedar/Cedar.h, src/Cedar/Session.c, src/Cedar/Connection.c, and src/Mayaqua/Network.c.

**A. Cedar queue limits are explicit and build-mode dependent**

- In the normal-memory build, Cedar.h defaults MAX_SEND_SOCKET_QUEUE_SIZE to 1600*1600 bytes (2,560,000 bytes), MIN_SEND_SOCKET_QUEUE_SIZE to 1600*200 bytes (320,000 bytes), MAX_STORED_QUEUE_NUM to 1024, and MAX_BUFFERING_PACKET_SIZE to 1600*1600 bytes.
- Under USE_STRATEGY_LOW_MEMORY, the defaults are smaller: maximum send queue 1600*200 bytes (320,000 bytes), minimum send queue 1600*50 bytes (80,000 bytes), MAX_STORED_QUEUE_NUM 384, and MAX_BUFFERING_PACKET_SIZE 1600*300 bytes (480,000 bytes).
- These are defaults inside VPN_GP overrides; they are not guaranteed runtime values until the actual Android build configuration and global parameter values are checked.
- MAX_SEND_SOCKET_QUEUE_NUM defaults to 128 packet/queue items per processing pass.

**B. Queue overflow is loss/backpressure behavior, not unlimited buffering**

- Session.c checks CurrentSendQueueSize against MAX_BUFFERING_PACKET_SIZE before buffering packets obtained from the packet adapter. Once the limit is exceeded, newly obtained packets are freed rather than queued.
- Connection.c computes a per-socket FIFO quota as max(MAX_SEND_SOCKET_QUEUE_SIZE / MaxConnection, MIN_SEND_SOCKET_QUEUE_SIZE). When the selected socket FIFO has reached that quota, it drains and frees the queued blocks from the corresponding send queue instead of allowing unbounded growth.
- Therefore raising MaxConnection can reduce the per-channel quota until the minimum quota floor applies. This creates a direct interaction between channel count, burst tolerance, memory use, and packet drops.
- Queue depth and dropped packet counters should be measured during load tests. A high throughput result accompanied by queue drops or high latency is not a healthy tuning result.

**C. UDP sizing and TCP_NODELAY observations**

- Cedar.h describes UDP_BUF_SIZE as 32 KiB and labels it the target UDP packet size. This is a core buffer/target constant, not an Android TUN MTU and not proof that one 32 KiB UDP datagram is emitted on the underlay.
- Network.c sets TCP_NODELAY on accepted IPv4 and IPv6 TCP sockets in the server accept path. This observation alone does not establish the option on every outbound Android client socket. Verify the client socket creation path before claiming Nagle is disabled for the Android native client.
- Avoid changing TCP_NODELAY or OS socket buffer sizes globally without measuring latency, packetization, throughput, and battery on the actual client path.

**D. Android tuning and instrumentation requirements**

1. Record compile-time USE_STRATEGY_LOW_MEMORY and all VPN_GP queue overrides in the Android build provenance.
2. Expose sanitized metrics for queue high-water marks, packet drops due to buffer/quota limits, active TCP channel count, and UDP readiness.
3. Stress with bursty traffic, long RTT, packet loss, and competing interactive flows; capture latency percentiles as well as throughput.
4. Test single and multiple TCP channels because the per-socket queue quota depends on MaxConnection.
5. Keep queue changes independent from MTU changes so a performance regression can be attributed to one variable.
6. Do not increase queue limits merely to hide congestion: larger queues can increase bufferbloat and memory pressure without increasing bottleneck capacity.

**Decision:** treat queue sizes as bounded flow-control policy, not simple speed knobs. Preserve bounded memory and fairness; tune only from measured queue occupancy, packet loss, latency, and resource data.

Source references:
- [Pinned upstream Cedar.h](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Cedar.h)
- [Pinned upstream Session.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Session.c)
- [Pinned upstream Connection.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Connection.c)
- [Pinned upstream Network.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Mayaqua/Network.c)
