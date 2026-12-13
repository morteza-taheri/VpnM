# OpenVPN physical acceptance follow-up

Date: 2026-12-13  
Repository: `morteza-taheri/VpnM`  
Branch: `audit/openvpn-module-wiring`  
Scope: post-acceptance source analysis only; no production behavior change.

## 1. TCP hang — root cause remains unproven

The OpenVPN 2 startup sequence creates the local management listener, starts its reader thread, starts the native child process, then writes the generated profile to the child's stdin. The native stdout reader consumes merged stdout/stderr incrementally through the 64 Ki-character bounded-line reader. On stdout I/O failure it cancels the stdin future and calls `stopProcess()`. The service associates process completion with the exact runner identity and retires the matching management instance.

Auto Mode's OpenVPN connector parses the cached profile, applies VPN Gate authentication defaults, configures split routing and DNS, persists a temporary profile, and starts the existing OpenVPN service. Local parse/persistence/start exceptions are rethrown and classified as neutral local failures rather than endpoint timeouts.

**Interpretation:** the reported TCP socket being ESTABLISHED only proves TCP transport establishment. It does not prove that OpenVPN emitted its initial protocol packet, completed TLS, or reached management readiness. The current code trace does not establish a specific TCP defect. The source does not justify changing the process reader, management socket, or TCP profile generator speculatively.

**Required diagnostic capture:** distinguish (1) child process created; (2) config fully written to stdin; (3) first native stdout/stderr record; (4) management client accepted; (5) first OpenVPN control packet / TLS state; (6) certificate verification; (7) AUTH and TUN setup. Compare VpnM against a known-good OpenVPN client using the same sanitized profile and endpoint. Capture monotonic timestamps, process exit state, management events and socket state. Keep credentials, inline private keys, tokens and full certificates out of logs.

## 2. Handover — existing network callback is not a kill switch

The vendored `DeviceStateReceiver` handles Android connectivity broadcasts. When connectivity disappears, it schedules a delayed pause after `DISCONNECT_WAIT = 20` seconds; when a different network becomes available, it calls the OpenVPN management `network-change` command (or `network-change samenetwork`). The management command asks the existing OpenVPN process to react to the network change. It does not establish Android lockdown or guarantee that all non-VPN traffic is blocked while the tunnel is being rebuilt.

The Auto Mode adapter also dispatches disconnect intents to the active VPN services while changing attempts; its teardown waiter observes lifecycle completion, but it is not a packet-filtering boundary.

**Interpretation:** the physical observation of the carrier public IP during the gap is consistent with the absence of a system-level lockdown policy. A fast reconnect does not close this exposure.

**Immediate controlled test:** enable Android's system-level Always-on VPN and Block connections without VPN (lockdown) for the app, then repeat Wi-Fi→cellular and cellular→Wi-Fi transitions while probing IPv4, IPv6 and DNS from an independent endpoint. Record whether Android blocks traffic or tears down the VPN service. Do not silently enable lockdown or change user settings from the app; this is a user-visible OS policy choice and requires explicit product/UI design if offered in-app.

**Engineering constraint:** do not attempt to keep two ordinary Android `VpnService` TUN interfaces active as a speculative make-before-break fix. Android exposes a single active VPN slot per user/profile, and establishing a replacement interface can replace the prior one. A true in-app fail-closed solution needs an explicitly designed and tested blackhole/lockdown strategy, including boot, permission-revocation, service-crash and app-update behavior. Until then, describe the current mode as reconnecting, not leak-proof.

## 3. Process and management overflow tests

Source inspection confirms that the native stdout limit is enforced before appending another character and that an over-limit line enters the I/O-failure path which calls `stopProcess()`. The management socket path bounds partial and complete lines and calls its session stop path on overflow; shutdown closes the accepted socket and listener and releases pending ancillary descriptors.

These are source/control-flow facts only. They do not prove that Android's child process exits promptly after `Process.destroy()`, that a blocked reader always unblocks on every OEM, or that the LocalSocket/SCM_RIGHTS lifecycle completes under device scheduling. The physical acceptance report correctly leaves both tests BLOCKED / NOT TESTED.

**Required test implementation:**
- Use a real child process fixture (not only a StringReader) that emits an oversized line and then blocks; assert child exit, reader termination, stdin future cancellation, management shutdown and bounded completion.
- For management, use a real Android LocalServerSocket/LocalSocket pair and deliver exact-boundary, one-over-boundary, and CRLF split across writes; assert listener/accepted-socket closure and pending-FD cleanup.
- Run at least API 24 and API 33+.

## 4. CI state for the physical-report commit

- Documentation commit: `0ede0c98f298283f9a5838ffb5df53aa014a8afc`.
- GitHub Actions run: `49124523589`.
- Result: `build-pro` completed successfully; all 35 numbered workflow steps completed without a failed step.
- Signed Pro Release APK build and upload steps completed as configured. The AAB bundle, per-ABI release packaging, release notes and GitHub Release publication steps were skipped. The GitHub Release step was not executed.
- This is CI verification of the documentation commit and configured build/tests, not a rebuild-and-device-retest of the tester's release APK.

## 5. Updated acceptance decision

The physical acceptance remains **NOT APPROVED**. No source change is justified yet for the TCP hang or handover because the evidence does not isolate a code-level root cause and the security policy for traffic outside the tunnel has not been selected.

Closure gates:
1. Controlled TCP comparison with a known-good client and endpoint.
2. Lockdown-on/off handover packet capture for both network transition directions.
3. Real child-process and LocalSocket overflow tests.
4. Global-IPv6 validation.
5. API 24 physical device testing.
6. Complete 30-minute stability run.

No changes were made to `main`, the SoftEther native branch, or the production engine.
