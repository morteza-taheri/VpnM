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

## Reconnect-backoff notification stop — follow-up fix

The original edge case was confirmed at source level: after an unexpected loss, the watcher cleared the connected owner identity, and the notification marker could be created later during a recovery/network-retry delay without a second terminal event to consume it.

Follow-up fix now on the branch:

- `TunnelStateWatcher` retains only the just-disconnected session's owner token in `lastDisconnectedOwnerToken`.
- The retained token is cleared when a new attempt begins, on detach, or after a matching user-stop marker is consumed. It cannot match a replacement session with a different owner token.
- The Auto Mode notification handler now treats active `recoveryJob` and `networkRetryJob` as pending Auto Mode ownership.
- The recovery-backoff and offline-network-retry loops consume the current owner's notification-stop marker before admitting another dial. The last disconnected owner token is retained only until a replacement attempt begins, so a late notification tap can still cancel the pending retry without becoming a global stop.
- Contract tests assert owner retention, handler admission during both wait states, and marker consumption before redial.

This closes the previously identified backoff gap at source level. Exact-head CI and physical testing, including the tap-during-backoff scenario, are still required.

The external/manual-to-Auto-Mode handoff remains a separate physical acceptance case: verify the watcher is already attached when the old service notification is tapped, and verify the owner marker is consumed before the replacement attempt starts. Do not infer that result from the source contract alone.

## Required validation before merge

1. Tap the service notification while Auto Mode is Connected; confirm it stops and never redials.
2. Tap while a protocol is Connecting, including before the UI publishes Connecting.
3. Tap during the external/manual-to-Auto-Mode skip handoff.
4. Cause an unexpected loss, wait until Auto Mode is in reconnect backoff, then tap the still-visible notification. Confirm the pending recovery/network retry is cancelled and no new dial occurs.
5. After a replacement session is connected, tap an old/stale notification and confirm it cannot stop the new owner.

If test 4 is reproducible, remediation should make the user-stop signal observable at mark time (for example, a registry listener) and retain the last disconnected owner only until the next attempt, while preserving exact owner matching. Do not accept a global/unscoped stop marker: that could stop a replacement session.

No physical device result is claimed in this report.
