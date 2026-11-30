# CSV Import / Export and Emergency Source Audit

**Branch:** `audit/fix-csv-import-export-emergency-source`  
**Scope:** Android CSV import, single-server CSV export, root `Servers.csv`, and its publisher/test tooling.

## Executive summary

The repository uses two deliberately separate CSV dialects:

1. The original VPN Gate API CSV (15 columns), parsed by `VpnGateApiParser`.
2. VpnM's extended emergency CSV (29 columns, `schema_version=1.0`), parsed by `EmergencyCsvParser`.

The manual importer detects the dialect and delegates to the owning parser. The long-press server action exports one server using the extended 29-column format, so the protocol-specific port fields are retained.

## Published emergency asset

The root `Servers.csv` was inspected as an RFC-4180 CSV asset.

| Check | Result |
|---|---:|
| File size | 897,912 bytes |
| Header columns | 29 |
| Data rows | 187 |
| Data-row width mismatches | 0 |
| Unsupported schema versions | 0 |
| Invalid numeric / port / boolean tokens | 0 |
| UTF-8 BOM / CR line endings | None |
| Rows with an empty OpenVPN profile payload | 123 |

All 187 rows use schema version `1.0`. The 123 empty OpenVPN profile fields are not malformed CSV rows: the publisher's size-budget routine first retains server/protocol facts without profiles, then restores embedded OpenVPN profiles in ranked order while staying within the configured output budget. The app must therefore not infer that a server has a usable OpenVPN profile merely because an OpenVPN port or capability is present.

A separate, important distinction is preserved in the data: many rows declare `SE_UDP_Supported=true` while `SE_UDP_Port=0`. Capability and a published endpoint port are different facts; a zero port must not be fabricated or treated as a usable explicit endpoint.

## Publisher review

`emergency_csv_publisher.py` writes the root `Servers.csv` and the Android resource
`app/src/main/res/values/emergency_defaults.xml`. The resource points to the matching raw GitHub URL:

`https://raw.githubusercontent.com/morteza-taheri/VpnM/main/Servers.csv`

The publisher:
- loads the previously published source and fresh VPN Gate API / HTML observations;
- validates rows and rejects non-public IPv4 destinations before TCP health checks;
- merges by server identity and normalizes SSTP host/port and OpenVPN config/port disagreements;
- prunes to the configured server cap and fits the output byte budget without inventing port values;
- writes UTF-8 without BOM and LF endings, validates the generated file, writes the URL resource, and stages only the explicitly named output paths for Git.

No publisher logic change was justified by the current source review. A regression test was added to ensure the checked-in `Servers.csv` continues to match the publisher's 29-column schema, remain within the app's 1 MiB manual-import cap, and parse without rejected rows.

## Android import review and fixes

- The importer recognizes the app's extended CSV and the standard VPN Gate API CSV; it does not duplicate either parser's field mapping.
- The app format is header-driven and fails closed for unsupported schema versions.
- The import path retains the 1 MiB byte cap and 2,000-row cap.
- The document-picker path previously mapped a missing content stream and read failures to the same “larger than 1 MiB” message. It now distinguishes a confirmed size-limit violation from provider/IO failures.
- File bytes are now decoded with a strict UTF-8 decoder. Invalid byte sequences are reported as an import failure instead of being silently replaced before parsing.
- The capped reader now returns `null` only for an actual size-limit violation; IO exceptions propagate to the caller for accurate reporting.

## Single-server export review and fixes

The server list's long-press action opens `CopySheet`. Its file and clipboard export actions share `ServerActions.toCsv`, which emits exactly one header and one server row in the extended 29-column format. Text values are RFC-4180 quoted, embedded OpenVPN config is Base64 encoded, and SoftEther TCP/UDP, OpenVPN TCP/UDP, L2TP and SSTP fields remain separate.

The file path uses Android's Storage Access Framework `CreateDocument` contract and does not require broad storage permission.

Two improvements were made:
- The action sheet now groups server identity, copy actions, export actions and the destructive delete action into a clearer, scrollable Material 3 layout.
- Pending CSV content is written to a temporary cache file and its path is retained with saved instance state while the system document picker is open. This avoids losing a potentially large CSV when Android recreates the Activity and avoids placing the CSV payload itself in the saved-state Bundle. The temporary file is deleted after completion or cancellation.

Regression tests were added for independent protocol ports/support flags and for quoted multi-line text containing commas and quotes.

## Scope clarification

The existing CSV export exposed by this UI is a **single-server export** from the server-list long-press sheet. No bulk export of the entire local server database was found in the reviewed app flow; the Settings CSV feature is an importer.

## Verification status

- Static source review and the published asset's structure checks: completed.
- Android GitHub Actions build/unit-test pipeline: triggered for this branch; final result is pending at the time this report was written.
- The Python publisher regression test is committed but has not yet been executed in this environment.
- No device installation or on-device picker/rotation test has been performed in this audit.
