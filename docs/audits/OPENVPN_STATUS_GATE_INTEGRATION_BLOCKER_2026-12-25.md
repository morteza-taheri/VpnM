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
