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


## Integration authorization and expanded app-scope audit — 2026-12-25

The repository owner has now explicitly authorized entering and merging the three specialist branches/PRs (#30 Auto Mode, #31 SSTP, #32 OpenVPN). This supersedes the earlier "no merge authorized" wording above. Authorization removes the need to ask again; it does **not** waive technical gates, scope separation, exact-head CI, or physical validation. Keep `main` unchanged until the resulting clean integration candidates pass review.

### Current PR heads and exact CI

- PR #30 `audit/auto-mode-strict-audit`: head `8c5b06c66922cbcb7c0e72c798a2306bcfce85b5`, 168 changed files, 1,119 commits ahead of `main`, 0 behind. The prior workflow-permission refactor head `710f4a943b237d1c3e261a39309d428f7d9a5ce8` completed successfully; the follow-up head has run `51756598898` in progress.
- PR #31 `audit/sstp-module-wiring`: head `248f078a009a37a23bc701eb499c95088246d120`, 127 changed files, 629 commits ahead and 2 behind `main`; exact-head CI `51754673304` in progress.
- PR #32 `audit/openvpn-module-wiring`: head `be4ede4438fe6cc9ba859e05cb0a40e40729358e`, 37 changed files, 239 commits ahead and 3 behind `main`; exact-head CI `51756509251` pending.

The large ahead counts are branch history, not changed-file counts. They reinforce the need to use reviewed/squashed specialist candidates rather than blindly merging all branch history.

### Additional PR #30 app-scope findings

The 168-file diff is not limited to Auto Mode and protocol code. Its 102 app files include several independent feature groups that need explicit disposition before a merge-ready Auto Mode candidate is created:

- Emergency-source ladder/configuration: `EmergencySourceConfigDao.kt`, `EmergencyLadderWiringTest.kt`, `EmergencyDefaultSeedTest.kt`.
- Manual server import/admission, quota and retention: `ManualImportStore.kt`, `ManualServerAdmission.kt`, `ManualServerStore.kt`, `ServerListCap.kt`, `ServerListUpdates.kt`, related repository tests.
- General server history/catalogue and manual detail UI: `ServerHistoryTypes.kt`, `DetailActivity.kt`, history and connection-list view-model changes.
- OpenVPN profile transformation: `OpenVpnConfigTransform.kt` and its tests; this is protocol/profile work, not Auto Mode orchestration.
- Auto Mode-owned settings and invariants that must be retained: reconnect/timeout range/default tests, custom-DNS defaults and `VpnDnsConfig.kt`, Auto Mode policy/engine/controller, owner ledger/tracker, health probe/watchdog, and their tests.
- Shared integration/UI paths (e.g. `AndroidConnectionAdapter.kt`, `GlobalVpnTracker.kt`, `StatusViewModel.kt`) need API-level review and must not be blindly removed.

Current PR #31 has 108 SSTP source/test files but also app-side Auto Mode integration and unrelated manual/import paths. Current PR #32 has OpenVPN module files plus app-side Auto Mode adapter/controller/watcher and history paths. Those cross-scope files must be assigned deliberately to the Auto Mode/shared integration candidate or a separate feature PR; do not duplicate or merge them in multiple specialist PRs.

### Workflow permission remediation status

Commit `710f4a943b237d1c3e261a39309d428f7d9a5ce8` moved GitHub Release publishing into a separate `publish-release` job with `contents: write`, leaving workflow/build/test at `contents: read`. Follow-up commit `8c5b06c66922cbcb7c0e72c798a2306bcfce85b5` gates publishing on a non-empty signed-release version and gates AAB/release-notes steps on signing availability. The previous exact-head run succeeded through the ordinary build and skipped the tag-only publisher as expected; the follow-up run is still in progress. PR #31 also changes the same workflow file, so the final integrated workflow must preserve both the release-permission isolation and the SSTP/JDK toolchain requirements.

### Merge disposition

- No direct merge of PR #30, #31 or #32 at their current heads.
- Keep all three Draft while exact-head CI and specialist tests complete.
- Build isolated candidates from reviewed file sets, preserving the stable module APIs and avoiding duplicate shared identity files.
- Resolve app feature groups into Auto Mode, specialist protocol, or separate feature PR ownership before any squash merge.
- Keep physical SSTP and OpenVPN validation as separate acceptance gates; CI success alone does not satisfy them.


## Exact-head CI passed; cross-branch API and file-overlap audit — 2026-12-25

### Exact-head CI confirmation

All three currently recorded PR heads have completed their associated push CI successfully:

- PR #30 head `fbb0908ae3b51ed58492f3523102b932a1e0d3a4`, run `51756947033`: success.
- PR #31 head `248f078a009a37a23bc701eb499c95088246d120`, run `51754673304`: success.
- PR #32 head `be4ede4438fe6cc9ba859e05cb0a40e40729358e`, run `51756509251`: success.

This is exact-head CI evidence only; it does not replace device acceptance or prove that the three PRs compose correctly.

### Shared-file overlap is substantive, not merely textual conflict

The changed-file intersection is:

- PR #30 ∩ PR #31: 15 paths.
- PR #30 ∩ PR #32: 12 paths.
- PR #31 ∩ PR #32: 5 paths.
- Five paths are changed by all three PRs: `DetailActivity.kt`, `AndroidConnectionAdapter.kt`, `AutoModeController.kt`, `TunnelStateWatcher.kt`, and `AutoConnectAttemptClassificationTest.kt`.

Important additional shared paths:
- PR #30 and #31 both change `.github/workflows/android-ci.yml` and `app/build.gradle`.
- PR #30 and #31 both change SSTP runtime paths including `sstpClient/.../Controller.kt`, `SstpVpnService.kt`, `SstpTileService.kt`, `IncomingManager.kt`, and `IPTerminal.kt`.
- PR #30 and #32 both change `routingCore/.../SessionEventIdentity.java` (this one was verified byte-for-byte identical), plus OpenVPN's `VpnStatus.java`, `OpenVPNService.java`, `OpenVPNThread.java`, `OpenVpnManagementThread.java`, and `VPNLaunchHelper.java`.

### Confirmed API-generation mismatch

The same path is not always the same implementation. In particular:

- `sstpClient/.../SstpVpnService.kt` on PR #30 has the identity-bearing `SessionStateListener` API; PR #31's version does not.
- `app/.../TunnelStateWatcher.kt` on PR #30 consumes SSTP session-state events and OpenVPN identity-state events; PR #31 uses the older SharedPreferences ROOT_STATE / generation-based SSTP failure path; PR #32 contains an older watcher plus a local OpenVPN failure callback.
- `sstpClient/.../control/Controller.kt` differs materially between PR #30 and #31. The PR #31 version contains the newer cleanup runner and failure-injection seam, while PR #30 has the newer integration/API generation.
- `AutoModeController.kt` and `AndroidConnectionAdapter.kt` are three different full-file versions. PR #31 adds an `UNATTRIBUTED_ERROR` classification for SSTP terminal errors; PR #32 adds a `LOCAL_ERROR` classification for OpenVPN client-side failures; PR #30 has neither classification in its current version.
- The PR #31 workflow adds JDK 17 toolchain installation and SSTP unit tests; PR #30's workflow isolates Release write permission and also adds SSTP unit tests. Both changes are required in a reconciled workflow, not a last-writer-wins replacement.

### Integration decisions

1. Use PR #30's identity-aware Auto Mode integration layer as the integration baseline for `TunnelStateWatcher`, `SstpVpnService`, and the shared adapter/controller surfaces; it is the only one of the three that currently consumes the session-identity event APIs.
2. Port the *behavior*, not the older full files, from PR #31: preserve its SSTP cleanup runner/exception-safety work and its neutral `UNATTRIBUTED_ERROR` classification. Adapt the service listener implementation to PR #30's identity-bearing API and retain generation/owner checks where they remain necessary.
3. Port the *behavior*, not the older full files, from PR #32: retain the OpenVPN module's identity-checked VpnStatus publication boundary and its local-failure classification, adapting the latter to PR #30's watcher/adapter interfaces.
4. Reconcile `.github/workflows/android-ci.yml` manually: keep workflow/build/test permissions read-only, isolate `contents: write` to the release publisher, preserve signed-payload gating, install JDK 17 for Gradle toolchain discovery, and execute all routing, SoftEther, SSTP, and OpenVPN unit suites.
5. Reconcile `app/build.gradle` and the five shared Auto Mode paths in one integration change. Do not merge the three PRs in sequence and assume GitHub's `mergeable=true` means the resulting code is compatible.
6. The current branches are technically mergeable individually against their current base, but they are not compositionally merge-ready. No merge is performed in this pass.

### Current next actions

- Create a clean integration candidate from `main` only after a complete source-level port map is prepared.
- Carry the module cleanup and identity-publication changes forward without overwriting PR #30's newer shared integration APIs.
- Run CI on the composed candidate, then run physical SSTP and OpenVPN validation on the Redmi Android 13 device before enabling merge.
