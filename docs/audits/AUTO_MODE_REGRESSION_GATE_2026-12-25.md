# Auto Mode Regression Gate — 2026-12-25

## Purpose

This document defines the non-regression contract for Auto Mode. A green build is not sufficient unless the exact tested commit includes these checks. The gate exists because a previous native-slot regression escaped despite related tests already existing.

## Current baseline (inspected 2026-12-25)

- Branch: `audit/auto-mode-strict-audit`
- Head inspected: `92a2df5617494b03a4030c3e0ded359643c1c450`
- PR: #30, Draft, unmerged; base `main` remains `30bd7c798ecf2a3606bc6ff29888da8761e09be5`.
- Exact-head Android CI run: [51807910612](https://github.com/morteza-taheri/VpnM/actions/runs/51807910612), still in progress at inspection.
- Exact-head Auto Mode instrumentation run: [51807910603](https://github.com/morteza-taheri/VpnM/actions/runs/51807910603), still in progress at inspection.
- Instrumentation currently executes `:app:connectedProDebugAndroidTest` for package `vn.unlimit.vpngate.automode`; the checked-in Android test directory contains only route-inspector and main-looper dispatch tests. It does not exercise the native connection lifecycle or SoftEther service teardown.
- Android CI runs `:app:testProDebugUnitTest`, which is where `AutoModeNativeBusyTest` is exercised.

## Confirmed test-contract inconsistency

File: `app/src/test/java/vn/unlimit/vpngate/automode/AutoModeNativeBusyTest.kt`

The test named `repeated native-busy refusals across protocols never create a server wedge` (currently around lines 276–308) simulates repeated NATIVE_BUSY refusals while its fake `awaitNativeSlotRelease()` returns `true` without clearing `nativeBusy`. It then expects both protocols to be exercised and the terminal result to be `ERROR_NO_SERVER`.

That expectation is unsafe and semantically inconsistent: neither endpoint was contacted, so `ERROR_NO_SERVER` falsely resembles a completed server search. The test only asserts absence of a wedge; it does not assert the correct local-engine terminal classification. This is a concrete example of a test that can pass while preserving the wrong behavior.

The distinct, valid case must remain covered: when the native slot is genuinely released and the prior teardown is resolved, a new attempt may be admitted. Genuine endpoint failures after admission may rotate across protocols/servers. These are not interchangeable with repeated local admission refusals.

## Required regression contract

The following cases are release blockers. Tests must assert terminal state, exact connect dispatch count/order, teardown ownership, server wedge/history attribution, and logs where relevant.

1. **Native slot remains held:** after the bounded independent cleanup wait expires, terminate as `ERROR_NATIVE_UNRESOLVED`; do not dispatch another protocol/server; do not record a server wedge/failure; do not force-release the native lease.
2. **Slot release is confirmed and prior teardown resolved:** retry/admit only after the release signal; the retry receives a fresh attempt identity; normal endpoint failure may then rotate.
3. **Slot release reported but next admission is refused again:** classify the repeated refusal as local admission failure; never report that all servers were contacted or exhausted. The controller must not produce `ERROR_NO_SERVER` solely because every candidate was rejected before dialing.
4. **Genuine endpoint timeout after admission:** apply the persisted per-server/per-protocol retry allowance; after exhaustion, rotate to the next eligible candidate; preserve server-attributable failure history only for attempts that actually entered the connection path.
5. **Timeout budget exhausted before cleanup:** cleanup gets its own bounded budget, independent of remaining dial budget; zero remaining dial time must never become a zero-millisecond slot wait.
6. **Own tunnel races the timeout/NATIVE_BUSY signal:** adopt the exact attempt's established tunnel; do not disconnect a healthy tunnel or record a wedge.
7. **Stale/foreign teardown completion:** an old attempt or another protocol's teardown cannot release, confirm, or mutate the current attempt's ownership.
8. **Cancellation, Stop, network loss/handover:** no stale continuation may dispatch a new connect after cancellation, epoch change, or network guard failure.
9. **Fresh run vs internal recovery:** explicit fresh user start clears session-local wedge exclusions; internal recovery preserves them.
10. **Protocol filtering and priority:** only enabled protocols are eligible and their configured order is respected; no implicit fallback to disabled protocols.
11. **Settings are runtime inputs:** reconnect allowance and timeout are read from persisted settings for each applicable attempt; changing settings must not require process restart.
12. **Cross-transport shared native ownership:** SoftEther TCP and UDP contend for one process-wide native slot; neither transport may bypass an unresolved owner.
13. **No false list exhaustion:** a run with only local-engine admission refusals must terminate as a local engine error, not `ERROR_NO_SERVER`.
14. **History and diagnostics:** local engine busy/unresolved states remain neutral to server health scores and failure counters; logs identify attempt ID, owner, phase, wait budget, release outcome, and whether the endpoint was actually contacted.

## Test layers required

- **JVM controller tests:** deterministic state-machine coverage for all controller contracts above, including adversarial/racing adapters. Fakes must model the contract honestly: a successful slot-release result must actually clear the simulated owner; a separate race test may re-acquire the slot before the next admission.
- **Native lifetime/service tests:** deterministic local test harness around the real registry/coordinator and service lifecycle. Prove native call entry/exit, cancellation/interrupt reaches the actual socket/operation, teardown completion, lease release, and no use-after-release. A mocked adapter alone is not proof of JNI/native cleanup.
- **Android instrumentation:** exercise Android adapter/service wiring, lifecycle ownership, Stop while Connecting/Connected, network changes, and stale callbacks on API 33. The current two instrumentation test classes are not this coverage.
- **Mutation/negative controls:** deliberately invert the critical assertion or bypass the fail-closed branch and confirm the regression suite fails. A test suite that still passes after the contract is inverted is not an adequate gate.
- **Exact-head evidence:** record the commit SHA, workflow run IDs, job conclusions, test counts, failures/errors/skips, and artifact identifiers. A prior commit's green result never certifies a later head.

## CI / merge policy

- Android unit tests and the Auto Mode instrumentation workflow must both complete successfully on the exact final PR head.
- Any test skip must be inspected and justified; assumption-based skips must not silently count as full coverage for a required behavior.
- Required status checks should be configured as mandatory on protected integration branches where repository permissions allow. Until that is verified, PR #30 remains Draft and manual merge approval is prohibited.
- No APK is built from a head with pending/failed required checks. No APK is built before final source diff review and versionCode verification.
- Protocol implementation defects remain owned by their specialist branches and are not silently absorbed into this Auto Mode gate.

## Current disposition

**NOT READY.** The current head's two workflows had not completed at inspection. The repeated-refusal test described above needs correction and the missing native/service integration coverage must be added before claiming the regression is guarded. Do not merge PR #30 or modify `main`.
