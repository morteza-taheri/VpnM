# OpenVPN module review — stale global status publication

Date: 2026-12-24

## Finding OVPN-01 — stale session state is published globally before the service rejects it

Severity: Medium–High (cross-session status contamination; verify impact on registered consumers)

Reviewed integration revision:
`audit/auto-mode-strict-audit` at `bd27d90e0a3eb2fa6999ed03ec1ba8ab6daffc72`

Files:
- `vpnLib/src/main/java/de/blinkt/openvpn/core/VpnStatus.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVPNService.java`

### Evidence

`OpenVPNThread` captures a `SessionEventIdentity` and reports status through
`VpnStatus.updateStateString(..., identity)`.

In `VpnStatus.updateStateString(..., identity)` (around lines 463–486), the
static global state fields (`mLaststate`, `mLaststatemsg`, `mLastLevel`,
`mLastIntent`, and `mLastSessionIdentity`) are updated and the complete
listener list is snapshotted before callbacks are dispatched.

Only later, in `OpenVPNService.updateState(..., identity)` (around lines
1936–1942), does the service call `ownsSessionEventIdentity(identity)` and
reject a retired session.

Therefore a late event from an old process is rejected by the service instance,
but it has already overwritten the process-wide last-state snapshot and has
already been delivered to every other registered listener. A listener added
after that event can also receive the stale state as its initial callback.

This is distinct from the owner-token check: the check protects the service's
own notification/profile handling, but does not prevent the stale event from
being published into the shared status bus.

### Required specialist-branch work

1. Add an active-session identity gate at the status publication boundary, or
   otherwise ensure a stale identity cannot mutate the global last-state
   snapshot or be delivered to current-session listeners.
2. Preserve legacy identity-less state updates only where explicitly required;
   do not let an identity-less callback overwrite an active identity-bound
   session without a deliberate policy.
3. Add deterministic tests: admit session A, admit replacement B, publish a
   late state event from A, and assert that the global last-state snapshot,
   B's listeners, and a listener registered afterward all continue to observe B.
4. Add a matching positive test proving current-session B events are published.
5. Run OpenVPN unit/instrumentation tests and physical reconnect/replacement
   validation.

No OpenVPN implementation code was changed by this review note.

## Integration disposition

This is an OpenVPN module lifecycle/status-bus finding, not an Auto Mode
controller change. Keep the fix and tests on `audit/openvpn-module-wiring`.
Record its fixing commit and CI evidence before accepting the affected OpenVPN
changes into the integration plan.


## Follow-up publisher inventory — 2026-12-25

Reviewed the current specialist branch head `40f8aa02063b324525d310ffaf9558460cfb9ae3`.

### Confirmed branch state

- `VpnStatus.java` has the same blob SHA as `main`: `3ce9fb108793eba8240569bc3324ee97abb60127`.
- The global state snapshot is still held in `mLaststate`, `mLaststatemsg`, `mLastStateresid`, `mLastLevel`, and `mLastIntent`.
- `addStateListener()` adds the listener and synchronously replays those global fields without an identity check.
- `updateStateString(...)` overwrites the global fields and dispatches to the complete listener vector without an identity admission check.

### Publisher inventory from current source

OpenVPN 2 status writes that must carry the identity captured by their owning session:

- `OpenVpnManagementThread.processState()`: native management `STATE` messages.
- `OpenVpnManagementThread.handleHold()`: CONNECTRETRY and pause state.
- `OpenVpnManagementThread.processProxyCMD()`: WAIT_ORBOT state.
- `OpenVpnManagementThread.proccessPWFailed()`: AUTH_FAILED state.
- `OpenVpnManagementThread` pause/resume paths: `VpnStatus.updateStatePause()`.
- `OpenVPNThread.run()` finally block: NOPROCESS publication after the child process exits.
- `OpenVPNService`: VPN_GENERATE_CONFIG, LOCAL_PROTECTFD_FAILED, NEED, USER_INPUT and permission-related status updates.

The service registers itself as a `StateListener` in `onStartCommand()` before the asynchronous `startOpenVPN()` command is executed. That ordering allows an existing global snapshot to be replayed before the new process/session has been established.

The optional OpenVPN 3 implementation is loaded reflectively as `de.blinkt.openvpn.core.OpenVPNThreadv3`; its implementation is not present as a source file in this branch. It must be explicitly preserved or adapted during the status-bus change. Do not silently break it by rejecting identity-less events without first defining its identity propagation path.

### Shared identity availability

The type `vn.unlimit.routing.SessionEventIdentity` exists on `audit/auto-mode-strict-audit` but not on `main` or this specialist branch. The current `vpnLib` module already depends on `:routingCore`, but that dependency does not make an unmerged source type available. The specialist fix must not rely on PR #30 being merged first. Either add the same shared type in a conflict-safe integration step or introduce an OpenVPN-local immutable identity type.

### Required implementation shape

1. Create a fresh immutable identity for each accepted OpenVPN start request before registering/replaying the service state listener.
2. Activate that identity at the `VpnStatus` publication boundary and reset/replace the prior snapshot as part of the same synchronized operation.
3. Require every OpenVPN 2 publisher above to supply its captured identity. A stale identity must be rejected before changing any snapshot field or copying the listener list.
4. Store the identity with the snapshot. Listener registration must replay only the currently active snapshot; stale A must never be replayed after B activation.
5. Make retirement conditional: ending A must not clear B's active identity or snapshot.
6. Define and test the optional OpenVPN 3 path. If its implementation cannot provide a captured identity, isolate it behind a documented compatibility adapter rather than allowing arbitrary identity-less events to overwrite an active OpenVPN 2 session.
7. Add deterministic tests for A activation, B replacement, late A publication, accepted B publication, late A retirement, listener registration during replacement, and concurrent publication/registration ordering.

No implementation code was changed in this follow-up. The finding remains open and blocks merge.
