# Upstream review: schwabe/ics-openvpn

Review date: 2026-12-14  
Target repository: `morteza-taheri/VpnM`  
Review branch: `audit/openvpn-module-wiring`  
Decision: retain VpnM's current integration; use `schwabe/ics-openvpn` as the canonical upstream reference and selectively port verified improvements. Do not replace the current module wholesale.

## 1. Upstream identity and maintenance

- Repository: https://github.com/schwabe/ics-openvpn
- Default branch: `master`
- Reviewed tree: `406ca60e28a6a927064539c32f97a0b6839f8d3f`
- Latest reviewed application version: `0.7.69`, release/version commit `f669267e2547fddca04d0bc699739137085eb633` (2026-10-25).
- Repository last pushed: 2026-12-05.
- It is the established OpenVPN for Android application and is actively maintained.
- Its README explicitly says it is an Android app, not a library intended for reuse in other projects. It also requires derivative projects using its code to comply with its GPL terms and warns that source must be published.

## 2. Relationship to VpnM

VpnM's `vpnLib` contains the same Android integration lineage and package hierarchy (`de.blinkt.openvpn`), including `OpenVPNService`, `OpenVPNThread`, `OpenVpnManagementThread`, `DeviceStateReceiver`, `ConfigParser`, profile management, management/AIDL interfaces and the native executable/library layout. This is not a candidate that needs to be adopted from scratch; it is the upstream lineage of the existing module.

The current VpnM sources are materially modified and hardened. A direct replacement with upstream files would discard VpnM-specific behavior and several safety fixes already audited.

### Verified examples where VpnM currently has stronger safeguards

| Area | Upstream reviewed source | Current VpnM source |
|---|---|---|
| Native stdout | Uses unbounded `BufferedReader.readLine()` | Enforces a 64 Ki-character maximum line and enters process-stop handling on overflow |
| Child process stop race | Calls `mProcess.destroy()` directly | Uses a volatile stop-request flag and handles stop-before-process-publication |
| Management input | Accumulates input in a String without a visible hard cap | Enforces a 64 Ki-character management-line bound and fails the session on overflow |
| Received file descriptors | Legacy protect/close flow | Checks `VpnService.protect()` result and closes received descriptors even on failure paths |
| Config parser | Legacy unbounded line reader | Uses bounded line reading and explicit parse limits |
| Device/network lifecycle | Upstream receiver implementation | VpnM has additional shutdown-state and synchronization protections |

These are source comparisons, not proof of runtime behavior. The physical tests for child-process termination and management overflow remain open gates.

## 3. What should be adopted from upstream

### A. Highest-value item: reproducible native OpenVPN build provenance

The upstream project includes a complete CMake-based native build, rather than relying only on checked-in Android shared objects. It pins source submodules for OpenVPN 2, OpenVPN 3, OpenSSL, mbedTLS, LZO/LZ4, ASIO and fmt. Its CMake pipeline builds the OpenVPN shared library, the `libovpnexec.so` executable, architecture-specific PIE assets and utility libraries.

The reviewed upstream OpenVPN 2 submodule is pinned at:

- `schwabe/openvpn @ c29ee42e48df0de5993f7b256829196e67e76006`

That native commit includes the app-custom-control protocol implementation. This is useful as a source-provenance and reproducible-build baseline, but it is not itself a demonstrated fix for VpnM's TCP hang.

The VpnM `vpnLib` tree currently contains per-ABI native binaries (`libopenvpn.so`, `libovpnexec.so`, `libovpnutil.so`) and PIE assets, but the reviewed tree does not contain the corresponding OpenVPN C/C++ source tree or an equivalent complete native CMake build. This leaves an important provenance/reproducibility gap.

**Recommendation:** create a separate, non-production build experiment that imports the exact upstream native source revisions and reproduces VpnM's existing ABI outputs. Record submodule SHAs, toolchain/NDK/CMake versions, build flags, ELF dependencies, exported symbols and SHA-256 hashes. Compare the output with the currently shipped binaries before considering any replacement. Keep this separate from the current production engine until API 24/29/33+ device tests pass.

### B. Test architecture and upstream test cases

Upstream includes Robolectric/unit tests for profile parsing, configuration generation, restrictions, IP parsing, logs and traffic history. Reuse the relevant test scenarios and fixtures as reference material, but retain VpnM's additional adversarial boundary tests. Add real-process and real-LocalSocket instrumentation tests because ordinary parser/unit tests cannot establish process termination or descriptor cleanup.

### C. Native/application version tracking

Maintain a documented upstream baseline (application commit plus each native submodule SHA). For each periodic update, compare only relevant files and port selected changes. Do not blindly replace whole directories or merge upstream's application UI, profile store, package IDs, manifest or service declarations into VpnM.

## 4. What upstream does not solve for the current acceptance blockers

- The reviewed upstream `OpenVPNThread` still uses unbounded `readLine()`; it does not provide a better overflow defense than VpnM's current implementation.
- The upstream Android network receiver uses management `network-change`/pause behavior; it does not provide an in-app traffic lockdown guarantee during Auto Mode teardown/reconnect.
- The reviewed source history for `OpenVPNThread` does not show a recent TCP startup fix that can be confidently applied to the reported TCP ESTABLISHED/no-protocol-output failure.
- Upstream native improvements and a newer OpenVPN core may be worth testing, but no evidence currently links them to the reported TCP failure.

Therefore, switching to upstream wholesale would not close the TCP, handover-leak, overflow-runtime, IPv6 or API 24 acceptance gaps.

## 5. Licensing and compliance gate

The upstream repository's `doc/LICENSE.txt` describes OpenVPN for Android as GPLv2 with additional terms/exceptions, and the README explicitly warns that using its code creates a derivative work that must comply with GPL requirements. The VpnM `vpnLib/LICENSE` file currently contains the text of GPLv3, while VpnM source headers still refer to the upstream GPLv2-with-additional-terms notice. This is a license-notice inconsistency that must be reconciled with a component-by-component license inventory before further source import or binary distribution. Do not assume the top-level VpnM license alone correctly documents every bundled component. This is a compliance flag, not legal advice.

## 6. Alternatives considered

No alternative Android OpenVPN app repository reviewed in this pass offers a stronger combination of:
- mature Android `VpnService` integration,
- long-lived OpenVPN 2 native integration,
- Android management socket and FD passing,
- ongoing maintenance,
- source-level test coverage.

For this specific module, `schwabe/ics-openvpn` remains the preferred upstream. The separate `schwabe/openvpn` repository is the corresponding native engine source, not a replacement Android app.

## 7. Decision and implementation plan

1. Keep the current VpnM Android integration and its existing hardening; do not replace it wholesale.
2. Establish an upstream baseline and file-by-file diff inventory.
3. In a separate experiment branch, reproduce native binaries from pinned upstream OpenVPN sources and compare ABI/API behavior.
4. Port only selected Android-side upstream fixes after reviewing their interaction with VpnM's Auto Mode, routingCore, profile persistence and service lifecycle.
5. Add the real child-process and LocalSocket overflow tests; preserve the current bounds and fail-closed handling.
6. Keep the TCP issue on its own diagnostic track; compare same profile/endpoint against a known-good client before changing native versions.
7. Resolve the license notice/component inventory before any new upstream code or binaries are shipped.

No source code, native binary, production engine, `main` branch or SoftEther branch was changed as part of this review.
