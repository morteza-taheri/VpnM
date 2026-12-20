# Android Underlay UDP and Loopback Validation Plan

Status: source-level findings refined; Android runtime validation pending  
VpnM branch: `feature/softether-native-engine`  
Official source: `SoftEtherVPN/SoftEtherVPN` commit `5be682bda753b65a24b9ee87edf336a105a9a87a`  
Related audit: [SOCKET_CALLBACK_UNDERLAY_AUDIT.md](SOCKET_CALLBACK_UNDERLAY_AUDIT.md)

## 1. Purpose

This plan converts the remaining socket-routing questions into reproducible tests. It deliberately does not change the pinned upstream patch until the tests establish a concrete failure or unnecessary behavior.

Three areas are in scope:

1. IPv4 ephemeral UDP creation when the selected Android underlay differs from the OS default route.
2. Local loopback TCP connections that currently pass through the generic outbound TCP hook.
3. Network selection changes while a native socket is being protected and bound.

No physical-device or Android instrumentation result is claimed by this document.

## 2. Refined finding: UDP local-address fallback

Pinned upstream source inspection of `src/Mayaqua/Network.c` establishes this exact sequence:

1. `NewUDP4ForSpecificIp(target_ip, 0)` calls `GetBestLocalIpForTarget(&local_ip, target_ip)`.
2. `GetBestLocalIpForTarget()` follows `GetBestRouteEntry()` and, for a local route, copies the route's `GatewayIP` into `local_ip`.
3. It calls `NewUDP4(0, &local_ip)`.
4. The Android patch inserts `VpnMProtectOutboundSocket(fd)` immediately after `socket()`, before `NewUDP4()` calls `bind()`.
5. If that first `NewUDP4()` returns NULL (including a failed explicit local-address bind), `NewUDP4ForSpecificIp()` retries with `NewUDP4(0, NULL)`, i.e. wildcard local address.
6. The second call creates a new fd and passes through the Android protection callback again. It does not reuse the descriptor from the failed attempt.

### Consequence

The previously identified mismatch between Mayaqua's route-derived local IP and the explicitly selected Android Network is a real ordering mismatch, but the upstream fallback changes its likely impact:

- If the route-derived local IP is not bindable after `Network.bindSocket()`, the first descriptor is closed by `NewUDP4()` and the constructor retries with wildcard bind.
- Importantly, `NewUDP4ForSpecificIp()` retries after **any** NULL result from the first `NewUDP4()`, not only a bind failure. A socket-creation failure or a rejected protect callback also enters the wildcard retry.
- The wildcard retry is a new fd and is protected/bound to the selected Android Network again. It should not silently migrate to the process-default network merely because the explicit local bind failed.
- If the callback rejects because the selected network changed after protect/bind, the first fd is closed; the wildcard retry takes a fresh callback snapshot and may succeed on the newly selected network. This is a new socket, not reuse of the stale descriptor.
- The practical risks are an unnecessary failed socket attempt, a second protect/bind callback, extra latency, and a first callback failure being masked by a successful second attempt—not yet a proven wrong-underlay leak. Tests must distinguish both callback attempts and record their generations.

Therefore **do not remove `GetBestLocalIpForTarget()` or change the Android UDP bind policy yet**. First measure the explicit-bind/fallback sequence on a device with Wi-Fi and cellular both available.

## 3. UDP dual-network test matrix

Run with both Wi-Fi and cellular validated and available at the same time. Record selected Android Network identity, its interface/address information, callback count, each fd's lifecycle, and the actual local address after bind.

| ID | Selected underlay | Target | Expected observation |
|---|---|---|---|
| UDP-UNDERLAY-01 | Wi-Fi | Public IPv4 NAT-T endpoint | Socket is protected and bound to Wi-Fi; report whether explicit local bind succeeds or wildcard fallback is used. |
| UDP-UNDERLAY-02 | Cellular | Same public IPv4 endpoint | Socket is protected and bound to cellular; report explicit bind versus fallback. |
| UDP-UNDERLAY-03 | Wi-Fi | Target whose system-default route prefers cellular | Explicit route-derived local bind may fail; wildcard retry must remain bound to Wi-Fi. |
| UDP-UNDERLAY-04 | Cellular | Target whose system-default route prefers Wi-Fi | Explicit route-derived local bind may fail; wildcard retry must remain bound to cellular. |
| UDP-UNDERLAY-05 | Either | Force explicit local bind failure in a test seam | First fd closes exactly once; second fd is distinct, protected, bound, and wildcard-bound. |
| UDP-UNDERLAY-06 | Either | Change selected underlay between first failure and fallback | First fd remains closed; second callback uses a fresh generation; no stale fd is reused. |
| UDP-UNDERLAY-07 | Either | Callback rejects first socket | First fd closes; verify fallback is attempted with a new fd, record both callback results/generations, and ensure the second callback also fails closed when appropriate. |
| UDP-UNDERLAY-09 | Either | Callback rejects first fd due generation change, then new selection stabilizes | First fd closes; wildcard retry uses a distinct fd and fresh generation; successful retry must not be mistaken for success of the first attempt. |
| UDP-UNDERLAY-08 | Either | Direct RUDP and NAT-T RUDP | Both client paths reach the expected ephemeral UDP constructor and no server/listener constructor is accidentally treated as a client socket. |

Acceptance criteria:

- Every fd passed to `Network.bindSocket()` is first passed to `VpnService.protect()`.
- A failed explicit bind does not lead to use of the failed fd.
- A wildcard retry is a new fd and independently passes the callback.
- Every failed fd is closed exactly once.
- No send occurs on a failed or stale fd.
- The final socket's local endpoint and actual physical underlay agree with the selected Android Network.
- Callback counts are recorded; a two-callback path is not misreported as one successful socket attempt.

If the fallback works correctly but causes material overhead, a narrowly scoped Android-only optimization may be considered later: skip the route-derived local address for ephemeral client UDP and create the socket wildcard-bound from the outset. That change must preserve non-Android behavior and pass the complete matrix above. It is not approved by this audit alone.

## 4. Loopback compatibility matrix

The generic TCP hook in `BindConnectTimeoutIPv4` / `BindConnectThreadForIPv6` currently sees both Internet destinations and local IPC destinations. Pinned-source examples include:

- `NewTcpPair()` connecting to `127.0.0.1`, used by `RUDPInitSock()`.
- Cedar client notification IPC using `ConnectEx("localhost", CLIENT_NOTIFY_PORT, ...)`.
- Local command IPC paths using `Connect("localhost", port)`.

Test each separately:

| ID | Destination class | Expected observation |
|---|---|---|
| LOOPBACK-01 | `NewTcpPair()` IPv4 loopback | RUDP local pair initializes and transfers its test payload. |
| LOOPBACK-02 | Client notification `localhost` IPC | IPC remains functional with the current generic hook. |
| LOOPBACK-03 | Command localhost IPC | Local command channel remains functional. |
| LOOPBACK-04 | IPv6 `::1` local path, if compiled/reachable | No regression in IPv6 loopback. |
| LOOPBACK-05 | Public IPv4 TCP endpoint | Callback remains mandatory and fail-closed. |
| LOOPBACK-06 | Public IPv6 TCP endpoint | Callback remains mandatory and fail-closed. |

Do not add a hostname-string bypass. If Android demonstrates that local loopback protection/binding breaks local IPC, any bypass must be based on the parsed destination address and restricted to IPv4 127/8 and IPv6 ::1. Add tests proving that non-loopback destinations, including private LAN addresses, still invoke protection. Do not exempt all RFC1918 addresses or arbitrary hostnames resolving to localhost.

## 5. Network-switch and fd-ownership tests

The existing `PhysicalNetworkSocketBindingGateTest` verifies that selection can change while the bind lambda is blocked and that the callback returns false afterwards. It does not exercise Android's real `VpnService.protect()`, `Network.bindSocket()`, the native caller's close path, or a send-after-failure attempt.

Add an instrumented native/JNI test seam with barriers at:

1. Before snapshot capture.
2. After snapshot capture, before protect.
3. After protect, before bind.
4. After bind, before generation recheck.
5. Immediately after callback returns to C, before the native caller can connect/send.

Required outcomes:

- Change before snapshot: callback snapshots the new network.
- Change after snapshot but before protect: old snapshot cannot be reported as current; return false or use a documented valid snapshot policy.
- Change during protect/bind: final generation check returns false.
- Change after bind but before generation recheck: callback returns false; caller closes fd.
- A rejected fd is never passed to connect, send, sendto, write, or a retry using the same descriptor.
- Close is called exactly once. Track fd identity to prevent accidental double-close after descriptor-number reuse.
- The next new socket may succeed using the new generation.

The callback gate's in-flight lifetime barrier remains separate: all native socket workers must be stopped/joined before callback clear releases the JNI global reference/context.

## 6. Android build inclusion / callgraph proof

The four patcher hooks are source-level insertion points, not proof that every corresponding object is linked into the final consumer APK. Before runtime acceptance:

1. Build the isolated consumer APK for each supported ABI.
2. Extract native libraries from the APK and inspect exported JNI symbols and linked object/symbol maps.
3. Produce a linker map or equivalent symbol inventory for Cedar/Mayaqua objects.
4. Confirm whether optional server, bridge, raw-socket, and Unix helper modules are linked into the Android consumer target.
5. Confirm the Android-specific patch is applied to the exact pinned source revision used by that artifact.
6. Retain the APK hash, native library hash, source pin, patcher hash, and build workflow run in the test report.

A source file existing in the upstream tree is not evidence that it is linked into the Android consumer. Conversely, an unanticipated linked server/bridge module may introduce socket paths that the current client-only callsite inventory did not classify.

## 7. Current implementation decision

- Keep the existing fail-closed callback.
- Keep protect-before-bind and the final network-generation check.
- Keep callback clear after native worker joins.
- Do not yet change the UDP constructor or add loopback bypasses.
- First execute UDP-UNDERLAY-01..08 and LOOPBACK-01..06 on Android, then add deterministic native close/no-send race tests.
- Keep the official engine isolated from production Gradle wiring and do not modify `main`.

## 8. Source-contract guard added

A new Python regression test, `SoftEtherEngine/tests/test_android_socket_fd_failure_contract.py`, guards the exact Android patch templates:

- UDP4 and UDP6 callback rejection closes the newly created descriptor and returns before bind.
- TCP4 and TCP6 callback rejection closes the descriptor, marks it `INVALID_SOCKET`, and does so before the existing bind/connect guard.
- Only ephemeral UDP (port 0) is selected by the UDP hooks; raw/listener port paths remain outside this hook.
- The patcher's own post-transform verifier continues to require exactly four family hooks.

This is a **source-contract test**, not a runtime FD ownership proof. It does not execute patched Mayaqua, observe kernel close calls, detect descriptor-number reuse, or prove that a native caller never sends after a callback failure. The existing `socket_protector_lifecycle_test.c` separately exercises the callback gate's fail-closed return and clear/wait lifetime barrier; it also does not test the Cedar caller's socket close behavior. Those runtime assertions remain acceptance blockers.

## 9. Evidence references

- Official pinned source: `src/Mayaqua/Network.c`, functions `NewUDP4ForSpecificIp`, `GetBestLocalIpForTarget`, `NewUDP4`, `NewUDP6`, `BindConnectTimeoutIPv4`, and `BindConnectThreadForIPv6`.
- VpnM Android patcher: `SoftEtherEngine/patches/apply_android_socket_protector.py`.
- VpnM callback gate: `SoftEtherEngine/android/vpnm_socket_protector.c`.
- Kotlin underlay gate: `SoftEtherClient/src/main/java/vn/unlimit/softether/network/PhysicalNetworkSocketBindingGate.kt`.
- Existing JVM tests: `SoftEtherClient/src/test/java/vn/unlimit/softether/network/PhysicalNetworkSocketBindingGateTest.kt`.
