# SoftEtherEngine (planned)

This directory is reserved for VpnM's new Android-native SoftEther engine.

## Direction

The engine will use the official SoftEtherVPN Cedar/Mayaqua core and provide a VpnM-owned Android/JNI adapter. It will reuse VpnM's existing `VpnService`, TUN, split-routing, DNS, and application lifecycle rather than introducing a second VPN service.

The current `SoftEtherClient` submodule remains intact as a reference and fallback during development. No production backend switch is implied.

## Current state

**Isolated native-build POC; no production integration.** The official Developer Edition source is tracked as a shallow Git submodule at `upstream/`, pinned to the commit in [UPSTREAM.lock](UPSTREAM.lock). CI applies VpnM compatibility changes only to a disposable checkout; the tracked submodule and production connection path remain untouched. The API 24 and API 29 arm64 official samples have both compiled, packaged, and passed packaged min-SDK verification. The VpnM Android CI regression workflow also passed, including unit tests, SoftEther/Split Routing tests, instrumentation APK compilation and app APK builds. Runtime validation, complete socket/DNS protection, and the VpnM-owned JNI/TUN integration are still outstanding.

## Architecture, audit and roadmap

- [Architecture Decision & Development Roadmap](../docs/SOFTETHER_NATIVE_ENGINE_ARCHITECTURE.md)
- [Official SoftEther Android Client — Technical Audit](../docs/SOFTETHER_OFFICIAL_ANDROID_AUDIT.md)

## Candidate upstream snapshot

The initial Android integration candidate is the official Developer Edition repository `SoftEtherVPN/SoftEtherVPN`, pinned at commit `5be682bda753b65a24b9ee87edf336a105a9a87a` (version 5.02 at audit time). This is **not** the separate Stable 4.44 repository.

See [UPSTREAM.lock](UPSTREAM.lock) for the exact source/toolchain/dependency snapshot and [the official Android audit](../docs/SOFTETHER_OFFICIAL_ANDROID_AUDIT.md) for the reasons and open risks. The pin is imported for isolated development and reproducibility only; production adoption is not approved.

## Rules

- Keep upstream Cedar/Mayaqua changes minimal and traceable.
- Keep VpnM-specific code outside the upstream source tree.
- Pin upstream and dependency revisions.
- Do not weaken certificate verification or socket protection for performance.
- Do not replace the existing backend until the acceptance gates in the roadmap pass.

## Native build probe status

- API 24: successful arm64 APK build and packaged `sdkVersion:24` verification in [CI run 48278243347](https://github.com/morteza-taheri/VpnM/actions/runs/48278243347).
- API 29: successful arm64 native build, APK packaging and packaged min-SDK verification after correcting the disposable probe's custom-triplet ABI mapping; see [CI run 48291529346](https://github.com/morteza-taheri/VpnM/actions/runs/48291529346).
- Existing VpnM Android CI also passed on this branch, including unit tests, SoftEther/Split Routing tests and APK builds ([run 48291529357](https://github.com/morteza-taheri/VpnM/actions/runs/48291529357)). These are compile/package/regression checks only, not runtime certification or permission to replace the current engine.

## API 24 compatibility investigation

The official Android sample declares API 29 as its minimum, while VpnM supports API 24. A CI-only patch candidate is maintained at `patches/apply_android_api24_compat.py`; it replaces Android's API-28+ Bionic iconv calls with UTF-8 conversion code while leaving non-Android Unix iconv behavior intact. The patch is not applied to the tracked upstream submodule or production app. It must pass the pinned-source API 24 native build and conversion/runtime tests before adoption.


### Isolated socket-protector lifecycle primitive

A platform-neutral C callback gate now lives in `android/vpnm_socket_protector.{h,c}`. It provides fail-closed outbound socket admission and waits for in-flight callback completion before the JNI owner may release its callback context. A host-native lifecycle test is run by Android CI. This primitive is not yet wired into Cedar/Mayaqua, the Android JNI adapter, or the app's production backend; it must not be interpreted as socket protection being active.
