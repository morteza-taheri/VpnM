# Notification disconnect edge-case audit — 2026-12-23

- Repository: `morteza-taheri/VpnM`
- Branch: `audit/auto-mode-strict-audit`
- Reviewed head: `e95909221d1c4fdea78b95dc8d73cf0f21d1320d`
- Status: **partially verified; not ready to declare complete**.

## Confirmed implementation

- A shared owner-token registry is used by OpenVPN, SoftEther, SSTP notification actions and the SSTP tile.
- Service actions mark the exact current session owner; Auto Mode's internal teardown intents do not carry the user-action marker.
- The registry marker is one-shot and expires after 60 seconds.
- The watcher checks exact session identity and does not allow a stale owner marker to stop a replacement session.
- Auto Mode's explicit-stop flag is no longer reset by internal retry/recovery admission. A fresh explicit `start()` resets it.
- Retry/recovery admission and skip continuations check the explicit-stop flag.
- The notification handler is installed before external/manual-to-Auto-Mode teardown and accepts an active job/skip before the UI state changes to Connecting.
- Android Auto Mode instrumentation passed on commit `e9590922` (run `51346310022`).

## Remaining edge case: notification tap during reconnect backoff

The registry currently stores a marker but has no listener/observer. It is consumed only when the app-side watcher or GlobalVpnTracker later calls `consumeUserInitiatedDisconnect(ownerToken)`.

After an unexpected loss has already been reported, `TunnelStateWatcher.reportLost()` clears `connectedSessionIdentity` and `connectedStack`. If the user taps the still-visible service notification later, while Auto Mode is waiting in a recovery/network-retry delay, there may be no second terminal event or OS network-loss callback to consume the newly marked owner token. The watcher no longer has the current owner identity at that point.

There is a second gate in `AutoModeController.installOwnedTunnelUserDisconnectHandler()`: it accepts Connecting/Connected, an active run, or an in-flight skip, but it does not currently count an active `recoveryJob` or `networkRetryJob` as a pending Auto Mode session. A tap during a disconnected recovery delay is therefore not proven to stop the scheduled reconnect.

The same risk needs attention during the external/manual-to-Auto-Mode handoff if the watcher has not yet been attached by the first `armTunnelWatch()`.

## Required validation before merge

1. Tap the service notification while Auto Mode is Connected; confirm it stops and never redials.
2. Tap while a protocol is Connecting, including before the UI publishes Connecting.
3. Tap during the external/manual-to-Auto-Mode skip handoff.
4. Cause an unexpected loss, wait until Auto Mode is in reconnect backoff, then tap the still-visible notification. Confirm the pending recovery/network retry is cancelled and no new dial occurs.
5. After a replacement session is connected, tap an old/stale notification and confirm it cannot stop the new owner.

If test 4 is reproducible, remediation should make the user-stop signal observable at mark time (for example, a registry listener) and retain the last disconnected owner only until the next attempt, while preserving exact owner matching. Do not accept a global/unscoped stop marker: that could stop a replacement session.

No physical device result is claimed in this report.
