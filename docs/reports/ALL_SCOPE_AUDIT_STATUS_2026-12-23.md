# VpnM all-scope audit status — 2026-12-23

- Repository: `morteza-taheri/VpnM`
- Working branch: `audit/auto-mode-strict-audit`
- Latest reviewed head: `8d44f2401ab92a55d04e8c01fac946a64162d7a4`
- Main baseline: `30bd7c798ecf2a3606bc6ff29888da8761e09be5`
- Branch compare: 1,022 commits ahead, 0 behind, 158 changed files.
- Main has not been modified; no merge has been performed or authorized.
- Overall decision: **NOT READY FOR MERGE**.

## 1. Changes made during this continuation

### Notification disconnect / Auto Mode

- Fixed the stale source-contract assertion that still expected the old exact text `skipInFlight && job === continuationJob`; the implementation now additionally checks the explicit user-stop flag.
- Retained the exact owner token of the just-disconnected session in `TunnelStateWatcher` until a new attempt starts, the watcher detaches, or a matching notification-stop marker is consumed.
- Auto Mode's notification-stop handler now treats active `recoveryJob` and `networkRetryJob` as pending ownership.
- The reconnect-backoff and offline-network-retry loops consume a matching notification-stop marker before admitting another dial.
- Added contract assertions for retained owner identity, stop admission during both wait states, and marker consumption before retry.
- Relevant commits:
  - `c92702703152859f38f282b2c90960eadddd5f96` — update the external-skip ownership contract test.
  - `d76ace959e954965646f2f7c865f05c71c5265d8` — retain notification-stop intent through reconnect backoff.
- Detailed note: `docs/reports/NOTIFICATION_DISCONNECT_EDGE_CASE_AUDIT_2026-12-23.md`.

### Emergency source routing

- Confirmed that `EmergencySourceFetcher()` previously created its own default `OkHttpFetcher`, rather than reusing the fetcher captured for the selected collector route.
- The repository now chooses an emergency fetcher from the exact primary path:
  - PHYSICAL → the captured physical fetcher;
  - TUNNEL / FOREIGN_VPN → the captured VPN-bound fetcher.
- If a VPN-bound fetcher is unavailable, the emergency rung fails closed rather than silently creating an unbound/default-network request.
- Removed the production updater-level emergency callback. The repository already owns the emergency rung; leaving the callback enabled could make the updater attempt the same emergency source again after a null result, without access to the captured route-bound fetcher.
- `ServerListUpdates.emergencyRecords(fetcher)` now requires an injected `HttpFetcher` and constructs `EmergencySourceFetcher(fetcher)`.
- Updated `EmergencyLadderWiringTest` to assert selected-route injection and absence of a second updater-level fetch.
- Updated stale KDoc that described the emergency dataset as a bundled local file/no-network path; the configured emergency URLs are remote and must follow the selected route.
- Relevant commit: `711a5229a4a68b642d1d23cd6045a59faa34591f`, followed by KDoc cleanup `8d44f2401ab92a55d04e8c01fac946a64162d7a4`.

## 2. CI evidence

- Exact head `e9590922`:
  - Android CI run `51346310016`: **failure**. 1,910 tests completed; one failure was `AutoModeDisconnectScopeTest.externalSkipContinuationChecksCancellationAndJobOwnershipBeforePublishing`, caused by its obsolete source-string expectation.
  - Auto Mode Android instrumentation run `51346310022`: **success**.
- The test expectation was corrected and further notification/emergency-route changes were committed after that run. Therefore the old instrumentation success does not validate the latest source.
- Latest head `8d44f240`:
  - Android CI run `51351577100`: **pending** at the time of this report; no jobs had started yet.
  - No completed exact-head result is available.
- Earlier run `51350740278` (head `d76ace95`) had its Auto Mode instrumentation job running, but it predates the emergency-route changes and is not evidence for the latest head.
- No latest-head APK artifact has been confirmed.

## 3. Remaining acceptance gates

1. Complete Android CI on exact head `8d44f240`; inspect unit-test reports, compile tasks, instrumentation compilation, APK assembly, and artifacts.
2. Run Auto Mode Android instrumentation against the exact final head; if the workflow is not automatically triggered, dispatch/enable the appropriate workflow before merge.
3. Add/execute a deterministic behavioral test for emergency-fetch route identity (the current wiring test is source-contract based); verify no emergency attempt occurs when the selected VPN-bound fetcher is unavailable and no second request occurs through the updater.
4. Verify notification disconnect physically on Redmi Note 10 / Android 13:
   - Connected state;
   - Connecting before UI state publication;
   - reconnect backoff after an unexpected disconnect;
   - offline network-retry wait;
   - manual/external-to-Auto-Mode handoff;
   - stale notification owner after a replacement tunnel starts.
5. Confirm the emergency fetch uses the intended selected network during a Wi-Fi/mobile/VPN handover; the code now reuses the captured fetcher, but the physical network transition still needs device evidence.
6. Continue the all-scope diff review. The branch currently changes 158 files and is 1,022 commits ahead of main. Auto Mode approval must not be treated as approval of protocol module changes.
7. Review protocol-module files and shared routingCore changes on their own module branches, with separate notes and ownership.
8. Verify settings migration/backward compatibility on an upgrade install, and perform the full Auto Mode protocol/retry/timeout/health test matrix.
9. Only after all gates pass, prepare the final merge report and request explicit merge authorization.

## 4. Merge protection

Do not modify `main`. Do not merge this branch. Do not call the latest source validated, physically tested, or release-ready until exact-head CI, artifact verification, and target-device acceptance are complete.

## Current continuation checkpoint (2026-12-24)

This section supersedes the branch-count and CI snapshots above.

- Reviewed branch head before this documentation refresh: `91cbaa6fa2f95b8a2f07835ee61e274470d84c5e`; main remains `30bd7c798ecf2a3606bc6ff29888da8761e09be5`.
- Current compare at that head: **1081 commits ahead, 0 behind, 170 changed files**. The branch has not diverged behind main, but its diff is substantially broader than Auto Mode.
- Android CI run `51593639717` completed successfully on `91cbaa6`. Its single `build-pro` job passed app unit tests, routing/SoftEther/SSTP unit tests, instrumentation APK compilation, Debug APK assembly (including ARM64-compatible), and signed Pro Release APK assembly.
- The head commit was documentation-only. No fresh Auto Mode instrumentation run was triggered by that commit. The Auto Mode instrumentation result recorded in the earlier section predates subsequent production changes and cannot be used as exact-final-head acceptance evidence.
- The VPN Gate `AUTH_FAILED`, endpoint, profile, and certificate-policy diagnosis has been moved by user direction to the specialist OpenVPN branch. No further diagnostic or authentication-policy code changes belong on this branch. OpenVPN 2.x session-event identity propagation remains relevant only as shared Auto Mode ownership infrastructure; the optional reflection-loaded OpenVPN 3 backend remains an explicit compatibility risk.
- The merge-readiness report was refreshed at `docs/reports/MERGE_READINESS_AUDIT_2026-12-22.md`. Its current disposition is still **NOT READY FOR MERGE**.

### Remaining merge gates

1. Run Auto Mode instrumentation against the final production-code head after all subsequent source changes; inspect raw XML and exact tested SHA.
2. Finish the full source-level review of the 170-file diff, explicitly separating Auto Mode/shared ownership requirements from unrelated module work.
3. Complete physical Redmi Note 10 / Android 13 checks for notification disconnect and replacement-session races, live custom DNS, route-aware liveness, SSTP behavior, and the SoftEther native unresolved-operation policy.
4. Verify settings migration and the required timeout/reconnect/priority behavior on upgrade and fresh install.
5. Confirm all workflow triggers remain active on both the audit branch and `main` after eventual integration.
6. Open a draft PR only after the scope and validation evidence are coherent; do not merge without a separate explicit user authorization.

**Disposition: NOT READY FOR MERGE.** No change to `main`, no merge, and no release-readiness claim.
