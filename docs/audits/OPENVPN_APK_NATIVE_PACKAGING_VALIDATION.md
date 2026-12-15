# OpenVPN 2 APK Native Packaging Validation

**Branch:** `audit/openvpn-native-reproducible-build`  
**Validation commit:** `98afc38ab6f390e6654dd3980ae34ae82851bcf0`  
**Date:** 2026-12-15  
**Status:** PASS — APK packaging, ELF metadata, JNI symbol presence, and source-to-APK provenance checks completed in CI.

## Scope

This validation checks that the OpenVPN 2 native components are packaged consistently in the Pro Debug and Pro Release APK variants, for both universal and ARM-compatible outputs. It is a static packaging and source-wiring audit; it does not claim a successful VPN connection or runtime execution on a physical device.

## CI evidence

- Android CI run [49512172933](https://github.com/morteza-taheri/VpnM/actions/runs/49512172933): **SUCCESS**
- OpenVPN native audit run [49512173139](https://github.com/morteza-taheri/VpnM/actions/runs/49512173139): **SUCCESS**
- Android CI job `build-pro`: **SUCCESS**
- Four APK packaging verifier steps: **SUCCESS**
  - Pro Debug universal: `arm64-v8a, armeabi-v7a, x86, x86_64`
  - Pro Debug ARM-compatible: `arm64-v8a, armeabi-v7a`
  - Pro Release universal: `arm64-v8a, armeabi-v7a, x86, x86_64`
  - Pro Release ARM-compatible: `arm64-v8a, armeabi-v7a`

## Checks performed

For each ABI included in each APK:

1. Required entries exist: `libopenvpn.so`, `libovpnexec.so`, and `libovpnutil.so` under `lib/<abi>/`, plus `assets/pie_openvpn.<abi>`.
2. ELF class, machine architecture, and shared-object type match the requested ABI.
3. `libovpnexec.so` and the legacy `pie_openvpn.<abi>` asset are PIE executables and declare `libopenvpn.so` as a dynamic dependency.
4. Packaged native libraries are byte-for-byte identical to the tracked production files in `vpnLib/src/main/jniLibs/<abi>/`.
5. Packaged legacy executable assets are byte-for-byte identical to `vpnLib/src/main/assets/pie_openvpn.<abi>`.
6. The expected `NativeUtils` JNI exports are present in `libovpnutil.so`:
   - `Java_de_blinkt_openvpn_core_NativeUtils_getJNIAPI`
   - `Java_de_blinkt_openvpn_core_NativeUtils_getOpenVPN2GitVersion`
   - `Java_de_blinkt_openvpn_core_NativeUtils_getOpenVPN3GitVersion`
7. The Java loader, Android-P+ native-library path, pre-P asset path, service-to-launch-helper-to-thread call chain, and legacy packaging setting match the expected source contract.

The CI log records successful ELF, byte-for-byte, PIE/dependency, JNI-export, and launch-contract checks for all four ABIs in the universal Release APK; the corresponding Debug and ARM-compatible verifier invocations also completed successfully.

## Outcome

The tested APK variants carry the same OpenVPN native payloads and legacy executable assets as the tracked production inputs. The audit also confirms the expected static JNI symbol and source-level launch/extraction wiring.

## Limitations / next validation

- Static symbol presence does not prove that every JNI call succeeds at runtime.
- APK contents and source wiring do not prove successful process startup, TUN establishment, TLS negotiation, or a working VPN session.
- No physical-device execution or live-server connection was performed by these packaging checks.
- A separate runtime acceptance pass should install the produced APKs on supported Android versions, exercise both the modern `nativeLibraryDir` and legacy asset extraction paths where applicable, and verify JNI initialization, process launch, tunnel setup, reconnect, and clean disconnect.

## Change isolation

This audit and its CI verifier are confined to `audit/openvpn-native-reproducible-build`. No merge to `main`, no replacement of production native payloads, and no changes to the OpenVPN runtime engine were made as part of this validation.
