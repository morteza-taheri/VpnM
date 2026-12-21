# Auto Mode reconnect-budget loop fix

Date: 2026-12-21  
Branch: `audit/auto-mode-strict-audit`

## Operator report

Auto Mode successfully established a tunnel, detected that the selected server was unhealthy after roughly ten seconds, disconnected, and reconnected to the same server. The sequence repeated despite Settings > Reconnect Attempts per Protocol being set to its default value of 2.

## Source finding

The per-server/protocol reconnect counter already existed:

- Key: server identity + protocol ID.
- Increment point: immediately before an actual dial in an `AUTO_RECONNECT` run.
- Limit: read live from `DataUtil.getAutoMaxAttemptsPerServer()`; default is 2.
- Successful reconnects intentionally do not clear the counter.
- A spent protocol is filtered from that server's supported protocol list, while other protocols and other servers remain eligible.

The loop was caused by the all-exhausted preflight in `AutoModeController.runAutoMode()`. When every available server/protocol pair had consumed its allowance, it cleared `attemptsPerProtocol` and deliberately began a fresh cycle. That re-admitted the exact same unstable server/protocol pair, so the configured limit was not a session-wide hard bound.

## Fix

Commit: `965cb300a54acf1a3b8803a9db0bb04583a27ddc`

- Do not clear reconnect counters when all server/protocol allowances are exhausted.
- If at least one pair still has allowance, continue normally; exhausted pairs stay filtered and Auto Mode can move to another protocol or server.
- If no pair remains, publish `ERROR_RECONNECT_LIMIT`, release the run job, and stop instead of starting an unbounded fresh cycle.
- The Auto Mode screen now renders the existing localized `error_reconnect_limit` message rather than a generic error.

## Regression test

Commit: `995020888e244c7b0fec1debc4ee210addbe3723`

Added `defaultTwoReconnectsDoNotRestartAnExhaustedSingleServerCycle` to `AutoModeReconnectTest`:

1. One server and one protocol.
2. Initial connection succeeds.
3. Two reconnect dials are allowed by the production default (2).
4. On the next unexpected loss, Auto Mode must enter `ERROR_RECONNECT_LIMIT`.
5. A further observation window verifies no fourth dial is started.

The test preserves the intended semantics: the initial dial is not a reconnect; the configured value 2 allows at most two subsequent reconnect dials for that server/protocol pair during the active Auto Mode session.

## Validation boundary

The source and regression test are committed. CI for the resulting head is required before calling the source fix build-verified. Physical validation remains required to confirm that the reported device loop is gone. Do not merge to `main` without explicit authorization.

## Live Settings verification

Production wiring in `AutoModeEngine.ensure()` passes:

```kotlin
maxAttemptsPerServer = { du.getAutoMaxAttemptsPerServer() }
```

This is a provider, not a value captured when the singleton controller is created. The controller consults it during reconnect decisions and candidate filtering. Therefore the persisted Settings value—not a hard-coded assumption of 2—controls the allowance. The Settings default of 2 is only the initial preference value.

Commit: `4814780979049abfbc93d75447ecc633d186f56a`

Added `reconnectAllowanceIsReadLiveAndHonorsUpdatedThree`:
- Start an existing controller with the stored-value provider returning 1.
- Allow one reconnect.
- Change the provider to return 3 without rebuilding the controller.
- Verify two further reconnects are admitted, then the next loss terminates with `ERROR_RECONNECT_LIMIT`.
- Verify exactly four total dials (one initial + three reconnects).

This supplements the existing default-2 regression and configured-1 protocol-isolation tests. It specifically guards against freezing the preference at controller construction.

## Compile-time enforcement: no hard-coded controller fallback

Commit: `f68e82b248e69fea959da69d9a8bf648975b866b`

The `AutoModeController.maxAttemptsPerServer` provider is now a required constructor argument rather than defaulting to `{ 2 }`. This makes a missing settings integration a compile-time error instead of silently using the fresh-install default. Production remains wired to `{ du.getAutoMaxAttemptsPerServer() }`; the value 2 exists only as the persisted preference's initial default.

## Per-protocol timeout and premature stop audit (2026-12-21)

### Settings contract verified

The Settings controls are two independent values:

- **Connection timeout** (SETTING_AUTO_MODE_TIMEOUT_SECONDS): DataUtil.getAutoModeTimeoutSeconds() reads the persisted preference on every provider call and clamps it to 5–30 seconds (fresh-install default 8 s).
- **Reconnect Attempts per Protocol** (SETTING_AUTO_MAX_ATTEMPTS_PER_SERVER): controls the number of additional reconnect dials for each exact server/protocol pair after an unexpected tunnel loss. It is not a timeout value.

Production wiring in AutoModeEngine.ensure() is live:

    attemptTimeoutMsProvider = { du.getAutoModeTimeoutSeconds().toLong() * 1000 }
    maxAttemptsPerServer = { du.getAutoMaxAttemptsPerServer() }

In AutoModeController.runAutoMode(), the timeout provider is read again inside the for (protocol in protocolOrder) loop. Each protocol gets a new deadline beginning at its own dial boundary; the next protocol does not inherit the previous protocol's remaining time. The native-slot retry, if applicable, shares that protocol's original deadline and does not get a second full budget.

### Root cause of the observed premature stop

A separate server-level timeout quarantine was independent of both Settings values:

- WedgeTracker.EXCLUSION_THRESHOLD was hard-coded to 2.
- The production tracker was process-wide.
- Two timed-out runs could therefore blacklist the same server for the rest of the app process, even after the user explicitly pressed Auto Connect to start a fresh session.
- If the filtered catalogue contained only that server (or all remaining servers had likewise been excluded), the next run ended with ERROR_NO_SERVER. This could look like the timeout/reconnect setting had stopped Auto Connect after two attempts, even though it was a different process-lifetime exclusion.

### Fix

Commits: 18cdaa9f575e635900961b5c8ea0b5facd834199, fa46870ba60505b4ec5c2c25c376ea6d6257fefe

- A fresh explicit user start now clears the wedge ledger alongside the reconnect counters.
- Internal Auto-Reconnect/recovery runs do not call this reset, so exclusions remain effective within the active Auto Mode session and cannot create a reconnect loop.
- A verified tunnel still clears the corresponding server's wedge record through the existing success path.
- This does not change the configured reconnect cap: when all server/protocol reconnect budgets in the active session are exhausted, Auto Mode still stops rather than silently starting an unbounded fresh cycle.

### Regression coverage

Commits: bea1b35f8a387f8c61e5f706d7be7e52bc080df0, f019872f69c98aac46e910e776c015d7f8164463, b5f878be3d64f1ee993889b55e66a1cf8379330a, b512a66b31f80725722e87c3637211f14f7d502a

- eachProtocolGetsItsOwnFreshTimeoutBudgetAndWalkContinuesToNextServer: scripts two different timeout values for UDP and TCP on the same server, asserts each receives its own full per-protocol budget, and verifies the next server is attempted after both fail.
- freshUserStartClearsOldTimeoutExclusions: verifies that a second explicit user start can dial a server again after a prior timeout; only the new session's strike remains.
- defaultTwoReconnectsOnOneServerMoveToTheNextServer: with the shipped default of 2 and two candidates, verifies the first server receives only its initial dial plus two reconnects, then the second server is dialled rather than the whole run terminating.

### Validation status

The source changes and regression tests are committed to audit/auto-mode-strict-audit. CI must compile and run these tests before the fix is considered build-verified. Physical testing is still required; no device result is inferred from these source changes. main remains untouched.

## CI follow-up — 2026-12-21

- Android CI run #3649 (head `033367795fb7e3da1bf3c32ec2d10da8e07f9466`) failed at `:app:compileProDebugUnitTestKotlin` before executing JVM tests.
- The compiler reported an unresolved test-helper call `c.awaitConnected()` in `AutoModeControllerTest.eachProtocolGetsItsOwnFreshTimeoutBudgetAndWalkContinuesToNextServer` (line 2939). The test class exposes `awaitConnectedRun()`; the production Auto Mode code was not implicated by this compile error.
- Corrected only that test call to the existing helper in commit `4148459e8a942eedfbefba1576048feba8d0e323`. This is a test compilation repair, not a change to retry/timeout production behavior.
- Required follow-up: rerun Android CI on the corrected head and inspect all unit-test outcomes. Do not treat the earlier Instrumentation success as a substitute for JVM unit tests or APK build. Physical acceptance remains pending.


## CI follow-up — reconnect rotation assertion race (2026-12-21)

- Android CI run #3653 (run ID `50774590355`) compiled the JVM tests and executed 1,815 tests: 1 failed, 1 skipped. The sole failure was `AutoModeReconnectTest.defaultTwoReconnectsOnOneServerMoveToTheNextServer`.
- The uploaded `unit-test-reports` artifact (artifact ID `17427490624`) confirms the failure was the final assertion that expected the controller state to already be `Connecting` or `Connected` immediately after observing beta's dial.
- This was a test synchronization defect: `FakeAdapter.connect()` increments the dial counter before the controller necessarily publishes the settled `Connected` state. The test had already observed beta's dial and verified alpha received exactly three dials (initial + two reconnects); it then sampled a transient state too early.
- Corrected the test to await the existing `controller.awaitConnected()` helper after observing beta's dial. This waits for the controller to settle and also verifies that the beta attempt actually completes successfully; no production retry logic was changed.
- Test-only commit: `269a7e80ec396fd5899c8235590b7be71ba8744c`.
- Required follow-up: rerun Android CI against this test synchronization fix. The #3653 run did not reach instrumentation compilation or APK assembly, so no installable artifact is available from that run. `main` remains untouched.


## CI follow-up — JUnit test method return type (2026-12-21)

- Android CI run #3665 (run ID `50777647492`) compiled production and test Kotlin sources and executed 1,797 tests, but the suite failed during JUnit class initialization.
- The uploaded XML report (artifact ID `17427793353`) gives the exact validation error: `Method defaultTwoReconnectsOnOneServerMoveToTheNextServer() should be void`.
- Root cause: after the prior synchronization change, the expression-bodied Kotlin test inferred the return type of `runBlocking` from its final expression. That inferred a non-`Unit` JVM return type, which JUnit 4 rejects for `@Test` methods.
- Corrected the test signature to explicitly declare `: Unit`, preserving the wait-for-connected synchronization while ensuring the JVM method returns void.
- Test-only commit: `ed579f67566d45cbce0bcc14702dd4d9a6cb9a63`.
- Required follow-up: rerun Android CI. No production behavior changed; run #3665 did not reach downstream routing/SoftEther/SSTP tests, instrumentation compilation, or APK assembly. `main` remains untouched.

## CI follow-up — run #3670 exposed an unresolved reconnect regression (2026-12-21)

- Android CI run #3670 (run ID `50781211932`, head `ed579f67566d45cbce0bcc14702dd4d9a6cb9a63`) compiled the JVM suite but failed its sole reconnect regression: `AutoModeReconnectTest.defaultTwoReconnectsOnOneServerMoveToTheNextServer`.
- The uploaded `unit-test-reports` artifact (artifact ID `17429926467`) reports that the controller ended in `Error(message=ERROR_RECONNECT_LIMIT)` while the test was waiting for `Connected`. All downstream Routing/SoftEther/SSTP tests, instrumentation compilation, and APK assembly were skipped.
- This is NOT classified as a harmless assertion race: the observed terminal state is a real controller terminal and the test's intended invariant is that beta must be attempted after alpha/UDP consumes its allowance. The exact execution trace was not included in the XML report.
- The test helper now includes the attempted dial list and the last 80 controller log messages in its timeout exception, so the next CI report will expose the controller's decision path rather than only its final state.
- Diagnostic-only test commit: `c3d67f1d3b29304985f0b9af2eea58751d60e9da`. No production logic was changed by this diagnostic commit.
- Required follow-up: rerun Android CI, inspect the enriched failure if it persists, then fix the production cause (or correct the test fixture only if the trace proves the fixture is invalid). Do not claim the reconnect rotation fix is validated. No APK is available from #3670. `main` remains untouched.


## CI follow-up — reconnect regression fixture conflated with rapid-drop quarantine (2026-12-21)

- Android CI run #3675 (run ID `50784177718`, head `c3d67f1d3b29304985f0b9af2eea58751d60e9da`) compiled successfully and executed 1,815 JVM tests: 1 failed, 1 skipped. The sole failure remained `AutoModeReconnectTest.defaultTwoReconnectsOnOneServerMoveToTheNextServer`; no APK was assembled.
- The enriched XML trace identifies the interaction: the test simulates every tunnel loss immediately after `Connected`, so uptime is effectively 0 ms. Production `ServerQuarantine` counts two consecutive drops inside its 60-second rapid-drop window and quarantines the exact server/protocol pair for five minutes. The controller therefore correctly skips alpha after its second rapid drop and moves to beta before alpha has consumed the two reconnect dials this test intends to exercise.
- This is a test-fixture isolation defect, not evidence that the production reconnect allowance is being bypassed. The trace shows quarantine explicitly: `alpha/SOFTETHER_UDP dropped after 0s; protocol quarantined for 300s`, followed by `Quarantine: skipping 1 unstable server(s) this run`. The test's expected invariant is specifically the reconnect allowance; rapid-drop quarantine already has its own dedicated tests.
- Corrected the regression fixture to inject `ServerQuarantine(stableUptimeMs = 0L)`, which treats even an immediate simulated loss as stable for this isolated test and prevents quarantine from masking the reconnect-budget behavior. The production default quarantine policy is unchanged. The controller test helper now accepts an optional quarantine instance; all other tests retain the default policy.
- This correction is pending CI validation. It does not yet establish a production reconnect fix or physical acceptance. No APK is available from #3675. `main` remains untouched.
