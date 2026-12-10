# Official SoftEther Android Client — Technical Audit

**Audit status:** Initial source-level audit completed; device validation and full dependency/license inventory remain open.  
**Audited on:** 2026-12-09  
**VpnM branch:** `feature/softether-native-engine`  
**VpnM baseline:** `main` at `9e45ac64f53cbaf821ddb38c71da99635b85c8b2`  
**Candidate upstream:** [SoftEtherVPN/SoftEtherVPN](https://github.com/SoftEtherVPN/SoftEtherVPN)  
**Pinned source snapshot:** `5be682bda753b65a24b9ee87edf336a105a9a87a` (master, 2026-12-07; project version string 5.02)

## 1. Executive findings

The official Developer Edition repository contains a real Android client and an Android-specific packet adapter integrated into the official Cedar/Mayaqua core. This is materially better than adopting a third-party protocol reimplementation.

The Android sample is **not a drop-in module for VpnM**:
- It owns its own `VpnService`, foreground notification, reconnect loop, TUN builder, profile/UI layer, and native singleton.
- Its native `VLanAndroid` adapter is useful and is compiled into the official Cedar core for Android.
- The sample's default account configuration disables server-certificate verification.
- The sample defines a Kotlin `protectAndBindSocket(fd)` helper that calls `VpnService.protect()` and binds to the selected Android network, but the reviewed JNI bridge has no registration/invocation path connecting Mayaqua-created sockets to that helper. The Mayaqua socket layer creates sockets directly, so VpnM must add a real fail-closed hook before bind/connect/send.
- Its Android sample currently targets API 29 minimum, while VpnM's declared minimum is API 24. Compatibility must be established rather than assumed.

**Recommendation:** Use the pinned official Developer Edition core and its `VLanAndroid` adapter as the first integration candidate. Reuse VpnM's existing SoftEther service and TUN ownership; do not import the sample's `VpnEngine` service or its UI/reconnect manager. Before treating this candidate as production-ready, compare it against the Stable 4.44 code line and validate VPNGate/server compatibility, API 24 support, certificate policy, and every outbound socket path.

## 2. Which official repository is the Android source in?

Two official repositories must not be conflated:

| Repository | Snapshot inspected | Android adapter | Meaning |
|---|---|---|---|
| `SoftEtherVPN/SoftEtherVPN` | master `5be682b...`, version 5.02 | Yes: `SoftEtherVPN-Android/` and `src/Cedar/VLanAndroid.c/.h` | Developer Edition; contains the current Android implementation |
| `SoftEtherVPN/SoftEtherVPN_Stable` | `ed17437...`, v4.44-9807-rtm (2025-04-16) | No Android paths or `VLanAndroid` in the inspected tree | Stable release line; does not contain the Android adapter |

The Android sample is therefore tied to the Developer Edition repository at the audited snapshot. We should not silently describe it as the Stable 4.44 client.

The candidate commit is pinned, not a floating branch. Its current upstream identity and build metadata must be recorded in the source manifest whenever the pin changes.

## 3. Official Android architecture

The official Android sample's documented and inspected architecture is:

```text
Official sample UI / profile
          |
     VpnEngine : VpnService
          |
  Android Builder.establish()
          |
   ParcelFileDescriptor / TUN fd
          |
       JNI: se_jni.c
          |
  NewClientSessionEx(Cedar, ...)
          |
  Cedar SESSION + PACKET_ADAPTER
          |
  VLanAndroid (official Cedar Android adapter)
          |
  Mayaqua / Cedar IPC machinery
  - DHCPv4
  - ARP
  - IPv6 Neighbor Discovery / Router Advertisement
          |
       TUN read/write pump
```

Important source files:
- `BUILD_ANDROID.md`: Android architecture, build prerequisites, ABI and profile format.
- `SoftEtherVPN-Android/CMakeLists.txt`: Android native build entry point.
- `SoftEtherVPN-Android/app/src/main/cpp/se_jni.c`: JNI lifecycle, CFG loading, Cedar session creation, TUN-fd handoff.
- `SoftEtherVPN-Android/app/src/main/java/org/softether/android/VpnEngine.kt`: sample VpnService, reconnect policy, TUN setup and teardown.
- `SoftEtherVPN-Android/app/src/main/java/org/softether/android/SeNative.kt`: JNI API and Android system CA import.
- `SoftEtherVPN-Android/app/src/main/java/org/softether/android/SeConfig.kt`: SoftEther account CFG mapping.
- `src/Cedar/VLanAndroid.c/.h`: official Android packet adapter.
- `src/Cedar/Session.c` and `src/Mayaqua/Network.c`: core session and socket/TLS behavior.

### 3.1 What is genuinely reusable

- Cedar/Mayaqua protocol and session implementation.
- Official account CFG parsing and composition conventions.
- `NewClientSessionEx` and `PACKET_ADAPTER` integration pattern.
- `VLanAndroid` bridge, including DHCPv4, ARP, IPv6 ND/RA and TUN pump.
- Official core's account-level server-certificate verification and `ServerCert` pin support.
- The Android build's vcpkg manifest and ABI-specific native build approach, subject to adapting it to VpnM's Gradle setup.

### 3.2 What must not be copied as-is

- The sample's `VpnEngine : VpnService`: VpnM already has `SoftEtherVpnService : VpnService`.
- The sample's Compose UI, widget, profile store and notification policy.
- Its reconnect worker and retry decisions: VpnM already has Auto Mode, session-generation ownership, native lifetime coordination and teardown rules.
- Its default trust settings.
- Its current socket routing assumptions.

## 4. Security audit findings

### 4.1 Certificate verification defaults

The official sample seeds Android system CA certificates into Cedar using `TrustManagerFactory` and `nativeAddCaCert()`. This is a useful Android-specific adaptation because native OpenSSL trust paths are not automatically populated from Android's trust store.

However:
- `se_jni.c:nativeCfgDefault()` writes `CheckServerCert=false`.
- `SeConfig.kt` also defaults `checkServerCert=false`.
- Therefore, the fact that system CA certificates are imported does **not** mean the sample verifies certificates by default.
- The JNI bridge documents that Cedar uses `Account->CheckServerCert` and `Account->ServerCert` for verification/pinning when enabled.

**Required VpnM policy:**
1. The production configuration must never silently disable certificate checks.
2. Publicly trusted certificates should be validated using the Android system CA set and the correct server identity/hostname semantics.
3. Self-signed/IP-addressed VPNGate servers require an explicit trust decision. A first-use fingerprint must not be accepted invisibly if the product intends to protect against first-use interception.
4. A saved pin must be checked by the core during TLS verification, before authentication credentials are sent.
5. A pin mismatch, missing required certificate, or verification error must fail closed.
6. Secondary connections must authenticate the same peer identity as the primary session.

The exact first-use user experience and unattended Auto Mode policy remain an open product/security decision.

### 4.2 Native socket protection is a required integration task

The official sample's Kotlin `VpnEngine.kt` defines `protectAndBindSocket(fd)`, which calls `protect(fd)` and binds the descriptor to the selected physical `Network`. However, the reviewed `se_jni.c` has no JNI method lookup/callback invocation that reaches this helper, and repository code search found no call site. The helper therefore appears disconnected from Mayaqua's native socket creation path in the pinned snapshot.

The official core creates outbound sockets in Mayaqua, including:
- IPv4 and IPv6 UDP sockets in `NewUDP4()` / `NewUDP6()` in `src/Mayaqua/Network.c`.
- TCP sockets in `BindConnectTimeoutIPv4()` and the corresponding IPv6 path.
- Additional transport/NAT-T and DNS-related sockets through the shared Mayaqua networking layer.

On Android, a socket created while the VpnService TUN is active can route back into the VPN unless it is protected and, where required, bound to the selected physical network.

**Required design:** add an Android-only, fail-closed socket hook at the lowest common outbound socket-creation points in Mayaqua. The hook must run after `socket()` returns and before `bind()`, `connect()`, or any send operation that can route traffic. It must cover TCP, UDP, IPv4, IPv6, DNS, NAT-T and auxiliary transport sockets. The hook must return failure if the service callback is unavailable, the fd cannot be protected, or the selected physical network cannot be bound.

The JNI callback must:
- attach native threads to the JVM only when needed and detach only threads it attached;
- use a global service reference with explicit lifetime ownership;
- avoid calling Java while holding core locks that can deadlock teardown;
- have a bounded and documented callback lifetime;
- fail closed on Java exceptions or missing methods;
- be exercised during reconnect while the TUN is already active.

A simple callback pointer without retained ownership is not acceptable.

## 5. TUN and packet-path integration

The official `VLanAndroid` adapter receives a TUN file descriptor through `VLanAndroidSetTunFd()`. Its native pump reads IP packets from the TUN and writes return packets to it, while Cedar's packet adapter and IPC logic handle the Ethernet-side behavior.

This differs from VpnM's current custom module:
- VpnM's current `TunTerminal` reads/writes the TUN in Kotlin.
- The current native implementation handles its own packet framing, DHCP and forwarding.
- The official `VLanAndroid` path moves the TUN pump and L2/L3 bridge into the official native core.

The new backend should use exactly one TUN data-path owner per session. Do not run VpnM's `TunTerminal` packet loop at the same time as `VLanAndroid` on the same fd.

**Recommended integration sequence:**
1. Start the official Cedar session and wait for its native Android adapter to report network configuration ready.
2. Retrieve IPv4/IPv6 configuration from the native adapter.
3. Convert that configuration into the existing VpnM TUN configuration/route model.
4. Ask the existing `SoftEtherVpnService.establishVpnInterface()` / `buildTun()` ownership gate to create the interface.
5. Pass the established fd to `VLanAndroidSetTunFd()`.
6. Keep the Kotlin `ParcelFileDescriptor` alive while the native pump is active.
7. Stop/join the native session and pump before VpnM releases/closes the TUN descriptor.

The exact descriptor close semantics must be confirmed against the pinned source and physical-device tests before implementation is finalized.

## 6. VpnM integration points already available

The VpnM baseline already has useful infrastructure that should be reused rather than replaced:

| Existing VpnM component | Reuse in the new backend |
|---|---|
| `SoftEtherVpnService : VpnService` | Sole owner of the SoftEther VPN service and Android TUN |
| `establishVpnInterface()` / `buildTun()` | Existing session ownership gate, routes, DNS, MTU and app filters |
| `tunOwnership` | Prevent stale sessions from installing/replacing the active TUN |
| `ConnectionController` lifecycle patterns | Cancellation, native operation ownership and state transitions; adapt behind a new engine API |
| `NativeLifetimeRegistry` | Process-wide native lifecycle and confirmed teardown model |
| `protectAndBindSocket(fd)` | Existing fail-closed Android callback that protects a native fd and binds it to a validated physical network |
| `selectedPhysicalNetwork` and underlying-network tracking | Preserve Wi-Fi/mobile selection and network-change handling |
| `AndroidConnectionAdapter` / Auto Mode | Keep backend selection invisible to UI and Auto Mode |
| `ConnectionConfig`, routes and app-exclusion settings | Map into official account CFG and VpnM TUN configuration |

### 6.1 Existing protection gap to close

Vpm's current service already exposes `protectAndBindSocket(fd)`, and the current native module uses a JNI callback for additional TCP connections. This is a strong pattern to reuse.

However, on the audited VpnM `main` baseline:
- the additional-TCP callback is registered before the connection begins;
- the primary TCP, RUDP and NAT-T sockets are protected later by polling their descriptors after the native connect returns;
- failure of those post-connect protection calls is logged, rather than making the original connection attempt fail.

The new official backend must not inherit this gap. All native-created outbound sockets must be protected/bound before the first network operation.

## 7. Build-system and ABI findings

The official Android build currently documents:
- Android SDK platform 35/36;
- NDK `30.0.16248370`;
- CMake `4.1.2`;
- JDK 25 / modern AGP and Gradle wrapper;
- vcpkg manifest mode;
- dependencies `openssl`, `libsodium`, and `zlib`;
- Android triplets `arm64-android`, `x64-android`, and `arm-neon-android`.

The Android app sample currently declares `minSdk = 29`, `compileSdk = 36`, and `targetSdk = 35`. VpnM's current app baseline declares `minSdkVersion = 24`, `compileSdkVersion = 37`, and `targetSdkVersion = 37`.

Consequences:
- Do not copy the sample's Gradle project wholesale.
- Build the official native core as a separate Android library/native target, keeping VpnM's existing AGP, Kotlin and application configuration.
- Start with `arm64-v8a`, but prove that the core can be built and run at VpnM's minimum supported API level. If not, identify the exact native/API blocker before proposing any global minSdk change.
- The vcpkg toolchain is configured at CMake configure time. It must be isolated to the new native module/build rather than unexpectedly changing the current SoftEtherClient, OpenVPN or SSTP native builds.
- Pin vcpkg itself and all port versions/baselines; do not let a release build resolve moving dependency revisions.

## 8. Dependency and license inventory — preliminary

The VpnM root project is GPL-3.0. The current SoftEtherClient module and the official SoftEtherVPN repository identify their original code as Apache-2.0. Apache-2.0 is generally compatible with GPL-3.0, but this is not a complete distribution clearance.

The official upstream repository contains submodules including:
- `cpu_features`;
- `tinydir`;
- `BLAKE2`;
- `libhamcore`;
- `oqs-provider` and `liboqs`.

The Android CMake configuration disables OQS and skips cpu_features for Android. The vcpkg manifest declares OpenSSL, libsodium and zlib. The source tree also includes `src/THIRD_PARTY.TXT`.

Before importing or distributing binaries, produce a complete inventory of:
- the exact submodule commit IDs included in the pinned tree;
- the actual libraries compiled into the Android shared object;
- licenses and NOTICE/attribution obligations for each compiled dependency;
- dependencies disabled or excluded from the Android build;
- any source-offer or corresponding-source obligations triggered by the final packaging.

No legal conclusion should be inferred from the root LICENSE file alone.

## 9. Integration design decision

The following is the recommended division of responsibility:

```text
VpnM UI / Auto Mode / server ranking
                 |
       Stable SoftEther Engine API
                 |
       VpnM Official-Core Adapter
       - native lifecycle and callbacks
       - config/CFG mapping
       - certificate and trust policy
       - diagnostics and error translation
       - Android socket protector registration
                 |
       Official Cedar / Mayaqua
       - protocol, TLS, authentication
       - session and transport
       - official VLanAndroid packet adapter
                 |
       Existing SoftEtherVpnService
       - selected physical network
       - protect + bind outbound sockets
       - TUN ownership / routes / DNS / app filters
```

The Android adapter must not introduce a second VpnService or a second TUN owner. The official sample's `VpnEngine.kt` is reference code for the native call sequence and configuration mapping, not a class to transplant.

## 10. Remaining audit tasks before implementation

- [ ] Inspect all socket-creation paths in the pinned Mayaqua/Cedar source, including helper and platform-specific paths, and produce a complete coverage map.
- [ ] Design and test the Android JNI socket-protection callback with safe reference-counted/owned lifetime.
- [ ] Inspect the official core's certificate validation and `ServerCert` pin matching in `Session.c` and TLS verification code.
- [ ] Compare Developer Edition 5.02 protocol behavior with Stable 4.44 for VPNGate server compatibility and supported auth/transport options.
- [ ] Complete the compiled dependency/license/NOTICE inventory, including submodule commit IDs.
- [ ] Prove Android API 24 compatibility or document the minimum actual API required by the native core.
- [ ] Inspect VpnM's current TUN builder and route planner against the official adapter's DHCP/IPv6 configuration model.
- [ ] Build a minimal JNI integration harness that does not alter the production connection path.
- [ ] Add instrumentation for socket protection, certificate failures, TUN ownership and native teardown.

## 11. Source references

All source references below are pinned to the audited official commit where possible:

- [Official upstream commit 5be682b](https://github.com/SoftEtherVPN/SoftEtherVPN/commit/5be682bda753b65a24b9ee87edf336a105a9a87a)
- [Official Android build guide](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/BUILD_ANDROID.md)
- [Android CMake entry point](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/SoftEtherVPN-Android/CMakeLists.txt)
- [Official Android JNI bridge](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/SoftEtherVPN-Android/app/src/main/cpp/se_jni.c)
- [Official Android VpnService sample](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/SoftEtherVPN-Android/app/src/main/java/org/softether/android/VpnEngine.kt)
- [Official Android native API](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/SoftEtherVPN-Android/app/src/main/java/org/softether/android/SeNative.kt)
- [Official Android account configuration](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/SoftEtherVPN-Android/app/src/main/java/org/softether/android/SeConfig.kt)
- [VLanAndroid implementation](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/VLanAndroid.c)
- [VLanAndroid interface](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Cedar/VLanAndroid.h)
- [Mayaqua socket/TLS layer](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/Mayaqua/Network.c)
- [Third-party notices](https://github.com/SoftEtherVPN/SoftEtherVPN/blob/5be682bda753b65a24b9ee87edf336a105a9a87a/src/THIRD_PARTY.TXT)
- [Stable 4.44-9807-rtm repository](https://github.com/SoftEtherVPN/SoftEtherVPN_Stable/tree/ed17437af9719ac66acab30faa29e375d613c35f)

---

**Audit conclusion:** The official Android implementation provides a credible foundation for VpnM, especially Cedar/Mayaqua and `VLanAndroid`. The safe integration is not to copy the official sample app. It is to pin the official core, reuse VpnM's existing SoftEtherVpnService/TUN ownership and physical-network protection, and add a complete Android socket-protection bridge plus an explicit certificate-trust policy before any production connection is attempted.


## 12. Mayaqua socket-creation inventory (first pass)

A source scan of `src/Mayaqua/Network.c` at the pinned candidate commit found the following direct `socket()` creation sites. This is a focused inventory of that file, not yet proof that no other file creates sockets directly.

| Source location | Socket purpose | Android treatment |
|---|---|---|
| `IsIPv6Supported()` around line 9918 | Creates an IPv6 TCP socket only to test support, then immediately closes it; it does not bind or connect | No physical-network protect hook required |
| `NewUDP4()` around lines 11150–11154 | IPv4 UDP and special raw sockets, then binds | Protect/bind to physical network immediately after creation and before bind |
| `NewUDP6()` around lines 11251–11255 | IPv6 UDP and special raw sockets, then binds | Protect/bind immediately after creation and before bind |
| `ListenEx63()` around line 13178 | IPv6 TCP listener | Server/listener path; do not apply the outbound-client hook blindly. Confirm whether it is reachable in the Android client configuration |
| `ListenEx2()` around line 13282 | IPv4 TCP listener | Server/listener path; do not apply the outbound-client hook blindly. Confirm whether it is reachable in the Android client configuration |
| `BindConnectTimeoutIPv4()` around line 14003 | Outbound IPv4 TCP connection; optional local bind followed by connect | Protect/bind immediately after creation and before optional bind/connect |
| `BindConnectThreadForIPv6()` around line 14741 | Outbound IPv6 TCP connection; optional local bind followed by connect | Protect/bind immediately after creation and before optional bind/connect |

The accepted-socket paths in `Accept()` are inbound sockets returned by the kernel, not newly created outbound client sockets. They must not be confused with the client socket hook.

### 12.1 Proposed hook placement

The first implementation candidate is an Android-only Mayaqua socket-protector callback:
- register it from the JNI/Android adapter before any client session can create sockets;
- call it synchronously in the outbound UDP and TCP creation paths listed above;
- close the fd and return an error immediately when protection or physical-network binding fails;
- keep listener and capability-probe paths explicitly classified rather than globally protecting every `socket()` call;
- audit every other direct socket syscall in the pinned repository before declaring coverage complete.

A global callback with a raw unowned JNI context is unsafe. The callback state needs retained ownership/ref-counting or an equivalent lifecycle guarantee, and must be released only after all core threads that could invoke it have stopped.

### 12.2 VpnM callback reuse

The existing VpnM `SoftEtherVpnService.protectAndBindSocket(fd)` already performs:
1. `VpnService.protect(fd)`;
2. lookup of the selected validated physical network;
3. `Network.bindSocket()` on a duplicated descriptor;
4. false return on any failure.

This is the right host-side primitive for the new engine. The native layer should invoke it for all outbound core sockets before their first routing operation. The current old backend's additional-TCP callback is a useful implementation reference, but its scope is not broad enough to satisfy the new backend's requirements.



## 13. Native connection and TUN handoff sequence

The official JNI source confirms a clean integration boundary:

1. `nativeConnect(cfg, reuseIface)` parses a standard SoftEther account CFG with the official account reader.
2. It builds `CLIENT_OPTION` and `CLIENT_AUTH` from the parsed account, creates `VLAN_ANDROID`, configures IPv4/IPv6 mode and optional static addresses, and can seed the previous DHCP/IPv6 answer for a reconnect using the same inner MAC.
3. It calls `NewClientSessionEx(cedar, &option, &auth, VLanAndroidGetPacketAdapter(v), acc)`.
4. It assigns the session to the adapter and calls `VLanAndroidStart(v)`. The native setup/pump thread waits for the session to connect and then performs DHCPv4 and/or IPv6 Router Solicitation/RA configuration.
5. Kotlin polls native status/configuration. The official JNI getters expose:
   - IPv4: client address, mask, gateway, DNS1, DNS2 and classless routes.
   - IPv6: client address, prefix length, router, routed prefix and DNS.
6. Kotlin establishes the Android TUN using the configuration and route policy, then calls `nativeSetTunFd(handle, fd)`.
7. `VLanAndroidSetTunFd()` sets the descriptor non-blocking, drains a bounded number of stale queued packets during reconnect, and assigns it to the native pump.
8. Disconnect stops/releases the Cedar session and then frees the adapter, whose free path joins its native pump thread.

### 13.1 TUN descriptor ownership

In the inspected `VLanAndroidFree()` implementation, the adapter joins its pump thread and frees its own IPC/socket/tube resources; it does not close the TUN fd. The official Kotlin sample retains the `ParcelFileDescriptor` and closes it after the native session/pump has stopped.

This supports a clear VpnM ownership contract:
- Android `SoftEtherVpnService` / its TUN ownership coordinator owns the `ParcelFileDescriptor`.
- The official native adapter borrows the integer fd and owns only its pump thread.
- The native adapter must be fully stopped/joined before VpnM closes or replaces the descriptor.
- Because `VLanAndroidSetTunFd()` sets `O_NONBLOCK`, VpnM must not also run `TunTerminal` or another reader/writer on that same fd.
- Reconnect reuse must preserve the descriptor while native session ownership changes, then call the native handoff in the documented order.

### 13.2 Configuration mapping

The official native getters provide the minimum network information needed to construct the existing VpnM TUN configuration. The IPv4 classless route table must be parsed rather than discarded. The Android route policy remains VpnM-owned: split routing, excluded applications, bypass prefixes, DNS behavior, and route caps must continue to be applied by VpnM's existing route builder/planner.



## 14. Dependency/license snapshot from the pinned build inputs

The previous official-core POC workflow pins vcpkg to `c424a39c3297a88fd83c6c797fcc3be932afed2a`. At that exact vcpkg snapshot, the Android manifest ports resolve to:

| Dependency | Pinned vcpkg port version | Declared license |
|---|---:|---|
| OpenSSL | 3.5.10 | Apache-2.0 |
| libsodium | 1.0.22 (port-version 1) | ISC |
| zlib | 1.4 | Zlib |

The official upstream submodule gitlinks at commit `5be682b...` resolve to:

| Submodule | Exact gitlink commit | License indication from its repository/license file |
|---|---|---|
| `google/cpu_features` | `ba4bffa86cbb5456bdb34426ad22b9551278e2c0` | Apache-2.0 |
| `cxong/tinydir` | `ec6bff2043eaac3ad25423705e63a781762a0dfd` | BSD-style 3-clause notice in `COPYING` |
| `BLAKE2/BLAKE2` | `b52178a376ca85a8ffe50492263c2a5bc0fa4f46` | CC0-1.0 |
| `SoftEtherVPN/libhamcore` | `fb8d49782a68f5c2fb8e2d081d8cb2157582e9eb` | Apache-2.0 |
| `open-quantum-safe/oqs-provider` | `7b8df2611d2fa3bf97e8daba41fe5c2c9f496ae5` | MIT |
| `open-quantum-safe/liboqs` | `6ba038476253a9c200b45e7a411d38954c84b814` | MIT applies generally; the repository explicitly notes that some bundled third-party components have separate licenses |

The official Android CMake configuration sets `OQS_ENABLE=OFF` and `SKIP_CPU_FEATURES=ON`. These are intended to exclude the OQS provider/liboqs and cpu_features paths from the Android build. This must be confirmed from the actual compile/link graph and final APK contents, not assumed from the flags alone.

This is a useful first-pass license inventory, not a completed SBOM. It still needs:
- exact confirmation of all compiled source/object/library inputs;
- transitive dependencies and build-time tool licenses;
- notices/copyright files required in the APK or source distribution;
- review of `src/THIRD_PARTY.TXT` against what the Android target actually compiles;
- confirmation that the exact vcpkg baseline and ports remain pinned in the new engine build.



## 15. Android compile definitions and non-client socket paths

The official Android CMake entry point defines both `UNIX_LINUX` and `UNIX_ANDROID`, and the Cedar CMake target globs all Cedar `.c` files. Consequently, Linux-compatible platform files such as `VLanUnix.c` and `BridgeUnix.c` can be compiled into the Android native build even though the Android client passes `VLanAndroidGetPacketAdapter()` to `NewClientSessionEx()`.

Those files contain direct socket calls for Linux TAP/interface configuration and raw Ethernet bridge capture. They are not equivalent to the VPN client's outbound TCP/UDP transport sockets and must not be blindly routed through `VpnService.protect()`. The Android client call graph should use the explicit `VLanAndroid` adapter; nevertheless, the final audit must prove that Linux TAP/bridge initialization paths are not reached during `nativeInit`, client connect, reconnect or teardown.

The Mayaqua socket hook should be scoped to client-originated outbound sockets, with an explicit audit of:
- primary and additional TCP connection attempts (IPv4 and IPv6);
- UDP acceleration sockets (IPv4 and IPv6);
- NAT-T discovery and data sockets;
- DNS sockets opened by Mayaqua;
- any proxy or auxiliary client transport path.

It should not indiscriminately protect:
- IPv6 capability-probe sockets that are immediately closed without network I/O;
- TCP listening sockets used only by server mode;
- accepted inbound sockets;
- local TAP/interface-control or raw Ethernet bridge sockets used by server/bridge functionality;
- in-process tube/socket abstractions that have no kernel network fd.

This distinction avoids both missed VPN-recursion paths and accidental corruption of local/server networking behavior.


## 16. VPNGate transport and VpnM configuration compatibility

The official core exposes two distinct UDP concepts that must not be conflated:

1. **Direct R-UDP connection:** `CLIENT_OPTION.PortUDP` is documented in `Connection.h` as the UDP port number (zero means TCP-only). In `ClientConnectGetSocket()`, a non-zero `PortUDP` selects `NewRUDPClientDirect(..., PortUDP, ...)` for the primary connection instead of the TCP connect path. This is the relevant field for a VPNGate server that publishes a dedicated UDP port and is being used in UDP-only/direct-RUDP mode.
2. **UDP acceleration over a TCP session:** when `PortUDP=0`, the core establishes TCP. If `CLIENT_OPTION.NoUdpAcceleration=false`, the core can negotiate and initialize UDP acceleration after the session handshake. Setting `NoUdpAcceleration=true` disables that acceleration path.

These are not interchangeable:
- `PortUDP != 0` is not simply a flag to turn on UDP acceleration; it selects a direct R-UDP connection path.
- `NoUdpAcceleration` controls the acceleration feature on a TCP session.
- The VpnM fields `useTcp`, `useUdp`, `udpPort` and `udpOnly` need an explicit mapping and fallback policy.

Initial mapping proposal for testing:
- TCP-only: `PortUDP=0`, `NoUdpAcceleration=true`.
- TCP with negotiated UDP acceleration: `PortUDP=0`, `NoUdpAcceleration=false`.
- Direct UDP/R-UDP mode: `PortUDP=udpPort`; the native core uses the direct R-UDP path. VpnM should own a separate TCP fallback attempt if the selected policy permits fallback.
- UDP-only with no usable `udpPort`: reject the configuration as unsupported rather than silently starting TCP.

The official sample's CFG parser retains the full native `CLIENT_OPTION` and `CLIENT_AUTH` structures, but its UI mapper does not currently expose every field (for example, `PortUDP` and `NoUdpAcceleration`). VpnM's adapter must compose these fields explicitly.

Other relevant mappings:
- `MaxConnection`: map from VpnM's `maxConnections`, respecting the core's supported ceiling and server negotiation.
- `UseEncrypt` / `UseCompress`: preserve the intended account settings.
- `NumRetry`: set to zero for a single native attempt when VpnM owns retries.
- `AuthType`, username/password and optional client certificate: map through the official account CFG reader; do not reimplement password hashing in the Android adapter.

**Compatibility gate:** the direct-RUDP path, TCP plus negotiated UDP acceleration, NAT-T fallback, multi-channel behavior, and fallback between transports must each be tested against real VPNGate servers. Do not assume the old module's simultaneous TCP/RUDP race semantics are reproduced automatically by the official client.


## 17. Certificate verification behavior in the official core

The source-level TLS path is stronger than the sample's defaults suggest, but the Android integration still needs an explicit first-use flow.

### 17.1 What the core does when verification is enabled

In `src/Cedar/Session.c`, when `Account->CheckServerCert` is true, `NewSessionX` creates an `SSL_VERIFY_OPTION` with:
- `VerifyPeer = true`;
- `VerifyHostname = true`;
- `AddDefaultCA` copied from the account;
- `SavedCert` cloned from `Account->ServerCert`;
- the Cedar CA list cloned into `CaList`.

The Android JNI bridge imports Android system CA certificates into Cedar's CA list. In `src/Mayaqua/Network.c`, the client TLS path adds `CaList` certificates to OpenSSL's trust store, sets hostname verification using the TLS server-name value, and enables `SSL_VERIFY_PEER`.

After TLS handshake, if verification failed, the core permits the error to be overridden only when:
- a saved certificate exists;
- the peer certificate exactly matches that saved certificate;
- the peer certificate is not expired.

Otherwise the TLS connection fails when `PromptOnVerifyFail` is false. This is the default non-Windows behavior.

### 17.2 Android first-use limitation

The interactive certificate confirmation path is Windows-specific. The non-Windows `CiCheckCertProc` path does not present a user dialog and returns false when no saved certificate matches. The Android sample does not add a first-use certificate confirmation UI.

Therefore:
- With `CheckServerCert=true`, a normal CA-trusted certificate with a matching hostname can work without a saved pin.
- A self-signed VPNGate certificate without a saved pin fails closed.
- With `CheckServerCert=false`, the sample accepts the peer without this verification.
- Importing Android CA anchors does not solve self-signed first use and does not compensate for the sample's false default.

### 17.3 VpnM trust design

The current VpnM fingerprint store records a SHA-256 fingerprint, while the official core's built-in `ServerCert` pin stores the full certificate object. The new adapter must choose one of these approaches:

**Option A — retain full certificate DER:** extend the VpnM trust record to store the certificate DER plus its SHA-256 display fingerprint, then serialize it into the official account's `ServerCert` field. This uses the upstream pin mechanism with minimal core changes.

**Option B — add SHA-256 pin verification to the TLS core:** pass the expected fingerprint into the native TLS verification path and allow a self-signed/hostname/chain error to be overridden only when the leaf certificate fingerprint matches and the certificate is within the approved validity policy. This aligns directly with VpnM's existing fingerprint store but requires a small, documented upstream patch.

The decision should be made before implementing the certificate adapter. Either approach must check the peer identity during TLS setup, before SoftEther authentication/session credentials are sent.

For first use of a self-signed endpoint, the recommended secure UX is a certificate-only preflight:
1. Perform a TLS certificate probe that sends no VPN authentication or session credentials.
2. Display the endpoint, SHA-256 fingerprint, certificate subject/issuer and validity dates.
3. Require explicit user approval before saving the pin.
4. Reconnect with verification enabled and the saved identity.
5. Reject any later mismatch without silently replacing the pin.

For a CA-trusted certificate, normal chain and hostname validation should be sufficient. For an IP-addressed endpoint, verify how the core's `X509_VERIFY_PARAM_set1_host()` behavior treats IP SANs; do not assume hostname validation is correct for numeric addresses.

**Auto Mode policy remains open:** an unknown self-signed certificate must not be silently accepted by an unattended server-selection loop. The product needs a clear rule for whether Auto Mode can use only previously trusted endpoints until the user confirms a new certificate.

### 17.4 Required certificate regression tests

- CA-trusted certificate + matching DNS SAN succeeds.
- CA-trusted certificate + wrong hostname fails.
- CA-trusted certificate + IP SAN is tested with numeric endpoint.
- Self-signed certificate + no pin fails before credentials.
- Self-signed certificate + exact saved pin succeeds (if within validity policy).
- Different certificate at same endpoint fails before credentials.
- Expired pinned certificate fails according to the approved policy.
- Missing peer certificate fails.
- Additional TCP/RUDP channels match the primary peer identity.
- Preflight certificate probe sends no SoftEther authentication PACK and stores nothing before explicit approval.



### 17.5 Certificate verification also covers direct R-UDP

A further call-path check confirms that `ClientConnectToServer()` calls `StartSSLEx3()` after `ClientConnectGetSocket()` returns, without limiting the TLS step to TCP sockets. When `PortUDP` is non-zero, `ClientConnectGetSocket()` obtains a direct R-UDP socket with `NewRUDPClientDirect()`; that socket then follows the same TLS setup and peer-certificate verification path.

This means the built-in account `ServerCert` / `CheckServerCert` policy can protect both TCP and direct R-UDP connection modes, subject to device/server validation. The certificate-only preflight must use the same selected transport:
- TCP preflight: connect the TCP socket and perform `StartSSLEx3()`.
- Direct R-UDP preflight: create the R-UDP socket with `NewRUDPClientDirect()` and perform `StartSSLEx3()` over that socket.

In both cases the probe must stop after TLS certificate inspection and close the transport without sending SoftEther authentication, session, or tunnel PACKs. This is preferable to a TCP-only trust bootstrap that would leave UDP-only VPNGate servers without a secure first-use path.



## 18. TLS data-path locking and performance implications

The official core's TLS data path differs materially from the current VpnM reimplementation:

- `SecureRecv()` calls `SSL_read()` while holding the individual socket's `sock->ssl_lock`.
- `SecureSend()` calls `SSL_write()` while holding the same individual socket's `sock->ssl_lock`.
- The global `openssl_lock` is used around OpenSSL context/certificate setup and selected global operations; it is not held around the blocking `SSL_read()` / `SSL_write()` data-path calls.
- TLS handshake operations also use per-socket lifetime synchronization, while the global OpenSSL lock is released before the blocking `SSL_connect()` call.

This is a promising architectural difference from the current module's audited global OpenSSL mutex around blocking read/write and global TLS-lifetime writer lock. In the official core, a slow read/write on one TCP channel should not directly block SSL data I/O on every other channel.

The official core still serializes read/write operations on the same SSL socket using its per-socket lock. That is expected to protect one OpenSSL SSL object; it is not evidence of a full-duplex performance guarantee. Multi-channel scheduling, `MaxConnection`, queueing and packet aggregation still need measurement.

**Performance hypothesis, not a result:** the official core's per-socket TLS locking and mature Cedar session/data-path implementation may remove a major source of cross-channel contention. No Android throughput improvement is claimed until a matched release-build benchmark confirms it.

### 18.1 Secondary-channel peer identity

The official `ClientConnectGetSocket()` path does not pass the primary `SSL_VERIFY_OPTION` to additional TCP connections. The source comments that this is intentional because the certificate is compared against the saved primary certificate. The additional-channel connection path compares the new channel's `RemoteX` with the session's primary `ServerX` and disconnects on mismatch.

This must remain a release gate: verify the comparison occurs before any additional-channel protocol/authentication data is sent, and add regression tests for a substituted certificate on an additional channel.



### 17.6 Numeric IP hostname-verification concern

The inspected client TLS setup uses `X509_VERIFY_PARAM_set1_host()` for `sni_hostname` and also sends that value as TLS SNI when non-empty. The inspected code does not branch to `X509_VERIFY_PARAM_set1_ip_asc()` for numeric IPv4/IPv6 endpoints.

OpenSSL distinguishes DNS hostname verification from IP-address SAN verification. Since VPNGate commonly supplies numeric IP endpoints, this needs explicit treatment:
- detect whether the configured peer identity is a numeric IP;
- use IP-address verification against the certificate's iPAddress SAN (not DNS-name matching);
- do not send an IP literal as DNS SNI;
- if the endpoint is an IP but the user has a separate verified DNS identity, connect to the IP while using that DNS identity for SNI/hostname verification;
- keep exact endpoint-specific pin matching as the trust mechanism for self-signed VPNGate certificates.

This should be implemented as a small Android/core compatibility patch only if a regression test confirms the current behavior is incorrect for the required endpoint formats. Do not disable hostname verification as a workaround.


## 19. Physical-network DNS resolution and reconnect recursion

The official client resolves hostnames through the Mayaqua/OS resolver path:
- TCP connection setup uses the core's TCP connect helpers, which resolve the configured hostname before creating/connecting the socket.
- Direct R-UDP mode calls `GetIPEx()` when the configured hostname is not already a numeric IP.
- The official Android sample does not expose a resolver bound to the selected Android `Network`.

This creates a distinct issue from socket protection. `VpnService.protect(fd)` cannot protect an internal DNS query performed by libc before the core has an outbound socket fd. If the TUN is already active during reconnect, an OS resolver query may follow the VPN's default route and recurse into the tunnel.

VpnGate's common numeric-IP endpoints avoid DNS resolution, but the new engine should not rely on that limitation.

**Required design:** add a network-aware resolver to the Android adapter. Resolve hostnames through the selected physical `Network.getAllByName(host)` (or an equivalently scoped Android resolver), and return the resolved IPv4/IPv6 addresses to the native connection attempt while preserving the original hostname for TLS SNI/identity verification.

The resolver callback must:
- fail closed if no validated physical network is selected;
- support IPv4 and IPv6 answers and respect the configured transport/family policy;
- use the same physical network chosen by `protectAndBindSocket(fd)`;
- preserve the original peer name for TLS identity checks;
- avoid process-wide `bindProcessToNetwork()`, which could change unrelated app traffic;
- be cancellation-aware and bounded by the connection deadline.

A possible implementation is an Android-only Mayaqua resolver hook backed by a JNI callback to `SoftEtherVpnService`. Another option is a runtime resolved-IP field on the native client option while keeping the original hostname in the TLS server-name field. Choose the smallest upstream-compatible change after tracing the exact `CONNECTION.ServerName` initialization path.

Required regression: connect by DNS hostname, keep TUN active, force a reconnect, and verify DNS resolution uses the selected physical network rather than the VPN tunnel. Test both Wi-Fi and mobile-data network changes.


### 17.7 Preflight must not disclose client credentials

The certificate-only preflight must create a transport and complete TLS negotiation without passing the account's client certificate/private key, username, password, secure-device token, or any SoftEther authentication/session PACK. Use no client-auth certificate/key in the preflight TLS call, inspect the peer certificate, then close the transport. The actual client-auth material is supplied only on the subsequent connection after the peer identity is trusted.

For direct R-UDP, the preflight may exchange only the transport's R-UDP establishment packets and TLS handshake; it must not proceed into SoftEther protocol authentication.


## 20. Android API 24 build probe — first attempt

The first API 24 compatibility run is recorded at [GitHub Actions run 48231619533](https://github.com/morteza-taheri/VpnM/actions/runs/48231619533). It reached the native CMake configure step but failed at `src/Mayaqua/CMakeLists.txt:94` with:

`Required EVP_PKEY_get_raw_public_key() not found in OpenSSL library!`

The inspected upstream CMake check sets `CMAKE_REQUIRED_LIBRARIES` to `OpenSSL::Crypto` and immediately overwrites it with `OpenSSL::SSL`. The API 24 probe workflow now applies a temporary checkout-only correction to pass both targets to the symbol check. This does not modify the pinned upstream source in VpnM and does not change the production build.

A second run is required before drawing any conclusion about API 24 compatibility. Even a successful build proves only packaging/compile compatibility; physical runtime testing on API 24 remains necessary.


## 21. Multi-channel and duplex configuration parity

The official `CLIENT_OPTION` supports both `MaxConnection` and `HalfConnection`, so VpnM's existing channel-count and duplex controls can be mapped without inventing a new protocol feature.

- `MaxConnection` controls the maximum concurrent TCP channels.
- `HalfConnection=true` assigns channel directions in half-connection mode (for example, with four channels, a subset is dedicated to upload and the rest to download).
- `HalfConnection=false` leaves the channels available for bidirectional use.
- The official Android sample's `nativeCfgDefault()` sets `MaxConnection=1` and `HalfConnection=true`. These sample defaults must not override VpnM settings.

The new adapter should map:
- VpnM `maxConnections` -> official `CLIENT_OPTION.MaxConnection`;
- VpnM's resolved duplex choice from `DuplexModeSelector` -> `CLIENT_OPTION.HalfConnection`.

Test the matrix of 1/2/4/8 channels where supported, half/full mode, TCP with negotiated UDP acceleration, and direct R-UDP. Do not assume direct R-UDP benefits from the same multi-TCP channel settings. The actual negotiated channel count must be logged and included in benchmark reports.


### 19.1 Preferred DNS implementation for VpnM's direct client

For the current VpnM use case (direct VPNGate/SoftEther server connections), the preferred first implementation is **Kotlin-side physical-network resolution**, rather than a general JNI DNS callback:

1. Before starting a native session, resolve the configured hostname using the currently selected `Network.getAllByName(host)`.
2. Pass a numeric resolved IP to the native connect option so Mayaqua does not invoke libc DNS while the TUN is active.
3. Preserve the original DNS name separately for TLS SNI and certificate hostname verification.
4. If the resolver returns multiple addresses, attempt them within one overall connection deadline; do not grant every address a fresh unbounded timeout.
5. Re-resolve after physical-network changes and before reconnecting.

The pinned core currently copies `CLIENT_OPTION.Hostname` into `CONNECTION.ServerName` in `Connection.c`. A small, Android-compatible extension can add a runtime-only `CLIENT_OPTION.ServerName` override at the end of the struct; `Hostname` remains the numeric connect address, while `ServerName` is the original TLS peer name. The existing CFG format need not change because the JNI adapter sets this field after account parsing.

This should be preferred over a process-wide network bind or a DNS callback that can outlive a cancelled native resolver thread. A general Android resolver hook remains an option if later features require the core itself to resolve proxy, redirect, or auxiliary hostnames.


### 17.8 Verification mode split between probe and real connection

The probe may set `SSL_VERIFY_OPTION.PromptOnVerifyFail=true` only to allow the TLS handshake to finish long enough to inspect the peer certificate and verification result. It must terminate immediately after certificate inspection.

The real VPN connection must use `PromptOnVerifyFail=false`, `CheckServerCert=true`, and either:
- normal Android CA/hostname validation with no pin; or
- the exact previously approved `ServerCert` pin.

Never carry the probe's permissive verification option into the actual session.


## 22. API 24 blocker: Android Bionic `iconv` is API 28+

The API 24 native build progressed past CMake and began compiling Cedar/Mayaqua after the configure-time OpenSSL symbol check was bypassed for the probe. It then failed in `src/Mayaqua/Internat.c` because `iconv()`, `iconv_open()`, and `iconv_close()` are not declared for the API 24 target.

This is a real minimum-API issue, not an OpenSSL failure:
- Android Bionic's `iconv_open`, `iconv`, and `iconv_close` declarations are annotated `__INTRODUCED_IN(28)`.
- The official source includes `iconv.h` for `OS_UNIX` and still uses iconv for wide-character-to-string conversion.
- Its existing Android-specific `AndroidUtf8ToWide()` already bypasses Bionic iconv for UTF-8-to-wide conversion, but `UnixUniToStr()` and `InitInternational()` still initialize/use iconv.
- The Android sample declares minSdk 29, which is consistent with avoiding this API 28 boundary, although other sample requirements may also contribute.

### Recommended compatibility patch

Keep VpnM's API 24 minimum by making the Android internationalization path UTF-8-only without Bionic iconv:
1. Add a bounded `AndroidWideToUtf8()` encoder for Android's 32-bit `wchar_t` code points.
2. Use it in `UnixUniToStr()` and let `UnixCalcUniToStr()` use the resulting UTF-8 byte count.
3. Keep the existing `AndroidUtf8ToWide()` decoder for the reverse direction.
4. Set Android's internal charset to UTF-8 during `InitInternational()` and skip iconv initialization on Android.
5. Exclude `iconv.h` and the iconv-backed helper implementations from Android builds, while retaining the existing iconv implementation for other Unix targets.
6. Add native round-trip tests for ASCII, 2/3/4-byte UTF-8, supplementary code points, invalid scalar values, empty strings and bounded/truncated output.

This avoids a new libiconv dependency and should remove the API 28 native symbol requirement. It is a localized platform compatibility patch, not a protocol-core rewrite. The patch must be applied only to the pinned upstream checkout and validated by both API 24 and API 29 builds plus runtime conversion tests.



## 23. API 24 compatibility patch candidate — CI validation pending

The first full API 24 probe after bypassing the CMake OpenSSL symbol-check issue compiled most of Mayaqua but failed in `src/Mayaqua/Internat.c`. Bionic marks `iconv_open()`, `iconv()`, and `iconv_close()` as API 28+; with an API 24 target, their declarations are unavailable. The failing compiler diagnostics are recorded in [run 48235065461](https://github.com/morteza-taheri/VpnM/actions/runs/48235065461).

A narrowly scoped Android-only patch candidate has now been added outside the upstream submodule:

- `SoftEtherEngine/patches/apply_android_api24_compat.py`
- It keeps the existing iconv implementation for non-Android Unix builds.
- Android continues to use the existing UTF-8-to-`wchar_t` conversion path and adds a bounded UTF-32-`wchar_t`-to-UTF-8 encoder.
- The Android build no longer includes or references Bionic iconv APIs.
- The encoder replaces invalid Unicode scalar values with U+FFFD and never emits a partial UTF-8 sequence when the destination buffer is too small.
- The patch is applied only to the temporary upstream checkout in the API 24 CI probe. The pinned upstream submodule and production source remain unchanged.

The API 24 workflow now applies this change through a deterministic Python patcher that validates every expected source marker before writing. Earlier attempts exposed two workflow/patch-format issues (checkout path and CRLF handling); those attempts did not compile or modify the pinned submodule. A fresh run is required to validate the patcher and build.

**Status: awaiting CI.** A successful compile is necessary but not sufficient. Before adopting the patch in the actual engine build, verify:
1. the patch applies cleanly against the exact pinned upstream commit;
2. API 24 and API 29 native builds both pass;
3. UTF-8 conversion round-trip tests cover ASCII, 2/3/4-byte sequences, supplementary-plane characters, invalid scalar values and bounded output;
4. physical-device runtime works on the minimum supported Android version.

The probe also corrects an upstream CMake check-order defect locally: `CMAKE_REQUIRED_LIBRARIES` was set to OpenSSL::Crypto and immediately overwritten with OpenSSL::SSL before either symbol check. The probe now checks the EVP symbol against Crypto and the SSL symbol against SSL. This is a temporary checkout-only correction; it should be considered for an upstream contribution after validation.


## 24. API 24 OpenSSL link failure — vcpkg triplet API mismatch

The UTF-8 patcher applied successfully and the API 24 build compiled Mayaqua, including `Internat.c`. The next failure occurred while linking `libmayaqua.so`:

`ld.lld: error: undefined symbol: __sendto_chk`

This was traced to the pinned vcpkg built-in `triplets/arm64-android.cmake`, which sets `VCPKG_CMAKE_SYSTEM_VERSION 28`. Therefore, vcpkg builds OpenSSL for Android API 28 while the app/native core is being linked for API 24. Bionic declares `__sendto_chk` as introduced in API 26, so the API-28-built OpenSSL archive can reference a symbol unavailable to the API-24 link target. See the failing [API 24 run 48250204188](https://github.com/morteza-taheri/VpnM/actions/runs/48250204188), the pinned [vcpkg arm64-android triplet](https://github.com/microsoft/vcpkg/blob/c424a39c3297a88fd83c6c797fcc3be932afed2a/triplets/arm64-android.cmake), and the Bionic declaration history showing `__sendto_chk` introduced in API 26.

### Corrective approach

Do not patch OpenSSL or weaken fortify checks. Build every vcpkg dependency for the same minimum Android API as the app:
- Added `SoftEtherEngine/vcpkg-triplets/arm64-android.cmake`, based on the pinned built-in triplet but with `VCPKG_CMAKE_SYSTEM_VERSION 24`.
- The API 24 workflow supplies this directory through `VCPKG_OVERLAY_TRIPLETS`, allowing vcpkg to resolve the same `arm64-android` triplet name using the project overlay.
- The workflow keeps the native app target and the dependency target aligned at API 24.
- The workflow also fixes the temporary OpenSSL CMake symbol-check order rather than forcing the check result to TRUE.

This is the correct test of API 24 compatibility: all native objects and static dependencies must target API 24, not merely the final shared library/APK.

**Status:** overlay triplet and workflow changes committed; next CI run must confirm vcpkg selected the overlay and that OpenSSL is rebuilt for API 24. If the build passes, verify the APK minimum SDK and then repeat the build at API 29 to ensure the Android-only UTF-8 patch has not broken the normal sample target. Physical API 24 runtime testing is still required.


## 25. API 24 probe — APK build and packaged SDK verification passed

The corrected API 24 workflow completed successfully in [run 48272458935](https://github.com/morteza-taheri/VpnM/actions/runs/48272458935), on branch `feature/softether-native-engine`, commit `329eb4224397df4efa989c939a445ff20dc2241d`.

Verified steps:
- The API 24 compatibility patcher and temporary probe settings applied successfully.
- The pinned Android toolchain and API-24 vcpkg overlay were installed.
- The official Android sample built successfully for `arm64-v8a`.
- The APK was packaged successfully.
- `aapt dump badging` verified `sdkVersion:'24'` in the resulting APK.
- The APK was uploaded as artifact `softether-official-android-api24-probe-arm64` (artifact ID `16267043923`).

The downloaded artifact ZIP was independently checked: it contains one `app-debug.apk` (23,878,345 bytes), and its SHA-256 matches the GitHub artifact digest:
`2fc173ba846710490f4ec7b758d640c6851cef99e0f8d69db9faed057ddfab28`.

The earlier adaptive-icon resource failure was resolved only in the disposable upstream checkout: the adaptive icon XML files are moved to `mipmap-anydpi-v26`, and the API-24 probe manifest uses the existing legacy-compatible vector/inset drawable. The pinned upstream submodule and production VpnM app were not changed.

**Conclusion:** API 24 APK compilation, linking, packaging and manifest min-SDK verification are now confirmed for this pinned official sample and the current patch set. This is not yet proof of runtime compatibility on an API 24 device. API 29 comparison, UTF-8 conversion runtime tests, and physical-device validation remain required. The uploaded artifact is a standalone official sample probe, not a VpnM release APK; it is retained by GitHub until 2026-12-23.

## 26. Outbound socket protection — Mayaqua call-site map

The pinned `src/Mayaqua/Network.c` does not centralize all socket creation in one factory. The inspected outbound call sites that must be covered by an Android socket-protection hook are:

- `BindConnectTimeoutIPv4()`: creates IPv4 TCP sockets and may bind a local address/port before connecting.
- The IPv6 connection worker used by the connection-parameter path: creates IPv6 TCP sockets and may bind before connecting.
- `NewUDP4()` and `NewUDP6()`: create UDP (and optional raw) sockets used by outbound UDP/R-UDP paths; these bind locally before later send operations.

Do not indiscriminately protect every `socket()` call: `IsIPv6Supported()` creates a probe socket, and the IPv4/IPv6 TCP listener constructors create inbound listening sockets. Those are not outbound VPN transport sockets.

The Android hook must run immediately after descriptor creation and before any local bind, connect, or datagram send. A failed protect/bind must close the descriptor and fail that connection attempt; silently continuing would allow traffic to escape through the VPN TUN and potentially recurse. Non-Android builds must retain their current behavior.

The JNI bridge must own a safe reference to the active `VpnService` (or a narrowly scoped socket-protector object), attach native worker threads to the JVM as needed, and serialize callback lifetime against service teardown. The Kotlin side must call `VpnService.protect(fd)` and bind the same descriptor to the selected physical `Network`; a process-wide `bindProcessToNetwork()` is not acceptable. The callback must be installed before `nativeConnect()` starts any worker threads and removed only after native teardown has joined them.

This remains a design/trace result, not an implementation. Before coding, inspect every direct socket-creation call in the pinned source and add tests for TCP IPv4, TCP IPv6, UDP/R-UDP, callback failure, missing callback, cancellation, and teardown races. Physical-network DNS resolution remains a separate required path because `protect(fd)` cannot protect a libc DNS lookup that happens before an outbound socket exists.


## 27. Existing VpnM JNI protection is a pattern, not the official-core implementation

A follow-up inspection of the existing `SoftEtherClient` module confirms that VpnM already has a native-to-Kotlin protection pattern for its legacy native engine:

- `softether_jni.c` stores a global reference to the hosting service in a per-connection protector.
- Native worker threads attach to the JVM only when necessary.
- The callback invokes a Kotlin method by JNI and treats a missing method, Java exception, or false return as failure.
- The protector is released after the legacy engine's destroy path has joined its additional-connect worker.

This is useful design precedent, but it is **not** evidence that the official Cedar/Mayaqua core is already protected. The legacy callback currently serves the old module's additional TCP connection path and depends on that module's own `softether_set_socket_protector()` API. The official upstream core has a different socket lifecycle and currently has no equivalent callback registration in its reviewed JNI bridge.

For the official engine, implement a separate VpnM-owned adapter and an Android-only Mayaqua hook. Do not transplant the legacy C struct or assume the old callback covers Cedar's primary TCP, IPv6, UDP/R-UDP, DNS, or auxiliary transports. Reuse only the proven lifecycle principles: owned global reference, JVM thread attachment discipline, no Java call while holding core locks, fail-closed behavior, and release only after native workers have stopped.

The Kotlin endpoint should be implemented on the existing `SoftEtherVpnService` and use the selected physical `Network`. For a native descriptor, protection and network binding must apply to the same fd and complete before its first network operation. A separate resolver path is still required for hostname lookups that happen before socket creation.


## 28. API 29 comparison probe — first failure was an ABI-selection mismatch

The first API 29 comparison run, [run 48278248659](https://github.com/morteza-taheri/VpnM/actions/runs/48278248659), failed during CMake configuration, not during compilation of the official native sources. The failure was:

`Required EVP_PKEY_get_raw_public_key() not found in OpenSSL library!`

Inspection of the complete Gradle log identified the actual trigger: the pinned upstream `app/build.gradle.kts` maps the built-in `arm64-android` triplet to `arm64-v8a`, but sends unknown triplet names through a fallback that enables both `arm64-v8a` and `x86_64`. The custom `arm64-android-api29` triplet therefore caused AGP to configure an additional `x86_64` native build while vcpkg was still using the arm64 Android triplet. The CMake/OpenSSL symbol probe then ran in this mismatched ABI configuration and failed.

This is a test-harness configuration defect, not evidence of an API 29 OpenSSL or SoftEther incompatibility. The API 24 run with the built-in `arm64-android` triplet configured only `arm64-v8a` and passed.

The API 29 workflow was corrected in commit `f7bd329cd5dcc8234f570cbee8b543e6f89c8482`: its disposable upstream Gradle file explicitly maps `arm64-android-api29` to `arm64-v8a`. The corrected rerun [48291529346](https://github.com/morteza-taheri/VpnM/actions/runs/48291529346) then passed native build, APK packaging and `aapt` minimum-SDK verification. No upstream source, app production file, or `main` branch was changed. The final artifact and its digest are recorded in §30.


## 29. Complete direct-socket inventory in pinned Mayaqua Network.c

A full scan of every direct `socket()` call in the pinned `src/Mayaqua/Network.c` found nine call sites:

| Source line at pinned commit | Purpose | Android VPN hook |
|---:|---|---|
| 9918 | IPv6 capability probe (`IsIPv6Supported`) | No — probe only; close immediately |
| 11150, 11154 | IPv4 UDP / raw UDP in `NewUDP4` | Yes only for client-created ephemeral sockets (`port == 0`); listener sockets must remain unprotected |
| 11251, 11255 | IPv6 UDP / raw UDP in `NewUDP6` | Yes only for client-created ephemeral sockets (`port == 0`); listener sockets must remain unprotected |
| 13178 | IPv6 TCP listener | No — inbound listener |
| 13282 | IPv4 TCP listener | No — inbound listener |
| 14003 | IPv4 TCP outbound connect (`BindConnectTimeoutIPv4`) | Yes, immediately after creation and before optional bind/connect |
| 14741 | IPv6 TCP outbound connect worker | Yes, immediately after creation and before optional bind/connect |

This inventory corrects the earlier broad phrase “IPv6 connection worker”: the precise call site is the outbound worker at line 14741. It also makes the UDP distinction explicit: `NewUDP4/6` are shared constructors for client sockets and listeners, so hook placement must be conditional on the ephemeral client case, not unconditional at constructor entry.

For the initial Android implementation, the callback must be mandatory for the outbound client cases listed above. The hook must not run for the IPv6 capability probe or inbound TCP/UDP listeners. The implementation must fail closed by closing the just-created descriptor if no callback is registered or the Java callback returns false. A test-only counter/trace seam should verify each intended outbound path and prove that listener/probe paths do not invoke the callback.

The direct-call inventory is limited to `Network.c`; the implementation review must still search the full pinned source and its bundled platform adapters for sockets created outside Mayaqua's common network layer before claiming complete transport coverage.


## 30. API 29 comparison probe — successful build and SDK verification

The corrected API 29 comparison workflow completed successfully in [run 48291529346](https://github.com/morteza-taheri/VpnM/actions/runs/48291529346), on branch `feature/softether-native-engine`, commit `f7bd329cd5dcc8234f570cbee8b543e6f89c8482`.

Verified steps:
- The disposable upstream Gradle configuration mapped the custom API-29 triplet exclusively to `arm64-v8a`, avoiding the earlier ABI mismatch.
- The pinned Android toolchain and vcpkg dependencies configured successfully.
- The official Android sample built successfully for `arm64-v8a`.
- APK packaging completed successfully.
- The packaged APK minimum SDK verification passed.
- GitHub uploaded artifact `softether-official-android-api29-probe-arm64` (artifact ID `16278851881`), ZIP size 14,792,410 bytes, SHA-256 digest `712808f7ab5fe81ccbb3839065d70baa852cb133dc4cd3c388dacd14252d9d49`. It is retained until 2026-12-23.

**Conclusion:** API 24 and API 29 arm64 compile/package/min-SDK probes both pass for the pinned official sample with the current CI-only compatibility patch set. This confirms build-time compatibility at both API levels, not runtime behavior on physical devices. The artifact is a standalone upstream sample, not an installable VpnM app.

## 31. VpnM Android CI regression check — successful

The VpnM Android CI workflow completed successfully in [run 48291529357](https://github.com/morteza-taheri/VpnM/actions/runs/48291529357), on the same development branch.

The successful job included:
- existing native Hev build verification;
- OpenSSL header build;
- unit tests;
- Split Routing and SoftEther unit tests;
- compilation and upload of SoftEther instrumentation APKs;
- installable Pro Debug APK assembly and upload;
- ARM64-compatible Android 8+ Debug APK build and upload;
- Pro Release APK assembly, ARM64-compatible release APK build and upload;
- unit-test report upload.

This is a regression check that the isolated SoftEther investigation has not broken the current VpnM build/test pipeline. It does not mean the new official Cedar/Mayaqua engine is integrated or exercised by the app.

## 32. Updated build-validation status and next gate

| Validation | Result |
|---|---|
| Official sample arm64 native build, API 24 | Passed |
| Official sample APK packaging and min-SDK 24 verification | Passed |
| Official sample arm64 native build, API 29 | Passed |
| Official sample APK packaging and min-SDK verification, API 29 | Passed |
| Existing VpnM Android CI and unit tests | Passed |
| Official-core JNI socket protection | Not implemented |
| Physical-network DNS resolution integration | Not implemented |
| VpnM-owned official-core TUN/JNI adapter | Not implemented |
| Physical-device runtime / VPNGate interoperability | Not tested |

The next engineering gate is **not another APK build probe**. It is to inspect the exact VpnM service implementation and establish the official-core JNI adapter lifecycle contract, then implement the fail-closed socket callback and deterministic native teardown tests in isolation. The existing production SoftEther backend and `main` remain untouched.


## 33. Verified VpnM service socket-protection endpoint and teardown ordering

A direct source inspection of `SoftEtherClient/src/main/java/vn/unlimit/softether/SoftEtherVpnService.kt` on this branch (blob `4b681c13896ba1e9bbd26d09341d0b0c1d3c4f66`) confirms the following implementation details:

- The service exposes `@Keep fun protectAndBindSocket(fd: Int): Boolean`, so the existing legacy JNI callback endpoint is a concrete reusable service operation, not merely a design suggestion.
- It first rejects a negative descriptor or a failed `VpnService.protect(fd)`.
- It then requires `selectedPhysicalNetwork`; absence of a validated physical network is a hard failure.
- It duplicates the descriptor using `ParcelFileDescriptor.fromFd(fd)` and calls `Network.bindSocket()` on that duplicate's file descriptor. The duplicate is closed after binding; the native caller retains ownership of the original descriptor.
- The selected network is restricted to validated, non-VPN Wi-Fi, Ethernet or cellular networks. The service preserves a still-eligible current selection to avoid transport flapping.
- Physical network selection can notify the active legacy `ConnectionController` of underlying-network changes. The official adapter must integrate with the same selection policy without creating a second network callback or a second VpnService.

The service teardown path is especially important. `onDestroy()` snapshots the current controller, clears service references and releases TUN ownership, then schedules `destroyResources()` on an IO dispatcher under `NonCancellable`. The regular `stopVpn()` path similarly snapshots the controller and performs native destruction asynchronously; it waits for the native lifetime outcome before releasing the process-wide native lease. Therefore, the official JNI socket-protector registration cannot be removed merely when Kotlin clears `controller` or releases the TUN. It must remain valid until the official native session's workers have actually stopped and joined.

**Integration consequence:** the new official adapter should call this service endpoint through its own registration API, but it must own a distinct JNI global reference and callback registration state. Registration must precede creation of any Cedar/Mayaqua worker; unregister must be part of the confirmed native-destroy sequence, after all worker threads are joined. The service endpoint itself should remain shared and must not be duplicated or moved into a second service.

This source inspection does not establish that the official core currently calls the endpoint. No official-core callback has been added yet.


## 34. Platform-neutral outbound socket-protector gate added (isolated)

Added a VpnM-owned callback gate under `SoftEtherEngine/android/`:

- `vpnm_socket_protector.h` defines the C ABI used by the future Android JNI adapter and the Mayaqua patch.
- `vpnm_socket_protector.c` owns a single callback/context registration, rejects missing/duplicate registration, admits callbacks only while open, and counts callbacks in flight.
- `VpnMProtectOutboundSocket(fd)` returns success only when the registered callback returns zero. Missing registration, invalid descriptors and callback failures are fail-closed.
- The callback is invoked without holding the gate mutex, so no gate lock is held while Java/Kotlin runs.
- `VpnMClearSocketProtectCallback()` closes admission and waits on a condition variable until all admitted callbacks have returned. The caller may release its callback context only after this function returns.
- Clearing from inside the callback is explicitly forbidden because it would wait on its own in-flight lease.

A host-native lifecycle test was added at `SoftEtherEngine/tests/socket_protector_lifecycle_test.c`, with runner `SoftEtherEngine/tests/run_socket_protector_tests.py`. It covers missing callback, invalid fd, null/duplicate registration, callback failure, successful callback, and verifies that clear does not finish while a callback remains active. Android CI now invokes this test runner before Gradle builds.

**Scope boundary:** this gate is intentionally platform-neutral and is not yet compiled into the legacy `SoftEtherClient` library or the official Cedar/Mayaqua sample. It does not yet call `VpnService.protect()` itself. The upcoming JNI adapter must register its callback/context here, and the upstream Network.c hook must call `VpnMProtectOutboundSocket()` only for outbound TCP and eligible ephemeral UDP sockets. The JNI adapter must call clear after stopping new core work and before deleting its Java global reference; it must also ensure the core cannot start new socket creation once teardown begins.

This is a foundational lifecycle primitive, not yet an end-to-end network protection implementation. CI must pass the new native lifecycle test before this gate is considered validated.


## 35. Mayaqua outbound socket hooks and VpnM JNI adapter — compile validation passed

The isolated implementation now contains three VpnM-owned layers:

1. The platform-neutral callback gate (SoftEtherEngine/android/vpnm_socket_protector.h and .c), with fail-closed admission and an in-flight callback lifetime barrier.
2. A JNI adapter (SoftEtherEngine/android/vpnm_socket_protector_jni.c) that retains a Java global reference to the supplied service, resolves the exact protectAndBindSocket(I)Z method, attaches native-created threads only when detached, treats Java exceptions as protection failures, and releases the global reference only after the gate confirms quiescence.
3. A disposable-upstream patcher (SoftEtherEngine/patches/apply_android_socket_protector.py) that copies the gate and JNI adapter into the temporary official checkout, adds the JNI source to the sample CMake target, and inserts fail-closed hooks into outbound IPv4/IPv6 TCP and ephemeral IPv4/IPv6 UDP socket creation. Listener sockets, raw sockets and the IPv6 capability probe are deliberately not hooked.

The JNI adapter clear method is a lifetime barrier, not a substitute for stopping the native session. The caller must stop and join all Cedar/Mayaqua workers that may create sockets before calling native clear. The adapter retains its Java global reference and context if the gate reports a synchronization failure. No Java callback is made while the callback gate mutex is held.

### Successful CI validation on 2026-12-09

- API 24 workflow [run 48329159124](https://github.com/morteza-taheri/VpnM/actions/runs/48329159124), branch feature/softether-native-engine, commit 03c950d10f7eb2335a1aaf812ee626a312bd12e8: patcher applied; official arm64 Android sample built; APK packaged; packaged min-SDK verification passed; artifact uploaded.
  - Artifact: softether-official-android-api24-probe-arm64, ID 16296824561, 15,652,460 bytes.
  - SHA-256: 6e62050529a6baf8e9d104d1cf226fbbf5acfd11cc16e254ba80ba81a537b437.
- API 29 workflow [run 48329158461](https://github.com/morteza-taheri/VpnM/actions/runs/48329158461), same branch and commit: patcher applied; official arm64 Android sample built; APK packaged; packaged min-SDK verification passed; artifact uploaded.
  - Artifact: softether-official-android-api29-probe-arm64, ID 16296724415, 14,793,403 bytes.
  - SHA-256: 08ae5a4d7a1d9dcf6ffc3c147b1aa1754b0639f07d70d09d1d14ad3245cc431d.
- VpnM Android CI [run 48329158796](https://github.com/morteza-taheri/VpnM/actions/runs/48329158796): isolated socket-protector lifecycle test, existing unit tests, Split Routing/SoftEther tests, instrumentation APK compilation, and app APK builds all passed.

The API 24 and API 29 artifacts are standalone upstream sample APKs containing the temporary VpnM native socket gate, JNI adapter and Mayaqua hooks. They are not VpnM release APKs. Artifacts are retained until 2026-12-23.

### Current evidence boundary

| Item | Status |
|---|---|
| C callback gate lifecycle test | Passed |
| Mayaqua hook patch application | Passed |
| JNI adapter compilation in official sample, API 24 | Passed |
| JNI adapter compilation in official sample, API 29 | Passed |
| Official sample APK packaging and min-SDK checks | Passed |
| Full-source inventory of every socket creation path | Still required |
| Physical-network DNS protection/resolution | Not implemented |
| VpnM Kotlin wrapper source | Added; not yet wired into the app lifecycle |
| Native worker stop/join integration with JNI clear | Not implemented |
| Runtime socket routing, TUN integration and physical-device testing | Not tested |

Next gate: complete the full pinned-source socket/DNS inventory, add the Kotlin wrapper as isolated VpnM-owned source, and design a session owner that can prove native workers are stopped and joined before unregistering the callback. Do not switch the production backend or modify main until the complete acceptance plan passes.


## 36. Isolated Kotlin contract wrapper added

Added SoftEtherEngine/android/kotlin/OfficialSoftEtherSocketProtector.kt. It exposes the native install/clear methods with the same package and class names exported by the JNI adapter, and documents the required service method and teardown ordering. The wrapper deliberately lives outside the production Android source sets: it is a contract/source artifact for the dedicated engine module, not an active production integration.

The wrapper makes the lifecycle precondition explicit: native session shutdown and joining all socket-producing Cedar/Mayaqua workers must complete before clearAfterNativeWorkersStopped() is called. The callback gate then waits for callbacks already executing in Java before the JNI adapter deletes the service global reference.

Remaining work is to introduce a dedicated build target/module that owns this wrapper and the official native library, connect it to a session owner without changing the current backend, and add lifecycle tests for stop/join/clear ordering and failure paths. The current successful API 24/API 29 workflows compile the JNI adapter and native hooks, but do not compile this Kotlin contract file or prove the service lifecycle integration.


## 37. Expanded Android socket and DNS source inventory

A second source pass was performed against the pinned upstream commit 5be682bda753b65a24b9ee87edf336a105a9a87a.

### Android-relevant socket paths

- Mayaqua Network.c contains the common outbound TCP and UDP socket creation paths already patched by the disposable hook script. The current patch protects outbound IPv4/IPv6 TCP and ephemeral IPv4/IPv6 UDP sockets before bind/connect.
- The direct socket() calls found in Cedar/VLanUnix.c create Unix TAP/control sockets; this is the Unix adapter, not the Android VLanAndroid packet adapter.
- The direct socket() calls found in Cedar/BridgeUnix.c are Unix Ethernet/bridge control or raw packet sockets. They are not the Android VLanAndroid path and must not be blindly hooked as ordinary VPN transport sockets.
- Cedar/VLanAndroid.c uses the Android packet-adapter / tube / IPC path; the inspected code does not show it creating an independent outbound Internet socket. It is not a substitute for Mayaqua's outbound transport socket protection.
- The current Network.c hook inventory is still bounded to the common Mayaqua network layer. Platform-specific code, optional features and future upstream changes require re-audit before claiming complete socket coverage.

### DNS is a separate unresolved bypass surface

Mayaqua DNS.c performs forward resolution with libc getaddrinfo() and reverse resolution with getnameinfo() on worker threads. These calls do not expose the resolver's internal socket descriptor to VpnMProtectOutboundSocket(), so the TCP/UDP socket hooks do not guarantee that DNS uses the selected physical Android Network or remains outside the VPN tunnel.

The Android adapter therefore needs an explicit DNS design. Preferred direction for this app is a service callback backed by the already-selected validated physical Network, using Android Network.getAllByName() for forward lookups (and a separately specified reverse-lookup policy), then returning normalized IPv4/IPv6 results to native code. The implementation must preserve cancellation/timeouts and avoid silently falling back to process-default DNS. If a native resolver is chosen instead, its UDP/TCP sockets must be explicitly created and protected/bound through the same physical-network policy.

### Required tests before integration

- Instrument every Mayaqua outbound socket hook and assert callback invocation for TCP4/TCP6 and eligible UDP4/UDP6.
- Assert no callback for TCP/UDP listeners, raw sockets, capability probes, Android TUN/packet-adapter descriptors, or local IPC/tube descriptors.
- Exercise DNS forward/reverse success, timeout, cancellation, IPv4-only, IPv6-only and dual-stack results against the selected physical network.
- Verify that a missing DNS callback or failed physical-network resolution fails closed rather than falling back to libc/process-default routing.

This source pass narrows the Android packet-adapter concern but does not yet certify every optional Cedar feature or all socket creation sites in the full repository. The DNS callback remains unimplemented and is a blocking acceptance item.


\n\n## 38. DNS callback design constraints and latest CI result\n\nThe pinned `src/Mayaqua/DNS.c` was inspected beyond the call-site inventory. This confirms several lifecycle details that must shape the implementation:\n\n- Forward resolution runs in `DnsResolver()` and calls `getaddrinfo()`; reverse resolution runs in `DnsResolverReverse()` and calls `getnameinfo()`. Both execute on Mayaqua worker threads.\n- `DnsResolveEx()` and `DnsResolveReverse()` wait only up to the caller's timeout (or until the cancellation flag is observed), then release their thread handle and resolver reference. A timed-out/cancelled caller does **not** forcibly terminate the libc resolver worker. The worker can continue until its resolver call returns, and its reference keeps resolver state alive.\n- Consequently, replacing `getaddrinfo()` with a synchronous JNI call to Android `Network.getAllByName()` would not make the underlying platform lookup cancellable. A native caller could time out while a Java/JNI callback is still running. Teardown must account for that worker and must not clear the JNI service reference while it can still call Java.\n- Android `Network.getAllByName()` is network-scoped for forward resolution, but it does not expose a per-call cancellation handle or caller-controlled DNS timeout. It is therefore a possible routing primitive, not yet a complete implementation of Mayaqua's timeout/cancellation contract.\n- Reverse lookup is a separate requirement. The service API must explicitly define whether PTR lookups are supported, whether a numeric address is acceptable when PTR lookup fails, and how the selected physical network is enforced. It must not silently retain libc `getnameinfo()` on Android.\n\n### Implementation gate\n\nDo not add a superficial JNI `resolveHost()` callback and claim DNS is solved. Before coding the callback, select and test one of these bounded designs:\n\n1. **Network-scoped Android resolver:** use the already-selected physical `Network` for forward and explicitly specified reverse lookups; define how timeout/cancellation are represented, and prove that late completion cannot outlive JNI/service ownership. API 24 compatibility must be maintained.\n2. **Native DNS transport:** obtain DNS server addresses from the selected network's link properties, issue explicit UDP/TCP DNS queries over sockets that pass through the existing protect-and-bind gate, and implement forward A/AAAA plus the required PTR behavior, bounded retries, timeout and cancellation. This provides stronger control but is a materially larger resolver implementation and needs packet/parser tests.\n\nIn either design, Android builds must bypass libc resolver calls for network names, and failure must not fall back to process-default DNS. Literal IP addresses and explicitly local names may retain their non-network special handling only after that behavior is reviewed and tested. The cache must not turn a failed lookup into an unbounded stale success; cache expiry semantics and cancellation behavior need dedicated tests.\n\n### Latest regression workflow\n\nThe follow-up Android CI run [48333135984](https://github.com/morteza-taheri/VpnM/actions/runs/48333135984) completed successfully on the branch. The isolated socket-protector lifecycle test, unit tests, SoftEther/Split Routing tests, instrumentation APK compilation, and Pro debug/release APK build steps all passed. This validates the existing VpnM regression suite only; it does not validate DNS routing, the official-core runtime, or production integration.\n\n**Current decision:** DNS remains a blocking acceptance item. No production service, `main`, or existing SoftEther backend was changed. The next implementation step is to prototype the network-scoped resolver contract and its timeout/late-completion behavior in isolation before patching the pinned upstream `DNS.c`.\n

## 39. First isolated network-scoped DNS prototype

Added `SoftEtherEngine/android/kotlin/NetworkScopedDnsResolver.kt` as a prototype only; it is outside every production Android source set and is not yet called from Mayaqua/JNI.

The prototype establishes these initial rules:

- Forward lookups use an immutable backend created from the currently selected Android `Network`; the Android backend calls `Network.getAllByName()` (API 21+, so the API 24 minimum is compatible).
- Only packed IPv4 (4-byte) and IPv6 (16-byte) addresses are returned. Empty, malformed, unsupported, or failed results return null.
- The lookup runs on a bounded executor (2 workers, queue capacity 8 by default) with a 2.5-second wait deadline. Saturation, timeout, interruption, resolver exceptions, or shutdown all fail closed.
- Timeout/interruption cancels the Future and returns promptly. Android's underlying resolver may ignore interruption and continue; the task captures only the immutable network backend and hostname, not the Service, session owner, or JNI callback context. Late completion cannot call back into the service or publish a result through the cancelled Future.
- The bounded executor prevents unlimited accumulation of stuck lookups. Closing the resolver rejects new requests and interrupts queued/running tasks; a running system resolver call may still finish later on its daemon worker.
- Reverse DNS deliberately returns unavailable. No Android path may fall back to libc `getnameinfo()`. A separately routed PTR implementation is required if source usage analysis shows it is functionally necessary.

### Prototype limitations and next tests

This is a source-level prototype with successful isolated compile validation, but it has not been exercised on an Android device or integrated into the app. The exact core and Android adapter sources compile in the standalone Android library target (compileSdk 37/minSdk 24); Android CI run [1096](https://github.com/morteza-taheri/VpnM/actions/runs/48471557278), commit `e70a82aa8a3ede905f85073c335f798247430ae4`, passed. This compile check does not establish resolver runtime behavior, selected-network routing on a device, JNI lifetime safety, or native DNS integration. In particular:

1. Add deterministic tests with a fake backend for IPv4, IPv6, dual-stack, empty/invalid results, exceptions, queue saturation, timeout, interruption, close/reject-new-work and late completion.
2. Verify that a timed-out task cannot mutate any caller-visible output and that the bounded executor remains bounded when the underlying resolver ignores interruption.
3. Add a selected-network generation/identity check before accepting a completed result, so a DNS answer from an old physical network cannot be returned after network handover.
4. Inspect all pinned-source call sites and user-visible effects of disabling PTR lookup; do not assume reverse lookup is unused based only on the current indexed search result.
5. Patch Android `DNS.c` only after the Kotlin contract and native result marshalling are tested. The Android branch must bypass libc forward and reverse resolver calls; no process-default DNS fallback is permitted.
6. Keep the JNI global reference alive for the duration of the synchronous callback. The background resolver task must remain independent of JNI and Service ownership after the callback returns.

No production service, existing SoftEther backend, or `main` was changed. The new prototype is intentionally not wired into the app.


## 40. Reverse-DNS usage and Android behavior impact (pinned-source call-site audit)

The pinned source at `5be682bda753b65a24b9ee87edf336a105a9a87a` was checked directly, including `src/Mayaqua/DNS.c`, `src/Mayaqua/Network.c`, `src/Cedar/Virtual.c`, and `src/Cedar/Proto_EtherIP.c`.

### Confirmed behavior and call sites

- `DnsResolverReverse()` is the only direct `getnameinfo(..., NI_NAMEREQD)` path in Mayaqua DNS. It performs PTR lookup on a worker thread.
- `GetHostName()` first calls `DnsResolveReverse()`. If that fails, IPv4 addresses get a NetBIOS-name fallback through `GetNetBiosName()`; IPv6 has no equivalent fallback in this function.
- The accepted TCP connection path calls `GetHostName()` for the remote peer unless hostname lookup is disabled. If lookup fails, the service formats the numeric remote IP instead. This is diagnostic/display metadata, not a prerequisite for establishing the accepted connection.
- The outbound TCP socket path also attempts `GetHostName()` for the remote endpoint; on failure it retains the original configured hostname. This does not replace the hostname used for TLS peer identity.
- `Cedar/Proto_EtherIP.c` calls `GetHostName()` for the client IP while processing EtherIP client identity/logging. Failure does not itself abort the EtherIP session in the inspected call site.
- SecureNAT DNS explicitly handles reverse queries ending in `.in-addr.arpa`: it converts the query to an IP and calls `GetHostName()`. If that succeeds, it returns a PTR answer; if it fails, `DnsOk` remains false and the generated DNS response is NXDOMAIN. Thus, disabling PTR resolution has a real user-visible effect for clients relying on SecureNAT reverse DNS; it is not merely a logging trade-off.
- A special VPN Azure reverse name is answered from a local configured hostname and does not require external PTR resolution.

### Decision

Do **not** describe reverse DNS as unnecessary or silently fall back to libc on Android. The current prototype's `resolveReverse() = null` is safe as a fail-closed placeholder, but it is not feature parity.

For the first Android integration, forward name resolution can use the selected physical `Network` through `Network.getAllByName()`. PTR support needs a separately routed implementation. The preferred candidate is an explicit DNS PTR query over a UDP socket created by the native resolver and passed through the same fail-closed protect-and-bind callback, using DNS server addresses obtained from the selected physical network's link properties. The implementation must validate response ID, source address/port, QR/opcode/rcode, question name/type/class, compression pointers and bounds; enforce a deadline and bounded retry policy; and never fall back to process-default DNS. TCP fallback for truncated responses (TC bit) must be specified and tested rather than silently ignored.

Before changing `DNS.c`, add a small independently tested DNS wire-format module (PTR query builder/parser) and native socket tests. Keep Android's libc `getaddrinfo()` and `getnameinfo()` paths unreachable for network names once the Android callback path is enabled. Preserve numeric-IP and localhost special cases separately. On Android, the IPv4 NetBIOS fallback must also be reviewed: it is a second name-resolution mechanism and must not be allowed to create an unprotected or VPN-recursive network path. Until that review is complete, the Android policy should skip NetBIOS fallback and return the numeric IP / NXDOMAIN behavior explicitly.

### Evidence boundary

This is a source-level call-site and behavior audit, not a runtime test. The search covered the pinned repository snapshot and the concrete call sites listed above; it does not prove that no future upstream revision adds new reverse-lookup consumers. The existing isolated resolver still has no PTR implementation and remains outside production source sets.


## 41. VpnM client-scope decision for PTR and NetBIOS

The call-site review above distinguishes shared upstream code from the role VpnM actually uses. VpnM is integrating Cedar as a **VPN client**. The SecureNAT DNS proxy path in `Cedar/Virtual.c` is server-side functionality; it is not part of the VpnM client session path. Its PTR/NXDOMAIN behavior must be retained if VpnM ever adds a SoftEther server/SecureNAT role, but it does not by itself require a PTR resolver in the first client-only engine release.

For the client role, the inspected `GetHostName()` uses PTR to enrich peer metadata. When that lookup fails, its callers already have safe fallbacks: the accepted-socket path uses the numeric IP, and the outbound-socket path retains the original configured hostname. Neither fallback changes the TLS verification hostname or the connection destination.

The IPv4 NetBIOS fallback is a separate outbound UDP/137 probe and is not needed for VpnM's client connection behavior. The disposable Android patcher has now been extended to compile that fallback out under `UNIX_ANDROID`, so Android `GetHostName()` returns false after PTR failure and callers use their existing safe fallback. This avoids both an extra LAN name-service probe and any ambiguity about its routing/privacy. The source patch is isolated to the disposable upstream checkout; API24/API29 and VpnM CI validation for this patch is currently running.

**Revised client release decision:** a routed PTR implementation is not a blocker for the first VpnM Android client engine, provided tests verify that PTR failure cleanly falls back to the original hostname/numeric IP and that no Android libc reverse resolver or NetBIOS fallback is invoked. A routed PTR implementation remains a separate requirement only if server/SecureNAT behavior is brought into scope later. Forward DNS for hostnames remains mandatory and must use the selected physical network.

## 42. Android forward-DNS callback implementation and validation (2026-12-10)

The isolated implementation now exists; this supersedes the earlier audit notes that described the DNS callback as not yet implemented. It remains a prototype and is not connected to the production service lifecycle.

### Native callback gate and JNI contract

- `SoftEtherEngine/android/vpnm_dns_resolver.{h,c}` provides a fail-closed callback gate. It rejects missing/duplicate registration and invalid arguments, bounds the result count, accepts only IPv4/IPv6 address families, and tracks in-flight callbacks.
- Clearing the gate closes admission and waits for callbacks already admitted before the JNI owner may release its context. As with the socket gate, clear must not be called from inside the callback itself.
- `vpnm_dns_resolver_jni.c` owns a JVM global reference to the Kotlin resolver object and invokes `resolveHostAddresses(String)`. It attaches native worker threads only when needed, clears Java exceptions, validates packed address lengths (4 or 16 bytes), and fails closed on missing methods, exceptions or invalid results.
- `OfficialSoftEtherDnsResolver.kt` wraps the native install/clear operations and closes its resolver delegate only after a successful native clear. All native DNS workers must be stopped and joined before clear; the gate is a callback-lifetime barrier, not a session-stop mechanism.

### Patched Android DNS behavior

The disposable patcher now:
- Copies the DNS gate and JNI adapter into the disposable upstream checkout and compiles the JNI adapter into the official sample shared library.
- Replaces the Android forward resolver branch in Mayaqua `DNS.c` with `VpnMResolveHostName()`, converting returned IPv4/IPv6 addresses into Cedar IP objects.
- Excludes Android libc `getnameinfo()` reverse lookup and the IPv4 NetBIOS fallback. Client peer metadata therefore uses the existing numeric-IP or configured-hostname fallback.
- Leaves non-Android resolver behavior unchanged.

If the DNS callback is not installed, Android forward DNS fails closed; it does not fall back to libc or process-default DNS. This is intentional until a session owner supplies a resolver backed by the currently selected physical Android Network.

### Validation evidence

On VpnM branch commit `ce748f827b6bc33dc793fbb0033a4d73eca80ea7`:
- [API 24 official Android arm64 probe, run 48485570897](https://github.com/morteza-taheri/VpnM/actions/runs/48485570897): patcher, native build, APK packaging and min-SDK verification passed.
- [API 29 official Android arm64 probe, run 48485570899](https://github.com/morteza-taheri/VpnM/actions/runs/48485570899): patcher, native build, APK packaging and min-SDK verification passed.
- [VpnM Android CI, run 48485570904](https://github.com/morteza-taheri/VpnM/actions/runs/48485570904): socket-gate and DNS-gate C lifecycle tests, network-scoped DNS JVM tests, isolated Android resolver/JNI wrapper compile, existing app unit/Split Routing/SoftEther tests, instrumentation APK compilation, and Debug/Release builds passed.

### Evidence boundary and remaining blockers

This is build and isolated-test evidence, not physical-device or end-to-end evidence. The following remain open:
1. No production session owner creates the resolver with a live selected-network snapshot or registers either JNI callback.
2. No live service lifecycle currently proves stop-and-join of every Cedar/Mayaqua worker before socket/DNS callback clear.
3. `Network.getAllByName()` runtime routing, timeout behavior and network-handover behavior have not been exercised on a device.
4. Native DNS callback behavior, including address conversion and actual Cedar connection use, has not been validated end-to-end.
5. Complete socket coverage, certificate trust policy, TUN ownership/packet path, split-routing behavior, protocol compatibility, dependency/license inventory and performance comparison remain separate acceptance gates.

Do not enable the new backend, alter the existing SoftEther production path, or merge this work to `main` based on these CI results alone.

## 43. Isolated session lifecycle coordinator (2026-12-10)

The VpnM-owned Kotlin core now includes `OfficialSoftEtherLifecycleCoordinator`, an isolated state machine for callback installation, native startup, worker stop/join and callback cleanup. It enforces this order: install socket callback, install DNS callback, start native session; on stop or partial startup, stop and join all callback-capable native workers, clear DNS callback, then clear socket callback.

The coordinator treats a failed native start as possibly partial and still calls stop/join. If worker termination or callback clear cannot be confirmed, it enters `FAILED_RETAINED` and preserves ownership of the remaining callback registrations so cleanup can be retried. Its adapter contract requires atomic callback installation and idempotent stop/join. The socket JNI clear method was changed to return a Boolean to expose the native gate's actual clear result.

The coordinator is currently tested only with deterministic fake operations in the isolated JVM project. It is not wired to Cedar/Mayaqua, the app's VPN service, physical-network snapshots, or TUN ownership. Thus this is a lifecycle contract and test harness, not yet an implementation of native worker cancellation/join. Physical-device and end-to-end validation remain outstanding.

At commit `072d7a649d19b1998152f63681cfc3f794e643c3`, CI passed:
- [API 24 native build/package/min-SDK](https://github.com/morteza-taheri/VpnM/actions/runs/48489139403).
- [API 29 native build/package/min-SDK](https://github.com/morteza-taheri/VpnM/actions/runs/48489139292).
- [VpnM Android CI](https://github.com/morteza-taheri/VpnM/actions/runs/48489139345), including the then-current coordinator/DNS JVM tests, C callback-gate lifecycle tests, Android adapter compilation, existing app tests, instrumentation compilation and Debug/Release builds.

The concurrent start/stop and cleanup-retry regression cases passed in Android CI run 48498750157. API 24 and API 29 official arm64 builds and packaged min-SDK checks also passed in runs 48498750355 and 48498750267. These remain isolated build/contract checks, not runtime validation.

## 44. Official Android session and TUN integration boundary (2026-12-10)

A direct audit of the pinned upstream Android sample (SoftEtherVPN-Android/app/src/main/cpp/se_jni.c, app/src/main/java/org/softether/android/SeNative.kt, VpnEngine.kt, and src/Cedar/VLanAndroid.c) establishes that the official Android integration has a different data path from VpnM's current client.

The upstream bridge calls nativeConnect(cfg, reuseIface) to create a VLAN_ANDROID and Cedar client SESSION; nativeSetTunFd(handle, fd) assigns the TUN descriptor to that adapter. The VLanAndroidThread itself polls and reads IP packets from the TUN fd, forwards them to Cedar IPC, receives IPC packets and writes them back to TUN. It is therefore the official engine's packet pump. VLanAndroidFree() sets its halt flag, wakes the DHCP wait, joins the VLAN thread and releases its internal IPC/socket/tube resources. It does not close the externally supplied TUN fd. The JNI nativeDisconnect() stops/releases the Cedar session and then frees/joins the Android VLAN adapter. nativeRelease() is process-global Cedar/Mayaqua shutdown, not per-session teardown.

Consequences:
- Do not run VpnM's ConnectionController/TunTerminal send-receive path against a TUN fd already attached to the official VLanAndroidThread.
- Exactly one packet-pump owner is allowed per session. Legacy sessions keep the current ConnectionController/TunTerminal; official sessions use the upstream VLAN worker and must not call the legacy nativeSend/nativeReceive data path.
- The PFD remains owned by VpnM's TunOwnershipCoordinator. Keep it open until nativeDisconnect() has returned (the upstream reader/writer has joined), then release it with releaseVpnInterface(sessionId).
- Reuse VpnM's existing service, physical-network selection, socket callback, process-wide native lease, TUN builder, split-routing/per-app policy and teardown identity. Do not introduce a second VpnService or a parallel TUN/network owner.
- nativeInit/nativeRelease require a separate process-wide Cedar runtime owner; nativeRelease must not be called for ordinary disconnect/reconnect.

The future official session adapter must map the Cedar-negotiated IPv4/IPv6 configuration into the existing VpnM Builder inputs while preserving split routing, per-app policy and route exclusions. It must also produce a valid official account CFG from VpnM's server/profile data without losing authentication, certificate, hub, port, retry or protocol semantics. This conversion has not yet been implemented.

The existing OfficialSoftEtherAndroidSessionOwner remains an isolated composition prototype. It is not wired to SoftEtherVpnService, ConnectionController, TunOwnershipCoordinator, or the upstream SeNative JNI API. API 24/API 29 build probes and Android CI passing do not establish runtime TUN ownership or packet transport correctness. A test-only service integration must wait for the native API adapter, account-CFG mapping, negotiated-route projection and worker/TUN lifetime tests.

No production backend, source set or main branch was changed.

## 45. Account CFG conversion and authentication compatibility (2026-12-10)

The pinned official Android sample already provides a configuration bridge: SeConfig.kt uses nativeCfgDefault(), nativeCfgParse(), nativeCfgCompose(), and native password hash/encryption helpers; se_cfg.c loads the final account CFG through SeCfgLoadAccount(). The native connect bridge requires a valid SoftEther account CFG with AccountDatabase/Account0 containing ClientOption and ClientAuth. A generic key=value string or VpnM ConnectionConfig serialization is not sufficient.

VpnM's existing AuthMethod enum can be mapped without changing its public model:
- ANONYMOUS -> AuthType 0.
- PASSWORD -> AuthType 1 and official nativeHashPassword(username, password) for HashedPassword.
- PLAIN_PASSWORD -> AuthType 2 and official nativeEncryptPassword(password) for EncryptedPassword.
- AUTO -> current app behavior: empty password selects anonymous, non-empty password selects hashed password.

The official SeConfig code preserves AuthType 3 certificate authentication only when the account CFG already contains ClientCert/ClientKey material. VpnM's current ConnectionConfig does not expose certificate/key fields or preserve account CFG triples, so the first adapter must explicitly reject certificate-auth profiles unless a lossless source for those entries is added. It must never silently downgrade them to password/anonymous.

The mapper must preserve unknown CFG triples when starting from an imported official profile, map endpoint/hub/encryption/compression and IP-family settings, and keep VpnM's existing service Builder authoritative for split routing, excluded apps and bypass routes. Negotiated Cedar IPv4/IPv6 values are runtime Builder inputs, not substitutes for the original profile's account CFG.

No account-CFG mapper has been implemented yet. The required next implementation is a pure Kotlin, injected-function mapper with tests for all AuthMethod values, password edge cases, endpoint/hub preservation, unsupported certificate inputs and unknown-triple round trips. This remains a prerequisite for any test-only live-session path.
