# Official SoftEther Android core proof of concept

## Pinned upstream

- Repository: https://github.com/SoftEtherVPN/SoftEtherVPN
- Reference commit: `5be682bda753b65a24b9ee87edf336a105a9a87a`
- Android project: `SoftEtherVPN-Android/`
- Android build instructions: `BUILD_ANDROID.md`
- **Standalone POC build: successful** — GitHub Actions run [#48098881891](https://github.com/morteza-taheri/VpnM/actions/runs/48098881891) built the upstream Android debug APK for arm64-v8a at the pinned commit. Artifact: `softether-official-android-poc-arm64` (14.8 MB; available until 2026-12-22).
- This is the upstream sample APK, not an integrated VpnM build. It validates the toolchain and upstream Android project compile only; it does not establish VpnM compatibility or comparative speed.

The upstream Android project drives the real SoftEther `src/Mayaqua` + `src/Cedar` core through JNI. Its Android-specific `src/Cedar/VLanAndroid.c` bridges the core's L2 packet adapter to an Android L3 TUN descriptor. It is materially different from the current VpnM `SoftEtherClient/` implementation, which is an independent protocol implementation rather than the official Cedar/Mayaqua client core.

## Architectural comparison

| Area | Current VpnM module | Official Android implementation |
|---|---|---|
| Protocol engine | Independent C protocol/PACK/TLS/RUDP implementation | Official Mayaqua + Cedar client/session implementation |
| JNI boundary | Custom connection handle and protocol calls | Account CFG passed to `nativeConnect` |
| Android TUN | Existing VpnM service and custom L2/IP packet path | Upstream `VpnEngine : VpnService` and `VLanAndroid` L2-to-L3 bridge |
| Configuration | Host/port/hub/user/password passed as individual arguments | Native SoftEther account CFG plus AndroidOptions |
| TLS trust | Current custom SHA-256 TOFU store; existing pins now checked before login | Android system CA anchors can be seeded, but upstream default CFG sets `CheckServerCert=false`; this must be changed and tested |
| Routing | VpnM's existing split/per-app routing implementation | AndroidOptions and upstream VpnEngine route builder; requires explicit mapping |

## Integration implications

This is not a drop-in library replacement. The official Android sample owns its own `VpnService` lifecycle and TUN descriptor. VpnM already owns a service lifecycle, split routing, per-app exclusions, Auto Mode, server selection and reconnection policy.

The POC should therefore keep the VpnM service and UI as the product boundary, and adapt the official JNI/core interface behind the existing connection abstraction. Do not run two independent `VpnService` instances or create two TUN interfaces.

The main integration work is:

1. Map VpnM server configuration to a native SoftEther account CFG (hub, server, port, authentication type, credentials, connection count, encryption/compression).
2. Use the existing VpnM `VpnService` TUN descriptor with the official `nativeSetTunFd` bridge, or isolate and adapt `VLanAndroid` so it never creates a second service/interface.
3. Map IPv4/IPv6 address configuration and route lists to VpnM's existing split-routing policy.
4. Preserve per-app routing, excluded applications, reconnect ownership, cancellation and network handover semantics.
5. Map official native status, error and negotiated address information to the current controller and Auto Mode.
6. Retain VpnM's current backend as a selectable fallback until device acceptance is complete.

## Security gate

The upstream Android sample seeds Android system CA certificates into Cedar, but its default account CFG currently writes `CheckServerCert=false`. Therefore the official core must not be assumed secure merely because it is upstream code.

For public VPN Gate endpoints that use self-signed certificates, define an explicit trust policy before enabling certificate verification. The candidate must support:

- Valid public CA chains where available.
- Stored endpoint pin validation before credentials are sent.
- First-use trust confirmation/bootstrap rather than silently disabling verification.
- Pin mismatch and missing-certificate fail-closed behaviour.
- Re-checking any separately established additional data/control TLS sessions where appropriate.

## Reproducible build requirements

The upstream `BUILD_ANDROID.md` currently specifies:

- JDK 25 / modern Gradle wrapper.
- Android SDK platform 36 (35/36 are documented).
- Android NDK `30.0.16248370`.
- Android SDK CMake `4.1.2`.
- vcpkg manifest dependencies: OpenSSL, libsodium and zlib.
- ABI triplets, one per build: `arm64-android`, `x64-android`, or `arm-neon-android`.

These requirements differ from VpnM's current Android CI container. A separate workflow, `.github/workflows/softether-official-core-poc.yml`, builds the upstream Android project at the pinned commit so that the candidate's toolchain and core build are validated independently.

## Acceptance criteria

The POC build is only the first gate. Before considering replacement, the integrated candidate must pass:

- TCP and UDP/RUDP connections to the same test servers used by the current backend.
- Anonymous, hashed-password and supported hub authentication cases.
- Correct VpnService socket protection and TUN ownership.
- IPv4, IPv6, split routes and per-app exclusions.
- Auto Mode cancellation, reconnect, teardown and network handover.
- At least 10 matched connection runs per transport, reporting median and p90 for TCP connect, TLS, protocol/auth, DHCP/configuration and first useful traffic.
- Matched upload/download throughput, RTT, jitter, loss, CPU and battery tests against desktop and the current Android backend.

Do not switch the production backend based only on a successful APK build or a faster TLS handshake.
