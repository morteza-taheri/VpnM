# SSTP module review — cleanup exception safety

Date: 2026-12-24

## Finding SSTP-01 — cleanup coroutine can skip terminal closure after an earlier exception

Severity: High (failure-path correctness; runtime incidence not yet established)

Reviewed integration revision:
`audit/auto-mode-strict-audit` at `bd27d90e0a3eb2fa6999ed03ec1ba8ab6daffc72`

File:
`sstpClient/src/main/java/kittoku/osc/control/Controller.kt`

Relevant implementation: `Controller.kill()`, approximately lines 340–388.

### Evidence

The cleanup coroutine performs these operations sequentially:

1. `observer?.close()`
2. `jobMain?.cancel()`
3. `cancelClients()`
4. caller-provided `cleanup?.invoke()`
5. `closeTerminals()`
6. reconnect scheduling or `bridge.service.closeIfCurrent(generation)`

The completion handler only clears `destructionJob` and unlocks `mutex`. It does not guarantee that steps 4–6 run if an earlier operation throws.

The service disconnect path in `SstpVpnService.kt` treats a non-null teardown job that completes exceptionally/cancelled as failed, sets `sessionTeardownFailed = true`, and deliberately retains the owner token (around lines 509–535). This is fail-closed for cross-engine safety, but it means an exception before terminal closure can leave the service unable to prove teardown and prevent the next Auto Mode attempt.

### Why this matters

This is a concrete exception-safety gap, not proof that normal disconnects always fail. Any throwing close/callback in the sequence can short-circuit the remaining cleanup. In particular, terminal closure and generation-fenced service retirement are not in a `finally` or independently guarded cleanup path.

### Required specialist-branch work

1. On `audit/sstp-module-wiring`, make cleanup exception-safe: independently attempt cancellation/closure of every client and terminal even if an earlier close/callback fails.
2. Preserve the original failure and aggregate/log secondary cleanup failures; do not silently convert partial teardown into success.
3. Do not publish teardown completion or clear the owner unless the resource-release contract is actually satisfied. If terminal release cannot be confirmed, retain ownership and expose a diagnosable failure.
4. Add deterministic tests with injected exceptions at each boundary (observer close, client cancellation/close, caller cleanup callback, terminal close), verifying later cleanup still runs and owner/completion semantics remain fail-closed.
5. Add a regression test for repeated Disconnect and a subsequent fresh Connect after both successful and failed cleanup.
6. Run SSTP unit tests, instrumentation where available, and physical Android validation before integration.

No SSTP implementation code was changed by this review note.

## Integration disposition

This finding belongs to the SSTP module, not Auto Mode orchestration. Keep it on the SSTP specialist branch and record the fixing commit and CI evidence before accepting the affected SSTP changes into the integration plan.
