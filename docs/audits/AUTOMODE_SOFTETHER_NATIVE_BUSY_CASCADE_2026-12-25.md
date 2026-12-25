# SoftEther Native-Busy Cascade in Auto Mode — Physical Log Audit

Date: 2026-12-25
Repository: `morteza-taheri/VpnM`
Reviewed Auto Mode head: `4c9e30fb42600b7d9f02c590c312d9415d00f757`
Physical run: Xiaomi Redmi Note 11 / Android 13
Disposition: **Auto Mode defect confirmed; no merge or APK release.**

## Device evidence

The supplied run begins with a stale process-wide SoftEther lease:

`attempt=2 phase=TEARDOWN, reporting deadline expired (still blocked), heldFor=133324ms`

Every later SoftEther ACTION_CONNECT is refused before a new native attempt is admitted. The registry continues to report attempt 2 as the owner. The run therefore does not establish that public-vpn-120, public-vpn-150, public-vpn-229, or the later candidates reject SoftEther; those endpoints were not reached by a new native connect flow.

The log records 15-second Auto Mode timeouts for the selected (server, protocol) attempts, followed by:
- `SoftEther teardown skipped: this attempt no longer owns the service`
- `Slot-wait expired`
- `Native slot not released within 0ms`
- `SLOT_UNRELEASED_DIAG waited=0ms budget=0ms`

At the end, Try-next finds an external tracker owner while SoftEther is DISCONNECTED, requests teardown #7, and receives `NATIVE_UNRESOLVED`. Service destruction/recreation does not clear the process-wide native registry; this is consistent with the fail-closed safety design.

## Confirmed Auto Mode code defect

In `app/src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt` the post-attempt cleanup wait is calculated as:

`postWaitBudget = minOf(nativeSlotAwaitMs(), remainingProtocolBudgetMs())`

The protocol deadline has already expired when the attempt outcome is `TIMED_OUT`. Therefore `remainingProtocolBudgetMs()` is zero, and the adapter is asked to wait for native-slot release for **0 ms**. The device log confirms this exact result repeatedly.

This defeats the intended post-timeout synchronization: Auto Mode advances to another server even though the previous process-wide native slot is still held. The next ACTION_CONNECT is predictably refused, yet the outer loop continues to spend a full per-protocol timeout on candidates that never reach native dial. That is why the log appears to show a large number of SoftEther servers failing.

### Required Auto Mode correction

Keep the user-configured connection timeout as the per-server/protocol dial budget. Native cleanup confirmation is a separate local-resource budget and must not be derived from the already-expired dial deadline. After a timeout:
1. request teardown for the attempt that Auto Mode actually owns;
2. wait a separately bounded, observable interval for the process-wide slot to become admissible;
3. if still unresolved, do not mark the selected server as unreachable and do not send repeated start intents to other candidates while the same global slot is held;
4. preserve the run's explicit no-terminal policy only if there is a safe way to wait for the real owner to release; otherwise surface a local engine-unresolved state rather than falsely exhausting the server list;
5. re-check run epoch and physical network during the wait.

The exact bound and resume policy must be covered by deterministic tests. Do not silently force-release the native lease.

## Separate SoftEther module issue

The initial held owner is attempt 2 in `TEARDOWN` for more than 133 seconds. The source on the Auto Mode head documents that `NativeAttemptCoordinator` retains the lease until the blocking native connect flow exits and cleanup is confirmed. This is intentionally fail-closed: cancellation, a reporting deadline, and `nativeDestroy` returning are not accepted as proof that the blocking connect flow exited.

The current device excerpt does not contain the decisive controller diagnostic pair:
- `[DIAG] nativeConnectWithHub entry (attempt=...)`
- `[DIAG] nativeConnectWithHub exit (attempt=..., elapsed=..., outcome=...)`

Without these lines it is not possible to determine whether attempt 2 is stuck inside `nativeConnectWithHub`, in nativeCreate/socket setup, or later in cleanup. This is a SoftEther module investigation, not an Auto Mode server-quality failure.

### Required SoftEther module investigation (separate branch)

- Inspect the complete log for attempt 2, especially nativeConnectWithHub entry/exit, nativeCreate, socket interrupt, nativeDisconnect, nativeDestroy, flow exit and lease release.
- Verify that the socket interrupt actually reaches the socket used by the blocked native connect for both TCP and UDP control transport.
- Add native/JNI-side bounded diagnostics around connect phases and timeout propagation; prove the configured native timeout is applied to the exact handle before nativeConnectWithHub.
- Reproduce with a deterministic local endpoint that accepts TCP and stalls at controlled handshake stages; verify each stage exits and the registry lease is released only after confirmed cleanup.
- Keep any JNI/SoftEther controller behavior changes and tests on `audit/softether-performance-rework`; port only the validated adapter contract into Auto Mode.

## Other observations

- The user's configured priority is logged as `SOFTETHER_TCP > SOFTETHER_UDP`, but the first normal-pipeline attempt shown is UDP. This needs a separate trace of candidate protocol selection/fast-path fallback; do not infer a bug solely from the excerpt because the fast path already tried TCP and the server may have UDP-only capability.
- The line `Disconnect snapshot absent during active attempt; refusing external fallback` is a useful safety guard and should remain fail-closed.
- The manual Try-next later resolves an external owner while the SoftEther service state is DISCONNECTED. The subsequent `NATIVE_UNRESOLVED` result is the important teardown verdict, not evidence that the disconnect request was ignored.

## Required tests before acceptance

1. Post-timeout slot wait receives a nonzero independent cleanup budget even when the dial deadline is exhausted.
2. A held global native lease prevents candidate rotation from consuming per-server timeouts or recording endpoint failures.
3. When the old native flow exits during the cleanup wait, the next candidate is admitted exactly once.
4. When it remains unresolved, Auto Mode reports a local unresolved-engine condition and does not mislabel candidates as failed.
5. The native module integration test proves blocked JNI connect interruption, flow exit, destroy, and lease release ordering.
6. Physical retest on Android 13 confirms SoftEther TCP and UDP can both be attempted only after actual slot release.

## Merge boundary

- Auto Mode budget/rotation correction belongs in `audit/auto-mode-strict-audit` and PR #30.
- Native connect interruption/timeout/JNI changes belong in `audit/softether-performance-rework`.
- Do not merge either branch, modify `main`, or build a replacement APK before tests and physical verification.


## Implementation update — 2026-12-25

The Auto Mode correction is now implemented on `audit/auto-mode-strict-audit`:

- `AutoModeController.kt` no longer derives native cleanup time from `remainingProtocolBudgetMs()`. Both NATIVE_BUSY and post-attempt cleanup use the separately bounded `nativeSlotAwaitMs()` provider.
- If the native slot remains held after that cleanup deadline, Auto Mode publishes `ERROR_NATIVE_UNRESOLVED` and stops candidate rotation. It does not continue spending a fresh connection timeout on servers whose starts cannot be admitted.
- For a timed-out dial, the per-session wedge and neutral timeout-history write are deferred until native slot release is confirmed. An unresolved local engine is therefore not recorded against the selected server.
- No registry lease/handle is force-released. Existing fail-closed ownership remains intact.
- Deterministic tests were updated in `AutoModeNativeBusyTest.kt` and `AutoModeControllerTest.kt` to cover unresolved-slot stop, independent cleanup budgets, and no server wedge on unresolved cleanup.

Implementation commits:
- Controller behavior: `c10d14a33edd20e1f0dfd05186a69861bb519382`
- Native-busy tests: `e86d45676614e5b5d7db7a236a800cae02d58fcb`, `6a1002ecaf4ee8256a3833df370464ae71d0870f`
- Controller tests: `e9206feed65ac870d91f1dd5233740b92a23085b`
- Final source-comment clarification: `18c0c8257d6d87a76869670516af5411a6155b9e`

Exact-head CI for `18c0c8257d6d87a76869670516af5411a6155b9e`:
- Android CI run `51807455195`: pending at the time of this update.
- Auto Mode Android Instrumentation run `51807455196`: pending at the time of this update.

This is a source-level correction, not yet a validated release. The native SoftEther attempt-2 hang remains a separate module issue on `audit/softether-performance-rework`; it is not repaired by changing Auto Mode's wait policy. Do not build/install a replacement APK or merge PR #30 until exact-head CI and instrumentation pass, the complete diff is reviewed, and physical retesting confirms the behavior.
