# SSTP Auto Mode: immediate post-TUN disconnect investigation (2026-12-25)

## Device evidence supplied by the maintainer

On Xiaomi Redmi Note 11 / Android 13, Auto Mode configured with only `MS_SSTP` and a 15 s per-protocol budget repeatedly reaches `ATTEMPT_CLASS CONNECTED outcome=TUNNEL_UP`, publishes `ROOT_STATE=true`, and reports success. Within approximately 0.30–0.85 s, SSTP logs `kill() called, isReconnectionRequested=false`; Auto Mode then reports `Tunnel disconnected externally / revoked by system` and starts its reconnect policy.

Observed post-TUN disconnects:
- `public-vpn-150`: three successful TUN_UP events, each followed by immediate kill.
- `public-vpn-123`: one immediate post-connect loss; a later attempt times out at the full 15 s budget.
- `vpn176878445`: TUN_UP followed by immediate kill.
- `vpn650475175`: separate pre-connect `java.net.ConnectException`; correctly classified as unattributed failure and should not be conflated with post-connect loss.

## Source audit

Reviewed at SSTP branch head `195d79bf04967207587e0f0bfc55b8ad274d948e`:
- `Controller.launchJobMain()` sets ROOT_STATE true only after IPTerminal reports that `VpnService.Builder.establish()` returned a live TUN descriptor.
- After that it launches OutgoingManager, installs NetworkObserver, then waits for a terminal message at `Where.SSTP_CONTROL`.
- `Controller.kill()` is called from at least three materially different causes: the CoroutineExceptionHandler, `failConnection()`, and `SstpVpnService.handleUnderlyingNetworkUnavailable()`; explicit service disconnect/onDestroy also request cleanup.
- The current log line only records `isReconnectionRequested`; it does not identify the caller/cause.
- `SstpVpnService.handleUnderlyingNetworkUnavailable()` can request `kill(true)` when the selected physical/bootstrap network is considered unavailable. The supplied log's `kill(false)` values suggest that this specific callback is not the direct caller for those events, but the log output is insufficient to prove the origin.
- `NetworkObserver` observes VPN link properties and updates status; it does not call Controller.kill().
- `TunnelStateWatcher` only reports a loss after it has seen SSTP ROOT_STATE=true and then false. It labels the event as external because it receives no reason code from SSTP. This is a downstream classification, not proof Android revoked the VPN.
- The supplied stack trace for `vpn650475175` is a connection-establishment failure before TUN and is unrelated to the immediate post-TUN kills.

## Findings / current confidence

1. **Confirmed:** Auto Mode sees a successful TUN establishment, then the SSTP service/controller is torn down almost immediately.
2. **Confirmed:** Current SSTP kill diagnostics do not identify the trigger; Auto Mode's `LOST_EXTERNAL` is ambiguous and must not be interpreted as confirmed Android revocation.
3. **Not yet proven:** Whether the post-TUN kill originates from an exception in the post-establishment control/read loop, a service lifecycle callback (including system revoke), an explicit disconnect path, or a stale/reentrant service command.
4. **Separate failure:** Some candidates genuinely fail to establish a TCP connection or exceed the configured 15 s attempt budget.

## Required corrective work (SSTP module branch only)

- Add a typed, privacy-safe teardown reason enum and include it in every Controller.kill call path: controller coroutine exception, PPP/SSTP terminal error, physical network unavailable, explicit user disconnect, service onDestroy/revoke, and Auto Mode cancellation.
- Add an Android `VpnService.onRevoke()` override that logs a distinct system-revocation reason before delegating to the normal teardown path; ensure it cannot accidentally schedule reconnection for an explicit system revoke.
- Record a session generation and monotonic timestamp for ROOT_STATE true/false, plus the originating reason, so the watcher can distinguish a real system revoke from an internal controller failure.
- Preserve the original exception class and safe stack frames when the exception handler initiates teardown; do not log exception messages that could contain credentials or endpoint secrets.
- Add tests for each kill source, stale generation callbacks, and no reconnect on explicit/system revoke. Add a service-level test seam to verify the post-TUN path.
- Do not change Auto Mode's retry budget or quarantine policy to mask this lifecycle bug.

## Acceptance criteria

- For an established SSTP session, every ROOT_STATE false event has a non-empty, generation-matched reason.
- A peer/server/control-plane failure is attributed to the active SSTP candidate and is not reported as an unexplained Android revoke.
- A genuine Android onRevoke is distinguishable and does not trigger an uncontrolled reconnect loop.
- A stale teardown from generation A cannot stop generation B.
- Physical test on the maintainer's Redmi Note 11 confirms stable SSTP traffic beyond the current 90 s grace period and successful explicit disconnect/reconnect.

No production behavior was changed in this investigation. This is a source-backed diagnosis and a targeted instrumentation plan; the exact kill caller is not yet established.
