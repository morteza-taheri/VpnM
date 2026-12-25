# SSTP Auto Mode — Immediate Post-TUNNEL_UP Loss Forensics

Date: 2026-12-25
Scope: Auto Mode + SSTP lifecycle; no protocol behavior change in this diagnostic commit.
Device/build context: User-reported physical run on VpnM Pro 2.4.38 / versionCode 173, Xiaomi Redmi Note 11, Android 13.
Evidence: User-supplied Logcat excerpt beginning 18:26:19.

## Executive finding

Multiple MS-SSTP attempts reach Auto Mode's `TUNNEL_UP` classification and then invoke `SstpController.kill(false)` within approximately 0.3–0.85 seconds. The Auto Mode watcher subsequently reports the VPN as externally disconnected/revoked. This is not equivalent to a failed initial dial: SSTP reached the connected/TUN state first.

The excerpt does not contain a caller stack for `kill()`, an Android `VpnService.onRevoke()` marker, an accepted owner-scoped disconnect-intent marker, or the service's `onDestroy()` reason. Therefore it proves the timing and lifecycle symptom, but not who initiated teardown. Do not attribute this to the VPN Gate endpoint or change server quarantine policy on this evidence.

## Event sequence

- `public-vpn-150`: TUNNEL_UP at 18:26:27.196; kill(false) at 18:26:27.492 (~296 ms later).
- Retry 1: TUNNEL_UP at 18:26:35.566; kill(false) at 18:26:36.423 (~857 ms later).
- Retry 2: TUNNEL_UP at 18:26:43.570; kill(false) at 18:26:43.895 (~325 ms later).
- `public-vpn-123`: TUNNEL_UP at 18:27:03.704; kill(false) at 18:27:04.055 (~351 ms later).
- `vpn176878445`: TUNNEL_UP at 18:27:34.959; kill(false) at 18:27:35.332 (~373 ms later).

Each successful attempt is followed by `Tunnel disconnected externally / revoked by system`, classified `LOST_EXTERNAL`. The app then starts another Auto Mode run. The same server/protocol reconnect allowance is consumed, eventually causing candidate rotation.

A separate `vpn650475175` attempt throws `java.net.ConnectException` during socket connect and is classified `UNATTRIBUTED_ERROR`; this is an independent dial failure and does not explain the earlier post-connect teardown.

A separate `public-vpn-123` attempt reaches the configured 15-second deadline and is correctly classified `TIMEOUT_NO_VERDICT`; this is also distinct from the immediate post-connect losses.

## Source trace

Reviewed:
- `app/src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt`
- `app/src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt`
- `app/src/main/java/vn/unlimit/vpngate/automode/TunnelStateWatcher.kt`
- `sstpClient/src/main/java/kittoku/osc/service/SstpVpnService.kt`
- `sstpClient/src/main/java/kittoku/osc/control/Controller.kt`

Confirmed source behavior:
1. Auto Mode fast-path success publishes the connected session and returns without intentionally calling adapter teardown.
2. SSTP teardown dispatch is owner-scoped and maps `MS_SSTP` only to `SstpVpnService.ACTION_VPN_DISCONNECT`; it does not broadcast to other VPN engines.
3. An accepted disconnect intent enters `SstpVpnService.onStartCommand`'s non-CONNECT branch, increments session generation, calls `controller?.disconnect()`, clears the controller and closes the service.
4. `Controller.disconnect()` invokes `kill(false)`. Thus the observed `kill(false)` is consistent with an explicit service disconnect or service destruction, but the current excerpt does not distinguish them.
5. The SSTP controller's unexpected connection exception handler and protocol failure path can also call `kill()`; those paths log an error/terminal callback. No such error is shown immediately before the repeated post-TUN kills in the supplied excerpt.
6. The SSTP service has generation-aware `closeIfCurrent` protection for cleanup completion. This guards stale cleanup from closing a replacement generation, but does not explain the origin of the first disconnect.

## Required diagnostic gap closure

Before changing lifecycle behavior, add narrowly scoped, credential-free reason markers:
- At SSTP `onStartCommand`: action, startId, expected owner token match/mismatch (never token value), session generation, and whether CONNECT or DISCONNECT branch was accepted.
- At SSTP `onDestroy`: generation and whether a controller existed.
- Override/log `VpnService.onRevoke()` explicitly before delegating to superclass/normal teardown.
- At Auto Mode adapter's SSTP disconnect dispatch: attempt key, reason enum/call-site, and whether expected owner matched; do not log the owner token itself.
- At `Controller.kill()`: distinguish invocation origin (disconnect intent, onDestroy, transport exception, protocol failure, network recovery) with a typed reason rather than only the boolean reconnection flag.

Then reproduce one SSTP attempt with log capture starting before the Auto Connect tap. Correlate service startId/generation with Auto Mode attempt key. If a DISCONNECT intent is accepted, trace its originating adapter call. If no intent is accepted but onDestroy occurs, inspect Android VPN replacement/revocation and foreground-service lifecycle. If onRevoke occurs, investigate why Android revoked the VPN. If neither occurs, inspect the SSTP controller's own terminal callbacks.

## Safety / decision

- Do not quarantine these endpoints based on `LOST_EXTERNAL`; current attribution is explicitly ambiguous.
- Do not lengthen the 90-second liveness grace as a workaround; the observed loss occurs within one second and grace only delays detection.
- Do not suppress `kill(false)` or ignore Android revocation; that could leave a stale TUN/service owner.
- Keep the user's 2.4.38 physical test build unchanged while collecting the next diagnostic capture.
- This is a confirmed lifecycle symptom with an unresolved initiator, not yet a confirmed root cause or code fix.
