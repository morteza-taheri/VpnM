# Auto Mode Strict Audit Report

- Repository: `morteza-taheri/VpnM`
- Audit branch: `audit/auto-mode-strict-audit`
- Baseline: `edae9b9472c39d46c07a843f656eb69a1072def8` (`main`, 2026-12-11)
- Status: IN PROGRESS — resolver cancellation remediation and Android CI validation are committed; broader Auto Mode audit and AM-015 acceptance remain open.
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

### N-17-A — native abort-latch physical instrumentation (2026-12-20)

The previously outstanding targeted device check was completed on the Android 13 / API 33 arm64 device. Only `vn.unlimit.softether.test.NativeConnectionTest#test42NativeAbortLatchBeforeConnect` was invoked; no other test method or test class was run.

Artifact and installation provenance:
- CI artifact ZIP SHA-256 matched the published artifact: `9e3f3b78db1bc980bc150d55141744bd2095bcfa474ddf580ec527d65624010a`.
- Extracted instrumentation APK SHA-256: `2abfc3ed0cb75a057ba35c95217e6c00775b9b1045e8dd4a9b46cb4ffb150c74`.
- Instrumentation component: `vn.unlimit.softether.test/androidx.test.runner.AndroidJUnitRunner`.
- Initial installation was rejected with `INSTALL_FAILED_UPDATE_INCOMPATIBLE` because the existing A3/A6 test package had a different signing identity. After explicit authorization, only `vn.unlimit.softether.test` was uninstalled; the target instrumentation APK was then installed successfully with `adb install -r -t`. The main application package was not installed, updated, or removed.

Result:
- Instrumentation: `Time: 20.794`, `OK (1 test)`, `INSTRUMENTATION_STATUS_CODE: 0`, shell exit code `0`.
- Native log: `Connect refused: this native handle was already cancelled`.
- Test assertion: `rc=7 (want ERR_TIMEOUT=7), flag_after=1 (want 1)` followed by `N-17-A abort latch passed`.
- TestRunner reported `1 tests, 0 failed, 0 ignored`.
- VPNGate lookup failed in `BeforeClass` and emitted a generic warning that server-dependent tests would be skipped. This did not skip test42: the log explicitly records its start, execution, pass message, finish, and the one-test successful run. The test is native-only and does not require a VPNGate server.

Evidence files supplied by the operator:
- `AM015-test42-instrumentation.txt` SHA-256: `006C4B520CADDECDF35967190CAC049B75792927F25D7A22169A052C211212D5`.
- `AM015-test42-logcat.txt` SHA-256: `4EBF43176E819FBFBA319F3D8D3FC779917767439D98749BEEAB980FE3AA7BE6`.
- The uploaded logcat was inspected. It contains the exact native refusal and assertion evidence above. No test rerun, real VPN connection, or main-APK installation occurred.

Conclusion:
- **N-17-A physical instrumentation: PASS.** This closes the previously outstanding device-validation item for the native terminal abort-latch invariant: an already-cancelled handle is rejected and the latch remains set when connect is attempted.
- This result does not by itself close all of AM-015. The broader SoftEther native-slot forced-release concern remains a critical unresolved risk: a Kotlin lease can still be released on a soft bound without proof that a blocking native operation has exited. A3/A6 and N-17-A do not prove safe overlap of two native engine operations. The synchronous `getaddrinfo()` cancellation limitation also remains. AM-015 therefore remains **OPEN / NOT ACCEPTED** until those independent blockers are resolved and validated.



## 2026-12-20 — AM-015 source re-audit: forced-release finding superseded

A fresh read of the executable source at the current audit-branch HEAD contradicts the immediately preceding subsection's claim that CONNECTING/TEARDOWN soft bounds still force-release the process-wide native lease. That claim is stale and is superseded by this source re-audit. No source-code change was made in this pass.

### Current registry behavior

- `NativeLifetimeRegistry.tryAcquire()` refuses admission whenever `activeAttemptId != NO_ATTEMPT`; it contains no elapsed-time forced-release path.
- `markDeadlineExpired()` only sets a diagnostic/reporting flag. `teardownHeldMs()` only reports age. Neither changes ownership.
- The only lease-clearing operation for an identified attempt is `confirmTeardown(lease)`, which checks that the lease's attempt ID still matches the active owner before clearing it.
- `confirmTeardownWithoutLease()` exists as an API, but the production SoftEther service/controller paths inspected in this pass do not call it. The service's pre-controller fallback uses the exact lease and is guarded by `!controllerCreated`, i.e. the controller/native work was never handed off.

### Current native cleanup chain

- `ConnectionController.connect()` registers a `NativeAttemptCoordinator.Flow` before `nativeCreate()`, marks the registry phase CONNECTING, and publishes the created handle into the flow. Its `finally` calls `flow.exit()` only after the flow's native calls have returned.
- `NativeAttemptCoordinator.requestTeardown()` marks teardown terminal, requests socket shutdown (not free), and waits for the registered flow. A timeout returns `UNRESOLVED` without destroying the handle and without releasing the lease.
- The flow's `exit()` path can claim cleanup only after the flow has made its last native call. Cleanup is also deferred while the socket-interrupt call is in progress.
- `runCleanup()` releases the lease only after either (a) no native handle was ever published / no native resource remains, or (b) `destroyNative(handle)` returns successfully. A `Lost` handle state or a throwing destroy retains the lease.
- `NativeHandleSlot` prevents a second cleanup claimant from destroying the same handle and reports an unconfirmed destroy as terminal `Lost`, not as an empty slot.

Relevant source at this branch:
- `SoftEtherClient/src/main/java/vn/unlimit/softether/NativeLifetimeRegistry.kt`
- `SoftEtherClient/src/main/java/vn/unlimit/softether/controller/NativeAttemptCoordinator.kt`
- `SoftEtherClient/src/main/java/vn/unlimit/softether/controller/NativeHandleSlot.kt`
- `SoftEtherClient/src/main/java/vn/unlimit/softether/controller/ConnectionController.kt`
- `SoftEtherClient/src/main/java/vn/unlimit/softether/SoftEtherVpnService.kt`

### Revised assessment

The specific **Kotlin process-wide lease forced-release defect is not present in the current source snapshot** and must not continue to be described as an active executable path. The preceding subsection's references to `forceReleaseIfTimedOutLocked()`, `forceReleaseIfConnectingStuckLocked()`, `forceReleaseStaleTeardown()`, and `abandonWedgedConnectingAttemptIfAny()` do not match the current source and are historical/stale descriptions.

This source review is not, by itself, a final acceptance of AM-015. Remaining validation/limitations:
- CI run #3170 (`50606843940`) for report commit `55fa350df46d23af03b2b9cbfa8bc390452b13f4` was still in progress at the time of this review; final result is pending.
- N-17-A physical abort-latch instrumentation passed, and A3/A6 native stress evidence remains as recorded above. Those tests do not constitute a physical same-engine overlapping-session campaign.
- The synchronous NAT-T `getaddrinfo()` resolver call remains non-cancellable while it is blocked; cancellation/deadline cannot be claimed to interrupt that resolver.
- OpenVPN 3's reflection-loaded backend remains outside the available source tree and unverified.

Accordingly, the prior forced-release blocker is reclassified as **SOURCE RE-AUDIT: NOT REPRODUCED IN CURRENT HEAD**. AM-015 remains **OPEN / NOT ACCEPTED** pending CI confirmation and closure/explicit acceptance of the remaining validation limitations. No change was made to `main` or the separate OpenVPN audit branch.


## 2026-12-20 — CI #3170 final result

GitHub Actions run #3170 (`50606843940`) has completed with overall conclusion **SUCCESS** on the audit branch's preceding source/report commit (`55fa350df46d23af03b2b9cbfa8bc390452b13f4`).

Verified completed steps include:
- Patched Hev 2.20.0 native build verification — success.
- OpenSSL headers build — success.
- Unit tests — success.
- Routing, SoftEther, and SSTP unit tests — success.
- App Android instrumentation test compilation — success.
- SoftEther Android instrumentation test compilation — success.
- SoftEther instrumentation APK collection and upload — success.
- Pro Debug APK assembly/upload and ARM64 Android 8+ Debug APK build/upload — success.
- Pro Release APK assembly, signed ARM64-compatible Pro APK build, and upload — success.
- Unit-test report upload — success.

The workflow skipped optional steps for the Pro Release AAB, per-ABI APKs, release notes, and GitHub Release publication; these skips are not failures.

Run URL: https://github.com/morteza-taheri/VpnM/actions/runs/50606843940

This CI result validates the workflow build and test stages listed above for its checked-out commit. It does not retroactively run against the later documentation-only commit `97434706dc0b1c295076d01a5c2dc2031d85f450`, nor does it replace device-level same-engine overlap validation or remove the synchronous NAT-T `getaddrinfo()` cancellation limitation. AM-015 remains **OPEN / NOT ACCEPTED** pending explicit review of the remaining limitations.


## 2026-12-20 — Expanded DNS cancellation audit (all SoftEther core resolver paths)

The DNS limitation is broader than the NAT-T relay resolver alone. A source scan of every C/H file under `SoftEtherClient/src/main/cpp/softether-core` found the following blocking resolver paths:

1. **NAT-T relay lookup** — `src/proto/softether_nat_t.c:nat_t_resolve_relay()` calls `getaddrinfo()` synchronously for the primary relay and, on a completed primary lookup failure, the ALT relay. `nat_t_connect_internal()` starts one monotonic total budget before lookup and checks cancellation/deadline immediately after each resolver call. This correctly prevents DNS time from resetting the remaining UDP rendezvous budget, but cannot interrupt an in-flight resolver.
2. **Initial server-host bookkeeping lookup** — `src/proto/softether_protocol.c` calls `resolve_hostname()` before entering the transport-selection / TCP connect path. Failure returns `ERR_TCP_CONNECT`; no cancellation/deadline is passed to this lookup.
3. **TCP connect lookup** — `src/socket/tcp_socket.c:socket_connect_timeout_cancel()` calls `getaddrinfo()` before iterating addresses and before its non-blocking connect/poll cancellation loop. Its API comment accurately describes cancellation during the connect phase, but the DNS phase is outside that cancellation polling.
4. **IPv4/IPv6 fallback lookup** — after a failed TCP connect, `softether_protocol.c` calls `resolve_hostname_family()` synchronously to obtain the alternate family. This helper also calls `getaddrinfo()` without a deadline or cancellation parameter.

The exported `resolve_hostname_family()` helper has no other call sites in the SoftEther core scan. The initial `resolve_hostname()` result is used for address-family bookkeeping, while the actual TCP connect path resolves the original hostname again in `socket_connect_timeout_cancel()`; this creates a second blocking lookup opportunity for hostname-based servers.

### Safety versus liveness impact

These synchronous lookups execute within the registered native connect flow. If cancellation arrives while one is blocked, the native flow has not returned; the coordinator therefore continues to retain its native lifetime lease and does not admit a replacement attempt. This is fail-closed for native memory/handle ownership, but it is **not prompt cancellation**: teardown, Auto Mode progression, and slot reuse can remain delayed until the platform resolver returns. Do not describe the current DNS behavior as bounded by the configured connect/NAT-T timeout.

### Remediation assessment — design only, no production code changed

A direct `pthread_cancel(getaddrinfo)` or forced thread termination is not an acceptable fix: libc resolver cancellation safety and cleanup of resolver-owned `addrinfo` memory are not established, and killing a thread inside libc could corrupt process state.

The viable direction is a shared, bounded asynchronous resolver adapter used by all four paths:
- Run blocking `getaddrinfo()` only on resolver workers whose input is copied into worker-owned memory. Resolver workers must never retain a connection pointer, JNI local/global reference, or caller-owned cancellation pointer.
- Give the caller a monotonic deadline and cancellation polling/wakeup. On timeout/cancel, the connect call may return while the isolated resolver worker finishes later; the worker owns and frees any late `addrinfo` result.
- Bound the number of outstanding resolver workers globally. A resolver that never returns may consume a worker slot indefinitely, so new requests must fail closed when the cap is reached; never create unbounded detached threads.
- Transfer successful `addrinfo` ownership to the caller exactly once; use explicit request refcounts/locking to cover completion-versus-timeout races.
- Preserve address ordering, IPv4/IPv6 fallback semantics, NAT-T primary-to-ALT behavior, and the existing VPN underlay socket-protection rules.
- Add deterministic native tests with an injectable resolver: delayed success, resolver failure, caller cancellation while blocked, deadline expiry, late completion after caller return, resolver-worker cap exhaustion, concurrent callers, and exact-once `freeaddrinfo`/request cleanup. Tests must prove the caller returns within its budget while a blocked worker has no access to the connection or cancellation storage.

This is a non-trivial cross-cutting change, not a safe one-line timeout patch. No production source was changed in this pass because the current test suite has no deterministic resolver-blocking harness; implementing the worker lifecycle without those tests would introduce an unverified detached-thread/resource-ownership risk.

### Revised AM-015 DNS status

The DNS issue is classified as a **confirmed liveness/cancellation limitation**, not evidence of unsafe native handle destruction. The process-wide lease currently protects safety by remaining held while the synchronous native call is blocked. AM-015 remains **OPEN / NOT ACCEPTED** until bounded caller cancellation is implemented and tested, or the project explicitly accepts/documented the potentially unbounded DNS cancellation latency as a product limitation.

### Resolver remediation — native test integration re-audit (2026-12-20)

A follow-up inspection of the actual native test/build integration confirms that deterministic resolver tests can be added without introducing a separate test framework:

- `SoftEtherClient/src/main/cpp/CMakeLists.txt` defines `SOFTETHER_SOURCES` once and includes those production sources in both `softether` and the guarded `softether_test` target. A resolver adapter added to this list will therefore be compiled in both libraries; test-only injection must be enabled only for `softether_test` with a target-private compile definition.
- `BUILD_TESTING` defaults to OFF. The test library is included only in the explicitly enabled debug/androidTest configurations, so a test-only resolver hook must not leak into the production `softether` library or release APK.
- The existing hermetic instrumentation pattern is already established: C helpers in `test/native_test.c`, declarations in `test/native_test.h`, JNI wrappers in `test/test_jni_bridge.c`, and instance-method declarations/tests in `src/androidTest/.../NativeConnectionTest.kt`. Tests 31–42 demonstrate that these tests run without a VPNGate server.
- The current suite does not yet contain a resolver-blocking fixture, but it has all the integration points needed to add one. Therefore the earlier statement that the suite lacks a deterministic resolver-blocking harness is refined: the harness does not exist yet; it can be built using the existing hermetic test path.

Implementation is now explicitly staged to avoid wiring an untested detached-worker lifecycle into connection code:

1. Add the bounded resolver adapter and a test-only injectable backend. The production target must expose only the real libc resolver; the test target alone may replace it.
2. Add hermetic instrumentation covering success, resolver failure, cancellation while the backend is blocked, deadline expiry, late completion after caller return, global worker-cap exhaustion, concurrent callers, and ownership cleanup.
3. Run Android CI and inspect the native test logs/results. Do not wire production call sites unless the adapter lifecycle tests pass.
4. Only then migrate the four audited call paths, preserving the existing timeout budget and address-selection semantics, and add call-site regression coverage.

The worker cap must account for resolver calls that remain blocked after their callers return; those workers continue consuming capacity until libc returns. Test teardown must release every injected blocked worker and wait for the active-worker count to reach zero before resetting or freeing test fixture state. No `pthread_cancel` or forced worker termination is permitted.

This integration re-audit changes no production behavior and does not close the DNS finding. AM-015 remains **OPEN / NOT ACCEPTED**.


## 2026-12-20 — Bounded DNS resolver implementation and production migration

This section supersedes the earlier DNS remediation-design-only status and the earlier statement that all four resolver call sites still invoke synchronous `getaddrinfo()`.

### Resolver implementation and deterministic validation

- Added the shared bounded resolver in:
  - `SoftEtherClient/src/main/cpp/softether-core/include/softether_resolver.h`
  - `SoftEtherClient/src/main/cpp/softether-core/src/socket/softether_resolver.c`
- The resolver uses a fixed two-worker pool. Blocking libc `getaddrinfo()` runs only on those workers; request inputs are copied, caller cancellation/deadline is observed independently, and refcounted request ownership handles caller return versus late worker completion.
- The outstanding worker count is bounded. If both workers remain occupied, new work fails closed with `SE_RESOLVE_BUSY`; a timed-out or cancelled caller does not imply that a stuck libc resolver worker has stopped.
- No `pthread_cancel` or forced worker termination is used.
- Test-only backend injection is guarded by `SE_RESOLVER_TESTING`.
- The hermetic Android instrumentation `boundedResolverWorkerLifecycle()` passed on workflow run #4 (`50615416249`): **1 test, 0 failures, 0 errors, 0 skipped**. Coverage includes success/failure, concurrent blocked callers, deadline/cancellation return, worker-cap exhaustion, late completion, and worker drain.
- Exact-once `freeaddrinfo()` behavior is not directly verified with a dedicated free-counter assertion; do not treat that property as independently instrumented.

### Production call-site migration

The bounded resolver is now used by the previously audited production paths:

1. `tcp_socket.c`: hostname resolution and `socket_connect_timeout_cancel()` use the bounded resolver. TCP DNS and address connection attempts consume one monotonic overall budget; cancellation is checked between address attempts.
2. `softether_protocol.c`: initial hostname bookkeeping and IPv4/IPv6 fallback resolution use the cancellation-aware resolver and the remaining connection budget.
3. `softether_nat_t.c`: NAT-T primary and ALT relay lookups use the bounded resolver and remaining NAT-T budget. ALT fallback is not attempted for cancellation, timeout, or worker-cap exhaustion.

A source scan of these three migrated files at commit `bf055a7e98975a074029742bebee7a1b22bd766e` found no direct `getaddrinfo()` call in any of them. This is a static source check, not a runtime proof of every resolver outcome.

### CI validation of the production migration

Android CI run #3206 (`50619246669`) checked out the exact production-migration commit `bf055a7e98975a074029742bebee7a1b22bd766e` on `audit/auto-mode-strict-audit` and completed with **SUCCESS**.

The `build-pro` job completed successfully, including:
- Patched Hev native build verification and OpenSSL header build.
- Unit tests.
- Routing, SoftEther, and SSTP unit tests.
- App and SoftEther Android instrumentation-test compilation.
- SoftEther instrumentation APK collection and upload.
- Pro Debug APK assembly/upload and ARM64 Android 8+ Debug APK build/upload.
- Pro Release APK assembly, signed ARM64-compatible Pro APK build, and upload.
- Unit-test report upload.

The optional AAB, per-ABI APK, release-note, and GitHub Release publication steps were skipped by workflow conditions; they were not failures. This CI validates compilation, the executed unit-test tasks, and packaging for the checked-out commit. It does not mean the Android instrumentation APK was executed on a device in this run.

### Remaining limitations and acceptance

- A blocking libc resolver call can continue occupying one of the two resolver workers after its caller has returned due to timeout or cancellation. If both workers remain stuck, later lookups fail closed with `SE_RESOLVE_BUSY`. The caller-side wait is bounded; the underlying libc operation is not forcibly interrupted.
- The instrumentation lifecycle test validates the resolver adapter, but no physical end-to-end test has yet forced DNS blocking through the same SoftEther engine and all migrated call sites.
- Exact-once `freeaddrinfo()` cleanup is not independently measured by a dedicated counter-based test.
- The earlier synchronous-DNS finding is superseded for the three migrated files: they no longer call `getaddrinfo()` directly. The worker-starvation limitation remains an explicit liveness constraint.

**AM-015 remains OPEN / NOT ACCEPTED.** Production migration now passes Android CI, but final acceptance still requires review/validation of the remaining worker-starvation and call-site integration limitations. No physical-device test is requested at this stage. No changes were made to `main` or the separate OpenVPN branch.


## 2026-12-20 — Resolver cancellation follow-up and Android CI #3215

### Code changes after the previous report entry

- TCP non-blocking connect polling now uses an absolute monotonic deadline across interrupted `poll()` calls. An `EINTR` no longer consumes a nominal slice or extends the overall timeout; cancellation is checked around the poll operation and the remaining wait is recalculated from the deadline.
- Added a hermetic TCP call-site integration case to the bounded-resolver instrumentation path. It invokes `socket_connect_timeout_cancel()` while the injected resolver backend is blocked, requests cancellation, and verifies prompt caller return, `ECANCELED`, no premature worker release, and eventual worker drain after the test releases the backend.
- Resolver cancellation reads now use `__atomic_load_n(..., __ATOMIC_ACQUIRE)`, matching the atomic stores used by cancellation writers and avoiding a plain non-atomic read of the shared flag.

### Instrumentation result

Resolver instrumentation workflow run #8 (`50623485055`) checked out `d4621dfb99bfbeaec45ff6fb3bcbcfd840267681` and completed successfully: **1 test, 0 failures, 0 errors, 0 skipped**. The test `boundedResolverWorkerLifecycle()` includes the blocked-resolver TCP cancellation integration path described above.

Run URL: https://github.com/morteza-taheri/VpnM/actions/runs/50623485055

### Android CI result

Android CI run #3215 (`50623485024`) checked out the exact same commit and completed with overall conclusion **SUCCESS**. The `build-pro` job completed successfully, including:
- Unit tests.
- Routing, SoftEther, and SSTP unit tests.
- App and SoftEther Android instrumentation-test compilation.
- SoftEther instrumentation APK collection and upload.
- Pro Debug APK assembly and upload, including the ARM64-compatible Android 8+ Debug APK.
- Pro Release APK assembly, signed ARM64-compatible Pro APK build, and upload.
- Unit-test report upload.

The workflow skipped the optional Pro Release AAB, per-ABI release APKs, release-note generation, and GitHub Release publication steps. These were workflow-condition skips, not failures.

Run URL: https://github.com/morteza-taheri/VpnM/actions/runs/50623485024

### Artifacts

The run uploaded the Pro APK, ARM64 Android 8+ Debug and Release APKs, SoftEther instrumentation APKs, and unit-test reports. The signed ARM64-compatible Pro Release APK artifact is `vpnm-pro-arm64-android8-release-apk` (artifact ID `17365339601`); the workflow reports it uploaded successfully. Artifact SHA-256 reported by GitHub: `d7dcc6b064bfa33954efb131d2200921e5ecec082084b518703a7094988696fd`.

### Remaining limitations and acceptance

- Resolver worker cap remains two. A libc `getaddrinfo()` call that does not return can continue occupying a worker after its caller has timed out or cancelled; if both workers remain occupied, subsequent requests fail closed with `SE_RESOLVE_BUSY`. The caller-side wait is bounded; the underlying libc call is not forcibly interrupted.
- Exact-once `freeaddrinfo()` cleanup is not independently measured with a dedicated free-counter assertion.
- No physical end-to-end test has yet forced DNS blocking through the same SoftEther engine and all migrated production call sites. No physical-device test is claimed by this CI.
- Static source scans are not runtime validation.
- No `pthread_cancel` or forced worker termination is used.

**AM-015 remains OPEN / NOT ACCEPTED.** The bounded resolver migration, TCP EINTR deadline correction, atomic cancellation read, hermetic resolver/TCP instrumentation, and Android CI #3215 are now recorded as validated at the levels stated above. Remaining worker-starvation and exact-once cleanup limitations are not silently treated as closed. No changes were made to `main` or the separate OpenVPN audit branch.



## Final verification checkpoint — 2026-12-20

- Final Android CI: PASS on `d0bbc47a271d5862698450075a3f13fc8f0ef356`, run [50674697986](https://github.com/morteza-taheri/VpnM/actions/runs/50674697986).
- Unit tests: 1,802 executed across 154 suites; 0 failures, 0 errors, 1 skipped.
- Routing/SoftEther/SSTP unit-test task: PASS.
- App + SoftEther instrumentation APK compilation: PASS.
- Auto Mode emulator instrumentation: PASS on `b98ccbf484b9a44bcabab9c0cf95c988a2cb0f8c`, run [50672303105](https://github.com/morteza-taheri/VpnM/actions/runs/50672303105); the XML artifact confirms 2/2 dispatch-order tests passed. The intervening commits through `d0bbc47` contain no production Auto Mode source changes.
- Branch synchronization: 0 commits behind `main` (616 ahead at this checkpoint).
- ARM64 Android 8+ signed release APK artifact: `vpnm-pro-arm64-android8-release-apk`; SHA-256 `3303af3f6c547b22c2d32429b35bdc3d506ab3e8420a95e099061e278e88825f`.

### Acceptance remains withheld

The passing CI proves build and automated test health; it does not prove a real service admitted the exact controller attempt. SoftEther/SSTP still lack a controller-correlated positive service-side acceptance receipt, and adapter runtime ownership is not yet unified into immutable per-engine owner records. The successful emulator instrumentation is limited to two Main-looper dispatch-order tests. Physical VPN/TUN A/B validation on the target Redmi Note 10 has not been performed in this environment.

**AM-015: OPEN. Auto Mode: NOT ACCEPTED.** Do not close this audit based on CI alone. Next acceptance evidence must include the service receipt/owner-record contract plus physical stop/restart race validation with Auto Connect and the VPNGate server DB.


## AM-015 tracked acceptance blocker (2026-12-20)

GitHub issue [#27 — Complete service-correlated Auto Mode attempt ownership](https://github.com/morteza-taheri/VpnM/issues/27) is now the canonical open tracker for the remaining acceptance work.

A targeted source review of `AndroidConnectionAdapter.kt` confirms:
- The controller attempt key fences preparation, watcher arm, and the final Main-thread launch boundary.
- SoftEther and SSTP owner tokens are generated in the adapter and stored after `startForegroundCompatible(...)` returns. This confirms Android accepted the start dispatch, not that the service accepted and initialized the exact session.
- The owner tokens remain separate mutable fields (`softEtherSessionOwnerToken`, `sstpSessionOwnerToken`, `openVpnSessionOwnerToken`); teardown snapshots are immutable, but they are not immutable per-engine owner records keyed to the controller attempt.
- `AttemptOwnershipLedger` remains an isolated model; production adapter ownership and teardown do not use it as their runtime authority.

The issue records seven completion gates: service-correlated acceptance receipts for all three engines; immutable per-engine owner records; service-side compare-before-stop; runtime ledger integration; deterministic late-dispatch/late-receipt/teardown race tests; fresh CI/instrumentation; and physical A/B race evidence.

**Disposition remains unchanged:** latest recorded CI is GREEN, but AM-015 is OPEN and Auto Mode is NOT ACCEPTED. The issue is intentionally not closed, and no production-readiness claim is made.

## 2026-12-21 — Service admission timing review (AM-015)

A follow-up read of the exact branch HEAD reviewed the production adapter, all three service entry paths, the OpenVPN launch helper, and the current ownership ledger. This review is source inspection only; it does not claim runtime proof.

### Confirmed per-engine admission timing

- **SoftEther:** `AndroidConnectionAdapter.connectSoftEther()` creates a service owner token, dispatches `ACTION_CONNECT`, and stores the token after `startForegroundCompatible()` returns. In `SoftEtherVpnService.onStartCommand()`, the connect action enters `startVpn(config, ownerToken)`; the service performs its resource/native-slot admission and calls `admitSessionOwner(ownerToken)` before launching the asynchronous connection job. The service does not send a positive admission receipt correlated to the controller attempt key back to the adapter.
- **SSTP:** the adapter likewise stores its token after Android start dispatch. `SstpVpnService.onStartCommand()` launches `connectAfterPreviousTeardown(requestedOwner)` on the service IO scope. That coroutine may wait for prior controller teardown, then calls `admitSessionOwner()`, and only afterward initializes the client. Thus dispatch success can precede service admission by the entire replacement-teardown interval. No positive admission receipt is sent to the originating Auto Mode attempt.
- **OpenVPN:** `VPNLaunchHelper.startOpenVpnWithOwner()` generates and returns the token immediately after calling `startForegroundService()` / `startService()`. `OpenVPNService.onStartCommand()` posts `startOpenVPN(intent, startId)` to `mCommandHandler`; the worker later fetches the profile and calls `admitSessionOwner(ownerToken)`. Therefore the adapter's returned token is also only a dispatch identity, not proof of service admission. A deterministic cancellation/stop interleaving around this queued worker must be tested explicitly.

### Ownership ledger shape is insufficient for production authority

The current `AttemptOwnershipLedger.Snapshot.engineOwners` is `Map<EngineSlot, Long>`. It stores only the attempt key per engine. It cannot represent the service owner token, protocol/transport, or lifecycle phase required by AM-015. Its methods are synchronized and its tests validate the isolated model, but the model is not wired into the production adapter path. Replacing the three adapter scalar token fields with this map as-is would lose essential identity rather than complete ownership.

### Required design refinement

The production record must be immutable and engine-scoped, containing at minimum:
- controller attempt key;
- engine slot and exact protocol/transport;
- opaque service owner token;
- lifecycle phase (`DISPATCHED`, `ACCEPTED`, `TEARING_DOWN`, `RETIRED`);
- a monotonic revision or equivalent compare-and-set identity for replacement.

The adapter ledger may track the caller's view, but each service remains the final authority for its own resources. Each service must validate the exact owner token before stop/retire operations. A receipt must carry the attempt key and owner token supplied in the start request, and must be emitted only after the service has committed that owner and reached the defined admission point. Duplicate, stale, or mismatched receipts must be idempotently rejected by the adapter.

### Test implications

Add deterministic tests at the actual service scheduling boundaries, not only helper-model tests:
1. OpenVPN start command queued on `mCommandHandler`, followed by cancellation before owner admission.
2. SSTP replacement waiting on previous teardown while a newer Auto Mode attempt is issued.
3. SoftEther native-slot refusal and owner-persistence failure; neither may produce an accepted receipt.
4. Receipt delivered after attempt B has replaced attempt A.
5. Teardown A delivered after B owns the same engine; service-side compare-before-stop must preserve B.
6. Duplicate receipt and duplicate teardown for the same owner.
7. Global stop while protocol preparation is still running.

**Disposition:** AM-015 remains OPEN; Auto Mode remains NOT ACCEPTED. No production source files were changed in this review. Physical Redmi Note 10 A/B race evidence is still outstanding. No changes were made to `main` or the separate OpenVPN audit branch.

### Additional confirmed gap — controller attempt key is not propagated into service start commands

The attemptKey parameter is checked in connect(candidate, protocol, attemptKey) and retained through connectInternal(...) for stale-preparation and Main-thread launch fencing. However, the protocol launch methods do not receive it:
- connectInternal() calls connectSoftEther(...) without the controller key.
- connectInternal() calls connectSstp(...) without the controller key.
- prepareOpenVpnLaunch(...) and VPNLaunchHelper.startOpenVpnWithOwner(...) create/dispatch the service request without the controller key.

Consequently, the service start Intents carry an opaque engine owner token but no controller attempt identity. The service cannot produce a receipt correlated to the exact Auto Mode attempt from the current start payload. The receipt contract therefore requires explicit end-to-end propagation of the positive controller attempt key through all three launch paths and into each service's admission state; generating a second ID inside a service would not establish correlation with the controller.

This also means that a runtime ledger entry must be staged as DISPATCHED before service dispatch, then transitioned only by a matching service receipt. It must not claim engine ownership merely because the Android start API returned.

**Disposition unchanged:** AM-015 OPEN / Auto Mode NOT ACCEPTED. This is a source-level finding; no production code was changed.


## 2026-12-21 — AM-015 service admission receipt implementation

The source-level implementation has now advanced beyond the earlier review checkpoint above. The following commits are on `audit/auto-mode-strict-audit`:

- `acd0f5d` — propagate the controller attempt key through the adapter into SoftEther, SSTP, and OpenVPN start requests.
- `113fe71` — define a common package-scoped admission receipt contract and emit a positive receipt from each service only after its exact service owner token has been committed.
- `0d0e0ea` — register the adapter receiver before service dispatch, await the receipt, and transition the matching ledger entry from `DISPATCHED` to `ACCEPTED` only when attempt key, protocol, and service owner token match.
- `3131612` — add source-contract tests for receiver-before-dispatch ordering and receipt-after-owner-commit ordering in all three services.

### Receipt semantics

The receipt is an admission acknowledgement, not a tunnel-ready/connected signal. Its tuple is:
- positive controller attempt key;
- exact protocol/transport name;
- opaque service owner token.

SoftEther emits after native/resource admission and durable owner commit. SSTP emits after its replacement-teardown wait and owner commit. OpenVPN emits on its command worker after profile/permission checks and owner commit. The adapter registers its receiver before dispatch to avoid losing a fast service receipt, then validates the full tuple through `AttemptOwnershipLedger.acceptEngineReceipt()`.

### Validation status and limitations

- Android CI run #3555 (`3131612`) and run #3556 (`43764c2`) were cancelled by subsequent pushes. The latest documentation-only HEAD has no associated CI run listed. Android CI run #3554 remains in progress on production-code commit `0d0e0ea`; no pass is claimed for the receipt implementation.
- Auto Mode Android instrumentation run #107 is running against production receipt wiring at `0d0e0ea`; at the last inspection it was still installing Android SDK/NDK and had not yet reached emulator tests.
- The source-contract tests were committed but have not yet been observed passing on the latest commit.
- No local Gradle build, APK build, or physical-device test was run in this environment.
- Negative/refusal receipts are not yet implemented for every service-side admission failure. Those paths currently resolve by the adapter's bounded receipt timeout rather than a typed immediate refusal.
- The adapter currently rejects a receipt if its controller attempt is no longer active. The late-admission/late-stop interleaving still needs deterministic service-level tests and exact-token cleanup proof; receipt plumbing alone does not close that race.
- Service-side compare-before-stop remains a separate acceptance gate; this work does not replace each engine's existing owner-token stop checks.

**Disposition:** AM-015 remains OPEN; Auto Mode remains NOT ACCEPTED. `main` remains untouched. The latest branch comparison is 629 commits ahead and 0 behind `main`.


## Device report: SSTP Auto Mode teardown cancellation (2026-12-21)

### Evidence supplied from Redmi Note 10 / Android 13

- Auto Mode attempted `public-vpn-127/MS_SSTP`; the attempt ended as `TIMEOUT_NO_VERDICT` and requested teardown.
- SSTP logged `kill(): Launching cleanup job`, `jobMain cancelled`, `cleanup invoked`, then `SSTP teardown failed; owner retained` with `JobCancellationException`.
- Auto Mode correctly withheld the next protocol because the owner-correlated teardown completion was not published. The UI remained pinned to Connecting even though later diagnostics showed no running VPN service.
- The earlier SSTP attempt at 14:55:57 logged `teardown COMPLETE`, so this is not evidence of a universal SSTP shutdown failure.

### Source-level root cause and correction

- `ACTION_VPN_DISCONNECT` sets `controller = null` and stores the asynchronous `Controller.disconnect()` job in `sessionTeardownJob`.
- `Controller.kill()` runs in `SstpVpnService.scope` and calls `closeIfCurrent()` before its coroutine has fully completed. That can cause Android to invoke `onDestroy()` while the disconnect job is still active.
- Previous `onDestroy()` looked only at `controller?.kill(...)`. Because the disconnect path had already nulled `controller`, it immediately called `scope.cancel()`, cancelling the very teardown coroutine that was closing the SSTP terminals. The resulting cancelled job is then correctly treated as unconfirmed, and the owner is retained.
- Fixed `onDestroy()` to first observe the active `sessionTeardownJob`, falling back to a controller teardown only when no tracked teardown exists. The service scope is cancelled only from that job's completion callback. This preserves fail-closed ownership while avoiding self-cancellation of an in-flight teardown.
- Added a regression source-contract test in `AutoModeEngineTeardownCompletionTest` asserting that onDestroy waits for the tracked disconnect job before cancelling the scope.

### Validation status

- This is a source-level diagnosis strongly matching the supplied trace; the provided device logs do not include an explicit `onDestroy` line, so physical confirmation remains pending.
- The fix and regression test are committed only to `audit/auto-mode-strict-audit`; no change to `main` and no APK claim. CI validation is pending.


## 2026-12-21 — CI #3762 reconnect-budget failure triage and test isolation

### CI evidence

- Android CI run #3762 on `983aadee002c4e3da5b378c9206c97f5c06bddb8` completed with failure.
- The uploaded `unit-test-reports` artifact was downloaded and the JUnit XML was inspected; this is not inferred from the short console summary.
- Result: 1,831 JVM tests completed, 2 failed, 1 skipped.
- Failing tests:
  - `AutoModeReconnectTest.defaultTwoReconnectsOnOneServerMoveToTheNextServer`
  - `AutoModeReconnectTest.oneRetryAllowanceAppliesToEachProtocolIndependently`

### Root cause established from the JUnit failure payload

These two tests were intended to isolate the per-server/protocol retry allowance, but they simulated loss with `UNKNOWN`. The current policy correctly classifies `UNKNOWN` as ambiguous and rotates the dropped server behind alternatives. The tests nevertheless expected the dropped server to be retried first.

The first failure's captured connect sequence was:

`alpha/UDP → beta/UDP → alpha/UDP → beta/UDP → alpha/UDP`

The test expected two consecutive reconnect dials on alpha, then a move to beta. Instead, the ambiguous-loss policy alternated candidates; after both server/protocol allowances were spent, the controller correctly published `ERROR_RECONNECT_LIMIT`. This was a stale test assumption, not evidence that the retry cap was bypassed.

The second failure's exact assertion was:

- expected: `alpha/UDP, alpha/UDP, alpha/TCP`
- actual: `alpha/UDP, beta/UDP, alpha/UDP`

Again, the test was accidentally asserting same-server protocol fallback while supplying an ambiguous loss reason. The retry allowance itself remained charged per actual reconnect dial.

A second test-isolation defect was visible in the first failure's log: the fake adapter does not establish Android's global VPN state, while the connected watcher polled the real `GlobalVpnTracker.isConnected` every second. In the JVM environment it observed false and injected an additional `LOST_PASSIVE` event. This made long reconnect tests depend on process-global Android state and could create extra losses unrelated to the scenario being tested.

### Changes committed on this branch

- `ba0fc21` — inject the passive global VPN-connected signal into `AutoModeController`; the production engine supplies the real `GlobalVpnTracker.isConnected` value.
- `4c06870` — wire the authoritative tracker signal in `AutoModeEngine`.
- `5e99124` — make the retry-budget test section explicitly simulate `SERVER_CONFIRMED_FAILURE`, which exercises same-server protocol fallback and per-protocol allowance without contradicting ambiguous-loss rotation. The JVM fake injects a stable connected tracker signal. Tests outside this budget-focused section retain the default ambiguous-loss scenario.
- `ee19489` — correct stale `TunnelLossPolicy` documentation: ambiguous loss does not refund a retry that was actually dialled; it only avoids server quarantine and rotates the candidate.
- `d10ca88` — place the new constructor KDoc beside the correct injected parameter.

### Validation status

- The previous Android CI run #3769 was cancelled after a newer push; no pass is claimed for it.
- On head `d10ca88cb1aa3883e882c8de46d70d66c357d130`, Android CI run #3770 and Auto Mode Android Instrumentation run #137 were created and were pending at the last inspection. Instrumentation had entered its job; emulator tests had not yet been reported.
- Branch comparison against `main`: 752 commits ahead, 0 behind.
- This report records CI/JUnit evidence and source changes only. It does not claim a local Gradle build, a physical-device test, or acceptance of Auto Mode.

**Disposition:** retry-budget CI failure triaged; corrected tests and deterministic passive-tracker injection await fresh CI and instrumentation results. Auto Mode remains NOT ACCEPTED until those results and the remaining strict-audit gates are complete.


## 2026-12-21 — exact attempt adoption, watcher pinning, and monotonic deadlines

### Confirmed changes on `audit/auto-mode-strict-audit`

The earlier UID-only adoption gap was closed in the controller and Android adapter:

- `c6561ad` adds `isOwnTunnelEstablishedForAttempt(attemptKey, protocol)` and uses it for both NATIVE_BUSY adoption and the post-timeout fallback. A surviving VPN belonging to this app is no longer sufficient evidence that the current attempt succeeded.
- `9667874` implements the Android-side exact check: OS-level VPN ownership plus a revalidation of active controller attempt, protocol, accepted service owner, persisted owner token, and connected tracker state.
- `0e9e15b`, `b37431d`, `60faec7`, and `1f0da93` correct the ambiguous-loss expectation and align the native-busy/lifecycle fakes with the new attempt-scoped contract.

A second race was then confirmed in the connected watcher: it captured protocol and tunnel generation, but called an adapter method that resolved the *currently active* attempt key. If a replacement attempt reused the same protocol while an old watcher was still executing, the old watcher could accidentally validate the replacement's owner. The fix now:

- carries the successful attempt key through both fast-path and normal success publication;
- records the retry key when the successful tunnel came from the native-slot retry, and the effective ownership key when a timeout/NATIVE_BUSY fallback adopts a tunnel;
- passes that immutable key into `startConnectedWatcher`;
- checks `isCurrentAutoModeTunnelOwner(attemptKey, protocol)` on each passive watcher iteration;
- implements the Android overload by comparing the captured key with `activeControllerAttemptKey` under `attemptIdentityLock` before reusing the full service-owner validation.

The controller also now uses a monotonic `System.nanoTime()` deadline for the per-protocol timeout in both the known-good fast path and normal protocol loop. Wall-clock `attemptStartedAt` remains available for durable history timestamps; it is no longer used to calculate the attempt's remaining budget. This prevents a user/system wall-clock adjustment from extending or prematurely expiring a dial budget.

### CI status at this checkpoint

- Auto Mode Android Instrumentation run #143 on `9667874c752d853167d33180d5b2d732dc5e5f8e`: **success**.
- Android CI run #3832 on `1f0da936563ff69dd3ee6ceb949b88bfa1097a95`: remained in progress at the last poll; its later state must be checked before making any pass/fail claim.
- The watcher-pinning commit `8ba799009612e3cee91d297537d48e5ce053650a` and monotonic-deadline commit `30d859000bc9076a915c3c211931750b48ff508c` triggered newer workflow runs. Android CI run #3852 (run ID `50865714419`) on `30d8590` was cancelled by the subsequent documentation push; Auto Mode Instrumentation run #146 (run ID `50865714402`) was in progress at the last poll. The intermediate runs were cancelled by subsequent pushes; cancellation is not a test result.
- Branch comparison after the source commits: 772 commits ahead, 0 behind `main`; after this report update, the branch is 773 commits ahead and 0 behind. `main` was not modified.

### Remaining acceptance gates

- Await Android CI and Auto Mode instrumentation for the current source head; inspect failed job logs and JUnit XML if either fails.
- Add/verify a regression test proving a watcher pinned to attempt A rejects replacement attempt B even when the protocol is identical.
- Complete the UDP liveness-probe review. The current DNS/UDP probe can false-negative when UDP/53 is filtered; a probe failure must not be treated as conclusive proof of tunnel death without independent evidence. Any fallback must have a documented transport contract and deterministic tests, not merely send a datagram and call it alive.
- Review asynchronous probe-result identity across session, attempt, protocol attempt, network generation, and probe generation.
- Run the physical Auto Connect protocol-selection tests on the Redmi Note 10. No physical validation is claimed by this source/CI checkpoint.

**Disposition:** the UID-only tunnel-adoption gap, watcher attempt-key drift, and wall-clock attempt-deadline defects have source-level fixes committed. Auto Mode remains **NOT ACCEPTED** pending current-head CI, regression coverage, UDP probe audit, and physical-device evidence.


## 2026-12-21 — UDP probe fallback and stale-generation fencing

### UDP/53 false-negative analysis

The previous probe policy selected its *only* probe transport from the VPN protocol: UDP-based VPNs attempted four independent DNS resolvers, but every target was UDP/53. The DNS transaction ID and response-bit validation correctly rejected send-only success, but the four targets shared the same failure mode: local networks, carriers, captive portals, or egress policy can filter UDP/53 across all public resolvers while the VPN tunnel continues carrying ordinary TCP traffic.

This is not evidence that the outer UDP VPN transport is dead. A TCP connection initiated by an app socket is still encapsulated by a UDP-based VPN tunnel; therefore a successful inner TCP/443 handshake is valid positive evidence that the tunnel carries traffic. It does not prove that inner UDP/53 is available, and the probe documentation now says so explicitly.

### Changes committed

- `d8c88d5` — after all DNS/UDP targets fail, UDP-based sessions now try the independent TCP/443 target set as a *general tunnel-health fallback*. UDP DNS success remains preferred and still proves inner UDP reachability. A TCP fallback success only proves general routed traffic; it does not claim UDP DNS works. If both groups fail, no proof is published and the existing 30-second silence window plus three-sample hysteresis still governs loss.
- `d8c88d5` — a probe result is published only if its loop generation is still current and its coroutine remains active after the awaited connector returns. This prevents a slow/non-cooperative connector from a stopped tunnel from writing a fresh proof into a replacement probe's shared state.
- `bb41668` — tests now cover UDP success without TCP, UDP/53 failure followed by TCP health fallback, both transports failing without proof, and a stale probe completion racing with a replacement generation.

### Validation status

- Android CI run #3856 (run ID `50866076974`) on test commit `bb41668616f687c4abfee5fe3aa06d658da59c86` was pending at the last poll. No result is claimed.
- Auto Mode Android Instrumentation run #147 (run ID `50866033277`) was still in progress on production-source commit `d8c88d5b4f5dbe447c69565a709898f9bb1a15e8`; it does not include the later test-only commit `bb41668`.
- Earlier Android CI runs cancelled by later pushes are not validation results. No physical-device result is claimed.
- Branch comparison immediately before this report update: 776 commits ahead, 0 behind `main`; `main` remains untouched.

### Remaining probe risks

- The current external anycast targets can be excluded by user-configured split-routing/bypass routes. If a probe destination bypasses the VPN, its success may prove only physical-network reachability. The next review must verify how probe sockets interact with each split-routing configuration and either select a guaranteed-in-tunnel destination or validate the route used by the probe.
- The TCP fallback is positive tunnel-health evidence only under the app-socket-through-TUN assumption. It must not be presented as proof of the VPN server's own health or as proof that inner UDP is usable.
- The probe is not a direct peer heartbeat. Tunnel health, remote server health, and exact service-session validity remain separate signals and must not be collapsed into one boolean.

**Disposition:** UDP/53-only false negatives and stale probe-generation publication now have source/test changes committed. Auto Mode remains **NOT ACCEPTED** pending current-head CI, current instrumentation, split-route validation, and physical-device evidence.


## 2026-12-21 — split-routing proof-path audit and CI regression repair

### Split-routing findings (confirmed from the current source)

The liveness sockets are ordinary unbound app sockets. They are intended to traverse the VPN TUN, and the three engines preserve the app UID in their app-routing rules:

- OpenVPN adds the app package to its allowed-app set when required and excludes the app itself from user exclusion rules.
- SoftEther skips the app's own package when applying excluded-app rules.
- SSTP explicitly adds its own package to the allow-list when allow-list mode is active, and skips self from excluded-app rules.

That is necessary but not sufficient. The actual IP destination must also resolve to a route installed on the VPN interface. The current probe uses public IPv4 anycast targets (TCP/443 and UDP/53), while all three engines apply bypass CIDRs to their route tables:

- OpenVPN installs the configured bypass CIDRs as excluded routes on API 33+, and on older Android releases subtracts them from the profile's positive routes.
- SoftEther does the same against its configured included routes using `planSplitRoutes` on API 24–32 and `Builder.excludeRoute` on API 33+.
- SSTP applies bypass CIDRs against its preference-derived included routes; its default route is configurable, so public internet destinations are not guaranteed to be in the tunnel at all.

Therefore, a successful public-target probe can be a **false positive** when that target is routed outside the VPN. A failed probe can also be a false negative when every selected target is bypassed or the tunnel has no default route. This applies to both the newly added UDP-to-TCP fallback and the original TCP probe.

### Android route-table API evidence

The Android framework implements `VpnService.Builder.excludeRoute()` as a `RouteInfo.RTN_THROW` route; route selection is longest-prefix-wins. For apps targeting Android T and later, `LinkProperties.getRoutes()` returns both included and excluded routes. Before T, the app-visible VPN route list contains only unicast routes; VpnM's API 24–32 route planners materialize the positive-route complement instead. References:

- https://developer.android.com/reference/android/net/VpnService.Builder#excludeRoute(android.net.IpPrefix)
- https://developer.android.com/reference/android/net/RouteInfo#getType()
- https://android.googlesource.com/platform/frameworks/base/+/master/core/java/android/net/VpnService.java
- https://android.googlesource.com/platform/packages/modules/Connectivity/+/66c27c18a265a46bfc89e88a23598c39bc2fe36e

### Safe implementation direction (not yet implemented)

Do **not** force /32 host routes for probe targets: that would silently override the user's explicit split-routing/bypass choice and could leak probe traffic into the VPN. Do not bind probe sockets to the physical network either; that would guarantee a false positive.

The safe direction is to obtain the exact VPN Network owned by this app (using the owner-UID check where the platform exposes it), inspect that network's `LinkProperties.routes`, and select only probe targets whose longest-prefix route is a VPN unicast route. On API 33+, a winning `RTN_THROW` route means the target is bypassed. On API 24–32, only the positive-route complement is visible, so a matching VPN route is required. If no public probe target is actually routed through the owned VPN, active external probing must be marked **not applicable** for that session; it must not be interpreted as a failed probe and must not trigger the silence watchdog. This requires a tri-state probe result (PROVEN_ALIVE / PROBE_FAILED / NO_IN_TUNNEL_TARGET) or disabling the active watchdog for sessions with no eligible target.

Exact network ownership is also important: `VpnOwnerUidReader` intentionally returns unknown below API 30. On those releases the route inspector must fail closed rather than attribute an arbitrary VPN Network to this app. The controller's service-owner ledger remains a separate session-validity check.

### CI result and test repairs

- Android CI #3857 (run ID `50866194776`) on `260579b` completed **failure**: 1,835 tests, 2 failed, 1 skipped. The two failures were stale source-shape assertions, not runtime failures:
  - `AutoModeControllerTest.publishConnectedChecksRunEpochBeforePublishingTunnelOwnership` still expected the old two-argument watcher call; the assertion now expects the pinned attempt-key argument.
  - `AutoModeEndToEndTest.fastPathStartsTimeoutAfterLocalStateAndWatcherPreparation` still expected the removed wall-clock `fastDeadlineMs`; the assertion now checks `fastDeadlineNanos = System.nanoTime()` and the monotonic remaining-budget calculation.
- Test-only fixes are committed as `97ca901` and `99cab3f`.
- Android CI run #3860 (ID `50875505867`) on `97ca901` and run #3861 (ID `50875524699`) on `99cab3f` were in progress/pending at the last poll. The latter is the current test-fix head; no PASS is claimed.
- Auto Mode Instrumentation #147 (ID `50866033277`) completed **success** on `d8c88d5`; it predates the two test-only commits and does not validate the latest head.

### Branch status

The branch comparison before this report update was 779 commits ahead, 0 behind `main`. The report commit itself increments the ahead count by one. `main` remains untouched.

**Disposition:** the public-probe/split-routing false-positive is now a confirmed open correctness defect. The UDP fallback must not be considered safe for production until the route-aware eligibility and no-route semantics above are implemented and tested. Auto Mode remains **NOT ACCEPTED** pending current-head CI, route-aware probe implementation, instrumentation, and physical-device validation.


## 2026-12-21 — current-head CI confirmation and probe integration gap

### Current-head automated validation

- Branch head at inspection: `e68994ab2af18fdb0d10a7b7276e900d778ee2e3`.
- Android CI push run `50875718901` completed **success** on that exact head.
- Its only job, `build-pro` (job ID `157037857314`), completed **success**.
- This closes the previously pending Android CI gate for the current source head. It does not close the route-aware probe defect and is not Android instrumentation or physical-device evidence.
- Fresh branch comparison: `780` commits ahead and `0` behind `main`; merge base remains `30bd7c798ecf2a3606bc6ff29888da8761e09be5`. `main` remains untouched.

### Runtime wiring re-check

The route-aware remediation is not yet present in production wiring:

- `AutoModeEngine.ensure()` still supplies `livenessProbeFactory = { probeScope -> TunnelLivenessProbe(probeScope) }`.
- `AutoModeController.startConnectedWatcher()` starts that probe immediately after the tunnel is published as connected, then creates a normal two-state silence watchdog. There is no route-eligibility gate before the watchdog is armed.
- The controller currently treats “no newly consumed proof” as a watchdog sample. It has no representation for “probe destination is not routed through this VPN”.
- `AndroidConnectionAdapter.isOwnTunnelEstablished()` enumerates VPN networks and checks owner UID, but returns only a Boolean. It discards the matching `Network` object and never reads that network's `LinkProperties.routes`.
- `GlobalVpnTracker` retains VPN network identities for loss tracking, but does not expose a verified app-owned Network plus its route snapshot to the liveness subsystem.

This confirms the earlier route-risk assessment is an implementation gap, not merely a theoretical concern. The fact that the app's own UID is included in each engine's app-routing policy does not establish that a particular public destination is included in the VPN route table.

### Required implementation boundary

The next code change should introduce a small, pure route-decision layer and an Android adapter that supplies a snapshot from the exact app-owned VPN Network. The pure decision must implement longest-prefix matching and return an explicit tri-state:

- `ELIGIBLE_TARGETS`: one or more configured probe targets have a winning VPN unicast route.
- `NO_IN_TUNNEL_TARGET`: no configured target has a winning VPN route; do not arm the active silence watchdog for this session.
- `OWNERSHIP_UNKNOWN`: exact VPN network ownership cannot be established; fail closed and do not arm the active silence watchdog.

The route evaluator must treat API 33+ `RTN_THROW` as bypass when it wins longest-prefix matching. For API 24–32, it must only accept a matching positive unicast route. API <30 owner-UID uncertainty must never fall back to “first VPN network”. Probe execution must be restricted to the eligible target subset, not merely gated once while continuing to try the full public target list.

The controller should retain passive OS/service-owner loss detection when active probing is not applicable. It must not convert `NO_IN_TUNNEL_TARGET` or `OWNERSHIP_UNKNOWN` into `LOST_SILENT`. A route snapshot should be tied to the watched attempt key and tunnel generation, and refreshed or invalidated on network handover; otherwise a stale route decision could outlive the VPN Network that justified it.

### Acceptance tests still required

- Longest-prefix winner: broad VPN default route plus more-specific bypass `/32` => bypass.
- Broad bypass plus more-specific VPN route => VPN route wins.
- No matching route => not applicable, not failed.
- API 33+ winning `RTN_THROW` => bypass.
- API 24–32 positive-route matching => eligible only on match.
- Unknown owner UID / API <30 => no arbitrary VPN Network attribution.
- Eligible target filtering: no socket attempt may be made against a bypassed target.
- No eligible target must leave the passive watcher armed but must never accumulate silence samples or emit `LOST_SILENT`.
- Route snapshot replacement during handover must not authorize the old attempt's probe.

**Disposition:** current-head Android CI is green. Route-aware active liveness remains an open correctness gate; no code-level route fix, current-head instrumentation PASS, or physical-device acceptance is claimed.


## 2026-12-21 — first route-aware liveness implementation slice

### Implemented

The previously documented split-routing defect now has a production implementation path on this branch:

- `ca6c584` — added pure `ProbeRouteEligibility` longest-prefix evaluator. It supports IPv4/IPv6, treats winning `RTN_THROW` as bypass, treats `RTN_UNREACHABLE` as unavailable, rejects invalid targets, and fails closed on equal-prefix conflicting route types or unknown winning route types.
- `9745b4b` — added JVM tests for bypass /32 over VPN default, VPN /24 over broad bypass, no route, unreachable route, IPv6, ambiguous equal-prefix routes, target filtering, and hostname rejection.
- `b322ba4` — introduced a small immutable target-set value for route-filtered TCP and UDP endpoints.
- `9fb4ff6` — added `AndroidProbeRouteInspector`. It refuses API <30, enumerates VPN networks, requires a positive owner-UID match with this app, requires exactly one matching VPN Network, reads that Network's LinkProperties, and returns only configured probe destinations whose winning route is unicast. Unknown ownership, multiple matching networks, or missing LinkProperties returns null (not an arbitrary network).
- `30915d3` — changed `TunnelLivenessProbe` to re-read eligible destinations for each probe round. A null route snapshot or empty eligible target set becomes `NOT_APPLICABLE`; no socket is opened against an unverified/bypassed target. UDP's TCP fallback is independently filtered through the same route snapshot.
- `84cd253` — changed the connected watcher so `NOT_APPLICABLE` refreshes the active watchdog baseline rather than accumulating silence samples. Passive global connection and exact attempt-owner checks remain ahead of this branch and remain active.
- `7b8e796` — wired the production engine to the Android route inspector.
- `af61620` — resets the no-route signal when a probe generation restarts.
- `9ef0a32` — added probe tests proving that unknown ownership/no eligible route opens no socket and does not publish positive proof.

### Important semantics

The route inspector is intentionally fail-closed below API 30 because the app cannot positively attribute a VPN Network by owner UID there. Such sessions retain passive owner/revocation monitoring, while active public-endpoint probing is treated as not applicable. This is preferable to probing a potentially unrelated or physical route and falsely reporting the tunnel alive.

The inspector is re-read before each probe round, not cached for the full connected lifetime. This narrows the stale-route window across handovers and route changes. A socket may still race a route change after the snapshot; the probe is never bound to a physical Network and never installs a host route.

### Remaining implementation / acceptance work

- Add an explicit controller-level behavioural regression proving repeated `NOT_APPLICABLE` samples cannot emit `LOST_SILENT` while passive checks remain live.
- Review Android API/runtime compatibility of `RouteInfo.type` and route enumeration on API 30+ through CI and instrumentation.
- Add a test seam for owner-network selection (exactly one matching VPN; zero/multiple/unknown must be not applicable) rather than relying only on framework calls in the adapter.
- Consider IPv6 scope identifiers and OEM LinkProperties route representations in device diagnostics.
- Current Android CI run `50886531283` (run #3881) was pending when this section was written. No PASS is claimed for the implementation commits yet.
- No current-head instrumentation or physical-device result is claimed.

**Disposition:** route-aware destination filtering and explicit not-applicable watchdog handling are now implemented in source. Auto Mode remains **NOT ACCEPTED** until current-head CI, controller-level no-route regression, Android instrumentation, and physical-device validation complete.

## 2026-12-21 — current-head CI failure triage and UDP no-fallback correction

### CI evidence

- Android CI run `50886697911` (workflow run #3884) completed **failure** on head `3f92caf7c73cc2b827974c57fead22f3b2d92cc7`.
- The failure is a Kotlin visibility compile error, not a failing assertion: `TunnelLivenessProbe.kt:183:5` reports that the public constructor exposes the internal parameter type argument `ProbeTargets`. Unit tests did not start; downstream routing/SoftEther/SSTP tests, instrumentation compilation, and APK assembly were skipped.
- Auto Mode Instrumentation run `50886514393` (#154) also completed **failure** on older source head `af61620404c84611e844d5200c757911d3181fe2`. It encountered the same Kotlin compile error before the requested instrumentation test could execute. The runner also reported emulator/KVM availability warnings; this run is not Android runtime evidence.
- These failures supersede the earlier “in progress” status. No current-head CI or instrumentation PASS is claimed.

### Corrective source change prepared

- `TunnelLivenessProbe` is an app-internal implementation detail, so its class visibility is narrowed to `internal` rather than exporting the route-target implementation type through a public constructor.
- UDP route semantics are tightened: after eligible UDP destinations fail, if the current route snapshot has no eligible TCP fallback destination, the round is now `NOT_APPLICABLE`, not `FAILED`. A UDP/53 filtering event cannot be treated as negative tunnel evidence when no independent in-tunnel transport can be tested.
- A deterministic unit test covers one eligible UDP target, zero eligible TCP targets, UDP I/O failure, no TCP socket attempt, no positive proof, and the one-shot not-applicable signal.
- Validation of these corrections is pending a new CI run. The older instrumentation run does not validate them.

### Branch status

The audit branch remains separate from `main`; the most recent confirmed comparison before this correction was 792 commits ahead and 0 behind. `main` remains untouched.

**Disposition:** the previous CI failure has a specific compile-time cause and a narrow visibility fix. The UDP no-fallback false-negative is also corrected in source with a targeted regression test. Auto Mode remains **NOT ACCEPTED** until the new head's CI passes, controller behavior and Android route inspection are tested, and physical-device evidence is collected.

## 2026-12-22 — follow-up Kotlin visibility correction

- CI run `50890946294` on `6e497ed5a7109ddd09d0e7bd31e427e5efc07025` failed during `:app:compileProDebugKotlin`: the public `AutoModeController` constructor exposes `TunnelLivenessProbe` through its `livenessProbeFactory` parameter. Narrowing `TunnelLivenessProbe` itself to `internal` therefore moved the visibility error one level outward; that attempted correction was incomplete.
- The corrective direction is to restore `TunnelLivenessProbe` as public and make its route-snapshot value type `ProbeTargets` public as well. This preserves the existing public controller constructor contract without making Android implementation details public. The new build must verify this exact API boundary.
- Instrumentation run `50890946277` failed before tests could run: the hosted runner reported unavailable KVM/emulator support and unavailable Android SDK Platform 37, then encountered the same Kotlin compile error. It is not device/runtime test evidence.
- The UDP no-eligible-TCP-fallback behavior and its regression test remain in the source; their execution is still blocked until the compile error is resolved.
- No acceptance claim is made. Current head `6e497ed` has both Android CI and instrumentation workflow failures; a new run is required after this visibility correction.
## 2026-12-22 — post-CI route-probe hardening

### CI and instrumentation evidence on `d484194`

- Android CI run `50892487208` (#3895) completed **success** on `d484194b2e15dda66363e21d4fe1a56558fb21fe`. Its job completed unit tests, routing/SoftEther/SSTP unit tests, app and SoftEther instrumentation compilation, Pro Debug APK assembly, ARM64 Android 8+ APK build, and Pro Release APK build.
- Auto Mode instrumentation run `50892487238` (#156) completed **success** on the same commit. It ran exactly the two tests in `AutoModeMainLooperDispatchTest`: ordered main-looper teardown dispatch and rejected-post admission-gate release. It did not execute VPN connection, route inspector, or liveness-watchdog scenarios.
- Therefore this CI milestone validates compilation and the existing JVM suites; the emulator instrumentation validates the MainLooper teardown dispatch only. Neither is physical-device tunnel validation.

### Additional correctness gaps identified and addressed in source

- `AndroidProbeRouteInspector` previously ignored Networks whose capabilities could not be read. If one owned VPN Network was readable while another Network was unclassifiable, selecting the readable one was not provably unique. New pure `OwnedVpnNetworkSelector` now rejects zero/multiple owned VPNs, unknown transport classification, and VPNs with unknown owner UID; tests cover each case and the exact-one-owned case.
- The controller's `NOT_APPLICABLE` branch previously called `onProvenAlive`, which was semantically correct but obscured the distinction. The watchdog now exposes `onNotApplicable(now)` as an explicit neutral-evidence operation; controller uses it. A behavioral watchdog test feeds repeated route-ineligible rounds, proves no loss accumulates, then proves normal loss detection is still armed after eligibility returns.
- The two-test emulator workflow is intentionally narrow and should not be described as broad Auto Mode integration coverage.

**Validation pending:** the above source/test changes require a new Android CI and instrumentation run. No result from those runs is claimed here. The audit branch remains isolated from `main`; physical Redmi Note 10 validation is still required.


## 2026-12-22 — CI recovery after route-neutral assertion correction

### Verified current-head build

- Android CI run `50901863048` (#3899) completed **success** on commit `5f7f0dd53615eb99a91173ef5ae09acc84aad14f`.
- The completed job `157124101747` reports success for Unit tests, Routing/SoftEther/SSTP unit tests, app and SoftEther instrumentation-test compilation, Pro Debug APK assembly, ARM64 Android 8+ Debug APK, and Pro Release APK assembly/signing.
- The preceding failure on `1479770` was a stale source-shape assertion: the controller had moved from `wd.onProvenAlive(now)` to the explicit neutral-evidence API `wd.onNotApplicable(now)`, but the test still expected the old call. The test now asserts the new call and verifies that `onNotApplicable` delegates to the watchdog baseline refresh.
- This is a test expectation correction; it does not by itself establish controller-level or device-level route behavior.

### Instrumentation scope remains narrow

- Auto Mode Instrumentation run `50896009248` (#157) completed **success** on `1479770692ede23174a94b36c75ad1cdcbdeb2b9`.
- Its workflow invokes only `AutoModeMainLooperDispatchTest`. It therefore provides no emulator evidence for VPN ownership attribution, route enumeration, probe eligibility, or watchdog loss decisions.
- The latest instrumentation run predates `5f7f0dd`; the only source change in `5f7f0dd` is the JVM source-shape assertion correction. Do not represent #157 as having tested the current code's VPN behavior.

### Branch and disposition

- The audit branch compares as **796 commits ahead / 0 behind** `main`; `main` was not modified.
- Current CI compile/unit/build gate is green on `5f7f0dd`.
- Remaining acceptance blockers: a direct controller behavior regression for a watcher pinned to attempt A while attempt B replaces it using the same protocol; Android framework owner-UID/route-table verification on API 30+; and physical Redmi Note 10 (Android 13) validation using Auto Connect and the server database.
- The selector's fail-closed handling of any Network with unreadable capabilities is safe against ambiguous ownership but may cause repeated `NOT_APPLICABLE` rounds on OEMs with transient capability-read failures. Measure this on the target device before relaxing it; do not silently ignore unknown Networks.

**Disposition:** Android CI is green, but Auto Mode remains **NOT ACCEPTED** pending the ownership/watcher behavior test and Android device evidence.


## 2026-12-22 — exact attempt identity regression seam

- Extracted the adapter's synchronized attempt/protocol comparison into the pure AttemptIdentity.matches predicate. Both the attempt-aware passive-owner check and the connected-watcher check now use the same predicate while retaining the existing attemptIdentityLock critical section.
- Added direct JVM behavior tests proving: the exact published attempt/protocol is accepted; a replacement attempt using the same protocol is rejected; a protocol change is rejected; and missing identity fails closed.
- Updated the source-contract assertion to verify that the adapter delegates to the shared predicate. This is stronger than checking duplicated comparison strings, but it remains a unit test of the identity predicate plus source wiring—not an Android service race or real VPN integration test.
- Latest verified Android CI before this commit: run 50959093209 completed success on e17da16515848ce676f19122d001708a7668d87f. This new commit requires its own CI run.
- Route ownership remains conservative: API below 30 is intentionally NOT_APPLICABLE; API 30+ owner UID is read reflectively and unknown UID fails closed. The target Android 13 device must still confirm that the OEM exposes a readable owner UID and that LinkProperties.routes reflects the VPN include/exclude decisions as expected.
- Disposition remains NOT ACCEPTED for production rollout until the current-head CI is green and the Redmi Note 10 Android 13 physical validation is recorded. No physical-device result is inferred from CI.


## 2026-12-22 — final CI verification for exact attempt identity

### Current-head CI

- Commit: `0d16c96e95fe0039d3d34386e580015a6677558e`.
- Android CI run `50967793144` completed **success**; job `157345545504`.
- Downloaded and inspected the `unit-test-reports` artifact (`17508544073`): 160 JUnit XML files, **1,858 tests, 0 failures, 0 errors, 1 skipped**.
- The newly added `AttemptIdentityTest` executed **4/4 passing**. `AutoModeControllerTest` executed 165/165 passing; `OwnedVpnNetworkSelectorTest` 5/5; `TunnelLivenessProbeTest` 20/20; `TunnelLivenessWatchdogTest` 9/9. These are JVM tests and do not emulate Android's VPN ownership or routing framework.
- Android CI also completed its app/SoftEther instrumentation compilation and Debug/Release APK build steps. The ARM64 Android 8+ Release APK artifact was uploaded (artifact `17509658792`).

### Emulator instrumentation

- Auto Mode Android Instrumentation run `50967793156` completed **success** on the same commit; job `157345545652`.
- Inspected the uploaded JUnit XML artifact (`17509497957`): exactly **2 tests, 0 failures, 0 errors, 0 skipped**:
  - `teardownDispatchRunsAfterEarlierMainLooperConnectWork`
  - `rejectedMainLooperPostReleasesAdmissionGateWithoutDispatch`
- The workflow explicitly invokes only `AutoModeMainLooperDispatchTest`. This run does not test `AndroidProbeRouteInspector`, `NetworkCapabilities.ownerUid`, real route tables, a VPN session, or attempt replacement under Android service concurrency.

### Branch state and remaining acceptance criteria

- Branch `audit/auto-mode-strict-audit`: **800 ahead / 0 behind** `main`; current head `0d16c96e95fe0039d3d34386e580015a6677558e`. `main` remains unchanged.
- The exact-attempt identity predicate and its four JVM regression cases are now green on current head. This closes the narrow pure identity-predicate test gap; it does **not** constitute a full controller watcher race test.
- `AndroidProbeRouteInspector` is deliberately fail-closed on API <30, unknown owner UID, unknown Network classification, zero/multiple owned VPNs, and unreadable LinkProperties. This avoids false attribution but may yield repeated `NOT_APPLICABLE` on devices/OEMs that do not expose owner UID reliably.
- Remaining release blockers are still: (1) a deterministic Controller-level test where watcher A is pinned, attempt B replaces it with the same protocol, and A cannot report loss/recovery against B; (2) physical verification of owner UID and include/exclude route enumeration on the Redmi Note 10 Android 13 target; (3) physical Auto Connect runs covering route-ineligible neutrality and subsequent real tunnel-loss detection.
- Physical validation must use the VPNGate server database and Auto Connect; select the target protocol in Auto Connect priority before each protocol-specific run. No physical result is claimed in this report.

**Disposition: NOT ACCEPTED for production rollout.** Current-head CI and the narrowly scoped emulator dispatch tests are green, but the Android framework and physical tunnel acceptance criteria remain open.

## 2026-12-22 — current-head CI green after quarantine test stabilization

### Verified build and JVM test results

- Commit: `9cd061d476b2c32b8e658532442a2b6dfaabd3ac`.
- Android CI run `50976433143` completed **success** (job `157373918603`).
- Inspected the completed job steps: Hev 2.20.0 native validation, OpenSSL header build, Unit tests, Routing/SoftEther/SSTP unit tests, app instrumentation compilation, SoftEther instrumentation compilation, Pro Debug APK assembly, ARM64 Android 8+ Debug APK build, Pro Release APK assembly/signing, and artifact uploads all completed successfully. Release AAB packaging and GitHub Release publication were skipped by workflow configuration.
- Downloaded and parsed unit-test report artifact `17512993211`: 160 JUnit XML files, **1,859 tests, 0 failures, 0 errors, 1 skipped**.
- Focused results from that artifact:
  - `AutoModeControllerTest`: 166/166 passed.
  - `connectedWatcherRejectsReplacementAttemptWithSameProtocolAndRecovers`: present in JUnit and passed (reported duration 1.006s).
  - `AutoModeQuarantineTest`: 4/4 passed.
  - `AttemptIdentityTest`: 4/4 passed.
  - `OwnedVpnNetworkSelectorTest`: 5/5 passed.
  - `TunnelLivenessProbeTest`: 20/20 passed.
  - `TunnelLivenessWatchdogTest`: 9/9 passed.

### Failure and correction history

- The immediately preceding Android CI run `50974486226` on `650e14f1dad2e1285be98c6798a8de73820cc814` failed in the existing ambiguous-loss quarantine test. The test waited for a transient non-Connected UI state, which could be skipped when Auto-Reconnect published the replacement connection quickly.
- Commit `9cd061d476b2c32b8e658532442a2b6dfaabd3ac` changed the test to wait for the durable ambiguous-loss attribution log rather than polling a transient state.
- The subsequent current-head run `50976433143` passed, and its JUnit artifact confirms all four quarantine tests passed. This stabilizes the test's observation point; it does not alter production loss attribution policy.

### Build artifact availability

- The successful workflow uploaded the ARM64 Android 8+ Release APK artifact `17512319376`, Pro Debug APK artifacts `17513268666` and `17513323410`, SoftEther instrumentation APKs `17513950208`, and unit-test report artifact `17512993211`.
- These are CI artifacts, not a physical-device acceptance report.

### Branch and disposition

- Branch `audit/auto-mode-strict-audit`: **805 ahead / 0 behind** `main`; head remains `9cd061d476b2c32b8e658532442a2b6dfaabd3ac`. `main` was not modified.
- The current-head Android CI build and JVM test gate are green, including the deterministic same-protocol watcher replacement regression and route/watchdog unit suites.
- The separate Auto Mode Android Instrumentation workflow has not run on this head. Its most recent successful run remains limited to two MainLooper dispatch tests and does not exercise VPN ownership or route inspection.
- No Redmi Note 10 Android 13 evidence has been collected in this run. In particular, API 30+ `NetworkCapabilities.ownerUid` visibility, OEM behavior, actual `LinkProperties.routes` include/exclude representation, and route-ineligible-to-eligible transitions remain unverified on-device.
- Physical Auto Connect acceptance must use the VPNGate server database and test the selected protocol through Auto Connect priority; include split-routing/bypass, repeated `NOT_APPLICABLE` neutrality, and subsequent real tunnel-loss detection.

**Disposition: JVM/CI gate ACCEPTED; production Auto Mode remains NOT ACCEPTED pending Android instrumentation expansion and physical Redmi Note 10 validation.**

### Android instrumentation compile failure and correction (2026-12-22)

- Instrumentation run `50979770865` on `4eeaa7390228a128446babb1b368fac42f30c9c1` failed before executing tests: `NetworkCapabilities.Builder` is not available in the compile SDK surface used by this project (`Unresolved reference 'Builder'`).
- This was a test-fixture compilation error, not a production Route Inspector failure. No instrumentation assertion ran in that attempt.
- Reworked the owner-UID test to obtain `NetworkCapabilities` from the emulator's real `ConnectivityManager.activeNetwork`; it now checks reflective access to `getOwnerUid()` against the framework-provided object and permits a legitimate non-VPN owner value of `-1`.
- The follow-up instrumentation run is required before this API compatibility check can be considered passed.

### Android instrumentation green on API 30 emulator (2026-12-22)

- Commit under test: `aaf97f5b298a851b9aebe787b12d89927922ae4c`.
- Auto Mode Android Instrumentation run `50982909843` completed successfully; job `157395034697`.
- Downloaded and inspected artifact `17515393489` (`auto-mode-android-instrumentation-results`), including the JUnit XML, test-result.textproto, and instrumentation test log.
- Exact result: **4 tests, 0 failures, 0 errors, 0 skipped** on emulator `emulator-5554 - 11`:
  - `AndroidProbeRouteInspectorInstrumentedTest.ownerUidReaderCanAccessPublicFrameworkApiOnApi30Plus` — passed.
  - `AndroidProbeRouteInspectorInstrumentedTest.routeInspectorDoesNotInventTargetsWithoutAnAppOwnedVpn` — passed.
  - `AutoModeMainLooperDispatchTest.teardownDispatchRunsAfterEarlierMainLooperConnectWork` — passed.
  - `AutoModeMainLooperDispatchTest.rejectedMainLooperPostReleasesAdmissionGateWithoutDispatch` — passed.
- Instrumentation task completed with `BUILD SUCCESSFUL`; report artifact contains four test cases and confirms `OK (4 tests)`.
- Android CI run `50982909886` also completed successfully on the same commit. This confirms the compile/unit/build workflow after the instrumentation fixture correction.
- Scope limitation: this emulator run validates public API reflection against a framework-provided active NetworkCapabilities object and verifies fail-closed behavior when no app-owned VPN exists. It does **not** create an app-owned VPN, exercise owner UID matching for a live VPN, validate actual include/exclude route snapshots, or establish physical-device OEM behavior.

**Disposition remains:** CI + JVM + API30 no-owned-VPN instrumentation gates ACCEPTED; full Auto Mode production acceptance remains pending a live VPN route instrumentation scenario and Redmi Note 10 Android 13 physical validation.

### Live app-owned VPN route-inspection instrumentation added (2026-12-22)

- Added a debug-only `AutoModeRouteTestVpnService`; it is not present in release source sets. It establishes a TUN with only two narrow IPv4 routes (`1.1.1.0/24` and `8.8.8.0/24`) and does not install a default route or forward traffic.
- Added an instrumentation scenario that obtains user VPN consent through the system dialog, starts the fixture, repeatedly reads the actual app-owned VPN Network and its `LinkProperties.routes`, and requires the inspector to admit exactly the two configured probe targets among the TCP target list.
- The test stops the fixture in `finally`; it does not intentionally disrupt the emulator's default internet route.
- This extends coverage beyond the prior no-owned-VPN case to exercise real framework owner attribution and a live VPN route snapshot. It still does not test API 33+ `excludeRoute`/RTN_THROW behavior, physical OEM variations, packet forwarding, or end-to-end Auto Mode connection/recovery.
- This test and debug-only fixture are newly authored and **not yet CI-validated**. Treat the result as pending until the subsequent Android CI and instrumentation runs complete.

### Live-VPN instrumentation consent failure and test-harness correction (2026-12-22)

- Instrumentation run `50988747222` on `20f0106a41ce5c475c98be16176544c325d62d4d` compiled and started all five tests. Four tests passed; the new live-VPN route test failed before starting the fixture because the test's AccessibilityNodeInfo label matcher did not approve the system VPN consent dialog (`VPN consent dialog was not approved by instrumentation`).
- This is a test-harness consent automation failure, not a production route-inspector assertion and not evidence that live VPN owner/route logic passed.
- Replaced localized UI-label matching with a CI-emulator-only grant of the test target package's `ACTIVATE_VPN` AppOp through UiAutomation's shell command, then explicitly asserts that `VpnService.prepare(context)` returns null before starting the fixture.
- The new grant path remains unvalidated until the next instrumentation run. The debug-only VPN fixture remains isolated from Release source sets.
- Android CI run `50988747235` on the same source commit completed successfully; this confirms compilation and APK build, but it does not validate the failed instrumentation scenario.

### Instrumentation teardown race hardened (2026-12-22)

- Instrumentation run `50990795701` on `56b785380d513db9c57ac90203cec4c8e5024879` completed with Android CI success but Instrumentation failure: `routeInspectorDoesNotInventTargetsWithoutAnAppOwnedVpn` observed an app-owned route snapshot instead of `null`.
- The failure does not establish a production selector defect. The same instrumentation class starts a debug VPN service, while `stopService()` and ConnectivityManager's removal of its VPN Network are asynchronous. Test execution order is not guaranteed. The exact ordering/race is a plausible explanation, not yet proven from the available failure output.
- Added a shared teardown barrier that stops the debug fixture and waits for both service destruction and disappearance of the app-owned VPN Network from the route inspector before the no-VPN assertion or the next test can proceed.
- The live-VPN test now uses the same barrier in `finally`. This is test isolation hardening; it does not weaken the production route-inspector assertion.
- The updated Instrumentation test remains unvalidated pending a new emulator run.

### VPN fixture explicit shutdown action (2026-12-22)

- Instrumentation run `50994139558` reached the live fixture and then failed in teardown: `debug VPN fixture must be destroyed`. The following no-VPN test consequently failed for the same leaked fixture state. Android CI run `50994139629` passed.
- The prior barrier exposed that calling `Context.stopService()` alone did not reliably drive the test service's destruction path within the test window; the fixture's static established flag remained true. The earlier hypothesis of only a ConnectivityManager propagation delay was insufficient.
- Added an explicit debug-fixture stop action. The service now closes its TUN file descriptor, clears its established state, and calls `stopSelf(startId)` on that action. The instrumentation teardown sends this action before waiting for both service-state and route-inspector disappearance.
- This directly closes the VPN interface rather than weakening the test or resetting a static flag from the test process. Awaiting CI/instrumentation to validate.

### Live VPN route test strengthened to prove exclusion (2026-12-22)

- Instrumentation run `50997110268` on `3c486776eeb2cb8c33c78e401243c28cd9611fa4` passed all five tests (3 `AndroidProbeRouteInspectorInstrumentedTest`, 2 `AutoModeMainLooperDispatchTest`; zero failures/errors/skips). The result XML was downloaded and inspected, not inferred from the workflow's green status.
- The live test established a debug VPN with only `1.1.1.0/24` and `8.8.8.0/24` routes. It confirmed the app-owned VPN was discoverable and the two covered TCP destinations were returned.
- Review of the actual test source showed its previous assertions were positive-only: they proved the two expected destinations were present but did not prove that uncovered defaults (`9.9.9.9`, `1.0.0.1`) were excluded. The test therefore did not yet justify its "only targets" name.
- Strengthened the live test to assert exact TCP and UDP destination sets, both exactly `{1.1.1.1, 8.8.8.8}`. This verifies that uncovered default destinations are filtered for both transports, rather than merely verifying two positive matches.
- Android CI run `50997110113` also completed successfully on the same source commit. The strengthened assertions are a new change and require a fresh Instrumentation run.
- Scope limit: this fixture inspects Android's installed LinkProperties routes and owner UID; it intentionally does not forward packets or prove end-to-end traffic through a real VPN server. Workflow emulator is API 30; API 33+ excludeRoute behavior and physical-device OEM behavior remain unvalidated.

### Android 13+ live excludeRoute instrumentation (2026-12-22)

- Android SDK reference confirms `VpnService.Builder.excludeRoute(IpPrefix)` was added in API 33 and that longest-prefix match decides between overlapping routes: https://developer.android.com/reference/android/net/VpnService.Builder#excludeRoute(android.net.IpPrefix)
- AOSP implements this API by adding the prefix with `RouteInfo.RTN_THROW`; Android Connectivity CTS documents excluded-route visibility for target SDK 33+ and behavior changes across SDK levels.
- The prior live instrumentation used API 30 and two positive narrow routes. It did not exercise Android 13's `excludeRoute` behavior.
- Updated the instrumentation emulator system image to API 33. The debug VPN fixture now installs a default IPv4 VPN route and a more-specific `1.1.1.0/24` exclusion using `excludeRoute(IpPrefix)`.
- The live test now requires the probe target sets to omit `1.1.1.1` while retaining other targets covered by the default route, for both TCP and UDP. It also inspects the exact app-owned VPN Network's `LinkProperties` and requires an `RTN_THROW` route for `1.1.1.0/24`.
- This is a stronger API 33 route-table test, not a packet-forwarding/end-to-end VPN test. The API 33 run is pending; production-device OEM behavior remains unverified.

### API 33 compile correction (2026-12-22)

- First API 33 CI attempt `51022182926` and Instrumentation `51022182976` both failed at Kotlin compilation, before tests ran.
- Root cause: Android's `IpPrefix` constructor expects an `InetAddress` and prefix length, not a CIDR string. The fixture now constructs the exclusion as `IpPrefix(InetAddress.getByName("1.1.1.0"), 24)`.
- This is a compile-only correction; API 33 runtime behavior remains unverified until both workflows pass.

### Instrumentation trigger coverage correction (2026-12-22)

- The API 33 VPN fixture implementation lives under `app/src/debug/java/vn/unlimit/vpngate/automode/**`, but the workflow push-path filter previously omitted that directory.
- Consequently, a push that changed only the debug VPN fixture would not automatically trigger the Instrumentation workflow. The API 33 correction commit changed the debug fixture and therefore produced Android CI but no new Instrumentation run.
- Added the debug Auto Mode source directory to the workflow path filter. Future changes to the VPN test service now trigger the API 33 Instrumentation workflow.
- The workflow has push and manual-dispatch triggers. The corrected IpPrefix source compiled successfully in Android CI run `51026344405`; API 33 runtime test remains pending this newly-triggered Instrumentation run.

### Instrumentation API-level evidence correction (2026-12-22)

- Instrumentation run `51029722964` reported success and its XML contained 5/5 passing tests, but inspection of the downloaded artifact's `device-info.pb` and `emulator.log` proved the emulator was API 30 (`ro.build.version.sdk=30`, system image `android-30`, AVD `auto-mode-api30`), despite the workflow source requesting an API 33 AVD.
- Therefore that green run does **not** validate `excludeRoute` / `RTN_THROW` on API 33. The earlier API 33 claim is withdrawn; it only validates the pre-33 narrow-route fixture and the two MainLooper tests.
- Added a workflow preflight that records and requires `ro.build.version.sdk == 33` before running instrumentation. Added an explicit instrumentation assertion that fails if the suite is accidentally run below API 33. This prevents another false-green API-level mismatch.
- Android CI run `51029722824` failed before unit tests could start because Maven Central returned HTTP 502 while resolving `okio-bom:3.15.0` and related dependencies. This is an external dependency-resolution failure, not a test assertion result; CI must be rerun.


### API 33 instrumentation verified from artifact (2026-12-22)

- Corrected workflow commit: `1ab10066dd613df9f815249bef09b7f789ba5a3e`.
- Auto Mode Android Instrumentation run `51032989300` completed successfully; job `157561515416`. Its log reports: `Starting 6 tests on emulator-5554 - 13`, `Finished 6 tests`, and `BUILD SUCCESSFUL`.
- Downloaded artifact `17536322149` and inspected the raw XML, `device-info.pb`, and `emulator.log`. Device identity is `emulator-5554 - 13`, Android API `33`, system image `android-33/google_apis/x86_64`, AVD `auto-mode-api33`.
- XML result: 6 tests, 0 failures, 0 errors, 0 skipped. Four route-inspector tests passed, including `api33ExcludedRouteFixtureRunsOnAndroid13` and `liveAppOwnedVpnPublishesOnlyTargetsCoveredByItsInstalledRoutes`; two MainLooper dispatch tests passed.
- The live route test's exact expected TCP and UDP host sets were `{8.8.8.8, 9.9.9.9, 1.0.0.1}`. It also inspected the uniquely app-owned VPN Network and asserted that LinkProperties contains `RTN_THROW` for `1.1.1.0/24`. This verifies Android 13 route-table exposure and the route-inspector filtering behavior against the installed include/exclude routes.
- Android CI run `51032989288` on the same commit completed successfully. The earlier Maven Central HTTP 502 did not recur.
- Scope remains limited: the debug fixture intentionally does not forward packets. This is not proof of packet delivery or end-to-end VPN operation, not a physical Redmi Note 10 result, and not full Auto Mode recovery validation. API 33 emulator route semantics are now validated; OEM/device behavior remains open.

### Custom DNS regression guard (2026-12-22)

- Added one pure `VpnDnsConfig` policy shared by manual and Status-screen SoftEther/OpenVPN preparation and Auto Mode's OpenVPN/SoftEther preparation.
- Custom DNS OFF always resolves to Quad9 even when old custom values remain stored. Custom DNS ON preserves the user-supplied primary and secondary addresses; missing/blank entries independently fall back to the corresponding Quad9 address, preventing an empty DNS server from being installed.
- Added direct JVM tests for enabled, disabled, and partial/malformed preference states.
- Added source-wiring regression assertions for Auto Mode SoftEther `ConnectionConfig`, Auto Mode OpenVPN profile override, manual OpenVPN, Settings persistence into SSTP preferences, and SSTP `IPTerminal` consumption of both DNS entries.
- SSTP's service path remains preference-driven: Settings writes `DNS_DO_USE_CUSTOM_SERVER`, `DNS_CUSTOM_ADDRESS`, and `DNS_CUSTOM_ADDRESS_SECONDARY`; SSTP `IPTerminal` reads both and calls `VpnService.Builder.addDnsServer`. Blank/missing custom entries independently fall back to Quad9 rather than passing an empty resolver to Android.
- These are code/unit regression checks, not yet proof of the DNS servers actually selected by a live Android VPN. Runtime validation should inspect the established VPN's `LinkProperties.dnsServers` for each engine and after Auto Mode recovery.


- Follow-up edge-case fix: the Settings UI permits an empty DNS field, while SSTP previously passed an empty primary string directly to `VpnService.Builder.addDnsServer`. SSTP now applies independent Quad9 fallbacks to blank primary/secondary entries; the DNS regression test guards both branches.


### Custom DNS regression CI evidence (2026-12-22)

- Android CI run `51062219930` completed successfully on code commit `0f72cfdb12ee459ae1bc495c18ba1c07ee9684e4`.
- The run executed `:app:testProDebugUnitTest`, routingCore/SSTP/SoftEther unit tests, Android instrumentation compilation, and Pro APK assembly/signing.
- Downloaded and inspected the uploaded JUnit report artifact (`unit-test-reports`): 160 XML suites, 1,866 tests, 0 failures, 0 errors, 1 skipped.
- `vn.unlimit.vpngate.utils.CustomDnsDefaultTest`: 8 tests, 0 failures, 0 errors, 0 skipped. The eight cases cover shared resolver defaults and custom values, partial blank fallback, Auto Mode OpenVPN/SoftEther wiring, manual OpenVPN/SoftEther wiring, Status screen wiring, and SSTP settings-to-builder wiring.
- This validates JVM resolver logic and source wiring, not the actual DNS servers published by an established VPN on a physical Android device. The remaining acceptance check is to compare configured custom addresses against the active VPN `LinkProperties.dnsServers` for OpenVPN, SoftEther, and SSTP, including after Auto Mode recovery.


### External/manual tunnel disconnect regression (2026-12-22)

- Device report: the Auto Mode hero button intermittently appeared ineffective while the VPN notification's Disconnect action still tore down the tunnel.
- Root cause found in code: the combined Auto Mode display correctly surfaced a tracker-owned external tunnel and routed the tap to `disconnectExternalTunnel()`, but that method called `AutoModeEngine.stopAndDisconnect()`. The controller's `AndroidConnectionAdapter.requestDisconnect()` only snapshots its in-memory `currentProtocol` and owner-token fields. For manual or process-restored sessions those fields can be empty, so the adapter returns without dispatching a service command. Notification disconnect works because the notification itself carries the persisted service owner token.
- Fix: the controller still performs its normal session/recovery invalidation first. If `AndroidConnectionAdapter.requestDisconnect()` has no in-memory attempt snapshot, it now calls `ExternalTunnelDisconnect`, which resolves the owning service from the exact protocol label in `GlobalVpnTracker`, reads that service's persisted owner token, and dispatches only that service's existing disconnect action with its expected-owner-token extra. The service validates the token again on receipt. Auto Mode-owned sessions with an in-memory snapshot continue through the original attempt-pinned teardown path. No unscoped `stopService`, no broadcast to every engine, and unknown protocols fail closed.
- Added JVM regression tests for tracker-label mapping, unknown protocol rejection, exact service/owner-token wiring, the adapter's no-snapshot fallback, and preservation of controller cleanup before dispatch.
- Validation status at commit time: pending CI. Physical-device confirmation is still required for a manual session and a process-restored session for each supported service family.


- Safety refinement: the adapter records whether an Auto Mode attempt was still active before invalidating its key. The external-service fallback is refused when an attempt was actively preparing but had not yet published a protocol snapshot; this prevents a stop racing a manual connection from accidentally disconnecting that unrelated tunnel. The no-snapshot fallback is also guarded by the existing teardown-dispatch admission flag.


### CI failure diagnosis and test-contract correction (2026-12-22)

- Android CI run `51126611517` on `db4b219695a229374cf5ede73d45bdcdca52aa70` completed with failure in `AutoModeDisconnectSnapshotTest.adapterSerializesConnectLaunchAndDisconnectIdentitySnapshots`; 1,871 tests completed, 1 failed, 1 skipped.
- The failing assertion at test line 193 required the literal source shape `val snapshot = synchronized(attemptIdentityLock)`. The implementation had correctly evolved to atomically capture a pair as `val captured = synchronized(attemptIdentityLock)`, then split `captured.first` (whether an Auto Mode attempt was active) and `captured.second` (the teardown snapshot). The test's old local-variable-name assertion was stale; this was not a production compile/runtime failure.
- Updated the source-contract assertion to verify the actual pair capture and both projections, while retaining ordering checks that invalidation and owner snapshot occur inside the same synchronized block.
- Android Instrumentation run `51126611559` on the same commit completed successfully. This validates the instrumented package's route-inspector/main-looper tests, but does not replace the JVM suite or physical-device validation.
- Follow-up Android CI for the test-only correction is required; no overall PASS is claimed until it completes.
