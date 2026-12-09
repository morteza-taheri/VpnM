# SoftEtherEngine (planned)

This directory is reserved for VpnM's new Android-native SoftEther engine.

## Direction

The engine will use the official SoftEtherVPN Cedar/Mayaqua core and provide a VpnM-owned Android/JNI adapter. It will reuse VpnM's existing `VpnService`, TUN, split-routing, DNS, and application lifecycle rather than introducing a second VPN service.

The current `SoftEtherClient` submodule remains intact as a reference and fallback during development. No production backend switch is implied.

## Current state

**Documentation and architecture decision only.** No official-core source has been copied or vendored here yet. The upstream revision, dependency/license inventory, and Android integration design must be reviewed before source import.

## Architecture, audit and roadmap

- [Architecture Decision & Development Roadmap](../docs/SOFTETHER_NATIVE_ENGINE_ARCHITECTURE.md)
- [Official SoftEther Android Client — Technical Audit](../docs/SOFTETHER_OFFICIAL_ANDROID_AUDIT.md)

## Candidate upstream snapshot

The initial Android integration candidate is the official Developer Edition repository `SoftEtherVPN/SoftEtherVPN`, pinned at commit `5be682bda753b65a24b9ee87edf336a105a9a87a` (version 5.02 at audit time). This is **not** the separate Stable 4.44 repository.

See [UPSTREAM.lock](UPSTREAM.lock) for the exact source/toolchain/dependency snapshot and [the official Android audit](../docs/SOFTETHER_OFFICIAL_ANDROID_AUDIT.md) for the reasons and open risks. The pin is documented for audit and reproducibility only; source import and production adoption are not yet approved.

## Rules

- Keep upstream Cedar/Mayaqua changes minimal and traceable.
- Keep VpnM-specific code outside the upstream source tree.
- Pin upstream and dependency revisions.
- Do not weaken certificate verification or socket protection for performance.
- Do not replace the existing backend until the acceptance gates in the roadmap pass.
