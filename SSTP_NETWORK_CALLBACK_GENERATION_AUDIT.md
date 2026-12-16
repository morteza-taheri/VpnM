# SSTP Network Callback Generation Audit

Date: 2026-12-16
Branch: `audit/sstp-module-wiring`

## Finding

The previous callback guard captured `sessionGeneration` inside the callback handler. That was insufficient: the service registered one long-lived Android `NetworkCallback`, so an event queued by an older session but delivered after a new session began could be stamped with the new generation.

## Change

Commit `f0731af7231c5b6b394bbaef69f46bbd6158ce43` changes the callback lifecycle:

- Each registration creates a new callback object whose captured generation is immutable for that registration.
- A new explicit connection and a controlled reconnect unregister the previous callback and register a generation-bound replacement.
- Explicit disconnect invalidates the current generation and unregisters the callback before asynchronous Controller teardown.
- Service destruction continues to invalidate the generation and unregister the active callback.
- A callback already queued by Android after unregister still carries its old captured generation and is rejected before it can request recovery. The coroutine rechecks the same captured generation under the service monitor before selecting the Controller.

The complete SSTP service source was re-fetched and verified after the change; the final source has intact formatting and newline termination.

## Related tests

The existing pure JVM tests in `NetworkRecoveryPolicyTest` cover rejection of an old callback generation and acceptance of the current generation. The Android service integration is validated by the branch's Android CI compile/test run; these JVM tests do not simulate Android's callback queue or real device scheduling.

## Validation boundary

- Earlier Android CI run `49872079979` passed all reported build-pro, unit-test, SSTP/SoftEther, instrumentation compilation, and APK assembly steps. That run predates the generation-bound callback registration change and is not validation of it.
- A fresh CI run for the current callback-lifecycle change is required and remains pending until an exact run for the new head completes.
- No physical-device test or live VPN Gate SSTP interoperability test is claimed.
- No change to `main`, no production engine switch, and no merge were made.

## Follow-up: disconnect / reconnect / teardown race review

The current service and controller implementations were re-read after the callback change, including the complete onStartCommand() branches, generation helpers, bootstrap resolver publication, reconnect scheduler, onDestroy(), and Controller.kill().

### Interleavings checked

- **Manual disconnect vs. queued network-loss callback:** disconnect advances the generation before unregistering the callback. The callback's immutable registration generation is rejected, including at the coroutine-side synchronized check.
- **Manual disconnect vs. already-started automatic teardown:** Controller.kill() serializes teardown with its mutex. If the network-loss path acquired it first, the manual disconnect receives the same destruction job; that job's later reconnect request is rejected because disconnect already advanced the service generation.
- **Explicit CONNECT vs. old reconnect delay:** CONNECT advances the generation before cancelling/joining the reconnect job. The reconnect worker checks its captured generation before changing retry state and again before initialization; the synchronized initializer checks it once more.
- **Explicit CONNECT vs. previous controller cleanup:** CONNECT waits for the previous controller's returned teardown job before DNS/bootstrap. Old teardown cannot close the new service generation.
- **Old bootstrap result vs. newer session:** bootstrap resolution is cancellable; the result is published only inside the synchronized initializeClientIfCurrentAfterBootstrap() after comparing its captured generation. A stale result cannot replace the active controller or publish its network/IP.
- **Service destruction:** onDestroy() advances the generation, unregisters the callback, cancels bootstrap and service-scope work, and requests controller teardown. Controller cleanup runs in its independent root IO job, so cancellation of the service scope does not abort descriptor cleanup.

### Review conclusion

No additional deterministic race defect was established in these paths, so no speculative synchronization changes were made. The generation-bound callback fix remains the only code change from this pass. The Android service-level interleavings still require physical/device validation; current JVM policy tests do not emulate Android lifecycle scheduling.

### CI note

A fresh Android CI run was found for callback-generation commit f0731af7231c5b6b394bbaef69f46bbd6158ce43: run 49883192058 (run number 2826). At the latest inspection, build-pro remained in progress. Unit tests and Split-routing, SSTP and SoftEther unit tests had succeeded; app Android instrumentation compilation was still in progress and later build/package steps were pending. A subsequent run for formatting-cleanup commit 2a07be8e750c99930603f40193a0b11a7c7d1c29, run 49883237147 (run number 2827), was cancelled before any jobs were reported. Neither run is a completed CI pass. The earlier successful run 49872079979 predates the callback-generation change and is not validation of it.
