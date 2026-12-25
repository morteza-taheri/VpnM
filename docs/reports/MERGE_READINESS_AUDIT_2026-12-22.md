# Merge Readiness Audit — 2026-12-22

Repository: `morteza-taheri/VpnM`  
Audit branch: `audit/auto-mode-strict-audit`  
Main at audit snapshot: `30bd7c798ecf2a3606bc6ff29888da8761e09be5`  
Audit head before this follow-up: `d21ca09509e13196bef07ad28bb4ce1a0d7e5801`  
Disposition: **NOT YET APPROVED FOR MERGE — technically up to date with main, but physical acceptance gates remain open.**

## 1. Scope and branch relationship

GitHub comparison of `main` to the audit branch reports:

- 834 commits ahead, 0 behind.
- 132 changed files.
- 15,358 additions and 3,648 deletions (19,006 changed lines).
- No open pull request was found for this head branch at audit time.
- `main` was not modified during this audit.

This is not a narrowly scoped Auto Mode patch. The branch carries interdependent changes across Auto Mode, service/session ownership in OpenVPN/SoftEther/SSTP, SoftEther native lifetime and resolver code, split routing and tunnel liveness, custom DNS, history/traffic accounting, UI, and CI. A merge decision must therefore cover the full 131-file diff, not only the recent disconnect fix.

## 2. Verified CI and instrumentation evidence

### Current-head Android CI

Run: [51130704807](https://github.com/morteza-taheri/VpnM/actions/runs/51130704807)  
Head: `7f07c90974ab9d269b1ca5d1b7c89d2269923e87`  
Result: **success**.

The single `build-pro` job completed successfully, including:

- `:app:testProDebugUnitTest`
- `:routingCore:test`
- `:SoftEtherClient:testDebugUnitTest`
- `:sstpClient:testDebugUnitTest`
- App and SoftEther Android instrumentation-test compilation
- Pro Debug APK assembly
- ARM64 Android 8+ Debug APK assembly
- Signed Pro Release APK assembly

The uploaded app JUnit report contains 161 XML files and 1,871 tests: 0 failures, 0 errors, 1 skipped. The one skipped case is `HtmlParserOracleTest.softetherUdpOnlyNeverBorrowsOpenvpnTcp`; its assumption requires a row combination absent from the current snapshot. It is not a failing assertion. The 1,871 count is the app test task's report; sibling module tasks are independently confirmed successful by the CI log, but their test counts are not included in this report artifact.

### Auto Mode Android instrumentation

Run: [51126611559](https://github.com/morteza-taheri/VpnM/actions/runs/51126611559)  
Head: `db4b219695a229374cf5ede73d45bdcdca52aa70`  
Result: **success**.

The raw uploaded XML was inspected: 6 tests, 0 failures, 0 errors, 0 skipped, on Android 13 / API 33 emulator. Four route-inspector tests and two MainLooper teardown-dispatch tests passed. The live fixture verified the app-owned VPN Network and exact include/exclude route snapshot, including the API 33 `RTN_THROW` exclusion for `1.1.1.0/24`.

The current head `7f07c909` differs from `db4b219` only in `AutoModeDisconnectSnapshotTest.kt` and the audit report; no production source or instrumentation source changed after that successful run. Thus the production implementation in the current head is the one exercised by this instrumentation run.

Scope limitation: the fixture inspects framework ownership and installed route tables. It does not forward packets, connect to a VPNGate server, or exercise a full Auto Mode recovery cycle.

### SoftEther bounded-resolver instrumentation

Run: [50623485055](https://github.com/morteza-taheri/VpnM/actions/runs/50623485055)  
Head: `d4621dfb99bfbeaec45ff6fb3bcbcfd840267681`  
Result: **success**.

The raw XML was inspected: one test, `BoundedResolverInstrumentationTest.boundedResolverWorkerLifecycle`, passed on Android 11 / API 30 emulator. The resolver implementation, resolver header, native test harness, and instrumentation test source are byte-for-byte identical between that tested commit and the current audit head.

Scope limitation: this validates the isolated bounded-resolver worker lifecycle only. It is not a SoftEther server connection test or a full native teardown/reconnect test.

### Earlier failed CI attempts

The branch history contains earlier failed and cancelled CI/instrumentation runs. They were investigated and corrected in subsequent commits; they are not the current-head result. In particular, the immediately preceding current-head CI failure was a stale source-shape assertion that expected the old local variable declaration. The test was updated to verify the new atomic capture pair, and the current-head CI run above passed.

## 3. Disconnect fix and service ownership

The recent disconnect remediation is present in:

- `ExternalTunnelDisconnect.kt`
- `AndroidConnectionAdapter.requestDisconnect()`
- OpenVPN, SoftEther, and SSTP service owner-token admission/retirement paths.

For a tracker-visible manual or process-restored tunnel with no in-memory Auto Mode snapshot, the adapter resolves the owning engine from the tracker protocol, reads that engine's persisted session-owner token, and dispatches only that service's disconnect action with the expected token. Each service checks the token before acting. Unknown protocols and missing owner tokens fail closed. If an Auto Mode attempt is still actively preparing but has no published snapshot, external fallback is refused to avoid disconnecting an unrelated manual session.

The user installed the Release APK built from the current head and reported that the previously intermittent hero-button disconnect issue appears to be resolved. This is useful physical smoke-test evidence, but it is not yet a complete, independently reproducible protocol/process-state matrix.

## 4. Custom DNS preservation

Custom DNS remains implemented through the shared `VpnDnsConfig` resolver. The code wiring covers Auto Mode, manual OpenVPN/SoftEther, Status-screen connection paths, and SSTP preference-to-builder handling. The current app JUnit report confirms `CustomDnsDefaultTest`: 8 tests, 0 failures, 0 errors, 0 skips.

The tests verify custom DNS enabled/disabled behavior and per-address fallback for blank/missing values. They are JVM policy/source-wiring tests, not live assertions against `LinkProperties.dnsServers` on an established VPN.

## 5. Material risks and acceptance gaps

### R1 — Physical protocol and ownership matrix (HIGH)

Still required on the Redmi Note 10 / Android 13 device:

- Manual and process-restored disconnect for OpenVPN, SoftEther, and SSTP.
- Auto Mode connect, Stop while Connecting, Stop while Connected, repeated taps, and replacement by a new session.
- Confirm that a delayed old-owner disconnect never terminates the replacement owner.
- Confirm service notification disconnect and app hero-button disconnect agree.
- Recheck the reported intermittent Connect/Disconnect behavior over repeated cycles.

The user's recent smoke test is positive, but only the reported scenario is covered.

### R2 — Live custom DNS (HIGH)

For each supported engine, enable custom DNS with two distinct valid addresses, connect, and compare the configured values with the active VPN Network's `LinkProperties.dnsServers`. Repeat after Auto Mode recovery and after a manual-to-Auto Mode transition. The current tests do not prove live resolver publication.

### R3 — Route-aware liveness on the physical OEM (HIGH)

API 33 emulator instrumentation passed, but the Redmi Note 10's OEM framework behavior has not been checked in this audit. In particular, `VpnOwnerUidReader` uses reflective access to `NetworkCapabilities.getOwnerUid()`, and `OwnedVpnNetworkSelector` intentionally fails closed if any Network cannot be classified. On some OEM/transient states this may yield `NOT_APPLICABLE` and suspend active silence verdicts. Passive owner/revocation checks remain active, but physical verification is required to establish the real behavior.

### R4 — SoftEther native unresolved-operation policy (HIGH, intentional safety trade-off)

`NativeLifetimeRegistry` now treats deadlines as diagnostic only. The native slot is released only after the owning flow exits and cleanup is confirmed; a timeout, cancellation, or missing callback is not accepted as proof that native code stopped. This is memory-safety conservative and avoids freeing a live native structure. The trade-off is that a truly non-returning native operation can retain the process-wide slot indefinitely, preventing subsequent SoftEther attempts until the process is restarted. This behavior must be explicitly accepted and physically exercised; do not reintroduce timeout-based release without native proof.

### R5 — OpenVPN ANR remediation (MEDIUM/HIGH)

The branch includes the lock-order remediation and a source-contract regression test. Current Android CI passes, and the user has earlier OpenVPN physical test evidence on a prior app build. However, the specific server-list-search ANR scenario documented in `OPENVPN_ANR_LOCK_AUDIT.md` has not been repeated against this branch's current APK. Repeat server-list search and concurrent refresh/connect activity while collecting ANR traces.

### R6 — SSTP runtime behavior (HIGH)

SSTP owner-token, teardown, reconnect and EchoTimer tests compile/pass in the JVM suite, but there is no current-head physical SSTP connect/disconnect/replacement result in this audit.

### R7 — Merge workflow persistence (RESOLVED IN THIS AUDIT)

The Auto Mode and SoftEther resolver instrumentation workflows originally watched only `audit/auto-mode-strict-audit`. After merge they would not run on `main`. Their push branch filters are updated in the merge-preparation commit to include both `main` and the audit branch. This keeps these regression gates active after integration.

## 6. Merge recommendation

**Do not merge directly to main yet.** The branch is 0 commits behind main and the current-head CI is green, so the Git relationship is clean. That does not close the physical acceptance gaps above, especially because this branch contains 15k+ additions across three VPN engines and native lifecycle code.

Recommended sequence:

1. Complete R1–R3 and R6 on the physical Redmi Note 10, recording exact APK SHA, protocol, server source, and logs. Use Auto Connect / server DB for protocol selection rather than manual server picking.
2. Repeat R5's OpenVPN ANR scenario on the current Release APK.
3. Review the full 131-file PR diff by subsystem, with particular attention to the SoftEther native lifetime trade-off and the service owner-token checks.
4. Open a draft PR from this branch to `main`; retain the current CI evidence and this report in the PR description.
5. Require a fresh CI run for the final PR head and confirm the new `main`-targeted instrumentation workflows are active.
6. Make the merge decision only after the physical matrix and final PR-head checks are recorded.

No merge, cherry-pick to main, or main-branch edit was performed as part of this audit.


### Additional native-flow admission guard (2026-12-22)

- Deep review found that `NativeAttemptCoordinator.beginFlow()` stored a single `activeFlow` reference but did not reject a second registration while the first flow was still active. Although current controller paths are intended to sequence initial connect and reconnect, replacing the reference would let teardown wait for only the newer flow and could miss an older native call.
- Hardened `beginFlow()` to fail closed when either teardown has begun or an active flow is already registered. The reconnect log now describes both rejection causes accurately.
- Added `secondNativeFlowCannotReplaceAnAlreadyRegisteredFlow`: a second concurrent registration is rejected, while a later sequential flow is admitted after the first exits.
- This is a defensive invariant hardening discovered during merge review. It requires fresh SoftEther JVM CI and bounded-resolver instrumentation is unaffected by the source path, but the Android CI is required before accepting the change.


### Hermetic SoftEther native instrumentation added (2026-12-22)

- The existing `NativeConnectionTest` contains 31 hermetic loopback/race/bounds/lifetime tests, but the previous workflow only executed `BoundedResolverInstrumentationTest`; the native suite was compiled, not run.
- Added a `hermeticOnly=true` instrumentation argument that skips live VPNGate server discovery in the test class. The SoftEther native workflow now runs the selected hermetic methods (tests 12–29 and 31–42) after the bounded-resolver test.
- Test 30 / B3s C5 is deliberately excluded: its own source comment reserves the real no-response timeout case for separate explicit approval. Tests 1–11 are live VPNGate integration tests and are not run in this hermetic CI step.
- The workflow now watches all SoftEther main/test/androidTest sources and runs on both `main` and the audit branch, so native lifecycle regressions remain covered after merge.
- This new native instrumentation run is pending for the commit that adds the gate; do not count it as passed until its XML result is inspected.


### Workflow syntax correction (2026-12-22)

- The first commit adding the hermetic native instrumentation step produced a workflow-level failure before any job was created. The class-list continuation lines were not indented inside the YAML `run: |` scalar.
- Corrected the command to pass the comma-separated AndroidJUnitRunner class/method list as one quoted shell argument. This is a workflow-only correction; no production code or native test logic changed.
- The failed workflow parse/run is retained: [51158421630](https://github.com/morteza-taheri/VpnM/actions/runs/51158421630). It had zero jobs and therefore executed zero tests. It is not a native test failure or pass.
- Fresh SoftEther instrumentation and Android CI are required on the corrected head.


### Session-event ownership re-audit (2026-12-23)

Disposition: **OPEN HIGH-SEVERITY MERGE BLOCKER — callback ownership is not yet end-to-end correlated.**

The earlier statement that service owner-token checks were sufficient must be narrowed. Those checks protect command admission and stop requests, but they do not automatically identify the origin session of every asynchronous state callback.

Evidence in the current branch:

1. `TunnelStateWatcher` records `connectedStack: Stack?`, where `Stack` is only `SOFTETHER`, `OPENVPN`, or `SSTP`. `reportLost(stack)` accepts a terminal event when the protocol stack matches; it does not compare a session-owner token or generation.
2. The OpenVPN `VpnStatus.StateListener.updateState(..., intent)` callback receives an `Intent`, but the current watcher does not extract or validate an immutable session-owner token from it before setting `connectedStack` or reporting loss.
3. SSTP watcher and `GlobalVpnTracker` observe the shared `ROOT_STATE` preference as a boolean. That preference does not encode which SSTP owner wrote the transition.
4. `GlobalVpnTracker.VpnStackLedger` stores `VpnStackReport(protocol, ...)` and reconciles terminal events by protocol string. It cannot distinguish a delayed terminal event from SSTP/OpenVPN session A after session B of the same protocol has become current.
5. The existing `AttemptOwnershipLedger` tracks Auto Mode controller attempts and engine owner tokens for adapter-side operations. It is not currently the identity carried by all service-to-watcher and service-to-global-tracker state events.

Consequently, the prior same-protocol delayed-event scenario remains possible in the state model. This audit does not claim it has been reproduced on the physical device; it is a source-level ownership gap and the current emulator tests do not prove it impossible.

Required implementation contract before merge:

- Define one immutable event identity containing engine/protocol, exact service session-owner token, and (where needed) a monotonic service generation.
- Publish that identity with every CONNECTED, DISCONNECTED, ERROR, teardown-complete, and SSTP root-state transition. A callback without an attributable identity must not retire or overwrite a currently owned session.
- Make `TunnelStateWatcher` bind the exact owner identity to the armed Auto Mode attempt and reject every callback whose owner token/generation differs.
- Key the global live-session ledger by exact session identity, not protocol name. A terminal event may retire only the matching record; a stale event must leave a replacement record and its published state untouched.
- Preserve compatibility for manual and process-restored sessions by having each service publish its own admitted owner token; do not synthesize identity in the UI or infer it from the protocol.
- Add deterministic tests for A-connected → B-replacement → late-A-disconnected, same-protocol and cross-protocol variants, stale SSTP preference delivery, OpenVPN stale listener delivery, duplicated terminal events, and concurrent callback ordering.

Why this is not patched by a protocol-only workaround: adding a token check only in `TunnelStateWatcher` would leave `GlobalVpnTracker` vulnerable, while changing only the tracker would leave Auto Mode's loss callback vulnerable. The identity must originate at the service lifecycle boundary and flow through both consumers. In particular, a boolean SharedPreferences edge is not a durable event envelope; SSTP needs a token-bearing event channel (or an equivalent owner-checked publisher), not merely another read of `ROOT_STATE`.

Implementation is intentionally not marked complete in this commit. The source change crosses the public callback contracts of three independent VPN engines and their service lifecycle code. A partial patch would create false confidence and could suppress legitimate manual disconnects or accept stale ones. The next implementation commit must include the service publishers, both consumers, and the deterministic race tests together, followed by full Android CI and physical validation.

### Follow-up CI after native-flow admission guard (2026-12-23)

- Commit: `d21ca09509e13196bef07ad28bb4ce1a0d7e5801` (`fix(softether): reject overlapping native connect flows`).
- Android CI run: [51155405533](https://github.com/morteza-taheri/VpnM/actions/runs/51155405533), conclusion **success**.
- The successful `build-pro` job ran unit tests, routing/SoftEther/SSTP unit tests, compiled app and SoftEther instrumentation tests, and assembled the Pro Debug, ARM64 Android 8+ Debug, and signed Pro Release APKs.
- This run does not execute device/emulator instrumentation. The new hermetic SoftEther native instrumentation gate still requires a separate successful instrumentation run with its XML inspected.

The branch remains 0 commits behind `main`; this follow-up changes only the audit report. No merge or edit to `main` was performed.



### Session identity propagation trace (2026-12-23)

A second pass traced the existing service-owner tokens to the actual state-publication boundaries. This confirms that the problem is not an absence of owner tokens in the services; it is that the token is dropped before state events reach the two app-level consumers.

- **OpenVPN:** `OpenVPNService` already admits and persists `mSessionOwnerToken`, increments `mSessionGeneration`, and scopes `endVpnService(expectedOwnerToken)`. However, `VpnStatus.StateListener.updateState(..., intent)` is a separate callback path. The current `TunnelStateWatcher.updateState` and `GlobalVpnTracker.updateState` do not validate an owner token from that callback. The callback's `Intent` parameter is not proof of session identity unless the producer explicitly stamps it with the captured process-session token; the current consumer code does not do so.
- **SSTP:** `SstpVpnService` already has `currentSessionOwnerToken`, an owner policy, and generation-checked reconnect/teardown paths. But `setRootState(Boolean)` writes only `OscPrefKey.ROOT_STATE`; both app consumers react to that boolean preference. The owner token is not part of the observed state transition.
- **SoftEther:** `SoftEtherVpnService` already maintains `currentSessionOwnerToken` and session-owned controllers. Its static `notifyListeners(state, assignedIp)` currently forwards only those two values. Both `TunnelStateWatcher` and `GlobalVpnTracker` therefore receive a protocol state without the publishing session token.
- **Global ledger:** `VpnStackEvent` and `VpnStackReport` are keyed by protocol string only. Even though `stateLock` serializes reconciliation, serialization cannot establish which session emitted an event.

This narrows the required change: retain the existing per-service admission/owner policies, but add a token-bearing state-event contract at each publisher and make both consumers reconcile against that exact identity. Do not replace the service's established owner policies or create a second, unrelated Auto Mode token system.

Implementation sequencing is now explicit:

1. Add a small shared immutable event identity contract in a module visible to all three service modules and the app. It must carry engine key, owner token, and service generation where the service already has one.
2. Publish captured identity with SoftEther state callbacks; publish the process-thread's captured owner identity through OpenVPN's status path (not by reading whichever owner happens to be current when a delayed callback is delivered); replace SSTP's boolean-only state edge with a token-bearing publication while retaining `ROOT_STATE` for UI compatibility.
3. Change `TunnelStateWatcher` to bind the owner identity on CONNECTED and accept terminal events only for that exact identity.
4. Change `GlobalVpnTracker` / `VpnStackLedger` to key live records by exact owner identity and reject stale terminal events without deleting a replacement session.
5. Add deterministic same-protocol replacement and delayed-callback race tests, then run all unit tests, all hermetic instrumentation, and physical protocol tests.

No production code is changed by this trace commit. In particular, it would be unsafe to retrofit the token by reading a service's *current* static owner inside a delayed callback: that can relabel an old callback as belonging to the replacement session, which recreates the very race being closed. The identity must be captured by the producer at the point the session's callback/work is created and carried unchanged to delivery.


### Shared session-event identity foundation (2026-12-23)

The first implementation slice is now committed:

- Added `routingCore/.../SessionEventIdentity.java`, an immutable shared contract carrying a stable engine key, the admitted owner token, and a positive service generation.
- Added JVM tests for value equality, same-engine owner replacement, generation changes when an owner token is reused, and rejection of blank owners / non-positive generations.
- The type deliberately excludes mutable service lookups and does not allow a delayed callback to be relabelled with the service's current owner.

Commits:
- Contract: `d268abf174ef2ee69edd05b990d7617ccb785e6a`
- Tests: `9b82c49add392d0a5ba67b4465989d0098726d71`

**This is only the shared contract and its tests.** The three publishers, `TunnelStateWatcher`, and `GlobalVpnTracker` have not yet been migrated to carry/require this identity. The original session-event ownership blocker therefore remains open. No test result is claimed here: the GitHub Actions API returned no push workflow run for the test commit at the time of this audit update. Production integration must follow in separate, reviewable slices, beginning with SoftEther's already session-captured callback closure, then OpenVPN's process/status publication path, then SSTP's boolean preference event replacement. The app consumers must not treat a missing identity as an authoritative terminal event.


## SoftEther session identity propagation (2026-12-23, follow-up)

Implemented on `audit/auto-mode-strict-audit`:

- `SoftEtherVpnService` now constructs a `SessionEventIdentity("softether", ownerToken, generation)` immediately after successful owner admission. The connection callback closes over that immutable identity and passes it through state handling and listener delivery.
- The listener API now has an identity-preserving callback. The legacy callback remains as a compatibility fallback for consumers that have not migrated; listener replay includes the last published identity.
- `TunnelStateWatcher` stores the exact identity associated with SoftEther CONNECTED and accepts DISCONNECTED/ERROR as a tunnel-loss signal only when the event identity matches. Missing identity fails closed. The same-protocol A-connected -> B-replacement -> late-A-terminal case is explicitly represented by a pure matcher test.
- `GlobalVpnTracker` and `VpnStackLedger` now retain SoftEther session identity in the live-stack record. A terminal event with a missing or mismatched identity cannot retire an identity-owned live record. OpenVPN and SSTP retain their existing protocol-level behavior pending their own identity migrations.
- Added ledger tests for same-protocol replacement, stale A terminal event, identity-less terminal rejection, and matching B terminal acceptance.

Commits:
- `c601f14594e03b5adcdf0a639f9985fc1b062394` — preserve session identity in SoftEther state events.
- `e6c89a2a6e7fe7a8598f4c4244576ed6799511b8` — match Auto Mode SoftEther loss to exact session identity.
- `f405c55b3038d8985a6ae54a1dae96d5a278f82a` — scope GlobalVpnTracker SoftEther terminal events to session identity.
- `c1058757e66bdd9e8474a0dd11cd377d6db72069` — add VpnStackLedger same-protocol stale-session tests.
- `a8e1c0c2cca486a97da49c171664ff9d55578771` and `8c832d4a47e774be3d4284cf608dd125bc67e59f` — fail-closed matcher and its unit tests.
- `854757d07c6c7a80992484f5e3a47061a593dc98` — clarify identity comparison contract.

Validation status at report update:
- Source-level review confirms `app` and `SoftEtherClient` both depend on `:routingCore`.
- GitHub Actions runs triggered during sequential pushes were repeatedly cancelled by subsequent pushes before completion. The Auto Mode instrumentation run triggered by the watcher change was also cancelled by the next push. No passing build/test result is claimed for this set of changes.
- Android CI run `51254162139` for commit `8c832d4a` was cancelled. A later full Android CI run must complete against the final branch head.
- Physical-device verification has not been performed.

Remaining merge blockers:
1. OpenVPN must publish an immutable identity captured at the state-producing source; the current `VpnStatus.StateListener` intent path does not yet prove which OpenVPN service session emitted a terminal event.
2. SSTP must replace the unscoped `ROOT_STATE` Boolean signal with an identity-bearing event; a preference flip alone cannot distinguish a late old-session loss from a replacement session.
3. The SoftEther legacy listener callback remains for compatibility. All authoritative consumers must use the identity-preserving callback; remove the compatibility path only after a repository-wide call-site audit.
4. Add/complete ordering tests at the actual event-publisher/consumer boundaries, then run Android unit tests, instrumentation, and physical A-connected -> B-replacement -> late-A-disconnected scenarios.

**Current assessment: partial production migration; NOT merge-ready.** No merge to `main` has been performed.

## Cross-engine session identity migration update (2026-12-23)

This section supersedes the earlier "Remaining merge blockers" snapshot above for the standard SoftEther, OpenVPN 2.x, and SSTP paths.

### OpenVPN 2.x publisher and consumer path

- `OpenVPNService` captures `SessionEventIdentity("openvpn", ownerToken, generation)` immediately after owner admission and passes that immutable value to both `OpenVPNThread` and `OpenVpnManagementThread`.
- Management-state publication (CONNECTING, handshake/auth states, retry/pause states, and AUTH_FAILED) now uses identity-bearing `VpnStatus` overloads. The process thread's NOPROCESS terminal event carries the same captured identity.
- `VpnStatus.IdentityStateListener` preserves identity on live delivery and last-state replay. `OpenVPNService` rejects notifications from a retired generation; `TunnelStateWatcher` and `GlobalVpnTracker` consume the identity-aware callback.
- Process exit cleanup now calls `openvpnStopped(SessionEventIdentity)` and is fenced by both owner token and generation. A late process exit cannot retire a replacement even if a token were reused.
- The reflection-loaded optional OpenVPN 3 backend is not present in the inspected source tree and has not been migrated or verified. Its identity-less status events fail closed in Auto Mode; this remains an explicit compatibility blocker until that backend is inspected or disabled for the relevant build.

### SSTP publisher and consumer path

- `SstpVpnService` now publishes CONNECTING, CONNECTED, DISCONNECTED, and ERROR through a session-state listener carrying `SessionEventIdentity("sstp", ownerToken, generation)`.
- `beginSessionGeneration()` refreshes the immutable identity for both initial admission and same-owner reconnect generations. `Controller` passes its captured generation to CONNECTED, error, and teardown paths; stale generation writes are rejected.
- Confirmed terminal delivery occurs outside the SSTP owner lock to avoid calling Auto Mode listeners while holding the service ownership lock. `ROOT_STATE` remains for UI/tile compatibility but is no longer the authoritative state source for Auto Mode or `GlobalVpnTracker`.

### Auto Mode and global ledger hardening

- A keyed Auto Mode attempt now requires an engine owner binding. The adapter binds the dispatched owner token before engine start and verifies it again against the service admission receipt.
- `TunnelStateWatcher` captures the full `SessionEventIdentity` from that owner's CONNECTING event and accepts CONNECTED/attempt-failure events only for the exact generation. Keyed attempts no longer replay a previous process-wide SoftEther CONNECTED state.
- `GlobalVpnState` now retains session identity. `VpnStackLedger` retires an older same-protocol live record when a different identity-bearing CONNECTING event proves a replacement was admitted; a late old terminal event cannot clear the replacement's CONNECTING state.
- Added JVM tests for OpenVPN and SSTP same-protocol replacement, OpenVPN late-A terminal during B CONNECTING, exact generation comparison, and strict attempt-owner binding. Existing SoftEther replacement tests remain.

### Validation and remaining blockers

- Current source head at the time of this report: `c26aa1dfd1b4f254c17485fd950b97a01f3b9a32`.
- Android CI run `51258098409` and Auto Mode instrumentation run `51258098432` were started for that source head. At report time, Android CI was pending and instrumentation was still installing the Android SDK/NDK; the test tasks had not started. No pass is claimed.
- No physical-device test has been performed for A-connected -> B-replacement -> late-A-disconnected on OpenVPN or SSTP.
- The SoftEther legacy listener callback remains as a compatibility fallback; it is deliberately non-authoritative for identity-sensitive loss handling. A repository-wide audit is still needed before removing it.
- The optional OpenVPN 3 backend remains unverified as described above.
- End-to-end publisher ordering and teardown races still require successful CI plus physical-device verification.

**Current assessment: substantial cross-engine identity migration implemented; NOT merge-ready.** `main` has not been modified and no merge has been performed.
## Final ownership hardening and validation snapshot (2026-12-23)

This update supersedes the source-head and validation snapshot in the preceding section.

- `SessionEventIdentity.nextGeneration(engineKey)` now allocates a process-wide monotonic generation per engine. Service-object recreation in the same app process cannot reset the event-order counter; a process restart resets both producers and in-memory consumers together.
- SoftEther now uses that process-wide generation. Every `sendConnectionStateBroadcast` call must pass an explicit identity; there is no default that reads `activeSessionEventIdentity` at callback-delivery time. The cancellation path uses its captured identity, and `stopVpn` snapshots the tearing-down identity while holding the owner lock before asynchronous cleanup.
- OpenVPN 2.x uses the process-wide identity generation separately from its local service-owner generation. Both `OpenVPNThread` and `OpenVpnManagementThread` receive the captured identity. `openvpnStopped(identity)` validates the identity generation before owner retirement.
- SSTP uses the process-wide identity generation while retaining its local generation for controller/service fencing. `ROOT_STATE` writes are serialized with generation admission; session-state listeners receive CONNECTING/CONNECTED/DISCONNECTED/ERROR with the captured identity, and late listeners receive the last event for replay.
- The Auto Mode adapter initializes `GlobalVpnTracker` and attaches `TunnelStateWatcher` before engine dispatch. It binds the dispatched owner token, verifies the admission receipt, captures the full generation from the engine's CONNECTING event, and disables process-wide last-state replay for keyed attempts.
- `GlobalVpnState` retains the current or terminal identity as an ordering tombstone. The ledger rejects lower-generation replays even after a newer session has already disconnected, and a replacement CONNECTING event retires the prior same-protocol live record.

Current source head: `334610e20c65cc6f2b3211b30e602c085b4a605d`.

Validation at this snapshot:
- Auto Mode Android instrumentation run `51259442137` was in progress at checkout/runner setup; the test task had not started.
- Android CI run `51259442126` was pending.
- Prior sequential-push runs were cancelled before test completion. No successful build, unit-test, or instrumentation result is claimed.
- No physical-device race test has been performed.

Current branch comparison: `audit/auto-mode-strict-audit` is 915 commits ahead of `main` and 0 behind (`main` SHA `30bd7c798ecf2a3606bc6ff29888da8761e09be5`). `main` remains untouched.

Remaining blockers are the optional reflection-loaded OpenVPN 3 backend (not present in the inspected source tree and not identity-migrated), the SoftEther legacy listener compatibility callback (must be removed only after all external call sites are audited), successful CI on the final source head, and physical-device verification of same-protocol replacement plus late terminal callbacks.

**Current assessment: cross-engine ownership propagation is implemented for SoftEther, OpenVPN 2.x, and SSTP; NOT merge-ready pending CI, optional OpenVPN 3 review, and physical validation.**

## Current merge-preparation checkpoint (2026-12-24)

This checkpoint supersedes the branch-count and CI-head snapshots above where they differ.

- Audit branch head: `91cbaa6fa2f95b8a2f07835ee61e274470d84c5e` (`docs(audit): trace VPN Gate profile auth and EKU checks`).
- `main` head: `30bd7c798ecf2a3606bc6ff29888da8761e09be5`.
- GitHub compare: **1081 commits ahead, 0 behind; 170 changed files**. The branch is current with main, but the change set remains broad and is not a merge-sized Auto Mode-only patch.
- No open pull request currently exists for this branch.
- Android CI run `51593639717` on the current head completed successfully. The `build-pro` job passed app unit tests, routing/SoftEther/SSTP unit tests, instrumentation APK compilation, Pro Debug and ARM64 Debug APK assembly, and signed Pro Release APK assembly.
- The current head commit changes documentation only. It did not trigger a fresh Auto Mode instrumentation workflow. The previously recorded instrumentation result is not sufficient to certify all subsequent Auto Mode production changes; a new instrumentation run on the final code head remains a merge gate.
- The branch still requires physical-device acceptance for the documented owner-replacement/disconnect matrix, live custom DNS, OEM route-aware liveness, SSTP behavior, and the SoftEther native unresolved-operation trade-off. A green Android CI build does not close these gates.
- The user has explicitly moved the VPN Gate `AUTH_FAILED` / endpoint / certificate-policy investigation to the specialist OpenVPN branch. Do not extend that diagnostic or make OpenVPN authentication-policy changes on this audit branch. The existing OpenVPN 2.x session-event identity plumbing remains in scope only to the extent that Auto Mode relies on correctly attributed terminal events; the optional reflection-loaded OpenVPN 3 backend remains an explicitly unverified compatibility item.
- The existing OpenVPN diagnostic note and API/profile audit are documentation already present in this branch's diff. They must not be treated as evidence that the specialist OpenVPN investigation is complete, nor as a reason to expand this branch's code scope.

**Disposition remains NOT READY FOR MERGE.** Keep `main` unchanged. Before opening a merge PR, finish the final-head Auto Mode instrumentation and source-level scope review, then record the physical-device acceptance results or explicitly retain them as release/merge blockers. No merge or cherry-pick to `main` has been performed.


## Merge preparation plan — 2026-12-24 (head before this note: `1cca7ce4218ecefb56710d74675dda303cc1102e`)

This section supersedes the earlier 2026-12-24 checkpoint above.

### Exact branch relationship and scope

- PR: #30, still Draft/open/unmerged.
- Base `main`: `30bd7c798ecf2a3606bc6ff29888da8761e09be5`.
- Audit head before this note: `1cca7ce4218ecefb56710d74675dda303cc1102e`.
- GitHub compare: 1101 commits ahead, 0 behind; 167 changed files.
- Changed-file classification from the current PR filename list:
  - 54 Auto Mode files (implementation and tests);
  - 48 protocol-module files (SoftEther, OpenVPN/vpnLib, SSTP);
  - 4 shared routingCore files;
  - 25 repository/settings/server-list/DNS and adjacent application files;
  - 3 workflow files;
  - 9 documentation/report files;
  - 24 remaining app/UI/model/connection integration files.
- This classification is a triage map, not approval of any group. It demonstrates that this PR is not a narrow Auto Mode-only change.

### Confirmed current-head checks

- PR is open, Draft, and not merged; `main` remains at the base SHA above.
- No GitHub Actions workflow run and no commit status check were returned for `1cca7ce` at the time of this review. The earlier successful runs on `bd27d90` are not current-head CI evidence.
- User physical smoke test: initial Auto Connect was installed and reported as working without an observed problem. This does not cover reconnect after unexpected loss, network handover, manual Stop races, all protocol priorities, upgrade migration, or live custom DNS.
- Timeout KDoc mismatch (5–60 versus actual 5–30 seconds) was corrected in `AutoModeController.kt` in commit `1cca7ce4218ecefb56710d74675dda303cc1102e`. This commit is documentation-only.

### Scope decisions required before merge

1. **Protocol modules — separate ownership:** do not accept the 48 SoftEther/OpenVPN/SSTP file changes as implicitly approved by Auto Mode acceptance. The already recorded specialist findings remain open: SoftEther C NUL-termination defect (High), SSTP exception-safe teardown defect (High), and OpenVPN stale global status publication (Medium–High). Fix and validate them on their specialist branches, or explicitly exclude/split those module changes from the Auto Mode merge. No specialist implementation fix is claimed here.
2. **Shared routingCore — explicit dependency review:** retain only the identity/disconnect primitives required by the Auto Mode adapter, with API compatibility and cross-engine ordering tests. Review each shared file and its consumers before merging.
3. **Server-list and settings changes — product approval required:** current PR changes server-list cap default to 500, allocates 10% each to manual and CSV stores, extends update timeout choices/default to 120 seconds, changes emergency-source configuration from toggleable enabled rows to fetching all configured rows, and adjusts retention ranking. These are not automatically required for Auto Mode. Keep them out of the Auto Mode merge unless each behavior is separately approved and tested.
4. **Emergency-source behavior:** the current fetch path calls `listAll()` and reads all configured source rows. This is a user-visible behavior change from enabled-only selection and must be explicitly accepted or reverted/split. The selected-route fetcher injection is a separate correctness improvement and needs deterministic behavior tests plus physical Wi-Fi/mobile/VPN handover verification.
5. **Workflow permissions:** `.github/workflows/android-ci.yml` declares workflow-wide `contents: write`, while the normal CI tasks primarily build and upload artifacts. Release publication is tag-gated later in the same workflow. Before merge, reduce token permissions to least privilege (read-only for ordinary CI; grant contents write only to the release-publishing job/step if technically supported by the workflow structure). Do not remove release capability without replacing it deliberately.
6. **Remaining app/UI files:** review the 24 unclassified integration files and 25 repository/settings-adjacent files for unrelated behavior, migration compatibility, and regressions. Do not infer approval from green tests.

### Ordered merge gates

- **Gate A — scope and disposition:** produce a final file-by-file disposition: Auto Mode required; shared routing dependency; specialist protocol work; separately approved product behavior; unrelated/revert. Split the PR if possible so the Auto Mode merge does not silently absorb protocol/product changes.
- **Gate B — source and test audit:** finish source review of Auto Mode session start/stop, fresh-start versus internal-recovery quarantine semantics, retry accounting, per-attempt timeout, network loss/recovery, route-aware liveness, data-path verdict, manual UI/notification disconnect, and stale callback rejection. Check that tests assert runtime behavior rather than only source strings.
- **Gate C — exact-head CI:** run Android CI and Auto Mode instrumentation on the exact final candidate SHA; inspect all job results, test XML, APK outputs, and artifact SHA-256. Any code change after those runs invalidates exact-head evidence.
- **Gate D — physical acceptance:** on Redmi Note 10 / Android 13, test fresh Auto Connect from the database server list; Stop while Connecting and Connected; unexpected disconnect and recovery; Wi-Fi/mobile handover and offline wait; manual-to-Auto and Auto-to-manual ownership; repeated connect/disconnect; protocol priority and enabled-protocol filtering; persisted timeout/retry values after app restart/upgrade; and live custom DNS on each supported engine. Record logs and outcome per case.
- **Gate E — release candidate:** inspect versionCode before build and increment above 171 (minimum 172); record versionName, versionCode, branch, exact commit, ABI, signing identity/verification result, and APK SHA-256. Do not reuse the previous APK as evidence for a new source head.
- **Gate F — final authorization:** refresh the base branch and compare again; ensure no new commits on main were missed; confirm all gates and specialist dispositions; convert Draft only after review is complete; request the user's explicit approval. Only then perform the merge using an available authorized GitHub action/UI. No merge is authorized by this preparation request alone.

### Current decision

**NOT READY FOR MERGE.** Do not merge PR #30 or modify `main`. Immediate blockers are exact-head CI/instrumentation, the remaining Auto Mode physical acceptance matrix, the unapproved non-Auto product changes, the specialist protocol findings, the workflow permission review, and the broad 167-file diff. This plan prepares the sequence and acceptance criteria; it does not represent completion of those gates.


## Follow-up exact-head and integration review — 2026-12-24

This section supersedes the preceding exact-head CI snapshot where applicable. It records the review state after commit `ea90c50520002bdcda8d205de18d2bc1d4d861cf`.

### Exact-head CI evidence before the comment-only follow-up

- PR #30 was refreshed: open, Draft, unmerged; base `30bd7c798ecf2a3606bc6ff29888da8761e09be5`; prior head `b7d3ee935729421c786e2a571972dfe3c943bec5`.
- Android CI run [51657773037](https://github.com/morteza-taheri/VpnM/actions/runs/51657773037) completed with conclusion **success** on `b7d3ee9`.
- The only job, `build-pro` (job `159679266198`), completed successfully. Successful steps included app unit tests, routing/SoftEther/SSTP unit tests, app and SoftEther instrumentation compilation, Debug APK assembly, signed ARM64 Android 8+ Release APK assembly, and artifact upload.
- The run produced signed ARM64 release artifact `vpnm-pro-arm64-android8-release-apk` (artifact `17798660140`, archive digest `sha256:8afdca5bac31c9ef86cd26b9a6241a1d85465f55cf08e909436ce106f4027b28`). This is an artifact-archive digest, not the extracted APK SHA-256.
- No Auto Mode instrumentation run or commit status was returned for `b7d3ee9`; the dedicated instrumentation workflow did not trigger for the documentation-only head. Therefore its last successful six-test run on the older `bd27d90` candidate is historical evidence only, not exact-head proof.
- The follow-up commit `ea90c50520002bdcda8d205de18d2bc1d4d861cf` corrects a stale SettingsScreen comment that still described the server-list refresh default as 45 seconds while DataUtil's configured default is 120 seconds. It changes no runtime behavior. Android CI must be checked again on this new head; exact-head instrumentation remains outstanding.

### Additional application integration review

The following integration paths were inspected at patch level. This is a targeted review, not a claim that every line of all 167 files has been reviewed.

- `DetailActivity`: manual OpenVPN, SoftEther, and SSTP paths now carry session-owner tokens for connect/disconnect; manual OpenVPN and SSTP disconnects are owner-scoped. The shared `VpnDnsConfig` resolver replaces duplicated DNS selection in manual OpenVPN profile construction.
- `OpenVpnConfigTransform`: domain substitution is narrowed to the host field of a matching `remote` directive rather than replacing an IP string globally. The revised regex preserves trailing remote options. This is safer than broad string replacement; its existing focused unit tests still need to be included in the exact-head CI evidence.
- `StatusScreen` / `StatusServerIdentity`: the status card avoids combining live tracker state with metadata from a different last-selected server; protocol labels are shown only for live tracker states. `StatusViewModel` uses identity-bearing OpenVPN callbacks and rejects byte-count samples that do not match its active identity.
- `ConnectionListViewModel`: the initial Room-backed server-cache read and deleted-server initialization move to IO; the main-thread publication checks that a newer refresh has not already populated the list. This addresses a startup/UI blocking risk but needs device validation on a populated database.
- `App` / `ExcludedAppsSeeder`: default excluded-app database maintenance is moved to the process IO scope; a failed Room read no longer masquerades as an empty table and does not consume the one-shot seed marker.
- `ExcludeAppsManager`: Auto Mode can apply a preloaded exclusion snapshot without synchronous database access. The null-snapshot fallback is fail-closed. The legacy `saveSelectedApps` callback count path should be checked against the self-package filtering rule if that legacy method remains reachable; no user-visible defect is claimed without confirming its call sites.
- `GlobalVpnTracker`: owner-identity and generation are carried into the global live-stack ledger; delayed loss dispatch is routed only to the matching engine and expected owner token. This remains coupled to the specialist OpenVPN/SSTP/SoftEther callback-boundary findings recorded above.

### Confirmed non-Auto-Mode behavior changes remain unresolved

- Server-list capacity default is 500 (previously 300); manual-add and CSV-import stores now each receive a separate 10% quota, leaving 80% for feed rows. This materially changes allocation semantics and requires explicit product approval.
- Server-list refresh timeout default is 120 seconds (previously 45). The SettingsScreen explanatory comment was corrected in `ea90c505`; runtime setting remains a separate product decision.
- Emergency-source Settings removes the per-source enabled switch and adds `Try emergency recovery now`. Fetching now reads `listAll()` instead of `listEnabled()`, so legacy disabled rows are also eligible for bootstrap fetching. This is a real behavior change, not merely UI cleanup. It remains unapproved and must be split/reverted or explicitly approved.
- Server-list route acquisition now passes the selected network-bound fetcher into emergency-source fetching and fails closed if the selected VPN-bound fetcher is unavailable. This is a routing-safety improvement, but it needs tests for PHYSICAL, TUNNEL, and FOREIGN_VPN selection plus Wi-Fi/mobile/VPN transition behavior.
- Server retention ranking and source-merging behavior have also changed; they remain outside the Auto Mode-only approval boundary.

### Workflow permission review

- `.github/workflows/android-ci.yml` currently declares workflow-wide `permissions: contents: write`.
- The ordinary build/test/artifact-upload path does not need repository contents write access. The same workflow also has tag-gated GitHub Release publication, which does require contents write.
- Because permissions are currently workflow-wide and the build and release work share one job, the least-privilege fix should separate release publication into a dedicated job with `contents: write`, while keeping the build job read-only. Do not simply remove write permission without preserving tag release functionality.
- This remains an open security-hardening gate; no workflow permission change was made in this review.

### Current disposition

**NOT READY FOR MERGE.** The prior head's Android CI is green, but the branch has advanced with a comment-only commit and exact-head CI must be refreshed. Exact-head Auto Mode instrumentation is still not demonstrated. Scope/product approvals, specialist protocol fixes or exclusions, least-privilege workflow permissions, the physical acceptance matrix, and the full file-by-file review remain open. PR #30 must stay Draft; `main` remains untouched.


### Instrumentation trigger coverage correction — 2026-12-24

- The Auto Mode instrumentation workflow previously watched core Auto Mode, tracker, and protocol lifecycle paths but did not watch several application integration dependencies reviewed in this continuation.
- Expanded `.github/workflows/auto-mode-instrumentation.yml` path filters to include manual connection ownership/DNS paths, OpenVPN profile/domain transformation, Status UI/ViewModel, settings and persisted DataUtil settings, excluded-app loading/seeding, and server-list acquisition collaborators.
- Workflow change commit: `884c195a96e8830e1baeb98bf934d69b5e81310b`.
- The workflow file itself is already included in its push path filter, so this commit is intended to trigger the Auto Mode instrumentation suite on the exact new head. The run must still be fetched and its XML inspected; no test pass is claimed until then.
- The Android CI workflow runs on branch pushes. Its exact-head run must also be fetched after this workflow update.


### Exact-head Auto Mode instrumentation result — `88c76c5`

- Workflow run [`51660852987`](https://github.com/morteza-taheri/VpnM/actions/runs/51660852987) completed successfully on exact head `88c76c59807e17af4776b0b6285f1e7751c12175`.
- Job `auto-mode-instrumentation` succeeded. Emulator: Android 13 / API 33, Pro flavor.
- Downloaded and inspected the JUnit XML from artifact `17799340567` (25 files; ZIP SHA-256 `c5d14eeacf129fc8c6fd4615884a11c2100c418f924c1ec038faaaf5e9c4eefe`).
- Exact test result: **6 tests, 0 failures, 0 errors, 0 skipped**.
  - `AndroidProbeRouteInspectorInstrumentedTest`: 4 tests — public owner-UID API access, API 33 excluded-route fixture, live app-owned VPN route coverage, and no invented targets without an app-owned VPN.
  - `AutoModeMainLooperDispatchTest`: 2 tests — teardown dispatch ordering and rejected-main-looper-post admission-gate release.
- Important coverage limitation: this run does **not** exercise the complete Auto Mode connect/reconnect/session lifecycle matrix. It proves the six named Android integration cases only. The older six-test run on `bd27d90` is also not broader proof of every merge gate.
- The emulator log contains a benign console startup warning (`Failed to start Emulator console for 5554`); the emulator nevertheless ran all six tests and Gradle reported `BUILD SUCCESSFUL`.
- Compiler warnings were also emitted, including a Kotlin Java-type mismatch at `SplitRoutingSettings.kt:49:23` (nullable `String?` inferred where `String` is expected), an always-left Elvis operator in `ExcludedAppsSeeder.kt:149`, and unnecessary non-null assertions in `SettingsScreen.kt`. These did not fail this run, but the SplitRoutingSettings warning should be checked against the Java API nullability contract before final merge.

### Exact-head Android CI status at this checkpoint

- Android CI run `51660852982` on `88c76c5` remained **in progress** at the last poll. App unit tests and routing/SoftEther/SSTP unit tests had passed; app instrumentation compilation had passed; SoftEther instrumentation compilation had completed and the job had advanced to Pro Release assembly.
- Signed ARM64 Release packaging, artifact upload, and final job conclusion were still pending. No Android CI success is claimed for this head yet.
- PR #30 remains open/Draft/unmerged. The branch remains NOT READY FOR MERGE.


## Exact-current-head CI and artifact inspection — `f72e5157eb130fba6d0670d974549e2f8b032007`

### Android CI

- Run [51664148377](https://github.com/morteza-taheri/VpnM/actions/runs/51664148377) completed successfully on this exact branch head.
- Job `build-pro` (job `159702018525`) completed successfully. App unit tests, routing/SoftEther/SSTP unit tests, app and SoftEther instrumentation APK compilation, Debug packaging, Release assembly, ARM64-compatible signed Release packaging, and artifact uploads all completed successfully.
- Release artifact ID: `17801845057`; archive SHA-256: `675f1edfec12fe729fa7d74654b82f20c2d67685b12969f0ed10a2ab98bf5d2b`.
- Extracted APK: `VpnM-arm64-android8.apk`, 15,901,798 bytes; APK SHA-256: `b7c2095ce6f9847d3055283aacb811e5935fa207199a098934019ba6c3dc8b24`.
- **Release-candidate version gate failed:** `app/build.gradle` at this exact head still declares `versionName "2.4.37"` and `versionCode 171`. The prior physical candidate was also code 171. This artifact therefore does not satisfy the required new-candidate version increment (minimum code 172) and must not be presented as the next installable acceptance candidate. No APK signing-certificate identity was independently extracted in this environment; CI confirms the release-signing build path and upload succeeded, but that is not a substitute for recording the certificate fingerprint.
- The artifact is retained as exact-head CI output only, not approved for physical acceptance or distribution.

### Auto Mode Android instrumentation

- Run [51664148391](https://github.com/morteza-taheri/VpnM/actions/runs/51664148391) completed successfully on the exact same head.
- Job `auto-mode-instrumentation` (job `159700346512`) completed successfully; Android 13 / API 33 emulator, Pro flavor.
- Downloaded artifact `17800208766`; ZIP SHA-256: `bc227447dc0242579f100749d90a8b7a4ff42a4ad0d292a4d19de75c21e3ddf2`.
- Inspected the actual JUnit XML and test log: **6 tests, 0 failures, 0 errors, 0 skipped**.
  - `AndroidProbeRouteInspectorInstrumentedTest`: 4 tests (owner UID public API access, API 33 excluded-route fixture, live app-owned VPN route coverage, and no invented targets without an app-owned VPN).
  - `AutoModeMainLooperDispatchTest`: 2 tests (teardown dispatch ordering and rejected main-looper post admission-gate release).
- Coverage limitation remains: these six tests do not exercise the complete Auto Mode connect/reconnect/session lifecycle matrix, manual Stop paths, network handover/offline recovery, persisted setting restart behavior, protocol ordering/filtering, or live custom DNS on each engine.
- Instrumentation artifact ZIP SHA-256 matches the GitHub artifact metadata. The report's test XML and test log both show all six tests passing.

### Workflow permission finding reconfirmed

- Re-read `.github/workflows/android-ci.yml` from this exact head. It still has workflow-wide `permissions: contents: write`.
- Ordinary build/test/artifact-upload work does not need repository content write permission. Release publication is tag-gated but currently shares the same workflow/job permission context.
- This remains an open least-privilege security gate. The intended remediation is to keep build/test read-only and isolate release publication in a narrowly scoped write-permission job, preserving the release workflow.

### Current decision after exact-head CI

- Exact-head Android CI and the targeted six-test instrumentation suite are now green.
- The release artifact fails the required versionCode increment gate (still 171), so it is not a valid new physical test candidate.
- Full Auto Mode lifecycle/device acceptance, file-by-file disposition of the 167-file PR, non-Auto product behavior approval/splitting, specialist module defect disposition, workflow permission hardening, and physical Redmi Note 10 acceptance remain open.
- **PR #30 remains NOT READY FOR MERGE. Keep it Draft; do not merge or modify `main`.**


## Re-poll and artifact inspection on current head — `968654d6ec2260af1073fc751c382dca3f398845`

### Exact-head workflows completed

- Android CI [run 51667249697](https://github.com/morteza-taheri/VpnM/actions/runs/51667249697): **success**.
- Auto Mode instrumentation [run 51667249642](https://github.com/morteza-taheri/VpnM/actions/runs/51667249642): **success**.
- Both runs are attached to the exact current head `968654d6ec2260af1073fc751c382dca3f398845`.

### Unit-test report artifact inspected

- Artifact ID `17801252577`, archive SHA-256 `dd4c31fddfe951ea7ffbe0b07e83c382a71e553f73ba16ea3004ad9415f574a8`.
- Parsed all 164 JUnit XML files: **1,926 tests, 0 failures, 0 errors, 1 skipped**.
- The single skip is `HtmlParserOracleTest.softetherUdpOnlyNeverBorrowsOpenvpnTcp`, skipped by an assumption because the current remote snapshot had no SE-UDP-only + OVPN-TCP row. It is not a test failure, but the branch combination remains unexercised by that fixture.
- Auto Mode unit-test suites represented in the artifact include controller (168), reconnect (22), lifecycle F28 (34), tunnel liveness probe (20), liveness watchdog (9), quarantine (4), recovery policy (6), network guard (16), teardown dispatch gate (5), attempt ownership ledger (13), session event identity matching (8), and related suites. All reported zero failures/errors.

### Instrumentation artifact re-inspected

- Artifact ID `17801746077`, ZIP SHA-256 `623799cef32460b18dc838a4fca8988d3dee4da1ef1134f71a4b1d770cc3eb90`.
- JUnit XML: **6 tests, 0 failures, 0 errors, 0 skipped**, Android 13/API 33, Pro flavor.
- Same two suites and six test cases previously described. This is targeted integration coverage, not complete physical/lifecycle acceptance.

### Exact-head release artifact re-inspected

- Artifact ID `17802003631`, archive SHA-256 `94c5e0cef5740c4f52d7e4677cef783b6fd9473e2e0ca0ef9a6b60777c552514`.
- Extracted `VpnM-arm64-android8.apk`: 15,901,798 bytes; SHA-256 `3536b700c628955d0dfdee079cd0475ca35575bdceaf377928b23b079ea55ea6`.
- The exact-head build's Gradle version declaration remains `versionName 2.4.37`, `versionCode 171`; the instrumentation build metadata also reports `2.4.37-dev / 171`.
- Therefore the new-candidate version gate remains **failed**. This APK is not approved for installation as the next acceptance candidate. No signing-certificate fingerprint was extracted/recorded.

### Current decision

- Exact current-head CI: green.
- Unit tests: 1,926 total, 0 failures, 0 errors, 1 assumption-based skip.
- Instrumentation: 6/6 pass.
- Release version gate: failed (code 171; required >=172).
- Physical Redmi Note 10 acceptance and all previously listed scope/security/specialist blockers remain open.
- PR #30 remains Draft and unmerged. **Not ready for merge.**


## Physical smoke-test feedback — APK `2.4.38 / versionCode 172`

- User installed the Pro APK built from branch `audit/auto-mode-strict-audit`, source head `e934952a1513fba449f3ce4c7bb128ee286b4493`, on the corrected reference device: **Xiaomi Redmi Note 11, model 2201117TG, 6 GB RAM, Snapdragon 680, Android 13 / API 33**.
- User reported: installation completed and no problem was observed in the initial use.
- Record this as a **successful initial physical smoke test only**. The user has not yet reported results for explicit Stop while Connecting/Connected, unexpected-disconnect recovery, Wi-Fi/mobile handover, offline wait/retry, manual↔Auto ownership, repeated cycles, per-protocol priority/filtering, persisted settings after restart, or live custom DNS.
- This device identification supersedes the earlier incorrect Redmi Note 10 reference in previous audit notes. All remaining physical validation must target Redmi Note 11 model `2201117TG`.
- APK metadata previously extracted from the CI artifact: `2.4.38 / code 172`; extracted APK SHA-256 recorded in the build artifact inspection: `8e3c98cc735e23a8c8b8426bcf51d138954321e3a5d9f46830e81b95a61b16bb`. The user's successful install feedback refers to this candidate.
- **Merge status unchanged:** this smoke test does not close the remaining lifecycle, scope, specialist-module, CI-permission, signing-fingerprint, or review gates. PR #30 remains Draft and unmerged; do not modify `main`.


## Expanded physical acceptance feedback — user report, 2026-12-25

- After the initial install/smoke test, the user explicitly reported completing the follow-up physical checks and observing **no problems**.
- The follow-up checks correspond to the requested scenarios: Stop while Connecting, Disconnect after an established connection, interruption/network change (Wi-Fi/mobile or internet interruption), Auto Mode recovery/retry after unexpected loss, and repeated Connect/Disconnect cycles.
- Record these as **user-reported successful physical checks** on the same APK candidate `2.4.38 / versionCode 172`, source commit `e934952a1513fba449f3ce4c7bb128ee286b4493`, device **Xiaomi Redmi Note 11 / 2201117TG / 6 GB / Snapdragon 680 / Android 13 (API 33)**.
- No device logcat, packet trace, screen recording, exact network transition sequence, or per-protocol result matrix was supplied with this report. Therefore the result is valuable real-device acceptance feedback, but not independently instrumented evidence and does not prove every protocol, every persisted-setting migration, manual↔Auto ownership edge case, or live custom-DNS behavior.
- The earlier physical note describing only an initial smoke test is superseded for the scenarios listed above. Keep the remaining unreported cases open rather than marking the entire physical matrix complete.
- PR #30 remains Draft and unmerged. The source candidate's CI and instrumentation evidence is tied to `e934952a1513fba449f3ce4c7bb128ee286b4493`; the later documentation-only head `86008396594251eb6695baecff0d83dc996708ba` has not been represented as a new code build. Do not merge until scope, specialist-module disposition, workflow permissions, remaining device cases, and explicit user approval are resolved.


## Additional source review — server catalogue, quotas, emergency-source behavior

Reviewed the PR patches and corresponding tests for `ServerListCap.kt`, `ManualImportStore.kt`, `ManualServerStore.kt`, `ServerListUpdates.kt`, `VpnServerRepository.kt`, `EmergencySourceConfigDao.kt`, `SettingsScreen.kt`, `DataUtil.kt`, and the related quota/default/timeout tests.

### Findings that appear internally consistent

- The new cap arithmetic is coherent for supported values: network-feed reservation is `ceil(80% × cap)`; manual form and CSV each receive `floor(10% × cap)` with a minimum UI quota of one. Tests pin the 500 → 400 + 50 + 50 allocation and boundary rounding.
- CSV import now counts unique previously unseen host keys within the incoming batch before admission. This avoids charging duplicate rows multiple times; the write path and counting path now use the same host-key deduplication rule.
- Manual-server duplicate lookup no longer converts a DAO exception into `null` (which was indistinguishable from “not found”). The exception propagates and prevents an unsafe insert; the quota test asserts fail-closed behavior.
- Auto Mode protocol defaults are pinned by tests for the five agreed protocols in the same order on fresh Wi-Fi and Cellular profiles. Explicit saved profiles and explicitly empty profiles are preserved.
- Auto Mode timeout tests pin 10 seconds by default, 5..30 seconds bounds, and clamping of legacy out-of-range values.

### Product-behavior changes still requiring owner disposition

- The 500-server default and 80/10/10 allocation change user-visible storage policy. Unit tests prove implementation consistency, not that this policy was approved for this PR.
- Retention ranking now sorts by health score before protocol breadth, connection history, and recency. This can change which servers survive the configured cap and needs explicit product approval or separation.
- Server-list refresh timeout default changes from 45 to 120 seconds. This changes user-visible waiting behavior and needs separate approval or separation.
- Emergency source configuration now reads `listAll()` rather than `listEnabled()`; the per-source enabled switch is removed from Settings. Existing database rows whose `enabled` value was false can consequently be fetched after upgrade. This is a backward-compatibility/product-policy change, not merely UI cleanup. Either preserve the old enabled state semantics or explicitly approve a migration/behavior change that intentionally activates all configured sources.
- The “Try emergency recovery now” button invokes the ordinary refresh entry point; the emergency source rung remains bootstrap-only when all local stores are empty. Its label may imply a forced emergency fetch when that is not what the implementation does. Rename/reword it to accurately describe a normal refresh with emergency bootstrap fallback, or implement and test a distinct explicit emergency action if that is the intended contract.

### Additional test gaps

- Add upgrade-path tests proving what happens to pre-existing emergency-source rows with `enabled=0` and `enabled=1`; the current new behavior must not be inferred from fresh-install tests alone.
- Add UI/ViewModel tests proving the revised emergency-source controls and button label accurately reflect bootstrap-only behavior.
- Add retention tests where health score conflicts with protocol breadth and successful-connection history, to pin the intended tie-break order and prevent accidental product-policy drift.
- Add server-cap migration tests for an existing installation with a custom cap below/above the new default; confirm no stored user preference is overwritten by the fresh-install default.

### Current scope disposition

These are not all confirmed implementation defects. The quota and timeout mechanics are internally tested, but the associated product decisions remain unapproved in the audit record. The emergency-source enabled-state compatibility issue is a concrete upgrade-risk requiring a decision before merge. Keep PR #30 Draft.


## Specialist-branch comparison against the Auto Mode PR — 2026-12-25

Compared the current contents of the three specialist branches with the corresponding files in PR #30 at head `e0b72ebbcf74a26de406d30187c996a27beb6878`. This is important because the Auto Mode PR contains protocol-module changes that the project policy says should be owned and validated on their specialist branches.

### SoftEther — confirmed not integrated into Auto Mode PR

- Specialist branch `audit/softether-performance-rework`, file `SoftEtherClient/src/main/cpp/softether-core/src/socket/tcp_socket.c`, blob `b7c73c2e3caaf1e614c7f4b5e01eda66e44348ea`: the inspected IPv4/IPv6 literal copy paths use the correct C NUL literal `'\\0'`.
- Auto Mode PR file blob `615a8d969f43207ecbb8a1c66316829cb964af23`: both corresponding assignments still use the incorrect multi-character literal `'\\\\0'`.
- Therefore the specialist-branch correction is **not present** in the Auto Mode PR. Do not claim the SoftEther defect is fixed for the candidate. Keep the fix and its native tests on the specialist branch; either exclude/revert the affected module patch from the Auto Mode PR or formally rebase only after specialist validation and explicit scope approval.

### SSTP — Auto Mode PR has the older, weaker teardown path

- Specialist branch `audit/sstp-module-wiring`, blob `3787394dacd62b2261cc5a138394baa0a76d8c63`, uses a root IO cleanup job and `NonCancellable`, joins orchestration and client workers, and closes terminals before releasing ownership.
- Auto Mode PR blob `ace884f2ef56dc02125aac0cb8789ec5b397b2a1` still uses the older sequential cleanup in the service scope: `observer.close()`, `jobMain.cancel()`, `cancelClients()`, caller cleanup, `closeTerminals()`, then service close/reconnect. An exception in an earlier step can skip later resource closure.
- The specialist branch is a material behavioral divergence, but its current cleanup sequence still deserves injected-exception tests for observer close, manager cancellation, client join, terminal close, and service bridge close. Do not treat either branch as fully validated solely from code shape.

### OpenVPN — identity publication gate remains unresolved

- The Auto Mode PR's `VpnStatus.updateStateString(..., identity)` path still writes process-global last-state fields and notifies shared listeners before the service-level identity ownership check.
- The specialist branch file still has the shared `updateStateString` publication boundary updating global `mLaststate` / `mLaststatemsg` and iterating listeners without an identity argument/gate at that boundary.
- Thus the stale-event pollution concern is not demonstrated as fixed in the specialist branch. The required fix belongs at the shared publication boundary, with A→B replacement / late-A event tests and a positive B event assertion.

### Merge disposition from this comparison

- The three protocol modules are part of the 167-file Auto Mode PR even though specialist branches exist and the project policy calls for module-specific ownership.
- SoftEther's concrete NUL-literal fix is present only on its specialist branch, not in the Auto Mode PR.
- SSTP's specialist branch has a stronger teardown design than the Auto Mode PR, but needs failure-injection proof.
- OpenVPN stale global publication remains unresolved.
- **Do not merge PR #30 in its current form.** The protocol-module file sets should be split out/reverted from the Auto Mode integration, with module fixes and validation completed on their specialist branches. Keep PR #30 Draft.


## Branch integration coordination — 2026-12-25

User explicitly authorized review and merge of:
- `audit/sstp-module-wiring`
- `audit/openvpn-module-wiring`
- `audit/auto-mode-strict-audit`

Authorization is recorded. It does not waive CI, correctness, scope, or dependency gates.

### Dedicated specialist PRs opened

- SSTP: Draft PR #31, `audit/sstp-module-wiring` → `main`, head `85adbef58897cd968311278ee9f9844a62c9537a`. 125 changed files, 621 commits reported by GitHub compare/history. Android CI run `51650079658` failed: 1/1695 tests failed. XML artifact `17794708068` identifies `ManualImportStoreTest.rows with missing or null host identity are skipped without rewriting source`: expected `[valid.example]`, actual `[]`. This is a real test failure and cannot be waived. The fixture currently supplies only `hostName` and `ip` for the supposed valid row, whereas persisted `VPNGateItem` records normally contain the full model shape; determine whether the correct fix is to complete the fixture or harden per-row deserialization, then add regression coverage. SSTP cleanup failure-injection tests remain absent.
- OpenVPN: Draft PR #32, `audit/openvpn-module-wiring` → `main`, head `40f8aa02063b324525d310ffaf9558460cfb9ae3`. 33 changed files, 217 commits reported. Android CI run `51650173510` succeeded on exact head. Not merge-ready: stale global status publication remains unresolved at `VpnStatus.updateStateString`; add A→B replacement/late-A-event isolation tests, refresh the branch against main, then rerun CI.
- Auto Mode: existing Draft PR #30, branch `audit/auto-mode-strict-audit`, head `79fede77ebdef259ec161bd246605a3ae8de3bdf`, 168 changed files. Android CI run `51743845095` was still in progress at the latest poll, at `Verify patched Hev 2.20.0 native build`. Keep Draft. Protocol module changes must be separated/validated on specialist PRs before Auto Mode scope is reduced.

### Merge decision

No merge has been performed. PR #31 and #32 are intentionally Draft; PR #30 remains Draft. The specialist branches are not clean module-only changesets yet; SSTP includes broad app-level changes and a failing unit test, OpenVPN has a known stale-event defect, and Auto Mode includes protocol implementation plus product-policy changes outside its intended scope. All three must be corrected and tested on their exact final heads before sequential integration. Preserve the user's physical acceptance evidence for APK 2.4.38 / code 172, but do not treat it as validation of these distinct branch heads.
