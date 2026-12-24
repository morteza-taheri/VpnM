# OpenVPN server identity and authentication failure audit

- Branch: `audit/openvpn-module-wiring`
- Audited commit: `04b0e56546220dd823afe4947e06e95338c5f2fe`
- Scope: OpenVPN profile parsing/serialization, Auto Mode profile preparation, and terminal failure delivery.
- Status: findings documented; no runtime behavior changed by this document.

## 1. Evidence from the Croatia connection log

The supplied TCP/443 and UDP/1194 attempts both completed TLS negotiation and validated a certificate chain ending at `CN=opengw.net`. Both then received `AUTH_FAILED` after `PUSH_REQUEST`. Neither attempt reached an assigned tunnel address or a confirmed connected state.

The final OpenVPN parameter dump reported `tls_verify`, `verify_x509_name`, and `remote_cert_eku` as `[UNDEF]`, and OpenVPN emitted the warning that no server certificate verification method was enabled.

Conclusions:
- CA-chain validation succeeded for these attempts; that is not hostname/identity verification.
- The attempts failed at authentication, not at the configured Auto Mode 10-second deadline.
- The log alone cannot establish whether the credentials, server account policy, or server-side configuration caused `AUTH_FAILED`.
- The log does not prove that the tunnel was established.

## 2. Parser and profile serialization findings

In `vpnLib/src/main/java/de/blinkt/openvpn/core/ConfigParser.java`:

- `convertProfile()` calls `VpnProfile.clearDefaults()`.
- `clearDefaults()` sets both `mExpectTLSCert` and `mCheckRemoteCN` to false.
- `remote-cert-tls server` sets `mExpectTLSCert = true`.
- `verify-x509-name` and `tls-remote` set the name-check fields.
- `peer-fingerprint` sets the fingerprint-check field.
- The SEC-F5 block sets `mServerIdentityWarning` when a non-static-key profile has none of those checks. It warns rather than rejects.

In `VpnProfile.getConfigFile()`:
- `mCheckRemoteCN` emits a name check (using the first remote server name if `mRemoteCN` is empty).
- `mExpectTLSCert` emits `remote-cert-tls server`.
- These are independent controls. Enabling server EKU validation does not by itself bind the certificate to the intended VPN Gate endpoint.

## 3. VPN Gate domain transformation and identity mismatch risk

`OpenVpnConfigTransform.forDomain()` replaces the IP in the matching `remote` directive with a host under `opengw.net`. The observed certificate subject was `CN=opengw.net`, not the individual hostname `vpn265277249.opengw.net`.

Therefore, turning on the existing default name check without understanding its exact matching semantics and certificate SANs may reject legitimate VPN Gate endpoints. Conversely, accepting any certificate chaining to the configured CA without a server-role or identity constraint is too permissive.

Do not hard-code `opengw.net` as a universal identity rule until the certificate SAN/issuer model and all supported VPN Gate profile variants are verified. Do not derive an identity from an untrusted IP or arbitrary remote hostname.

## 4. Auto Mode terminal failure path

In `TunnelStateWatcher.updateState(..., identity)`:
- OpenVPN `LEVEL_AUTH_FAILED` is accepted only for the active session identity.
- The accepted event invokes `onAttemptFailed`.
- `AndroidConnectionAdapter` currently resolves that callback to the generic `AttemptOutcome.NATIVE_ERROR`, then `AutoConnectAttemptClass.ENDPOINT_REJECTED`.

This is prompt terminal failure handling rather than waiting for the full attempt timeout, but it loses the specific reason. The Croatia log's `AUTH_FAILED` is therefore not distinguishable in the current Auto Mode result from other native endpoint failures.

## 5. Authentication defaults

`OpenVpnAuthDefaults.applyIfMissing()` promotes a certificate-only profile with an embedded client certificate and key to user/password plus certificates, using the VPN Gate hub credentials `vpn/vpn`. Its unit tests cover the promotion and conservative no-op cases.

This helper is separate from server certificate validation. Supplying credentials to the OpenVPN management interface does not prove that the server accepted them. The observed `AUTH_FAILED` remains an authentication rejection whose precise server-side cause is unknown from the client log.

## 6. Required implementation and regression work

1. Establish a safe server-role policy for TLS client profiles. Evaluate enforcing `remote-cert-tls server` for imported client profiles, including legacy and static-key compatibility, rather than silently accepting any CA-valid certificate.
2. Establish an independently verified VPN Gate identity policy based on authoritative certificate SAN/issuer evidence. Do not use the observed CN as a fleet-wide rule without that evidence.
3. Keep custom profile directives intact; do not overwrite explicit name or fingerprint constraints.
4. Make the missing-identity condition actionable: do not merely log it and proceed silently. The policy must distinguish server-role validation from endpoint identity validation.
5. Preserve session-identity filtering while carrying a typed OpenVPN failure reason (at least authentication rejected vs generic native failure) through `TunnelStateWatcher` and Auto Mode classification.
6. Add tests for:
   - TLS client profile without role/name/fingerprint constraints;
   - explicit `remote-cert-tls server`;
   - explicit `verify-x509-name` / `tls-remote`;
   - `peer-fingerprint`;
   - static-key profiles;
   - domain-transformed VPN Gate remotes;
   - `LEVEL_AUTH_FAILED` from the active identity vs stale/foreign identity;
   - Auto Mode advancing after authentication rejection without treating it as timeout.

## 7. What has not been done

- No runtime source code was changed in this audit step.
- No certificate SAN/issuer survey across VPN Gate endpoints has been completed.
- No new unit, instrumentation, or physical-device test was run for this finding.
- No APK was built.
- `main` was not modified.


## 8. Follow-up implementation (commit `073ad730`, `aee6c594`, `7fddcee`)

A limited fail-closed improvement was added to `ConfigParser.convertProfile()`:

- Profiles declaring `client`, `pull`, or `tls-client` now set `mExpectTLSCert = true` unless the profile is later classified as static-key authentication (the existing serializer already suppresses TLS certificate directives for static-key profiles).
- This causes the generated OpenVPN client configuration to include `remote-cert-tls server`.
- It verifies server certificate key-usage / extended-key-usage for TLS server authentication. It does **not** pin a particular endpoint name and must not be described as full hostname identity verification.
- Existing explicit `verify-x509-name`, `tls-remote`, and `peer-fingerprint` parsing remains unchanged.

Regression tests were added for `client`, `tls-client`, and preserving an explicit `verify-x509-name` constraint.

Reference: OpenVPN's official manual describes `remote-cert-tls server` as requiring server-appropriate key usage and extended key usage, and recommends it to prevent a client certificate from being accepted as a server certificate.

Validation status at the time of this update:
- Source and test files were fetched back from the branch after commit.
- Android CI run `51543123532` was created for head `7fddceeeb6091cc90c83f301a254f2fffea680f9`, but was still pending; no passing test result is claimed.
- No physical VPN Gate connection test has been performed.
- Endpoint hostname/SAN validation remains an open item.


## 9. Security follow-up: do not equate server EKU with endpoint identity

A subsequent review found that the initial SEC-F5 warning predicate treated `mExpectTLSCert` as sufficient identity verification. That was too broad: `remote-cert-tls server` constrains certificate purpose, but does not bind the peer to the intended endpoint.

The predicate is now narrowed:
- `mExpectTLSCert` provides server-role validation only.
- `mCheckRemoteCN` or `mCheckPeerFingerprint` provides the endpoint identity constraint.
- A TLS profile with server-role validation but no name/fingerprint constraint retains `mServerIdentityWarning`.
- Static-key profiles remain outside this TLS warning.

Regression assertions were added to verify that role-only validation retains the warning and an explicit `verify-x509-name` constraint clears it.

This is still a warning/visibility improvement, not a fail-closed endpoint-identity policy. The UI/log delivery of `mServerIdentityWarning` must be traced and tested before claiming users are protected from this configuration. VPN Gate certificate SAN/issuer policy remains unverified.


## Branch ownership transfer (2026-12-24)

Per project direction, this VPN Gate Croatia authentication / OpenVPN profile and certificate-policy investigation is owned by `audit/openvpn-module-wiring`, not by the Auto Mode strict-audit branch. This transfer moves the audit note only; it does not claim that the outstanding certificate identity, server-side authentication cause, typed failure reason, or physical VPN Gate reproduction has been resolved. Keep any required protocol implementation and protocol-specific tests on this specialist branch. The Auto Mode branch may depend only on the generic, identity-scoped attempt-failure contract and must not change OpenVPN authentication or certificate policy.
