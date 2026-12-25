# Auto Mode PR #30 — Protocol-module split plan (2026-12-25)

Base: `main` at `30bd7c798ecf2a3606bc6ff29888da8761e09be5`
Reviewed PR head: `0dbb2d4b8b6072fe0e5cd13ebb3c70c55126a230`
PR: #30 — keep Draft; no merge authorized.

## Objective

Reduce PR #30 to Auto Mode orchestration and the minimum shared app integration required to operate the existing protocol engines. Protocol implementation, engine lifecycle, native transport, and engine-specific tests must be owned by their specialist branches/PRs. Do not remove integration bridges merely because their source imports a protocol module.

## Exact protocol-owned paths currently in PR #30

### SoftEtherClient (27 files)

```
SoftEtherClient/src/androidTest/java/vn/unlimit/softether/test/BoundedResolverInstrumentationTest.kt
SoftEtherClient/src/androidTest/java/vn/unlimit/softether/test/NativeConnectionTest.kt
SoftEtherClient/src/main/cpp/CMakeLists.txt
SoftEtherClient/src/main/cpp/softether-core/include/rudp_transport.h
SoftEtherClient/src/main/cpp/softether-core/include/softether_protocol.h
SoftEtherClient/src/main/cpp/softether-core/include/softether_resolver.h
SoftEtherClient/src/main/cpp/softether-core/include/softether_socket.h
SoftEtherClient/src/main/cpp/softether-core/src/proto/rudp_transport.c
SoftEtherClient/src/main/cpp/softether-core/src/proto/softether_nat_t.c
SoftEtherClient/src/main/cpp/softether-core/src/proto/softether_protocol.c
SoftEtherClient/src/main/cpp/softether-core/src/socket/softether_resolver.c
SoftEtherClient/src/main/cpp/softether-core/src/socket/tcp_socket.c
SoftEtherClient/src/main/cpp/test/native_test.c
SoftEtherClient/src/main/cpp/test/native_test.h
SoftEtherClient/src/main/cpp/test/test_jni_bridge.c
SoftEtherClient/src/main/java/vn/unlimit/softether/NativeLifetimeRegistry.kt
SoftEtherClient/src/main/java/vn/unlimit/softether/SoftEtherSessionOwnerPolicy.kt
SoftEtherClient/src/main/java/vn/unlimit/softether/SoftEtherVpnService.kt
SoftEtherClient/src/main/java/vn/unlimit/softether/TeardownCompletion.kt
SoftEtherClient/src/main/java/vn/unlimit/softether/controller/ConnectionController.kt
SoftEtherClient/src/main/java/vn/unlimit/softether/controller/NativeAttemptCoordinator.kt
SoftEtherClient/src/main/java/vn/unlimit/softether/model/ClientInfo.kt
SoftEtherClient/src/main/java/vn/unlimit/softether/terminal/TunTerminal.kt
SoftEtherClient/src/test/java/vn/unlimit/softether/NativeLifetimeRegistryTest.kt
SoftEtherClient/src/test/java/vn/unlimit/softether/NativeSlotRecoveryTest.kt
SoftEtherClient/src/test/java/vn/unlimit/softether/SoftEtherSessionOwnerPolicyTest.kt
SoftEtherClient/src/test/java/vn/unlimit/softether/controller/NativeAttemptCoordinatorTest.kt
SoftEtherClient/src/test/java/vn/unlimit/softether/model/ClientInfoAddressMetadataTest.kt
```

Disposition: specialist branch `audit/softether-performance-rework`. Keep native transport, resolver, protocol, service, controller, native lifetime and engine tests there. PR #30 currently contains the broken C multi-character NUL literals in `tcp_socket.c`; the specialist branch has a corrected version, but that correction is not in this PR. Do not copy it into the Auto Mode PR as an unreviewed module fix.

### SSTP (9 files)

```
sstpClient/src/main/java/kittoku/osc/control/Controller.kt
sstpClient/src/main/java/kittoku/osc/io/incoming/EchoTimer.kt
sstpClient/src/main/java/kittoku/osc/io/incoming/IncomingManager.kt
sstpClient/src/main/java/kittoku/osc/service/SstpSessionOwnerPolicy.kt
sstpClient/src/main/java/kittoku/osc/service/SstpTileService.kt
sstpClient/src/main/java/kittoku/osc/service/SstpVpnService.kt
sstpClient/src/main/java/kittoku/osc/terminal/IPTerminal.kt
sstpClient/src/test/java/kittoku/osc/io/incoming/EchoTimerTest.kt
sstpClient/src/test/java/kittoku/osc/service/SstpSessionOwnerPolicyTest.kt
```

Disposition: specialist branch `audit/sstp-module-wiring`. Keep SSTP protocol, terminal, service, tile, control and engine tests there. The PR #30 version of `Controller.kill()` still has sequential exception-sensitive cleanup; the specialist branch has a stronger cleanup orchestration but still needs injected-failure tests before it is considered complete.

### OpenVPN (11 files)

```
vpnLib/build.gradle
vpnLib/src/main/aidl/de/blinkt/openvpn/core/IOpenVPNServiceInternal.aidl
vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVPNService.java
vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVPNThread.java
vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVpnManagementThread.java
vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVpnSessionOwnerPolicy.java
vpnLib/src/main/java/de/blinkt/openvpn/core/VPNLaunchHelper.java
vpnLib/src/main/java/de/blinkt/openvpn/core/VpnStatus.java
vpnLib/src/main/java/de/blinkt/openvpn/utils/PropertiesService.java
vpnLib/src/main/java/de/blinkt/openvpn/utils/TotalTraffic.java
vpnLib/src/test/java/de/blinkt/openvpn/core/OpenVpnSessionOwnerPolicyTest.java
```

Disposition: specialist branch `audit/openvpn-module-wiring`. Keep OpenVPN core/service/management/status/launch/traffic and engine tests there. The stale global status publication gate must be fixed at the shared `VpnStatus` publication boundary and covered with A→B replacement/late-A-event tests.

## Shared app integration — do not blindly revert

These paths live in app/routing layers and are integration bridges, not automatically protocol-owned:

- `app/src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt`: Auto Mode's adapter that dispatches connect/disconnect to all three engines, captures engine-specific owner tokens, and checks teardown completion. **Keep in Auto Mode PR**, but review its imports/API calls against the stable public contracts exposed by specialist modules.
- `app/src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt`, `AutoModeEngine.kt`, `TunnelStateWatcher.kt`, `GlobalVpnTracker.kt`: Auto Mode orchestration, health verdicts and shared owner ledger/tracker. **Keep**, while ensuring they depend only on stable module APIs.
- `app/src/main/java/vn/unlimit/vpngate/activities/DetailActivity.kt`: manual connection UI and owner-scoped engine dispatch. Not Auto Mode-only; isolate manual connection changes or retain only if separately approved and required for integration.
- `app/src/main/java/vn/unlimit/vpngate/models/VPNGateConnection.kt`, `OpenVpnConfigTransform.kt`: server metadata and profile preparation. Shared app/domain integration; review separately from native engine ownership.
- `routingCore/src/main/java/vn/unlimit/routing/SessionEventIdentity.java` and `UserInitiatedDisconnectRegistry.java`: cross-engine session identity/disconnect primitives. Shared infrastructure; retain only if app and all module consumers use a compatible stable API. Their tests belong with this shared library.

## Separation rules

1. Do not delete the three protocol modules from the app build or remove their dependencies; Auto Mode and manual UI still need the installed engines.
2. Do not revert `AndroidConnectionAdapter` engine dispatch/owner-token logic simply because it imports module classes. Instead pin the adapter to stable API contracts and test each protocol's dispatch/teardown.
3. Split engine implementation commits into their specialist PRs; avoid cherry-picking whole module directories into PR #30.
4. Where Auto Mode depends on new module APIs (owner token allocation, state callbacks, teardown completion, tunnel-health evidence), either:
   - land and validate the API contract in the specialist PR first, then rebase the Auto Mode adapter; or
   - define a small app-facing interface/adapter contract in the Auto Mode PR and implement it in each specialist module PR.
5. Keep the Auto Mode PR limited to orchestration, policy, candidate selection, persisted Auto Mode settings, app-side ownership/health coordination, and tests for those responsibilities.
6. Move or split manual UI, server catalogue policy, quota, emergency-source UX, and general protocol-module work into separately approved PRs.
7. After separation, run full Gradle dependency compilation and unit/instrumentation tests on the exact resulting SHA. The old green CI and physical APK do not validate a changed/split candidate.

## Current disposition

- 47 engine-owned files across SoftEther (27), SSTP (9), and OpenVPN (11) are identified for specialist ownership.
- Four routingCore files are shared infrastructure, not engine implementation.
- Several app files are shared integration and must be reviewed by behavior, not directory name.
- No files have been reverted or moved in this planning step.
- PR #30 remains Draft and unmerged. This document is a safe split plan, not authorization to change main or merge.


## Workflow permissions finding

Reviewed `.github/workflows/android-ci.yml` at the reviewed PR head. It declares workflow-wide `permissions: contents: write`, while the workflow currently has one `build-pro` job containing both ordinary build/test/artifact steps and tag-gated GitHub Release publishing. This is broader than necessary for PR and branch CI.

Do not simply change the top-level permission to read-only: the same job's tag-gated `softprops/action-gh-release` step needs repository contents write. Safe remediation requires splitting release publishing into a separate tag-only job with `permissions: contents: write`; the build/test job should use `contents: read` (or the narrowest required permissions). Transfer only explicit release artifacts/metadata between jobs, keep secrets scoped to the release job, and verify PR runs cannot access release credentials or publish. This workflow refactor is not included in the protocol-file split yet and remains an open security gate.
