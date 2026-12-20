# SoftEther Native Engine — TLS Security Policy

Status: required design contract for the isolated `feature/softether-native-engine` proof of concept.
Production boundary: this policy does not authorize merging the native engine into `main` or replacing the production VPN engine.

## Current implementation facts

- The real-server instrumentation probe builds its account CFG with `checkServerCert = true`. It now supports `custom-ca` and `platform` trust-source modes: platform mode deliberately omits the custom CA argument, so a successful real-server session can prove that the effective Android default trust anchors were sufficient. Both modes retain hostname verification. This is a compiled test path; physical execution against a public-CA SoftEther endpoint remains pending.
- The probe accepts a DER-encoded CA trust anchor through `ca_der_base64` and installs it with `SeNative.nativeAddCaCert()` before connecting.
- The pinned Android JNI default CFG sets `AddDefaultCA=false`. VpnM now has `SeNative.seedPlatformCaAnchors()`, which imports the effective Android `X509TrustManager.acceptedIssuers` into Cedar; the real-server and negative-certificate instrumentation probes call it after Cedar initialization and before session creation. The isolated test-service lifecycle also seeds platform anchors after `nativeCreateCedar()` and before `accountCfgProvider()` for secure TLS modes; explicit insecure mode skips seeding. The probes assert that `AddDefaultCA` remains false.
- Negative instrumentation tests cover rejection of an untrusted certificate chain and, when a trusted CA is supplied, hostname mismatch.
- The isolated consumer TUN test app now exposes three TLS modes: standard validation (default), additional user-selected CA (chain and hostname validation remain enabled), and explicitly confirmed insecure mode. The test service rejects insecure mode unless the confirmation extra is present.
- The native facade keeps the low-level `nativeAddCaCert(der)` private and exposes `addValidatedCaAnchor(der)`. The consumer imports an X.509 CA certificate, verifies its CA basic constraints, `keyCertSign` when present, canonical DER and validity period, normalizes it to DER, stores it app-privately, then the test service repeats validation and installs it inside the account-CFG provider after platform-root seeding and before `sessionOwner.start()` invokes native connect.
- The existence of a CA-import API does not establish that leaf-certificate or SPKI fingerprint pinning is implemented. Do not describe fingerprint pinning as supported until native verification and regression tests prove it.

## Consumer test-app implementation status

- Implemented in the isolated consumer APK UI and test VpnService: standard validation is the default; custom CA import accepts X.509/DER or PEM input, validates CA basic constraints, `keyCertSign` when key usage is present, current validity, canonical DER and the native 64 KiB size limit, stores normalized DER app-privately, and revalidates it in the service before adding it to Cedar; insecure mode requires a warning-dialog confirmation and a confirmation flag checked again by the service.
- The foreground notification identifies the TLS mode, and insecure sessions use the explicit `RUNNING_TLS_VALIDATION_DISABLED_UNSAFE` status.
- Static source-contract tests cover default secure mode, CA validation/installation order, explicit insecure confirmation, visible warning/status, and the real-server probe's platform-vs-custom trust-source separation. Android compile/CI must pass before calling the implementation build-verified; physical behavior is not yet accepted.

## Android default trust-store scope

The isolated consumer APK targets Android API 36. Its manifest does not declare a custom Network Security Configuration. Under Android's documented defaults for apps targeting API 24 and later, the effective default trust anchors are the pre-installed system CAs; user-added CAs are not implicitly trusted. `TrustManagerFactory.init(null)` is therefore intentionally used to obtain the app's effective default trust manager, and `acceptedIssuers` is the authoritative input to the Cedar seeding helper. Do not describe this path as importing every CA visible in Android Settings or as automatically trusting user-installed certificates.

The app can add a user-selected CA only through the separate explicit custom-CA flow. That flow keeps chain and hostname validation enabled, validates the selected certificate as a currently valid CA, and installs it before Session creation. A later policy change to include user-added CAs must be explicit, documented, and tested on API24 and API29; do not broaden trust silently.

## What platform-root seeding does not inherit

Copying `X509TrustManager.acceptedIssuers` into Cedar transfers the effective CA certificate set; it does not delegate the TLS handshake to Android's Conscrypt trust manager. It therefore does not automatically reproduce any additional Android policy that is not represented by those CA certificates, such as a future app-specific Network Security Configuration's domain rules, pin sets, debug overrides, or Certificate Transparency requirements. The current isolated consumer manifest declares no custom Network Security Configuration and no certificate pin set. Do not claim that OpenSSL verification is identical to Android HTTPS verification; the accepted guarantee is Cedar/OpenSSL chain validation against the harvested CA anchors plus the independently configured TLS hostname check. If CT, revocation, or app-specific trust policy becomes a product requirement, it needs a separate native implementation and dedicated tests.

## Required user-selectable policy

The eventual settings UI must expose these modes with clear explanations:

1. **Standard validation (default; secure).**
   - Keep SoftEther `CheckServerCert=true`.
   - Validate the certificate chain and the server identity/hostname.
   - Never silently downgrade this mode after a failed handshake.

2. **Additional trusted CA (secure when correctly provisioned).**
   - Keep chain validation and hostname verification enabled.
   - Add only a user-selected, explicitly trusted DER X.509 CA trust anchor to Cedar.
   - Explain that trusting a CA can authorize certificates issued by that CA; do not imply that this is the same as pinning one server certificate.
   - Reject malformed, empty, expired/inappropriate, or unusable trust material and report a useful error.
   - Certificate/SPKI fingerprint pinning is a separate future capability and must not be offered until it has a verified native implementation.

3. **Disable certificate validation (insecure; explicit opt-in only).**
   - Set `CheckServerCert=false` only for the selected profile/session.
   - Show a prominent warning before activation and require explicit confirmation.
   - Display a persistent visible insecure-connection indicator while active.
   - Record the selected TLS mode in diagnostics, without logging credentials or private key material.
   - Never enable this mode automatically, never use it as a fallback, and never make it the default.
   - Explain the risks: man-in-the-middle interception, server impersonation, and possible disclosure or modification of traffic.

## Implementation and lifecycle constraints

- Keep the TLS policy scoped to the SoftEther profile/session; do not change OpenVPN, SSTP, or global Android trust behavior.
- Ensure CA installation occurs only after Cedar is initialized and before the target connection begins.
- Platform-root seeding and custom/user-selected CA installation must both complete before `nativeConnect()`: each new SoftEther Session clones Cedar's current CA list, so adding a CA after session creation does not update that Session. The isolated consumer test-service lifecycle now seeds platform roots in secure modes; production VpnM service integration and physical acceptance remain open.
- Do not pass private keys or passwords through instrumentation arguments or logs. A public CA certificate is not a secret, but should still be validated as input.
- Persist user intent safely, but require a fresh explicit confirmation before starting any session with validation disabled.
- A TLS failure in secure mode must remain a failure. No retry with validation disabled.
- Automated CI and standard acceptance tests must exercise secure validation. An insecure-mode test may verify the explicit opt-in path, but must never be used to claim secure TLS acceptance.

## Required regression tests

- Default mode produces a CFG with `CheckServerCert=true`.
- Additional trusted CA mode installs the CA before connect, keeps `CheckServerCert=true`, and rejects hostname mismatch.
- Untrusted chain is rejected in standard mode.
- Insecure mode is reachable only after explicit opt-in and produces `CheckServerCert=false` for that session only.
- A failed secure handshake never triggers an automatic insecure retry.
- UI and diagnostics visibly identify an insecure session.
- TLS mode does not leak into other protocol modules or silently alter existing profiles.

## VPN Gate endpoint discovery helper

- `SoftEtherEngine/tools/vpngate_servers.py` fetches the official VPN Gate API CSV and public server-list HTML, then joins records by exact hostname and IPv4 address.
- It extracts the TCP port only from the cell explicitly labelled SSL-VPN. If the SSL-VPN cell is UDP-only, the server is excluded; the tool must never borrow a later OpenVPN TCP port.
- Candidate ranking uses the API score, ping, speed and session count. The OpenVPN Base64 field is ignored.
- Output marks `tls_trust: unverified` intentionally. The public listing does not provide a trusted CA chain or prove certificate identity.
- Run locally with `python3 SoftEtherEngine/tools/vpngate_servers.py --limit 25`. For offline parser tests use `--api-file` and `--html-file`.

## VPN Gate public-server testing

- Treat VPN Gate servers as untrusted public endpoints.
- The official VPN Gate server-list page publishes a per-server SSL-VPN TCP listener value (shown as `TCP: <port>`); the port varies between relays. The `/api/iphone/` CSV fields do not include this SoftEther port, so correlate the selected API record with the matching row in the official HTML server list (prefer exact hostname and IP) and never substitute the OpenVPN port or a global default.
- The official VPN Gate page documents the public relay credentials as username `vpn` and password `vpn`; the SoftEther VPN Gate extension documents the `VPNGATE` virtual hub and its public `vpn` user. Use these only for relays actually listed by VPN Gate, and keep credentials configurable in the harness rather than hard-coding them for arbitrary SoftEther servers. Note that VPN Gate's official SoftEther desktop-client guide describes Windows and directs Android users to other client methods; this Android-native SoftEther work is our own experimental implementation, not an officially documented VPN Gate Android client.
- Do not infer certificate trust from the public listing or OpenVPN configuration fields.
- Prefer standard validation or a verified CA trust anchor. The server-list presence, public credentials, and a reachable SSL-VPN port do not authenticate the TLS certificate.
- If the server certificate cannot be validated and no trustworthy CA can be established, record the endpoint as TLS-unverified and skip secure acceptance. Do not disable verification merely to make the public-server test pass.
- Any explicitly insecure exploratory connection must be labelled non-acceptance and must not count as a secure test pass.

## Direct destination IP with independent TLS hostname

Upstream SoftEther uses `ClientOption.Hostname` for all three roles: the TCP
destination lookup, TLS SNI and certificate hostname verification. There is no
separate `ServerIPv4` account field in the pinned upstream source. Do not claim
otherwise.

The isolated POC may therefore keep the certificate DNS name in
`ClientOption.Hostname` and redirect only the forward DNS callback for that
exact name to a numeric destination address. The UI exposes this as
`Destination IPv4 override (optional)` while the certificate identity remains
the `TLS hostname / SNI` field. The override is session-scoped, exact-name
matched (case-insensitive, optional trailing dot), and all other hostnames keep
using the selected physical network. SNI and `X509_VERIFY_PARAM_set1_host()`
still receive the DNS name, so TLS validation is not weakened.

A direct-IP session must still run the ordinary TLS positive and negative
acceptance gates. Reaching the IP without a matching certificate identity is a
FAIL, not a secure pass.

## Anonymous authentication in the isolated POC

The pinned upstream Android sample defaults `CLIENT_AUTHTYPE_ANONYMOUS` to `0`
(`se_jni.c:163`, `Cedar.h:363/375`). A password is not required for this mode.

The isolated POC exposes Anonymous and Password authentication explicitly.
Anonymous sessions build their account CFG with `OfficialAccountAuthMethod.ANONYMOUS`,
which produces `AuthType=0` and leaves password hash/encryption fields at `"0"`
without calling the native password crypto. Password sessions keep the previous
`AuthType=1` path and still require username and password. No placeholder or
invented password is injected for anonymous servers.

## Acceptance boundary

Passing CI, authentication, DHCP, or a TUN traffic probe does not by itself establish production readiness. Full acceptance still requires validated TLS policy, correct TUN attachment and ownership, bidirectional routed traffic, DNS behavior, socket protection/network binding, reconnect handling, and complete native teardown on physical devices.

This document is a design/acceptance contract. The three TLS modes and platform-root lifecycle wiring described here refer only to the isolated consumer/test APK. The production VpnM service is not yet wired to this native owner. Negative TLS instrumentation now asserts native error 85 for an untrusted chain and 149 for a trusted-chain hostname mismatch, but those instrumentation cases have only been compiled, not yet executed against controlled endpoints on a physical device. This does not establish production VpnM integration, complete user-CA policy, physical-device acceptance, or production readiness.
