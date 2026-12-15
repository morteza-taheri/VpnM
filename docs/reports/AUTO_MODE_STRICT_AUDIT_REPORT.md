# Auto Mode Strict Audit Report

- Repository: `morteza-taheri/VpnM`
- Audit branch: `audit/auto-mode-strict-audit`
- Baseline: `edae9b9472c39d46c07a843f656eb69a1072def8` (`main`, 2026-12-11)
- Status: IN PROGRESS — static source review; no runtime/device acceptance claimed.
- Production branch: untouched.

## Scope

Review the Auto Mode state machine, Android connection adapter, candidate/protocol eligibility, retry/recovery, network-loss handling, tunnel liveness, server quarantine, ranking, history, lifecycle/concurrency, UI/ViewModel wiring, and automated tests.

## Initial findings

### AM-001 — OpenVPN profile construction failures are swallowed
- Severity: HIGH
- File: `app/src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt`
- Area: `connectOpenVpn()`, profile parsing/configuration/start sequence.
- Evidence: the method catches `Exception`, logs `OpenVPN profile build failed`, and returns normally. The controller therefore cannot distinguish a failed launch from a launch that is pending a tunnel callback. The attempt can consume its full timeout and be misclassified as a server timeout.
- Required remediation: preserve diagnostic logging but propagate the failure to the controller (or report a dedicated terminal attempt outcome); never silently treat a local profile/launch error as a remote server timeout.
- Required tests: malformed profile, profile conversion failure, and launch exception must terminate promptly, trigger correct teardown policy, and must not be recorded as a server timeout/wedge.

### AM-002 — Missing/invalid candidate payload silently returns
- Severity: HIGH
- File: `app/src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt`
- Area: `connect()`.
- Evidence: `candidate.payload as? VPNGateConnection ?: return` occurs before the service is started and before a terminal failure is reported. A malformed candidate can leave the global tracker in CONNECTING while the controller waits for an event that cannot arrive.
- Required remediation: fail explicitly with a typed local-data/invalid-candidate failure; do not silently return.
- Required tests: null and wrong-type payloads must fail promptly and must not leave the global tracker in CONNECTING.

### AM-003 — SoftEther missing IP silently returns
- Severity: MEDIUM
- File: `app/src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt`
- Area: `connectSoftEther()`.
- Evidence: when domain-based dialing is disabled, `conn.ip ?: return` exits without dispatching a connection or reporting a local eligibility failure.
- Required remediation: validate the selected dial address before publishing/starting an attempt, or propagate an explicit local-data failure.
- Required tests: missing IP with IP dialing selected must not wait for the per-attempt tunnel timeout or penalize the server as unreachable.

## Strict acceptance criteria

1. Every attempt has one terminal outcome: connected, endpoint/native failure, timeout, local configuration/data failure, permission refusal, cancellation, network loss, or native-slot refusal.
2. Local failures and physical-network failures never increment server failure/quarantine/wedge penalties.
3. No attempt can remain indefinitely in CONNECTING; all waits and teardown waits are bounded and cancellation-safe.
4. Stop/disconnect must win every race against retry/recovery/skip and must never resurrect a tunnel.
5. A manual/third-party VPN must not be torn down by Auto Mode.
6. A server is eligible only when the selected protocol has all required capabilities and local artifacts (notably cached OpenVPN profile bytes).
7. Protocol priority is preserved exactly as configured; unsupported or non-automatable protocols are skipped explicitly.
8. Reachability evidence is protocol/transport-specific and must not infer one protocol's health from another.
9. Tests must cover adverse interleavings, duplicate callbacks, cancellation, timeouts, network handover, process/service lifecycle, and malformed data—not only happy paths.
10. CI results and physical-device acceptance are reported separately. JVM tests do not prove Android service, VPN routing, or real-server behavior.

## Validation status

- Branch creation: complete.
- Static review: in progress.
- Code changes: not yet made.
- Automated tests: not yet run on this branch.
- Physical device tests: not run.
- No claim of production readiness or merge approval.
