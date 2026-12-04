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
