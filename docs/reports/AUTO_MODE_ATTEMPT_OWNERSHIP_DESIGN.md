# Auto Mode Attempt Ownership — Design Notes

**Status:** investigation/design checkpoint; implementation not yet accepted  
**Branch:** `audit/auto-mode-strict-audit`  
**Scope:** Auto Mode attempt lifecycle only. Manual disconnect and user stop remain global operations.

## Confirmed current behavior

The controller has three independent dial paths:

1. Known-good fast path: arm, connect, await.
2. Normal per-protocol attempt: arm, connect, await.
3. Native-slot recovery retry: arm, connect, await again within the original protocol deadline.

All three currently call the unkeyed `ConnectionAdapter` methods. The interface's existing default methods preserve test-double compatibility, but no attempt identity is passed through the arm/connect/wait boundary.

In `AndroidConnectionAdapter.connect()`, preparation happens before the final Main-thread launch section. Preparation includes protocol-specific DNS resolution, Room/settings reads, split-routing snapshots, OpenVPN profile parsing and temporary profile persistence. Only the final service-launch section is synchronized on `attemptIdentityLock`. Consequently, a stale connect coroutine can finish preparation after a newer attempt has been selected unless the attempt is revalidated immediately before launch.

The adapter currently tracks service ownership with protocol-specific service owner tokens:
- `softEtherSessionOwnerToken`
- `sstpSessionOwnerToken`
- `openVpnSessionOwnerToken`

It separately tracks the watcher with `armedAttemptId` (the ID returned by `TunnelStateWatcher.beginAttempt`). These are different identity domains and must not be conflated.

The adapter's `lastMissingConfig` is a shared volatile Boolean. `connectOpenVpn()` can set it after preparation, while `armTunnelWatch()` clears it and `awaitArmedOutcome()` reads it. Overlapping preparations can therefore allow an old attempt's verdict to contaminate a newer attempt.

## Required identity model

Use a controller-generated, monotonically increasing attempt key that is independent of `runEpoch`, `runSequence`, and history tokens. Allocate a fresh key for every actual dial, including the native-slot retry.

Maintain three separate ownership fields in the real adapter:

| Identity | Owns | Must not be used as |
|---|---|---|
| `activeAttemptKey` | Permission to proceed through preparation and start a dial | Proof that a service is already owned |
| `armedAttemptKey` | Watcher and the result waiter for one dial | Service/session ownership |
| `engineAttemptKey` | The service session launched by one dial | Permission for a newer attempt to start |

The key is a correlation identity; existing per-service owner tokens remain the authoritative service-level guard.

## Required operation semantics

### `connectForAttempt(candidate, protocol, key)`

- Reject before preparation if `activeAttemptKey != key`.
- After all preparation, re-check under `attemptIdentityLock` immediately before dispatching the service start.
- A stale attempt must not launch after a newer attempt has become active.
- Associate `engineAttemptKey` with the key only when the corresponding engine launch is actually admitted. A native-slot refusal or missing OpenVPN profile must not be represented as an established engine owner.

### `armTunnelWatchForAttempt(protocol, key)`

- Publish active ownership and arm the watcher as one serialized transition.
- Record `armedAttemptKey = key` alongside the Watcher's own `armedAttemptId`.
- Never allow stale cleanup for key A to end the watcher owned by key B.

### `awaitArmedOutcomeForAttempt(protocol, timeoutMs, key)`

- Snapshot only the waiter whose `armedAttemptKey` equals key.
- Capture missing-config, terminal-failure, native-busy and tunnel-up verdicts for that same key.
- Network-loss and timeout cleanup may disarm only the watcher for that key.
- A late result for A must not mutate B's verdict or waiter.

### `disconnectAttempt(key)`

- Disarm the watcher only if `armedAttemptKey == key`.
- Tear down the engine only if `engineAttemptKey == key`, while retaining the existing service owner-token validation at dispatch and receipt.
- Invalidate `activeAttemptKey` only if it still equals key.
- Do not reject cleanup of engine A merely because active preparation has advanced to B: if B has not launched, A may still own the engine.
- If B has already replaced A's engine, cleanup for A must be a no-op.

The existing parameterless `disconnect()`, `requestDisconnect()`, and explicit user-stop paths remain global. They must invalidate in-flight preparation and freeze the current service-owner snapshot before dispatch.

## Locking constraints

- If both locks are needed, acquire `attemptIdentityLock` before the adapter monitor (`synchronized(this)`).
- A wait path that holds only the adapter monitor must never subsequently acquire `attemptIdentityLock`.
- Do not hold either monitor across suspension.
- Preserve the existing owner-token checks inside the VPN services; adapter-side snapshots alone cannot prevent a delayed intent from retargeting a replacement service.

## Required deterministic A/B tests

1. A is preparing; B becomes active; A reaches the launch boundary — A must not launch.
2. A cleanup runs after B arms — B's watcher must remain armed.
3. B is active but has not launched — cleanup for engine A must still be able to stop A.
4. B has replaced A's engine — cleanup for A must not stop B.
5. A reports missing configuration late — B's missing-config verdict must remain unchanged.
6. A's waiter ends after B starts — A's completion and cleanup must not alter B.
7. Global user stop invalidates both active preparation and the currently owned engine.

## Explicit non-goals / safeguards

- Do not convert a global user stop into an attempt-scoped disconnect.
- Do not use history tokens or run epochs as attempt ownership.
- Do not remove service owner-token validation or weaken service-side compare-before-teardown behavior.
- Do not treat watcher IDs as engine session IDs.
- Do not claim the existing `@Synchronized` callback change solves stale source-event correlation.

## Current verification checkpoint

- Commit `427a0c57ed13b82c1e12d6a7b435c5a318b28d7d`: Android CI and Auto Mode Android Instrumentation passed after removing a duplicate `@Synchronized` annotation that had caused compilation to fail.
- Commit `5831ab6f6ddfcf1ffe40679e8f25467cfbf6ab37`: added a focused stale-handler-lease regression test and removed a duplicated structural-test signature. Android CI is running for this checkpoint; no result is claimed here.
- The full attempt-scoped ownership implementation remains pending. AM-015 remains OPEN; Auto Mode is NOT ACCEPTED pending implementation and proof of the A/B invariants.
