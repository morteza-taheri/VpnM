# External SoftEther Android Module Review — Authentication Semantics

Review date: 2026-12-21

External reference:
- Repository: https://github.com/hoang-rio/SoftEther-Android-Module
- Reviewed immutable revision: `f5754a3be65b651481c69a37f94ec120a56d76cf`
- This is a third-party Android module for VPN Gate Connector, not the official SoftEtherVPN source tree.

## Executive result

The three configuration examples describe different SoftEther authentication modes, but `AUTO` is a local credential-based heuristic, not server-side negotiation:
- `AUTO`: hashed-password mode when password is non-empty; anonymous when password is empty.
- `PASSWORD`: explicit SoftEther hashed-password authentication.
- `PLAIN_PASSWORD`: plain-password PACK field intended for a RADIUS-backed server; use only over correctly validated TLS.
- `ANONYMOUS`: intended explicit anonymous mode, but this revision has an enum/sentinel ambiguity described below.

These semantics are useful as a compatibility reference. They do not justify importing this protocol implementation into VpnM: the repository describes itself as a protocol-compatible implementation, uses a separately written C protocol stack, and cites SoftEtherVPN_Stable v4.44-9807-rtm rather than building official Cedar/Mayaqua source.

## Evidence and findings

### 1. Configuration model and enum

File: `src/main/java/vn/unlimit/softether/model/ConnectionConfig.kt`.

The enum contains `AUTO`, `ANONYMOUS`, `PASSWORD`, and `PLAIN_PASSWORD`. The README examples are:
- VPN Gate: username `vpn`, password `vpn`, `AUTO`.
- RADIUS: `PLAIN_PASSWORD`.
- Anonymous hub: empty username and password, `ANONYMOUS`.

### 2. Actual native auth selection

File: `src/main/cpp/softether-core/src/proto/softether_protocol.c`, around lines 1227–1247.

The native implementation selects:
- forced type 2: `CLIENT_AUTHTYPE_PLAIN_PASSWORD`, adding the `plain_password` PACK string.
- forced type 1: `CLIENT_AUTHTYPE_PASSWORD`, adding `secure_password`.
- otherwise: non-empty password -> hashed-password; empty password -> anonymous.

The source documents hashed-password derivation as:
`SHA1(SHA1(password + UPPER(username)) + server_random)`.

The plain-password field is serialized into the login PACK. Its use depends on the server's RADIUS configuration and correctly validated TLS; it is not a substitute for ordinary hashed-password authentication.

### 3. ANONYMOUS enum/sentinel defect

File: `src/main/java/vn/unlimit/softether/controller/ConnectionController.kt`, around lines 380–384 and 975–979.

Kotlin maps `ANONYMOUS` to integer 0. The native source also uses 0 as its default/auto-detect sentinel and only treats non-zero values 1 and 2 as forced modes. Thus `ANONYMOUS` is not distinguishable from `AUTO` in this revision.

Impact:
- With an empty password, both paths happen to choose anonymous.
- With a non-empty password, requesting `ANONYMOUS` unexpectedly selects hashed-password authentication.
- The README example uses empty credentials, so it does not reveal the defect.

A robust design would use a distinct sentinel for AUTO (e.g. -1), preserve protocol auth values 0/1/2 for anonymous/password/plain-password, validate at the JNI boundary, and test every combination. Do not copy the 0-as-both-anonymous-and-auto design.

### 4. Test fixture mismatch

File: `src/androidTest/java/vn/unlimit/softether/test/TestConfig.kt`, around lines 31–32.

The default VPN Gate test fixture sets username `vpn` but password to the empty string. With AUTO, this selects anonymous, not the README's `vpn`/`vpn` hashed-password example. The presence of those tests therefore does not prove that the `vpn/vpn` credential path was exercised.

### 5. Protocol implementation and provenance

The reviewed README calls this a protocol-compatible implementation and cites SoftEtherVPN_Stable at `v4.44-9807-rtm`. Its CMake file compiles its own `softether-core/src` protocol, PACK, NAT-T, RUDP, crypto, socket, packet and DHCP sources. It is not the official Cedar/Mayaqua source build used by VpnM's current SoftEther work.

The README declares GPLv3 for the module. Any code reuse would require a separate license/provenance review; no code was copied into VpnM.

## Relevance to VpnM

1. Preserve official SoftEther upstream source as the implementation baseline.
2. Use this repository only as a secondary behavioral reference for authentication PACK fields and test scenarios.
3. Add explicit auth-mode coverage to VpnM's official-source integration tests:
   - VPN Gate-style username/password hashed authentication (`vpn`/`vpn`, AUTO or explicit PASSWORD).
   - anonymous with empty username/password.
   - RADIUS plain-password only against a controlled RADIUS-backed test hub and validated TLS.
4. Ensure the test UI exposes auth mode unambiguously. Do not assume a test used `vpn/vpn` unless both fields were actually configured.
5. Do not import the external auth enum mapping unchanged: its ANONYMOUS=0 / AUTO=0 collision is a concrete defect.

## Scope and limitations

This is a source review of the immutable revision above. No build, server connection, device test, or interoperability test was run against the external repository. No VpnM runtime code was changed, and no merge to `main` was performed.
