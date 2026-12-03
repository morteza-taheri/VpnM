# Split Routing Design

Status: implementation in progress on `feature/split-routing-v2rayng-style`. CIDR routing is integrated into all three engines; domain-to-IP routing and device verification remain open.

## Goal

Provide an opt-in, V2rayNG-style split-routing feature so Iranian destinations can bypass the VPN while all other traffic continues through the selected VPN protocol. With the feature disabled, the existing routing behavior must remain unchanged.

## Scope and user-facing controls

The first release should expose a compact settings entry with:

- Master switch: bypass Iranian destinations.
- Domain rules: built-in `.ir` suffix rule, user-entered domains, and imported domain lists.
- IP rules: Iranian IPv4 and IPv6 CIDR lists, plus user-entered CIDRs.
- Rule sources: enable/disable each source independently; show last successful update and active rule counts.
- Manual refresh and a clear indication when cached rules are being used.

The built-in domain suffix is a convenience rule, not a substitute for the curated domain list. Matching must be label-boundary aware: `example.ir` matches `www.example.ir`, but `not-ir.example` and `example.ir.attacker.test` do not.

## Architecture

### 1. Shared routing core

Create a small shared module with no dependency on the app module. It owns:

- Normalized domain-rule parsing and matching.
- IPv4/IPv6 CIDR parsing, validation, canonicalization, and deduplication.
- A versioned routing snapshot containing enabled sources and the effective rule sets.
- Route-complement calculation for Android versions where `VpnService.Builder.excludeRoute` is unavailable.

The app owns settings UI, persistence, source downloads, cache validation, and publishing an immutable routing snapshot to the VPN engines. VPN engine modules must not depend on the app module.

### 2. Rule source and cache layer

Use independently switchable source definitions. Initial candidates:

- Built-in `.ir` domain suffix.
- `https://github.com/chocolate4u/Iran-v2ray-rules` (verify exact raw files, formats, update cadence, and licensing before enabling by default).
- A curated Iranian IPv4/IPv6 CIDR source, selected only after validating provenance and format.
- User-managed domain/CIDR entries.

Downloads must have bounded response sizes and timeouts, validate syntax and minimum sanity thresholds, and only replace the last-known-good cache after the entire new snapshot passes validation. A failed refresh must not erase or partially apply the previous snapshot. Persist source URL, content hash, fetched-at time, and parser/schema version. Do not silently treat a failed or empty response as a valid empty ruleset.

### 3. Runtime route application

The routing snapshot is applied when each VPN TUN interface is built:

- OpenVPN: integrate with its existing positive/negative route model. On API 33+, use native excluded routes where supported. On API 24–32, calculate the positive-route complement rather than assuming excluded routes are honored by Android.
- SoftEther: apply the same effective route set in `buildTun`, preserving its existing IPv4/IPv6 routes and app exclusions.
- SSTP: inspect the actual `IPTerminal` / PPP address-and-route negotiation path. Add the same policy at the point where the SSTP TUN builder receives negotiated routes; do not change PPP negotiation semantics.

A shared policy must preserve server-provided routes and existing local-network exclusions. Route merging must be deterministic, deduplicated, and bounded to avoid excessive route counts.

### 4. Domain-to-IP handling

Android's `VpnService.Builder` routes IP prefixes, not hostnames. Therefore domain rules cannot be implemented by simply passing domain names to the TUN builder.

The first implementation must include a DNS-aware component that observes DNS answers for matching domains and adds the resulting host routes to the bypass set. It must account for A and AAAA answers, TTL expiry, CNAME chains, cache bounds, and VPN reconnects. It must not claim complete domain coverage for traffic that bypasses the system resolver (for example, app-managed DoH/DoT) or for hard-coded IP destinations.

Do not implement domain rules as a one-time startup DNS lookup. If a reliable DNS interception/update mechanism cannot be integrated without destabilizing existing VPN engines, ship CIDR routing first and keep domain routing visibly marked as unavailable rather than pretending it works.

### 5. Fail-safe behavior

- Master switch defaults to OFF.
- OFF means no changes to current routes, DNS, or connection behavior.
- Missing, invalid, stale, or unavailable rule sources must not block VPN connection.
- Never install a partial ruleset after parse failure.
- Cap the number of routes and DNS-derived host entries.
- Log counts and source identifiers, not sensitive browsing history or full queried hostnames.
- Always preserve the ability to turn the feature off and reconnect using the existing route behavior.

## Compatibility and limitations

- Android API 33 introduced `excludeRoute`; lower Android versions require route-complement generation for full-tunnel configurations.
- CIDR bypass is deterministic at the IP layer but can bypass unrelated services hosted on shared/CDN IP addresses.
- Domain bypass is best-effort when based on DNS answers; shared IPs, encrypted DNS, cached answers, and direct-IP connections limit precision.
- IPv4 and IPv6 must be handled independently. An IPv4-only ruleset must not accidentally cause IPv6 traffic to leak outside the VPN.
- Always-on VPN / lockdown can prevent excluded traffic from reaching the underlying network; test and document this explicitly.

## Test plan

1. Unit tests for domain normalization, label-boundary matching, IDN handling, malformed entries, CIDR canonicalization, overlap/containment, and route complement.
2. Source tests for bounded downloads, parser failures, hash/version metadata, atomic cache replacement, and last-known-good fallback.
3. Route-policy tests for IPv4-only, IPv6-only, dual-stack, full-tunnel, split-tunnel, server routes, and Android API 24/32/33 behavior.
4. Engine tests verifying disabled mode produces byte-for-byte equivalent route inputs where feasible.
5. Device tests on OpenVPN, SoftEther, and SSTP: Iranian IP destination direct, non-Iranian destination through VPN, IPv4 and IPv6 behavior, reconnect, source refresh failure, and Always-on/lockdown behavior.

## Delivery sequence

1. Add shared routing core and exhaustive JVM unit tests.
2. Add source repository, parser, validation, and last-known-good cache.
3. Integrate CIDR route policy in OpenVPN, SoftEther, and SSTP independently.
4. Add the settings screen and source-management UI.
5. Implement DNS-aware domain bypass only after the DNS path is proven for all supported engines; otherwise ship the CIDR portion first and disclose the domain limitation.
6. Run CI and protocol-specific device verification before enabling the feature in a release.

## Current implementation notes

- The active Iranian IP feed is ipverse/country-ip-blocks (country/ir/ipv4-aggregated.txt and country/ir/ipv6-aggregated.txt), CC0-1.0. The current feed contains 1,750 IPv4 and 577 IPv6 prefixes.
- The country-wide complement currently expands to approximately 8,203 IPv4 and 4,439 IPv6 positive routes. This exceeds the 1,024-route planner bound on API 24-32, so the country feed is gated to API 33+; manual CIDRs remain subject to the normal bound.
- The Chocolate4U domain list is a text feed using domain: entries, but it is not yet activated. The repository's .dat files are binary V2Ray rule assets and are not parsed by this app.
- Settings changes are read when a new tunnel is built. Existing live tunnels are not modified in place.
- The DNS parser exposes A/AAAA answers, CNAME edges, and each CNAME edge TTL. The bounded mapping cache expires a mapping at the minimum TTL across its CNAME chain and final address answer.
- The mapping cache records both matching and non-matching DNS questions. Its `isAddressSafeToBypass` helper returns true only when every currently observed hostname for an address matches an enabled rule. This is a conservative guard against observed shared-CDN collisions, not a proof that an unobserved hostname will not share the address.
- The DNS parser/cache are not connected to a DNS interception path or packet classifier in any VPN engine. Therefore domain rules remain unavailable at runtime; do not advertise them as active.
- Device tests, Always-on/lockdown checks, and full CI verification are still outstanding.
