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


## Follow-up continuation review — 2026-12-25 (latest branch state)

This section supersedes stale head counts, CI snapshots, and the earlier statement that PR #30 lacked the two protocol-specific failure classifications.

### Current PR heads

| PR | Branch | Head | Changed files | Commits | State |
|---|---|---|---:|---:|---|
| #30 | `audit/auto-mode-strict-audit` | `362d1dd45473b8e8e6d735bba90ab803186c6677` | 172 | 1,177 | Draft, unmerged |
| #31 | `audit/sstp-module-wiring` | `195d79bf04967207587e0f0bfc55b8ad274d948e` | 127 | 632 | Draft, unmerged |
| #32 | `audit/openvpn-module-wiring` | `1b8eb2aa1ab635a779a9c9117aba5ce9871f1b90` | 38 | 242 | Draft, unmerged |

All three report `mergeable=true` against the current `main` base, but this is not evidence of compositional compatibility. The common base remains `30bd7c798ecf2a3606bc6ff29888da8761e09be5`; no PR has been merged and `main` remains unchanged.

### CI and test corrections

- PR #30 commit `3510b96b83a944e33bc02d666cdfea7b1730f133`, run `51769689482`: complete success, including app unit tests, instrumentation compilation, and Pro Release assembly. This run predates the latest test/workflow additions.
- PR #30 commit `8b15b970face25ca0c39a8f7cbeffa3f25df09ae`, run `51771267607`: app Unit Tests and the expanded module test step have passed; app instrumentation compilation was still running at the time of this update.
- Latest PR #30 head `362d1dd45473b8e8e6d735bba90ab803186c6677`, run `51771351674`: pending. This is the exact-head run required for acceptance.
- PR #31 exact head `195d79bf04967207587e0f0bfc55b8ad274d948e`, run `51767601526`: success.
- PR #32 exact head `1b8eb2aa1ab635a779a9c9117aba5ce9871f1b90`, run `51764356586`: success.

The five prior app Unit Test failures were test-contract drift, not five new production defects:
1. The OpenVPN listener-lock test expected direct callbacks in methods that now dispatch through snapshot helpers; the contract now checks the actual callback boundary outside `STATUS_LOCK`.
2. Four timeout tests still asserted 10 seconds while the approved fresh-install default and production implementation are 8 seconds. Their expectations now match 8 seconds; the persisted setting remains live and clamped to 5..30 seconds.

Additional regression coverage is now present on PR #30:
- `AutoModeReconnectTest` verifies that internal recovery retains session wedge exclusions and an explicit fresh user start clears them.
- `OpenVpnListenerLockingContractTest` checks the production `VpnStatus` begin/end, state, byte-count identity gates and the `OpenVPNService` lifecycle wiring.
- `.github/workflows/android-ci.yml` now explicitly runs `:vpnLib:testDebugUnitTest`; the app test task alone did not execute the Android-library module's own JVM tests.

### Revalidated Auto Mode invariants

The current PR #30 source confirms:
- Reconnect allowance is read from persisted settings through `du.getAutoMaxAttemptsPerServer()`; the initial default is 2, with the setting clamped to 1..10. It is tracked independently per server/protocol pair, and tests cover two extra redials before advancing to the next candidate.
- Connection timeout is read through `du.getAutoModeTimeoutSeconds()` at each protocol-attempt boundary; the approved default is 8 seconds and the range is 5..30 seconds. Each protocol receives its own budget.
- Exhausting a server/protocol reconnect allowance filters that pair and continues to the next usable protocol/candidate; it does not terminate the whole candidate loop while alternatives remain.
- The explicit user-button start path calls `resetReconnectBudget()`, which clears wedge history; internal recovery uses `start()` without that reset. The new tests pin both sides.
- Custom DNS remains wired through `VpnDnsConfig` for manual and Auto Mode SoftEther/OpenVPN paths, and SSTP's tunnel builder still reads the persisted custom-DNS preferences. The regression tests remain in the app suite.
- Production Auto Mode candidate acquisition uses `ServerListUpdates.forAcquisition(app)` and the accepted Room-backed dataset; the screen preflight checks the stored server list. Test injection seams do not change that production path.

The failure-attribution statement in the earlier cross-branch section is stale: current PR #30 already contains **both** `LOCAL_ERROR` and `UNATTRIBUTED_ERROR` in `AutoModeController.AttemptOutcome`, the adapter's per-attempt deferreds, neutral history handling, and classification tests. PR #31 carries the SSTP-specific half and PR #32 carries the OpenVPN-specific half; the current Auto Mode branch has the combined behavior. Do not re-port or overwrite it with either specialist branch's older partial version.

### Remaining integration blockers

1. **Scope separation:** PR #30 now has 172 changed files. The 47 protocol-owned files remain 27 SoftEther, 9 SSTP, and 11 OpenVPN. Its app diff also includes manual import/admission, server quota/catalogue, emergency-source, manual UI and general history work. Those feature groups need explicit ownership/split PRs before a clean Auto Mode candidate is merge-ready.
2. **SSTP cleanup API generation:** PR #31's stronger cleanup behavior depends on worker join APIs, TLS close-and-join, and secret zeroization absent from PR #30's current SSTP module. PR #30's identity-bearing `SessionStateListener`, owner and generation fencing must remain the baseline. The PR #31 `SstpCleanupRunnerTest` exercises the helper and source shape; it does not inject failures through a real/faked Controller or verify service-level owner-retention and teardown-completion semantics. The port and deterministic boundary tests remain open.
3. **OpenVPN runtime coverage:** PR #32's A→B tests exercise the reusable gate helper. The new PR #30 source-contract test pins its wiring into `VpnStatus` and `OpenVPNService`, but this is not an Android runtime test of the static status bus or listener dispatch/replay. Physical replacement/reconnect and protect-FD failure validation remain open.
4. **Workflow secrets:** workflow/build/test permissions are now `contents: read`, with `contents: write` isolated to the tag-only `publish-release` job. The signing secrets were removed from workflow-wide `env` and are now exposed only to version-tag release/decrypt steps. They are still scoped to release steps inside `build-pro`, not yet moved to a separately protected release-build job; treat this as reduced PR exposure, not the final ideal isolation.
5. **Physical install candidate:** `app/build.gradle` still reports `versionCode 172` / `versionName 2.4.38`, matching the previously installed build. Do not distribute a branch/debug artifact as an in-place update. Once a clean candidate is approved for device testing, increment the version code to 173, record branch/commit/SHA-256, and produce a release-key-signed test artifact through a trusted tag-only build. Physical SSTP and OpenVPN validation is still required.

### Current disposition

All three PRs remain Draft and unmerged. No direct or sequential merge is safe. Continue with the exact-head CI result, finish the source-level file ownership/split map, port SSTP cleanup prerequisites into the identity-aware service API, and complete physical validation before any merge to `main`.


## Exact-head recheck — 2026-12-25 19:39 +03:30

Reviewed current PR #30 head `e0ede690cfcc666e95aa8d39cd4f7a3ead45f855` against base `main` at `30bd7c798ecf2a3606bc6ff29888da8761e09be5`.

### Exact-head automation evidence

- Android CI run `51809792352` (workflow run 4513): **success**. Unit tests, Routing/OpenVPN/SoftEther/SSTP unit-test task, app instrumentation compilation, SoftEther instrumentation compilation, and debug APK assembly completed successfully. Release publishing/build steps were skipped as expected for this push.
- Auto Mode Android Instrumentation run `51809792351` (workflow run 353): **success**. Emulator setup and `Run Auto Mode Android instrumentation tests` completed successfully.
- These results apply to the exact head above. They do not prove physical-device behavior or clear the PR scope blockers.

### Current diff inventory

The live PR API reports **178 changed files**, **1,198 commits ahead**, and **0 behind** the base. The 1,198 count is branch-history metadata, not a count of code changes. The merge base is still the original `main` SHA listed above.

Changed-file categories from the current PR file list:

| Category | Files |
|---|---:|
| Auto Mode app paths and Auto Mode tests | 52 |
| Other app paths (manual UI, repository/catalogue, settings, shared app code, etc.) | 51 |
| SoftEtherClient | 28 |
| SSTP client | 9 |
| OpenVPN vpnLib | 12 |
| routingCore shared infrastructure | 4 |
| Documentation | 18 |
| CI workflows | 3 |
| Other | 1 |
| **Total** | **178** |

The earlier engine-owned inventory of 47 files is now stale: the live list contains 49 protocol-module paths (28 SoftEther, 9 SSTP, 12 OpenVPN), plus four routingCore paths. The current PR still violates the strict Auto Mode scope boundary. Do not solve this by blindly reverting app-facing adapters or deleting module dependencies; produce a clean candidate with explicit API ownership and feature-path disposition.

### Confirmed SoftEther C defect remains in this PR

In this PR's `SoftEtherClient/src/main/cpp/softether-core/src/socket/tcp_socket.c`, both IPv4 and IPv6 copy paths contain the source literal:

```c
ip_buffer[buffer_size - 1] = '\\\\0';
```

This is a multi-character constant (backslash plus zero), not the intended C NUL character constant. The specialist branch `audit/softether-performance-rework` has the corrected `'\\0'` at the corresponding paths. This is additional direct evidence that protocol implementation must not be accepted from PR #30 as part of Auto Mode. Do not patch this engine defect in the Auto Mode branch; keep it in the SoftEther specialist branch and its own validation.

### Disposition

- Keep PR #30 Draft and unmerged.
- Keep `main` unchanged.
- Preserve the exact-head CI success as evidence for the current Auto Mode changes only.
- Next required engineering step is a reviewed clean integration candidate: Auto Mode orchestration plus explicitly approved shared app/API bridges, with protocol implementation, unrelated manual/catalogue/emergency-source feature groups, and their tests assigned to specialist/separate PRs.
- No APK was built and no physical-device acceptance is claimed.
