# Official SoftEther Android Source Architecture Audit

**Status:** source-level research; not a runtime acceptance report  
**Audited upstream repository:** `SoftEtherVPN/SoftEtherVPN`  
**Pinned upstream revision:** `5be682bda753b65a24b9ee87edf336a105a9a87a`  
**VpnM branch:** `feature/softether-native-engine`  
**Scope:** determine how much Android client functionality already exists in official upstream and identify the remaining architecture, lifecycle, security, and API-compatibility questions before expanding the VpnM engine.

## 1. Executive conclusion

The premise that VpnM must port the desktop SoftEther client core to Android from scratch is incorrect for this upstream revision. The pinned official source already contains:

- `BUILD_ANDROID.md`, an Android client architecture/build guide.
- A complete Gradle Android sample under `SoftEtherVPN-Android/`.
- An Android JNI bridge (`se_jni.c`) that initializes Mayaqua/Cedar, loads account CFG, creates a `VLanAndroid` adapter, creates a Cedar client session through `NewClientSessionEx`, and exposes status/configuration/disconnect operations.
- An Android-specific virtual-LAN bridge (`src/Cedar/VLanAndroid.c/.h`) that connects the Cedar packet adapter to Android's TUN file descriptor through IPC and in-process tubes.

Therefore, the correct strategy is **audit and adapt the official Android path first**, not independently recreate a second Android transport/packet bridge. VpnM-specific work should be limited to explicit integration requirements (VpnService socket protection/underlay binding, lifecycle hardening, configuration/security policy, product UI and API-level compatibility) and must preserve upstream behavior unless a demonstrated defect requires a narrow patch.

This is still not enough information to declare the engine production-ready. The source review exposed several high-priority items that require more analysis and runtime evidence, especially lifecycle admission, bridge/session teardown ordering, socket callback coverage, certificate verification defaults, and API 29 validation.

## 2. Pinned upstream evidence

All source links below are pinned to the same commit, not floating `master` links.

| Source | Pinned file | Blob SHA |
|---|---|---|
| Android architecture/build guide | [BUILD_ANDROID.md](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/BUILD_ANDROID.md) | `1e4caaa675de52aa233e669e322cf19930d28884` |
| Android JNI bridge | [se_jni.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/SoftEtherVPN-Android/app/src/main/cpp/se_jni.c) | `8495e08469c4adc147f022b85372fcd8a8b88ca0` |
| Android Gradle configuration | [app/build.gradle.kts](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/SoftEtherVPN-Android/app/build.gradle.kts) | `6aeffd657c00927885de1c12dbdf7d0ce1c77229` |
| Android CMake entry point | [SoftEtherVPN-Android/CMakeLists.txt](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/SoftEtherVPN-Android/CMakeLists.txt) | `c2e57f1ca49cc76b987cb8360bfb73db42957701` |
| Android virtual adapter | [VLanAndroid.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/VLanAndroid.c) | `15394f08e3e1d30abc1cd2e35d579b9472b674ae` |
| Android virtual adapter API | [VLanAndroid.h](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/VLanAndroid.h) | `b6fc31e5eccbbee4482f4bef9638cec5906d8f45` |
| Session implementation | [Session.c](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/Session.c) | `e0bb58a6e0d4029c46d9cb4f5ffcd5f43224e7b9` |
| Cedar build definition | [src/Cedar/CMakeLists.txt](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/CMakeLists.txt) | `0c91c4837af91adda9f7e5aa5502b7ce6e4210c4` |
| Mayaqua build definition | [src/Mayaqua/CMakeLists.txt](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Mayaqua/CMakeLists.txt) | `e9a50290c77ee8bb38ff31153a92cd188f90b552` |

The official README describes this repository as Developer Edition and explicitly distinguishes it from Stable Edition. The pin must remain explicit in every audit/build record; do not silently substitute Stable or a later Developer Edition revision.

## 3. Official Android architecture

The upstream guide describes this path:

```text
Android UI
  -> VpnEngine : VpnService
      -> Builder.establish() / TUN fd
          -> SeNative JNI (se_jni.c)
              -> InitMayaqua()
              -> InitCedar()
              -> NewCedar()
              -> VLanAndroidNew()
              -> NewClientSessionEx()
              -> VLanAndroidStart()
                  -> TUN pump + IPC
```

The packet/data path is not a raw file-descriptor tunnel directly inside Cedar:

1. `VLanAndroidNew()` creates a `VLAN_ANDROID` object and chooses/accepts the inner MAC.
2. It creates a pair of Mayaqua `TUBE` objects.
3. It wraps those tubes in `NewInProcSocket()`.
4. It creates an `IPC` object using `NewIPCBySock()`.
5. `VLanAndroidGetPacketAdapter()` creates a Cedar `PACKET_ADAPTER` whose callbacks refer to the adapter.
6. `NewClientSessionEx()` starts the Cedar client session.
7. `VLanAndroidStart()` starts the Android bridge pump. The bridge translates between IP packets on the Android TUN descriptor and Cedar's IPC/L2 packet path. The source contains DHCPv4, ARP, IPv6 ND/RA, SLAAC and related interface configuration logic.

This distinction matters: `SOCK_INPROC`/TUBE traffic is an internal packet-adapter transport, not an outbound kernel TCP socket. It must not be counted as an underlay socket or sent through the Android socket-protection callback.

## 4. Native runtime and session ownership

### 4.1 Runtime initialization

The official Android JNI uses the lightweight core path:

- `InitMayaqua(...)`
- `InitCedar()`
- `NewCedar(NULL, NULL)`

It does **not** create the full desktop `CLIENT` via `CiNewClient()`. This avoids desktop client-manager behavior such as its configuration manager, keepalive/saver/RPC services and desktop-oriented lifecycle. The Android bridge owns account/profile configuration and session orchestration.

The runtime is process-global in the sample: one static `CEDAR *cedar`, one global adapter pointer `g_v`, and one global mutex `g_lock`. This is a single-active-session architecture, not a multi-session engine.

### 4.2 Profile and session construction

The JNI bridge parses standard SoftEther account CFG through its CFG helper and the core account reader. It copies `CLIENT_OPTION` and `CLIENT_AUTH` from the parsed account, applies Android-owned virtual adapter settings, and creates the packet adapter/session using:

`NewClientSessionEx(cedar, &option, &auth, VLanAndroidGetPacketAdapter(v), acc)`

The official bridge sets `option.NumRetry = 0` because its Kotlin worker owns retry policy. This is an important boundary: the Cedar session performs one attempt while the Android worker decides whether/when to create a new session. VpnM must not accidentally enable both retry controllers.

The session clones authentication data and certificates in `NewClientSessionEx`, but retains an account pointer for account-specific behavior. The official JNI explicitly tracks an additional session reference. In the pinned source, `ClientThread` takes its own reference and, when `s->Account != NULL`, releases the account-owned session reference and then its thread reference at exit. The JNI's extra reference is then released by disconnect. This reference arithmetic is subtle and must be preserved exactly; do not remove the extra `AddRef(s->ref)` based on a superficial reading.

### 4.3 Packet adapter ownership

The Android packet adapter stores `VLAN_ANDROID *v` in `PACKET_ADAPTER.Param`. The `VLanAndroidPaFree(SESSION *s)` callback is currently empty, while `FreePacketAdapter()` only frees the packet-adapter wrapper. Thus, the session's packet-adapter wrapper and the `VLAN_ANDROID` object have distinct owners/lifetimes. Any VpnM wrapper must preserve this separation and must not free the adapter object from the packet-adapter callback unless the ownership contract is deliberately changed and proven.

## 5. Android API/build compatibility

The pinned official Android Gradle module declares:

- `minSdk = 29`
- `targetSdk = 35`
- `compileSdk = 36`
- NDK `30.0.16248370`
- CMake `4.1.2`
- Java source/target 17
- default ABI `arm64-v8a` (triplet `arm64-android`)

The official CMake entry point contains an explicit standalone example with `-DANDROID_PLATFORM=android-29`. Therefore API 29 is not an unsupported guess: the upstream Android project is configured with API 29 as its minimum native platform target.

The Android build compiles the root SoftEther source as a subproject and links the JNI shim against Cedar, Mayaqua and Android system libraries. The Cedar CMake file avoids Curses/readline on Android and uses the Android-compatible libsodium package path. Mayaqua links Android `log`, Threads, OpenSSL and zlib; the upstream Android CMake disables OQS provider and CPU feature probing for this build.

Important: API 29 compile compatibility does not prove runtime compatibility on every Android 10+ device or vendor ROM. VpnM still needs API 29/33 device tests, ABI/linker inspection and runtime socket/TUN tests.

## 6. High-priority findings and risks

### A. Single-session admission is not fully enforced inside the sample

The JNI has process-global `g_v` and `g_lock`, but `nativeConnect()` performs most object/session creation before publishing `g_v = v` near the end. Two concurrent calls can both observe no published adapter and build competing sessions/adapters. The global mutex protects selected shared-state operations and getters/teardown; it is not by itself a complete connect-admission lease.

**Required VpnM rule:** serialize native initialization, connect admission, cancellation, disconnect, callback registration/clear and release through one process-wide lifecycle owner. Reserve the connect-in-progress state before creating native resources. Keep this invariant explicit and test duplicate connect calls.

### B. Official disconnect order requires a targeted lifetime proof

The pinned official JNI disconnect sequence is:

1. Hold `g_lock` and validate/clear `g_v`.
2. `VLanAndroidAbortDhcp(v)`.
3. `StopSession(v->Session)`.
4. `ReleaseSession(v->Session)`, then clear `v->Session`.
5. `CiFreeAccount(v->Account)`.
6. `VLanAndroidFree(v)`.

`StopSession()` waits for the Cedar client thread, but the Android bridge has its own pump thread and IPv6 gate thread. The adapter code contains reads of `v->Session` in the IPv6 gate, and those workers are joined by `VLanAndroidFree()`. This makes the gap between `ReleaseSession()` and `VLanAndroidFree()` a concrete potential use-after-free window: a bridge worker could still dereference the session pointer after the session reference reaches zero.

The evidence is stronger than a generic suspicion. In the pinned `VLanAndroid.c`, the main bridge worker copies `s = v->Session` at line 543 and dereferences that pointer in its wait/configuration loop (for example `s->ConnectSucceed` at line 557 and session-state checks immediately after). The IPv6 gate worker also dereferences `v->Session` at line 475. Yet the pinned JNI disconnect calls `StopSession()` and `ReleaseSession()` first (se_jni.c lines 1470–1475), and only later calls `VLanAndroidFree()` (line 1485); `VLanAndroidFree()` is the function that stops/joins the IPv6 gate and joins the main bridge worker. `StopSession()` joins the Cedar client thread, not these two Android bridge workers. Therefore a bridge worker can still hold/dereference the session pointer after `ReleaseSession()` has made the session eligible for cleanup. This is a **high-confidence use-after-free race in the upstream teardown ordering**, although a crash is timing-dependent and has not been reproduced here. The safer order is: abort DHCP; stop/join the Cedar session thread; stop/join the Android IPv6 gate and bridge pump while the SESSION is still alive; then release the SESSION; then free the ACCOUNT after all session users have stopped. The packet-adapter wrapper must remain valid until the Cedar session thread has stopped. VpnM's reordered teardown is directionally correct, but still needs a focused regression test that deliberately stalls each worker at the dereference boundary.

Required proof:
- preserve the exact source evidence: `VLanAndroid.c:475`, `VLanAndroid.c:543-565`, `se_jni.c:1470-1485`;
- prove all bridge workers are stopped before `SESSION` memory can be freed;
- prove the packet-adapter wrapper remains valid until Cedar's session thread no longer calls its callbacks;
- verify account lifetime independently;
- exercise disconnect during DHCP, RA wait, established traffic, and failed startup.

### C. The sample's default certificate policy is not acceptable as a VpnM default

The official `nativeCfgDefault()` currently writes `CheckServerCert=false`, while `NewClientSessionEx()` only creates the SSL verification options when the account requests certificate checking. The JNI also contains `nativeAddCaCert()` to import DER trust anchors from the Android trust store.

For VpnM, the secure default must remain certificate verification enabled. Keep `checkServerCert=true` for real/TUN tests and production profiles unless the user explicitly chooses a clearly warned insecure override. Test system CA, user CA, pinned certificate, hostname mismatch, expired certificate and invalid chain. A successful TLS handshake alone is not evidence that the peer was authenticated.

### D. Retry ownership must be singular

The official Android shim sets `NumRetry=0` and delegates retry scheduling to Kotlin. Cedar's normal `ClientThread` otherwise has its own retry loop. VpnM must choose one owner. For the current Android service design, the outer lifecycle worker should own retries and Cedar should make one attempt per native session. Test cancellation during DNS, TCP connect, TLS handshake, authentication and packet-adapter configuration.

### E. Underlay binding is a VpnM-specific extension, not part of the stock Android sample

The official JNI sample's ordinary TCP/UDP paths use Mayaqua/Cedar networking. The stock Android sample does not provide VpnM's selected-`Network` protect/bind policy. VpnM must patch the narrow outbound socket creation points and verify them against the pinned source inventory. The previous socket callback audit remains relevant, but it should be viewed as an extension layered over the official Android path, not as the whole Android port.

The callback inventory must continue to distinguish:
- outbound kernel TCP/UDP sockets (must be protected/bound according to policy);
- kernel loopback sockets such as `NewTcpPair()` (still need device verification);
- in-process TUBE/`SOCK_INPROC` channels (must not be treated as underlay sockets);
- listeners, raw sockets and platform-specific helper sockets (separate policy and inventory).

### F. Native default/config parsing and certificate trust need independent tests

The official Android bridge reads account CFG with core CFG functions and stores Android-only fields in a separate `AndroidOptions` folder. This is preferable to a lossy custom parser. VpnM should preserve unknown account fields across import/export and test all authentication modes supported by the client: anonymous, password, plain password where intentionally supported, certificate and any other modes exposed by the profile format.

## 7. Questions that remain unanswered

The following are blockers to a complete architecture decision:

1. **Runtime initialization idempotence:** What are the exact counter/refcount contracts of `InitMayaqua`, `InitCedar`, `FreeCedar`, and `FreeMayaqua`? What happens when JNI init/release overlaps with a failed or active session?
2. **Session/adapter teardown:** Can every `VLAN_ANDROID` worker be proven quiescent before freeing `SESSION`, `PACKET_ADAPTER`, `IPC`, tubes or the TUN fd? Which fields are shared without locks/atomics?
3. **Connect admission:** What is the correct state machine for INIT, CONNECTING, ACTIVE, STOPPING, RELEASED? How are two concurrent connect requests and cancellation-before-publication handled?
4. **Network changes:** Does the selected Android `Network` stay stable across DNS resolution, TCP Happy Eyeballs, NAT-T, RUDP and additional connections? Does every newly created FD pass through the callback exactly once or through documented retry semantics?
5. **Transport matrix:** Which client modes use TCP, SSL, UDP acceleration, RUDP, NAT-T and additional connections under each proxy/connection option? What is the real impact of disabling half connections or limiting MaxConnection?
6. **TUN/MTU/packet sizing:** How do Cedar's MTU, MSS, packet fragmentation, compression, encryption, RUDP payload sizing and Android Builder MTU interact? There is not yet a measured MTU/throughput/latency study on Android.
7. **IPv4/IPv6 completeness:** Are DHCP renewal, classless routes, DNS, RA prefix flags, SLAAC, IPv6 router MAC resolution and partial IPv6 advertisements correct across multiple real SoftEther servers?
8. **API 29 runtime behavior:** The build declares minSdk 29, but the VpnM fork's actual NDK/API level, JNI dependencies, TLS provider, linker output and vendor-device behavior still need direct proof.
9. **Memory/thread safety:** Which volatile fields are accessed cross-thread? Which are protected by Mayaqua locks/events, which rely on single-writer rules, and which require C11 atomics? Run TSAN/ASAN where possible and native stress tests on a host build.
10. **Failure semantics:** What should happen if a worker fails to stop, callback drain fails, socket protect/bind fails, or the TUN fd closes unexpectedly? The engine must fail closed and retain resources rather than freeing memory still reachable by a worker.

## 8. Proposed next research sequence

Do not expand feature scope until these stages have evidence.

### Stage 1 — Official Android call graph and ownership map
- Trace every JNI entry point and every callback into Cedar/Mayaqua.
- Build a resource graph for `CEDAR`, `SESSION`, `ACCOUNT`, `PACKET_ADAPTER`, `VLAN_ANDROID`, `IPC`, `SOCK`, `TUBE`, threads and the TUN fd.
- Annotate creator, owner, borrowed references, stop signal, join point and final free point.
- Compare the exact upstream JNI teardown with VpnM's teardown patch and explain every ordering difference.

### Stage 2 — Protocol and transport path inventory
- Trace initial TCP/TLS handshake, server certificate validation, authentication exchange and session key setup.
- Trace the steady-state data plane, encryption/compression, packet adapter, TCP multiplexing, UDP acceleration, RUDP, NAT-T and additional connections.
- Document all timeout, retry, cancellation and fallback paths with their owner and units.

### Stage 3 — Android network integration
- Re-run the socket-creation inventory against the exact upstream pin.
- Prove callback placement before bind/connect/send for each outbound socket family.
- Test loopback and in-process channel behavior separately.
- Test Wi-Fi/cellular switching with simultaneous networks and FD identity/callback-generation instrumentation.

### Stage 4 — Android IP and performance behavior
- Audit DHCPv4/renewal, option 121 routes, IPv6 RS/RA/SLAAC, DNS, MTU/MSS and packet buffer sizes.
- Add a repeatable physical test matrix for API 29 and API 33+, arm64.
- Measure throughput, latency, CPU, memory, packet loss, reconnect time and battery impact across MTU/connection/UDP acceleration settings.

### Stage 5 — Acceptance gates
- Static source-contract tests are necessary but insufficient.
- Require native build, instrumentation, repeated lifecycle stress, real TUN traffic, certificate-negative tests, network-switch tests and physical-device logs.
- Do not merge to `main` until the evidence is reproducible and the branch divergence is reconciled deliberately.

## 9. Current decision

1. Keep the official upstream pin fixed for this audit.
2. Treat the upstream Android project as the architectural baseline.
3. Keep VpnM's process-wide single-session admission and callback-drain invariants.
4. Re-open the exact disconnect ordering as a high-priority proof item; the official order exposes a possible bridge-worker/session lifetime race.
5. Keep certificate verification enabled by default in VpnM.
6. Do not add loopback bypasses, alter UDP fallback policy, or tune MTU/connection counts based only on assumptions.
7. Keep this work on `feature/softether-native-engine`; do not merge to `main` at this stage.

## 10. Verification limits

This document records a source review of the pinned upstream tree. It does **not** claim:
- that the full official Android sample was built in this session;
- that the VpnM CI workflow completed;
- that the native JNI lifecycle was stress-tested;
- that API 29 physical-device behavior passed;
- that the teardown race candidate is a confirmed crash.

The next change should be driven by the ownership/call-graph proof, followed by targeted tests—not by adding more JNI surface area.
