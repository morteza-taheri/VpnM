# SSTP Auto Mode: immediate post-connect tunnel drop

Date: 2026-12-25
Observed build: VpnM Pro 2.4.38 / versionCode 173 (physical device report)
Protocol: MS_SSTP
Observed endpoints: public-vpn-150, public-vpn-123, vpn176878445

## User-observed symptom

Auto Mode reports `TUNNEL_UP` / `Connected successfully`, then SSTP calls
`kill(isReconnectionRequested=false)` within approximately 0.3–0.85 seconds.
Auto Mode subsequently reports `Tunnel disconnected externally / revoked by system`
and starts another attempt. The pattern reproduces across multiple endpoints.

Examples from supplied device log:
- public-vpn-150: tunnel up at 18:26:27.196; kill at 18:26:27.492 (~296 ms).
- public-vpn-150 retry: tunnel up at 18:26:35.566; kill at 18:26:36.423 (~857 ms).
- public-vpn-150 retry: tunnel up at 18:26:43.570; kill at 18:26:43.895 (~325 ms).
- public-vpn-123: tunnel up at 18:27:03.704; kill at 18:27:04.055 (~351 ms).
- vpn176878445: tunnel up at 18:27:34.959; kill at 18:27:35.332 (~373 ms).

A separate ConnectException occurs while dialing vpn650475175. It is an endpoint/socket
failure and does not explain the immediate drops after successful tunnel establishment.

## Code-path findings

1. On the Auto Mode branch, `SstpVpnService.ACTION_VPN_DISCONNECT` validates the
   expected owner token, clears the controller reference, and calls
   `stoppingController?.disconnect()`; that reaches `Controller.kill(false, ...)`.
   Thus the logged `kill(false)` is consistent with an accepted owner-scoped disconnect
   command, not with a normal SSTP negotiation failure.

2. Auto Mode's `AndroidConnectionAdapter.disconnect()` dispatches
   `ACTION_VPN_DISCONNECT` for the SSTP owner captured in the current attempt, then
   waits for the owner-correlated teardown-complete broadcast. The Auto Mode controller
   has several intentional disconnect paths (user skip/stop, failed/timeout attempt,
   network loss, and protocol/server handoff). The supplied log alone does not identify
   which caller initiated this particular disconnect.

3. SSTP publishes CONNECTED from `Controller.launchJobMain()` only after
   `IPTerminal.initialize()` reports a live TUN descriptor. It publishes session state
   CONNECTED from `setRootState(true, generation)`. This confirms that `TUNNEL_UP`
   in this trace is later than TUN establishment, but does not independently prove
   data-plane reachability.

4. `awaitArmedTunnelResult()` ends the watcher attempt in its finally block after the
   tunnel-up deferred resolves. The Auto Mode controller then enters its connected state
   and logs a 90-second liveness grace. The teardown occurs during this grace period.
   The next audit must verify that watcher disarm / replay / terminal callbacks cannot
   be mistaken for a loss of the active owner and cannot cause an automatic disconnect.

## Current conclusion

This is not presently attributable to the VPN Gate endpoints. Repeated successful
TUN establishment followed by a sub-second owner-scoped disconnect across multiple
servers strongly points to an app lifecycle / Auto Mode ownership or watcher transition.
Do not quarantine these servers based on this evidence.

The precise initiating caller remains unproven because the current `kill()` log only
prints `isReconnectionRequested` and omits the service action, expected owner, attempt
key, and caller reason. Add structured, privacy-safe diagnostics at the SSTP disconnect
command receipt and Auto Mode disconnect dispatch boundary, then trace all paths that
can invoke `adapter.disconnect()` after `TUNNEL_UP`.

## Required regression coverage

- Successful SSTP TUNNEL_UP remains connected beyond the initial post-connect window.
- A watcher attempt disarm after CONNECTED does not synthesize terminal loss.
- Late callbacks from an old SSTP owner cannot disconnect or change the current owner.
- User Stop/Disconnect still tears down the exact owner.
- Genuine Android revoke / physical network loss still triggers controlled recovery.
- Assert the exact disconnect reason/initiator in test logs and correlate it with the
  service owner token and Auto Mode attempt key.
- Physical validation on the supported Redmi Android 13 device is required before merge.

## Guardrails

- Do not change timeout, reconnect allowance, or liveness grace to mask the symptom.
- Do not classify these successful-but-immediately-disconnected endpoints as bad servers.
- Keep this SSTP integration/lifecycle fix on the relevant audit branch; do not broaden
  the Auto Mode-only merge scope with unrelated protocol-module changes.
