# Iranian Split-Routing Engine Audit

Date: 2026-12-04
Branch: `feature/iran-split-routing-completion`
Audited base: `81e0db274eb9d647a0849a15babb17fa1e695d37`

## Executive decision

Do not add sing-box as a second VPN service beside the existing OpenVPN, SoftEther, and SSTP services. Android's `VpnService` is an exclusive system VPN slot for the user/profile; a second TUN-based VPN would replace the first rather than act as an in-process routing helper. sing-box's Android integration also expects to own the TUN lifecycle through its platform interface/libbox integration.

sing-box is a capable domain-aware routing core, but adopting it in VpnM as a parallel TUN is not a safe incremental change. It would be a larger architectural migration: the app would need to make sing-box the sole TUN owner and adapt the existing VPN protocols as compatible endpoints/outbounds, or replace those protocol engines. Current sing-box documentation now lists an OpenVPN Client endpoint (introduced in 1.14.0), but its documented endpoint list does not include SoftEther or SSTP. This makes an OpenVPN-only migration technically plausible, but it does not preserve VpnM's three-protocol capability without additional implementations.

The immediate safe path is to retain the current IP/CIDR routing implementation, keep domain routing visibly unavailable, and build a narrow technical proof-of-concept before choosing between (A) a unified sing-box/libbox transport architecture or (B) a custom userspace packet-routing layer. No domain-derived IP should be added to the current static bypass list as if it were reliable per-domain routing.

## Findings from the current VpnM source

### Existing IP routing

- `SplitRoutingSettings.bypassCidrs()` is the central snapshot provider used by the protocol adapters.
- It combines manually configured CIDRs with the cached Iranian IP snapshot.
- The Iranian country feed is currently gated to Android API 33+ because the IPv4/IPv6 country prefixes expand to too many positive routes on API 24–32.
- The effective CIDR snapshot is bounded at 4096 entries; an oversized snapshot is rejected as a whole rather than silently truncated.
- OpenVPN receives the snapshot through `OpenVPNService.setSplitRoutingBypassCidrs()`.
- SSTP receives it through `SstpVpnService.setSplitRoutingBypassCidrs()`.
- SoftEther converts the same CIDRs to its `Route` model.
- On API 33+, the services use Android excluded routes where applicable. On API 24–32, the shared `RoutePlanner` calculates a bounded positive-route complement.

### Existing domain components are not runtime routing

- `DomainRule` normalizes hostnames (including IDN) and implements exact/suffix matching.
- `DnsResponseParser` parses DNS responses and A/AAAA/CNAME records.
- `DomainIpMappingCache` stores bounded TTL-aware DNS observations and has a conservative shared-IP check for observed hostnames.
- `IranDomainRulesRepository` downloads, validates, hashes and atomically caches a text domain feed.
- None of these components currently intercepts device DNS, classifies new TCP/UDP flows, or controls a live TUN packet path.
- `VpnService.Builder` routes IP prefixes, not hostnames. The current Android route snapshot is static for a TUN establishment; the existing services do not expose a live per-flow domain policy hook.

Therefore, the current branch must not claim that domain rules are already bypassing the VPN.

## sing-box / V2rayNG comparison

### Why V2rayNG's pattern works

V2rayNG builds routing rules into a single proxy-core configuration. Domain rules, DNS policy and outbound selection are evaluated by the same core that owns device traffic. This is materially different from VpnM, where three independent VPN protocol implementations each establish their own Android TUN service.

### What sing-box offers

- sing-box provides a domain-aware route engine and DNS routing in one core.
- Current upstream documentation lists OpenVPN Client/Server endpoints from sing-box 1.14.0. The current documented endpoint list includes WireGuard, Tailscale, OpenConnect, OpenVPN and MASQUE; it does not list SoftEther or SSTP.
- Its Android client integration uses Android `VpnService` to create the TUN and a platform interface/libbox service to connect that TUN to the core.
- Android-specific support includes route include/exclude and package include/exclude options, but some Linux routing features are unavailable or restricted in the unprivileged Android client.
- Large route-address sets can exceed Android's practical VpnService route limits; they must not be treated as an unlimited replacement for packet-level domain rules.

### Integration risk for VpnM

A second sing-box TUN cannot simply be layered on top of one of the existing VPN services. Android permits one active VPN service per user/profile; starting another normally replaces the first. Running sing-box as a non-TUN proxy helper is not sufficient by itself, because the current OpenVPN, SoftEther and SSTP engines do not expose their tunnel as a standard sing-box outbound.

A full sing-box migration would require a transport-adapter design and protocol compatibility proof for each existing protocol. The OpenVPN endpoint is a candidate for a controlled comparison against the current ics-openvpn stack, but it must be tested against actual VPN Gate profiles (including legacy ciphers, auth options, compression, TLS settings and pushed routes). SoftEther and SSTP would still need separate compatible endpoints or retained engines that can feed traffic into the same TUN owner. No such adapter currently exists in this repository. It must not be attempted by merely adding a dependency or starting another VPN service.

## Recommended technical direction

### Phase A — preserve and harden current IP routing

1. Keep the existing CIDR implementation unchanged while evaluating domain routing.
2. Keep domain feed download/cache separate from runtime activation.
3. Preserve fail-closed behavior: uncertain domain classification stays inside the VPN.
4. Do not resolve all feed domains once at startup and convert the results into bypass CIDRs.
5. Keep IPv4 and IPv6 policy independent and test both.

### Phase B — build a small architecture spike

Create an isolated, non-release proof-of-concept with two candidate tracks:

**Track 1: sing-box/libbox as the sole TUN owner**
- OpenVPN is now a real candidate because upstream added an OpenVPN Client endpoint in 1.14.0; run a compatibility matrix against VPN Gate profiles before considering migration.
- SoftEther and SSTP are not in the current upstream documented endpoint list. Determine whether a stable adapter can be built without duplicating or forking their protocol stacks; otherwise this track cannot replace the three-engine architecture.
- Verify whether the exact VPN Gate transports can be represented as sing-box endpoints/outbounds or safely adapted without forking fragile native stacks.
- Verify Android lifecycle, network binding, DNS hijacking, route rules, IPv6, app exclusions and reconnect behavior.
- If any required protocol cannot be supported without substantial protocol rewrites, reject this track for VpnM's current product architecture.

**Track 2: retain existing VPN engines and add a userspace flow classifier**
- Prove how packets from Android TUN can be classified by domain and forwarded either to the physical network or to the existing protocol tunnel.
- Confirm whether the existing engines can provide a stable packet/TUN handoff or an outbound API. If they cannot, this track is not a small extension and must not be approximated with static routes.
- Explicitly test shared CDN IPs, CNAMEs, UDP/QUIC, DoH/DoT, hard-coded IPs, DNS cache reuse and IPv4/IPv6.

### Phase C — acceptance gates before production

No domain-routing feature is enabled by default until all of these pass:

- A matching Iranian domain goes direct.
- A nonmatching domain sharing the same CDN IP remains inside the VPN.
- A non-Iranian destination stays in the VPN.
- Both A and AAAA flows are covered or the unsupported family fails closed.
- DNS over UDP and TCP is handled; encrypted DNS limitations are documented and do not cause silent bypass.
- VPN reconnect, network switch, Wi-Fi/mobile handover and rule refresh do not leak traffic.
- Existing protocol connection and teardown lifecycle tests remain green.
- Device tests run on the supported Android API range, including Always-on/lockdown behavior.

## Immediate implementation scope

The next code change should be an isolated architecture spike and test harness, not production activation and not a second VpnService. Until the spike proves a safe integration, the user-facing state must distinguish:
- Iranian IP/CIDR bypass: available according to platform route limits.
- Iranian domain rules: downloaded/cached and ready for evaluation, but not active for traffic routing.

## References

- sing-box Android feature matrix: https://sing-box.sagernet.org/clients/android/features/
- sing-box TUN configuration and Android notes: https://sing-box.sagernet.org/configuration/inbound/tun/
- sing-box supported endpoint types: https://sing-box.sagernet.org/configuration/endpoint/
- sing-box OpenVPN Client endpoint: https://sing-box.sagernet.org/configuration/endpoint/openvpn-client/
- sing-box release notes for OpenVPN endpoint introduction: https://sing-box.sagernet.org/changelog/
- V2rayNG routing configuration source: https://github.com/2dust/v2rayNG/blob/master/V2rayNG/app/src/main/java/com/v2ray/ang/core/CoreConfigManager.kt
- V2rayNG routing/DNS context builder: https://github.com/2dust/v2rayNG/blob/master/V2rayNG/app/src/main/java/com/v2ray/ang/core/CoreConfigContextBuilder.kt


## Packet-path spike — engine integration seams (2026-12-04)

A source-level inspection was performed on the active branch after the previous audit. This narrows the custom-classifier option, but does not yet prove that arbitrary flows can be forwarded safely to both physical-network sockets and the existing VPN protocol transports.

### SoftEther

- `SoftEtherClient/.../terminal/TunTerminal.kt` owns a `ParcelFileDescriptor`, reads one IP packet at a time, and exposes an `onPacket(buffer, offset, length)` callback.
- It also exposes packet write methods back to the TUN.
- This is a usable interception seam for observing/classifying packets before they enter the SoftEther transport.
- It is **not** by itself a direct-network forwarding API. Sending an arbitrary TCP/UDP flow outside the VPN still requires a flow/transport implementation and correct return-packet handling.

### SSTP

- `sstpClient/.../terminal/IPTerminal.kt` establishes the TUN and retains input/output streams.
- The terminal exposes `readPacket(ByteBuffer)` and `writePacket(...)`, which are called by the SSTP PPP data path.
- This provides a packet boundary where a classifier could be inserted.
- Like SoftEther, it does not expose a generic direct TCP/UDP socket forwarder or a common outbound interface.

### OpenVPN

- `vpnLib/.../core/OpenVPNService.java` establishes the Android TUN in `openTun()` and returns its `ParcelFileDescriptor`.
- The descriptor is consumed by the OpenVPN process thread (`OpenVPNThread` / OpenVPN 3 management path), rather than a shared Kotlin packet loop in `OpenVPNService`.
- A Java-side packet classifier cannot be added safely by simply observing the service class; it would require a supported native-engine hook or a deliberate change to TUN ownership/descriptor handoff.
- This is a materially different integration seam from the SoftEther and SSTP Kotlin packet loops.

### Consequence

The three engines do not currently share a stable packet ingress/egress abstraction. Adding a DNS observer alone would only improve the domain-to-IP cache; it would not select an outbound for new connections. Adding an IP-to-domain lookup to the existing static route builder would still be unsafe because a shared IP can serve matching and nonmatching hostnames, and the Android route decision is destination-IP based rather than per-flow/domain based.

The custom-classifier track therefore needs an explicit **single TUN owner + transport adapters** design, or a proven per-engine packet/flow forwarding implementation. It must not be presented as a small shared utility change.

### Next proof gates

1. Build a minimal packet metadata parser for IPv4/IPv6 TCP/UDP, including fragmentation and extension-header handling, with bounded tests. It must only classify metadata and must not change routes.
2. Define a transport contract for direct sockets and VPN-bound flows, including TCP stream semantics, UDP datagrams, DNS interception, return traffic, socket protection/binding, MTU and ICMP behavior.
3. Prove one end-to-end flow on a dedicated test harness before connecting any production VPN engine.
4. Only after that proof, decide whether the same contract can be implemented for all three engines or whether a single TUN owner with protocol adapters is required.

Until these gates pass, production behavior remains unchanged and unknown traffic remains VPN-routed.

## Packet metadata parser spike — implementation update (2026-12-04)

The first isolated packet-parser milestone is now implemented in
`routingCore/IpPacketMetadataParser.kt` with JVM tests.

- Parses IPv4 and IPv6 source/destination addresses and TCP/UDP ports.
- Handles IPv4 options by honoring IHL, IPv4 first/non-initial fragments, and
  IPv6 Hop-by-Hop, Routing, Destination Options, AH and Fragment headers.
- Non-initial fragments deliberately expose no ports.
- Unknown upper-layer protocols are reported as `OTHER`; malformed or
  unsupported extension chains are rejected rather than guessed.
- The parser is pure Kotlin/JVM code. It does not open sockets, inspect TLS
  SNI/QUIC, forward packets, own a TUN, or select a direct/VPN outbound.

The split-routing master switch now defaults to **OFF** consistently in the
settings UI, routing snapshot provider and first-run bootstrap. This aligns
runtime behavior with the design's fail-safe requirement: with a fresh install,
the default path remains the selected VPN. The Iranian IP source may be opted
into by the user after enabling split routing.

The domain feed repository is implemented as a validated cache component, but
it is not yet connected to startup/settings or a live packet classifier. No
domain-based bypass is active. A DNS-to-IP observation is not sufficient proof
that a given flow belongs to a domain when CDN addresses are shared. The next
milestone must correlate each flow with reliable domain context and demonstrate
that an Iranian hostname and a non-Iranian hostname sharing one address receive
different outbound decisions. Until then, domain traffic and uncertain traffic
must remain VPN-routed.

This milestone is an architecture/test spike only; it does not change any of
the three production VPN engines or their TUN ownership.


## Per-flow route policy proof — implementation update (2026-12-04)

A small pure-JVM policy seam has been added in `routingCore/DomainRoutePolicy.kt`.
It accepts the hostname already attributed to an individual flow and returns
`DIRECT` only when that hostname matches an enabled Iranian domain rule.
Missing, blank, malformed, or unmatched hostname context always returns
`VPN`. Unit tests cover two different hostnames that may share one CDN IP and
verify that their decisions remain independent.

This is intentionally not connected to packet forwarding. The policy does not
claim to discover the hostname of an arbitrary encrypted flow. A production
adapter still needs a reliable, per-flow attribution source; a DNS cache lookup
by destination IP is insufficient, especially when multiple names share an
address or when DNS is encrypted/bypassed.

### Confirmed current SoftEther packet path

A direct source trace of `ConnectionController.startDataForwarding()` confirms
that every packet read by `TunTerminal` is currently passed to
`client.send(buffer, offset, length)`, i.e. into the SoftEther VPN transport.
The existing callback is an interception/observation seam, but it has no
alternate direct-network return path. The reverse path writes received packets
back into TUN. Consequently, inserting a domain decision before `client.send`
would drop or strand DIRECT packets unless a complete TCP/UDP flow forwarder
and reverse-packet implementation were added.

SoftEther's existing split-routing implementation is instead destination-CIDR
based at TUN construction time: it subtracts bypass CIDRs from positive routes
on API 24–32 and uses Android `excludeRoute()` on API 33+. That OS route choice
cannot distinguish two hostnames that resolve to the same IP.

### Implementation boundary

- Do not treat `DomainIpMappingCache.isAddressSafeToBypass()` as proof of
  per-flow hostname identity. It can reject observed mixed-domain addresses,
  but cannot account for an unobserved hostname using the same CDN address.
- Do not connect `DomainRoutePolicy` to production until a transport adapter
  can honor both DIRECT and VPN decisions without packet loss, routing loops,
  or leaks.
- A credible next prototype needs a controlled TUN harness that can establish
  one TCP and one UDP flow on each outbound, deliver return traffic, and prove
  correct isolation for two hostnames sharing an address. It must also test
  fragments, IPv4/IPv6, DNS over TCP, network changes, and fail-closed behavior.
- OpenVPN remains a separate integration problem because its engine owns the
  TUN descriptor through its process thread; it cannot simply reuse the
  SoftEther/SSTP Kotlin callback.


## Exact-flow evidence gate — implementation update (2026-12-04)

The next pure-JVM milestone adds `IpFlowKey`, `FlowDomainEvidence`, and
`FlowRoutePolicy` in `routingCore/FlowRoutePolicy.kt`.

- The flow key includes IP version, transport, source/destination addresses,
  and source/destination ports. A destination IP alone cannot identify a flow.
- The policy accepts only evidence explicitly bound to that exact five-tuple.
  It rejects missing ports, fragmented packets, unsupported transports,
  mismatched tuples, malformed hostnames, empty rule sets, future timestamps,
  and expired evidence.
- A matching, valid hostname can return DIRECT; every other case returns VPN.
- Tests cover a matching flow, a different flow using the same possible CDN
  destination, stale/future evidence, malformed and unmatched names, missing
  evidence, fragments, and unsupported transports.

This is still a policy contract, not a hostname discovery mechanism. No code
currently produces trustworthy per-flow hostname evidence from live traffic.
In particular, the DNS cache is not an acceptable producer: an IP-to-domain
association cannot safely bind a new connection to one hostname on a shared
CDN. A future producer must demonstrate exact flow attribution (including
stream reassembly / TLS or QUIC hostname visibility where applicable) and
must fail closed when ECH, encrypted DNS, ambiguity, or timing prevents it.

The new policy is not connected to SoftEther, SSTP, or OpenVPN and cannot
forward packets. The successful CI run for the preceding commit built both
debug and signed ARM64 release APKs, but those APKs predate this exact-flow
policy commit. A fresh CI run is required before treating any artifact as
representative of this milestone.

## Cross-engine packet-path verification — SSTP and OpenVPN (2026-12-04)

A follow-up source trace was completed to determine whether the existing Kotlin packet seams can be reused across engines.

### SSTP packet path

- `sstpClient/.../terminal/IPTerminal.kt` owns the TUN descriptor and exposes `readPacket(ByteBuffer)` and `writePacket(...)`.
- `sstpClient/.../io/OutgoingManager.kt` reads IP packets from that terminal, identifies IPv4/IPv6 PPP protocol, wraps them in SSTP data frames, and sends them through `sslTerminal.send(...)`.
- The receive side is a separate PPP/SSTP path that eventually writes IP packets back through the IP terminal.
- This is a viable observation/interception point, but the current code still has only one VPN outbound. It does not implement direct TCP/UDP socket forwarding, per-flow socket protection/binding, packet synthesis, or return-path translation.

### OpenVPN packet path

- `vpnLib/.../core/OpenVPNService.java` creates the Android TUN in `openTun()`, applies include/exclude CIDR routes, and returns the descriptor.
- The descriptor is handed to the OpenVPN engine process path (`OpenVPNThread` / native OpenVPN executable). The Java service does not read and dispatch each IP packet.
- A Java/Kotlin classifier inserted in the service would therefore not see the live packet stream. A real integration requires an explicit supported native callback/engine modification or a deliberate TUN ownership redesign.

### Verified integration matrix

| Engine | Live packet seam in current code | Existing VPN outbound | Direct per-flow outbound + return path |
|---|---|---|---|
| SoftEther | Kotlin TUN read callback in `TunTerminal` / `ConnectionController` | `client.send(...)`, reverse receive writes to TUN | Not implemented |
| SSTP | Kotlin `IPTerminal.readPacket/writePacket` via `OutgoingManager` | PPP/SSTP over `sslTerminal` | Not implemented |
| OpenVPN | Native engine owns the TUN descriptor | Native OpenVPN process | No Java-side packet seam; not implemented |

### Engineering decision

There is no shared, production-ready packet dispatcher across these three engines. SoftEther and SSTP expose Kotlin packet boundaries but still require a complete direct-flow transport and return-path implementation. OpenVPN has a fundamentally different descriptor ownership model. A shared policy object alone cannot solve these differences.

The next safe implementation milestone is therefore a **standalone transport-adapter proof**, kept outside production engine wiring:
1. Define an adapter contract for packet ingress, VPN forwarding, direct socket lifecycle, reverse packet delivery, DNS handling, cancellation, MTU and ICMP behavior.
2. Implement a controlled TUN test harness for one TCP flow and one UDP flow, with both DIRECT and VPN-bound paths and observable return packets.
3. Add shared-CDN tests where two hostnames resolve to the same address but retain independent flow identities.
4. Add failure tests for fragments, IPv6, QUIC, encrypted DNS, ECH, timeouts, network handover and adapter shutdown.
5. Only after this passes, implement engine-specific adapters and prove all three engines independently. Do not enable the setting or advertise domain routing before all supported engines meet the same acceptance criteria.

This milestone is intentionally documentation and architecture verification only. It does not modify the three VPN engines, change TUN ownership, or enable domain-based bypass. The safe default remains VPN for every unclassified flow.

## Candidate packet-forwarding library review — HevSocks5Tunnel (2026-12-04)

A maintained Android-capable userspace forwarding candidate was reviewed: `heiher/hev-socks5-tunnel`.

### What it can provide

- IPv4 and IPv6 packet handling.
- TCP stream forwarding and UDP datagram forwarding.
- Android NDK integration and a JNI API that accepts an existing TUN file descriptor.
- MIT license, subject to preserving upstream copyright/license notices.
- The upstream project documents Android use and publishes Android ABI release assets.

### Critical boundary

HevSocks5Tunnel is a **TUN-to-SOCKS5 forwarder**. It is not an adapter for arbitrary VPN protocol engines. It expects a SOCKS5 server as its upstream. VpnM's current SoftEther, SSTP and OpenVPN integrations do not expose a generic SOCKS5 endpoint or a common per-flow outbound interface.

Consequently, adding HevSocks5Tunnel alone would not make Iranian flows direct while other flows use the existing VPN. It would only move traffic from TUN to a SOCKS5 endpoint. A second VPN service/TUN must not be started to fake that endpoint.

### Candidate decision

Keep HevSocks5Tunnel as a **candidate component for a future single-TUN packet-forwarding layer**, not as a production dependency yet. Before vendoring or adding its native binaries, prove both upstreams independently:

1. **DIRECT upstream:** a local SOCKS5 endpoint whose sockets are explicitly protected from the VPN and bound to the intended physical Android network; verify no VPN routing loop and correct behavior after Wi-Fi/mobile handover.
2. **VPN upstream:** a SOCKS5 endpoint whose TCP and UDP traffic is genuinely carried by the already-connected selected VpnM engine, without establishing another Android VPN or changing the existing protocol's TUN ownership.

The second proof is currently the blocker. A local SOCKS5 server that simply uses ordinary app sockets would normally follow Android's active VPN routing and can loop back into the same TUN. A protected socket would instead use the physical network and would not be VPN-bound. Neither behavior is a valid VPN upstream by itself.

### Revised next experiment

Do not integrate the library into the app yet. First build a small isolated Android instrumentation prototype that:
- Starts a local SOCKS5 test endpoint and verifies TCP CONNECT and UDP ASSOCIATE behavior through HevSocks5Tunnel using a test TUN.
- Tests socket protection and explicit Network binding for the DIRECT upstream.
- Separately tests whether a SOCKS5 upstream can be carried through each existing engine without taking ownership of a second TUN. If no supported engine API exists, record that engine as unsupported rather than routing around the limitation.
- Captures packet counters and return traffic, and fails the test on loops, missing replies, or fallback to the wrong network.

No Hev dependency, native library, Android service, or production packet path has been added in this commit. Existing VPN engines and the safe VPN default remain unchanged.

Upstream reference: https://github.com/heiher/hev-socks5-tunnel
## SoftEther split-transport spike — proposed single-TUN fan-out (2026-12-04)

A deeper review of the current SoftEther data path and the upstream Hev Android JNI contract identified a possible prototype architecture that does **not** require replacing SoftEther or establishing a second Android VPN.

### Existing SoftEther seams (confirmed in source)

- `ConnectionController.startDataForwarding()` owns the single TUN read callback.
- Each packet currently goes directly to `client.send(buffer, offset, length)`.
- A separate receive coroutine drains `client.receiveBatchWithEvent(...)` and writes every received packet back through `TunTerminal`.
- `SoftEtherClient` exposes slice-based send, batched receive, and native socket-FD access. Its VPN transport sockets are protected by `VpnService.protect()` before TUN establishment.
- The controller currently has no per-flow direct socket transport, TCP state machine, UDP relay, or packet reinjection API beyond writing complete IP packets to the TUN.

### Candidate fan-out architecture

Prototype only, behind a test harness and disabled by default:

1. Keep the Android VPN TUN owned by `SoftEtherVpnService` / `ConnectionController`.
2. The TUN reader parses each packet and asks `FlowRoutePolicy` for a decision. Missing or ambiguous domain evidence remains VPN.
3. VPN decisions continue through the existing `client.send(...)` path, unchanged.
4. DIRECT decisions are sent to a **separate packet channel** consumed by HevSocks5Tunnel, rather than to the Android VPN TUN descriptor itself. A Unix `SOCK_DGRAM` socketpair is a candidate because it preserves packet boundaries and can provide a bidirectional packet channel; its compatibility with Hev's Android implementation must be experimentally verified before use.
5. Hev's configured SOCKS5 upstream is a local SOCKS5 relay owned by the app. That relay opens TCP/UDP sockets only after explicitly protecting them from the VPN and binding them to the selected physical Android `Network`. It must fail closed if protection or binding fails.
6. Packets synthesized by Hev for DIRECT flows return through the packet channel and are written to the original Android TUN. VPN receive packets continue to be written through the existing path. A shared serialized TUN writer is required so the two return paths cannot interleave or race.
7. The flow decision must be pinned for the lifetime of a flow. No packet in an established flow may switch between DIRECT and VPN because later evidence changes.

### Critical feasibility checks before coding

- Confirm Hev accepts a packet-oriented file descriptor such as a connected Unix datagram socket, not only an Android/Linux TUN fd with TUN-specific ioctls or assumptions. The upstream Android JNI currently accepts one integer fd and runs a blocking TUN-to-SOCKS5 loop; this is not proof of socketpair compatibility.
- Implement and test a local SOCKS5 server with TCP CONNECT and UDP ASSOCIATE. Every outbound socket must be protected and explicitly bound to the current physical Network before connect/send. UDP relay association, DNS resolution, IPv6 and network handover need separate tests.
- Ensure the local SOCKS5 server's own listener/accepted sockets do not recurse through the VPN. The upstream socket must be direct-only; never silently fall back to an unprotected socket.
- Verify the packet channel preserves packet boundaries, backpressure, shutdown and full-duplex return delivery. No packet may be dropped silently when the direct side is congested.
- Add a single TUN writer abstraction and serialize VPN and DIRECT return packets.
- Keep the DIRECT classifier fail-closed. DNS-to-IP association alone remains insufficient for shared CDN addresses. Until reliable hostname-to-exact-flow evidence exists, the prototype must use synthetic test evidence only.

### Explicit scope of the next proof

The first spike should test the **transport fan-out only**, using synthetic flow decisions:
- one synthetic TCP flow goes through the Hev -> local SOCKS5 -> protected physical Network path and receives a valid reply;
- one synthetic UDP flow goes through UDP ASSOCIATE and receives a valid reply;
- one VPN-classified flow continues through the existing SoftEther `client.send/receive` path;
- shared-destination flows retain independent route decisions;
- socket protection failure, missing physical Network, relay failure, channel closure and handover all fail closed.

This does not yet implement production domain routing. It is a feasibility design, not an enabled code path. No new native dependency, TUN owner, route, service, or packet-forwarding behavior is introduced by this document update.

## Hev packet-channel compatibility source review — 2026-12-04

The upstream implementation was inspected beyond the JNI signature. This narrows the socketpair question from an assumption to a source-level compatibility result:

- Android JNI passes the supplied descriptor unchanged to `hev_socks5_tunnel_main(..., fd)`; the worker thread does not duplicate or reinterpret it.
- For an externally supplied descriptor, `tunnel_init()` calls `ioctl(fd, FIONBIO, ...)`, assigns it to `tun_fd`, and calls `hev_tunnel_set_offload(tun_fd, offload)`.
- On Linux/Android, `hev_tunnel_set_offload()` probes `TUNGETIFF`. If that ioctl fails, it returns immediately with `tun_vnet_hdr_sz = 0` and plain-packet mode. It does not reject the external descriptor.
- The actual packet loop uses `hev_task_io_read()` to read one packet into an MTU-sized buffer; reverse packets use `write()` for a single pbuf or `writev()` for a chained pbuf. The event loop registers the descriptor with `hev_task_add_fd(..., POLLIN)`.
- A connected Unix `SOCK_DGRAM` socketpair provides message boundaries and supports poll/read/write/writev. This matches the packet-oriented operations used by Hev when virtio-net/TUN offload probing falls back to plain packets. A datagram socketpair therefore appears source-compatible as an external packet fd; unlike a stream socket, it does not merge adjacent IP packets.

### Result and remaining runtime gates

**Source-level compatibility: supported in principle; Android runtime proof is still required.** This does not yet prove the prototype works on Android. Before integrating it, the instrumentation spike must verify:
1. `socketpair(AF_UNIX, SOCK_DGRAM | SOCK_NONBLOCK | SOCK_CLOEXEC)` is available on the minimum supported Android API/device and the JNI library accepts one endpoint.
2. A packet written on the app endpoint is received by Hev as exactly one intact packet, and a Hev-generated reverse packet arrives as exactly one datagram on the peer endpoint.
3. MTU-sized packets, IPv4/IPv6, queue saturation, poll wakeup, descriptor shutdown and Hev stop/restart all behave correctly.
4. The configured MTU is enforced by the packet adapter. Do not enable GSO/CSUM offloads on the socketpair; keep plain packet mode.
5. The app closes both endpoints only after the Hev worker has stopped and joined.

No socketpair, native library, SOCKS5 relay, or production packet forwarding has been added to VpnM by this review. The direct path remains disabled and all production traffic continues to use the existing VPN path unless the user explicitly changes settings that are currently inactive.

## Hev external-fd lifecycle and Android integration review — 2026-12-04

The upstream heiher/hev-socks5-tunnel Android implementation was reviewed at source level, including src/hev-jni.c, src/hev-main.c, src/hev-socks5-tunnel.c, and src/hev-tunnel-linux.c.

### Confirmed integration contract

- The upstream Android JNI entry point is hev/htproxy/TProxyService and exposes TProxyStartService(configPath, fd), TProxyStopService(), TProxyIsRunning(), and TProxyGetStats().
- TProxyStartService starts one process-global worker thread. Hev uses process-global tunnel, lwIP, task-system, and statistics state; only one Hev instance may run at a time in this process.
- For an externally supplied descriptor, Hev calls ioctl(fd, FIONBIO, ...), stores the descriptor as tun_fd, and probes TUNGETIFF for offload support. A failed TUNGETIFF probe falls back to plain-packet mode; it does not reject the external descriptor.
- tunnel_fini() treats an externally supplied descriptor as caller-owned: it clears internal offload state and sets its internal tun_fd to -1, but does not close the descriptor. The app must keep both socketpair endpoints alive until TProxyStopService() has returned, then close them itself.
- TProxyStopService() requests Hev shutdown and joins the worker thread. Stop/join must complete before either endpoint is closed or reused.
- The upstream Android JNI wrapper sets is_running when the worker is created, before the worker has reported that configuration parsing and tunnel initialization succeeded. Therefore TProxyIsRunning()==true is not a readiness guarantee. A production adapter must expose a separate initialized/failed state (or add a JNI readiness/error callback) before it starts feeding packets.
- The external fd is consumed with packet-oriented read/write/writev and poll. The Android instrumentation test now also checks the exact FIONBIO ioctl used by Hev and verifies TUNGETIFF fails harmlessly for a socketpair. The user's successful device run established packet boundaries and full-duplex behavior; this added check closes the next source-derived compatibility gap after CI and a later device rerun.
- Upstream publishes an Android AAR and per-ABI libraries. Version 2.20.0 is a stable tagged release; snapshot is moving. The GitHub release metadata reports AAR SHA-256 ae8a2e96b80b4eccccd037805a4bb4a278090c89dbcae8bc6fcb7634e9a255b9 (617,551 bytes), and the arm64-v8a standalone library SHA-256 88b67182d6db79e880fa9a5aee850cf9ebf094efa56cb42d195ee0308085dd42. Pin the version and verify the AAR checksum before packaging; preserve the MIT license and notices.

### Required local SOCKS5 relay contract

- Hev connects to a loopback SOCKS5 endpoint. The relay is the only component allowed to create direct outbound sockets.
- Every relay TCP and UDP socket must be created unconnected, passed to VpnService.protect(fd), then bound to the selected physical Android Network before connect/send. Failure at either operation closes the socket and rejects the flow; there is no fallback to an unprotected socket.
- The VPN service currently protects SoftEther transport sockets, but does not yet provide a reusable protected-and-network-bound socket factory for relay sockets. Physical-network selection and handover still need implementation and tests.
- SOCKS5 TCP CONNECT and UDP ASSOCIATE are separate requirements. UDP ASSOCIATE must preserve the SOCKS5 UDP header, relay endpoint, target address type, fragmentation rules, and datagram boundaries; it must not be approximated by TCP CONNECT.
- The loopback relay must bind only to 127.0.0.1/::1, use an app-owned port, and accept only the in-process Hev client. It must not accept unauthenticated LAN connections.

### Next proof sequence (still no production routing)

1. Pin and import upstream Hev 2.20.0 for supported ABIs, verify native library loading and MIT notices, and add a dedicated wrapper with explicit READY/FAILED/STOPPED lifecycle.
2. Add a hermetic Android instrumentation test that starts Hev on one socketpair endpoint against a local fake SOCKS5 server. Feed synthetic IPv4 TCP SYN and UDP datagrams through the peer endpoint; assert the SOCKS5 server receives the corresponding CONNECT/UDP ASSOCIATE traffic and replies return through Hev as intact packets.
3. Add failure tests for malformed config, closed endpoint, relay unavailable, stop during startup, queue saturation, MTU overflow, and repeated start/stop.
4. Only after those pass, implement the protected physical-network relay and test Wi-Fi/mobile handover. Production route decisions remain fail-closed and DIRECT remains disabled until exact-flow hostname evidence is available.

### Existing SoftEther network plumbing audit

The current SoftEther Android module was checked directly in its upstream source:

- SoftEtherVpnService's ConnectivityManager callback currently forwards only a boolean to ConnectionController; it discards the Network object supplied by onAvailable/onLost.
- VPN establishment calls Builder.setUnderlyingNetworks(null), which delegates underlying-network selection to Android rather than retaining an explicit physical Network handle for the proposed relay.
- ConnectionController protects SoftEther's own native TCP/RUDP/NAT-T descriptors with VpnService.protect(), but does not call Network.bindSocket() for them or expose a reusable socket-binding abstraction.
- Therefore the current code proves that SoftEther transport sockets bypass the TUN, but it does not yet prove that arbitrary relay sockets can be pinned to the intended Wi-Fi/mobile Network. This must not be inferred from protect() alone.
- Before coding the relay, determine how the service will obtain the active physical Network while its VPN is the default network. A default-network callback can report the VPN itself; blindly binding relay sockets to that handle risks recursion. The selected handle must be confirmed as non-VPN and INTERNET-capable, and invalidated on loss/handover.
- Proposed fail-closed sequence for each newly created outbound socket: create unconnected socket; obtain its FileDescriptor; require VpnService.protect(fd)==true; require selectedPhysicalNetwork.bindSocket(fd) to succeed; only then connect/send. Never reuse a socket across a physical-network handover unless the platform guarantees its binding remains valid; simplest safe behavior is to close and recreate relay sockets.

