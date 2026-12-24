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
