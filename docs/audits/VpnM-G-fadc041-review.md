# VpnM-G main review — fadc041

Review date: 2026-12-26

## Scope and repository boundaries

- Read-only source: `morteza-taheri/VpnM-G`, branch `main`, commit `fadc04182638ca753bbac6b008879e113b78fdb9`.
- Destination under review: `morteza-taheri/VpnM`, branch `feature/ui-visual-refresh-test`, HEAD at review start `59649adda05efa65bf7006d68297e3a60b7eb831`.
- The source repository was not modified.
- Destination `main` was not modified.
- No source commit was merged or cherry-picked wholesale.

## Change inventory

The source commit changes 13 files:
- `OfficialSoftEtherEngine.kt`
- `ConnectionConfig.kt`
- `SoftEtherSpeedTuningTest.kt` (new)
- `DetailActivity.kt`
- `AndroidConnectionAdapter.kt`
- `SettingsScreen.kt`
- `SoftEtherSettingsSection.kt` (new)
- `StatusViewModel.kt`
- `DataUtil.kt`
- English, Persian, and Vietnamese `strings.xml`
- `SoftEtherMaxConnectionsTest.kt`

All 13 paths were checked against the destination branch. Twelve already exist there with different content; the new settings section and new speed-tuning test do not exist in the destination. This is a cross-repository selective-port task, not a safe whole-commit merge.

## Findings and required gates

### 1. TLS trust / TOFU — security gate

- The Kotlin SoftEther 5.2 CFG builder sets `checkServerCert = false`.
- The Kotlin post-connect check reads the peer SHA-1 value from `nativeGetConnInfo(handle)[6]`.
- The destination branch's existing `ServerFingerprintStore` design documents SHA-256 endpoint pins and a native comparison of an existing pin immediately after TLS and before SoftEther login/authentication PACKs. Preserve that pre-authentication native pin check; do not replace it with the Kotlin post-connect check.
- First-use TOFU still accepts and stores a previously unseen fingerprint automatically. This does not authenticate the server on the very first connection and needs an explicit risk decision / user-visible warning if exposed as a setting.
- Do not introduce a UI option that silently disables certificate/fingerprint verification. Default behavior must remain fail-closed for a known pin mismatch and must not weaken the existing pre-authentication pin path.

### 2. Keep-Alive interval — behavior not demonstrated

- The source adds a persisted Keep-Alive interval and passes it into manual and Auto Mode SoftEther configs.
- In the destination controller, `startKeepalive` sets the Kotlin manager interval. When the interval elapses, the loop calls `recordSent()`; it does not call a client send method or configure a native timer in that branch.
- The receive path does distinguish native `KEEPALIVE` events and real data from idle timeouts. However, this alone does not demonstrate that the new preference changes the native keep-alive transmission cadence.
- Before porting the preference as a functional control, trace the native keep-alive sender and expose a real native configuration/API if supported. Otherwise relabel/remove the setting rather than claiming it controls packet transmission.

### 3. Connection timeout separation

- The source sets the configurable manual timeout in `DetailActivity` and `StatusViewModel`.
- Auto Mode continues to pass its own per-attempt `nativeConnectTimeoutMs` from `AndroidConnectionAdapter`.
- Preserve this separation. Do not allow the manual 15–60 second selection to override Auto Mode's attempt budget.

### 4. Performance / resource use

- The source exposes up to 32 parallel connections. Its presets use 16 for Wi-Fi/fiber, 12 for mobile, and 6 for restricted networks.
- Keep the conservative presets. Do not raise the default or recommend 32 without measurements on the supported device, including throughput, latency, CPU, memory, and thermal behavior.

### 5. UI and localization

- The new settings section references 50 distinct string keys.
- All 50 keys were found in English, Persian, and Vietnamese resources.
- The source moves the existing SoftEther tuning UI out of `SettingsScreen.kt` into the new component. Port the call-site and component together; do not copy only the new component.

### 6. Tests

- The new source unit tests cover config defaults and field-to-`SeConfig` mapping, including encryption remaining enabled and MAC behavior.
- They do not establish end-to-end native keep-alive timing or first-use TLS trust safety. Add tests for those behaviors before treating them as verified.

## Build status at review time

GitHub Actions run `51945606719` for destination commit `59649adda05efa65bf7006d68297e3a60b7eb831` was still in progress. Unit tests and split-routing / SoftEther unit tests had passed; app Android instrumentation-test compilation was in progress. No artifacts were available at the last poll, so APK size, SHA-256, and download URL remain unverified.

## Decision

Do not import `fadc041` wholesale. Continue with a dependency-aware selective port only after the TLS pinning and Keep-Alive behavior gates above are resolved. Keep all work on `feature/ui-visual-refresh-test`; do not merge to destination `main` before physical testing and explicit approval.


## Follow-up source commit — 73749ee (2026-12-26)

Source HEAD is now `73749ee4dec1082b35b08348ddb5c1bee43a02dd`, one commit ahead of `fadc041`. The new commit is titled `feat(vpn): enable server certificate verification by default` and changes 20 files. In addition to SoftEther TLS defaults, it adds the SSTP advanced-settings UI and persistence/timeout/echo/TCP_NODELAY behavior.

### TLS correction verified in source

- `SeConfig.checkServerCert` defaults to true.
- Missing `CheckServerCert` values parsed from CFG default to true.
- `ConnectionConfig.checkServerCert` defaults to true and is serialized through Parcelable.
- `OfficialSoftEtherEngine.applyTuningOptions` maps the explicit setting into the native CFG.
- The settings UI exposes an opt-out. Its explanatory text says system CA verification is enabled by default and warns that disabling it is risky; first-use TOFU is not an independent identity check.

### TLS correction ported to destination

The destination branch now has the secure default and propagation in:
- `SeConfig.kt` (default and CFG parser fallback true)
- `OfficialSoftEtherEngine.kt` (uses `config.checkServerCert`, no hard-coded false)
- `ConnectionConfig.kt` (true default and Parcelable field)
- `DataUtil.kt` (new preference defaults true)
- `DetailActivity.kt`, `AndroidConnectionAdapter.kt`, and `StatusViewModel.kt` (pass the persisted preference)
- `SettingsScreen.kt` plus English, Persian, and Vietnamese strings (opt-out control and explicit first-use TOFU warning)

These are targeted changes preserving the destination's existing native SHA-256 endpoint-pin implementation. They are not a wholesale replacement of the destination's more extensive connection controller with the source's older SHA-1 TOFU path.

### Remaining source changes not yet ported

The SSTP additions from the 20-file source commit have now been ported selectively: `SstpSettingsSection.kt`, `SstpSettings.kt`, preference keys/defaults and bounds, configurable SSTP echo interval, TCP_NODELAY and connect timeout, SettingsScreen wiring, localization, and tests. The app's forced IPv6-on override was removed; Auto Mode now preserves the per-device ULA and records the SSTP server name. These changes still require CI and physical validation. The earlier 13-file SoftEther tuning commit `fadc041` remains only partially ported: the advanced SoftEther settings component and its tuning fields have not yet been imported. Do not describe the complete source branch as merged until those are reconciled and CI passes.

### Current destination CI

Run `51949919379` is building commit `b78f090064f5d47f1b1aad576c84de626980f158`. At the last check it was still in progress and had no published artifacts. No new installable APK has been claimed.


## Integration progress — SSTP portion

The SSTP settings work from `73749ee` is now present on `feature/ui-visual-refresh-test` as a selective port. The source files were not copied over existing destination files wholesale; existing destination-specific DNS resolution, route ownership, and lifecycle logic were retained. The SoftEther advanced-tuning UI remains pending because the source Keep-Alive control currently only records a send timestamp in Kotlin while describing transmission as native-handled; no matching native interval configuration was verified. Do not expose it as a working packet-frequency control until the native path is traced and tested.

The latest CI run observed during this integration was `51950310117`; it was still in progress and had not yet published artifacts. The installable build version remains `2.4.45 (180)`; a new installable build must first bump versionCode to a unique value above 180.
