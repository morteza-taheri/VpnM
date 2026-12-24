# VPN Gate API and OpenVPN Endpoint Routing Audit

- Repository: `morteza-taheri/VpnM`
- Target branch: `audit/auto-mode-strict-audit`
- Scope: official VPN Gate API schema, trust boundaries, VpnM field mapping, and the IP-versus-hostname OpenVPN endpoint transformation.
- Status: initial source audit recorded; release-to-release regression attribution and live endpoint validation remain open.
- Production boundary: this document does not authorize a merge to `main`.

## 1. Official source and response format

Primary endpoint:

- `https://www.vpngate.net/api/iphone/`
- Transport must remain HTTPS. Do not silently fall back to HTTP.
- The response is a CSV-like text feed with service marker/comment lines, a header line beginning with `#HostName,`, server records, and a trailing terminator. Consumers must locate and validate the header instead of assuming a fixed line number.
- Parse with a standards-compliant CSV reader. Do not split records or fields with a plain comma operation: quoted CSV fields can contain commas, and the Base64 OpenVPN profile is opaque data until decoded.

The established header is:

```text
HostName,IP,Score,Ping,Speed,CountryLong,CountryShort,NumVpnSessions,Uptime,TotalUsers,TotalTraffic,LogType,Operator,Message,OpenVPN_ConfigData_Base64
```

The API is a discovery/metadata source. It is not a certificate authority, signed server directory, or cryptographic proof that a network peer is the relay described by a row.

## 2. Field-by-field data dictionary

The type column describes the expected logical representation after CSV decoding, not a guarantee that every row is valid. Validate ranges and handle empty values before use.

| Field | Expected type / unit | Source and meaning | Trust / validation | Permitted use and limitations |
|---|---|---|---|---|
| `HostName` | string, hostname label | VPN Gate API row | Unauthenticated metadata; validate label syntax and suffix construction | Display and candidate DNS name construction. Does not prove TLS identity. Do not append `.opengw.net` twice. |
| `IP` | IPv4 address string | VPN Gate API row | Unauthenticated metadata; parse as IPv4 and reject malformed values | Numeric destination, display, correlation key. Does not prove the peer owns this IP. |
| `Score` | integer, provider score | VPN Gate API row | Treat as advisory; parse safely and reject invalid/negative values | Candidate ranking only; not a security or availability guarantee. |
| `Ping` | integer, milliseconds | VPN Gate API row | Advisory and time-sensitive; reject negative/invalid values | Latency ranking/filtering only. Not a connection test. |
| `Speed` | integer, bytes per second as published by the feed | VPN Gate API row | Advisory, sampled/stale/variable; validate non-negative integer | Approximate throughput ranking only; not a guaranteed rate or measured app throughput. |
| `CountryLong` | string | VPN Gate API row | Unauthenticated descriptive metadata | UI/filtering; not geolocation proof. |
| `CountryShort` | string, country code | VPN Gate API row | Validate expected two-letter code where present; still provider metadata | UI/filtering; not a trust signal. |
| `NumVpnSessions` | integer, sessions | VPN Gate API row | Advisory, time-sensitive; validate non-negative | Load/ranking hint only. |
| `Uptime` | integer, seconds | VPN Gate API row | Advisory; validate non-negative | Stability/ranking hint only; not a service-level commitment. |
| `TotalUsers` | integer, users | VPN Gate API row | Advisory counter; validate non-negative | Informational display only. |
| `TotalTraffic` | integer, bytes | VPN Gate API row | Advisory counter; validate non-negative and preserve 64-bit range | Informational display only; avoid 32-bit truncation. |
| `LogType` | string / provider-defined code | VPN Gate API row | Meaning is provider-defined and may change | Preserve/display only after semantics are documented; do not infer protocol security from it. |
| `Operator` | string | VPN Gate API row | Unauthenticated, user-supplied/provider text | Display only; sanitize for UI/logs. Never use as an identity or command. |
| `Message` | string | VPN Gate API row | Unauthenticated free text | Display only after escaping/sanitizing; never parse as configuration or trust policy. |
| `OpenVPN_ConfigData_Base64` | Base64 string containing OpenVPN profile text | VPN Gate API row | Untrusted configuration. Validate Base64, decode with strict error handling, then parse directives under explicit policy | Supplies OpenVPN profile directives and often the OpenVPN remote/port/protocol. It does not authenticate the server. Never assume it contains SoftEther or SSTP ports. |

### Missing values and forward compatibility

- Empty numeric fields must not silently become trusted zeroes. Keep an explicit unknown/missing state where the domain model needs to distinguish unknown from zero.
- Unknown future columns should be ignored safely or retained as opaque extension fields; known fields must be resolved by header name, not fixed positional indexes.
- A malformed row must be rejected independently; it must not shift the interpretation of later columns.
- Preserve 64-bit values for `Speed`, `Uptime`, `TotalUsers`, and `TotalTraffic` where applicable.
- The API schema does not itself provide an authoritative SoftEther SSL-VPN port or an SSTP listener port. Those must come from their own documented source/port provenance, never by borrowing an OpenVPN port.

## 3. Trust model

Classify API data as **provider-advertised, unauthenticated metadata**. HTTPS authenticates the API website connection, not every relay endpoint listed in its response.

In particular:

1. API `HostName`, `IP`, and OpenVPN `remote` directives are routing/discovery inputs, not proof of the remote peer's cryptographic identity.
2. `Score`, `Ping`, `Speed`, session count, uptime, country, operator, and message are not security signals.
3. A Base64-decoded profile remains untrusted input. It can contain weak or absent TLS verification directives, arbitrary remotes, and compatibility options.
4. `remote-cert-tls server` checks certificate purpose/role. It does not bind the certificate to the selected VPN Gate hostname.
5. Endpoint identity requires a separately defined and tested certificate name/SAN or pinning policy. Do not assume a fleet-wide `opengw.net` certificate rule without observing and validating the actual SAN/issuer behavior for supported relays.
6. Never disable certificate validation automatically to make a VPN Gate endpoint connect.

## 4. VpnM implementation mapping observed

### Existing model and transform

The current audited implementation has the following relevant paths:

- `app/src/main/java/vn/unlimit/vpngate/models/VPNGateConnection.kt`
  - `fromCsv()` maps the first 15 legacy API columns into the model.
  - `setOpenVpnConfigDataString()` Base64-decodes the profile.
  - `calculateHostName` appends `.opengw.net` to the stored `hostName`.
  - `getOpenVpnConfigDataString()` applies transport transformation, then domain transformation.
  - `useDomainToConnect()` reads the persisted `getUseDomainToConnect()` setting; it defaults to domain mode when no instance/preference is available.
- `app/src/main/java/vn/unlimit/vpngate/models/OpenVpnConfigTransform.kt`
  - `forTransport()` changes the `proto` token and the matching/fallback `remote` port.
  - `forDomain()` replaces the host only when a `remote` line's current host exactly equals the supplied IP; it changes the first matching line only.
  - When the IP, hostname, or exact matching remote is absent, domain transformation returns the profile unchanged.
- The API's 15 fields are not equivalent to VpnM's extended/internal fields such as TCP/UDP, SSTP, and SoftEther ports. Those fields require separately sourced data and explicit provenance.

### Parser risk requiring correction or proof

The current `VPNGateConnection.fromCsv()` implementation uses a plain comma split. This is not a CSV-compliant parser. It is unsafe for a format whose text fields and opaque profile field are not guaranteed to be comma-free. Replace it with a proper CSV parser or prove with official-feed fixtures that all fields are correctly quoted/escaped and preserve exact column alignment. Add fixtures containing commas, quotes, empty fields, CRLF, BOM, marker lines, malformed rows, and a Base64 profile.

## 5. IP destination versus hostname transformation

The user reports that the previous released APK connected successfully and that the issue appeared after the IP-to-hostname change. This is a credible regression hypothesis and must be tested as a first-class candidate; it is not yet proven by the source inspection alone.

Current transformation order in `getOpenVpnConfigDataString()` is:

1. `forTransport(..., ip = ip)`
2. `forDomain(..., ip = ip, hostName = hostName, useDomain = persisted setting)`

Important behavior and possible failure modes:

- With domain mode enabled, VpnM changes the OpenVPN `remote <IP> <port>` authority to `<HostName>.opengw.net`.
- With domain mode disabled, the original IP is retained.
- Domain rewrite depends on exact equality between the profile's remote host and the model's `ip`. If the profile contains a different IP, a pre-existing hostname, multiple remotes, or a different formatting/authority form, the expected line may not be rewritten.
- Only the first matching remote line is rewritten. If a profile contains multiple `remote` directives or uses `remote-random`, other candidate remotes may remain IP-based.
- The stored API hostname may already be qualified in a future/feed variant; unconditional suffix concatenation could produce an invalid double suffix unless normalized.
- DNS resolution, IPv4/IPv6 choice, resolver behavior, blocked DNS, or stale/mispointed DNS can make hostname mode fail even while direct-IP mode works.
- A successful DNS lookup does not establish TLS identity. Conversely, preserving the IP as the TCP destination while separately setting TLS SNI and certificate hostname is not equivalent to replacing the OpenVPN `remote` with a domain; OpenVPN must be configured and tested for the intended semantics.

### Required A/B regression matrix

Use the same server record, profile bytes, protocol, port, network, credentials, and APK build for each pair. Change only the endpoint mode.

| Case | TCP destination | TLS SNI / certificate name | Expected diagnostic |
|---|---|---|---|
| A | API IP | Existing profile behavior; record actual verification settings | Baseline direct-IP result |
| B | `HostName.opengw.net` | Hostname behavior produced by OpenVPN | Domain-mode result |
| C | API IP | Explicit intended DNS hostname, only if OpenVPN supports this independently | Separates routing destination from TLS identity |
| D | Resolved IP for the API hostname | Same hostname SNI/verification as B, if independently configurable | Separates DNS resolution from socket destination |

For each case record: resolved A/AAAA addresses, actual socket peer, OpenVPN effective `remote`, SNI if observable, certificate subject and SAN, verification result, TLS result, AUTH result, assigned tunnel address, and successful data-plane probe. Do not treat TLS negotiation alone as tunnel success.

Run this matrix against:
- the previous known-good release APK;
- the current candidate APK;
- the same selected VPN Gate relay while its API row and DNS answers are captured;
- at least one second relay to avoid overfitting to one certificate deployment.

If the previous release works with IP and the current build fails only in domain mode, revert/disable the domain rewrite for the affected path while preserving secure certificate checks. Do not weaken TLS validation as a workaround.

## 6. Required implementation tests

1. Parse the official API by header name with a real CSV parser; test all 15 fields, empty values, quoted commas/quotes, BOM, CRLF, marker lines, malformed rows, and 64-bit counters.
2. Assert that decoded Base64 config is treated as untrusted and that malformed Base64 is rejected without crashing.
3. Test `forDomain` with exact IP match, mismatch, already-qualified hostname, blank hostname, blank IP, multiple remotes, `remote-random`, comments, and unrelated IP occurrences.
4. Test `forTransport` followed by `forDomain` for TCP and UDP profiles and verify only intended directives change.
5. Test persisted domain preference true/false, including fresh install/default and upgraded-install preference migration.
6. Assert the direct-IP path preserves the API IP and never accidentally uses the hostname.
7. Assert domain mode constructs exactly one `.opengw.net` suffix.
8. Add integration tests that capture the effective OpenVPN configuration passed to the native core; source-level string tests alone are insufficient.
9. Preserve typed TLS/auth failures and diagnostics so DNS, TCP, TLS identity, and server authentication failures are distinguishable.

## 7. Release regression attribution: still open

No prior release tag or exact release commit has yet been identified from the available repository evidence in this audit. Therefore this document does not claim that the hostname change caused the regression, nor that the previous release used IP in every path.

Required next evidence:
- identify the exact last-known-good release APK's versionName/versionCode and source commit;
- compare `VPNGateConnection.kt`, `OpenVpnConfigTransform.kt`, the persisted domain preference default/migration, and the OpenVPN config handoff between that commit and the failing build;
- capture the effective profile from both builds for the same relay;
- run the A/B matrix in section 5.

## 8. Current conclusion

- The API is suitable for server discovery and advisory ranking, not cryptographic endpoint authentication.
- The official 15-field mapping and trust limitations are documented here.
- The current VpnM model's positional comma split is a parser correctness risk.
- The IP-to-hostname transformation is a plausible regression candidate because it changes the network destination and relies on exact remote/IP matching.
- No causal conclusion is justified until the previous known-good release is compared and the same-relay A/B test is completed.
- No change to `main` is authorized by this audit.


## 9. v2.4.32 baseline comparison (2026-12-24)

The user's candidate last-known-good release was identified from the official GitHub release metadata:

- Release: `v2.4.32`, title `VpnM 2.4.32 (build 166)`, published 2026-12-10.
- Tag commit: `6107c54b99bc561035046a0065d879ce2f1906e1`.
- ARM64 APK asset: `VpnM-2.4.32-arm64-v8a.apk`, 15,840,950 bytes.
- GitHub release asset SHA-256: `34aca80b3bacd340f3c1b8002c61b24a21877dfb8b3502ee8c65472976d1b09a`.
- The APK binary could not be downloaded into the audit runtime because direct outbound DNS/network access was unavailable. Findings below are source-to-source, not APK binary inspection.

### Confirmed source differences

1. **Domain-mode default changed.** In v2.4.32, `VPNGateConnection.useDomainToConnect()` reads `getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false)` and falls back to `false`. In `audit/auto-mode-strict-audit`, it calls `getUseDomainToConnect() ?: true`. Therefore, when the setting is absent/uninitialized (notably a fresh install or missing preference), the release baseline uses the IP path while the current branch defaults to the domain path. This is a concrete behavioral difference and a strong regression candidate, independent of the lower-level string rewrite.
2. **Domain rewrite implementation changed.** v2.4.32's `OpenVpnConfigTransform.forDomain()` performs `base.replace(ip, hostname)`, replacing every textual occurrence of the IP in the entire profile. The current branch instead calls `rewriteRemoteHost()`, which changes only the first `remote` directive whose host exactly matches the IP. The current implementation is more scoped and avoids corrupting unrelated directives/comments, but can leave additional matching `remote` lines unchanged.
3. **Both versions already contain domain-mode support.** The feature itself did not first appear after v2.4.32; what changed is the default/fallback behavior and the exact scope of the profile rewrite. The release baseline's `getName()` also selects `<hostName>.opengw.net` only when the stored setting is true, with false as the default.
4. **Transport transformation is not the primary delta identified here.** Both compared versions use `forTransport()` before `forDomain()` in the OpenVPN profile handoff. The confirmed default flip is therefore the first item to isolate in A/B testing.

### Updated regression hypothesis and next proof

The strongest source-level hypothesis is now: **the current branch silently changes the default endpoint mode from IP to hostname when no persisted preference exists**. This is more specific than the initial assumption that only the replacement algorithm changed.

Required checks before any fix is accepted:

- Inspect `DataUtil.getUseDomainToConnect()`, its key/default, settings UI initialization, and migration logic. Determine whether existing installs preserve an explicit stored value and whether fresh installs receive true.
- Add tests proving the effective default on fresh install, upgrade from v2.4.32 with no key, upgrade with explicit false, and upgrade with explicit true.
- Compare the same server/profile with only this preference toggled. Verify the effective OpenVPN config passed to the core and actual DNS/socket peer.
- Do not infer that the hostname is invalid or that this is the sole cause until device logs establish where the failure occurs.

The v2.4.32 baseline materially narrows the investigation: restore the release's false default as a candidate, but do not change it until the preference migration and user's intended default are reconciled.


### Preference accessor confirmation

The follow-up inspection of `app/src/main/java/vn/unlimit/vpngate/utils/DataUtil.kt` confirms the default is not merely introduced by the caller:

- v2.4.32 has no `getUseDomainToConnect()` accessor in the inspected source; the call site reads the preference with fallback `false`.
- The current branch defines `getUseDomainToConnect()` as `getBooleanSetting(USE_DOMAIN_TO_CONNECT, true)`, with the comment “Use the published hostname ... by default.”
- Consequently, an explicitly persisted `false` should remain false, while an absent key resolves to true on the current branch. This distinction must be tested separately for clean install and upgrade/migration; do not assume every existing user is affected.


## 10. User-confirmed v2.4.32 setting state and current UI/test wiring

The user has now explicitly confirmed that in v2.4.32 the “Connect using domain” option was **disabled**. Treat this as the user's observed last-known-good configuration, not an inference from release defaults.

Additional current-branch inspection confirms:

- `SettingsScreen.kt` initializes the switch from `dataUtil.getUseDomainToConnect()` and persists user changes to `DataUtil.USE_DOMAIN_TO_CONNECT`.
- `DataUtil.getUseDomainToConnect()` defaults to `true`.
- `DataUtilDefaultsV1054Test` explicitly asserts that domain connection is enabled on a fresh install, and separately asserts that an explicit stored `false` is preserved.
- `OpenVpnConfigTransformTest` covers direct-IP behavior when `useDomain=false`, and domain replacement when `useDomain=true`.

Implications:

1. The user-confirmed 2.4.32 behavior aligns with direct-IP mode.
2. A clean install of the current branch starts with domain mode enabled by design. An upgrade with a stored `false` should remain in IP mode, provided the same preference store/key is retained and the connection path reads that same setting.
3. The UI and unit tests prove the preference accessor and transform in isolation, but do not yet prove every Auto Connect/connection path consumes the same preference or that the final profile handed to the native OpenVPN core matches the UI state.
4. The regression investigation must now trace all call sites of `getOpenVpnConfigDataString()`, the Auto Connect server-to-profile mapping, and the actual core handoff. The user has not yet confirmed whether the failing installation was upgraded while preserving app data or installed cleanly; do not classify it as either.

Updated confidence: the default change is confirmed; whether it explains this user's specific failure depends on install/migration state and actual failing connection path.


## 11. End-to-end preference and OpenVPN handoff trace (2026-12-24)

The call-chain inspection now confirms that both the manual and Auto Connect OpenVPN paths consume the same transformed profile, and both ultimately depend on the same persisted preference:

1. `SettingsScreen.kt` initializes the switch from `dataUtil.getUseDomainToConnect()`. When changed, it writes `DataUtil.USE_DOMAIN_TO_CONNECT` through `dataUtil.setBooleanSetting(...)`.
2. `DataUtil.kt` opens the app-private preferences file named `vpn_setting_data_` + `BuildConfig.FLAVOR`. The inspected v2.4.32 source uses the same file name, key (`USE_DOMAIN_TO_CONNECT`), and `MODE_PRIVATE` store. `getBooleanSetting` reads the supplied fallback without writing it; therefore a fallback value is not automatically persisted.
3. Manual connection: `DetailActivity.loadVpnProfile(useUDP)` calls `connection.getOpenVpnConfigDataString(useUDP)`, parses the returned text with `ConfigParser`, and prepares the profile for OpenVPN.
4. Auto Connect: `AndroidConnectionAdapter.prepareOpenVpnLaunch(...)` calls the same `conn.getOpenVpnConfigDataString(useUdp)`, parses it with `ConfigParser`, then hands the resulting profile to `ProfileManager.setTemporaryProfile` and `VPNLaunchHelper.startOpenVpnWithOwner`.
5. `VPNGateConnection.getOpenVpnConfigDataString()` applies `forTransport()` and then `forDomain()`. Its private `useDomainToConnect()` reads `App.instance?.dataUtil?.getUseDomainToConnect() ?: true`. Thus Auto Connect does not bypass the setting; the setting controls its profile transformation too.

### Confirmed upgrade edge case

The preference store/key is stable between the inspected v2.4.32 and current branch source, but the fallback changed:

- v2.4.32: absent `USE_DOMAIN_TO_CONNECT` reads as `false`.
- current branch: absent `USE_DOMAIN_TO_CONNECT` reads as `true`.
- Explicitly stored `false` remains `false`; explicit `true` remains `true`, because the same key is read from the same named app-private store.
- The old fallback did not itself write `false` into SharedPreferences. Therefore, a user could see the switch OFF on v2.4.32 while the key was absent. After upgrading without clearing app data, that same absent key now resolves to `true`. This is a real upgrade behavior change, not merely a clean-install difference.

The user has confirmed the option was OFF in v2.4.32, but has not confirmed whether it had ever been explicitly toggled/saved. Consequently, the upgrade edge case is a plausible and technically supported explanation for the observed switch-state change, but it is not yet proven to be the user's exact persisted state.

### Remaining proof / tests

- Add a regression test that models an upgrade from v2.4.32 with an *absent* key and asserts the intended migrated/effective value. Current tests cover fresh-install default and explicit stored false, but those do not cover this upgrade case.
- Add the same contract at the connection/profile boundary so both manual and Auto Connect paths are proven to hand the native core an IP-based profile when the effective preference is false.
- On device, inspect the actual switch state after upgrade and capture the effective `remote` directive immediately before OpenVPN parsing for the same VPN Gate server.
- Do not change the default or add a migration until the intended product behavior is decided. If the desired compatibility rule is “existing installs keep the v2.4.32 IP behavior unless the user opted into domain mode”, implement a one-time, version-aware migration rather than relying on a new missing-key fallback. Fresh-install default can then be chosen independently.

### Current finding

The setting is wired through both manual and Auto Connect paths. The strongest remaining regression candidate is now the **missing-key upgrade default flip** (false -> true), not an Auto Connect-only bypass. No APK inspection, device test, build, or native-core runtime capture was performed in this step. `main` remains untouched.
