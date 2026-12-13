# SSTP Auto Mode Device Log Forensics

Date: 2026-12-13  
Branch: `audit/sstp-module-wiring`  
Baseline tested APK: `VpnM-debug-arm64-android8.apk`, versionCode 166  
Device: Xiaomi 2201117TG, Android 13 / API 33

## Evidence from the supplied device report and log

- The manual MS-SSTP attempts on two VPN Gate endpoints failed with `OSC: ERR_UNEXPECTED`.
- The report states that the process exited before a TCP socket was observed in `/proc/net/tcp`; the independent `nc` probe to TCP/443 succeeded.
- The supplied Auto Mode log repeatedly shows an SSTP attempt followed roughly 0.5–0.6 seconds later by `SSTPController.kill()`, then a second cleanup invocation and `closeIfCurrent: session 1 is stale, service kept alive`. The Auto Mode attempt then expires at its 8-second deadline.
- The report's SoftEther witness connection succeeded on the same device/network/server/credentials. This validates that baseline, but does not validate SSTP.
- No crash or ANR was reported.

## Correction: interpretation of NATIVE_UNRESOLVED

The supplied report attributes the repeated SoftEther `NATIVE_UNRESOLVED` messages to cross-protocol contamination of SSTP. Source inspection does not support that as the cause of SSTP's early controller termination:

1. `AndroidConnectionAdapter.disconnect()` dispatches disconnect intents to SoftEther, OpenVPN, and SSTP services for every protocol attempt, then waits on the SoftEther `TeardownCompletion` signal. Consequently, a SoftEther teardown result can appear in the log after an SSTP attempt even though SSTP was the protocol being tested.
2. `lastTeardownWasResolved()` is consulted in the Auto Mode recovery path after an actual `NATIVE_BUSY` verdict; it is not a general precondition for starting MS-SSTP.
3. `TunnelStateWatcher.onSoftEtherNativeBusy()` invokes the native-busy callback only when the armed protocol satisfies `isSoftEtherProtocol()`. MS-SSTP is excluded by that predicate.
4. The literal `start refused: a tunnel is already active` lines occur after the log's `User requested stop` event, not within the repeated SSTP attempt sequence. They are not evidence that the SoftEther native-slot gate refused those SSTP dials.

Therefore, SoftEther teardown reporting is a separate lifecycle concern worth tracking, but the current evidence does **not** establish that `NATIVE_UNRESOLVED` caused SSTP's pre-TCP exception. Do not remove or weaken the fail-closed SoftEther native ownership gate on this evidence.

## Source-level failure path

- `SSLTerminal.initialize()` runs the setup coroutine with `bridge.handler`.
- An unexpected active-coroutine exception is rethrown to `Controller.attachHandler()`.
- The handler previously wrote `throwable.stackTraceToString()` only to the optional OSC `logWriter`; with file logging disabled, the stack trace was not available in logcat.
- The controller then calls `kill()`, explaining the first cleanup. Service shutdown can call cleanup again; the controller's generation check logs stale-session cleanup rather than allowing an old controller to stop a newer session.
- The socket path is ordered: TLS context/configuration, socket creation/registration, `VpnService.protect()`, TCP connect, TLS handshake, then SSTP HTTP negotiation. The old log did not identify which operation threw.

## Changes made on this audit branch

The following diagnostic, lifecycle, and integration changes were committed:

- `e1791e6b01dfe78ecb0639b58037049d1c7f9a58` — add a credential-free setup phase marker in `SSLTerminal`.
- `ddc79de3ec1bb12e10edcaa324f1805e879326a9` — add unexpected-failure diagnostics in `Controller`'s coroutine exception handler.
- `7012f70e03205649304f9c1404033058973c1376` — emit exception class names and stack frames (including cause/suppressed frames) without exception messages, avoiding accidental disclosure of proxy or endpoint-derived text.
- `58da5ab798dbcfb336955051fde6d2c8c2898b00` — split TLS configuration and socket setup into finer-grained diagnostic phases.
- `67e2f325cb6756985cc986d2f2b67b5d1d3e8d23` — add the proxy-connect phase and keep the phase-tagged `SSLTerminal` message concise so the full stack is emitted once by the controller handler.


The new Logcat path records exception class names and stack frames but deliberately omits exception messages, which may contain endpoint or credential-derived text. The setup phase contains no user data. The pre-existing optional OSC file logger remains unchanged.

## Additional teardown race found during final source audit

A final review of `Controller.kill()` found a real publication/cleanup race independent of the original transport exception:

- The old code launched an IO coroutine before safely publishing its `Job` reference. A fast cleanup could finish before the assignment completed.
- It also unlocked the teardown mutex before clearing `destructionJob`. A second caller could acquire the mutex and publish a new cleanup job in that window, only for the first cleanup to overwrite the reference with `null`.
- The result could be a caller observing a missing/stale destruction job during overlapping teardown requests.

Commit `22509a6f82f54586428a1b47fb749609fd1ee3f6` fixes this by creating the cleanup coroutine with `CoroutineStart.LAZY`, publishing its job before starting it, making the reference volatile for failed-`tryLock` readers, and clearing the reference before releasing the mutex. The cleanup remains independent of the service scope and NonCancellable.

The SSTP-to-Auto-Mode failure path was then corrected in these commits:

- `343458e11398444e351cad04ea18da24eb91f006` — observe the SSTP service's terminal error preference and complete the armed attempt-failure callback.
- `807abc36ae87f1885975096e0ddbd67725925ee3` / `b667383ed942a5b450924bd082398f4597c15bda` — persist the service session generation and accept only errors belonging to the active attempt generation.
- `aa638cebdd5e0d2ba508df0044deb4e6b8d91db9` / `282e3df8b9b04f3187429503b6bb60a2a7a464b9` — distinguish actual controller connection failures from unrelated SSTP log-writer setup errors.
- `194463aa64dcb424139403585f75130ce9a64139` / `86ce9b95d0ee4e59e721b9be7446ff1653779b6a` — add unit coverage for current-session failures, protocol isolation, and stale/non-connection errors.
- `f3c2e1cf32b791bca65bb4bee8a81011f5cad391` — publish all watcher attempt state before exposing the new volatile protocol marker, avoiding a narrow callback race.


This is a source-level concurrency correction. The final integration source was build- and unit-test-validated by CI run `49082312526` (PASS). It does not by itself prove that it caused the observed early SSTP termination.

## SSTP-to-Auto-Mode terminal failure wiring

The final integration trace identified why Auto Mode consumed its full 8-second budget after the SSTP controller had already failed:

- `SstpVpnService.notifyError()` writes a non-empty `PREF_LAST_CONNECTION_ERROR` value.
- Before this correction, `TunnelStateWatcher` observed only `ROOT_STATE` for SSTP. The service sets `ROOT_STATE=false` at the beginning of a connection attempt, so a failure before TUN establishment writes `false` again and produces no state-change event.
- Unlike SoftEther and OpenVPN, the SSTP path therefore never completed the already-existing `onAttemptFailed` deferred. Auto Mode waited until its per-protocol timeout, despite the controller having exited.

The fix now listens for `PREF_LAST_CONNECTION_ERROR` while an SSTP attempt is armed and completes a dedicated `onSstpAttemptFailed` callback on a tagged connection error. To prevent a delayed error from an older service session from failing a newer attempt, the service persists a monotonically advancing session generation and tags controller errors with the generation that emitted them. The watcher accepts an error only when its generation matches the active session and differs from the generation captured when the attempt was armed. Controller-originated error notifications are also rejected if their controller generation is stale. Log-writer setup errors carry no connection-failure generation and are ignored by Auto Mode.

The SSTP callback is deliberately separate from the existing SoftEther/OpenVPN endpoint-failure callback. The available SSTP error text does not prove whether the cause is local setup or peer rejection, so it maps to `UNATTRIBUTED_ERROR`: Auto Mode ends the wait and tries the next protocol, but records a neutral `UNKNOWN` history event and does not penalize/quarantine the server. This avoids turning a local pre-TCP fault into a false server strike.

Focused unit tests cover current SSTP errors, blank/no error values, protocol isolation, stale-generation rejection, non-connection log-writer errors, outcome classification, and neutral history attribution. This fixes Auto Mode's failure-detection/wait behavior and prevents stale-session error cross-talk; it does **not** fix or identify the underlying TLS/TCP exception itself.

The unclassified path was deliberately separated from the existing endpoint-rejection signal in these commits:

- `53e176cf9b83513877b960630e199e8d4c07be08` — dedicated SSTP terminal-failure callback.
- `a947a3645d5e221c43735356033052b42808f094` — map that callback to `UNATTRIBUTED_ERROR`, not endpoint rejection.
- `cfbbb6f129c34d6d334ca2d46cdd7d0b0292dc02` — record the outcome as neutral/unknown and skip the native-slot wait; do not set the server-rejection flag.
- `feafe1f61917503f59e9cc121fb6a7b157381a46` — add the matching `UNATTRIBUTED_FAILURE` diagnostic class.
- `a2f2a7ea0e3aa1320253aefa0f384b30532338ee` / `5154463cc9ca62647b0d639f063a0312d515feb1` — cover the new classification and verify that the controller's history path remains neutral.
- `54c0d35732d8a4809aa99280569aef1e4daa6919` / `b5b526209f545e721ff92691f1d6379034dacf29` — clarify the distinction between an unattributed SSTP error and an endpoint rejection in the Auto Mode decision path.
- `0d93646ae9b67edf5d9c3fc75c457543c51d8866` — clear all armed callbacks, including the new SSTP callback, when the watcher detaches.



## Validation status

- Previous audit CI at `bc44f09478ef046db1ebcb9a5b67f4bd9f9c001d`: PASS.
- CI Run `49080140611` for commit `5b428704d573c137ba46cdfa8dc39f9761d86db2`: PASS; all 29 reported build/test/artifact steps succeeded. This run includes the diagnostic logging and Controller teardown-publication fix, but predates the final SSTP-to-Auto-Mode callback and unattributed-outcome changes.
- CI Run `49085730959` for source commit `930428199a36c8f062ddc864cc2f4bd545e96225`: **PASS**. The job passed unit tests, dedicated split-routing/SSTP/SoftEther tests, instrumentation-test compilation and Debug/Release APK build steps.
- Documentation-head CI Run `49085758364` for `c90c7baffdf0dfe212bd10b7d2843455946b48ba`: **PASS**.
- Latest aggregated unit-test report artifact: `16664911367`; 148 XML suites, 1,705 tests, 0 failures, 0 errors, 1 skipped.
- Latest ARM64 Android 8+ Debug APK artifact: `16664492518`; extracted APK SHA-256: `8d113a2c758ac8a65449ee21fac455de3f42cf68fa9782eb2f066d1036de0f77`.
- Latest signed ARM64 Android 8+ Release APK artifact: `16664792252`; extracted APK SHA-256: `213b30b39d23a7441f0fb48211d8943d4edf31bd0352cec9b413fb1f96194d9d`.
- Real-device retest of the diagnostic/integration build: NOT YET RUN.
- SSTP TLS, SSTP control negotiation, PPP authentication, IP assignment, data plane, split routing, reconnect and soak tests: NOT TESTED / BLOCKED pending a new device run and an authorized MS-SSTP endpoint.

## Next device capture

After CI passes and the diagnostic APK is installed, capture logcat from immediately before a single manual MS-SSTP attempt until the service exits:

```sh
adb logcat -c
adb logcat -v threadtime -s SSLTerminal:E SSTPController:E SstpVpnService:D AutoMode:D
```

The decisive line is `SSTP setup failed; phase=...` followed by its exception stack. If the exception is not emitted, capture the full unfiltered logcat for the same interval. First test one manual endpoint; only then repeat Auto Mode. Do not interpret an 8-second Auto Mode timeout as the underlying transport error.

## Conclusion

The original device run conclusively demonstrates an SSTP failure before any observed TCP connection, but it does not identify the thrown exception. The diagnostic gap has been narrowed in code by logging the exact setup phase and exception stack frames to Logcat without exception messages. The SoftEther native-unresolved messages are correlated with the adapter's all-stack teardown and are not proven to block SSTP. The root transport failure remains open until the new diagnostic build yields its stack trace and a subsequent device test verifies a fix.


## Final branch-head CI confirmation (2026-12-13)

- Latest documentation commit is `c68179076fb72529ceb2ba12d06f2280010bf97c`.
- CI run `49088799951` for that exact branch head completed **SUCCESS**.
- Unit tests and dedicated split-routing/SSTP/SoftEther tests passed; Android instrumentation-test compilation and Debug/Release APK build steps also passed.
- This is build/test evidence only. It does not identify the original pre-TCP runtime failure or prove live SSTP interoperability. The device retest remains outstanding.
