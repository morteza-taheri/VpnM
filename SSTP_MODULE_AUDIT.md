# MS-SSTP Module Audit

Date: 2026-12-12  
Repository: `morteza-taheri/VpnM`  
Audit branch: `audit/sstp-module-wiring`  
Base: `main` at `156debe9f3bd2f3122921d7bb00b72a41b9a88cd`

## Scope

This audit follows the MS-SSTP implementation from server discovery and persistence through manual/automatic connection, the Android VPN service, TLS/SSTP/PPP negotiation, TUN routing, traffic reporting, teardown, and CI coverage. The audit branch is isolated. No changes are made to `main` or `feature/softether-native-engine`.

## Wiring map

1. **Discovery and server data**
   - Server source parsing and protocol normalization populate the SSTP capability, its own TCP port, and port provenance.
   - `VPNGateConnection` carries `sstpPort` and `sstpPortSource`; `sstpConnectPort` derives a dialable port only from SSTP's own state.
   - `VPNGateItem` persists the same fields in Room. Migration 4→5 promotes legacy SSTP-capable rows to the protocol default, rather than borrowing OpenVPN or SoftEther ports.
   - `VpnConnectionMapper` copies the SSTP fields from normalized source records.
2. **UI and manual connection**
   - `DetailScreen` exposes the SSTP protocol option and capability badge.
   - `DetailActivity` obtains Android VPN consent, writes the module's SharedPreferences contract, applies split-routing settings, and starts `SstpVpnService`.
   - Manual connection also writes excluded-app choices, IPv6/ULA settings, credentials, and the selected SSTP port.
3. **Auto Mode**
   - `AutoModeProtocol.MS_SSTP` carries the SSTP-specific port eligibility rule.
   - `AutoModeEngine` carries SSTP capability and port provenance into candidates.
   - `AndroidConnectionAdapter` resolves the hostname, writes the same service preferences, applies split-routing, and starts the same `SstpVpnService`.
   - Disconnect orchestration includes SSTP alongside OpenVPN and SoftEther.
4. **Android module/service**
   - `app` includes `:sstpClient`; the module manifest contributes the VPN service declaration to the merged application manifest.
   - `SstpVpnService` owns foreground-service lifecycle, notification, reconnection, session generation, connection state, and traffic counters.
   - `Controller` sequences TLS, SSTP control, PPP LCP, authentication, IPCP/IPv6CP, TUN establishment, packet managers, and teardown.
5. **Protocol/data plane**
   - `SSLTerminal`: TCP/proxy setup, TLS engine, certificate trust and hostname verification, SSTP HTTP setup, encrypted record I/O.
   - `SstpClient`: SSTP call negotiation, echo/control messages, compound MAC, disconnect/abort.
   - PPP clients: LCP, PAP/CHAP/MS-CHAPv2/EAP-MSCHAPv2, IPCP and IPv6CP.
   - `IPTerminal`: VPN TUN, DNS, IPv4/IPv6 addresses, included/excluded routes and per-app routing.
   - `IncomingManager` and `OutgoingManager`: PPP/SSTP framing and TUN packet transfer.
6. **Status and diagnostics**
   - `NetworkObserver` publishes assigned tunnel IP, TLS/routing diagnostics and network changes.
   - `SstpVpnService` publishes live/persisted traffic; Detail and Status screens consume the service's state and counters.
   - `SplitRoutingSettings.applySstp` supplies the bypass CIDRs to the SSTP service; the TUN route planner handles Android 13+ exclusions and the API 24–32 complement path.

## Findings and changes on this branch

### Fixed: manual SSTP path did not use the DNS-over-HTTPS resolver

Auto Mode resolved the SSTP hostname using `SstpHostResolver`, but the manual Detail connection path did not. Manual connects could therefore still fail on poisoned system DNS while Auto Mode used the resolved IP.

**Change:** manual connections now resolve using the same resolver before starting the service, preserve the hostname for TLS identity/SNI, and write the resolved address to `HOME_HOSTNAME_IP`.

### Fixed: stale resolved IP could survive a manual server change

The Auto Mode path overwrote `HOME_HOSTNAME_IP` on every attempt, including with an empty value. The manual path previously did not write this preference, so a previous Auto Mode address could be reused for a different server.

**Change:** manual connection always overwrites the preference with the current resolution or an empty string. An attempt-generation guard prevents a late DNS result from starting a tunnel after the user cancels or changes the server.

### Fixed: SSTP transport socket was protected too late

`SSLTerminal` called `VpnService.protect(socket)` only after TCP connect, TLS handshake and SSTP HTTP setup. That is too late when another VPN is already active: the initial SSTP transport connection may be routed into the existing VPN.

**Change:** the socket is now protected before its TCP connect (including the proxy socket path), and a failed `protect()` result fails closed. The socket is assigned to the owner field before connect so setup failure cleanup can close it.

### Fixed: missing Android 14+ special-use foreground-service subtype

The app targets SDK 37 and the SSTP VPN service declares `foregroundServiceType="specialUse"`, but its manifest did not declare `android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE`. The sibling SoftEther service already declares this property.

**Change:** the SSTP service manifest now declares the subtype as `vpn`, matching the service's actual foreground use.

### Fixed: Auto Mode did not carry excluded applications into SSTP

Manual SSTP populated `ROUTE_EXCLUDED_APPS` from the app's excluded-app table, while Auto Mode explicitly wrote an empty set. That made the same SSTP tunnel apply different per-app routing depending on how it was started.

**Change:** Auto Mode now reads the same excluded-app table and passes that package set to the SSTP service. The module continues to filter the app's own package before applying disallow rules.

### Fixed: proxy mode no longer performs an unnecessary direct DNS lookup

The SSTP transport ignores `HOME_HOSTNAME_IP` when an HTTP proxy is enabled and asks the proxy to connect to the original hostname. Resolving the target directly first was unnecessary and could disclose the destination outside the configured proxy path.

**Change:** manual and Auto Mode now skip system DNS/DoH resolution when the SSTP proxy setting is enabled, and the stored address is overwritten with an empty value for that attempt.

### Hardened: public DNS answer validation

The resolver rejected private, loopback, link-local and multicast addresses, but convenience flags alone do not reject all special-purpose IPv4 ranges.

**Change:** shared CGNAT, IETF protocol assignment, documentation, benchmarking, deprecated relay and reserved ranges are now rejected. Unit coverage was added for these ranges.

### Improved: CI coverage

The app unit-test task does not execute sibling library-module tests. The Android CI workflow now explicitly runs `:sstpClient:testDebugUnitTest` with routing-core and SoftEther tests.

## Existing safeguards confirmed during review

- SSTP port selection is independent from OpenVPN TCP/UDP and SoftEther TCP/UDP ports.
- Port provenance distinguishes explicit, default and unknown; unknown is not silently converted into 443.
- TLS hostname verification uses the original hostname even when the socket target is a resolved IP.
- The SSTP service publishes CONNECTED only after the TUN descriptor has been established.
- Service session generations prevent stale asynchronous teardown from stopping a newer connection.
- TLS/HTTP setup has bounded connect, read, header-size and overall setup deadlines.
- The TUN route planner has separate Android 13+ and API 24–32 handling.
- The app's own package is excluded from the excluded-app disallow list to avoid blocking the app's own management traffic.

## Additional path requiring device validation

- The Quick Settings tile starts `SstpVpnService` directly using the last saved module preferences. It does not run the app-side DoH resolver itself; it relies on the last saved `HOME_HOSTNAME_IP` or the system resolver. This is acceptable for a reconnect to the same saved profile in ordinary conditions, but a stale address after network/server changes can still make tile reconnect fail. A future service-boundary resolver would remove this remaining split path.
- Auto Mode and manual mode now both pass the excluded-app table to the service. The tile intentionally reuses the currently stored profile and its existing routing preferences.

## Test coverage and remaining validation

Existing repository tests cover SSTP port presentation, Room migration and persistence, source parsing, and the pure DNS resolver contract. The module itself has limited JVM test coverage for its protocol state machines; TLS/PPP/SSTP interoperability still needs device/server validation.

The current branch's Android CI run is the authority for compilation and unit-test status. A passing CI run does not replace a real connection test against a known MS-SSTP endpoint. Device validation should include:
- manual connect and disconnect;
- Auto Mode connect, retry and teardown;
- switching from an already-active VPN;
- DNS poisoned/unavailable and resolver fallback;
- proxy mode and custom certificate mode;
- IPv4-only and dual-stack servers;
- split routing and excluded applications;
- API 24–25, API 26–32, API 33+, including foreground-service behavior.

No APK has been declared device-verified by this audit. No release, merge, or main-branch change is part of this work.
