# OpenVPN 2 Runtime Process Lifecycle Audit

**Branch:** `audit/openvpn-native-reproducible-build`  
**Scope:** OpenVPN 2 Java child-process startup, stdin hand-off, cancellation, service teardown, and stale-runner completion.  
**Status:** PARTIAL — source-level lifecycle review and a targeted regression test added; Android CI and physical-device runtime acceptance remain separate gates.

## Evidence reviewed

- `vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVPNThread.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVPNService.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/VPNLaunchHelper.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVpnManagementThread.java`
- `app/src/test/java/de/blinkt/openvpn/core/OpenVPNThreadStopProcessTest.java`

## Finding: stdin hand-off must terminate on every startup path

The service starts the process runner and then synchronously waits for `OpenVPNThread.getOpenVPNStdin()` before writing the generated profile. The hand-off is a `FutureTask`.

A process-start exception outside the narrow `IOException | InterruptedException` handling path (for example a runtime failure from process creation) could escape to the runner's outer catch while leaving the stdin future incomplete. The service command thread could then remain blocked waiting for stdin, preventing the normal partial-start teardown path from running.

### Change applied

- Replaced the raw stdin future with a small `StdinFuture` that can be completed exceptionally by the runner.
- The runner now publishes startup exceptions to the waiting service thread.
- The runner's `finally` block guarantees that a still-pending hand-off is failed rather than left pending.
- `stopProcess()` cancels the hand-off before attempting child termination, so a concurrent service wait is released even when cancellation wins before process publication.
- Added a regression test asserting that a native startup failure reaches the waiting caller as an `ExecutionException` with the original cause.

## Existing lifecycle protections verified in source

- Process-stop intent is published before the process reference is read; a process published after cancellation is immediately destroyed.
- OpenVPN 2 completion is associated with the exact runner object; stale runner completion is ignored by the service.
- Service replacement requests management shutdown, then destroys the exact OpenVPN 2 process before joining its Java reader thread.
- Management teardown closes both accepted and listening local sockets, including the early-start case where the native process has not connected yet.
- Service teardown retires the exact management instance and unregisters its associated device-state receiver.
- VPN permission revocation is published before queued cleanup, and subsequent start requests are rejected.

## Remaining runtime gates

This is not proof of a working VPN session. The following still require execution on Android devices and a permitted live OpenVPN endpoint:

1. Confirm the child executable actually starts on-device on API 24–25 and a current Android release.
2. Confirm JNI calls and native management socket/SCM_RIGHTS descriptor exchange work at runtime.
3. Confirm TUN establishment, TLS negotiation, bidirectional traffic, and clean disconnect.
4. Repeat stop/restart under rapid cancellation, network loss, and server-side disconnect; verify no orphan child process or stale management socket remains.
5. Capture process exit code, service state transitions, and logcat evidence for each run.

No production binary, release artifact, or `main` branch was changed by this audit.
