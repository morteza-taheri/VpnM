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

Maintain three separate ownership domains in the real adapter:

| Identity | Owns | Must not be used as |
|---|---|---|
| `activeAttemptKey` | Permission to proceed through preparation and start a dial | Proof that a service is already owned |
| `armedAttemptKey` | Watcher and the result waiter for one dial | Service/session ownership |
| `engineOwners[EngineSlot]` | The accepted service session for each engine slot (SoftEther, SSTP, OpenVPN) | Permission for a newer attempt to start |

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


## Source-event correlation audit (2026-12-20 follow-up)

The callback-source review found that the watcher currently receives state without the originating service-session identity:

- SoftEther's StateListener contract is only onSoftEtherStateChanged(state, assignedIp). The static notifyListeners(state, assignedIp) posts those two values to every listener; it does not capture or forward the session owner token. The service does maintain an owner token, but the state callback drops it.
- SSTP's watcher observes the process-wide ROOT_STATE SharedPreferences key. The service has a session owner token and publishes an owner-tagged teardown-complete broadcast, but the CONNECTED/DISCONNECTED preference transition itself carries no owner identity. A delayed preference write from an old generation is therefore not attributable to its source at the watcher boundary.
- OpenVPN's VpnStatus.StateListener.updateState(..., Intent) callback exposes an Intent parameter, but the watcher currently ignores it. The service instance has mSessionOwnerToken; the callback path must be traced and extended so the listener receives a stable source token rather than trusting an arbitrary notification Intent.

This is distinct from attempt-scoped adapter cleanup. Serializing callbacks with @Synchronized prevents concurrent mutation, but does not identify which service generation produced a serialized event. The implementation must carry the immutable service owner token (or a monotonically increasing service generation) from each engine's event producer to the watcher and reject an event unless it matches the expected engine owner for the active/armed attempt.

### Required follow-up before watcher acceptance

1. SoftEther: add an owner-correlated state-listener callback while retaining a compatibility overload/default method for existing listeners; capture the owner token at the state transition, not later when the posted Runnable executes.
2. SSTP: publish owner-correlated state events through a dedicated in-process callback/broadcast or atomically paired state+owner metadata. Do not rely on two independent SharedPreferences writes whose reads can observe different generations.
3. OpenVPN: trace the exact VpnStatus dispatch path and add the service owner token to the listener event contract. Do not infer identity from GlobalVpnTracker or the currently persisted owner, because either may already refer to a replacement session.
4. Add deterministic stale-event tests for each stack: event from A queued, B admitted and connected, then A's terminal event delivered; B must remain connected and no loss callback may fire.
5. Keep the existing per-service compare-before-teardown owner-token checks. Event correlation is additive and must not weaken teardown authorization.

### Confirmed attempt-scoped integration points

A source scan confirms exactly three dial entry paths (fast path, normal protocol, native-slot retry) and multiple unscoped cleanup paths. Network-loss cleanup, cancellation/exception cleanup, protocol rotation, and user/global stop are not interchangeable. The first implementation slice must key the three dial paths and their corresponding wait/attempt cleanup; global stop and explicit user actions remain global and invalidate pending preparations.

The current lastMissingConfig field is still a shared volatile Boolean despite comments describing per-attempt behavior. It is reset during watcher arm, set during OpenVPN launch preparation, and read by the waiter. It must become part of the immutable per-attempt verdict/record, not merely be guarded by a new lock.


## Runtime integration audit (2026-12-20, after ledger checkpoint)

The latest source inspection confirms that the ownership model has **not yet been wired into runtime**. The additive ledger currently exists as a standalone model and its unit tests pass in CI, but the production call graph still uses the legacy unkeyed interface.

### Exact runtime gaps confirmed in HEAD `5a6430835a8215addc7c872e46fcd1860aa10b64`

1. `ConnectionAdapter` still exposes only unkeyed `connect`, `armTunnelWatch`, `awaitArmedOutcome`, and `disconnect`. There are no attempt-scoped adapter methods or compatibility defaults yet.
2. All three controller dial paths remain unkeyed:
   - Fast path: arm/connect/await around lines 3481–3504.
   - Normal protocol attempt: arm/connect/await around lines 3940–4035.
   - Native-slot recovery retry: arm/connect/await around lines 4360–4405.
   `historyToken` is created for history/accounting and is not an attempt-ownership identity.
3. `AndroidConnectionAdapter.connect()` performs protocol preparation before entering the Main-thread launch block. The final block synchronizes on `attemptIdentityLock`, but there is no attempt-key check before preparation or at the launch boundary. A stale coroutine can therefore finish preparation and reach the launch block.
4. `disconnect()` calls `disarmArmedTunnelWatch()` before taking `attemptIdentityLock` and snapshots the currently visible protocol/service owner tokens globally. This is safe only as a global teardown operation; it is unsafe as cleanup for a particular stale dial because it has no expected attempt key.
5. The watcher itself has a useful local identity: `armedAttemptId` and `TunnelStateWatcher.endAttempt(expectedAttemptId)`. Its `finally` path compares the captured ID before clearing the current arm. However, the controller cannot name the attempt it wants to arm, await, or disconnect, so this local protection does not close the cross-attempt cleanup gap.
6. `lastMissingConfig` remains a shared `@Volatile Boolean`: arm resets it, OpenVPN preparation may set it, and `awaitArmedOutcome` reads it. It is not stored in an immutable per-attempt record.
7. The service owner tokens remain distinct and must stay authoritative: `softEtherSessionOwnerToken`, `sstpSessionOwnerToken`, and `openVpnSessionOwnerToken`. The new ledger correctly models engine ownership per slot rather than as one scalar, because different engine services can overlap during replacement/teardown windows.

### Ledger checkpoint and verification

The standalone `AttemptOwnershipLedger` now models:
- one active preparation/launch key;
- one armed watcher/waiter key;
- a map of engine owners indexed by `EngineSlot`, allowing independent SoftEther/SSTP/OpenVPN ownership.

Its tests cover stale preparation, stale watcher cleanup, engine replacement, concurrent owners in distinct slots, global stop semantics, and watcher/engine divergence. This is a **model-level checkpoint only**; no production runtime invariant is proven by these tests alone.

For commit `5a6430835a8215addc7c872e46fcd1860aa10b64`:
- Android CI: PASS — [run 50660990737](https://github.com/morteza-taheri/VpnM/actions/runs/50660990737).
- Auto Mode Android Instrumentation workflow: PASS — [run 50660990735](https://github.com/morteza-taheri/VpnM/actions/runs/50660990735).

### Integration sequence (revised)

1. Add attempt-scoped methods to `ConnectionAdapter` with defaults delegating to legacy methods, then override them in the Android adapter.
2. Introduce a controller-owned monotonic attempt sequence independent of run epoch and history tokens; allocate a new key for every actual dial, including native-slot retry.
3. Implement active-key checks before and after preparation, with the final check serialized against launch.
4. Bind watcher arm/wait/deferred verdicts to the same attempt key; move missing-config into the per-attempt result.
5. Implement `disconnectAttempt(key)` so it disarms only that key and tears down only engine slots still owned by that key, preserving service owner-token compare-before-teardown.
6. Keep explicit user stop, `requestDisconnect()`, and terminal recovery teardown global; classify network-loss and cancellation cleanup by their actual scope rather than converting every disconnect call mechanically.
7. Add deterministic controller/adapter A/B tests before changing callback-source correlation. Then separately carry immutable service owner identity through SoftEther, SSTP, and OpenVPN state events.

**Acceptance remains unchanged:** Auto Mode is NOT ACCEPTED; AM-015 remains OPEN. The two successful workflows validate the current code's build/tests, not runtime race elimination.


## Per-engine teardown snapshot audit (2026-12-20 follow-up)

A deeper review of `AndroidConnectionAdapter` found a further integration constraint that must be resolved before implementing `disconnectAttempt(key)`:

- `AutoModeDisconnectSnapshot` currently contains one `protocol` plus three optional service owner-token fields.
- `captureAutoModeDisconnectSnapshot()` requires one current protocol, and `disconnectTargetsFor(protocol)` selects exactly one engine family.
- `disconnect()`, `requestDisconnect()`, and `skipCurrent()` build snapshots from the single `currentProtocol` field. Their service dispatch is consequently protocol-scoped, not a general multi-engine owner-map teardown.
- The adapter does retain separate SoftEther, SSTP and OpenVPN token fields, but the snapshot/dispatch policy chooses only the token associated with its one protocol.
- `requestDisconnect()` is an explicit global user action and must remain a global/current-session operation. `requestRecoveryTeardown()` is intentionally SoftEther-only. Neither should be mechanically replaced by attempt-scoped cleanup.
- The current service dispatch already passes expected owner tokens to the individual services; that compare-before-teardown authorization must remain unchanged.

Therefore the production integration needs a per-slot immutable record, not just the existing ledger's `Map<EngineSlot, attemptKey>`. For each slot the adapter must retain at least: attempt key, protocol variant, service owner token, and enough teardown metadata to select the correct service command. An attempt cleanup must snapshot all slots whose recorded attempt key matches the requested key, then dispatch each independently with its captured expected owner token. A delayed cleanup must never re-read a mutable global owner to choose its target.

The implementation must also handle accepted-start semantics carefully: a slot is claimed only after the engine start path returns a nonblank owner token (or an equivalent accepted-session identity). A refused/native-busy start or OpenVPN missing-config result must not claim a slot. If service start throws after a token is allocated, the failure path must retire only that exact token after confirming whether the service accepted it.

### CI environment result for documentation checkpoint

Commit `842fa0f74d6201e1ec0d896dcc6d344a78efaace` triggered Android CI run [50664867160](https://github.com/morteza-taheri/VpnM/actions/runs/50664867160), which failed before unit-test execution. The job log shows Gradle could not resolve the settings plugin `org.gradle.toolchains.foojay-resolver-convention:1.0.0` from the configured plugin repositories; the subsequent Gradle probes failed at the same settings-plugin resolution point. The Android SDK platform diagnostic also found a malformed `android-37.2/source.properties` in the runner image, but the immediate build blocker was the unresolved Foojay plugin.

This is an infrastructure/dependency-resolution failure, not evidence of a Kotlin test regression. It is also **not a passing CI result**. Re-run Android CI after the next code checkpoint or once repository/plugin resolution is healthy; do not infer test success from the earlier successful run on parent commit `5a6430835a8215addc7c872e46fcd1860aa10b64`.

**Updated acceptance:** attempt-scoped runtime ownership remains unimplemented; Auto Mode remains NOT ACCEPTED and AM-015 remains OPEN.


## Launch-owner publication audit (2026-12-20 follow-up)

A source-level pass over the current adapter found that the three engine token fields are not yet a trustworthy accepted-session ledger:

- SoftEther: `connectSoftEther()` generates a UUID, assigns it to `softEtherSessionOwnerToken`, then calls `startForegroundCompatible()`. If dispatch throws, the adapter field can retain a token for a service command that was not successfully enqueued. A successful Android service-start call still means command dispatch was accepted by Android, not that the VPN service has completed session admission.
- SSTP: `connectSstp()` likewise writes `sstpSessionOwnerToken` before `startForegroundCompatible()`; it has the same provisional-publication window.
- OpenVPN: `prepareOpenVpnLaunch()` clears the field, calls `VPNLaunchHelper.startOpenVpnWithOwner()`, and assigns the returned token. This is stronger because the helper returns an owner identity, but the adapter still needs to associate that token with the attempt key and preserve the service-side receipt check.
- The adapter's `currentProtocol` remains a scalar. A newer engine launch overwrites it while older engine token fields can remain populated. The disconnect snapshot captures all three token values but `disconnectTargetsFor(snapshot.protocol)` dispatches only the family selected by that scalar protocol. This confirms that the per-engine record must be the source of dispatch targets; a multi-token snapshot plus scalar protocol is not sufficient.

### Required distinction: provisional command vs accepted session

Do not call a generated token an accepted engine owner merely because it was placed in an Intent or because Android accepted `startService` / `startForegroundService`. Model at least these transitions explicitly:

1. `PREPARED`: attempt-specific launch inputs exist; no engine slot is owned.
2. `DISPATCHED`: an owner token was generated and the command was submitted; this is provisional and may require exact-token compensation if dispatch fails.
3. `ACCEPTED`: the service confirms that exact owner token as its current session owner. Only now may the ledger claim the engine slot for the attempt.
4. `TEARING_DOWN`: an immutable teardown record containing slot, attempt key, protocol, owner token, and dispatch metadata has been captured.
5. `RELEASED` or `UNRESOLVED`: clear the ledger record only after exact-owner completion; unresolved teardown remains a blocker and must not be silently treated as release.

The service-side compare-before-teardown token check remains authoritative. If service acceptance cannot currently be observed for an engine, document the weaker guarantee and add an explicit receipt/acknowledgement path before claiming full accepted-session semantics. Never infer acceptance from a mutable SharedPreferences value read after a replacement may have started.

### CI result for the ownership-design checkpoint

For commit `25db76f8466f6aacc33aff9f67934165ca0df32c`, Android CI run [50665385915](https://github.com/morteza-taheri/VpnM/actions/runs/50665385915) completed successfully. The `build-pro` job passed the Unit tests, Routing/SoftEther/SSTP unit tests, app and SoftEther instrumentation-test compilation, and APK build/upload steps. This resolves the prior Foojay plugin-resolution failure for this run.

This is build/test evidence only. It does not execute the physical A/B race scenarios, prove service-acceptance correlation, or validate the attempt-scoped runtime cleanup. AM-015 remains OPEN; Auto Mode remains NOT ACCEPTED.

## Provisional owner publication fix (2026-12-20 follow-up)

Commit `8b73f7d7b3e202242f06a592d774f8fe0b9f732c` changes the SoftEther and SSTP launch paths in `AndroidConnectionAdapter`:

- Both paths now build the start Intent with a fresh owner token, submit the start command, and only then publish that token into the adapter's current-owner field.
- If the Android service-start dispatch throws, the catch path clears the field only when it still equals that exact provisional token, then rethrows the original failure.
- This prevents a thrown dispatch from leaving a phantom adapter owner token that could later be captured by disconnect logic.

**Guarantee boundary:** a normal return from `startForegroundService` / `startService` confirms only that Android accepted the start request. It does not prove that the VPN service admitted the session or that the engine became active. The token is therefore still only a dispatched/provisional identity at this layer; this patch does not implement service acceptance receipts, per-attempt engine records, or attempt-scoped teardown.

**Verification status:** this is a source-level change only at this checkpoint. No CI result or device-runtime result is claimed for commit `8b73f7d7b3e202242f06a592d774f8fe0b9f732c`. AM-015 remains OPEN and Auto Mode remains NOT ACCEPTED.

## Ledger-to-runtime integration boundary (2026-12-20 follow-up)

A fresh source review confirms that `AttemptOwnershipLedger` and its unit tests exist, but the ledger is not wired into `AndroidConnectionAdapter` or the controller's real launch/teardown path.

The immediate integration blocker is the current adapter contract:

- `ConnectionAdapter.connect(candidate, protocol)` receives no attempt identity.
- `armTunnelWatch(protocol)` and `awaitArmedOutcome(protocol, timeoutMs)` are likewise protocol-scoped rather than attempt-scoped.
- The real adapter still coordinates teardown through `currentProtocol` plus three independent owner-token fields. The disconnect snapshot captures all three tokens, but target selection and teardown waiting are still primarily selected from the scalar protocol.
- Consequently, adding a private ledger to the adapter without first threading a stable attempt key through the controller contract would not establish reliable attempt-to-engine ownership. A guessed or adapter-local key could diverge from the controller's run/attempt identity, especially across fast-path fallback, cancellation, and late completion.

**Required next implementation slice (not yet implemented):**

1. Introduce a stable attempt identity at the controller boundary and pass it consistently to watcher arm, connect, outcome wait, and attempt-scoped disconnect.
2. Ensure fast-path and normal-path attempts allocate identities from the same monotonic source; a fallback must never reuse the previous attempt's key.
3. Bind each service owner token to the exact attempt key only after a service-side acceptance receipt. Android start-dispatch return alone is not an acceptance receipt.
4. Derive teardown targets from immutable per-engine owner records, not from `currentProtocol`; retain service-side compare-before-stop as the final authority.
5. Add controller/adapter race tests for cancellation during preparation, late A dispatch after B begins, watcher replacement, engine replacement, and global user stop.

The existing `AttemptOwnershipLedgerTest` covers the ledger's isolated state transitions, not the integration contract above. No runtime guarantee is inferred from those tests.

**Status:** architecture integration remains pending; AM-015 remains OPEN; Auto Mode remains NOT ACCEPTED.


## Controller-to-watcher identity audit (2026-12-20 follow-up)

A targeted review of the live controller and adapter call sites narrows the identity gap further:

- Both the fast path and normal protocol path call `armTunnelWatch(protocol)`, then `connect(candidate, protocol)`, then `awaitArmedOutcome(protocol, timeout)`. The native-slot recovery retry repeats the same protocol-only sequence.
- The adapter's `armTunnelWatch` independently calls `TunnelStateWatcher.beginAttempt(protocol, ...)` and stores the returned watcher-local integer in `armedAttemptId`. This integer is not supplied by the controller and is not the `AttemptOwnershipLedger` key.
- The controller's history token (`historyToken(runSequence.incrementAndGet(), ...)`) is created for history/ranking correlation, not passed to the adapter as a connection-attempt identity. It must not be silently repurposed as an ownership key.
- The adapter's `connect` performs potentially lengthy protocol-specific preparation before entering `Dispatchers.Main`; there is no controller attempt key to revalidate immediately before the final service launch. Thus the current API cannot prove that a late preparation/dispatch still belongs to the attempt whose watcher was armed.
- `awaitArmedOutcome` selects the currently stored watcher by protocol and adapter-local id. Its deferred snapshot protects against some replacement races, but it cannot establish correspondence to a controller attempt that was never passed across the boundary.
- The controller has three actual dial entry points to migrate: fast-path dial, ordinary server/protocol dial, and native-slot recovery retry. A retry is a new dial and must receive a fresh key, even though it shares the original protocol deadline.

### Safe migration constraint

Do not change only the adapter implementation or simply expose `TunnelStateWatcher`'s integer as the ledger key. The next code change must introduce a controller-generated positive monotonic key and an attempt-scoped adapter contract with compatibility defaults for existing test doubles. The key must be created immediately before each dial, including the native-slot retry, and passed unchanged through watcher arm, connect, outcome wait, and cleanup. The Android adapter must reject stale keys after asynchronous preparation and before service dispatch. Existing global user-stop and terminal recovery operations remain separate scopes.

Before editing the contract, enumerate and update every fake/test adapter and every direct call site. Add deterministic tests that hold attempt A in preparation, start B, then release A and prove A cannot dispatch or overwrite B's watcher/owner. Also test cancellation between preparation and Main dispatch, because this is the exact point where a key check must be serialized with launch.

**Verification:** this is a source audit and documentation-only checkpoint. No production code was changed in this follow-up, and no new CI or device result is claimed. AM-015 remains OPEN; Auto Mode remains NOT ACCEPTED.


## Attempt-scoped contract migration preflight (2026-12-20 follow-up)

The current public adapter contract has more compatibility surface than the three primary calls alone. A safe migration must preserve the existing defaults for test doubles while ensuring the production implementation never silently falls back to protocol-only identity.

### Contract surface confirmed in source

`AutoModeController.ConnectionAdapter` currently exposes:

- abstract `connect(candidate, protocol)` and `disconnect()`;
- default `armTunnelWatch(protocol)`;
- default `awaitArmedTunnel(protocol, timeoutMs)`;
- default `awaitArmedOutcome(protocol, timeoutMs)`, which projects the boolean wait into `AttemptOutcome`;
- global/non-suspending `requestDisconnect()` and `requestRecoveryTeardown()`;
- global teardown outcome queries `lastTeardownWasResolved()` and `lastEngineTeardownConfirmed()`.

The defaults intentionally keep numerous JVM test doubles source-compatible. Replacing the old methods outright would cause a broad test migration and obscure whether failures are behavioral or just signature breakage. The safer shape is additive attempt-scoped overloads/defaults, followed by explicit production overrides; controller call sites must exclusively use the keyed forms once migrated. The legacy protocol-only methods can remain as compatibility adapters for unrelated callers during the transition, but must not be used by the Auto Mode dial path.

### Existing watcher behavior and race boundary

- `AndroidConnectionAdapter.armTunnelWatch(protocol)` is synchronized and creates three per-wait deferreds (tunnel-up, native-busy, terminal-failed), then calls `TunnelStateWatcher.beginAttempt` and stores its watcher-local `Long`.
- `awaitArmedOutcome(protocol, timeoutMs)` snapshots those deferreds and the watcher-local id; in its `finally`, it conditionally clears adapter watcher fields and calls `TunnelStateWatcher.endAttempt(id)` only if that local id is still current.
- This protects an older waiter from disarming a newer watcher, but the ID is allocated by the watcher, not by the Controller. It does not guard the expensive preparation phase in `connect`.
- The three controller dial sites are the fast-path first dial, the ordinary server/protocol dial, and the native-slot recovery retry. Each must allocate a fresh controller key immediately before arming. In particular, the recovery retry must not reuse the key from the refused first dispatch.
- Global user stop must invalidate active preparation while retaining exact engine-owner records for compare-before-stop teardown. Terminal SoftEther recovery remains a distinct fire-and-forget global recovery command.

### Required migration and test strategy

1. Add a positive, monotonic controller key type/allocator (separate from run epoch, server-history token, watcher id, and teardown id).
2. Add keyed adapter methods with compatibility defaults, then change all three controller dial sites to use only keyed methods.
3. In the Android adapter, atomically validate the key before accepting preparation and again under the same launch serialization lock immediately before service dispatch. A stale/cancelled key must not mutate `currentProtocol`, watcher state, or owner records.
4. Bind watcher deferreds and their completion callbacks to that same controller key; retain the watcher-local lease only as an internal cleanup token if still useful.
5. Introduce immutable per-engine owner records carrying at least attempt key, protocol variant, service token, and teardown command metadata. Snapshot and dispatch every matching record independently; do not infer targets from scalar `currentProtocol`.
6. Add deterministic tests for stale preparation A released after B starts, cancellation between preparation and main-thread launch, stale A waiter after B watcher arm, A cleanup after B engine replacement, retry key uniqueness, and global stop during preparation.
7. Only add an engine-owner ledger claim after a real service acceptance receipt. Until each service (SoftEther, SSTP, OpenVPN) can correlate a receipt with the exact submitted token, represent the owner as DISPATCHED/provisional rather than ACCEPTED. Android's service-start return is not that receipt.

### Scope and estimate update

This migration is cross-cutting: controller, real adapter, watcher, service acceptance/event correlation, fake adapters, and race tests. It should be delivered in small reviewable checkpoints rather than a single broad signature rewrite. Current source evidence supports an estimate of roughly 2–4 focused engineering days to reach a test-ready implementation if CI and device access remain available; physical validation and any defects uncovered there are additional and cannot be time-guaranteed.

**Verification:** this is a source/contract preflight and documentation-only checkpoint. No production code or tests were changed in this follow-up. No CI or physical result is claimed. AM-015 remains OPEN; Auto Mode remains NOT ACCEPTED.


## Controller-key rollout and global-stop snapshot hardening (2026-12-20 follow-up)

The first production checkpoint of the attempt-key migration is now present on `audit/auto-mode-strict-audit`:

- `AutoModeController.ConnectionAdapter` has additive keyed overloads for watcher arm, connect, and outcome wait. Compatibility defaults preserve existing test-double source compatibility.
- The controller owns a separate positive monotonic `Long` sequence and allocates a fresh key at all three actual dial sites: fast path, normal protocol dial, and native-slot recovery retry. The key is passed unchanged through arm, connect, and outcome wait.
- `AndroidConnectionAdapter` records the active controller key, rejects a stale key before preparation, rechecks after suspending preparation, and checks again under `attemptIdentityLock` at the Main-thread launch boundary.
- Key publication and watcher replacement are serialized together. A late attempt A cannot publish its watcher after B has already armed.
- Global user stop and SoftEther recovery stop now invalidate the active key and capture the immutable protocol/owner-token teardown snapshot in the same `attemptIdentityLock` critical section. This closes the interleaving where an old stop invalidated A, B published a replacement owner, and the old stop then captured B's owner.
- `AutoModeDisconnectSnapshotTest` now guards the global-stop and recovery-stop invalidation/snapshot ordering at source-contract level.

### Explicitly not complete

This checkpoint does **not** complete AM-015:

1. `AttemptOwnershipLedger` remains an isolated state model and is not yet the runtime authority for engine ownership.
2. The adapter still stores engine owner tokens in separate mutable fields and derives teardown scope from `currentProtocol`; it has not yet migrated to immutable per-engine owner records keyed by controller attempt.
3. SoftEther and SSTP start dispatch do not yet provide an adapter-correlated service-side acceptance receipt. The return from Android's service-start API remains dispatch acceptance only. OpenVPN's owner-token return also needs to be evaluated against the actual service lifecycle before it can be treated as a receipt.
4. The new keyed controller/adapter path has not yet completed its latest CI run, and no physical A/B race test has been performed. Existing source-contract tests are not runtime proof.

### Verification state

- Branch head at this checkpoint: `64b335744c6213211485aa249aade8f8471f0665`.
- Branch comparison at checkpoint: 608 commits ahead of `main`, 0 behind.
- Auto Mode instrumentation for the preceding production commit `cf44ed0d915db74585552ad10cbf6687b1548407` was still running when checked; the Android CI run for that commit was cancelled by the subsequent push.
- Android CI for the test checkpoint `64b335744c6213211485aa249aade8f8471f0665` was queued/pending when checked. No success is claimed.

**Status:** partial production migration committed; service acceptance, per-engine runtime ownership, race-test completion, and physical validation remain OPEN. AM-015 remains OPEN; Auto Mode remains NOT ACCEPTED.


## Monotonic watcher-arm admission guard (2026-12-20 follow-up)

A race remained after serializing keyed watcher arming: serialization alone does not impose attempt ordering. A delayed older call could acquire the lock after a newer call and overwrite the newer active key/watcher. More importantly, global stop cleared the active key, so an already-delayed arm could republish that old key after stop.

The adapter now retains a monotonic highestControllerAttemptKey high-water mark for its lifetime. Under attemptIdentityLock, keyed watcher arming is accepted only when the incoming positive key is strictly greater than that watermark. The watermark is advanced before publishing the active key and before replacing the watcher. Global stop/recovery invalidates the active key but deliberately does not reset the watermark. Therefore an older or duplicate delayed arm cannot reactivate itself after a newer attempt or stop.

Added tests cover positive/strictly-increasing admission and source-level ordering of the guard, watermark update, active-key publication, and watcher replacement.

**Verification boundary:** this patch has not yet been run through CI at the time of commit. The Auto Mode instrumentation workflow for parent production checkpoint cf44ed0d915db74585552ad10cbf6687b1548407 completed successfully (run 50671496587); Android CI for parent test checkpoint f1e594d035a9ad435d3610572f2ad18acd3644bf was still in progress. This new high-water-mark regression is not covered by that earlier instrumentation run.

**Status:** this closes the stale-arm reactivation gap at the controller-key admission boundary. It does not complete service-side acceptance receipts, immutable per-engine owner records, or physical A/B validation. AM-015 remains OPEN; Auto Mode remains NOT ACCEPTED.



## CI regression follow-up: source-contract assertions aligned with keyed attempts (2026-12-20)

Android CI run [50673127663](https://github.com/morteza-taheri/VpnM/actions/runs/50673127663) on commit `25c61eddffa92933d64e4536bd82f33b6fe9bb63` completed and failed in `app:testProDebugUnitTest`: 1,802 tests ran, 2 failed, 1 skipped. The failures were both stale source-contract expectations, not production compilation errors:

- `AutoModeDisconnectSnapshotTest.watcherArmChecksAndAdvancesHighWaterMarkBeforePublishingActiveKey` had its final assertion inverted: it expected a second reset assignment to exist, despite the intended contract being that the high-water mark is never reset after initialization.
- `AutoModeEndToEndTest.fastPathStartsTimeoutAfterLocalStateAndWatcherPreparation` searched for the legacy unkeyed watcher call, while the production fast path now correctly calls `armTunnelWatch(fastAttemptKey, fastProtocol)`.

Corrections committed:
- `9e10897719a488f0db54a46f5ca27f98a090f0e8`: assert that no post-initialization high-water reset exists.
- `8c4f06b4d155007ab6e07bb0486da7ed1e8db2ab`: update the fast-path contract test to require the keyed watcher call.

These are test-only corrections; no production behavior was changed. The new head still requires a fresh complete Android CI result. The failed run is retained as evidence and is not represented as a pass.

**Status:** source-contract failures corrected and committed; fresh CI, service-side ownership receipts/records, and physical A/B race validation remain OPEN. AM-015 remains OPEN; Auto Mode remains NOT ACCEPTED.



## Verified CI and instrumentation evidence (2026-12-20)

Final Android CI on `d0bbc47a271d5862698450075a3f13fc8f0ef356` completed successfully:
- Run: [50674697986](https://github.com/morteza-taheri/VpnM/actions/runs/50674697986)
- Unit-test report artifact: 154 suites, 1,802 tests, 0 failures, 0 errors, 1 skipped.
- Routing, SoftEther, and SSTP unit-test task passed.
- App and SoftEther Android instrumentation test APK compilation passed.
- Pro Debug APK, ARM64 Android 8+ Debug APK, signed ARM64 Android 8+ Release APK, and SoftEther instrumentation APK artifacts were uploaded.
- The release ARM64 artifact SHA-256 is `3303af3f6c547b22c2d32429b35bdc3d506ab3e8420a95e099061e278e88825f` (artifact `vpnm-pro-arm64-android8-release-apk`).

Separate Auto Mode emulator instrumentation run [50672303105](https://github.com/morteza-taheri/VpnM/actions/runs/50672303105) passed on `b98ccbf484b9a44bcabab9c0cf95c988a2cb0f8c`. Its uploaded XML report confirms exactly 2 tests, 0 failures, 0 errors, 0 skipped:
- `teardownDispatchRunsAfterEarlierMainLooperConnectWork`
- `rejectedMainLooperPostReleasesAdmissionGateWithoutDispatch`

A compare of `b98ccbf` to `d0bbc47` confirms the intervening changes are test-only and documentation-only; no production Auto Mode source changed after that successful emulator instrumentation run. The two emulator tests are narrow dispatch-order checks and are not evidence of live VPN-engine race safety.

**Remaining acceptance blockers (not waived by CI):**
1. No service-side positive acceptance receipt is correlated back to the controller attempt for SoftEther/SSTP. Android service-start dispatch returning is not proof that the service admitted and initialized that exact session.
2. Runtime ownership remains represented by adapter-level protocol/token scalars rather than immutable per-engine owner records keyed to the controller attempt. Existing service-side owner-token checks are useful fences, but do not complete the cross-layer ownership contract.
3. No physical-device A/B race run has been supplied. Emulator dispatch tests do not substitute for Redmi Note 10 VPN/TUN lifecycle validation.

**Disposition:** CI GREEN; emulator dispatch instrumentation GREEN (2 tests, earlier production-equivalent revision); physical validation BLOCKED pending device run; service receipt/owner-record design OPEN. AM-015 remains OPEN and Auto Mode remains NOT ACCEPTED.
