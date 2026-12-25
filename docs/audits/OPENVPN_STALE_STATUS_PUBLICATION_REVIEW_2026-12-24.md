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


## Implementation added — session admission at publication boundary (2026-12-25)

The first implementation pass is now committed on `audit/openvpn-module-wiring`:

- `ffb116a319084f5e68040364dbfe0d91b7211cd7` — add the shared `SessionEventIdentity` source to this branch. Its file content was subsequently aligned byte-for-byte with the same file on `audit/auto-mode-strict-audit` to avoid a merge conflict when the shared identity change is integrated.
- `01ca58afe5f046808edc667e6f1e0bc0177aac00` — add `OpenVpnSessionStatusGate`, with immutable identity admission, snapshot replacement, and identity-conditional retirement.
- `24c4f25f31e3130add6d872aeac43b0f10b06f93` — add deterministic A→B, late-A publication, late-A retirement, foreign/identity-less event, and snapshot replay tests.
- `9a0212be6d1c3d4a6ac3a6ac9fb61f1788a1f17f` — route `VpnStatus` status publication through the active identity gate; reset the last-state snapshot on session activation; reject unowned/stale events before mutation or listener dispatch; add identity-scoped byte-count publication and an OpenVPN 3 thread-context compatibility scope.
- `5a1be78a66690fde0dccf2e84f056c00de8862ad`, `2c85a85b9b77854569402c362b35160f04d82449`, `8e683c28b50fc90db2ff2da5bae6f02a3161ffb2` — bind management STATE, HOLD, proxy/Orbot, authentication, pause, protect-FD, SSO/input, and byte-count callbacks to the identity captured by the management thread.
- `936e9bb9f2725aa0c21c9effbeac3816015cae51`, `1bc8e79b0cb3da109d7ac047722f284e7341bbfc` — bind OpenVPN 2 process-exit status and completion callbacks to the process identity while preserving the existing test/legacy constructor.
- `1d31736ea3405b167a9a73d7f6f2829c0d7a60ad`, `bb3c283331869b47c6b32113210568eb30df3d1a`, `d47efd0a7131417fb0fa23885169c42f07e33092`, `1fc279684cedcb444b7d048d4210f578a07081b6` — activate identity after the no-replace decision, scope service-owned prompts/failures, reject stale completion/PROTECTFD callbacks, and serialize identity activation/retirement with device-state receiver registration.
- `605c47491cce2ba58ca13e06e0a72a7534bb6c09` — avoid duplicate byte-count listener registration across replacement sessions.
- `5f8e57b7cd6e0759f0eaeb2365f62a1ae453ed41` — make the shared identity source exactly match the integration branch's definition.

### Current validation

- New exact-head Android CI run: `51756218973`, pending.
- No merge or physical-device validation has been performed.
- The OpenVPN 3 compatibility path uses an inheritable thread-local identity scope around the reflectively loaded runner. Its actual callback-thread behavior still needs CI/source confirmation and physical testing.
- The tests exercise the reusable admission gate and its snapshot behavior; they do not yet instantiate Android `VpnStatus` or execute real service replacement/notification callbacks.

The publication finding is therefore **implemented at source level but not yet validated**. Keep PR #32 Draft until exact-head CI is green, the complete changed-file review and branch synchronization are finished, and physical replacement/reconnect testing passes.
