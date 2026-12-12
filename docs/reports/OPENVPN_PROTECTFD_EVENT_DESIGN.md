# OpenVPN PROTECTFD failure event design

Date: 2026-12-12
Repository: `morteza-taheri/VpnM`
Audit branch: `audit/openvpn-module-wiring`
Scope: design-only continuation of OVN-13. No runtime code or native binaries changed.

## Executive result

The Java-to-Auto-Mode path has an existing terminal-attempt callback, but it is deliberately driven only by OpenVPN `LEVEL_AUTH_FAILED`. Reusing that status for `VpnService.protect(fd) == false` is unsafe because Auto Mode maps the callback to `NATIVE_ERROR`, which is recorded as a server rejection. Reusing `LEVEL_NOTCONNECTED` or a generic native connection failure is also unsafe: before a tunnel is established, the watcher does not complete the armed attempt on that status, so the result can become a timeout and create a server-specific wedge.

The recommended design is a **typed, attempt-scoped local failure event**, separate from the OpenVPN connection-state enum and from remote endpoint failure. The event must carry an attempt/session token from the Auto Mode launch through the Android service and management thread back to the watcher. No implementation should be attempted until this correlation token is plumbed and the pinned native source/build path is available.

## Confirmed current path

### 1. Descriptor request and Android acknowledgement

`OpenVpnManagementThread.processNeedCommand()` handles the synchronous `NEED-OK: 'PROTECTFD'` request. It initializes `status = "ok"`, dequeues the descriptor and calls `protectFileDescriptor()`, then sends `needok 'PROTECTFD' ok` without consulting a result.

`protectFileDescriptor()` currently returns `void`. It extracts the integer descriptor reflectively, calls `mOpenVPNService.protect(fdint)`, logs when Android returns false, and closes the transferred descriptor. Reflection/extraction errors are logged and return without an explicit negative response. A missing descriptor is passed to the helper and is caught as a `NullPointerException`; the caller still replies `ok`.

The asynchronous legacy `PROTECTFD:` command branch has no response channel. The pinned native synchronous `management_android_control(... GET_USER_PASS_NEED_OK ...)` path uses the `NEED-OK` branch.

### 2. Service status transport

`VpnProfile.doUseOpenVPN3(Context)` in the audited source returns `false` unconditionally (comment: `Never use OpenVPN3`). Consequently the current app path always selects the classic OpenVPN 2 process and its `OpenVpnManagementThread`; the OpenVPN 3 management branch is not the active path for these profiles. The PROTECTFD findings therefore apply to the shipped/selected runtime path, not merely to a dormant compatibility branch.


`OpenVPNService` starts a dedicated `OpenVpnManagementThread` for the classic OpenVPN core and registers itself as a `VpnStatus.StateListener`. `VpnStatus.updateStateString()` synchronously updates its process-wide last-state snapshot and invokes every registered state listener. This is a general connection-state channel, not an appropriate typed local-failure API: inserting a fabricated state string would alter global UI/service state and could be overwritten by the next native state message.

### 3. Auto Mode watcher and adapter

`TunnelStateWatcher.updateState()` completes `onAttemptFailed` only when the OpenVPN status is `LEVEL_AUTH_FAILED`. It reports `LEVEL_NOTCONNECTED` as a loss only when `connectedStack == OPENVPN`, which is normally false before the first successful tunnel establishment.

`AndroidConnectionAdapter.armTunnelWatch()` creates three independent deferreds: tunnel-up, native-busy, and terminal-attempt-failure. `awaitArmedTunnel()` races those deferreds against the timeout and captures the winning facts before clearing the arm. `awaitArmedOutcome()` currently maps the captured terminal-failure flag to `AttemptOutcome.NATIVE_ERROR`; otherwise it returns `NATIVE_BUSY` or `TIMED_OUT`.

### 4. Controller classification

The existing `NATIVE_ERROR` path is an endpoint/server failure and is eligible to create server rejection evidence. The `TIMED_OUT` path is nominally neutral, but still records a session wedge against the candidate. Neither outcome is suitable for a local Android socket-protection failure.

## Recommended implementation contract

### Event type and correlation

Introduce a dedicated local failure event, conceptually:

- code: `LOCAL_SOCKET_PROTECTION_FAILED`
- source: `OPENVPN_PROTECTFD`
- attempt token: immutable token assigned before Auto Mode launches OpenVPN
- optional diagnostic detail: one of `PROTECT_RETURNED_FALSE`, `FD_MISSING`, `FD_EXTRACTION_FAILED`, `PROTECT_REMOTE_EXCEPTION`, or `MANAGEMENT_CANCELLED`

Do not encode this as `LEVEL_AUTH_FAILED`, `LEVEL_NOTCONNECTED`, `SIGUSR1 connection-failed`, or a fabricated `VpnStatus` state string.

The token is essential. A late callback from an old OpenVPN management thread must not terminate a newer attempt. Generate the token when Auto Mode arms the OpenVPN attempt; pass it through the OpenVPN launch intent into the service instance and management thread; include it in the local-failure callback; and accept the event only when it matches the currently armed token. Manual launches may omit the token and still receive normal connection teardown/logging without affecting Auto Mode's watcher.

### Android management behavior

Change the descriptor helper to return a structured result, not `void`. It must fail closed for a missing descriptor, descriptor extraction/reflection failure, Binder/RemoteException, or `VpnService.protect(fd) == false`. Descriptor cleanup must be guaranteed exactly once on every branch.

For the synchronous `NEED-OK` request:
- reply `ok` only after confirmed successful protection;
- reply `cancel` for every failure;
- publish the typed local failure event with the service's attempt token;
- ensure the management thread cannot continue treating the failed descriptor as protected.

The asynchronous legacy command has no acknowledgement channel. It should still report the typed local failure and trigger service/native teardown, but it must not be mistaken for the synchronous request path.

### Native behavior

The pinned OpenVPN C source must be restored or fetched as an explicit pinned build input before patching. In `management_android_control()`, explicitly check the boolean result of `management_query_user_pass()` before inspecting the response token. In `protect_fd_nonlocal()`, return a result and propagate it at both call sites.

A failed TCP pre-connect protection must abort before `connect()`. A failed later UDP/data-socket protection must abort before socket flags/address publication. TCP control and UDP data sockets in UDP-over-SOCKS require independent checks.

Do not simply return a generic nonzero connect status: the current TCP caller converts that into `SIGUSR1 connection-failed`, which is a remote-connection classification. The native side must retain a distinct local failure reason or use a coordinated management-to-service failure channel while guaranteeing socket teardown.

### Auto Mode outcome

Add a dedicated outcome such as `LOCAL_ERROR` / `LOCAL_SOCKET_PROTECTION_FAILED`. It must:
- end the armed wait immediately;
- be checked before timeout/native-error classification;
- record `HistoryOutcome.NEUTRAL` with a local failure reason;
- not call `recordWedge(candidate, ...)`;
- not set endpoint-rejection evidence or consume remote retry budget;
- clean up the partially started OpenVPN service/socket;
- ignore stale events whose attempt token does not match.

The existing `CONNECT_THREW/NEUTRAL` path is not sufficient because PROTECTFD occurs asynchronously after `VPNLaunchHelper.startOpenVpn()` returns.

## Required tests and acceptance criteria

1. JVM management tests: descriptor absent; reflection/extraction failure; protect true; protect false; Binder/RemoteException; close success/failure; exactly-once descriptor cleanup.
2. Event-correlation tests: matching token ends the current attempt; stale token is ignored; event before/after wait begins is not lost; duplicate event is idempotent.
3. Adapter tests: local failure wins the race against timeout and native failure; captured result survives deferred cleanup.
4. Controller tests: local error produces neutral history; no server rejection; no wedge; no retry-budget consumption; next candidate policy remains deterministic.
5. Native tests: management ok/cancel/interruption; local-address exemption; TCP pre-connect; UDP phase-2; TCP SOCKS control socket; UDP-over-SOCKS data socket.
6. Device tests: force `VpnService.protect()` failure through a test seam; verify socket teardown, no packet leakage, no server-health penalty, and successful subsequent connection to a known-good endpoint.
7. Build gate: build all shipped ABIs from the pinned C source and documented NDK/toolchain; verify JNI symbols and binary provenance; install and run on supported Android versions.

## Implementation blockers and guardrails

- The current VpnM tree carries prebuilt `libopenvpn.so` binaries, not the editable pinned OpenVPN C source tree.
- The existing CI compiles/packages those binaries; it does not rebuild the pinned C source or validate PROTECTFD runtime semantics.
- Java-only change to reply `cancel` would make the native core observe failure but would still not propagate the failure safely through the current native socket callers.
- Native-only change would still miss the real Android `protect()` failure while Java falsely replies `ok`.
- Reusing auth failure or generic connection-failed status would contaminate server-health accounting.
- No production code, native binary, `main`, or `feature/softether-native-engine` change is authorized by this audit task. No PR or merge is part of this work.

## Source files traced

- `vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVpnManagementThread.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVPNService.java`
- `vpnLib/src/main/java/de/blinkt/openvpn/core/VpnStatus.java`
- `app/src/main/java/vn/unlimit/vpngate/automode/TunnelStateWatcher.kt`
- `app/src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt`
- `app/src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt`
