# OpenVPN module and integration audit

Date: 2026-12-12
Repository: `morteza-taheri/VpnM`
Audit branch: `audit/openvpn-module-wiring`
Base: `main`

## Scope and isolation

This audit is isolated from `main`, `feature/softether-native-engine`, and `audit/sstp-module-wiring`. No merge or production-branch modification is included.

Scope includes the vendored OpenVPN-for-Android implementation in `vpnLib/` (README identifies upstream baseline `schwabe/ics-openvpn v0.7.65`) and all VpnM integration paths: profile parsing/storage/download/repair, manual connection, Auto Mode, VPN service lifecycle, routing/DNS, network binding, permissions, JNI/native packaging, security, R8, tests and CI.

## Confirmed repository facts

- `settings.gradle` includes `:vpnLib`.
- `app/build.gradle` depends on `:vpnLib` and enables legacy JNI library packaging.
- `vpnLib/build.gradle` is an Android library with namespace `de.blinkt.openvpn`, Java/Kotlin target 17, AIDL and BuildConfig enabled, and dependency on `:routingCore`.
- Library release minification is disabled deliberately to avoid a second R8 pass; app-level minification remains enabled.
- `vpnLib/src/main/AndroidManifest.xml` declares ACCESS_NETWORK_STATE, RECEIVE_BOOT_COMPLETED and VIBRATE. The app manifest owns broader permissions and app components.
- `vpnLib/README.md` identifies upstream baseline `schwabe/ics-openvpn/tree/v0.7.65` and GPL licensing.
- Top-level README documents OpenVPN TCP/UDP manual connections. Auto Mode requires a non-empty local cached profile and must not download profiles during candidate scanning or connection.
- `main` build configuration is versionCode 166 / versionName 2.4.32.

## Audit status

**In progress; not yet complete.** Module declarations and documented product contract are confirmed. Full source-level call-site tracing and runtime verification remain outstanding. No claim of source correctness or device-level verification is made.

## Required trace matrix

| Area | Required evidence |
|---|---|
| Dependency and provenance | Gradle inclusion, source tree, upstream revision, local patches |
| Profile model/storage | Parsing, validation, identity/server association, persistence, cache invalidation |
| Profile acquisition | VPN Gate descriptor, URL/token refresh, download, repair, cancellation, batch operations |
| Manual connection | UI action → controller/API → profile selection → service start → tunnel established |
| Auto Mode | Eligibility gate, profile lookup, timeout/cancellation, attempt attribution, retry behavior |
| VPN service lifecycle | VpnService declaration, consent, foreground notification, start/stop/reconnect, process death |
| Routing and DNS | TUN builder, allowed/disallowed apps, IPv4/IPv6 routes, DNS, MTU, shared routing policy |
| Network binding | Socket protection/binding, underlying network selection, reconnect/network handover |
| Native/runtime packaging | JNI declarations, ABI `.so` inventory, NDK/CMake, manifest merge, APK contents |
| Security | Credentials/config redaction, private-key handling, TLS/auth defaults, logs and exported components |
| R8/resources | Keep rules, reflection/AIDL/JNI reachability, shrink configuration, resource packaging |
| Tests/CI | Unit/instrumentation coverage, build matrix, static checks, device-only acceptance tests |

## Acceptance standard

Each row must have source references and a disposition: pass, defect, risk, or device-only verification. Changes must be narrowly scoped, regression-tested where feasible, and committed only to this branch. A green build alone is not proof of correct VPN runtime behavior.

## Initial limitations

The module README, Gradle configuration, app dependency declaration, app manifest, and documented OpenVPN contract have been inspected. The full source tree and all call sites still need to be enumerated before findings or fixes can be finalized.