# OpenVPN 2 Runtime Process Lifecycle Audit

**Branch:** `audit/openvpn-native-reproducible-build`  
**Scope:** OpenVPN 2 Java child-process startup, stdin hand-off, cancellation, service teardown, and stale-runner completion.  
**Status:** PARTIAL — source-level lifecycle review and targeted regression tests added; Android CI and physical-device runtime acceptance remain separate gates.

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

## Finding: graceful process destruction is not a termination guarantee

The OpenVPN 2 stop path previously called only `Process.destroy()` and then waited a bounded interval for the Java reader thread. `destroy()` requests termination but does not prove that the child has exited. A child that does not respond could therefore outlive the service's bounded join window.

### Change applied

- Keep graceful `destroy()` as the first action on every supported Android API.
- On API 26 and newer, wait up to 250 ms for graceful exit, then invoke `destroyForcibly()` if the process remains alive.
- If the timed wait is interrupted, escalate to forced termination and restore the caller's interrupt status.
- On API 24–25, retain best-effort `destroy()`; the public Android Process API does not provide the same forced-termination/timed-wait contract there. This is an explicit compatibility limitation, not a guarantee.
- Added unit coverage for API 24 behavior, API 26 graceful completion, and API 26 escalation after timeout.

## Finding: management listener publication raced with shutdown

The management listener was previously bound into `mServerSocketLocal` and only later wrapped/published as `mServerSocket`. A concurrent stop during the bind/retry window could close the not-yet-published server listener field while leaving the in-progress local socket alive. Startup could then continue and publish a listener after the session had been retired.

### Change applied

- Added a per-management-instance socket lifecycle lock shared by listener startup and shutdown.
- Keep the in-progress local socket visible to stop while bind retries are underway; stop retires and closes it.
- Publish the `LocalServerSocket` only while holding the lifecycle lock and only if shutdown has not started.
- The accept loop captures its own listener reference. If stop wins the accept race, the accepted socket is closed instead of being attached to the retired session.
- Stop atomically retires the accepted socket and listener references, then closes only those exact objects.
- Serialize the SIGINT management write with ordinary management commands to avoid interleaving bytes during shutdown.

### Additional finding: accepted listener close raced with stop

A follow-up source review found that the accept runner closed the shared mServerSocket field after accept(). Concurrent stop clears that field before closing the captured listener, so the runner could dereference null. The runner now closes the exact listener reference captured before accept().

### Additional finding: replacement could reuse the management pathname before the old runner exited

The management socket uses a fixed filesystem pathname under the app cache directory. Android's filesystem-namespace bind helper unlinks an existing pathname before binding the new socket. This removes stale filesystem entries, but it also means the pathname itself is not a session identity: if an old native runner survives the bounded stop/join window, it could attempt to connect after the replacement listener has rebound the same path.

The service now checks the previous process thread after the stop/join attempt and refuses to create a replacement management listener/process while that thread is still alive. This is a fail-closed guard, not a claim that the old process was successfully terminated. On API 24–25, where forced process termination is unavailable through the supported public API, the service may therefore decline a replacement rather than risk cross-session attachment.

### Additional finding: LocalServerSocket(FileDescriptor) does not own the descriptor

Android's documented contract and framework implementation show that a LocalServerSocket constructed from an existing FileDescriptor does not manage or close that descriptor; its close() is not sufficient to release the underlying FD. The original code nulled the LocalSocket owner after wrapping its descriptor, losing the only object responsible for closing it.

The listener lifecycle now retains the original LocalSocket as the actual FD owner alongside the LocalServerSocket wrapper. Stop, accept completion, and the runner's finally path retire the exact listener/owner pair. Repeated close attempts are safe because the owning LocalSocket implementation clears its descriptor after closing.

### Additional finding: pending SCM_RIGHTS descriptors were not bounded

The management reader retained every ancillary descriptor received from the native peer until a matching `PROTECTFD` request consumed it. The queue had no per-session upper bound. A malfunctioning or compromised native peer could therefore keep sending descriptors without issuing matching requests and grow the Java-side pending queue and process FD table.

The reader now caps pending descriptors at 253, matching Linux's per-message SCM_RIGHTS descriptor ceiling. A batch that would exceed the remaining queue capacity is closed immediately, the session is stopped, and the runner's `finally` block closes descriptors already queued. Null entries are ignored explicitly so they cannot prematurely terminate queue cleanup. This is a defensive bound; it does not establish that the native peer's descriptor/command ordering is correct under all kernel read segmentation patterns.

### Additional finding: ancillary receive errors could leave descriptor ordering ambiguous

The management loop previously logged an `IOException` from `getAncillaryFileDescriptors()` and continued parsing the same byte stream. Because the descriptor batch could not be recovered reliably after that failure, subsequent `PROTECTFD` requests could no longer be safely matched to the FIFO descriptor queue. The loop now stops the management session immediately on ancillary receive failure, rather than continuing with uncertain descriptor association.

An Android instrumentation test was added at `app/src/androidTest/java/de/blinkt/openvpn/core/LocalSocketAncillaryDescriptorTest.kt`. It creates a real local socket pair, attaches two pipe descriptors to one write using `setFileDescriptorsForSend()`, reads the payload on the peer, and verifies that both descriptors arrive and are valid. A second instrumentation case now sends two distinct descriptor batches in separate writes, with the first management command deliberately split across writes and all payloads queued before the receiver drains them. It checks that the byte stream remains ordered, each ancillary batch remains distinct, and sender-side descriptors remain valid. This is intended to exercise the Android LocalSocket/SCM_RIGHTS boundary under write coalescing and command fragmentation; it still does not exercise OpenVPN's actual native peer or prove behavior on every Android kernel/device until instrumentation is run there.

### Finding: TUN descriptor hand-off and teardown boundary

The Android TUN path returns null when `Builder.establish()` fails or throws; `sendCommandWithFd()` rejects a null descriptor and the management response becomes `needok 'OPENTUN' cancel`. When a descriptor is returned, the sender queues it and writes the matching management command under the same monitor used by ordinary management writes. The local `ParcelFileDescriptor` is closed in `finally`, and the one-shot ancillary descriptor is cleared on the Java socket even when the write fails.

If shutdown wins before the command write, the shutdown guard rejects the management command and the local TUN descriptor is closed. If the send already owns the management-write monitor, shutdown waits for that write to finish before closing the accepted socket. These are source-level ownership conclusions only; Android instrumentation is still needed to prove kernel-level descriptor delivery/closure and VPN-interface retirement. A follow-up review tightened the failure boundary: `sendCommandWithFd()` now refuses to queue a descriptor after shutdown publication, and if the matching management write fails while the session is otherwise live, or the one-shot ancillary queue cannot be cleared, it closes the local TUN descriptor and stops the session. This prevents a potentially partially delivered descriptor from being silently carried into a later management command. The shutdown-in-progress case remains distinct and does not recursively initiate another stop. A separate race review found that `onProtectFdFailure()` is dispatched asynchronously to the service command handler; before that handler runs, the management reader could continue parsing additional commands already buffered in the same read. The failure path now also retires the exact management stream synchronously on the reader thread immediately after posting the service callback. This publishes `mShuttingDown`, closes the accepted socket, and causes subsequent buffered commands to be ignored; the service handler remains responsible for force-stopping the child process and completing service teardown. The `PROTECTFD` operation itself is also serialized against shutdown publication using the management socket lifecycle lock. If shutdown wins, the just-received descriptor is closed without calling `VpnService.protect()`; if protection wins, it completes before shutdown can publish. This gives the protection attempt and session retirement a defined order instead of relying only on a volatile pre-check.

### Additional finding: ordinary management writes could start after shutdown publication

The shutdown path published mShuttingDown before acquiring the management-write monitor to send SIGINT. An ordinary writer that entered after that publication could still capture the accepted socket and send a queued command (including a TUN descriptor) while teardown was waiting for the same monitor.

The synchronized management-command entry point now rejects writes once shutdown is published. The stop path retains its dedicated direct SIGINT write under the same monitor, so the intended shutdown signal remains possible while new application commands and descriptor handoffs are blocked.

### Additional finding: teardown cleared the live process-thread handle too early

The service's generic teardown cleared mProcessThread and mOpenVPNThread unconditionally, even when a prior stop request had not yet caused the Java process-reader thread to exit. That could defeat the replacement guard: a later start would see no thread reference and might reuse the fixed management pathname while the old runner was still alive.

The teardown now retains the exact thread/runner references while the thread is alive and clears them only after it is no longer executing. A focused unit test covers null, not-yet-started/terminated, and actively running thread states. This complements the replacement guard: a failed stop remains visible to subsequent start attempts instead of being hidden by cleanup.

### Verification boundary

The management FD-owner and live-thread retention changes have passed source-level review. The thread-liveness predicate has a focused JVM unit test; no dedicated Android socket race/FD-leak instrumentation test has been added yet. CI success will establish build/test compatibility, not prove kernel-level LocalSocket behavior under adversarial scheduling or prove FD counts return to baseline on device. Device-level repeated start/stop, /proc/<pid>/fd inspection, and socket-path inspection remain required.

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
2. Verify on-device that API 26+ forced termination actually reaps a deliberately unresponsive child; verify API 24–25 best-effort behavior and document any residual orphan risk.
3. Confirm JNI calls and native management socket/SCM_RIGHTS descriptor exchange work at runtime.
4. Stress the management listener bind/accept/stop race repeatedly; verify the retired socket path is not left bound and no accepted socket is attached to a later session.
5. Confirm TUN establishment, TLS negotiation, bidirectional traffic, and clean disconnect.
6. Repeat stop/restart under rapid cancellation, network loss, and server-side disconnect; verify no orphan child process or stale management socket remains.
7. Capture process exit code, service state transitions, and logcat evidence for each run.

No production binary, release artifact, or `main` branch was changed by this audit.


### Additional finding: missing PROTECTFD descriptor did not synchronously retire the stream

A final pass over every `PROTECTFD` failure branch found one inconsistent path: when the native peer sent a `PROTECTFD` command while the pending ancillary-descriptor queue was empty, the code posted `onProtectFdFailure()` to the service handler but did not synchronously stop the management reader. Because service dispatch is asynchronous, the current reader could continue processing additional commands already buffered in the same read. This path now calls the shared `failProtectFdAndRetireSession()` helper, which posts the service-level failure and immediately invokes `stopOpenVPN()` on the reader thread. The shutdown flag is published and the accepted socket is retired before the reader can process another command. This aligns the empty-queue case with null-descriptor, `VpnService.protect()` rejection, and reflection-failure handling. CI validates compilation and unit-test compatibility; runtime scheduling and descriptor behavior still require Android instrumentation.


### Additional finding: buffered commands continued after synchronous stream retirement

Reviewing the actual parser loop after the missing-descriptor fix found that `processInput()` continued iterating over complete lines already present in its current buffer even after a command synchronously called `stopOpenVPN()`. Closing the socket prevents future reads, but does not erase bytes already copied into `pendingInput`; therefore later buffered management commands could still reach `processCommand()` unless the parser itself observes shutdown. The parser loop now checks the session shutdown state before every command iteration and discards the remaining buffered input as soon as shutdown is published. Focused JVM tests cover the parser continuation predicate in both active and retired states. This closes the buffered-command gap at source level; Android runtime scheduling and actual peer behavior remain separate verification gates.


### Additional SCM_RIGHTS review: Android stream-read boundary

The Android `LocalSocket` API documents that received descriptors are retrieved only after a read and that the returned set is the most recent ancillary set. Its send API is one-deep: queued descriptors accompany the next ordinary write and are delivered as one ancillary message. The Android framework implementation serializes reads with a read monitor; its JNI receive path uses `recvmsg`/the platform descriptor-vector helper and publishes the descriptors returned for that read. This supports the current receive order of performing one stream read and immediately draining `getAncillaryFileDescriptors()` before issuing the next read.

The existing instrumentation covered one descriptor batch and multiple descriptor-bearing writes while the peer consumed the stream one byte at a time. That did not closely match the production reader's 2048-byte read size. A third instrumentation case now queues two separate descriptor-bearing management writes before the peer reads, then drains the stream using a 2048-byte buffer and collects ancillary descriptors after each read. It verifies that the complete command byte stream remains ordered and that both descriptor batches are accounted for, whether the kernel exposes them in one read or separate reads.

This test is compiled by CI but has not yet been executed on a physical Android device. Android versions/OEM kernels can differ; the test is an acceptance probe, not a claim that every stream segmentation/coalescing pattern has already been proven. The current VpnM repository contains the pinned-source manifest and prebuilt OpenVPN libraries, not the editable OpenVPN C implementation, so this review does not claim a source-level audit of the exact shipped native `sendmsg` call site.

Reference contracts reviewed:
- Android `LocalSocket` API: https://developer.android.com/reference/android/net/LocalSocket
- Android framework `LocalSocketImpl` read/descriptor hand-off: https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/java/android/net/LocalSocketImpl.java
- Android JNI receive implementation: https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/jni/android_net_LocalSocketImpl.cpp


### Additional finding: OPENTUN could establish after shutdown publication

The management reader previously called `OpenVPNService.openTun()` before entering the synchronized TUN descriptor hand-off. That meant `VpnService.Builder.establish()` could begin after the management session had already published shutdown. The later hand-off correctly rejected the descriptor and closed its local `ParcelFileDescriptor`, but it was preferable to prevent a new interface establishment from starting for a retired session.

The `sendTunFD()` path now takes the same `mSocketLifecycleLock` used by `stopOpenVPN()`, checks `mShuttingDown`, and performs `openTun()` while holding that lock. If shutdown wins first, no establish call is made. If TUN establishment wins first, shutdown can publish only after it returns; the subsequent descriptor hand-off checks shutdown again and closes the local PFD without queueing it. This creates an explicit two-stage boundary: serialize interface establishment with shutdown publication, then serialize descriptor transmission with shutdown publication/management writes.

This is a source-level lifecycle correction. CI can verify compilation and existing tests, but only Android instrumentation/device execution can confirm the platform interface and descriptor teardown behavior under real scheduling. No claim is made that the Android kernel has been runtime-tested by this change.


### Additional finding: VPN Builder setup exceptions escaped the OPENTUN failure path

The public `openTun()` wrapper previously reset `mLastTunCfg` and `tunConfig` only after the private Builder/establish routine returned normally. Several Builder configuration operations occur before the existing `establish()` try/catch. A platform `RuntimeException` (for example, an `IllegalStateException` or `SecurityException` from a Builder operation) could therefore escape the management command handler, terminate its reader thread, and leave the configuration accumulator partially populated for a later attempt.

The wrapper now snapshots the configuration being consumed, converts runtime setup failures to a logged null result (the existing management path responds to OPENTUN with `cancel`), and resets the mutable configuration in a `finally` block on both success and failure. `mLastTunCfg` records the exact attempted configuration so the existing `PERSIST_TUN_ACTION` comparison retains its prior semantics. This does not catch fatal VM errors, nor does it prove Android's interface teardown behavior at runtime.

### Descriptor queue ownership review

The current `mFDList` is mutated by the management reader thread: ancillary batches are enqueued after each successful read, and `PROTECTFD` commands dequeue on that same thread. The same runner's `finally` block drains and closes all unconsumed entries. `stopOpenVPN()` publishes shutdown and closes sockets but does not concurrently drain the queue, avoiding a second queue owner racing the reader. On an ancillary receive `IOException`, the runner returns and its `finally` closes previously queued descriptors. On queue overflow, the incoming batch is closed immediately and the runner's `finally` closes earlier queued descriptors.

The remaining edge worth exercising on-device is the platform behavior when descriptor cleanup itself fails: `fdClose()` is best-effort, so an OS-level close error cannot be promoted into proof that the descriptor was released. The instrumentation cases currently added cover descriptor delivery/ordering, not deliberate close failures or FD-count return-to-baseline under repeated session teardown.


### TUN handoff cleanup: broaden close-failure handling

The final local `ParcelFileDescriptor.close()` in `sendCommandWithFd()` previously handled only `IOException`. The handoff may already have queued or transmitted SCM_RIGHTS by that point; if an unchecked exception is raised during close, allowing it to escape would bypass the method's final fail-closed decision. The close handler now catches ordinary `Exception` (including runtime exceptions), records the failure, and retires the management session. This is defensive source-level handling; Android device testing is still required to validate actual descriptor release and interface teardown.


### Additional finding: management reader exit could leave the native child without a live control channel

The management runner's cleanup path previously closed its accepted socket, listener, and pending ancillary descriptors, but did not publish session shutdown when the reader exited unexpectedly (including EOF or an uncaught runtime failure outside the per-command parser guard). In that case the native child could remain alive after losing the Java management reader. The shared shutdown flag also remained false, so callbacks and management commands were not consistently retired until some separate process/service teardown happened.

The runner's cleanup path now retires the management session whenever the runner exits while shutdown has not already been published. This sends the normal SIGINT request when the accepted channel is still writable, atomically detaches the accepted/listener ownership, cancels pending management callbacks, and prevents further commands from being issued. Cleanup is nested so the locally captured accepted socket, listener/owner pair, and pending SCM_RIGHTS descriptors are still closed if shutdown cleanup raises an ordinary runtime exception. Repeated closure remains intentionally idempotent. This is a source-level fail-closed correction; abrupt peer-close behavior and process exit timing still require Android runtime validation.


### Additional finding: service destruction could lose a not-yet-published management listener

The OpenVPN 2 startup path previously opened the filesystem management listener, started its accept thread, and only then assigned the new management instance to the service field. Service destruction can run concurrently with the command-handler startup path. If destruction published VPN-permission revocation and captured a null/previous management reference before the new instance was assigned, it could later clear the service field while startup rejected process publication. The rejection path then consulted the now-cleared field instead of the locally created management instance. This left a narrow but real possibility of an accept thread and bound listener surviving without a service-owned reference.

Startup now prepares the management instance and its reader Thread locally. Under the same process lock used by service destruction, it checks revocation, publishes the exact management instance and process runner references, starts the management accept thread, and then starts the native process runner. If destruction wins the lock, startup never publishes or starts the accept thread and explicitly stops the locally owned management instance. If startup wins, destruction observes the published instance and can retire it. The same publication ordering is used for the OpenVPN 3 management instance. This closes the service-reference ownership gap at source level; concurrent destruction/restart and listener FD release still require device stress testing.


### Additional finding: unexpected management-reader exit did not force-stop the exact native child

The previous reader-finally correction published management shutdown and closed the Java-side sockets/descriptors, but the resulting SIGINT remained best-effort. A native child that ignored the signal or had already lost its management channel could outlive the reader. The reader now posts an identity-bound `onManagementReaderExit(this)` callback to the service before local shutdown. The service serializes that callback on its command handler, verifies that the failed management instance is still the active owner, then requests management closure, force-stops/joins the exact published process runner, and ends the service session. If the process-completion callback wins the queue first, it detaches the management instance and the late reader callback is ignored; if the reader callback wins, the exact process runner is stopped. A focused JVM test covers identity matching and stale/null references. This is source-level race handling only: process reaping, EOF timing, and repeated start/stop still require Android device tests.


### Additional finding: OpenVPN 3 null runner and partial Thread.start() publication

The reflective OpenVPN 3 factory can return null. Previously that value could be cast to a null Runnable and passed to the Thread constructor, which starts an empty thread rather than a VPN engine. Startup now rejects a missing OpenVPN 3 management/runner before publishing any session state; a focused JVM test covers the guard.

A second failure boundary existed after service ownership publication: starting the management accept thread or process runner can throw (including resource-exhaustion Errors). The service now records the exact process Thread before attempting either start, catches RuntimeException and Error around the start sequence, closes the newly published management owner, invokes the process stop/join path, and ends the service session. Errors are rethrown after cleanup so fatal VM/resource conditions are not silently swallowed. This prevents an accept thread started before a failed process-thread start from being left as an orphan. The catch/cleanup path is source-reviewed; exercising actual thread-start resource failure requires an Android/instrumented seam and is not claimed by the JVM guard test.


### Additional finding: management-stop exceptions could bypass terminal service teardown

The Android permission-revocation callback and the local `PROTECTFD` failure callback invoked `OpenVPNManagement.stopVPN(false)` before the remaining teardown operations without an exception boundary. If that management stop raised a runtime exception, permission revocation could leave the native process runner alive and service cleanup would not run; likewise a failed socket-protection path could skip force-stop and service retirement. Both paths now log ordinary runtime stop failures and place native-runner force-stop plus `endVpnService()` in nested `finally` blocks. This preserves cleanup even if the management stop fails, and still allows fatal errors to propagate after the cleanup attempt. The change is source-level exception-safety hardening; a deterministic injected-stop-failure test and Android runtime validation remain outstanding.


The same exception boundary existed in `onDestroy()`: an unchecked failure from `management.stopVPN(true)` could skip the subsequent process force-stop, receiver unregistration, and command-handler shutdown. Service destruction now logs ordinary runtime stop failures and performs process termination plus the remaining service cleanup from nested `finally` blocks. This makes the revoke, PROTECTFD-failure, and destruction paths consistent about cleanup ordering. The injected failure path is not yet covered by a dedicated unit/instrumentation test.


A follow-up review of the `onDestroy()` cleanup tail found that a runtime failure while shutting down/unregistering the device-state receiver could still prevent the command HandlerThread from being quit and the VPN state listener from being removed. The cleanup tail is now nested so each subsequent retirement step is attempted even if the previous one throws: receiver unregister, command-thread quit, state-listener removal, then log flush. The final log flush remains the terminal operation. This is defensive exception isolation; Android framework failure injection and on-device lifecycle verification are still required.
