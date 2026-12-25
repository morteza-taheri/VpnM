# SSTP Auto Mode Immediate Teardown — Physical Log Triage

Date: 2026-12-25  
Repository: `morteza-taheri/VpnM`  
Review branch: `audit/auto-mode-strict-audit`  
Reviewed source head: `a280af290ac24aa93d2ba73cf97db0467268ce75`  
Physical device: Xiaomi Redmi Note 11, Android 13 / API 33  
Status: **Physical acceptance failed for Auto Mode + MS-SSTP; root trigger not yet identified.**

## 1. Observed behavior

The supplied device log repeatedly shows this sequence:

1. Auto Mode starts with `MS_SSTP` as its only enabled/prioritized protocol.
2. SSTP service admits an attempt owner.
3. Auto Mode receives `ATTEMPT_CLASS CONNECTED outcome=TUNNEL_UP`.
4. SSTP reports `ROOT_STATE = true`.
5. Auto Mode logs `Tunnel established` and `Connected successfully`.
6. About 0.3–0.8 seconds later, SSTP logs `kill() called, isReconnectionRequested=false`.
7. Auto Mode reports `Tunnel disconnected externally / revoked by system`, classifies the loss as `LOST_EXTERNAL`, and retries or advances to another candidate.

The sequence repeats across several server candidates. One later candidate also produces `java.net.ConnectException` during socket connect. That is a separate dial failure and does not explain the immediate teardown after earlier successful tunnel establishment.

## 2. What the log establishes

- The SSTP stack reaches its tunnel-up publication path; this is not simply a failure to establish TUN.
- Auto Mode receives and publishes a successful attempt verdict before the disconnect.
- The observed teardown is initiated after the successful verdict.
- The log line `kill() called, isReconnectionRequested=false` does not identify the call site or caller.
- `LOST_EXTERNAL` is the Auto Mode classification of the observed loss; it is not proof that Android itself initiated revocation.
- `Failed to acquire lock, returning existing destructionJob` is consistent with a second kill request while cleanup is already active. By itself it does not prove a lock defect.

## 3. Source paths inspected

On the reviewed PR #30 source head:

- `sstpClient/src/main/java/kittoku/osc/control/Controller.kt`
  - The exception handler calls `kill(isReconnectionEnabled)`.
  - `failConnection()` calls `kill(isReconnectionEnabled && wasConnectedInCurrentSession())`.
  - `disconnect()` calls `kill(false)`.
  - The kill log currently records only `isReconnectionRequested`, not the caller/reason, generation, or owner.
- `sstpClient/src/main/java/kittoku/osc/service/SstpVpnService.kt`
  - `onStartCommand(ACTION_VPN_DISCONNECT)` validates `EXTRA_EXPECTED_SESSION_OWNER_TOKEN` and then invokes `stoppingController.disconnect()`.
  - `connectAfterPreviousTeardown()` can call `previousController.kill(false, null)` when replacing a session.
  - `onDestroy()` can call `stoppingController?.kill(false, null)` if there is no active published teardown job.
  - `closeIfCurrent(generation)` is intended to prevent stale generations from stopping a replacement session.
- `app/src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt`
  - Auto Mode SSTP connect dispatch creates a UUID owner token and includes it in the connect intent.
  - Auto Mode SSTP disconnect dispatch includes the expected owner token.
  - The adapter's disconnect path can be entered during teardown/recovery, but the supplied log does not show whether that path dispatched the observed disconnect.
- `app/src/main/java/vn/unlimit/vpngate/automode/TunnelStateWatcher.kt`
  - Loss reports are identity-checked against the connected stack/session. The log does not include enough identity fields to correlate the terminal event to a caller.

## 4. Root-cause status

**Not determined.** The current evidence does not distinguish among:

1. An unexpected owner-matched `ACTION_VPN_DISCONNECT` sent by Auto Mode or another caller.
2. SSTP service destruction/revocation leading to the `onDestroy()` cleanup path.
3. A replacement connect command reaching the SSTP service and retiring the previous controller.
4. An SSTP controller exception or terminal failure that is not present in the supplied excerpt.
5. A stale/duplicate lifecycle event that is not correctly fenced by the current owner/generation.

The timing makes a post-connect lifecycle/ownership race the priority to investigate, but it is not yet a proven diagnosis. Do not change timeout or reconnect settings as a proposed fix.

## 5. Required diagnostic instrumentation

Add structured fields to every controller kill request:

- reason/source: `EXCEPTION_HANDLER`, `PROTOCOL_FAILURE`, `EXPLICIT_DISCONNECT`, `SESSION_REPLACEMENT`, `SERVICE_DESTROYED`;
- controller generation;
- current in-memory and persisted owner token (redact or hash in production logs if necessary);
- whether the controller had reached connected state;
- timestamp and whether an existing destruction job was returned.

At the service boundary, log:

- every `onStartCommand` action and `startId`;
- requested/expected owner token and current persisted owner match result;
- session generation before and after the action;
- `onDestroy()`, `closeIfCurrent()`, and the reason that calls `close()`.

Correlate these events with the Auto Mode attempt key and service owner token. Do not log credentials, passwords, or other secrets.

## 6. Required regression tests

1. **Connected hold test:** after an SSTP owner is admitted and the session publishes CONNECTED, Auto Mode's successful verdict must not itself dispatch a disconnect. Hold the session beyond the observed sub-second window and verify the owner/TUN remain active.
2. **Stale disconnect test:** an `ACTION_VPN_DISCONNECT` carrying an old owner token must not stop or clear the current session.
3. **Replacement fencing test:** a late cleanup from generation A must not close generation B after B is admitted.
4. **Lifecycle test:** service destruction/recreation and explicit Stop must produce distinct, correlated terminal reasons and must not be confused with Auto Mode's success transition.
5. **Failure-path test:** an actual post-connect SSTP terminal failure must still trigger cleanup and the intended recovery behavior.

## 7. Branch and merge boundaries

- Keep SSTP engine cleanup changes and module-specific tests on `audit/sstp-module-wiring`.
- Port only behavior validated against the identity-bearing SSTP session API into the Auto Mode integration branch.
- Do not copy the whole older SSTP service/controller implementation from PR #31 over PR #30.
- Keep PR #30 and PR #31 Draft until the root trigger, exact-head CI, deterministic lifecycle tests, and physical retest are complete.
- Do not merge, cherry-pick into `main`, or modify `main` as part of this investigation.
- Do not produce a new physical APK until the trigger is understood and a reviewed fix is ready. Any later APK must increment `versionCode` and record branch, commit, signing identity, ABI, and SHA-256.

## 8. Current disposition

**FAIL — Auto Mode with MS-SSTP does not remain connected after reporting success in the supplied physical test.**  
The source-level review identifies the relevant kill/disconnect paths but has not yet established which one fired. The next code change should add call-site/owner/generation diagnostics and targeted regression coverage, not speculative behavior changes.
