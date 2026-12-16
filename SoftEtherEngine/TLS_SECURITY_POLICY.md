# SoftEther Native Engine — TLS Security Policy

Status: required design contract for the isolated `feature/softether-native-engine` proof of concept.
Production boundary: this policy does not authorize merging the native engine into `main` or replacing the production VPN engine.

## Current implementation facts

- The real-server instrumentation probe builds its account CFG with `checkServerCert = true`.
- The probe accepts a DER-encoded CA trust anchor through `ca_der_base64` and installs it with `SeNative.nativeAddCaCert()` before connecting.
- Negative instrumentation tests cover rejection of an untrusted certificate chain and, when a trusted CA is supplied, hostname mismatch.
- The isolated TUN test service currently hard-codes `checkServerCert = true`.
- The native facade exposes `nativeAddCaCert(der)`; the correct initialization order must be respected because the trust anchor is added to the initialized Cedar runtime.
- The existence of a CA-import API does not establish that leaf-certificate or SPKI fingerprint pinning is implemented. Do not describe fingerprint pinning as supported until native verification and regression tests prove it.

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
- Ensure CA installation occurs only after Cedar is initialized and before the target connection begins. Review the actual native lifecycle ordering before wiring the UI.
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

## VPN Gate public-server testing

- Treat VPN Gate servers as untrusted public endpoints.
- The official VPN Gate server-list page publishes a per-server SSL-VPN TCP listener value (shown as `TCP: <port>`); the port varies between relays. The `/api/iphone/` CSV fields do not include this SoftEther port, so correlate the selected API record with the matching row in the official HTML server list (prefer exact hostname and IP) and never substitute the OpenVPN port or a global default.
- The official VPN Gate page documents the public relay credentials as username `vpn` and password `vpn`; the SoftEther VPN Gate extension documents the `VPNGATE` virtual hub and its public `vpn` user. Use these only for relays actually listed by VPN Gate, and keep credentials configurable in the harness rather than hard-coding them for arbitrary SoftEther servers.
- Do not infer certificate trust from the public listing or OpenVPN configuration fields.
- Prefer standard validation or a verified CA trust anchor. The server-list presence, public credentials, and a reachable SSL-VPN port do not authenticate the TLS certificate.
- If the server certificate cannot be validated and no trustworthy CA can be established, record the endpoint as TLS-unverified and skip secure acceptance. Do not disable verification merely to make the public-server test pass.
- Any explicitly insecure exploratory connection must be labelled non-acceptance and must not count as a secure test pass.

## Acceptance boundary

Passing CI, authentication, DHCP, or a TUN traffic probe does not by itself establish production readiness. Full acceptance still requires validated TLS policy, correct TUN attachment and ownership, bidirectional routed traffic, DNS behavior, socket protection/network binding, reconnect handling, and complete native teardown on physical devices.

This document is a design/acceptance contract. It does not claim that the three UI modes have already been implemented.
