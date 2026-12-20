# Auto Mode Strict Audit Report

- Repository: `morteza-taheri/VpnM`
- Audit branch: `audit/auto-mode-strict-audit`
- Baseline: `edae9b9472c39d46c07a843f656eb69a1072def8` (`main`, 2026-12-11)
- Status: IN PROGRESS — static review and multiple race/network remediations committed; broader audit and CI validation remain open.
- Production branch: untouched.

## Scope

Review the Auto Mode state machine, Android connection adapter, candidate/protocol eligibility, retry/recovery, network-loss handling, tunnel liveness, server quarantine, ranking, history, lifecycle/concurrency, UI/ViewModel wiring, and automated tests.

## Initial findings

### AM-008 — `disconnectNow()` was outside the transition lock
- Severity: HIGH
- File: `app/src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt`
- Area: `disconnectNow()` versus `startRecoveryIfCurrent()` / `startLocked()`.
- Evidence: the delayed recovery admission validates its epoch and starts the new run while holding `transitionLock`; `stop()` uses that same lock, but `disconnectNow()` previously incremented `sessionEpoch`, cancelled jobs, and published `Disconnected` without it. An explicit disconnect could therefore interleave after the recovery epoch check but before `startLocked()`, then the stale recovery could start after the disconnect returned.
- Remediation: the entire explicit-disconnect transition is now serialized under `transitionLock`. Added a deterministic JVM race test: hold recovery admission inside its in-lock guard, concurrently invoke `disconnectNow()`, then release admission and assert the final state is Disconnected and no run remains active.


### AM-007 — Delayed tunnel-recovery/fresh-cycle restart had a final check-then-start race
- Severity: HIGH
- File: `app/src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt`
- Areas: `onUnexpectedDisconnect()` and `scheduleFreshCycle()`.
- Evidence: both recovery coroutines re-checked the session epoch and Auto-Reconnect setting after their backoff, then mutated run state and called `start()` outside the same critical section used by `stop()`. A concurrent Stop could therefore win after the final check but before `start()` acquired `transitionLock`.
- Remediation: added `startRecoveryIfCurrent()`, which validates epoch, running state, Auto-Reconnect, physical network and caller-specific guards and publishes the recovery run under `transitionLock`. Both unexpected-disconnect recovery and fresh-cycle recovery now use this single admission gate. Removed the superseded detach helper. Added a stale-recovery regression assertion.


### AM-006 — Disabling Auto-Reconnect while offline did not revoke an armed retry
- Severity: MEDIUM-HIGH
- File: `app/src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt`
- Area: `scheduleNetworkRetry()`.
- Evidence: the setting was checked only when the retry was first armed. If the user disabled Auto-Reconnect during the offline wait and connectivity later returned, the already-running retry could still dial.
- Remediation: re-read the live setting on every retry poll and again inside the atomic retry-admission lock. Added a JVM test that arms a retry, disables the setting while offline, restores connectivity, and asserts that no server is dialled.


### AM-005 — Old run can arm a retry using a post-stop epoch
- Severity: HIGH
- File: `app/src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt`
- Areas: `runAutoMode()`, `stopForNetworkLoss()`, `scheduleNetworkRetry()`, and recovery/fresh-cycle deferrals.
- Evidence: the network retry scheduler previously captured `sessionEpoch` only when it was called. A run that had already been stopped but was still unwinding a non-cancellable teardown could call the scheduler after the stop and accidentally capture the *new* epoch. The stale-retry admission guard alone cannot reject this case because the stale run would have minted a fresh token.
- Remediation: capture `runEpoch` at the start of `runAutoMode()`, pass it through every run-owned network-loss path, make `stopForNetworkLoss()` refuse to publish/retry after the epoch changes, and pass the captured recovery epoch from recovery/fresh-cycle paths. Added a source-contract regression guard.


### AM-004 — Connectivity retry has a stop-vs-start check-then-act race
- Severity: HIGH
- File: `app/src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt`
- Area: `scheduleNetworkRetry()`.
- Evidence: the retry coroutine checked `sessionEpoch` and then called `start()` outside `transitionLock`. A concurrent `stop()` could increment the epoch and finish between that check and `start()` acquiring the lock, allowing the stale retry to resurrect Auto Mode after an explicit user stop.
- Remediation: added `startNetworkRetryIfCurrent()`, which checks epoch, active-run state and connectivity and publishes the new run under the same `transitionLock` used by stop/disconnect. Added a deterministic JVM regression test for stale-epoch admission.


### AM-001 — OpenVPN profile construction failures are swallowed
- Severity: HIGH
- File: `app/src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt`
- Area: `connectOpenVpn()`, profile parsing/configuration/start sequence.
- Evidence: the method catches `Exception`, logs `OpenVPN profile build failed`, and returns normally. The controller therefore cannot distinguish a failed launch from a launch that is pending a tunnel callback. The attempt can consume its full timeout and be misclassified as a server timeout.
- Required remediation: preserve diagnostic logging but propagate the failure to the controller (or report a dedicated terminal attempt outcome); never silently treat a local profile/launch error as a remote server timeout.
- Required tests: malformed profile, profile conversion failure, and launch exception must terminate promptly, trigger correct teardown policy, and must not be recorded as a server timeout/wedge.

### AM-002 — Missing/invalid candidate payload silently returns
- Severity: HIGH
- File: `app/src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt`
- Area: `connect()`.
- Evidence: `candidate.payload as? VPNGateConnection ?: return` occurs before the service is started and before a terminal failure is reported. A malformed candidate can leave the global tracker in CONNECTING while the controller waits for an event that cannot arrive.
- Required remediation: fail explicitly with a typed local-data/invalid-candidate failure; do not silently return.
- Required tests: null and wrong-type payloads must fail promptly and must not leave the global tracker in CONNECTING.

### AM-003 — SoftEther missing IP silently returns
- Severity: MEDIUM
- File: `app/src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt`
- Area: `connectSoftEther()`.
- Evidence: when domain-based dialing is disabled, `conn.ip ?: return` exits without dispatching a connection or reporting a local eligibility failure.
- Required remediation: validate the selected dial address before publishing/starting an attempt, or propagate an explicit local-data failure.
- Required tests: missing IP with IP dialing selected must not wait for the per-attempt tunnel timeout or penalize the server as unreachable.

### AM-009 — Network loss between protocol attempts could still trigger another dial
- Severity: HIGH
- File: `app/src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt`
- Area: inner `for (protocol in protocolOrder)` loop in `runAutoMode()`.
- Evidence: the post-attempt physical-network check ran only after `awaitArmedOutcome()`. A local `adapter.connect()` exception is intentionally recorded as NEUTRAL and executes `continue` to try the next protocol on the same server. That path bypassed the post-await network check; the next protocol iteration checked coroutine activity but not physical connectivity, so Auto Mode could issue another protocol dial while offline. The outer server-level guard did not help because the loop had not advanced to another server.
- Remediation: re-check `isNetworkAvailable()` at the start of every protocol iteration and route loss through `stopForNetworkLoss()`, which tears down without server penalty and schedules the existing bounded network retry using the originating run epoch.
- Regression test: `networkLossAfterConnectExceptionStopsBeforeNextProtocol()` makes the first protocol throw after the test flips connectivity offline; it asserts the second protocol is never dialled, terminal state is `ERROR_NO_NETWORK`, and the server receives no wedge strike.
- Commits: controller fix `53a81a9486fed9edb2ea4089c92a1fba52e3ae80`; regression test `008b9731698c8ba314a32e721b3f703bd58fba37`.
- Validation: pending CI; no physical-device claim.

### AM-010 — Local pre-dial work could consume the endpoint timeout and falsely wedge an undialled server
- Severity: MEDIUM
- File: `app/src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt`
- Area: per-protocol deadline creation versus `setState(Connecting)` and `armTunnelWatch()`.
- Evidence: the protocol deadline was created before publishing the Connecting state and arming the tunnel watcher. Both are local preparation steps. If a synchronous state observer or watcher setup consumed the remaining budget, `withTimeoutOrNull(0)` would skip `adapter.connect()`; the resulting `TIMED_OUT` outcome could then enter the server-wedge path even though the endpoint was never dialled.
- Remediation: start the protocol deadline immediately after state publication and watcher arming, at the actual dial boundary. The attempt history start timestamp now uses that same boundary.
- Regression test: `localConnectingStatePublicationDoesNotConsumeProtocolDialTimeout()` injects a 450 ms local Connecting observer delay against a 300 ms test timeout, then asserts that the adapter still dials, the tunnel connects, and no server wedge is recorded.
- Commits: controller fix `c0913c649dada9b377a954300ce360cac25bac90`; regression test `e38aad828eb09037fb8e9fa52fa4570bc8c84fb1`.
- Validation: pending CI; no physical-device claim.

### AM-011 — Network loss during native-slot wait could still launch the recovery dial
- Severity: HIGH
- File: `app/src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt`
- Area: `NATIVE_BUSY` recovery path after `awaitNativeSlotRelease()`.
- Evidence: the normal protocol boundary guard runs before the initial attempt, but the NATIVE_BUSY branch can wait for the process-wide native slot and then immediately issue a second `adapter.connect()` within the same protocol iteration. If the physical uplink disappears during that wait, the recovery dial previously bypassed both the next protocol-boundary check and the post-await network check.
- Remediation: re-check physical connectivity after slot release and immediately before arming/issuing the recovery dial; route loss through `stopForNetworkLoss()` without endpoint penalty.
- Regression test: `networkLossDuringNativeSlotWaitStopsBeforeRecoveryDial()` makes the first outcome NATIVE_BUSY, drops connectivity while the fake native slot wait completes, and asserts that only the original dial occurred and the terminal state is `ERROR_NO_NETWORK`.
- Commits: controller fix `be43ee722740c06de9f8c63d46883ad382c88d0c`; regression test `c1ba7fd3d6397b958cc65f49701877be4124dc3c`.
- Validation: pending CI; no physical-device claim.

### AM-012 — The known-good fast path retained the pre-dial timeout bug
- Severity: MEDIUM
- File: `app/src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt`
- Area: the separate known-good fast-path attempt before the normal server walk.
- Evidence: AM-010 corrected the normal protocol loop, but the fast path has its own deadline and still created `fastStartedAt` before the network snapshot, Connecting-state publication, and watcher arming. The same local setup delay could therefore skip `adapter.connect()` and misclassify a server that was never dialled.
- Remediation: move the fast-path attempt timestamp/deadline to immediately after `setState(Connecting)` and `armTunnelWatch()`, matching the normal path.
- Regression test: `fastPathStartsTimeoutAfterLocalStateAndWatcherPreparation()` pins the required source ordering so this separate path cannot drift back.
- Commits: controller commits `0dd0676f325f2ae9c49e203e2ff9510483a5136f` and `0b319bfb8a88d6d1aa2083c23e4f370052f05425`; regression-test commits `95e409a56f56f09dee4412c310d33e7b550d0837` and `4f1de7a69c8570f4711efc61c34486f88f9f20a8`.
- Validation: pending CI; no physical-device claim.

### AM-013 — Fast path lacked a final connectivity check before its dial
- Severity: HIGH
- File: `app/src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt`
- Area: known-good fast-path setup between Connecting-state publication and `adapter.connect()`.
- Evidence: the normal protocol loop now checks connectivity at its protocol boundary, but the fast path is a separate dial path. It previously checked connectivity only after the connect/wait sequence. A physical network loss during fast-path local preparation could therefore still launch the fast-path connection while offline.
- Remediation: after arming the fast-path tunnel watcher and immediately before reading the timeout/starting the dial clock, re-check connectivity and route loss through `stopForNetworkLoss()`.
- Regression test: `fastPathStartsTimeoutAfterLocalStateAndWatcherPreparation()` now also pins the presence/order of the pre-dial network guard.
- Commits: controller fix `9d6bd88e84fe0604eb98e0c94b9694b38c568f1c`; test update `a58d17ca0074802a6dc1cc7c3062abdab943b555`.
- Validation: pending CI; no physical-device claim.

## Strict acceptance criteria

1. Every attempt has one terminal outcome: connected, endpoint/native failure, timeout, local configuration/data failure, permission refusal, cancellation, network loss, or native-slot refusal.
2. Local failures and physical-network failures never increment server failure/quarantine/wedge penalties.
3. No attempt can remain indefinitely in CONNECTING; all waits and teardown waits are bounded and cancellation-safe.
4. Stop/disconnect must win every race against retry/recovery/skip and must never resurrect a tunnel.
5. A manual/third-party VPN must not be torn down by Auto Mode.
6. A server is eligible only when the selected protocol has all required capabilities and local artifacts (notably cached OpenVPN profile bytes).
7. Protocol priority is preserved exactly as configured; unsupported or non-automatable protocols are skipped explicitly.
8. Reachability evidence is protocol/transport-specific and must not infer one protocol's health from another.
9. Tests must cover adverse interleavings, duplicate callbacks, cancellation, timeouts, network handover, process/service lifecycle, and malformed data—not only happy paths.
10. CI results and physical-device acceptance are reported separately. JVM tests do not prove Android service, VPN routing, or real-server behavior.

## Validation status

- Branch creation: complete.
- Static review: in progress.
- Code changes: adapter remediation `a2ad96dc760b8157e457a0d2b1453098fde51a9c`; atomic network-retry admission `4a347f616ef28b601f683357f9bb90080d947ad3`; originating-epoch propagation `b13e160ff1f3efee362b1d51429c32b3583b50b7`; live Auto-Reconnect revocation `a6872ddaa78b641d5d4cf20e971c7f6488baeb1a`; atomic delayed-recovery admission `ebc4ba32396c7eb5245fc1e195df2031821ee27f`.
- Regression guards committed in `3563ce4de3ddb9a0ff9a382a5470e1ead30dc6b7`, `72c51047ce8d17a714aeb2427e5baa42e3821401`, `a13b096989a287898189fd12f5c83db861017bf0`, `7c7ac66b2904524e4e9dc16f97a2c43ec03847c4`, and `c4f20b6a155ff4f28c1a96f03e14bd71ac7f618d`.
- Android CI for the latest commit: queued/pending at time of this report; the prior run was cancelled when the follow-up commit arrived.
- Automated tests: not yet confirmed passing.
- Physical device tests: not run.
- No claim of production readiness or merge approval.

## First remediation

Commit `a2ad96dc760b8157e457a0d2b1453098fde51a9c`:
- Invalid/missing candidate payload now throws an explicit local-data exception.
- SoftEther now rejects missing hostname/IP explicitly instead of returning silently.
- OpenVPN profile parsing/configuration/launch exceptions are logged and rethrown. The controller's existing exception path records a neutral local failure, performs non-cancellable teardown, and advances to the next protocol without charging the endpoint.

Commit `3563ce4de3ddb9a0ff9a382a5470e1ead30dc6b7`:
- Added a source-contract regression test for all three failure-propagation requirements.
- This source-contract test is a regression guard, not a substitute for Android adapter integration tests. Follow-up work must add tests with controllable launch/service boundaries where feasible.

## Remaining high-risk audit areas

- Race analysis for stop vs. connect completion, skip vs. reconnect, and duplicate tunnel-loss callbacks.
- Ensure all coroutine jobs are owned/cancelled and no callback from an old attempt can mutate a new attempt.
- Validate physical-network detection during VPN handover and Doze; distinguish physical internet loss from VPN transport.
- Verify timeout accounting across connect setup, tunnel wait, native-slot wait, and teardown; no unbounded cumulative wait.
- Verify every protocol eligibility predicate matches the exact adapter dial requirements.
- Audit liveness probe false positives/negatives and the multi-connection ramp-up grace.
- Audit history/quarantine semantics so local errors, user cancellation, permission refusal, and network loss never punish servers.
- Audit ranking determinism, identity/deduplication and large-list behavior.
- Inspect ViewModel/UI state transitions and process/service recreation.
- Execute the complete CI suite, then Android instrumentation and real-server/device acceptance. CI green alone is not device proof.

## Second remediation — stale network retry race

Commit `4a347f616ef28b601f683357f9bb90080d947ad3` moves retry admission into `transitionLock`, the same monitor used by user stop/disconnect. The epoch validation and run publication are now one atomic transition; a retry from a pre-stop epoch cannot start after the stop has completed.

Commit `72c51047ce8d17a714aeb2427e5baa42e3821401` adds a JVM regression test that captures an epoch, stops the controller, and verifies that retry admission for the stale epoch is rejected without dialing.

This test proves stale-epoch rejection at the admission seam. It does not replace stress testing of real concurrent callbacks or Android service teardown.

## Third remediation — originating-session epoch propagation

Commit `b13e160ff1f3efee362b1d51429c32b3583b50b7` binds network-loss retry scheduling to the epoch captured at the start of the owning run. It also prevents `stopForNetworkLoss()` from overwriting the user's Disconnected state or scheduling a retry when the session was stopped while non-cancellable teardown was in flight. Recovery and fresh-cycle deferrals now pass their already-captured epoch rather than minting a new one.

Commit `a13b096989a287898189fd12f5c83db861017bf0` adds a regression source-contract test for this ownership rule.

The new tests still need execution in CI; source-contract assertions do not prove all thread interleavings.

The session-epoch remediation was further tightened in `567731641c4ff37e64991b4e0a1af76d2dff3f9c`: `stopForNetworkLoss()` now publishes `ERROR_NO_NETWORK` and clears the run slot under `transitionLock`, so a user stop cannot be overwritten by a late terminal-state update after the epoch check. Commit `1a15ae680cd937f04927f5e91b15e82bd9dc263b` adds a regression source-contract check for this atomic publication.

## Fourth remediation — live Auto-Reconnect preference

Commit `a6872ddaa78b641d5d4cf20e971c7f6488baeb1a` re-reads the Auto-Reconnect preference during the offline wait and checks it again at atomic retry admission. Disabling the feature while waiting now revokes the already-armed retry.

Commit `7c7ac66b2904524e4e9dc16f97a2c43ec03847c4` adds a behavioral JVM test that changes the preference while offline, restores connectivity, and verifies that no server is dialled.

## Fifth remediation — atomic delayed recovery admission

Commit `ebc4ba32396c7eb5245fc1e195df2031821ee27f` adds a shared atomic admission gate for delayed unexpected-disconnect recovery and fresh-cycle recovery. It validates the originating epoch, running state, live Auto-Reconnect preference, physical connectivity, and the manual-connection guard before publishing a new run under `transitionLock`. The now-obsolete `detachSelfFromRecoverySlot()` path was removed in `bee4ded9880b36230ce65e1d72ae5c095409ccfc`.

Commit `c4f20b6a155ff4f28c1a96f03e14bd71ac7f618d` extends the stale-session regression test to cover both connectivity retry and delayed tunnel recovery admission.

## Sixth remediation — explicit disconnect participates in transition ownership

Commit `45ee65821934e9f5898c23e592ac975039716ef4` moves the complete `disconnectNow()` transition under `transitionLock`. This makes explicit disconnect linearizable against delayed recovery admission and ordinary starts, matching the existing `stop()` contract.

Commits `2c5ef3cbc9c8cfba6f6801963e9132ffa541b47c`, `4a8bda20d578f1d497fae038977ef03525227589`, and `f0dd3bff3ac6c4bc0982a44ee377925da5932b7d` add a deterministic concurrency test seam and regression test. The test deliberately holds recovery admission inside its critical section while another thread calls `disconnectNow()`; it verifies the disconnect wins the serialized transition and leaves no active run.

## CI correction

The first CI run at `c4f20b6a155ff4f28c1a96f03e14bd71ac7f618d` failed during test compilation because the new test file used `scope.cancel()` without importing `kotlinx.coroutines.cancel`. Commit `100e3e3509fa99be33fa677fe7679edc41499967` adds the missing import. The rerun and all later changes remain subject to a fresh successful CI run; a source change is not considered verified until that run completes.

## Seventh remediation — protocol-boundary network guard

AM-009 was found while tracing exception paths: a local connect exception advances to the next protocol, and previously that `continue` bypassed the network check after tunnel waiting. Commit `53a81a9486fed9edb2ea4089c92a1fba52e3ae80` adds a physical-network check before every protocol dial. Commit `008b9731698c8ba314a32e721b3f703bd58fba37` adds a behavioral regression test for the exact exception/offline interleaving. The test and full CI run are pending; this change remains isolated on the audit branch.

## Eighth remediation — start timeout at actual protocol dial

AM-010 moves the per-protocol deadline and attempt-start timestamp to immediately after Connecting-state publication and watcher arming. This prevents local setup latency from being misclassified as endpoint timeout. Regression coverage is committed; CI is pending.

## Ninth remediation — re-check connectivity after native-slot wait

AM-011 closes the NATIVE_BUSY recovery sub-path: a network can disappear while the controller waits for the previous native operation to release the process-wide slot. The controller now checks connectivity again before the retry dial. The exact interleaving is covered by a regression test; CI is pending.

## Tenth remediation — align known-good fast-path timeout

AM-012 applies the same actual-dial timeout boundary to the separate known-good fast path. Its test pins the order of Connecting-state publication, watcher arming, and timestamp creation. CI remains pending.

AM-012 refinement: the fast-path timeout provider is now read before starting the clock as well, matching the normal loop's ordering and excluding provider-read latency from the attempt budget. Test ordering assertion updated accordingly.

## Eleventh remediation — fast-path connectivity boundary

AM-013 adds the same just-before-dial physical-network check to the known-good fast path, which is outside the normal protocol loop. Its source-order regression assertion now checks this guard as well as the timeout boundary. CI remains pending.

### AM-014 — Teardown broadcast could stop a different protocol's newer/manual session
- Severity: HIGH
- Files: `app/src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt`, manual launch paths in `DetailActivity.kt`, and the SoftEther/OpenVPN/SSTP service command handlers.
- Area: teardown ownership and cross-protocol lifecycle.
- Evidence: the adapter's previous `dispatchDisconnectIntents()` unconditionally sent DISCONNECT to SoftEther, OpenVPN, and SSTP and reset the OpenVPN profile selection, regardless of which protocol the current Auto Mode attempt had started. The service handlers act on their own live controllers: SSTP's non-CONNECT branch cancels reconnect work and disconnects its controller; OpenVPN's DISCONNECT branch calls `stopVPN(false)`; SoftEther's branch calls `stopVpn()`. Manual launch paths in `DetailActivity` start these services directly, and can run independently of the Auto Mode adapter. A stale Auto Mode cleanup therefore had a wider blast radius than the attempt it owned.
- Remediation: introduce a pure protocol-to-engine teardown policy. SoftEther TCP/UDP may stop only SoftEther; OpenVPN TCP/UDP may stop only OpenVPN and clear its profile selection; SSTP may stop only SSTP; null/L2TP ownership maps to no target (fail closed). Apply the same scoped policy to normal disconnect and skip cleanup. Before publishing DISCONNECTING, compare the tracker protocol with the attempt protocol; stale cleanup for SoftEther must not overwrite an unrelated OpenVPN/SSTP tracker state. The native recovery-teardown hook remains explicitly SoftEther-only because it exists to recover the SoftEther process-wide native slot.
- Regression tests: `AutoModeDisconnectScopeTest` asserts the exact single-engine target for each automatable protocol, an empty target for unknown/non-automatable protocols, that dispatch uses the policy (not the old zero-argument broadcast), and that a stale teardown cannot publish DISCONNECTING over a different tracked protocol.
- Commits: scoped dispatch `a23fd8acd844931d231b4cfb3961dc7e983e960d`; tracker ownership guard `2ede68f7de1dd416c1e68cf8999d843f52492327`; policy/source-contract tests `87494b2d8f63a9380b43205d73c747108e74aabc`, `0546b5f114532d48b1808f63b291deb7151cc1fc`,  `94301685f6cf7969d49cb8905168a74976644a10`, and `549a2c71f073218f4550543dc8ac595fe70e9911`.
- Residual risk: protocol scoping does not by itself distinguish two successive sessions of the SAME protocol (for example, a manual OpenVPN session replacing an Auto Mode OpenVPN attempt). A service-level generation/owner token or an explicit manual-start/Auto Mode arbitration gate is still needed to prove that same-engine stale cleanup cannot stop a replacement session. The skip path also retains its protocol owner until the controller's suspending cleanup has had a chance to await the correlated SoftEther teardown; a regression guard covers this ordering. This audit does not claim that same-protocol ownership race is closed.
- Validation: CI pending for this change. The new JVM tests verify routing selection and tracker protocol preservation, not an Android service-level manual-connect race. Real-device validation remains required.

### AM-015 — Protocol-scoped teardown still lacks same-engine session ownership
- Severity: CRITICAL
- Files: `AndroidConnectionAdapter.kt`, `SoftEtherVpnService.kt`, `OpenVPNService.java`, `SstpVpnService.kt`.
- Area: stale teardown versus replacement session of the SAME engine.
- Evidence:
  - OpenVPN: `DISCONNECT_VPN` is handled by an unconditional `stopVPN(false)`; the command carries no expected session/generation identity. This stops whichever OpenVPN management session is current when the service processes the intent.
  - SSTP: `ACTION_VPN_CONNECT` increments `sessionGeneration`, but the non-CONNECT branch (including DISCONNECT) unconditionally cancels reconnect work, disconnects the current controller, and closes the service. The existing generation protects asynchronous cleanup after a replacement, but is not checked by the incoming disconnect command.
  - SoftEther: `stopVpn()` captures the service's CURRENT `sessionPolicy.sessionGeneration` when the command is processed. Its internal resource invalidation is generation-aware, but the disconnect intent does not carry the generation owned by the Auto Mode attempt. A delayed old intent can therefore nominate the replacement session as the session to tear down.
  - The adapter's current protocol field identifies an engine, not a particular connection instance. Thus AM-014's engine scoping does not prove session ownership.
- Impact: if a manual or newer Auto Mode connection of the same protocol replaces the original session before an older queued teardown is processed, that teardown can still stop the replacement tunnel. The exact timing depends on service command delivery and session replacement; it is a credible high-impact race and must be closed before release.
- Required remediation design: allocate a unique owner/generation token BEFORE every connection start (Auto Mode and manual), attach it to the connect intent, persist it as the service's current session owner, and require every Auto Mode teardown to carry its expected owner token. A service must ignore a teardown whose expected token differs from its current owner. Token creation and service ownership must cover every manual entry point and reconnect path; a missing/unknown token must fail closed for Auto Mode teardown. Preserve existing SoftEther teardown-attempt IDs separately: attempt identity correlates completion, while session owner identity authorizes which session may be stopped.
- Validation required: deterministic service-level tests for (1) old same-protocol teardown delivered after replacement connect, (2) teardown delivered before replacement connect, (3) duplicate teardown, (4) null/missing owner token, (5) manual and Auto Mode starts interleaved, and (6) process/service recreation. Run instrumented tests and physical-device acceptance after JVM/CI passes.
- Status: FOUND, NOT FIXED. No claim of same-engine ownership safety is made.
- Evidence references: OpenVPN `onStartCommand()` DISCONNECT branch; SSTP `onStartCommand()` CONNECT generation bump and unguarded else branch; SoftEther `stopVpn()` captures the current generation internally. See the source files listed above.



### AM-015 implementation trace — additional ownership entry points

A second pass over all service launch and notification paths identified several integration points that must be included in the fix; changing only the Auto Mode adapter would leave bypasses:

- **OpenVPN launch:** manual profile launch is routed through `VPNLaunchHelper.startOpenVpn()`, which obtains the service Intent from `VpnProfile.getStartServiceIntent()`. The owner token therefore needs to be attached to that start Intent (or through a compatible overload) so the service can install the new owner before starting/replacing the OpenVPN process.
- **OpenVPN notification disconnect:** `OpenVPNService.addVpnActionsToNotification()` creates a `DISCONNECT_VPN` PendingIntent without any owner identity. A notification from an old session could consequently disconnect a newer session. The PendingIntent must capture the owner token belonging to the notification's session, and the service must apply the same compare-before-stop rule.
- **OpenVPN global profile side effect:** Auto Mode currently calls `ProfileManager.setConntectedVpnProfileDisconnected(context)` before dispatching its disconnect. This global profile-state mutation must occur only after the service has accepted a matching owner token; otherwise a stale teardown can corrupt the replacement session's profile/tracker state even if the actual stop is rejected.
- **SSTP manual and notification paths:** `DetailActivity.startVpnSSTPService()` is the central manual service-intent path, while both foreground-notification builders create tokenless disconnect PendingIntents. The owner token must be created for a manual connect, passed through the activity-result permission flow, preserved by reconnects of that same session, and captured by each notification action.
- **SoftEther manual and notification paths:** `DetailActivity.startSoftEtherConnection()` starts the service with `EXTRA_CONFIG`; its matching manual disconnect helper and notification disconnect action currently omit session ownership. Add an owner extra to the connect config Intent and bind each disconnect action to the exact owner that created it. Do not reuse `EXTRA_TEARDOWN_ATTEMPT_ID` for this purpose.
- **Foreground-service ordering:** SoftEther and SSTP currently update foreground notification/state as part of command handling. A rejected stale disconnect must be rejected before publishing DISCONNECTING, changing user-disconnect flags, cancelling reconnect work, or mutating current-session state. Foreground-service deadline compliance still has to be preserved.
- **Process/service recreation:** an in-memory owner field alone is insufficient as a complete contract. The service must restore/validate the owner associated with the active session after recreation, and a null-intent sticky restart must not accidentally mint a different owner for the still-restored session. If the underlying tunnel is not restored, stale commands must fail closed rather than target a newly created session.
- **Reconnect semantics:** an internal reconnect of the same logical session retains its owner token; a user/manual replacement and a new Auto Mode attempt receive a new token. SSTP's existing `sessionGeneration` and SoftEther's internal generation remain lifecycle/race guards and are not substitutes for the externally supplied owner token.

The implementation must also account for the OpenVPN bound-service `stopVPN(false)` path used by `DetailActivity`, not just service DISCONNECT intents. The final acceptance test must prove that a delayed old owner cannot stop a replacement through either the Intent path or a retained binder reference.

No source behavior was changed by this trace update. AM-015 remains **FOUND, NOT FIXED** until all these paths are owner-aware and the service-level race tests pass.


### AM-015 implementation gate — service admission must own token installation

A further source-level pass established an important constraint for the SoftEther implementation: the service cannot simply overwrite its persisted owner as soon as it receives `ACTION_CONNECT`. `startVpn()` can refuse a request at several admission gates (connected/connecting/teardown resources or an unresolved native lease). If the incoming token were installed before those gates, a refused start could overwrite the still-live session's owner; the legitimate owner could no longer disconnect that session, while a delayed command carrying the former owner would be rejected. Therefore:

1. The caller allocates a fresh opaque owner token before dispatching CONNECT.
2. The service validates the token and carries it through the start request, but does **not** publish it as current owner yet.
3. The service installs/persists that token atomically only at the exact point where start admission has succeeded and the new session has claimed its resources/lease, before any asynchronous connection work can publish callbacks.
4. A refused start leaves the previous owner unchanged.
5. A disconnect command first compares a non-empty expected owner with the persisted current owner. Missing or mismatched owner is a no-op and must not set user-disconnect flags, cancel reconnect jobs, mutate tracker/profile state, or publish DISCONNECTING.
6. The owner is cleared only when the matching session's terminal teardown is confirmed, using a compare-and-clear operation so an old cleanup cannot erase a replacement owner's token.
7. Notification PendingIntents must include the owner they were created for. PendingIntent identity/request codes must also distinguish successive owner tokens; otherwise Android may reuse an older PendingIntent even if the Intent extras differ.

This admission rule is especially important for SoftEther because `startVpn()` has multiple early refusal paths and an independent process-wide native-slot lease. It also applies conceptually to OpenVPN and SSTP: the owner must become current at the accepted session transition, not merely when an Intent is received.

**Implementation status:** design and entry-point audit only; no service has yet been changed to enforce owner tokens. AM-015 remains **FOUND, NOT FIXED**. The next source change should begin with a pure, deterministic owner-state policy and service-level tests for accept/refuse/compare-and-clear, then integrate each engine without weakening its existing admission or native-lifecycle gates.

### AM-015 — SoftEther owner-policy seam added; runtime wiring still open

- Added `SoftEtherSessionOwnerPolicy` as a pure JVM-testable policy separate from the existing lifecycle generation and teardown-attempt IDs.
- The policy rejects missing/blank/mismatched expected owners, installs a new owner only when the caller reports successful admission, and compare-and-clears so late cleanup for session N cannot erase session N+1.
- Added six JVM tests covering rejected admission, blank tokens, exact-owner matching, stale cleanup, idempotent matching cleanup, and restoration of a persisted owner value.
- Commits: policy `177862c95c53e573f5f8242cf7381fc0b3aa6341`; tests `901d3920987313fecd7347cd5fba8a5d898ec023`.
- **Important limitation:** this is only the policy seam. `SoftEtherVpnService`, Auto Mode adapter, manual Activity path, notification PendingIntent, and durable SharedPreferences integration have not yet been wired to it. Therefore AM-015 remains **FOUND, NOT FIXED**; no destructive command is yet protected by this new policy. The tests do not establish service integration or Android lifecycle correctness.

### AM-015 — SoftEther runtime owner-token integration (partial implementation)

The first runtime integration slice is now present on `audit/auto-mode-strict-audit`:

- `SoftEtherVpnService` requires a non-empty owner token on connect and an exact expected-owner token on external disconnect. Missing/mismatched disconnects return before changing user-disconnect flags, teardown state, foreground notification, or service tracker state.
- Owner admission occurs only after the resource/start gates and native-slot lease have succeeded, and before `onSessionStart()`, TUN claim, controller construction, or asynchronous connection work.
- The current owner is persisted synchronously in private SharedPreferences before connection callbacks can start. Service recreation restores the persisted owner. Teardown captures the owner at its beginning and compare-and-clears only that captured value after native cleanup is confirmed (or after an empty teardown with no controller remains).
- Auto Mode generates a UUID for each SoftEther connect attempt, carries it into the connect Intent, captures the same token when dispatching disconnect/recovery requests, and skips a waiter when that attempt was never admitted as current owner. Its background-start fallback deliberately does not call unscoped `stopService()` for owner-scoped SoftEther teardown, because that would bypass the guard.
- Manual `DetailActivity` connect/disconnect now carries a per-session owner token. The notification disconnect PendingIntent captures the exact owner token and uses a token-specific data URI so Android cannot reuse an older session's PendingIntent identity.
- Policy tests from the preceding commits remain in place. Relevant implementation commits: `1b97e0dc`, `76f200b4`, `5eeab44c`, `caaf1113`, `380e013c`, `91f27627`, `3d58a7cf`.

**Remaining verification and known scope limits:**
- This integration has not yet passed CI on its final combined HEAD and has not been exercised on a physical Android device. Do not treat it as accepted production behavior until those checks pass.
- The service/adapter wiring must still be reviewed for every repository call site and process-recreation edge case, and the test suite needs explicit integration coverage for stale notification intents, missing owner tokens, failed admission, replacement-owner cleanup races, and service recreation.
- SSTP and OpenVPN still need their own owner-token implementation. OpenVPN's Binder `stopVPN(false)` path and profile-state mutation are not covered by this SoftEther work.
- Accordingly, AM-015 remains **PARTIALLY IMPLEMENTED / NOT CLOSED** across the three engines.

### AM-015 — SSTP owner-token integration (implementation in progress)

A second engine-specific slice has been added:

- Added a pure `SstpSessionOwnerPolicy` and five JVM tests for admission, missing/mismatched tokens, stale cleanup, and restored ownership.
- `SstpVpnService` now requires a non-empty owner on CONNECT and an exact owner on DISCONNECT before changing service/notification state. Owner persistence uses the existing default SharedPreferences store.
- Owner admission and session-generation advancement are linearized under the same lock. Internal reconnects keep the logical owner; a genuinely new CONNECT receives a new owner.
- The service retains ownership until the current controller's asynchronous cleanup completes. Repeated disconnect requests share/observe the in-flight teardown instead of clearing ownership early. A stale controller generation cannot close the replacement service.
- Both SSTP notification builders now carry owner-specific disconnect PendingIntents with unique data URIs; no disconnect action is shown when no owner exists.
- Auto Mode, manual `DetailActivity`, and the SSTP Quick Settings tile now pass owner tokens. Auto Mode tracker transitions are also guarded by the persisted engine owner, so a stale SSTP/SoftEther attempt cannot publish DISCONNECTING for a replacement session.
- Implementation commits include `20cdedc4`, `be9720fb`, `a7ccbd7b`, `d27a5dc0`, `85df6e61`, `4881c187`, `bd3255eb`, `9509bf50`, `19c91689`, `b93cdf32`.

**Still not closed:** this combined SSTP code has not yet been built by CI or exercised on a device. The OpenVPN engine remains unprotected: its notification action, service Intent, Binder `stopVPN(false)`, and `ProfileManager.setConntectedVpnProfileDisconnected()` path still need owner-aware handling. AM-015 remains **PARTIALLY IMPLEMENTED / NOT CLOSED**.

### AM-015 — OpenVPN owner-token integration (implementation in progress)

The third engine now has an owner-aware implementation slice:

- Added `OpenVpnSessionOwnerPolicy` and five JVM tests; added JUnit to `vpnLib`.
- `VPNLaunchHelper.startOpenVpnWithOwner()` stamps a fresh UUID into every app-launched OpenVPN session. The legacy helper delegates to it, so existing helper callers also carry a token.
- `OpenVPNService` persists/restores the owner, admits it only after profile lookup, permission validation, and the no-replace gate, and requires an exact expected owner for service disconnect Intents.
- The notification disconnect action captures the current token and uses a token-specific URI/PendingIntent identity.
- Added AIDL `stopVPNForSession(boolean, String)`. The old tokenless Binder `stopVPN(boolean)` now fails closed. Manual Activity disconnect uses the new Binder method (or an owner-scoped service Intent if not bound).
- Auto Mode stores the OpenVPN owner, attaches it to teardown Intents, and checks persisted ownership before publishing DISCONNECTING. Its prior unguarded `ProfileManager.setConntectedVpnProfileDisconnected()` mutation was removed; the service now performs that mutation only inside matching-owner terminal cleanup.
- The standard `OpenVPNThread` captures its creation token and reports process exit with that token, so an old process thread cannot retire a replacement owner's profile state.
- Representative commits: `7e083a84`, `ee7d5ac9`, `9c31bca2`, `3a2e6f4d`, `18707517`, `b8e81bd9`, `fe2cde28`, `dcec5b6a`, `9260f275`, `21520f82`, `afcdc4fe`, `6e8a6c4f`, `f4612f4d`, `55c906a5`, `c5d417e3`, `20f2a619`.

**Remaining verification and limits:**
- The optional/reflection-loaded OpenVPN 3 management backend was not present as a source file in the repository tree inspected here; its terminal callback/owner propagation still needs confirmation.
- All repository call sites of the old Binder stop API and direct OpenVPN service starts must be exhaustively checked. The tokenless Binder API intentionally refuses stops; any remaining caller must migrate.
- The combined branch HEAD has not yet completed CI. The earlier CI success `49500044101` tested SHA `1b97e0dc`, before SSTP and OpenVPN runtime wiring; it does not validate this combined implementation.
- No physical-device race tests have yet been run for stale notification clicks, Binder stops, service recreation, replacement during startup, or late process exit.

AM-015 is now **IMPLEMENTED IN THREE ENGINE SLICES, BUT NOT VERIFIED / NOT CLOSED**. Keep the branch isolated; do not merge to `main` until the final CI and device acceptance matrix passes.

### AM-015 — Additional race hardening after the three-engine integration

- SoftEther owner admission and `sessionPolicy.onSessionStart()` now execute under the same owner lock. Internal startup-failure callbacks pass their captured session generation into `stopVpn`; the synchronous teardown invalidation/resource-release phase is serialized against new admission. A callback that passed an earlier check but arrives after replacement is rejected.
- SoftEther and OpenVPN no longer reset `mIsUserDisconnect` before admission. A refused connect cannot mutate the currently active session's disconnect flag. Both services refresh their foreground notification after owner admission so the visible disconnect PendingIntent immediately captures the new owner.
- A malformed SoftEther CONNECT now satisfies the foreground-service deadline only when it created an otherwise empty service; a rejected command cannot stop a service whose native lease is still unresolved.
- SSTP owner admission and generation change share one lock; the service preserves the owner through repeated teardown requests and only retires it when the controller cleanup finishes or there is no in-process controller after recreation.
- OpenVPN's no-argument `openvpnStopped()` callback now fails closed. The standard `OpenVPNThread` reports exit with the token captured at construction. The unscoped private terminal-cleanup wrapper was removed.
- Auto Mode no longer optimistically publishes DISCONNECTING for SoftEther/SSTP/OpenVPN before the service validates the token. This avoids a race where a replacement could be admitted between a preference pre-check and service receipt; the accepted engine service publishes its own state transition.

### CI evidence boundary

- Run `49504608442` at SHA `7fc7c047d141b777147be58e3da327ac30850918` completed the unit-test step, split-routing/SoftEther unit tests, app instrumentation compilation, SoftEther instrumentation compilation, Pro Debug APK assembly, and ARM64-compatible APK assembly successfully. At the time of this report the workflow itself was still `in_progress`; it predates several final race-hardening commits and therefore is not final-HEAD validation.
- Latest combined HEAD has a separate queued CI run. AM-015 remains **NOT CLOSED** until that run completes successfully, all optional OpenVPN backends and direct call sites are verified, and physical-device stale-command/replacement tests pass.

### CI update

- Run `49504608442` has now completed with **success** at SHA `7fc7c047d141b777147be58e3da327ac30850918`. Its unit tests, split-routing/SoftEther tests, app instrumentation compilation, SoftEther instrumentation compilation, Pro Debug APK assembly, ARM64 Debug APK assembly, Pro Release APK assembly, and signed ARM64 Release APK assembly all passed.
- This is meaningful validation of the three-engine owner integration before the last small hardening changes; it is not the current branch HEAD.
- Run `49506765106` at SHA `cb5a26a5` is in progress and includes the OpenVPN early-rejection change. Run `49507057450` at SHA `595e85ed` is queued for the most recent SoftEther empty-service teardown change.
- Continue to treat AM-015 as open until a CI run for the final report/code HEAD completes successfully.


### AM-015 — Validation follow-up (2026-12-15)

- The previously referenced CI run `49507356323` completed with failure at SHA `33ff2281be0cb5549ad0adcd2255c70ab1970e06`. The job label was `Unit tests`, but the decisive failure was compilation of `SoftEtherClient`: `SoftEtherVpnService.kt:731` referenced `currentController` without declaring a local variable in `onDestroy()`. This was not a failing assertion.
- Fixed by capturing `val currentController = controller` before clearing the service field. The asynchronous destroy task now uses that captured reference.
- A separate OpenVPN 3 static review confirmed the backend is reflection-loaded as `de.blinkt.openvpn.core.OpenVPNThreadv3` and its implementation source is not present in this repository tree. Two safe guards were added to the shared service: the replacement flag is applied only when the old Runnable is the bundled `OpenVPNThread`, and a missing OpenVPN 3 class now terminates the admitted owner cleanly instead of passing a null Runnable to `Thread`.
- **OpenVPN 3 remains unverified and unsupported for AM-015 acceptance:** the absent class cannot be audited for captured owner-token propagation or terminal callback behavior. The no-argument `openvpnStopped()` callback deliberately remains fail-closed, so a backend that only invokes that callback will not retire its owner. Do not claim OpenVPN 3 lifecycle correctness until its actual implementation is supplied and audited, or the feature is explicitly disabled for this build.
- CI for the compile fix was triggered as run `49512396423` at SHA `37e35a71fca10692bab29f6daf3b445c7ff5fee6`; a further OpenVPN defensive patch is now at SHA `9278903da8e03d7e093c101dd81c4abfc90e23da` and requires its own final-HEAD CI.
- No physical-device acceptance has been performed. AM-015 remains **NOT CLOSED**; production branch remains untouched.

### AM-015 — OpenVPN 3 lifecycle type guard and entry-point trace (2026-12-15)

- A follow-up review of the reflection-loaded OpenVPN 3 branch found that the factory returns the broad `OpenVPNManagement` interface, but startup unconditionally cast the result to `Runnable`. The implementation class is absent from this repository, so the cast cannot be assumed safe from the declared factory contract.
- Added an explicit `instanceof Runnable` gate. A backend that does not expose the process lifecycle contract is now rejected and its admitted owner is retired through the matching-token cleanup path rather than crashing the command thread with `ClassCastException`.
- Re-traced the app's manual OpenVPN entry point: `DetailActivity` starts through `VPNLaunchHelper.startOpenVpnWithOwner()`; its disconnect uses the session-scoped Binder method when bound and a token-scoped service Intent otherwise. Auto Mode's adapter stamps the expected owner on OpenVPN teardown and deliberately refuses the unscoped `stopService()` fallback.
- The old AIDL `stopVPN(boolean)` remains present for binary/interface compatibility but its service implementation rejects every tokenless request. The new `stopVPNForSession(boolean, String)` validates the exact owner before mutating disconnect state.
- CI run `49512596883` at SHA `b15a011ea2c1c9226022cbdf7cd667158e452833` completed successfully. Its job passed unit tests, split-routing/SoftEther tests, app and SoftEther instrumentation compilation, Pro Debug and ARM64 Debug APK builds, Pro Release and signed ARM64 Release APK builds.
- The new OpenVPN 3 Runnable guard is a subsequent code commit and therefore still needs its own CI run. OpenVPN 3 callback-token propagation remains unverified because its implementation source is not in this repository. Physical-device acceptance remains outstanding.

### AM-015 — OpenVPN false-stop result handling (2026-12-15)

- Audited the bundled OpenVPN management implementation: `stopVPN()` returns whether it actually signalled a live process. The previous owner-aware Binder method set `mIsUserDisconnect` before calling it and retained the owner even when the backend returned `false`.
- This could leave a durable owner and a user-disconnect flag behind after the process was already absent (for example, a late manual/Auto Mode stop racing terminal process exit). Updated both the immediate-management and queued-management branches: set the user-disconnect flag only when a stop signal was accepted; if the backend reports no process to signal, retire only the matching owner through `endVpnService(expectedOwnerToken)`.
- This is guarded by the same owner lock, and the terminal cleanup still compare-checks the exact token, so a delayed false-stop result cannot clear a replacement session.
- Added an explicit OpenVPN 3 `Runnable` type check before thread construction in the preceding commit; its CI is still pending.
- Physical-device race verification remains outstanding.

### AM-015 — OpenVPN same-profile admission and retired backend cleanup (2026-12-15)

- A further entry-point audit found a token/launch mismatch in `startOpenVPN()`: the legacy same-profile + `EXTRA_DO_NOT_REPLACE_RUNNING_VPN` early return ran before owner admission. `VPNLaunchHelper.startOpenVpnWithOwner()` always allocates and returns a fresh token, so a same-profile token-bearing launch could be silently ignored while its caller retained a token the service never admitted. A later scoped disconnect would then be rejected as stale.
- Restricted that legacy early return to null-intent/system requests or tokenless legacy requests. Token-bearing launches are now treated as explicit logical sessions and proceed through normal owner admission/replacement, even when the legacy no-replace hint is present.
- Also found that terminal cleanup retired the token and process thread but retained `mManagement`. It is now cleared when the matching owner reaches terminal cleanup, preventing later same-service launches from interacting with a stale backend object.
- CI run `49518907700` passed on the preceding code state (`cefbd01e`). The two fixes in commits `b6a549e1` and `bd9a77f9` require a fresh CI run.
- OpenVPN 3 callback-token audit and physical-device lifecycle testing remain open.


### AM-015 — SSTP scope teardown and OpenVPN service-destruction hardening (2026-12-15)

- SSTP review found that `SstpVpnService.onDestroy()` called `Controller.kill()` and immediately cancelled the same service `CoroutineScope` in which `kill()` launches its cleanup job. Service destruction outside the ordinary disconnect path could therefore cancel client/terminal cleanup before it completed. The service now captures the controller, starts teardown, and cancels its scope only from the teardown job's completion callback (or immediately when there is no controller).
- OpenVPN review found a nullability race in `onDestroy()`: a process thread can exist while the management backend has not yet been installed, or terminal cleanup may already have cleared it. The old code dereferenced `mManagement` unconditionally. The destruction path now snapshots/checks the backend and follows the same owner-lock then process-lock ordering used by terminal cleanup before requesting stop.
- Commits: `e35175cf` (SSTP teardown-scope ordering), `6a37afc2` (OpenVPN null-safe service destruction).
- The latest completed CI before these two changes is run `49544255538` at SHA `0fd9750a` and passed. It does **not** validate these new code commits; fresh CI is required.
- SoftEther's process-wide native lease remains intentionally fail-closed until native teardown is confirmed. Its bounded forced-release policies are explicitly marked as forced/unconfirmed and must not be represented as proof that native code stopped.
- AM-015 remains **OPEN / NOT ACCEPTED** pending CI for the latest code HEAD, source-level verification of the optional OpenVPN 3 backend's owner callback (its implementation is absent from this repository), and physical-device lifecycle/race tests.


### AM-015 — OpenVPN start-vs-service-destruction admission race (2026-12-15)

- A lifecycle interleaving remained after making `onDestroy()` null-safe: startup could pass owner admission and construct its backend, then Android could call `onDestroy()` while `mProcessThread` was still null. The old destroy path would return; startup could subsequently call `Thread.start()` and launch VPN work against a destroyed Service instance.
- Added a service-destroyed latch guarded by `mSessionOwnerLock`. Final process-thread creation now takes the owner lock and process lock in the same order as `onDestroy()` and terminal cleanup, and rechecks both service liveness and exact owner identity before starting the thread. If the service is already destroyed or the owner has retired, the pending start is rejected and only its matching owner cleanup is attempted.
- Commit: `1bc3de4b`.
- The preceding CI run `49552999731` completed successfully for the combined SSTP scope-ordering and OpenVPN null-safe-destroy changes at report SHA `a7a8bed7`. It does not include this new start-admission change; fresh CI is required.
- Static lifecycle review only; no claim of physical-device race validation. AM-015 remains **OPEN / NOT ACCEPTED**.


## Follow-up lifecycle audit — management admission and TUN teardown ordering

### OpenVPN: management thread admission race

A further review of the start-vs-destroy path found that the OpenVPN 2 management interface and its accept thread were created **before** the final `mSessionOwnerLock` admission check. If Android destroyed the service in that interval, process-thread admission was correctly rejected, but the already-started management thread could remain blocked in `LocalServerSocket.accept()`; terminal cleanup only nulled `mManagement` and did not own that thread's socket lifecycle.

The management backend is now created, published, and started only after the owner token and `mServiceDestroyed` latch have been validated while holding `mSessionOwnerLock`. The process thread is started in the same critical section. Consequently, `onDestroy()` can no longer interleave between management-thread creation and process admission: it either wins first and the backend is never created, or runs after both threads are published and can stop the admitted backend.

Commit: `1d236e09c1e991341b7117a7fd23a763c469dd5b`.

### SoftEther: TUN descriptor close ordering

The service-destruction path previously called `tunOwnership.releaseAll()` before asynchronously invoking `ConnectionController.destroyResources()`. The controller's own teardown order is explicit: stop `TunTerminal` first, then close the VPN interface, then resolve native teardown. Closing the coordinator-held descriptor first violated that ordering and could race packet I/O against a closed descriptor.

The unconditional coordinator release now runs in the cleanup coroutine's `finally` block, after `destroyResources()` has had the opportunity to stop `TunTerminal` and close the interface. The `finally` also ensures the coordinator cannot retain a descriptor if controller teardown throws. The service-destruction path remains non-cancellable and off the main thread.

Commit: `85c9f20b9736ddc2f648f529930534a1779f1e44`.

### Validation status

These are source-level lifecycle corrections. CI for the two commits is pending; physical-device validation has not been performed. The audit remains open, and this branch is not merged into `main`.


### OpenVPN: management socket shutdown is now instance-scoped

The management-thread review exposed two additional lifecycle defects:

- `stopOpenVPN()` broadcast SIGINT to a process-wide static list. A stale management instance could therefore affect a replacement session, while the list itself had a registration race: teardown could run before the new management thread inserted itself.
- Shutdown closed only the connected `LocalSocket`. If the native process had not connected yet, the management thread could remain blocked in `LocalServerSocket.accept()`. Also, EOF returned from `run()` before the old active-list removal code, retaining dead instances.

Shutdown is now scoped to the exact `OpenVpnManagementThread` object held by the service. It closes the connected socket, listening server socket, and local endpoint, including the pre-accept state. Socket references are volatile for cross-thread visibility; `run()` performs socket cleanup in `finally`, including EOF; and management-interface setup failure also releases partially-created endpoints. The process-wide active list was removed.

Commits:
- `4ed3371f91fbce037680120d452c823cdcf23569`
- `fb2bd18e68e559ac95ca061ab45b153165c57d2a`
- `f595154ac43cd69ec117d6ab55dacb293465240b`

CI is pending for these changes. Physical-device validation remains outstanding.


### SSTP: teardown-job publication race

The SSTP controller's `kill()` acquired its mutex and only then assigned the coroutine returned by `scope.launch` to `destructionJob`. A concurrent caller in that narrow interval could fail `tryLock()`, observe `destructionJob == null`, and return no completion job. In particular, `SstpVpnService.onDestroy()` could then cancel the scope while the first teardown coroutine was still being created.

The job is now created lazily and published under a dedicated `killLock` before it is started. Completion clears the matching published job and unlocks the mutex under the same lock, preventing callers from observing an inconsistent locked-mutex/null-job state.

Commit: `38482b062657838782eb83e8af03948778dbfeef`.

CI for this and the preceding OpenVPN/SoftEther lifecycle changes is pending. Physical-device validation remains outstanding.


### SoftEther: drain in-flight TUN packet callbacks before native teardown

A final pass through `TunTerminal` showed that `stop()` previously flipped `isRunning` and closed the streams, but did not serialize against a packet callback that had already read a packet and was executing `client.send()`. `ConnectionController.destroyResources()` could therefore proceed toward native-handle destruction while that callback was still using the native client.

`TunTerminal.stop()` is now synchronized on the same monitor used by packet writes. The read loop admits each packet callback under that monitor and rechecks `isRunning`. Thus stop waits for an already-running send/write to leave the critical section, or wins first and drops a packet that was read but not yet dispatched. This closes the callback-vs-native-destroy overlap without blocking the main thread; controller teardown is already performed on the IO cleanup path.

Commit: `cfcaeb6511fe20338aea7ff8b4f2994509fa1f3a`.

CI is pending for the consolidated branch head. The existing JVM test suite classifies TUN read errors but does not exercise this descriptor-backed concurrency path; an instrumentation/device test remains desirable.


## Critical residual risk — SoftEther native-slot soft release

The latest source review found a safety/usability trade-off that must remain explicit in the AM-015 sign-off:

- `NativeLifetimeRegistry.tryAcquire()` can force-release a holder in `CONNECTING` after `NATIVE_SLOT_FORCE_RELEASE_CONNECTING_AFTER_MS = 30,000 ms`, even though the registry's own KDoc explicitly says the native operation may still be executing.
- A holder in `TEARDOWN` can also be force-released after its reporting deadline plus `NATIVE_SLOT_FORCE_RELEASE_AFTER_MS = 90,000 ms`, without evidence that the blocking JNI call returned.
- The next `tryAcquire()` can then grant a new lease. Attempt IDs prevent a late old completion from clearing the new lease, but they do **not** stop the old native call from continuing concurrently with the new attempt.

This means the normal path is fail-closed, but the two soft-bound recovery paths deliberately weaken the process-wide single-native-operation invariant. They were added to recover from observed stuck CONNECTING/TEARDOWN states; simply deleting them would instead make the app remain unable to connect until its process is restarted. This is not a safe trade to silently change in this audit.

The current repository tree contains no SoftEther native C/C++ source implementing `nativeConnectWithHub`, `nativeForceCloseSocket`, or `nativeDestroy`; therefore this pass cannot establish whether the native library itself guarantees safe concurrent handles or provide a proven cancellation-and-join fix. A robust resolution needs one of:

1. a native cancellation API plus a completion/join acknowledgement that proves the old operation has exited before releasing the lease; or
2. isolation of the SoftEther native engine in a separately restartable process, so a stuck operation can be terminated without admitting a second operation into the same process.

Until one is implemented and validated, **the forced-release behavior is a known critical residual risk**, not a verified safe recovery. The existing JVM tests intentionally assert the force-release policy but cannot prove native-call termination. Do not interpret green CI as proof of native concurrency safety.

No behavior change was made to the soft bounds in this pass; this is recorded as an explicit AM-015 blocker rather than replacing a usability failure with an unreviewed change to native lifetime semantics.


## OpenVPN: owner retirement while the management socket is not yet connected

A further review found that `OpenVpnManagementThread` publishes the management object before its `run()` thread has accepted the OpenVPN process connection. In this state `managmentCommand()` returns `false` because `mSocket` is still null, even though the OpenVPN subprocess may be alive or starting. The previous `stopVPNForSession()` interpreted that false result as proof that no process remained and immediately called `endVpnService()`, clearing the owner while the subprocess could continue running. That also made its eventual owner-scoped exit callback stale.

The OpenVPN 2 path now retains the owner and directly requests termination from the exact `OpenVPNThread` when management cannot yet deliver SIGINT. `OpenVPNThread.stopProcess()` records the request even if `ProcessBuilder.start()` has not returned; after publishing the process, the startup path re-checks the flag and destroys it. The process reference is volatile, and a null process is handled safely. Service destruction also uses this fallback rather than relying exclusively on a connected management socket. The service records the actual `Runnable` in `mOpenVPNThread` before starting its thread.

For the reflection-loaded OpenVPN 3 backend, whose implementation is absent from this repository, a failed management stop while its process thread is alive now retains ownership rather than falsely retiring the session. Its concrete stop fallback remains unverified until that backend source is available.

Commits:
- `8869956139c44fe844eeee15afd768a4657abcde`
- `46bfa609722aaf747859ac631be231dc65e9dd76`
- `348d49141bfaba78bbef46fbf2323f212feb5f00`

CI is pending for these source changes. This is source-level lifecycle correction only; no physical-device test has been run.


## SSTP: mutex release when a lazy teardown job is cancelled before first execution

The previous SSTP fix published a lazy `destructionJob` before starting it, closing the concurrent-observer race. A further coroutine-lifecycle pass found a narrower remaining case: if the parent service scope is cancelled after the lazy child is created but before its body starts, the child's body-level `finally` is never entered. The controller mutex could then remain locked and `destructionJob` could remain stale.

Cleanup is now attached with `Job.invokeOnCompletion` after publishing the job and before starting it. A completion handler also runs when a lazy child is cancelled before its body executes, so the matching job reference is cleared and the mutex is released in that case as well as after normal completion or an exception.

Commit: `eff70d3f3d69eaac13c00520613747f2688cfb6c`.

CI is pending for the latest OpenVPN and SSTP source changes.


The same direct-process fallback is also used when replacing an older OpenVPN 2 session: `forceStopOpenVpnProcess()` now destroys the subprocess before interrupting its Java reader thread. This matters because interrupting a thread blocked in `BufferedReader.readLine()` alone does not reliably terminate the child process. The service stores the active runner in a volatile field so replacement, stop, and service-destruction paths observe the same runner reference.

The stop helper was verified at the outer service-class level (not inside the anonymous Binder stub); the Binder stub continues to delegate to the public owner-scoped service method.


## AM-015 — latest-HEAD CI revalidation and lifecycle follow-up (2026-12-15)

### CI result

The consolidated source head `515fcd24b07d327c691713861a96756e5b82649d` was validated by Android CI run `49577463079` (run #2498): **completed / success**. The `build-pro` job passed unit tests, split-routing and SoftEther unit tests, app and SoftEther instrumentation-test compilation, and Pro Debug, ARM64 Debug, Pro Release, and signed ARM64 Release APK builds. Optional release-publishing/AAB steps were skipped by workflow conditions; they are not failures.

This run validates the code at the stated SHA. The report-only commit that records this result will naturally require a new documentation-head CI run if the workflow triggers on every push.

### OpenVPN 2 process-stop path — source review

Rechecked the current `OpenVPNThread` and `OpenVPNService` implementations after the successful run:

- The process reference and stop-request flag are volatile. A stop requested before `ProcessBuilder.start()` returns is retained and re-applied immediately after the process is published.
- The process runner is published to the service before its Java thread is started, so owner-scoped stop and service-destruction paths can address the exact runner.
- When the process output reader reaches EOF, the runner's `finally` waits for the child process and sends the captured owner token through `openvpnStopped(token)`, unless the runner was deliberately marked as a replacement.
- Replacement explicitly marks the old OpenVPN 2 runner as replaced, asks the old management backend to stop, then invokes the direct-process fallback before interrupting the Java reader thread.
- The management-null/pre-accept fallback requests process termination without prematurely retiring the logical owner. A later terminal callback remains owner-scoped and cannot clear a replacement token.

No new code change was made in this pass: the reviewed OpenVPN 2 path is internally consistent at source level, but this is not a physical-device race test. In particular, `Process.destroy()` is a termination request, not a proof that every possible child-process failure mode has completed; runtime observation on a device is still required.

### SSTP lazy teardown — follow-up review

Rechecked `Controller.kill()` and `SstpVpnService.onDestroy()`:

- The lazy teardown job is published while holding `killLock` before it is started.
- Its completion handler is installed before `start()`; it clears only the same published job and releases the controller mutex while holding the same monitor.
- This completion handler covers normal completion, exceptional completion, and cancellation before the coroutine body begins.
- Service destruction does not cancel the parent scope until the teardown job completes; when no controller/job exists, it cancels the scope directly.

No additional defect was found in this narrow publication/completion sequence. This remains source review plus CI compilation/unit tests, not a live SSTP server acceptance test.

### Remaining acceptance blockers

- **SoftEther native-slot forced release remains critical and unresolved.** Both the CONNECTING and TEARDOWN soft bounds can release the Kotlin lease while the native operation may still be executing. Attempt IDs protect registry bookkeeping, not native mutual exclusion. Do not treat a green CI run as evidence that overlapping JNI operations are safe.
- **OpenVPN 3 remains unverified.** Its reflection-loaded implementation is absent from the audited source tree; the concrete process-stop and captured-token callback contract cannot be confirmed.
- No physical-device race campaign or real-server SSTP acceptance was performed during this pass.

AM-015 therefore remains **OPEN / NOT ACCEPTED**. The audit branch remains separate; no merge to `main` was performed.

## 2026-12-15 — AM-016: fresh-install policy alignment (in progress)

Scope remains Auto Mode only. No OpenVPN, SSTP, or SoftEther engine internals were changed.

### Agreed fresh-install policy

The latest explicit operator decision supersedes older historical defaults in this report and in the legacy specification:

- Protocol priority: **SoftEther UDP → MS-SSTP → OpenVPN UDP**.
- Fresh-install attempt timeout: **8 seconds**.
- Supported timeout range remains **5–30 seconds**.
- TCP variants and other protocols are not part of this default order.
- Existing explicitly stored user profiles remain authoritative; an explicitly empty profile remains empty and must not silently enable protocols.

### Changes made on this branch

- Aligned global/UNKNOWN, Wi-Fi, and Cellular fresh-install protocol defaults to the agreed three-protocol order in `DataUtil`.
- Aligned the production controller fallback timeout to 8,000 ms and the DataUtil fresh-install fallback to 8 seconds.
- Updated regression tests that pinned stale 12-second and previous protocol-order assumptions, including the controller, native-busy, DataUtil defaults, stale-key, and collector contract tests.
- No settings migration overwrites a stored profile: per-network profiles still take precedence; if absent, a previously stored legacy/global profile is migrated verbatim (including explicit empty values); only when neither exists is the fresh-install default returned.

### Validation

The first CI run after the initial implementation exposed stale tests that still asserted the former 12-second default and old Cellular order. Those failures were not hidden or waived. The assertions were corrected to match the agreed policy. One unrelated collector regression test also contained the old 12-second source assertion and was updated.

**Current state:** awaiting a clean CI run for the complete follow-up commit set. This phase is not closed until all relevant unit tests pass and the resulting branch head is verified. Device-level Auto Mode acceptance remains outstanding.

## 2026-12-19 — AM-016 validation and Connected-Skip race coverage

### AM-016 — fresh-install policy alignment: CI validated

The agreed fresh-install defaults remain SoftEther UDP → MS-SSTP → OpenVPN UDP, with an 8-second attempt timeout (supported range 5–30 seconds). Existing stored profiles, including explicitly empty profiles, remain authoritative.

The consolidated branch head was validated by Android CI run #3092 (`50521763870`) at `e186e5a5913a28b4191c9620f79066ef334aa443`: **completed / success**. The build-pro job passed Unit tests, Routing/SoftEther/SSTP unit tests, app and SoftEther instrumentation-test compilation, and the Debug/Release APK build steps. AM-016's automated CI gate is therefore satisfied. This does not constitute device-level Auto Mode acceptance.

### AM-017 — delayed tunnel-loss callback during Connected Skip

A stale tunnel-loss callback queued before a Connected-state Skip must not steal ownership from the Skip teardown or trigger recovery against the old candidate. The handler now ignores the stale callback while `skipInFlight` is active, with the guard ordered before the nullable dropped-candidate check.

Regression test: `delayedTunnelLossCallbackCannotStealConnectedSkip`.

Validation: Android CI run #3090 (`50519330599`) completed successfully at commit `5f5c5e7957578c43ba35da1c0e9332fd1aef317d`. **Automated validation passed; device race validation remains outstanding.**

### AM-018 — direct Start during Connected Skip

A direct controller-level Start during an in-flight Connected Skip must not stack a second Auto Mode run. The controller admission path rejects the overlapping start while the skip owns the transition.

Regression test: `directStartDuringConnectedSkipCannotStackASecondRun`.

Validation: Android CI run #3090 (`50519330599`) completed successfully at the commit above. **Automated validation passed; device race validation remains outstanding.**

### AM-019 — direct Stop during Connected Skip

A direct controller-level Stop during an in-flight Connected Skip must cancel the continuation. When the held teardown is released, the old Skip must not dial the next candidate or restore a running session.

Regression test: `directStopDuringConnectedSkipCancelsContinuationAndPreventsNextDial`.

Commit: `e186e5a5913a28b4191c9620f79066ef334aa443`.

Validation: Android CI run #3092 (`50521763870`) completed successfully at this exact commit. The build-pro job passed the Unit tests step and all subsequent required build steps. **Automated validation passed; device race validation remains outstanding.**

### CI rerun note

Android CI run #3091 (`50519803011`) initially failed during Gradle plugin resolution for `org.gradle.toolchains.foojay-resolver-convention:1.0.0`, before test execution. Attempt 2 completed successfully. This was an infrastructure/dependency-resolution transient, not a test assertion failure.

### Current branch and acceptance boundary

- Audit branch HEAD: `e186e5a5913a28b4191c9620f79066ef334aa443`.
- Comparison against `main`: `ahead_by=446`, `behind_by=0`; the audit branch contains all current main history and is not behind.
- `main` and the separate OpenVPN audit branch were not modified by this work.
- AM-016 automated CI validation is complete. AM-017, AM-018, and AM-019 have passing JVM/Android CI validation as described above.
- Instrumentation tests were compiled by these CI runs; they were not executed on a physical device in this validation.
- Physical-device race campaign and live-server acceptance remain outstanding.
- AM-015 remains **OPEN / NOT ACCEPTED** because the SoftEther native-slot forced-release risk is unresolved and OpenVPN 3's reflection-loaded implementation remains unavailable for verification.

Green CI proves the listed automated checks/build steps for the exact commit; it does not prove native-call mutual exclusion, real tunnel behavior, or physical-device race safety.
## 2026-12-20 — AM-020: monotonic clock for native-slot soft bounds

### Finding

`NativeLifetimeRegistry` used `System.currentTimeMillis()` as the elapsed-time source for both the CONNECTING and TEARDOWN soft bounds. These bounds are duration checks, but wall-clock time can jump forward or backward due to manual clock changes or time synchronization. A forward jump could therefore make an unresolved JNI operation appear to have exceeded its safety bound and trigger a forced slot release earlier than the real elapsed duration. That could admit a replacement native attempt while the old operation is still executing.

### Change

- Replaced the production time source with `System.nanoTime() / 1_000_000L`, a monotonic elapsed-time source available in Android and JVM tests.
- Updated the source documentation to distinguish monotonic elapsed time from wall-clock timestamps.
- Kept the injected clock seam and the existing threshold logic unchanged. No force-release thresholds or ownership rules were changed.

### Validation and status

- Existing deterministic `NativeLifetimeRegistryTest` soft-bound tests use the injected clock and remain applicable to the unchanged threshold logic.
- The fix is committed on `audit/auto-mode-strict-audit` as `3340b293ed7cedd7a22814578e6b04bf1c85138d`.
- Android CI run #3094 (`50577073238`) validated the exact code commit `3340b293ed7cedd7a22814578e6b04bf1c85138d`: **completed / success**. Its `build-pro` job passed Unit tests, Routing/SoftEther/SSTP unit tests, app and SoftEther instrumentation-test compilation, and Debug/Release APK build and upload steps. Android CI run #3096 (`50577117904`) then validated the report commit `a7155c66c75f74481cdb7818691df1a7466bf626`: **completed / success**. Run #3095 (`50577103423`) was cancelled and is not the validation evidence used here.
- This change removes premature soft-bound triggering caused by wall-clock jumps. It does **not** solve the underlying residual that a genuinely stuck native operation may still be running when either documented soft bound expires and the registry force-releases its lease.

AM-015 remains **OPEN / NOT ACCEPTED**. AM-020 is **IMPLEMENTED / CI VALIDATED**. Physical-device validation remains outstanding.

## 2026-12-20 — AM-015 native-slot follow-up: forced-release path revalidated

### Source-level finding

A focused re-read of the current branch confirms that the native-slot forced-release concern is still present in executable code; it is not merely a historical risk description.

- `NativeLifetimeRegistry.tryAcquire()` still calls `forceReleaseIfTimedOutLocked()` and `forceReleaseIfConnectingStuckLocked()`. The former clears the active lease after the TEARDOWN soft bound (90 seconds); the latter clears it after the CONNECTING soft bound (30 seconds). Both implementations explicitly log that the native operation may still be running.
- `NativeLifetimeRegistry.forceReleaseStaleTeardown()` exposes the TEARDOWN force-release path separately.
- `SoftEtherVpnService.acquireNativeSlotOrRecover()` calls `forceReleaseStaleTeardown()` after an initial refusal and retries acquisition if the release succeeds.
- `SoftEtherVpnService.abandonWedgedConnectingAttemptIfAny()` clears the Kotlin-side job/controller/TUN ownership after the CONNECTING age bound. It does not prove that the blocking JNI connect call has returned.
- The C `connect_mutex` is a member of each `softether_connection_t`, not a process-global mutex. It serializes connect/disconnect operations on one connection object only; it cannot prevent two independently allocated connection objects from entering native work concurrently after a Kotlin lease is force-released.
- `NativeAttemptCoordinator` correctly describes the normal cleanup protocol: teardown timeout returns UNRESOLVED without freeing or releasing, and the exiting connect flow owns cleanup after it actually leaves native code. However, the registry's force-release paths can bypass that normal lease-retention guarantee.

### Acceptance impact

This is a concrete contradiction between the fail-closed coordinator protocol and the still-active admission recovery paths. The monotonic-clock change in AM-020 makes the soft-bound duration measurement correct; it does not make forced release safe.

No native mutual-exclusion guarantee across separate connection objects was found in the inspected `connect_mutex` implementation. A green JVM/Android CI run cannot establish that guarantee.

### Required follow-up

AM-015 remains **OPEN / NOT ACCEPTED**. Before claiming closure, the next change must reconcile the registry and service recovery policy with the coordinator's actual-flow-exit ownership rule. In particular, a timeout or age threshold must not make a new native attempt admissible while the old JNI flow may still be executing. Any change must update the deterministic registry/service tests and be validated by CI. Do not claim physical-device race safety without a device test.

No code change was made during this follow-up review. The separate OpenVPN 3 reflection-loaded implementation remains unavailable for source verification. No change was made to `main` or to the separate OpenVPN audit branch.


## 2026-12-20 — AM-015: remove timeout-based native-slot release

### Code changes

The prior source review established that the Kotlin registry's 30 s CONNECTING and 90 s TEARDOWN soft bounds could admit a replacement while the earlier JNI operation might still be executing. The service also abandoned the Kotlin-side controller/job after the CONNECTING bound without a native completion signal.

Those unsafe recovery paths have now been removed on `audit/auto-mode-strict-audit`:

- `NativeLifetimeRegistry.tryAcquire()` now refuses every acquisition while an attempt is active. No elapsed-time condition releases a lease.
- The force-release API, both force-release branches, their constants, and the `ReleaseOutcome` bookkeeping were removed. The monotonic timestamp remains only for TEARDOWN-age diagnostics.
- `SoftEtherVpnService` no longer abandons a CONNECTING controller/job based on age and no longer invokes a TEARDOWN force-release helper.
- A service-level refusal while CONNECTING or TEARDOWN now emits the existing `NATIVE_BUSY` signal, so Auto Mode can distinguish local native ownership from a server that was actually dialled.
- The old soft-bound tests were replaced by deterministic tests proving that even 24 hours in TEARDOWN and seven days in CONNECTING do not reopen admission; only confirmed teardown does.

Commits:
- Registry: `0322a28576ffe038bfee16b142eb04ed653fb58d`
- Registry tests: `17c1750113f518f8f714a25ef343f850f4c62331`
- Service admission/recovery: `871c2c44c3d12795e878de30dcd2dd8b0209e936`
- Service comment cleanup: `79ef47ade08b3222e168aea904a9bc31b4425d67` and `9677139bbddf26aca9c7103ffb9a98c1b6097939`

### CI

- Run #3100 (`50580668207`) for the service code commit was **cancelled**; it is not validation evidence.
- Run #3102 (`50580765616`) for current HEAD `9677139bbddf26aca9c7103ffb9a98c1b6097939` is **pending** at the time of this report update.
- No passing CI result is claimed for these changes yet.

### Remaining source-level issue and acceptance boundary

A follow-up review of `NativeAttemptCoordinator.Flow.publishHandle()` found a race that needs its own deterministic regression test: if teardown begins while `nativeCreate()` is still running and the flow has not published a handle, `requestTeardown()` sees handle 0 and cannot interrupt it. When `nativeCreate()` later returns, `publishHandle()` currently only stores the handle; it does not observe the already-published teardown request or trigger the socket-interrupt path. The controller can therefore continue toward the connect call after teardown was requested. This is now a specific follow-up target; it has not been fixed or tested in this pass.

The new fail-closed registry prevents a second native attempt from overlapping the unresolved first attempt, but it can intentionally leave SoftEther unavailable until that first flow exits. A reliable late-handle interruption path is needed to improve recovery without weakening ownership.

AM-015 remains **OPEN / NOT ACCEPTED**. OpenVPN 3's reflection-loaded implementation is still unavailable for source verification, and no physical-device race campaign has been performed. No changes were made to `main` or the separate OpenVPN audit branch.


### Follow-up: late native-handle publication race

A second concrete ordering defect was confirmed in `NativeAttemptCoordinator.Flow.publishHandle()`: teardown could mark the flow terminal while `nativeCreate()` was still executing and observe handle `0`. If `nativeCreate()` then returned a valid handle, the old `publishHandle()` only stored it; the earlier teardown request was never replayed against the newly available socket.

The coordinator now closes that window:

- `Flow.publishHandle()` publishes the handle under the same coordinator lock used by `requestTeardown()`.
- Both paths call the same one-shot interrupt-claim operation while holding that lock.
- If teardown wins before the handle exists, publication claims and performs the deferred socket interrupt.
- If publication wins first, teardown claims and performs the interrupt.
- The native interrupt still runs outside the coordinator lock and does not destroy the structure or release the process-wide lease.
- The one-shot claim prevents both paths from interrupting the same handle twice.

`ConnectionController.performConnect()` and the reconnect path both publish the handle immediately after `nativeCreate()`, before proceeding to the next native operation; both use the updated coordinator path.

Deterministic regression coverage added:
- `teardownBeforeNativeCreateReturns_interruptsHandleWhenItIsPublished`: teardown first sees handle zero; late publication must interrupt exactly that handle; cleanup/release only follows flow exit.
- `concurrentTeardownAndHandlePublication_claimsExactlyOneInterrupt`: 25 latch-coordinated publication/teardown races assert one interrupt, one destroy and one lease release per attempt.

Commits:
- Coordinator fix: `fce8d04377940b11a3097c46a8ed4731861e4228`
- Regression tests: `a8b1666e865fadff6a4457ca3e407bd6cd5b7bfa`
- Controller post-publication abort guards: `bf620b68a2c2e5d8a14fea709713e3c62f81cfd9`

After handle publication, both initial connect and reconnect now re-check cancellation/terminal teardown before issuing further native setup or connect calls. The initial path throws into its existing same-flow cleanup; the reconnect path claims cleanup on its own flow and returns. This prevents a late `nativeCreate()` return from proceeding into a fresh connect after teardown has already won. The coordinator's exit latch still controls when the process-wide lease is released.

CI:
- Android CI #3105, run ID `50580994658`, targets the test commit above. It was queued at the time of this report update; no pass/fail result is claimed.
- Earlier run #3103 (run ID `50580820972`) was cancelled and is not evidence.

The race fix is source- and deterministic-unit-test-backed once CI passes, but does not prove the real native `softether_force_close_socket` implementation reliably unblocks `nativeCreate`/connect on Android. Device validation remains required.

A final ordering review found that the connect flow could exit while the separate `interruptNative(handle)` call was still executing. Cleanup is now explicitly deferred while the interrupt is in progress: whichever thread observes both (a) flow exit and (b) interrupt return claims cleanup, never before. This closes the possibility of `nativeDestroy` racing the still-running `nativeForceCloseSocket` call.

Regression test: `cleanupWaitsUntilTheInFlightSocketInterruptReturns` blocks the fake interrupt with a latch, exits the flow concurrently, asserts that destroy/release have not happened, then releases the interrupt and asserts exactly one destroy and one lease release.

Commits:
- Interrupt/cleanup barrier and one-shot ownership: `2c4b859b780b1efe630845e0861cbe654969547c`
- Regression test for interrupt-vs-destroy ordering: `060b4505cd7dc0a6358636b9a6afc5df873da55a`
- Flow-state encapsulation for the barrier: `8e7823532e04e6c6a55a7097691290f278ab1746` AM-015 remains **OPEN / NOT ACCEPTED** pending CI, native/device validation, and source verification of the OpenVPN 3 reflection-loaded implementation.


### Native follow-up: preserve cancellation across the JNI entry boundary

The Native source review found a narrow but consequential race after the late-handle fix: `softether_force_close_socket()` sets `conn->abort_connect`, but `softether_connect_with_hub_nolock()` used to reset it to zero on entry. A stop arriving after Kotlin's final cancellation check but immediately before the JNI connect body could therefore be erased, allowing a terminal attempt to continue dialing.

The flag is now a one-way cancellation latch for the lifetime of a native connection handle:

- `softether_create()` initializes the flag to zero through its zero-initialized allocation.
- `softether_force_close_socket()` publishes cancellation with an atomic release-store.
- The connect entry checks the flag with an acquire-load and returns `ERR_TIMEOUT` before transport work if cancellation already won.
- The old entry-time reset was removed. A cancellation arriving after the entry check remains visible to the existing connect-stage checks and the cancellable TCP poll.
- The cancellable TCP poll now reads its flag atomically as well.

A hermetic Native instrumentation regression test was added: `test_connect_abort_latched_before_entry` sets the flag before calling the public connect entry, then asserts `ERR_TIMEOUT` and that the flag remains set. It requires no VPNGate server or network. Android instrumentation wrapper/test: `NativeConnectionTest.test42NativeAbortLatchBeforeConnect`.

Commits:
- Native connect/force-close latch: `86213a30dfeb6e772972d1c511eae7d13f42905e`
- Atomic cancellable TCP poll reads: `93b1c09d17883707e33f8f650917eb9dc8d1329a`
- Native test helper: `677da29f401cedfea703d795b921cd2e7137c85a`
- Native test declaration: `f1b7ccf80c3c1dd1e73bea3cb16356667d8b342f`
- JNI test bridge: `c35c2c117b8eaa9e57847d5fa23c1f234f34f3c2`
- Android instrumentation assertion: `116fe8831283f89843eec01925a825365b96b7f4`

Compatibility note: cancellation is now terminal for a given native connection handle. The app's reconnect path creates a fresh native handle, which starts with a clear flag. A cancelled handle must not be reused for a fresh connect; this is consistent with the Kotlin lifecycle coordinator's terminal destroyed state.

No CI pass is claimed for this native change yet. The earlier Android CI run #3105 targets the Kotlin coordinator/tests before the native latch patch; the current branch head requires its own complete CI result. Device validation of real socket interruption is still required.


### CI finding and obsolete test migration (2026-12-20)

Android CI run #3121 (`50581508229`, commit `75ae083c213a27b96f70e395ddee304998b81b8a`) completed with failure in step **Routing, SoftEther, and SSTP unit tests**. The application unit-test task itself passed. The failing task was `:SoftEtherClient:compileDebugUnitTestKotlin`, and all reported compiler errors came from the old `NativeSlotRecoveryTest.kt`, which still referenced removed force-release API (`logSink`, `NATIVE_SLOT_FORCE_RELEASE_AFTER_MS`, `ReleaseOutcome`, `lastReleaseOutcome()`, and `forceReleaseStaleTeardown()`). These were stale tests for the superseded unsafe timeout-release design, not failures in the newly added coordinator regression tests.

Replaced that file's old expectations with tests for the current contract:
- confirmed teardown releases immediately;
- a holder remains exclusive beyond the former 90-second bound;
- repeated teardown requests never release or replace the owner;
- a stale lease cannot mutate/release a newer attempt;
- only confirmed teardown reopens admission after an expired reporting deadline.

Commit: `3a97f7f074f42c49c5f6455b06ac7a3f4fb3eef5`.

A fresh CI run is required for this commit. No successful CI result is claimed yet; native instrumentation compilation and physical device validation remain pending.


### Native follow-up: make shared race flags atomic on both sides (2026-12-20)

A further C concurrency review found that several flags were written with atomic built-ins but polled using ordinary volatile reads. `volatile` does not make cross-thread access atomic and does not remove a C data race. The following readers now use acquire loads to pair with the existing atomic publication/writes:

- All 11 direct `race_control.cancel_flag` checks in the transport workers.
- The RUDP connect wait loop's `cancel_flag` check.
- The NAT-T connect wait loop's `cancel_flag` check.
- The bounded-join poll of each transport trampoline's `exited` publication flag.
- Both parent-side reads of `winner_published` before consuming `winner_index`.

The existing publishers remain atomic: cancellation and thread exit use the existing `__sync_lock_test_and_set`; winner arbitration/publication uses compare-and-swap. The parent now observes the publication flags with `__atomic_load_n(..., __ATOMIC_ACQUIRE)` before consuming the associated state.

Commits:
- Transport-worker cancellation reads: `a77e548071a4a4b981d898a7e143b0621677be04`
- RUDP cancellation read: `13d62d3cc0286df18a1837a2b1c6726f53fcebae`
- NAT-T cancellation read: `f57248854f6eccf4fc785aa3d673d766d030b8af`
- Transport thread exit publication read: `0d41f56e0532e35b0cdd257d43c72c45fdab862e`
- Winner publication reads: `67d4d618831267d2fe903248ac6ef3fbeb66bba6`

Validation status:
- Android CI #3122 (`50582615626`) passed completely for commit `3a97f7f074f42c49c5f6455b06ac7a3f4fb3eef5`, including unit tests, SoftEther/Routing/SSTP tests, instrumentation-test compilation, and signed ARM64 release APK build. This validates the stale-test migration and all earlier source changes in that commit.
- CI #3127 (`50584533461`) for `0d41f56` was cancelled while subsequent commits were pushed. It is not validation evidence for the atomic-read changes.
- A fresh complete CI run is still required for the latest head `67d4d618831267d2fe903248ac6ef3fbeb66bba6`.
- No physical-device validation is claimed. AM-015 remains **OPEN / NOT ACCEPTED**.


### RUDP worker lifecycle follow-up (2026-12-20)

The RUDP transport worker review found two additional cross-thread publication issues:

- `halt` was written by the connect/disconnect/destroy caller while the worker read it in its loop and error path using ordinary accesses. All accesses now use atomic release stores / acquire loads.
- `result_ready` was published while holding the mutex, but the worker also polled it outside the mutex. Its publication and every read now use release/acquire atomic operations; `result_ok` remains protected by the mutex.
- The invalid-argument path in `rudp_transport_connect` dereferenced `t` when `t == NULL`; it now guards the error-code assignment.

Commits:
- `a989c2a69f1053ac84466fb1fe85b405b70db360` — atomic RUDP worker stop and result flags, plus NULL-argument guard.
- `c957b04af5834b1f8dfbeb6a11070c06fa372fd7` — make the remaining result-publication guard atomic.

Additional NAT-T lifecycle limitation found (not yet changed): relay resolution uses synchronous `getaddrinfo()` before the cancellable request/poll loop. Therefore the caller's cancellation flag and the configured connect timeout do not bound time spent inside system DNS resolution. The loop checks cancellation once it begins, and the UDP socket cleanup paths close the descriptor on ordinary failure; however DNS cancellation/timeout remains an open audit item. A follow-up should use a bounded/cancellable resolver strategy or explicitly separate DNS timing from the rendezvous timeout, with tests for cancellation during resolution and primary-to-ALT fallback.

Validation:
- CI #3129 (`50584660202`) was observed in progress for the older head `89265a330c57efb54a99028c60d3c4d627057e1a`; it does not validate the RUDP follow-up commits.
- No CI run for `c957b04af5834b1f8dfbeb6a11070c06fa372fd7` was returned by the commit-run lookup at audit time. A fresh full CI result is required for the current head.
- No physical-device validation is claimed. AM-015 remains **OPEN / NOT ACCEPTED**.


### RUDP adopted-socket failure cleanup (2026-12-20)

A caller/ownership review of the NAT-T-to-RUDP handoff found a concrete descriptor leak:

- NAT-T returns a protected UDP descriptor in `nr.udp_fd` on success.
- The parallel and sequential connection paths pass that descriptor as `rudp_transport_config_t.udp_fd`; on RUDP connect failure they destroy the transport and do not separately close the descriptor, consistent with transfer to the transport.
- In `rudp_transport_connect()`, the descriptor was assigned to the local `udp_fd`, but if `rt_set_nonblocking(udp_fd)` failed, cleanup closed it only when `cfg->udp_fd < 0`. For an adopted NAT-T descriptor this left the descriptor open; `t->udp_fd` had not yet been assigned, so `rudp_transport_destroy()` could not close it either.

Remediation:
- The nonblocking-setup failure path now closes the selected UDP descriptor regardless of whether it was created locally or transferred from NAT-T. This is the single-owner cleanup expected by the existing callers.
- Commit: `64db3b5f484e6fe49878be76ff251cad2380d4e1`.

Remaining NAT-T limitations:
- `nat_t_resolve_relay()` still calls synchronous `getaddrinfo()` before the rendezvous deadline and cancellation loop. Thus DNS latency is not bounded by `timeout_ms`, and cancellation cannot interrupt an in-progress resolver call.
- The sequential `softether_try_nat_t_connect()` call currently passes a NULL cancellation flag to `nat_t_connect_ex_protected()`; the parallel-race path passes its shared atomic cancellation flag. The sequential path therefore relies on socket interruption after a descriptor exists and cannot observe the same explicit cancellation signal during DNS.
- Primary-to-ALT DNS fallback is sequential and can incur two resolver waits. No unsafe asynchronous resolver/thread-lifetime workaround was introduced in this pass.

Validation:
- Android CI run `#3132` (`50585876773`) was in progress for the prior report head `e42841168770b576486b55a7e87ea371807dbcbc`; it does not validate commit `64db3b5`.
- A fresh complete CI result is required for this code change and the subsequent report commit.
- No physical-device validation is claimed. AM-015 remains **OPEN / NOT ACCEPTED**.


### RUDP parallel-race cancellation wake latency (2026-12-20)

A further review of the connect waiter found that it checked the shared cancellation flag only around a single `pthread_cond_timedwait()` whose deadline was the full connect budget plus one second. The coordinator publishes the cancellation flag but does not signal this transport's condition variable. Consequently, a losing RUDP attempt could remain asleep until its full timeout even though cancellation had already won.

Remediation:
- The waiter now uses at-most-50-ms monotonic timed waits, re-checking cancellation between waits while preserving the original absolute connect deadline.
- This bounds the waiter's cancellation observation delay to approximately one polling interval plus scheduler latency; it does not claim to interrupt a blocking resolver or every native operation.
- Commit: `8b46e699f96b614ab1b3ffb4c37c729084d5ae08`.

Validation:
- CI for this latest code/report state is pending or queued; no passing result is claimed yet.
- A deterministic native regression test for cancellation latency and physical-device validation remain outstanding. AM-015 remains **OPEN / NOT ACCEPTED**.


### Sequential NAT-T cancellation propagation (2026-12-20)

The sequential TCP-first fallback path called `nat_t_connect_ex_protected(..., cancel_flag=NULL, ...)`, unlike the parallel-race path which supplied its shared cancellation flag. The connection handle already has a terminal `abort_connect` flag, and `softether_force_close_socket()` publishes it atomically. As a result, user cancellation during the NAT-T rendezvous polling loop was not observed by the sequential fallback.

Remediation:
- The sequential fallback now passes `&conn->abort_connect` to NAT-T, matching the existing cancellation contract used by the primary TCP connect and parallel transport workers.
- This makes cancellation observable during the NAT-T request/poll loop (which checks the flag at up to 50-ms intervals). It does **not** interrupt a blocking `getaddrinfo()`; DNS cancellation remains a separate open issue.
- Commit: `f43a859fc20926b51038178500b1b0a29b12a2c3`.

Validation:
- The CI run for the immediately preceding head `4eb5b2e` is not evidence for this change. A fresh run for the new head/report is required.
- No device validation is claimed. AM-015 remains **OPEN / NOT ACCEPTED**.


### NAT-T cancellation and end-to-end rendezvous budget (2026-12-20)

Two follow-up corrections were made after tracing both NAT-T call paths:

- Sequential TCP-first fallback previously passed `NULL` as the NAT-T cancellation flag. It now passes `&conn->abort_connect`, so the rendezvous poll loop observes the same terminal cancellation flag as the TCP path. Commit: `f43a859fc20926b51038178500b1b0a29b12a2c3`.
- NAT-T previously started its timeout clock only after resolving the primary/ALT relay hostname. Resolver latency therefore extended the effective rendezvous budget, and a cancellation during DNS could still allow the code to enter the ALT resolver. The absolute deadline is now established before DNS; cancellation/deadline are checked before resolution and immediately after each resolver returns, and an expired/cancelled primary lookup does not start ALT fallback. ALT failure is also classified as cancellation/timeout when applicable. Commits: `f4c5305221018d8424ee85b31ef45f2343307a61`, `a05071b53cd7444b4632d33a412608d9dbb5701d`.

Important limitation:
- This bounds the total rendezvous budget and prevents proceeding after DNS returns late, but **does not interrupt an in-flight synchronous `getaddrinfo()`**. Cancellation latency during the resolver call is still controlled by the platform resolver. A truly interruptible resolver would require a separately designed and lifetime-safe strategy; none is claimed here.

Validation:
- CI #3133 passed for the earlier socket-cleanup commit `64db3b5`; it does not validate the subsequent RUDP polling, sequential cancellation, or DNS deadline changes.
- CI #3136 was running for the earlier report head `4eb5b2e`; it does not validate the latest changes. A fresh full CI run is required for the final head.
- No physical-device validation is claimed. AM-015 remains **OPEN / NOT ACCEPTED**.


### NAT-T force-close versus transport destruction: pointer lifetime race (2026-12-20)

A focused review of the native RUDP lifecycle found a remaining race in `softether_force_close_socket()`:

- The function reads `conn->nat_t_transport` directly and then calls `rudp_transport_get_fd()` on that pointer.
- Concurrent teardown uses `take_nat_t_transport()` to atomically exchange the shared pointer to NULL and then immediately calls `rudp_transport_destroy()`, which joins the worker, closes descriptors, destroys the transport mutex/condition variable, and frees the object.
- The CAS in `take_nat_t_transport()` prevents two teardown callers from claiming and freeing the same transport. It does **not** protect a reader that loaded the pointer immediately before another thread claims and frees it. That reader can therefore call `rudp_transport_get_fd()` on freed memory (or race descriptor closure).
- The existing A3/A6 stress tests deliberately overlap force-close and disconnect/destroy, but the force-close path's raw pointer read is not itself protected by the CAS ownership claim.

Status: **OPEN — not patched in this pass.** A safe remediation needs a lifetime synchronization mechanism around both transport publication/claim and force-close's pointer use (for example, a dedicated connection-level mutex with a documented lock order). Merely making the pointer load atomic would not pin the object and would not fix the use-after-free. The regression test should specifically assert that force-close and destroy can overlap repeatedly without invalid pointer access, fd reuse corruption, or sanitizer/fdsan failures.

Validation: the latest CI run #3141 is still in progress for head `0a4658bb9c207001f4d406b116b174635f31d1e9`; this newly documented finding has not been remediated or tested. AM-015 remains **OPEN / NOT ACCEPTED**.


### NAT-T transport lifetime synchronization remediation (2026-12-20)

The previously documented force-close versus transport-destruction use-after-free risk has been addressed in the native connection lifecycle:

- Added `nat_t_lifetime_lock` to `softether_connection_t` and initialize/destroy it with the connection context.
- `softether_force_close_socket()` now holds the lock in READ mode across the shared-pointer read, `rudp_transport_get_fd()`, and `shutdown()`. The transport therefore cannot be claimed and destroyed during that use.
- `take_nat_t_transport()` now takes the WRITE lock, removes the shared pointer, and returns exclusive destruction ownership. The actual `rudp_transport_destroy()` remains outside the lock, avoiding holding the connection lock while joining the worker.
- Both ordinary NAT-T publication and parallel-race winner publication take the WRITE lock, so readers cannot observe a partially published transport.
- The lock is independent of the SSL lifetime / per-link I/O lock hierarchy and is not nested with those locks in the audited paths.

The existing A3/A6 native stress tests exercise concurrent force-close and disconnect against a real allocated RUDP transport. They still need to be run on the current build; source-level presence is not evidence that the tests executed. Also, the public lifecycle contract remains that all force-close callers must have returned before `softether_destroy()` destroys the connection-level lock itself. This patch protects force-close versus disconnect/transport claim; it does not make arbitrary use of a connection pointer concurrent with final object destruction safe.

Commits:
- `b26fe3c2def6e26036c9add290bb20577809cc7e` — pin transport during force-close.
- `5ffb0f77c67a4630a21b05c637e152f02284cc50` — add lifetime lock to connection structure.
- `a4199b3608830af3ea84701a8ddff13d183262cb` — initialize lifetime lock.
- `90afd0a74c436b80aaec295844d2b6fd62811e9f` — document independent lock ordering.

Validation: CI #3141 succeeded for the earlier head `0a4658bb9c207001f4d406b116b174635f31d1e9`, before this remediation. CI runs #3143–#3145 were cancelled as follow-up commits arrived. A fresh full CI run for the final code/report head is required. No native stress-test execution or physical Android validation is claimed. AM-015 remains **OPEN / NOT ACCEPTED**.


### Follow-up hardening: primary socket descriptor lifetime and stress-test verdicts (2026-12-20)

A second pass found that protecting only the NAT-T pointer was insufficient: `softether_disconnect()` closes `conn->socket_fd` before claiming/destroying the NAT-T transport, while `rudp_transport_get_fd()` returns that same app-facing descriptor. A reader could therefore avoid use-after-free yet still race a close and potentially act on a recycled descriptor.

The lock was consequently renamed to `primary_transport_lifetime_lock` and its scope expanded:

- `softether_force_close_socket()` holds READ across both the primary `socket_fd` shutdown and the optional transport pointer / FD use.
- `softether_disconnect()` holds WRITE while it retires and closes `socket_fd` **and** removes the shared NAT-T pointer in the same critical section. It destroys the claimed transport only after releasing the lock and completing SSL teardown.
- TCP socket publication, TCP handshake-failure close/reset, NAT-T publication, and parallel-race winner publication are all protected by the same WRITE lock. The initial `-1` assignment in `softether_create()` occurs before the connection is published to other threads.
- The A3/A6 stress-test force-close thread now clears its thread-local `errno` before the call, and both tests now fail if they observe `EBADF` rather than merely logging/counting it. Test setup also publishes the fake-but-real-allocated RUDP transport under the same lock.

Current source review confirms every post-construction assignment to `conn->socket_fd` and every shared `conn->nat_t_transport` access in `softether_protocol.c` is inside the primary transport lifetime lock or the lock-protected claim helper. The lock does not make it valid to call any connection API concurrently with final `softether_destroy()`; callers must still join/stop force-close users before freeing the connection object.

Latest code changes include commits `4669aeb3` (coordinate descriptor close and transport claim), `002595d1` (guard TCP publication/rollback), `c1323ed5` (name the lock for its full scope), `1ce012ab` (header update), `af99a212` (test setup), and `1bb2714d` (make EBADF fail A3/A6). These are source changes only; no native stress execution is claimed.

CI correction: CI #3141 completed **successfully** for its older head `0a4658bb9c207001f4d406b116b174635f31d1e9`; it predates all lifetime-lock changes. Runs #3143–#3146 were cancelled as successive commits arrived. A fresh run for the final code and report head is required. AM-015 remains **OPEN / NOT ACCEPTED**.


### Final descriptor-ownership correction (2026-12-20)

Reviewing the revised disconnect sequence exposed one more ownership detail: for NAT-T, `conn->socket_fd` is the transport's app-facing FD, and `rudp_transport_destroy()` also closes that FD. Disconnect must wake SSL I/O early without closing the same descriptor twice. It now shuts down the app-facing FD while holding the primary transport WRITE lock, clears the connection's shared FD/pointer, and leaves the actual close to the transport destructor after SSL teardown. For ordinary TCP, disconnect still closes the saved FD directly. This avoids both double-close and the possibility that a second close acts on a descriptor number reused by another thread.

Commit: `63654f43fc899b4ad94f895be4c09c2eaa3d19e3`; header lock-scope clarification: `08cab0705bfc992a2483c5b4e862cbffe9d8a772`.

All source-level changes are now committed, but compilation/CI and execution of A3/A6 remain pending. The newest CI must match the final report head; prior successful CI #3141 predates this entire lock/descriptor change set. AM-015 remains **OPEN / NOT ACCEPTED**.


Final source-comment synchronization: commit `6702b2154ad4a6898e50cccf1c35ef10ec01beeb` clarifies that TCP closes immediately while NAT-T shuts down under the lifetime lock and leaves final FD close to the transport destructor. The matching CI run is #3160 (run ID `50591709025`); it was pending when this report update was prepared. A new CI run will be required for this report-only commit. No test execution or acceptance is implied.

### RUDP app-facing descriptor ownership contract (2026-12-20)

A final API-contract cross-check found that `rudp_transport.h` still documented the older ownership rule: callers were told to close the app-facing descriptor before destroying the transport. That no longer matches the corrected implementation and disconnect sequence:

- The transport owns both socket-pair descriptors after successful connect.
- Connection teardown may call `shutdown()` to interrupt TLS I/O, but must not call `close()` on the app-facing descriptor.
- `rudp_transport_destroy()` joins the worker and performs the one final close of both socket-pair ends.
- A failed `rudp_transport_connect()` closes partially created descriptors before returning.

Remediation: updated the public header comments to state the single-owner contract and explicitly prohibit caller-side `close()` of the app-facing FD. This is documentation-only; runtime behavior is unchanged.

Commit: `7732ac13cc6e2b9aae75addcc8199d5891831263`.

Validation: CI #3161 attempt 1 failed before unit-test execution because Gradle could not resolve `org.gradle.toolchains.foojay-resolver-convention:1.0.0` from the configured plugin repositories. The failed Job was re-run (attempt 2) on the same source head; it was queued when this note was prepared. The new header/report commits require CI validation on their final head. No A3/A6 native test execution or Android device validation is claimed. AM-015 remains **OPEN / NOT ACCEPTED**.

### Physical-device A3/A6 validation — 2026-12-20

The previously pending A3/A6 physical-device validation was completed on a real Android 13 / API 33 device (model 2201117TG, arm64-v8a). The complete class was not run; only the seven named hermetic NativeConnectionTest methods were invoked individually. No VPN was active, no concurrent test was running, and the device remained stable during the run.

Build identity:
- Branch: `audit/auto-mode-strict-audit`.
- Tested source commit: `46dc5c2cad55f17d67cb222ffc77baa6b1ae9bba`.
- CI #3164 / run ID `50595457862`: success for that exact commit.
- Instrumentation artifact: `softether-instrumentation-apks`, artifact ID `17354246263`.
- APK: `SoftEtherClient-debug-androidTest.apk`.
- SHA-256: `6388972d05c5e0318d86bdad7b3396350cfb6d480d979d1b51eb67bedc3e0dc4`; downloaded artifact hash matched before installation.
- Instrumentation component was obtained from the device's `pm list instrumentation` output: `vn.unlimit.softether.test/androidx.test.runner.AndroidJUnitRunner`.

Native counter evidence was extracted from the seven stage-specific logcat files. The instrumentation text files themselves did not contain these counters; the NativeTest logcat records did.

| Test | Requested / native completed | setup failures | crashes | suspicious / EBADF | thread completion |
|---|---:|---:|---:|---:|---|
| A3 `test14A3NatTForceCloseVsDestroy` | 10 / 10 | 0 | 0 | suspicious=0 | pthread_join called twice; return values are not checked |
| A3 `test17A3Stage100` | 100 / 100 | 0 | 0 | suspicious=0 | pthread_join called twice; return values are not checked |
| A3 `test18A3Stage1000` | 1,000 / 1,000 | 0 | 0 | suspicious=0 | pthread_join called twice; return values are not checked |
| A3 `test19A3Stage10000` | 10,000 / 10,000 | 0 | 0 | suspicious=0 | pthread_join called twice; return values are not checked |
| A3 `test20A3Stage100000` | 100,000 / 100,000 | 0 | 0 | suspicious=0 | pthread_join called twice; return values are not checked |
| A6 `test15A6NatTStress` | 10,000 / 10,000 | 0 | 0 | ebadf_count=0 | joined=10,000 |
| A6 `test21A6Stage100000` | 100,000 / 100,000 | 0 | 0 | ebadf_count=0 | joined=100,000 |

All seven instrumentation invocations reported `OK (1 test)` and `INSTRUMENTATION_STATUS_CODE: 0`. The logs reported no crash, native exception, EBADF, SIGABRT, SIGSEGV, timeout, test failure, skip, or abnormal device restart. The user retained the complete per-stage instrumentation and logcat files plus the extraction summary under `C:\Users\M\Downloads\`; no tests were rerun for this review.

Interpretation and scope limitation:
- A3/A6 provide physical-device stress evidence for the concurrent `softether_force_close_socket()` versus `softether_disconnect()` / NAT-T transport-claim path, using an allocated RUDP transport and socket-pair descriptors.
- Despite the legacy A3 method name containing “VsDestroy”, the test joins the force-close and disconnect threads before calling `softether_destroy()` in cleanup. It therefore does **not** test arbitrary concurrent access to the connection object while its final `softether_destroy()` is freeing that object. The documented caller contract remains: force-close users must have returned before final connection destruction.
- A3's `all_threads_joined=yes` summary string is derived from its `crashes == 0` flag rather than an independently accumulated join count. The test invokes `pthread_join()` for both created threads in every successful setup iteration, but ignores the `pthread_join()` return values. It captures the worker-done flags in a local evidence struct but does not use them to determine the test verdict or log them independently. A6 explicitly checks the done flags and reports its joined count.
- These hermetic socket-pair stress tests do not establish successful connection to a public VPNGate server, nor do they validate the separate same-protocol session-owner-token race tracked by AM-015.

Validation conclusion:
- **A3/A6 physical execution: PASS for all seven requested stages and all native counters shown above.**
- This supersedes earlier statements in this report that A3/A6 device execution was pending or had not been performed.
- The successful CI #3164 build and physical instrumentation execution are separate evidence and both are recorded.
- **AM-015 remains OPEN / NOT ACCEPTED pending its final native validation.** Its relevant lifecycle race is the teardown-before-native-handle-publication path: teardown may observe handle `0` while `nativeCreate()` is still executing, and the returned handle must still receive the pending socket interrupt before any cleanup/release. A second related invariant is that `abort_connect` is terminal for a native handle and must not be reset when `softether_connect_with_hub()` enters.

Source and test status at this audit head:
- `NativeAttemptCoordinator` registers the connect flow before `nativeCreate()`; `requestTeardown()` and `Flow.publishHandle()` serialize on the same lock, so late publication replays the pending interrupt.
- JVM tests cover late handle publication, concurrent publication/teardown (25 controlled races), and deferring cleanup until the interrupt returns. CI #3164 passed `:SoftEtherClient:testDebugUnitTest` and the separate Routing/SoftEther/SSTP unit-test job.
- Native code now treats `abort_connect` as a terminal latch and checks it after acquiring `connect_mutex`; it does not clear the flag on connect entry. The hermetic instrumentation test `test42NativeAbortLatchBeforeConnect` exists and was compiled into the instrumentation APK, but it was **not included** in the seven physical A3/A6 invocations reported above. A physical execution of this one test remains outstanding.
- A3/A6 physical tests validate the NAT-T force-close/disconnect transport and descriptor lifecycle; they do not execute the Kotlin `NativeAttemptCoordinator` race or the N-17-A abort-latch test.

The next targeted device check is only `vn.unlimit.softether.test.NativeConnectionTest#test42NativeAbortLatchBeforeConnect`; it does not require VPNGate, and the full instrumentation class must not be run. The existing A3/A6 results remain accepted as physical stress evidence, but they are not substituted for this distinct check.

The remaining synchronous `getaddrinfo()` cancellation limitation also remains as documented above.
