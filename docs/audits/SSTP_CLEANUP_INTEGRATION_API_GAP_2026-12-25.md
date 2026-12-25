# SSTP cleanup integration API gap

Date: 2026-12-25

## Finding

The SSTP cleanup runner on `audit/sstp-module-wiring` cannot be copied into the SSTP files currently carried by `audit/auto-mode-strict-audit` as a standalone patch. The two branches have materially different SSTP module API generations.

Verified source differences:

| API | Auto Mode branch | SSTP specialist branch |
|---|---|---|
| `Controller.kill` job scope | `bridge.service.scope.launch(start = LAZY)` | independent `CoroutineScope(Dispatchers.IO).launch(start = LAZY)` with `NonCancellable` cleanup |
| PPP/config client join | `ConfigClient.cancel()` only | `ConfigClient.joinAndCleanup()` |
| TLS terminal close | `SSLTerminal.close()` | `SSLTerminal.closeAndJoin()` |
| session secrets | no `SharedBridge.clearSessionSecrets()` | zeroes nonce/HAK and clears auth/hash state |
| service API | identity-bearing `SessionStateListener`, owner/generation guards, teardown-failure state | network bootstrap/recovery and newer socket/terminal cleanup, but no matching identity-bearing listener API |

Concrete blob observations:
- `ConfigClient.kt`: Auto Mode branch has no `joinAndCleanup`; SSTP branch adds it, joins the negotiation worker, drains/zeroes queued frames, and clears outstanding request bytes.
- `SSLTerminal.kt`: Auto Mode branch has no `closeAndJoin`; SSTP branch adds it and its close/join lifecycle.
- `SharedBridge.kt`: SSTP branch adds `clearSessionSecrets()`; Auto Mode branch does not.
- `Controller.kt`: Auto Mode branch cleanup remains in the service's cancellable scope and performs sequential cancel/close; SSTP branch uses an independent IO cleanup job, `NonCancellable`, independently attempted cleanup steps, joins workers, and fails closed before reconnect/bridge close.
- `SstpVpnService.kt`: Auto Mode branch has `SessionEventListener` identity API and owner/teardown fencing; SSTP branch has network bootstrap/recovery and traffic/config features not present in the Auto Mode branch. Neither complete file can safely replace the other.

## Safe integration approach

1. Keep the identity-bearing `SstpVpnService` and Auto Mode watcher integration as the API baseline.
2. Port the cleanup prerequisites from the SSTP branch in dependency order: client worker join APIs, incoming/outgoing manager join semantics, TLS terminal close-and-join, shared-secret zeroization, and only then the independent `NonCancellable` cleanup runner.
3. Preserve the Auto Mode branch's session owner, generation, listener replay, and teardown-failure fencing while doing this.
4. Add integration tests proving that service-scope cancellation cannot interrupt cleanup; every cleanup step is attempted after earlier failure; no reconnect or bridge close occurs after an unconfirmed teardown; and an old generation cannot affect a replacement.
5. Do not merge PR #31's whole SSTP service/controller files into PR #30 with last-writer-wins resolution.

## Status

PR #31's cleanup runner and failure-injection tests pass its own exact-head CI, but this does not validate the runner against PR #30's newer identity-aware service API. The cleanup prerequisites have not yet been ported into PR #30. This is a hard integration blocker; PRs remain Draft and no merge is performed.
