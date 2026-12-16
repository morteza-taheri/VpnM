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
