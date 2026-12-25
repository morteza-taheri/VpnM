# OpenVPN status publication gate — integration blocker

Date: 2026-12-25

## Finding

A follow-up read of the actual `audit/auto-mode-strict-audit` target files found that the PR #32 status gate has **not yet been integrated** into this branch:

- This branch's `VpnStatus.java` has `IdentityStateListener` and includes an identity in listener callbacks, but its `updateStateString(..., identity)` overload currently stores `mLastSessionIdentity` and dispatches listeners without checking that the identity is the active OpenVPN session.
- There is no `beginSession` / `endSession` admission boundary in this branch's `VpnStatus` yet.
- The existing `OpenVPNService` creates immutable identities and checks service ownership, but that check does not prevent a stale publisher from mutating the process-global `VpnStatus` snapshot before the watcher receives the callback.
- `OpenVpnManagementThread` still has at least one status publisher (`CONNECTRETRY`) without the captured identity. `OpenVPNService` also has several user-input/configuration state publishers that must be tied to the currently captured identity or deliberately excluded from global session state.
- The branch's `addStateListener` replays the global snapshot. This replay must be identity-aware and must not deliver an ended session's stale snapshot to a newly registered listener.

PR #32 contains the reusable `OpenVpnSessionStatusGate` and A→B tests, but its `VpnStatus.java` uses a different synchronization implementation from this branch (PR #30 uses `STATUS_LOCK` and snapshots listeners before dispatch). Do not copy the entire PR #32 `VpnStatus.java` over this branch.

## Required port design

1. Preserve PR #30's `STATUS_LOCK` architecture.
2. Introduce one publication/admission lock that serializes identity activation, event admission, snapshot mutation, listener snapshot capture, and listener dispatch. Keep external callbacks outside `STATUS_LOCK`; preserve a consistent lock order.
3. Add `beginSession(identity)` to atomically set the active identity and reset the snapshot; add identity-conditional `endSession(identity)` so late A teardown cannot retire B.
4. Reject null, foreign-engine, and non-current identities before any global state or listener mutation.
5. Make identity-aware listener replay return the identity associated with the captured snapshot; an ended/no-session state must not replay the prior session as if it were current.
6. Bind all management-thread and service-owned status publishers, including CONNECTRETRY and user-input prompts, to their captured identity. Audit notification callbacks separately.
7. Add deterministic tests for A→B, late A publish/retire, new-listener replay, registration/publication ordering, and concurrent publication vs replacement. Add a test that a service-originated unscoped status update is rejected.

## Disposition

The OpenVPN implementation on PR #32 is a specialist implementation reference, not yet proof that PR #30's target tree is fixed. This is an explicit remaining integration blocker. The two PRs must be composed and tested before merge; no source merge is performed by this documentation change.


## Integration implementation pass — 2026-12-25

The first port into PR #30 is now committed (CI pending):

- `985f56d5afc0fb5e632522027cc3187ed2b2a920` — add session publication serialization, begin/end session, active identity checks before status snapshot mutation and listener dispatch, and identity-gated byte counters while preserving PR #30's `STATUS_LOCK` design.
- `13b3d4138e32f5ec6d65ce10d2fa3112d5e8d241` — add the reusable `OpenVpnSessionStatusGate` policy.
- `88798d0fb355e5061af01217ecbd997159b38a12` — wire VpnStatus to the reusable gate.
- `683cc25a14d0295d0c033ddb8b6dba4eeb2bc7f2` — add gate tests for A→B replacement, stale A retirement, null/foreign identity rejection, and concurrent stale retirement.
- `08c40cd348f97efc1687f96a27a21c7e085533c7`, `27c01d7c8ba597672be7b0d4398479740492d6ec` — activate/retire the status identity from the service and bind SSO/password prompts and management retry events to the captured identity.
- `6879f425276300ef0cc161548e44058c5227453c` — move status-session retirement outside the service owner lock to avoid a service-lock ↔ status-listener lock inversion; revalidate owner/generation after retirement.
- `edd5d6cf6007a27beaf0d2f42b7f26b80a9e1af8` — reject unscoped status/traffic after the first owned session, including late callbacks arriving after session retirement.
- `097531029aa3001f1cdc0b62e83d9cb10b639cb8` — make OpenVPN service byte-count delivery identity-aware and reject stale traffic callbacks.

### Current validation status

- Exact current PR #30 head: `097531029aa3001f1cdc0b62e83d9cb10b639cb8`.
- Android CI run `51761530694` is pending; Auto Mode instrumentation run `51761530715` is in progress at this update.
- The tests exercise the reusable identity admission gate, not Android `VpnStatus` itself. A deterministic integration test covering listener replay and dispatch ordering remains desirable.
- Physical OpenVPN replacement/reconnect validation remains open.
- The new publication lock serializes activation and callback dispatch. The service owner-lock inversion discovered during review was removed by retiring the status identity outside the owner lock and then rechecking the exact owner/generation before cleanup. Keep reviewing callback lock order during final code review.

This is an integration implementation pass, not a completed acceptance claim. PR #30 remains Draft.


## Auto Mode failure-attribution port — 2026-12-25

The two protocol-specific classifications identified in the cross-branch review have now been ported behaviorally into the PR #30 integration layer:

- `TunnelStateWatcher` now routes identity-matched SSTP `SessionState.ERROR` to a separate unattributed-failure callback rather than the endpoint-rejection callback.
- The OpenVPN service/management path now treats Android `VpnService.protect()` rejection or descriptor-reflection failure as `LOCAL_PROTECTFD_FAILED`, bound to the exact management/session identity. The descriptor is closed in `finally` even when reflection or socket protection fails.
- `TunnelStateWatcher` routes the identity-matched `LOCAL_PROTECTFD_FAILED` event to a local-failure callback.
- `AndroidConnectionAdapter` captures separate per-attempt deferreds for local and unattributed failures, preserving attempt ownership and failure precedence.
- `AutoModeController.AttemptOutcome` now includes `LOCAL_ERROR` and `UNATTRIBUTED_ERROR`. Both are recorded as `HistoryOutcome.NEUTRAL` with `HistoryFailureReason.UNKNOWN`; neither sets the endpoint-rejection flag. Both short-circuit the SoftEther native-slot wait because neither outcome owns that slot.
- Classification tests now assert local/unattributed outcomes are distinct from endpoint rejection and take the intended precedence over a simultaneous stale/replayed tunnel-up signal.

Key commits:
- `75c40e38183d1b234fc7a9408021f7580d70c4d3` — identity-aware watcher callbacks for local OpenVPN and unattributed SSTP errors.
- `ac9e9e2ed4129e35f312d49b96ec65d8dad9658f`, `a846bba9261d948cd18ecdb9be0e0516268a96a6`, `0684898de32a3d84a5a1755d6b000f790dda9cc9`, `2258231ac679bf74648b01d87748dffc558ba36d` — per-attempt result propagation and classification.
- `bd4c522c266f76ddffdc4db7cc7049ea5009899b` — neutral Auto Mode history handling and native-slot short-circuit.
- `e9109ff1d9f95a293715a0fd75d2d28dc3199f8b` — classification and identity-aware watcher tests.
- `d7044d9699c06c89962199e6b0969af8d77c6fcf` — guaranteed OpenVPN descriptor closure and local failure report.
- `3290d76360de01357a97bfa96598ed66c350504d` — service interface cleanup.

The new local/unattributed classification behavior is now present on the Auto Mode integration branch, but the latest source head still requires exact-head CI. Physical OpenVPN protect-FD failure injection and SSTP local-vs-endpoint scenario testing have not been performed.
