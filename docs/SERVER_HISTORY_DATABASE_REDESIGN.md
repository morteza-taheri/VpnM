# Server History Database Redesign

**Status:** Approved for implementation  
**Approved:** 2026-12-09  
**Target branch:** `feature/wifi-ssid-aware-server-ranking`

## Decision

The server-performance history is to be moved out of the application's primary Room database into a dedicated database. The purpose is to simplify the history schema lifecycle, isolate ranking/diagnostic writes from essential application data, and make Auto Mode history access easier to optimize.

This is an approved implementation decision, not a statement that the redesign is already complete.

## Data ownership and safety boundary

### Primary application database — preserve

The existing primary database remains responsible for durable application data, including:

- the VPN Gate server list and its retention metadata;
- user-added/manual servers;
- excluded applications;
- emergency source configuration;
- any other settings or records currently owned by the primary database.

The primary database must **not** be deleted, destructively recreated, or reset as part of this work. Existing user-managed data must survive the upgrade.

### Dedicated history database — replace

Create a separate Room database (planned filename: `vpn_server_history.db`) for server history and Auto Mode ranking evidence. The first schema is version 1 and starts empty. Existing history rows are intentionally not migrated: the user has explicitly accepted losing historical performance records so the new design can start cleanly.

The history database may use a destructive schema fallback for future incompatible history-schema changes, because its contents are rebuildable. Such fallback must be configured **only** on this dedicated database, never on the primary application database.

## Required information and behaviour

The new history model must preserve the information needed by current ranking and diagnostics:

- server identity;
- protocol-specific outcomes;
- separate Wi-Fi, cellular/mobile-data, and unknown-network evidence;
- SSID-specific Wi-Fi evidence only while the user has opted in and the required Android permission is available;
- qualified successful sessions backed by real traffic, not merely a completed handshake;
- attributable failures, timeouts, durations and useful diagnostic context;
- traffic totals, measured duration, average/peak throughput and recent throughput samples where consumed by the app.

A missing history row means **unknown**, not failed. A server-list refresh must not erase history for a server that temporarily disappears from a source.

## Privacy requirements

- SSID collection remains opt-in.
- When the user opts out, all previously stored SSID values in the history database must be cleared.
- A write already in flight must re-check the opt-in state immediately before persistence and must not restore a stale SSID after opt-out.
- Cellular and unknown-network records must never contain an SSID.
- If permission is revoked, SSID recording must be disabled and stored SSID values cleared.

## Bounded storage and performance

The implementation must avoid unbounded event/sample growth. Keep ranking evidence in compact aggregate records; retain only a bounded diagnostic event window and bounded recent throughput samples. Pruning diagnostic rows must not erase or weaken aggregate ranking evidence.

Choose explicit, tested retention limits after auditing every DAO consumer. Index the actual ranking filters and ordering keys. Auto Mode's hot ranking path should use narrow projections and bounded/aggregate reads rather than scanning the diagnostic event log.

## Upgrade and schema lifecycle

- Bump the primary database schema version and add a narrowly scoped migration that drops only the old history tables and their history-only indexes.
- Preserve all non-history tables and their rows through that migration.
- Remove history entities and the history DAO declaration from the primary database.
- Build the dedicated history database independently at version 1.
- Do not migrate old history data.
- Keep the existing history-facing interfaces/call sites stable where practical; update them only where the redesigned schema requires it.
- Add migration tests proving primary server records, manual servers, excluded apps and emergency-source configuration survive while the legacy history tables are removed.
- Add fresh-schema, ranking, retention, SSID opt-out and database-isolation tests.

## Acceptance criteria

1. Upgrading an existing installation preserves all essential primary-database data.
2. The old history tables are removed from the primary database without a destructive reset of that database.
3. A fresh dedicated history database is created and current Auto Mode recording/ranking uses it.
4. Historical performance rows are not copied into the new database.
5. SSID opt-out and permission-revocation cleanup apply to the dedicated history database.
6. Event and throughput retention is bounded, while aggregate ranking evidence remains correct.
7. Automated tests and CI pass. Physical-device validation is reported separately and is not implied by CI success.

## Implementation tracking

### Phase 1 — database isolation and bounded evidence (in progress)

Implemented on `feature/wifi-ssid-aware-server-ranking`:

- The primary Room database is version 18 and no longer declares history entities or a history DAO.
- Migration 17 → 18 drops only the four legacy history tables. The server-list, manual-server, excluded-app and emergency-source tables are not dropped or recreated.
- A dedicated `ServerHistoryDatabase` is created as `vpn_server_history.db`, schema version 1. Legacy history rows are intentionally not copied.
- Destructive migration fallback is configured only on the dedicated history database.
- Auto Mode and the server-list retention code receive the history DAO from the dedicated database.
- Server-list writes remain authoritative in the primary database. History refresh markers are written afterward in their own transaction; a history failure is contained and cannot turn a successful server-list update into a reported storage failure.
- Wi-Fi SSID ranking evidence is stored in a compact `server_history_wifi_ssid` aggregate, not derived from the diagnostic event log.
- SSID retention is capped at ten recently observed SSIDs per server. Diagnostic non-throughput events are capped at thirty per server. Throughput windows are capped at five per server/protocol/network combination. The aggregate performance and SSID evidence remains available after event pruning.
- SSID opt-out clears both event snapshots and compact SSID aggregates. The write path still rechecks consent before persistence.

Regression coverage added/updated:

- Primary database 17 → 18 migration DDL and entity ownership.
- Dedicated history database version/entity definition.
- SSID aggregate success/failure updates and opt-out cleanup.
- Bounded diagnostic event retention.

**Verification:** GitHub Actions is triggered by the current branch commits. Record the final run URL, result and any follow-up fixes here after the run completes. Physical-device upgrade and network-transition validation remain outstanding.

### Remaining work

- Review CI/KSP Room schema validation and fix any generated-query or migration mismatch.
- Add/verify an integration-level migration test with representative primary rows if the current test infrastructure supports it.
- Inspect all history consumers after the split and validate ranking/retention behaviour on a physical device.
- Do not merge the pull request without explicit user approval.
