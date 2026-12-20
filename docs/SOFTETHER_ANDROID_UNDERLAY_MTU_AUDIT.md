# SoftEther Android Underlay, Socket Binding and MTU Audit

**Status:** source audit; no runtime behavior changed  
**VpnM branch snapshot inspected:** `5cd715989cbffd62f0297c2b8d2b92acca141bdd`  
**Official SoftEther source:** `5be682bda753b65a24b9ee87edf336a105a9a87a`

## 1. Android underlay selection in the production SoftEtherClient service

`SoftEtherVpnService` registers a `ConnectivityManager.NetworkCallback` for internet-capable, non-VPN networks. It further requires:
- `NET_CAPABILITY_INTERNET`
- `NET_CAPABILITY_NOT_VPN`
- `NET_CAPABILITY_VALIDATED`
- Wi-Fi, cellular, or Ethernet transport

The selector intentionally keeps the current selected network while it remains eligible, avoiding Wi-Fi/cellular flapping. Initial selection preference is Wi-Fi, then Ethernet, then cellular. The chosen network is published through `setUnderlyingNetworks()`.

On a change from one non-null physical network to another, the service calls `ConnectionController.onUnderlyingNetworkChanged()`. That method does not try to migrate established native sockets; it calls `triggerReconnect()` when the tunnel is connected and not cancelled. When all physical networks disappear, the service reports network unavailable but does not immediately destroy the controller. A later return causes a transport rebuild.

This is the right broad model: connected sockets are network-bound resources and should be recreated on a new underlay, not assumed to migrate.

## 2. Native socket protection and binding

The Android-only upstream patch `SoftEtherEngine/patches/apply_android_socket_protector.py` modifies the pinned Mayaqua socket creation path:

- outbound IPv4 TCP: protect before local bind/connect;
- outbound IPv6 TCP: protect before local bind/connect;
- ephemeral IPv4 UDP (`port == 0)): protect before use;
- ephemeral IPv6 UDP (`port == 0)): protect before use.

Listeners, raw sockets and the IPv6 capability probe are intentionally excluded. The JNI callback reaches `SoftEtherVpnService.protectAndBindSocket(fd)`, which:
1. calls `VpnService.protect(fd)`;
2. obtains the currently selected physical `Network`;
3. duplicates the descriptor only for the duration of the bind operation;
4. calls `Network.bindSocket()`;
5. returns success/failure to native code.

Failure is fail-closed: the patch closes a newly created socket when the callback fails; it does not permit an unprotected/process-default route fallback. This ordering prevents an outbound socket from being routed into its own VPN TUN.

## 3. Concurrency issue to close before calling network switching race-free

The selected network field is volatile, and selection updates are serialized by the service monitor (`refreshPhysicalNetworkSelection()` is synchronized). However, `protectAndBindSocket()` currently does not use that same monitor.

There is therefore a narrow selection/bind race:
1. the native callback protects a newly created descriptor;
2. it reads the currently selected network;
3. a network callback changes the selection and starts transport reconnect;
4. the native callback may still bind the descriptor to the old network.

The reconnect path should eventually retire that transport, so this is not evidence of an unprotected socket escape. It is nevertheless an avoidable stale-underlay race and can cause a failed or short-lived connection during Wi-Fi/cellular handover.

**Implemented on `feature/softether-native-engine` (commit `a4f23ff`):** a small `PhysicalNetworkSocketBindingGate` now serializes the candidate-map/selected-network update with the full native socket protect+bind operation. Both `onCapabilitiesChanged()` and `onLost()` update the candidate map under the same lock. `protectAndBindSocket()` obtains the selected Network, calls `VpnService.protect(fd)`, and binds the duplicate descriptor while holding that lock. Missing network, invalid fd, protect rejection, or bind exception returns failure; there is no unbound fallback.

The lock is released before `setUnderlyingNetworks()` and controller reconnect callbacks, so native teardown/reconnect is not invoked while holding the socket-selection lock. The selected-network clear during callback unregister is also serialized through the same gate.

Deterministic JVM tests were added in `PhysicalNetworkSocketBindingGateTest`:
- a latch-controlled race test proves a selection update cannot interleave between protect and bind;
- missing network, invalid fd and protect failure never invoke bind;
- bind failure does not poison subsequent selection changes.

The native caller still closes a descriptor when the JNI callback fails. This hardening prevents a stale selection from being swapped mid-bind; it cannot make an already-bound socket migrate if the physical network disappears immediately after bind. The controller's explicit transport reconnect remains responsible for creating replacement sockets.

Do not claim that `setUnderlyingNetworks()` migrates existing sockets. It is metadata for Android's VPN underlay; the controller's explicit transport reconnect is what creates new bound sockets.

## 4. MTU: separate the TUN MTU from SoftEther's UDP MSS calculation

The current production `ConnectionConfig` default is `mtu = 1500`; `SoftEtherVpnService.buildTun()` passes it directly to `VpnService.Builder.setMtu(config.mtu)`. The isolated official-engine test service independently accepts an MTU extra (default `DEFAULT_MTU`) and also passes it to `Builder.setMtu()`. The test service validates the supplied value in the range 576..9000.

These values are not automatically the same as the outer path MTU or the UDP acceleration payload/MSS.

The pinned upstream `UdpAccelCalcMss()` starts from `MTU_FOR_PPPOE = 1500 - 46 = 1454`, then subtracts outer IP (20 bytes for IPv4 or 40 for IPv6), UDP (8), UDP accelerator framing, and inner Ethernet/IPv4/TCP headers. In V2, the actual framing is 12-byte IV + 16-byte AEAD tag; the existing calculation subtracts the V1 IV size (20 bytes) in both IV-related positions. That is 40 bytes of V1 IV overhead versus 28 bytes of V2 IV+tag overhead, so the current V2 calculation is 12 bytes more conservative than the corresponding exact V2 framing calculation, not 12 bytes too permissive.

The MSS calculation is based on a conservative PPPoE baseline, not a live Android path-MTU measurement. It does not read `ConnectionConfig.mtu` or the current physical Network MTU. Consequently:
- lowering the TUN MTU does not directly update `UdpAccelCalcMss()`;
- raising the TUN MTU does not prove that the underlay can carry larger UDP datagrams;
- the conservative TCP MSS does not protect arbitrary large UDP or other non-TCP inner packets from outer fragmentation/loss.

Do not replace the 1454 baseline with 1500 or derive a new value from the TUN MTU without packet-capture and end-to-end evidence.

## 5. Initial MTU experiment matrix

Use controlled, reversible tests on the same server and network, recording negotiated protocol, outer IPv4/IPv6, loss, retransmissions, CPU, throughput, latency and reconnect behavior.

Suggested TUN MTU test points:
- 1280: IPv6 minimum-link-MTU baseline; useful for constrained paths.
- 1360: conservative mobile/tunnel candidate.
- 1400 and 1420: intermediate candidates.
- 1454: PPPoE reference value used by upstream calculations.
- 1500: current production default / Ethernet baseline.

These are test points, not a recommendation to change the default. Keep the same server and traffic workload while changing only one variable. Test TCP-heavy traffic and large UDP/QUIC separately; a TCP MSS improvement can coexist with UDP fragmentation problems.

For each point, include:
- IPv4-only and IPv6-only where available;
- SoftEther TCP transport and UDP acceleration separately;
- Wi-Fi and cellular;
- stable path and forced network handover;
- large transfers, latency-sensitive traffic, and a sustained UDP flow;
- PMTU black-hole detection (large packets fail while smaller packets succeed).

A 1280-byte TUN MTU is a useful IPv6-safe baseline but is not automatically fastest. Lower MTU can increase packet rate, CPU and per-packet overhead; higher MTU can reduce overhead but risks fragmentation/black holes on constrained underlays.

## 6. Socket-binding race hardening implemented

The production service now uses `PhysicalNetworkSocketBindingGate`. Both `onCapabilitiesChanged()` and `onLost()` update the candidate map and call `selectPhysicalNetworkLocked()` inside the same critical section. This closes the interval in which a network could become ineligible while remaining selected for a new native socket.

The gate captures the selected Network and a monotonically increasing generation under the shared lock, then performs `VpnService.protect()` and `Network.bindSocket()` outside the lock. It rechecks the generation and selected Network afterwards; if selection changed during the Binder operations, it returns failure so the native callback closes the stale descriptor. This avoids holding the service lock across potentially blocking Android Binder calls while still rejecting sockets bound against an obsolete snapshot.

A deterministic latch-based JVM test proves selection can progress during Binder binding and that the resulting stale socket is rejected. Additional tests cover no-network, invalid-fd, protect-failure and bind-failure paths. A Python structural regression test checks atomic candidate/selection updates, generation validation and reconnect notification outside the selection lock.

The generation check cannot migrate a socket if the physical network disappears immediately after the final validation; explicit controller reconnect remains responsible for rebuilding transport sockets.

The Android-only native socket-protector patch must continue to be checked for all four outbound socket classes (IPv4/IPv6 TCP and ephemeral UDP) and for fail-closed descriptor closure on callback failure.

## 7. Remaining implementation and measurement gates

1. Confirm CI executes the new JVM and Python regression tests successfully.
2. Confirm the JNI callback is invoked for IPv4/IPv6 ephemeral UDP and IPv4/IPv6 outbound TCP in the patched official source.
3. Confirm callback failure always closes the descriptor and never reaches connect/send.
4. Add a testable MTU policy object with explicit bounds and no silent coercion only if adaptive MTU becomes a product requirement.
5. Keep TUN MTU, outer path MTU, UDP payload ceiling and TCP MSS clamp as separate configuration/telemetry values.
6. Measure real PMTU and throughput on physical Android hardware before selecting a default.

## 8. Decision

The underlay-selection race hardening is implemented with a generation-checked snapshot and awaits CI confirmation. No TUN MTU, UDP MSS, datagram ceiling or compression/queue behavior has been changed. Empirical PMTU and throughput behavior across real Wi-Fi and cellular paths remains an open measurement task.

## 8. Where the calculated UDP MSS is actually applied

The MSS value is not just diagnostic metadata. In the pinned upstream:
- `ConnectionReceive()` computes `s->UdpAccelMss` once when it is still zero.
- `HubPaPutPacket()` takes the minimum of the hub-level TCP MSS policy, the session's configured `AdjustMss`, and the UDP-acceleration MSS when UDP acceleration is active.
- It applies that target through `AdjustTcpMssL2()` to forwarded packets.

The same MSS constraint is also considered when packets are forwarded to a destination session. Therefore the conservative 12-byte V2 difference can reduce the advertised/rewritten TCP MSS slightly; it is a conservative throughput trade-off, not an unsafe oversize allowance.

For the pinned constants, using `MTU_FOR_PPPOE = 1454`:
- IPv4 outer UDP V2 framing: exact arithmetic gives 1321 bytes; current legacy-V1-overhead arithmetic gives 1309 bytes.
- IPv6 outer UDP V2 framing: exact arithmetic gives 1301 bytes; current legacy-V1-overhead arithmetic gives 1289 bytes.

These are arithmetic results from the source constants and header sizes, not measured goodput or a recommendation to change upstream. They assume the same inner Ethernet + IPv4 + TCP header budget used by the existing function. The conservative current value should remain until an upstream-compatible test demonstrates that changing it improves throughput without fragmentation or regressions.

## 9. UDP datagram ceiling is also fixed from the same PPPoE assumption

`NewUdpAccel()` separately initializes `MaxUdpPacketSize` from `MTU_FOR_PPPOE`, subtracting the outer IP header (20 bytes for IPv4, 40 for IPv6) and UDP header (8 bytes). This is the maximum UDP payload size passed to `UdpAccelSendBlock()`; it is not derived from Android's TUN MTU or a measured path MTU.

With the pinned constant (1454):
- IPv4 outer transport: maximum UDP payload budget = 1426 bytes.
- IPv6 outer transport: maximum UDP payload budget = 1406 bytes.

The packet builder adds the SoftEther UDP framing and optional padding within that budget. If the real path MTU is lower than the PPPoE-derived 1454-byte outer packet assumption, the OS may fragment IPv4 packets or drop/black-hole oversized IPv6 packets depending on path behavior and ICMPv6 Packet Too Big delivery. This is another reason to test constrained mobile paths and not treat the TUN MTU or the TCP MSS clamp as proof that all UDP datagrams fit.

The correct adaptive design, if needed later, must distinguish:
- Android TUN MTU (inner interface packet size);
- outer physical path MTU (underlay packet size);
- UDP payload ceiling (outer path MTU minus outer IP/UDP headers);
- TCP MSS clamp (inner TCP payload size after all encapsulation overhead).

These four values are related but are not interchangeable.
