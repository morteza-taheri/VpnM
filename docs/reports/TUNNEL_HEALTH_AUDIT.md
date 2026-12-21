# Tunnel Health Audit

- Repository: `morteza-taheri/VpnM`
- Audit branch: `audit/auto-mode-strict-audit`
- Date: 2026-12-21
- Scope: shared tunnel liveness, protocol-state bridge, Auto Mode loss decision, and UI terminal-state propagation.
- Status: source audit in progress; no production health-policy change in this report.
- Production branch: untouched.

## Verified repository state

- Audit branch compares as 690 commits ahead and 0 behind `main`; merge base is `30bd7c798ecf2a3606bc6ff29888da8761e09be5`.
- The SSTP teardown correction is present in `4184a4b992eabf7cb715bbf8d44d71e441b19f63`.
- The SSTP teardown source-contract regression is present in `1b6e1bd19bcc85dfd940096b3074a45ca398e04c`.
- CI for prior Auto Mode commit `427a0c57ed13b82c1e12d6a7b435c5a318b28d7d`: Android CI PASS and Auto Mode Android Instrumentation PASS.
- Android CI for SSTP teardown commit `4184a4b` was still running at the time of this audit. No result is inferred from the earlier commit.
- No physical-device validation of the SSTP fix has been performed.

## Architecture observed

1. Protocol stacks publish stack-specific lifecycle signals.
2. `TunnelStateWatcher` bridges SoftEther, OpenVPN, and SSTP events and associates terminal events with the stack that actually reported CONNECTED.
3. `TunnelLivenessProbe` runs a shared active socket probe while Auto Mode owns a connected tunnel.
4. `TunnelLivenessWatchdog` applies a 30-second silence window and three consecutive unhealthy samples.
5. `AutoModeController.reportArmedTunnelLoss` arbitrates OS callback, passive tracker poll, and active liveness loss under the session/tunnel ownership lock; it records the loss and applies protocol-specific quarantine/recovery.
6. `AutoModeViewModel.combineAutoModeState` intentionally lets an Auto Mode-owned CONNECTING state dominate a disconnected global tracker. Therefore, a stale controller CONNECTING state is visible as a stale UI CONNECTING state; the ViewModel is not currently a terminal-state repair mechanism.

## Findings

### TH-001 — The active probe proves TCP transport reachability, not application-level internet health

- Severity: HIGH (semantic/diagnostic correctness).
- File: `app/src/main/java/vn/unlimit/vpngate/automode/TunnelLivenessProbe.kt`.
- Evidence: `connectProbeSocket` performs only `Socket.connect(InetSocketAddress(...), timeoutMs)`, then closes the socket. It sends no TLS ClientHello, validates no certificate, sends no HTTP request, and reads no application response.
- The code and comments currently describe this as a completed end-to-end round trip / proof that the tunnel can carry traffic. The evidence is narrower: a TCP handshake completed to one of the configured IP:443 endpoints.
- Consequence: the probe cannot distinguish a TCP listener that accepts connections but does not serve an application from a working HTTPS endpoint. It also cannot establish UDP transport health.
- Required correction: name and log the current result as TCP transport reachability until an application-level probe is implemented. A stronger probe should use bounded TLS verification and a bounded, minimal application response, with independent endpoint fallback and explicit endpoint/SNI identity. Do not disable certificate validation to make the probe pass.
- Required tests: local TLS server with trusted test certificate; successful handshake + valid response; TCP accept followed by no TLS response; invalid certificate; timeout; endpoint fallback; cancellation during handshake/read.

### TH-002 — Existing loopback tests do not exercise application data transfer

- Severity: HIGH (test coverage gap).
- File: `app/src/test/java/vn/unlimit/vpngate/automode/TunnelLivenessProbeTest.kt`.
- Evidence: tests use `ServerSocket` as the endpoint and assert that a connect produces proof. The listener does not accept/read a request or write a response. The “path stops carrying traffic” test closes the listening socket and observes later connection failure.
- Consequence: these tests validate TCP connect behavior only. They do not prove payload transfer, TLS, HTTP, response parsing, or a black-holed established connection.
- Required correction: replace or supplement the loopback fixture with an accepting server that performs a bounded protocol exchange. Keep the existing socket-connect tests but label them as transport-level tests.

### TH-003 — A shared TCP probe is being used to make protocol-specific loss/quarantine decisions

- Severity: HIGH (classification correctness).
- Files: `TunnelLivenessProbe.kt`, `AutoModeController.kt`.
- Evidence: the probe's `start(protocol)` accepts a protocol but does not use it to choose a transport-specific health test. All protocols use the same TCP/443 target set. A watchdog loss is passed into `reportArmedTunnelLoss` with the currently connected protocol, and `noteTunnelUptime` quarantines that server/protocol pair.
- Consequence: a policy that blocks outbound TCP/443 while permitting another useful transport can be misclassified as failure of a SoftEther UDP/NAT-T, OpenVPN UDP, or SSTP session. The shared probe can be useful evidence that the default IP path is degraded, but it is not proof that the selected VPN transport itself failed.
- Required correction: separate (a) generic application-route health from (b) protocol-session health. Generic probe failure must not by itself create a server/protocol penalty or quarantine unless a second independent signal establishes that the selected session is unusable. Prefer protocol-specific active evidence where it is technically meaningful; retain passive stack/OS terminal events as authoritative session-loss evidence.
- Required tests: a UDP-session fixture with TCP probe targets deliberately blocked but a protocol-relevant path alive; verify no protocol penalty from generic probe failure alone. Also test a genuine protocol loss while generic internet probe endpoints remain reachable.

### TH-004 — The watchdog is seeded with a synthetic proof at CONNECTED

- Severity: MEDIUM (semantics and observability).
- File: `AutoModeController.startConnectedWatcher`.
- Evidence: immediately after tunnel-up, the controller calls `watchdog.onProvenAlive(watcherStartedAtMs)` before the first probe has succeeded.
- Consequence: this is a deliberate startup grace baseline, not an observed proof of data-plane health. The distinction is not represented in the watchdog API or logs.
- Required correction: represent startup grace explicitly (for example, an initial-observation state/deadline) rather than naming the CONNECTED callback a proof of life. The first real probe success should be the first positive data-plane evidence.
- Required tests: no first probe success within startup grace; first success after grace; no false loss during the configured ramp-up window; loss threshold begins only after the intended startup policy.

### TH-005 — Doze/screen-off deliberately suspends active loss verdicts

- Severity: MEDIUM (known limitation, not necessarily a defect).
- File: `AutoModeController.startConnectedWatcher`.
- Evidence: while `isScreenOffOrDeviceIdle()` is true, the watchdog baseline is refreshed every poll. Passive OS and stack events remain active.
- Consequence: a silent black-hole can remain undetected while the device is idle/screen-off. This is an explicit false-positive avoidance tradeoff, but it must be visible in diagnostics and acceptance criteria.
- Required correction: document the limitation and measure detection after the device becomes interactive. Do not remove the Doze guard without device evidence; doing so risks disconnecting healthy background tunnels.

### TH-006 — UI correctly preserves controller CONNECTING, but cannot repair a missing terminal transition

- Severity: HIGH when teardown fails or callback delivery is lost.
- Files: `AutoModeController.kt`, `AutoModeViewModel.kt`.
- Evidence: `combineAutoModeState` returns the Auto Mode state unchanged when it is `Connecting`, even when `GlobalVpnTracker` is `DISCONNECTED`. The SSTP device report showed exactly this split: service no longer running while the UI remained CONNECTING.
- Consequence: the UI can remain stuck if the controller's attempt coroutine exits/cancels without publishing a terminal Auto Mode state. This is not fixed by changing the display combiner to prefer the tracker: a tunnel may legitimately be between service callbacks, and the tracker is not the owner of Auto Mode attempt state.
- Required correction: enforce a controller-level terminalization invariant: every admitted attempt must resolve exactly once to Connected, Error, Disconnected/cancelled-by-user, or an explicit teardown-unconfirmed state. Add an attempt-scoped finalizer that may publish only if it still owns the active attempt/session epoch. Do not let a stale attempt overwrite a newer run.
- Required tests: SSTP timeout + service onDestroy; owner-retained teardown; successful teardown with late callback; cancellation by Stop; replacement attempt races; assert state is never left Connecting after the owning attempt has terminally completed.

## Required four-state acceptance matrix

Run independently for SoftEther TCP, SoftEther UDP/NAT-T, OpenVPN TCP, OpenVPN UDP, and SSTP where supported:

| Scenario | Expected protocol module signal | Expected shared health evidence | Expected Auto Mode action |
|---|---|---|---|
| Healthy and idle | Session remains established | Successful active application probe; traffic counters may remain zero | Keep Connected; do not require user payload |
| Healthy and carrying traffic | Session remains established; byte counters advance | Probe succeeds; real traffic is independently observed | Keep Connected; throughput history may qualify separately |
| Session reports connected but data path is black-holed | Stack may remain CONNECTED | Repeated application probes fail; passive loss may be absent | Mark health degraded, then declare loss only after corroborated policy threshold; teardown and recover |
| Server/session actually disconnects | Stack terminal event or OS revocation | Probe may fail or may still reach public internet via a different route | Treat stack/owner-correlated event as session loss; recover without confusing generic internet reachability |

Additional negative controls:
- Public probe endpoints blocked while another application destination works.
- TCP/443 blocked while UDP traffic remains usable.
- DNS unavailable while direct-IP route remains usable.
- VPN server control channel alive but user-plane forwarding black-holed.
- Physical uplink loss and recovery.
- Screen-off/Doze followed by screen-on.
- Stale loss callback from a previous protocol after a new protocol connects.
- Third-party/manual VPN present; Auto Mode must not claim or tear it down.

## Next implementation sequence

1. Preserve the current SSTP teardown fix and finish its CI validation; then run the targeted Auto Mode instrumentation workflow for the new commit. Do not claim physical validation.
2. Add attempt-scoped terminalization in the controller and deterministic tests before changing the UI combiner.
3. Split generic route reachability from protocol-specific session health and prevent a generic TCP probe failure from directly charging/quarantining a UDP protocol.
4. Upgrade the probe to verified TLS + bounded application response, retaining multiple independently operated targets and strict timeouts. Never accept all certificates.
5. Add the four-state and negative-control tests; only then run physical tests on the Redmi Note 10 using isolated protocol rounds and the repository's Auto Connect/server database path.

## Acceptance boundary

A passing JVM suite proves controller policy only. Android instrumentation proves service/lifecycle wiring in its test environment. Only physical tests with the selected protocol, confirmed tunnel routing, and actual traffic prove the device path. Keep those three evidence classes separate.

No production code is changed by this report. The audit branch remains separate from `main` and the OpenVPN audit branch.

## Follow-up implementation — exceptional run terminalization (2026-12-21)

Implemented on the audit branch after the initial source review:

- `AutoModeController.runAutoMode` now registers a completion handler on the exact run Job.
- If that Job completes exceptionally while it still owns the current session epoch and the controller state is still `Connecting`, the controller publishes `ERROR_ATTEMPT_ABORTED`.
- The guard checks both Job identity and session epoch. A stale run cannot overwrite Stop or a replacement run.
- The completed Job handle is released in a `finally` block, so a synchronous state/notification callback cannot strand the admission slot or clear a newer Job.
- Normal completion (`cause == null`) is untouched; explicit Stop invalidates the epoch before cancellation and is therefore untouched.

Commits:
- `6b024a7068a0f1fac7f744c77827bca5e42a3d6c` — initial completion-handler guard.
- `13c6b7ac9b5f2710e54bcdd0e4abfb3aeba417e9` — source-contract regression.
- `3d952578180486a0149e8cce2af2e0cf856619bf` — release the run handle in finally.
- `89926f67d41f9ed87305c878e22c28a0194086c6` — assert the finally ownership-release contract.

Validation boundary:
- Android CI and Auto Mode Android Instrumentation were queued for commit `3d95257` (runs 3695 and 115 respectively) when this note was written.
- The latest test-only commit `89926f6` has no separately reported workflow run yet.
- The added regression is a source-contract test, not a coroutine race simulation. A deterministic behavioural test that drives an actual CONNECTING run into exceptional completion remains required before treating this guard as fully validated.
- No physical-device result is claimed.
## Follow-up review — exceptional completion and attribution (2026-12-21)

### TH-007 — exceptional CONNECTING completion had no user-specific explanation

- Severity: MEDIUM (user recovery / diagnosability).
- Evidence: ERROR_ATTEMPT_ABORTED was emitted by the new completion guard, but AutoModeScreen only mapped the older terminal error identifiers. The new identifier therefore fell through to the generic Auto Mode message.
- Change: added explicit English and Persian strings and mapped the identifier in the error UI.
- Files: app/src/main/java/vn/unlimit/vpngate/ui/screens/automode/AutoModeScreen.kt, app/src/main/res/values/strings.xml, app/src/main/res/values-fa/strings.xml.
- Verification: fetched the branch versions after the writes and confirmed both resources and the UI mapping are present.

### TH-008 — completion guard now has behavioral unit coverage

- Added behavioral tests that invoke the actual terminalization helper through its test seam:
  - current epoch + same Job + CONNECTING + exceptional cause => Error(ERROR_ATTEMPT_ABORTED) and the owned Job slot is cleared;
  - replaced Job => stale completion cannot overwrite CONNECTING or clear the replacement;
  - stale epoch => no state/job mutation;
  - normal completion (cause == null) => no aborted error and no cleanup side effect from this exceptional-only guard.
- The older source-contract test remains, but these new tests assert actual StateFlow and Job identity outcomes.
- Limitation: these are deterministic JVM behavioral tests of the terminalizer seam; they do not yet drive a full launched runAutoMode() coroutine through a real teardown/restart race, nor do they replace Android instrumentation or physical-device verification.

### TH-009 — generic liveness loss is still coupled to protocol quarantine

- Confirmed call chain: the silent watchdog path calls reportArmedTunnelLoss(..., LOST_SILENT); the shared loss funnel unconditionally calls noteTunnelUptime(dropped, droppedProtocol); that method calls ServerQuarantine.onTunnelLost(server|protocol, uptime).
- TunnelLivenessProbe is protocol-agnostic and proves only that a TCP socket can complete a connect handshake to one of a small set of public TCP endpoints. It does not validate TLS identity, HTTP response semantics, or the health of the VPN protocol's own transport.
- Consequence: repeated short-lived sessions can earn a server/protocol quarantine strike based on generic TCP reachability evidence. The existing per-protocol key prevents cross-protocol quarantine, but does not make the evidence protocol-specific.
- Decision: do not silently broaden the probe or simply increase its timeout. The next policy change must separate (a) tunnel/session loss and recovery from (b) server/protocol fault attribution. In particular, external revocation, passive tracker loss, and ambiguous generic probe silence should not automatically be treated as equivalent evidence of a server defect.
- Required tests before changing policy: TCP/443 blocked while UDP remains useful; public probe endpoints blocked while another HTTPS destination works; actual tunnel black-hole; genuine server-side close; mobile network handover; OS VPN revocation. Assert both reconnect behavior and quarantine strike counts.

### Current validation status

- Branch: audit/auto-mode-strict-audit.
- The branch remains 700 commits ahead of main and 0 behind at the time of this update.
- UI mapping and both localized resource entries were confirmed present on the branch.
- The new behavioral tests were committed, but have not yet been reported as executed locally or by CI.
- GitHub Actions Android CI for the test commit is pending (run 50798369917); no PASS/FAIL conclusion is available yet.
- No physical-device result is claimed.
### TH-010 — ambiguous tunnel-loss evidence can consume retry budget and suppress a healthy protocol

- Severity: HIGH (automatic recovery correctness).
- Evidence: the three armed loss origins currently pass LOST_EXTERNAL (OS/system VPN revocation), LOST_PASSIVE (GlobalVpnTracker reports disconnected), or LOST_SILENT (generic TCP probe silence) into one reportArmedTunnelLoss funnel.
- The funnel records the loss and unconditionally calls noteTunnelUptime(dropped, droppedProtocol). That method does not inspect the loss reason; it always feeds uptime into ServerQuarantine for the server/protocol key.
- The same loss starts onUnexpectedDisconnect. That recovery decision increments attemptsPerProtocol for the dropped server/protocol and eventually excludes that protocol when the configured retry allowance is spent. It deliberately places the dropped server first for remaining protocol attempts.
- Therefore an ambiguous liveness verdict can have two independent penalty paths: quarantine strikes/cooldown and per-protocol reconnect allowance consumption. A probe false positive can eventually remove a usable protocol from Auto Connect, not merely cause one reconnect.
- Important mitigating evidence: GlobalVpnTracker already tracks VPN-network generations and suppresses a delayed old-network loss if a newer VPN network became available; its recheck delay is 50 ms. This reduces the Wi-Fi/mobile handover race but does not make the liveness probe protocol-aware or classify OS revocation / passive loss cause.
- The probe currently tries four public TCP/443 endpoints only. The probe code comments mention public endpoints on 443 or 53, but DEFAULT_TARGETS contains only TCP/443. The test suite covers loopback reachability, black-hole after listener close, cancellation, and lifecycle generations; it does not cover TCP/443 blocked while UDP route remains useful.
- Decision: do not simply remove quarantine or retry limits, because that can create unbounded redial loops. Before changing penalties, add an explicit loss-evidence classification and test it end-to-end. Generic probe silence must be treated as ambiguous unless independent evidence corroborates loss; external revocation and passive tracker loss should not automatically be interpreted as a remote server fault. Recovery may still reconnect, but ambiguous events need a bounded policy that does not silently exhaust a healthy protocol's server-specific budget.
- Required regression assertions: after a scripted TCP-probe-only failure with a still-usable UDP path, (1) no CONNECTED tunnel is torn down, or if independent loss evidence exists the event is marked ambiguous; (2) ServerQuarantine.strikesFor(server|protocol) is unchanged; (3) attemptsPerProtocol is not consumed as a server fault; (4) a later real server-side failure still triggers the configured recovery policy.

### CI refresh (2026-12-21)

- The branch compare confirms 701 commits ahead of main and 0 behind.
- Android CI run 50798453677 (run number 3702) is in progress; build-pro is still on the native Hev verification step, while unit tests and Auto Mode instrumentation compilation have not started yet.
- Run 50798369917 did not return any jobs in the latest jobs query; it is not evidence of a passing run.
- No test result or physical-device result is claimed for the latest behavioral tests.
### TH-011 — probe routing is correctly included in the app tunnel, but its protocol parameter is not used

- Severity: MEDIUM (coverage / misleading API contract).
- Verified OpenVPN Builder allow-list wiring explicitly adds the VpnM package when allow-list mode is active, and its disallow-list path skips self-exclusion. Verified SoftEther TUN wiring filters the app's own package out of excludedApps before addDisallowedApplication. Thus the app-owned liveness socket is intended to traverse the TUN for these stacks rather than silently bypassing it.
- TunnelLivenessProbe.start(protocol) accepts the selected protocol but the current implementation does not use that argument to select a transport, target, or evidence policy. Every protocol uses the same four public TCP/443 endpoints.
- The implementation therefore provides a generic route reachability signal, not a protocol-specific health signal. It cannot establish that SoftEther UDP, OpenVPN UDP, SSTP, or a TCP VPN control/data session itself is healthy.
- Test gap: the current probe unit tests use one loopback TCP listener (or a scripted connector) and do not assert per-protocol probe behavior. No UDP response/payload probe or mixed-transport negative control exists.
- Additional documentation inconsistency: the DEFAULT_TARGETS comment says endpoints are on 443 or 53, while the actual list contains only port 443. The implementation currently has no UDP/53 or TCP/53 target.
- Decision: retain self-routing (it is required for meaningful tunnel-path testing), but make the API explicit: either remove the unused protocol argument and name the signal generic route reachability, or implement an evidence strategy with separately validated transport probes. Do not call this protocol health until such evidence exists.
### TH-012 — ambiguous loss no longer penalizes a server or consumes a successful reconnect dial

- Severity: HIGH (Auto Connect recovery correctness).
- Root cause: the three current armed loss origins (LOST_EXTERNAL, LOST_PASSIVE, LOST_SILENT) establish that the local VPN tunnel disappeared, but none establishes that the remote server caused it. Previously every origin updated ServerQuarantine and the recovery ordering re-seeded the dropped candidate first. A reconnect that had reached CONNECTED could also retain its per-server/protocol reconnect-dial charge after a system/network-side loss.
- Production change: introduced TunnelLossPolicy with fail-closed server attribution. Only the explicit SERVER_CONFIRMED_FAILURE evidence token is eligible to update ServerQuarantine. All current watcher reasons, UNKNOWN, and future unreviewed reasons remain ambiguous by default.
- For an ambiguous loss, the controller now (1) refunds exactly one dial from attemptsPerProtocol only when the lost tunnel's captured Connected.origin was AUTO_RECONNECT, (2) does not update ServerQuarantine, and (3) rotates the dropped server behind other candidates for the next recovery cycle. Genuine connect attempts that never reached CONNECTED still consume their normal dial allowance.
- The loss reason remains recorded in history; this change does not suppress recovery or hide the disconnect. Session-wide bounded recovery backoff remains active. If there is only one candidate, the next cycle can retry it because no alternative exists; it is not permanently excluded.
- Added TunnelLossPolicyTest for all three armed reasons, fail-closed UNKNOWN, reconnect-dial refund semantics, and explicit server-confirmed evidence. Updated AutoModeQuarantineTest so the controller-level regression asserts that an ambiguous loss moves from alpha to beta without adding a quarantine strike.
- Important limitation: no current production watcher emits SERVER_CONFIRMED_FAILURE. This is deliberate: no existing watcher has evidence strong enough to justify server-specific quarantine. The old rapid-flap quarantine behavior must not be re-enabled until a real server-attributable signal is designed and tested.

### TH-012 validation status

- Commits: 1883372 (loss funnel and retry refund wiring), 184193e (policy), 8b6f8e1 (policy tests), d45664c (fail-closed quarantine), a75598e (fail-closed test), ee5029f (recovery signature cleanup), 6d62330 (controller regression test).
- Android CI run 50800051759 (run 3722) was pending when this report was updated; no test execution result is claimed yet.
- Branch compare: 710 commits ahead of main, 0 behind. main and OpenVPN audit branch remain untouched.
- No physical-device verification is claimed.
- Additional behavioral regression: AutoModeQuarantineTest now runs a one-server scenario with retryLimit=1, allows an AUTO_RECONNECT tunnel to establish, injects a second ambiguous loss, and asserts the controller reconnects again because the established reconnect dial was refunded. This catches the actual exhaustion failure, not just the pure policy arithmetic.
- Additional test commit: e6f6523.
- CI refresh: the test commit had not yet produced a workflow run in the GitHub API response; run 3722 for the earlier controller-policy commit remained without job data. Validation is therefore still pending, not passed.
### TH-013 — active liveness probe now follows the VPN protocol transport

- Severity: HIGH (false-positive tunnel loss for UDP protocols).
- Root cause: AutoModeProtocol already exposes probeTransport (UDP for SOFTETHER_UDP and OPENVPN_UDP; TCP for SOFTETHER_TCP, OPENVPN_TCP and MS_SSTP), but TunnelLivenessProbe.start(protocol) ignored the argument and always used TCP/443. Thus TCP/443 filtering could make an otherwise usable UDP tunnel appear dead.
- Production change: TunnelLivenessProbe now selects endpoints using protocol.probeTransport. TCP protocols retain independent anycast TCP/443 connect probes. UDP protocols send a real DNS A query to independent resolver IPs on UDP/53 and accept proof only after receiving a response with the matching transaction ID and DNS QR bit. A UDP send alone is not accepted as proof. The UDP socket is explicitly closed on coroutine cancellation so stop() does not strand a blocking receive worker.
- Test coverage: existing loopback TCP tests now explicitly use TCP protocols; new tests assert UDP protocols call the UDP connector and never TCP, a failed UDP probe never falls back to TCP, a real local UDP responder with a matching DNS response produces proof, and a mismatched DNS transaction ID is rejected.
- Expected effect: when TCP/443 is filtered but the UDP/53 resolver path works through the tunnel, SOFTETHER_UDP / OPENVPN_UDP no longer lose liveness solely because the TCP probe failed. TCP-based protocols retain their TCP-specific signal.
- Limitation: UDP/53 DNS response is still a generic route-level signal, not a heartbeat from the VPN server. If all configured UDP/53 resolvers are blocked while the VPN's own UDP service remains usable, a false negative remains possible. A future stronger design would use protocol-native peer acknowledgements where available or require independent corroboration before destructive recovery.

### TH-013 validation status

- Commits: a473552 (protocol-matched probe transport), c30b172 (UDP transport selection tests), f60ec65 (cancellable UDP socket), 76ff9f5 and d3b1e69 (real UDP response and mismatch tests/import), plus test cleanup commits 12ba96a and 4039070.
- GitHub Actions for earlier probe commits were cancelled by newer pushes (runs 50800384820, 50800661035); latest Android CI run 50800685463 (run 3734) was pending when checked. Cancellation is not a test failure or pass; no green result is claimed.
- The controller policy fix and transport-aware probe are committed on audit/auto-mode-strict-audit only. No main/OpenVPN branch changes and no physical-device result are claimed.
### TH-014 — neutral handling needed bounded pacing to avoid one-server reconnect loops

- Severity: HIGH (recovery stability after removing false server penalties).
- Follow-up to TH-012: refunding successful reconnect dials and refusing to quarantine ambiguous losses is correct for attribution, but by itself a one-server catalogue could reconnect immediately forever because AutoModeRecoveryPolicy.recordSuccess() resets its consecutive-failure ladder as soon as each tunnel reaches CONNECTED.
- Production change: added AmbiguousLossBackoff, a session-wide (not server-keyed) exponential delay for repeated short-lived ambiguous losses. Defaults: 1 s base, 60 s cap, rehabilitation after 120 s of tunnel uptime. It never increments server strikes, never consumes protocol retry allowance, and never permanently excludes a protocol. Explicit Stop/Disconnect and a fresh user-start reset it; internal recovery retains it.
- The controller captures the lost tunnel uptime before state teardown, records the neutral backoff, and applies max(existing recovery delay, ambiguous backoff) before reconnect. This bounds rapid loops even when the catalogue contains only one server, while multi-server recovery still orders alternatives before the dropped server after quality sorting.
- Added AmbiguousLossBackoffTest for exponential growth, cap, stable-uptime rehabilitation and reset. AutoModeQuarantineTest injects a millisecond backoff for deterministic controller tests; AutoModeControllerTest and AutoModeReconnectTest inject zero delay to preserve their pre-existing timing assumptions.
- The ambiguous-loss ordering regression deliberately gives alpha a much higher quality score than beta; it asserts beta is still tried first after alpha's ambiguous loss, proving the avoid-key is applied after quality sorting rather than relying on list order.
- Confirmed-server evidence remains an explicit opt-in token (SERVER_CONFIRMED_FAILURE); the controller test verifies it still reaches ServerQuarantine. No current production watcher emits this token, because current watcher evidence cannot identify a remote server fault.

### TH-014 validation status

- Additional commits: 797fdb9 (session-wide backoff), 6d3ea67 (controller wiring), bb49ccd (fast deterministic integration tests), dbd9942 (backoff unit tests), 4429c0f and 5b30341 (legacy test timing), 124c687 (post-quality avoid ordering), 55bdffa (high-quality dropped-host regression), 93318af (recovery ordering documentation), 2ae4fc2 and feb33b4 (loss-reason test seam and confirmed-server regression), 06de7bb (loss-transition synchronization in tests).
- Latest branch compare before this report: 738 commits ahead of main, 0 behind. main and OpenVPN audit branch remain untouched.
- Android CI run 50801949330 (run 3750) was pending when last checked; no PASS/FAIL result is available. Auto Mode instrumentation run 50801393399 was cancelled during SDK/emulator provisioning after successive branch pushes; it did not execute the instrumentation test step.
- No physical-device verification is claimed. The remaining device check is the real negative control: TCP/443 filtered while UDP-based VPN traffic and UDP/53 DNS response remain usable; confirm the UDP tunnel stays connected and Auto Mode does not consume its retry allowance.
### Validation correction (2026-12-21)

- Android CI run 50801949330 (run 3750), previously observed as pending, was subsequently cancelled before any job data was produced. The following documentation commit did not return a new workflow run in the latest query. Therefore the current code and tests remain unverified by CI; do not treat the pending/cancelled runs as a pass.
- The latest branch head after this correction is 739 commits ahead of main and 0 behind.
