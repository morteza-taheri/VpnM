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
