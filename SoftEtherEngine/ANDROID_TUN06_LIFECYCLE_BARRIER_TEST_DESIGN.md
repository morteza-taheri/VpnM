# TUN-06 Lifecycle Barrier Gate — Design and Acceptance

**Status:** IMPLEMENTED / HARDENED API24+API29 CI VERIFIED / API29 ARM64 ARTIFACT VERIFIED / PHYSICAL RUN PENDING  
**Branch:** `feature/softether-native-engine`  
**Target:** Android 13 / SDK 33 / arm64-v8a, ADB serial `5585fecc`  
**Related fixture:** `TunDescriptorProbeService`  
**Production scope:** none; this gate must remain instrumentation-only until separate evidence justifies production changes.

## 1. Objective

Verify the descriptor ownership ordering required when a worker can access a borrowed TUN file descriptor:

1. Stop admitting new writes.
2. Request worker stop.
3. Wake the worker from any test-controlled wait.
4. Let any already-entered operation finish.
5. Join the worker and prove it is no longer alive.
6. Close the service-owned `ParcelFileDescriptor`.
7. Verify the borrowed descriptor is invalid.

The central invariant is:

> The service owner must not close the TUN descriptor while a worker can still access it.

This gate must use explicit synchronization primitives (`CountDownLatch`, atomic stop state, and `Thread.join(timeout)`). Sleeps and timing assumptions are prohibited.

## 2. What the current fixture does and does not guarantee

`TunDescriptorProbeService` owns the `ParcelFileDescriptor`; instrumentation receives only a borrowed `FileDescriptor`. The current `closeProbeTun()` method closes the PFD without knowing whether an external worker is still alive.

Therefore the existing fixture proves owner-driven close, but it does not enforce worker-stop/join ordering. The lifecycle gate must add a test-only guarded close contract or an equivalent owner-managed worker API. It must not claim to validate the production SoftEther worker until the actual production worker is wired into a separate test.

## 3. Deterministic two-phase test

### Phase A — stop while worker is parked before its next operation

- Start the worker and wait for `workerReady`.
- Worker blocks on a test-controlled `allowNextOperation` latch.
- Set the atomic stop flag.
- Release `allowNextOperation`.
- Worker checks stop immediately after wake and exits without issuing another TUN syscall.
- Join with a finite timeout.
- Assert worker terminated and operation count did not increase after stop.
- Only then close the service-owned PFD.

This phase proves that a worker awakened after stop does not begin a new operation.

### Phase B — stop while an operation has completed but worker is still in-flight

- Start a fresh worker with the real TUN FD.
- Worker performs exactly one bounded, valid TUN operation (preferably one full-length packet write), increments the operation counter, signals `operationCompleted`, and blocks on `allowWorkerExit`.
- Test waits for `operationCompleted`; this is the deterministic barrier proving the worker is still alive after the operation.
- Set the stop flag.
- Attempt the guarded owner close while the worker remains alive. The call must reject the close and leave the PFD valid.
- Release `allowWorkerExit`.
- Worker observes stop and exits without another operation.
- Join and assert `!worker.isAlive`.
- Guarded close now succeeds.
- Assert the borrowed `FileDescriptor` is invalid after owner close.

The test must distinguish “operation returned” from “worker terminated”; a completed syscall alone does not authorize descriptor close while the worker thread is still running.

## 4. Guarded close contract

Add a test-fixture-only owner method that accepts the worker reference (or an equivalent owner-tracked worker token) and enforces:

- Reject close if the worker is alive.
- Do not mutate or null the PFD on rejection.
- Permit close only after join has established worker termination.
- Keep the existing owner-only close path for tests that have no worker, but make the lifecycle test use the guarded path exclusively.

If the implementation instead moves worker ownership into the Service, the Service must own stop, wake, join, and close as one serialized operation. Do not expose an API that lets callers bypass the join barrier.

No native code, JNI, SoftEther session, TLS policy, or production packet pump is part of this gate.

## 5. Failure and timeout rules

- Every latch wait and join must have a finite timeout.
- On timeout, capture worker state and latch progress; do not close the PFD while the worker may still be alive.
- A failed join is a hard stop: preserve the descriptor and evidence, fail the test, and do not proceed to another lifecycle iteration.
- If the guarded close unexpectedly succeeds while the worker is alive, fail immediately; preserve the still-running worker and do not issue further descriptor operations.
- Do not use `Thread.sleep()`, polling loops, or arbitrary delays to coordinate the test.
- Use `finally` only for safe cleanup after the worker is known terminated. Never put an unconditional PFD close in a cleanup block that can race a live worker.

## 6. Required instrumentation assertions

At minimum:

| Assertion | Required result |
|---|---|
| Worker reaches pre-operation barrier | within timeout |
| Stop set before releasing pre-operation barrier | true |
| No new operation after stop | operation count unchanged |
| Worker reaches post-operation barrier | within timeout |
| Worker remains alive while post-operation barrier is held | true |
| Guarded close while worker alive | rejected |
| PFD remains valid after rejected close | true |
| Worker exits after release + stop | within timeout |
| Join completes | true |
| Guarded close after join | succeeds |
| Borrowed FD after owner close | invalid |

The test must log barrier transitions and monotonic timestamps with a dedicated tag such as `VpnMTunLifecycleProbe`. Do not log packet contents or unrelated user data.

## 7. Artifact and physical-run requirements

- Add the lifecycle test only to the isolated Consumer instrumentation source set.
- Keep the TUN service as sole PFD owner; worker borrows the FD and must never call `close(fd)`.
- Preserve standard Android VPN consent. If consent is missing, use the standard consent UI and rerun.
- No VPN server is required.
- Keep TLS validation unchanged.
- Build API24 and API29 compatibility jobs and the API29 arm64 artifact.
- Verify the AndroidTest DEX contains the exact lifecycle test method and log tag.
- Record ZIP, Consumer APK, and AndroidTest APK SHA-256 values.
- Physical result must be reported separately from CI/package verification.

## 8. Acceptance and interpretation

**PASS** only if both phases complete, no operation starts after stop, close is rejected while the worker is alive, the descriptor remains valid after rejection, the worker joins, and owner close invalidates the borrowed FD.

**FAIL** if any operation occurs after stop, close is allowed while worker is alive, the descriptor becomes invalid before join, join times out, or the borrowed FD remains valid after owner close.

**INCOMPLETE** if setup/consent/install prevents the test from reaching its assertions.

A JUnit PASS proves only this isolated test fixture's lifecycle contract. It does not prove the production SoftEther packet worker has the same synchronization or ownership implementation. That requires a later test wired to the actual production worker and must not be inferred from this fixture.

## 9. Current evidence boundary

The preceding physical receiver-pressure probe completed with JUnit PASS but measured 315/336 missing UDP datagrams (6.25% delivery). It used synchronous instrumentation-thread writes and had no background writer. The result is an end-to-end delivery deficit under paused-receiver conditions; it does not establish socket-queue overflow location and does not justify production packet-pump changes.

The lifecycle gate is independent of that pressure result. No production packet pump, JNI, native SoftEther, TLS, or VPN-server source was changed to make either probe pass.

## 10. Next implementation step

Implement the guarded owner-close contract and the two-phase latch/barrier instrumentation test. Then run host/static checks and CI before producing a new API29 artifact. Do not request another physical test until the artifact is built, its DEX contents and hashes are verified, and the exact install/run commands are prepared.

## 11. Implementation record — 2026-12-21

**Status:** IMPLEMENTED / CI VERIFICATION IN PROGRESS / PHYSICAL RUN PENDING

The first instrumentation implementation is now present:

- `TunDescriptorProbeService.closeProbeTunAfterWorkerStopped(worker)` is a synchronized, fixture-only owner guard. It rejects a live worker before touching the owned `ParcelFileDescriptor`; the rejection path leaves the PFD reference unchanged.
- `TunLifecycleBarrierProbeTest.workerMustStopAndJoinBeforeOwnerClosesTunDescriptor()` implements two bounded phases using `CountDownLatch`, `AtomicBoolean`, and timed `Thread.join`.
- Phase A parks the worker before its next operation, sets stop before releasing the barrier, and asserts that no operation begins.
- Phase B performs one full-length IPv4/UDP packet write on the borrowed real TUN FD, then holds the worker at a post-operation barrier. The test asserts that close is rejected while the worker remains alive and that the PFD/FD remain valid; after release and join, owner close must invalidate the borrowed FD.
- The worker never closes the borrowed descriptor. Cleanup interrupts/releases workers and joins them before it closes or unbinds the owner. If a worker cannot be joined, the test deliberately preserves the owner and descriptor instead of racing a close.
- The service's original no-worker close method remains for existing descriptor-only probes. The lifecycle test itself uses the guarded method for both successful closes.

Commits:
- `4c980c9c28585123e58018e281d3e11ed959a130` — guarded service close.
- `6d278305d3a34f00f9861e3d391e508aa2279e70` — initial lifecycle instrumentation test.
- `bb55f3a8bfc495c324138ede026bcdde51d86200` — remove unused local bookkeeping from the test.

**Evidence boundary:** no production packet-pump, JNI, native SoftEther, TLS, or VPN-server code was modified. A passing instrumentation run will validate only this fixture's ownership/barrier contract, not the production worker. CI/API-matrix builds and DEX inspection must pass before issuing the physical test package. Physical acceptance remains pending until the operator supplies device output.


## 12. Guard hardening after code review — 2026-12-21

A post-build code review found that the first guard could be bypassed by calling the fixture's legacy `closeProbeTun()` directly while a worker was alive. The test used the guarded method, but the owner itself did not enforce the invariant across every close path. This was corrected:

- The fixture now tracks the registered borrowed-FD worker.
- `registerProbeWorker(worker)` must run before the worker starts and only one worker can occupy the lifecycle slot.
- The ordinary `closeProbeTun()` now refuses to close while the registered worker is alive, so the legacy close route cannot bypass the barrier.
- `closeProbeTunAfterWorkerStopped(worker)` verifies that the supplied Thread is the exact registered worker and that it has terminated before delegating to owner close.
- `onDestroy()` fails safe: if a worker is still alive it logs and preserves the descriptor rather than closing underneath it.
- Both Phase A and Phase B register their worker with the owner before starting it.

Commits:
- `8e397a2d59e1074402197ec5197beacb3eaa8399` — register worker and reject legacy close while it is alive.
- `d7d7307b0b44cf4a91a4143e2a825a5635112357` — register both test workers with owner.
- `3322e3288054e3b2e3844334c1730cd8e5d1f3a4` — fail-safe service destruction.

This is a fixture-level enforcement improvement, not a production SoftEther worker fix. The earlier successful CI artifact was built from commit `bb55f3a8bfc495c324138ede026bcdde51d86200`, before this hardening; it is **not** the package to use for physical acceptance. A fresh CI build and fresh APK hashes are required for the hardened revision.


## 13. Hardened artifact verification — 2026-12-21

The hardened lifecycle gate and the new API31+ UDP `SO_RXQ_OVFL` diagnostic are included together in the same API29 arm64 consumer artifact. The lifecycle fixture remains instrumentation-only; no production packet pump/JNI/TLS/native SoftEther code was changed.

- Source commit: `3e6ace7679af7264a8b173a6bd95651c8bfbcfdb`.
- JNI/API matrix run `50783869671`: all three jobs succeeded (API24, API29 diagnostics, API29 standard).
- API24 compatibility run `50783869599`: success.
- API29 comparison run `50783869718`: success.
- Artifact ID: `17429598624` (`softether-official-runtime-api29-arm64-diagnostics`).
- ZIP SHA-256: `3f80e960c5de4207450724153f19066bbc1eb3495c54a73148595e64aec91fc8`.
- Consumer APK SHA-256: `f3366008398d01a5c7d743ce411c8c6dd6b6247c3723c5961891943ea6de41d5`.
- AndroidTest APK SHA-256: `137587440420f15bfbb410e8803b08c90b023638004362d186ba1d4da8274e91`.
- AndroidTest DEX inspection confirms the exact lifecycle test method and the new UDP overflow diagnostic test method/helper.

**Physical acceptance remains pending.** The next run on `5585fecc` must execute both instrumentation tests. The lifecycle test result and UDP diagnostic result must be evaluated separately. The UDP diagnostic must report `rxqOption`, `rxqCounter`, `cmsgCount`, per-mode missing sequences, and sentinel status. If the kernel does not support or return the counter, classify exact loss location as inconclusive; do not label it zero drops. No production fix is authorized by this diagnostic alone.
