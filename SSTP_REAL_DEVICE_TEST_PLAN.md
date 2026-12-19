# SSTP Real-Device Interoperability Test Plan

Date: 2026-12-13  
Repository: `morteza-taheri/VpnM`  
Branch: `audit/sstp-module-wiring`  
Scope: live MS-SSTP interoperability and Android device validation only.

## 1. Current qualification status

- Static source audit and protocol/Auto Mode integration changes are implemented on `audit/sstp-module-wiring`.
- CI run `49080140611` passed for commit `5b428704d573c137ba46cdfa8dc39f9761d86db2`; it predates the final SSTP-to-Auto-Mode terminal-failure callback and neutral-attribution changes.
- CI run `49082312526` completed successfully for code commit `f525773950f457be76bfcedbe519241199efcffd`: all 32 workflow steps completed with no failures. The current branch head `45a59596ac754a6e4e7057b7f8dc57ae5ea2831f` adds documentation-only commits after that code commit.
- Unit-test artifact `16662619853`: 1,705 tests, 0 failures, 0 errors, 1 skipped.
- Diagnostic ARM64 Android 8+ Debug APK artifact `16662908805`; extracted APK SHA-256: `5787117d11a4afb02cf6c76cd02bdf09c9786fdc921b1aaa91ea294205c62742`.
- Signed ARM64 Android 8+ Release APK artifact `16663172280`; archive digest: `sha256:6ebf9ec4b9ed702cf2ee049e8f176b878f3e0c8aef9ebf347d2b0a2c024ce6f6`.
- Use the diagnostic Debug APK for the next evidence-gathering device run, not the Release APK.
- CI compiles Android instrumentation tests; it does not execute a live SSTP session on a physical device.
- No live endpoint, credentials, packet capture, or device-run log is included in this repository evidence. Do not mark any live test PASS until its evidence is attached.

## 2. Required test environment

### Android device
Record:
- Manufacturer/model:
- Android version/API level:
- ABI:
- App version / Git commit:
- Build variant and APK SHA-256:
- Network under test (Wi-Fi or mobile; carrier/router details as appropriate):
- Battery optimization state:
- Existing VPN applications/state:

Minimum first device: a physical Android 13 / API 33 device. Follow-up compatibility devices should cover API 24-25, API 26-32 and API 34+ where available. Do not infer compatibility on untested API levels from compilation alone.

### Known-good SSTP endpoint
Use an administrator-controlled or otherwise trusted server with:
- MS-SSTP over TCP (normally 443; record the actual port).
- A valid server certificate whose chain is trusted by Android, and a DNS hostname present in the certificate SAN.
- A supported PPP authentication method and a dedicated test account.
- IPv4 connectivity; dual-stack IPv6 is a separate test.
- Server-side connection/authentication logs and a way to confirm assigned PPP addresses/routes.
- Permission to run repeated connect/disconnect and throughput tests.

Record hostname, port, server software/version, certificate issuer/expiry/SAN (never private key), authentication method, and server-side address allocation. Never put passwords, private keys, MS-CHAP challenge material, or reusable tokens in test reports.

A random public VPNGate entry is not a substitute for a controlled known-good endpoint: server availability, protocol implementation, credentials, certificate and server logs may be unknown.

## 3. Build provenance and installation

Use the artifacts from the final green integration CI run:
- Diagnostic ARM64 Android 8+ Debug APK: artifact `16662908805`.
- Signed ARM64 Android 8+ Release APK: artifact `16663172280`.
- Unit-test reports: artifact `16662619853`.

Actions run: https://github.com/morteza-taheri/VpnM/actions/runs/49082312526

For the first device investigation, install the diagnostic Debug APK and verify its SHA-256 against the value above. The APK file itself was extracted and verified as SHA-256 `5787117d11a4afb02cf6c76cd02bdf09c9786fdc921b1aaa91ea294205c62742`.

Download the ARM64 Android 8+ debug APK for an ARM64 device where applicable. Record the downloaded file's SHA-256 and compare it with the artifact contents/build output; do not rely on the artifact display name alone. Install as a test build, retain the existing production app/data where package/signature rules permit, and do not overwrite the production installation merely to run this audit.

Example host-side commands (replace paths/package only after verifying the actual artifact and installed package):
```bash
sha256sum app-debug.apk
adb devices
adb install -r app-debug.apk
adb shell dumpsys package vn.unlimit.vpngatepro
```

If the package/signing identity prevents safe side-by-side installation, stop and use a dedicated test device or a separately signed test build. Do not uninstall the production app as a workaround.

## 4. Test execution order

For each case, capture UTC start/end time, device/API, app commit, APK SHA-256, server profile identifier (not password), result, app diagnostics and corresponding server log correlation ID.

### A. Baseline and TLS identity
1. Confirm device internet access with VPN disconnected.
2. Connect manually to the known-good hostname and SSTP port with default certificate validation and hostname verification enabled.
3. Confirm the TCP peer, TLS handshake, negotiated TLS protocol/cipher, certificate chain and hostname identity in diagnostics without logging secrets.
4. Confirm the service reaches CONNECTED only after TUN establishment.
5. Disconnect normally; verify foreground notification, service state and TUN are cleared.

Negative TLS cases, on a controlled test endpoint:
- Untrusted certificate must fail.
- Hostname mismatch must fail.
- Expired certificate must fail.
- Valid custom CA must succeed only when explicitly selected and correctly configured.
- Revoked custom-CA directory permission / malformed CA file must fail closed with a useful diagnostic.
Never disable verification to turn a failing test green.

### B. PPP authentication and address negotiation
1. Verify the configured authentication method against server policy.
2. Confirm successful authentication and assigned IPv4 address.
3. Confirm IPCP DNS and routes match the negotiated configuration.
4. Use a deliberately invalid test password once; expect a bounded authentication failure, no CONNECTED state, and complete teardown.
5. If the server supports IPv6CP, repeat with IPv6 enabled and verify a negotiated nonzero interface identifier, IPv6 address/route and IPv6 reachability.
6. If the server rejects IPv6CP, verify IPv4 can still connect when enabled; if IPv4 is disabled too, connection must fail rather than create an empty tunnel.

### C. Data plane and DNS
With the tunnel connected:
- Load at least one HTTPS site and transfer a known test file.
- Verify traffic counters increase in both directions.
- Test DNS resolution and confirm the selected DNS policy is followed.
- Test IPv4 reachability; test IPv6 only when negotiated and enabled.
- Verify no traffic is routed through the tunnel before CONNECTED or after disconnect.
- Where possible, compare device-side and server-side byte counters.

Do not use only a browser page-load as proof of routing. Capture route/DNS state and test explicit IPv4/IPv6 destinations.

### D. Routing policy
1. Full-tunnel mode: verify ordinary application traffic traverses SSTP.
2. Excluded-app mode: verify selected excluded application uses the underlying network while a non-excluded application uses SSTP.
3. Included-app mode (if exposed): verify only selected applications use SSTP.
4. Verify the VpnM app's own management traffic is not accidentally blocked.
5. Verify split CIDR routes and bypass routes against the selected profile.
6. Repeat on API 33+ and at least one API 24-32 device before claiming compatibility across both routing implementations.

Use a controlled IP-echo endpoint or server logs; do not rely solely on Android UI labels.

### E. Entry paths and competing VPN
Test separately:
- Manual DetailScreen connect/disconnect.
- Auto Mode candidate selection, retry, cancellation and disconnect.
- Quick Settings Tile connect/disconnect and reconnect after Wi-Fi/mobile network changes.
- Start SSTP while another VPN is active, then switch back; verify the SSTP transport socket is protected before connect and no unintended routing loop occurs.

Record differences between entry paths. Tile DNS behavior is a known special case: it does not run the app-side DoH resolver itself and currently relies on saved resolved IP/system DNS.

### F. Failure, recovery and stability
- Server unreachable / TCP refused.
- Server accepts TCP but does not complete TLS.
- SSTP fails before TUN establishment: verify Auto Mode receives the tagged current-session failure and advances without consuming the entire per-protocol timeout.
- Verify the unclassified SSTP service error is recorded as neutral/unknown and does not increase server failure strikes or quarantine the endpoint.
- A delayed error from a previous SSTP service generation must not fail the current attempt.
- Diagnostic-log directory/setup errors must not be mistaken for an SSTP connection failure.
- TLS handshake timeout.
- SSTP/PPP negotiation timeout.
- Authentication rejected.
- Network loss during an established session.
- Wi-Fi to mobile and mobile to Wi-Fi handover.
- Screen off/on and app backgrounding.
- Repeated connect/disconnect cycles (minimum 20).
- Continuous traffic soak (minimum 30 minutes initially; target 2 hours before release qualification).

For every failure verify: bounded completion time, meaningful error, no stale CONNECTED state, no leaked TUN/socket, no stale IP/counters, and a subsequent fresh connection can succeed.

## 5. Evidence collection

Start a log capture immediately before each test. For the SSTP startup failure path, use the focused tags first:
```bash
adb logcat -c
adb logcat -v threadtime -s SSLTerminal:E SSTPController:E SstpVpnService:D AutoMode:D > sstp-device-log.txt
```

The diagnostic build records the exact setup phase and exception class in `SSLTerminal`, plus exception class names and stack frames (including causes/suppressed exceptions) in `SSTPController`. Exception messages are deliberately omitted from the new Logcat path. The optional legacy OSC file logger is unchanged and may contain exception messages; review and redact it before sharing.
Stop capture after the test with Ctrl+C. If supported by the app, export its sanitized SSTP diagnostics too.

Useful state snapshots:
```bash
adb shell dumpsys connectivity > connectivity.txt
adb shell dumpsys vpn > vpn.txt
adb shell dumpsys activity services > services.txt
adb shell dumpsys package vn.unlimit.vpngatepro > package.txt
```

Before sharing logs:
- Redact account names, public/private IPs if sensitive, hostnames if sensitive, tokens, passwords, certificate private data and any authentication response.
- Keep timestamps, exception class/message, protocol state transitions, API level and non-secret correlation IDs.
- Do not share a raw bugreport without reviewing it for personal/device identifiers.

Attach only sanitized evidence to the audit branch. Record SHA-256 for each evidence file.

## 6. Pass/fail criteria

A test case is PASS only when its expected behavior is observed on the physical device and supported by device-side evidence; for protocol/data-plane cases, correlate with server-side evidence where available.

Overall live-interoperability PASS requires:
- Valid TLS identity checks pass; all negative certificate tests fail closed.
- PPP authentication and address negotiation succeed with the supported server configuration.
- TUN routes and DNS behave as configured.
- Bidirectional traffic passes and counters advance.
- Disconnect and every tested failure path clean up resources.
- Reconnect and the defined stability run complete without crash, hang, stale session or traffic leak.

A skipped case is NOT TESTED, not PASS. A single successful connect is not sufficient for release qualification.

## 7. Results worksheet

Copy this table into the run report and fill one row per execution.

| ID | Scenario | Device/API | Expected result | Actual result | Evidence / server correlation | Status |
|---|---|---|---|---|---|---|
| TLS-01 | Trusted certificate + matching hostname | | Connect | | | NOT TESTED |
| TLS-02 | Untrusted certificate | | Fail closed | | | NOT TESTED |
| TLS-03 | Hostname mismatch | | Fail closed | | | NOT TESTED |
| TLS-04 | Expired certificate | | Fail closed | | | NOT TESTED |
| PPP-01 | Valid credentials + IPv4 IPCP | | Connect/address | | | NOT TESTED |
| PPP-02 | Invalid credentials | | Authentication failure | | | NOT TESTED |
| IP-01 | IPv4 bidirectional traffic | | Pass | | | NOT TESTED |
| IP-02 | IPv6CP + IPv6 traffic | | Pass when supported | | | NOT TESTED |
| DNS-01 | DNS through configured tunnel policy | | Pass/no leak | | | NOT TESTED |
| ROUTE-01 | Full tunnel | | Pass | | | NOT TESTED |
| ROUTE-02 | Excluded application | | Bypass only selected app | | | NOT TESTED |
| ENTRY-01 | Manual connect/disconnect | | Pass | | | NOT TESTED |
| ENTRY-02 | Auto Mode retry/cancel | | Pass/clean teardown | | | NOT TESTED |
| ENTRY-03 | Quick Settings Tile | | Pass or documented limitation | | | NOT TESTED |
| NET-01 | Wi-Fi/mobile handover | | Recover or bounded reconnect | | | NOT TESTED |
| LIFE-01 | 20 connect/disconnect cycles | | No leak/crash | | | NOT TESTED |
| SOAK-01 | 30-minute traffic soak | | Stable | | | NOT TESTED |

## 8. Information needed to start the live run

The live run cannot be executed from CI alone. The test operator must have:
1. A reachable, known-good MS-SSTP hostname and TCP port.
2. A dedicated test username/password entered locally into the app (do not send credentials in chat or commit them).
3. Server certificate trust details (public CA or test CA certificate) and confirmation that the hostname matches the certificate.
4. Physical Android device connected to ADB, or a way for the operator to install the artifact and return sanitized logs.
5. Confirmation that the endpoint owner authorizes these tests.

Until these are available, all live test rows remain NOT TESTED. Do not change the production VPN engine or merge this audit branch as part of test preparation.


## Latest CI artifacts (2026-12-13)

The latest audit-branch CI source run is `49085730959` (source commit `930428199a36c8f062ddc864cc2f4bd545e96225`), and it completed successfully. The ARM64 Android 8+ Debug APK is artifact `16664492518` (extracted APK SHA-256: `8d113a2c758ac8a65449ee21fac455de3f42cf68fa9782eb2f066d1036de0f77`). The signed ARM64 Android 8+ Release APK is artifact `16664792252` (extracted APK SHA-256: `213b30b39d23a7441f0fb48211d8943d4edf31bd0352cec9b413fb1f96194d9d`). The source CI report contains 1,705 JVM tests with zero failures and zero errors (one skipped).

These CI artifacts verify compilation and automated tests only. They do not change the device-test status in the worksheet: all live TLS/SSTP/PPP/data-plane scenarios remain **NOT TESTED** until run on a physical Android device against an authorized MS-SSTP endpoint.


## Final branch-head CI update (2026-12-13)

- Documentation branch head `c68179076fb72529ceb2ba12d06f2280010bf97c` passed Android CI run `49088799951`.
- Unit and dedicated SSTP/split-routing/SoftEther tests passed, and Debug/Release APK build steps completed successfully.
- All physical-device test rows in the worksheet remain **NOT TESTED**. CI success must not be substituted for TLS/SSTP/PPP negotiation or real data-plane evidence.


## Final branch-head CI confirmation (2026-12-13, verified)

- Exact branch-head commit tested: `8a10c1936e8d67fc161a8af5e886629a557d936d`.
- Android CI run `49091368633` completed with conclusion **SUCCESS** for this exact commit.
- The Pro Debug unit-test task and dedicated routing-core, SSTP and SoftEther unit-test tasks completed successfully. Android instrumentation APK compilation and Debug/Release APK build and upload steps also completed successfully.
- CI artifacts: Debug ARM64 Android 8+ `16667521467`; signed Release ARM64 Android 8+ `16667636464`; unit-test reports `16666573813`.
- GitHub's listed digests are ZIP archive digests, not extracted APK SHA-256 values; do not present them as APK hashes.
- This result supersedes the earlier pending documentation-run status. It is build/test evidence only; all physical-device TLS/SSTP/PPP/data-plane worksheet rows remain **NOT TESTED**.


## Final documentation-head CI confirmation (2026-12-13, verified)

- Exact documentation branch-head commit: `2830aabfbc88b23ee4b8833a662ebe3a4ca1f536`.
- Android CI run `49094426292` (run #1841) completed with conclusion **SUCCESS** for this exact commit.
- Unit tests, dedicated split-routing/SSTP/SoftEther tests, Android instrumentation-test compilation, Debug/Release APK builds, and artifact uploads all completed successfully.
- Artifacts: ARM64 Android 8+ Debug APK `16668287407`; signed ARM64 Android 8+ Release APK `16668272984`; unit-test reports `16668043096`; general Pro Debug APK `16667878595`.
- GitHub artifact digests identify ZIP archives, not extracted APK SHA-256 values.
- This is a documentation-only commit after the previously tested source commit; the preceding source commit `8a10c1936e8d67fc161a8af5e886629a557d936d` also passed CI run `49091368633`. Physical-device TLS/SSTP/PPP/data-plane tests remain **NOT TESTED** and are the remaining validation gate.


## Superseding final CI and device-test handoff (2026-12-13)

The historical build IDs and status notes in the opening sections above describe earlier checkpoints. For the current branch head, use this verified record:

- Current source/documentation branch head before this note: `1fe66fd7e5766ee55f3c31809a354ba4bea735e7`.
- Android CI run `49096975820` completed with conclusion **SUCCESS** for that exact commit. The build-pro job, unit tests, dedicated split-routing/SSTP/SoftEther tests, instrumentation-test compilation, and APK build/upload steps passed.
- Current artifacts: Pro Debug APK `16669725257`; ARM64 Android 8+ Debug APK `16669595533`; signed ARM64 Android 8+ Release APK `16669625670`; unit-test reports `16668849670`; SoftEther instrumentation APKs `16668429504`.
- GitHub artifact digests are ZIP archive digests; obtain the APK from the artifact and calculate its extracted file SHA-256 locally before recording it in the device worksheet.
- Use the current ARM64 Android 8+ Debug artifact for the first diagnostic device run when the device ABI is arm64-v8a. Confirm package/signature behavior before installation; do not uninstall or overwrite the production app to work around a signature conflict.
- Live device qualification is still **NOT TESTED**. The remaining gate is a physical Android device plus an authorized, known-good MS-SSTP endpoint and dedicated test credentials entered only on-device. Do not send credentials, private keys, or authentication response material in chat.

The next operator action is to complete Sections 2–5 of this plan on the device, attach sanitized logs and server-side correlation evidence, and update the results worksheet. No production-engine switch or merge is authorized by this test handoff.


## VPN Gate public SSTP test-source handoff (2026-12-16)

The test operator has confirmed that public VPN Gate relay servers are acceptable test endpoints and that no private server credentials or confidential endpoint data are involved. Physical-device testing is unavailable until the morning of 2026-12-17; do not mark any device test as executed while the device is unavailable. Continue source review and CI work independently.

### Approved public discovery sources

- Primary server directory: https://www.vpngate.net/en/
- Secondary public API supplied by the operator: http://www.vpngate.net/api/iphone/
- Protocol guide: https://www.vpngate.net/en/howto.aspx

The VPN Gate directory explicitly lists MS-SSTP as a supported protocol for Windows clients and exposes an MS-SSTP / SSTP Hostname entry for individual relays. Use the live directory as the authoritative discovery source for SSTP endpoints. Select only rows that visibly expose an SSTP Hostname entry. Capture the hostname exactly as displayed and the port only when explicitly supplied. If a row does not provide an unambiguous endpoint/port, do not infer a nonstandard port; verify the endpoint using the site's own connection guide before testing.

The /api/iphone/ CSV/API response includes common relay metadata and an OpenVPN_ConfigData_Base64 field. It is useful for supplemental server metadata/health and OpenVPN configuration, but it does not expose the SSTP hostname/port field from the website table. Do not derive an SSTP endpoint from an OpenVPN profile, OpenVPN port, or API IP alone. Correlate a candidate with the live website row before using it for SSTP.

### Public account and privacy boundaries

VPN Gate's public guide states the shared public test username/password as vpn / vpn. Re-check the live guide at test time; use only the public credentials currently documented there. Enter credentials locally into the test app. Do not place passwords, private keys, TLS secrets, or authentication response material in chat, issue comments, commits, or uploaded logs.

These are volunteer-operated public relays, not controlled test infrastructure. Their availability, configuration, certificate chain, operator policy, and logging behavior can change without notice. Use only benign connectivity/protocol checks, avoid sensitive traffic, and record the relay hostname, displayed port, country, observation timestamp, and the exact source row used. Treat public-relay TLS identity/certificate behavior as an observation: do not weaken certificate validation or turn a certificate mismatch into a pass. Where a selected public relay has a certificate/hostname mismatch, record the result and select another properly identified relay for the positive TLS test.

### Candidate selection procedure for the next physical run

1. Open the live VPN Gate server directory immediately before testing; do not rely on a stale server list or cached hostname.
2. Filter/inspect rows for the explicit MS-SSTP entry. Prefer a relay with a currently displayed SSTP hostname, explicit port where applicable, recent uptime, low ping, and modest session load. These are selection heuristics, not proof of reachability.
3. Record at least three candidates, with one primary and two fallbacks. Keep the endpoint host and port paired exactly as published.
4. Cross-check general IP, country, uptime, ping, sessions and other available metadata against the API only when a reliable hostname/IP match exists. The API is supplemental and is not the SSTP endpoint authority.
5. Before entering credentials, perform a bounded TCP reachability check to the published SSTP endpoint. A successful TCP connect is not proof of TLS, SSTP, PPP, or data-plane success.
6. Run the positive connection test and then the applicable negative/failure and cleanup tests from the worksheet. If a relay disappears or becomes unavailable, mark that attempt BLOCKED/NOT TESTED as appropriate and move to a fallback; do not classify a server outage as an SSTP client defect without corroborating evidence.
7. Record source observation time and re-check the endpoint immediately before each new test session because public relays are dynamic.

### Current execution status

- Public source preference: RECORDED.
- Public SSTP endpoint retrieval for the next run: PENDING until test time; no endpoint is frozen into this plan.
- Physical Android SSTP interoperability tests: NOT TESTED pending device availability on 2026-12-17.
- CI success remains build/automated-test evidence only and must not be represented as a live VPN Gate connection result.


---

## 9. Superseding device package and live VPN Gate candidates — 2026-12-19

Use the current branch-head handoff document for the latest CI provenance:
https://github.com/morteza-taheri/VpnM/blob/audit/sstp-module-wiring/SSTP_CI_2026-12-17_DEVICE_HANDOFF.md

Current verified CI run: [50061289346](https://github.com/morteza-taheri/VpnM/actions/runs/50061289346), run #2875, SUCCESS. This is a documentation-only branch-head commit over the app/test code at `453f71892699446f9612ed142ceed62a755ac990`. The ARM64 Android 8+ Debug artifact is `17121705727`; download it here:
https://github.com/morteza-taheri/VpnM/actions/runs/50061289346/artifacts/17121705727

The artifact is verified unexpired (GitHub expiry 2027-03-17). GitHub ZIP SHA-256:
`20b9ee16ca439a87878b3f8bac37ff407a176f9009108a5a8cc91c886b285771`
This is the ZIP digest, not the extracted APK hash. Extract the APK and calculate its own SHA-256 locally before installation. Do not use the older artifact IDs in the historical sections above when this current artifact is available.

### Live public VPN Gate SSTP candidates observed 2026-12-19

The official VPN Gate directory was rechecked on 2026-12-19. The following rows explicitly displayed an MS-SSTP link and an SSTP Hostname. These are candidates only; re-open the directory immediately before each attempt and verify the exact row still exists:

- Primary candidate — Korea Republic: `vpn436881174.opengw.net:995` (28 sessions; displayed ping 30 ms).
- Fallback 1 — Korea Republic: `vpn672943141.opengw.net:1745` (34 sessions; displayed ping 28 ms).
- Fallback 2 — Korea Republic: `vpn470331891.opengw.net:1848` (9 sessions; displayed ping 33 ms).

Official sources:
- Live server directory: https://www.vpngate.net/en/
- Official SSTP instructions: https://www.vpngate.net/en/howto_sstp.aspx

The official guide currently specifies the public username/password as `vpn` / `vpn`, and requires the exact SSTP hostname from the server list; append `:port` when the published port is not 443. Recheck this guide at test time. Do not substitute an IP address or infer an SSTP endpoint from OpenVPN data.

These are volunteer-operated relays. Their status, endpoint, certificate and availability may change at any time. Keep TLS certificate-chain and hostname validation enabled. A certificate mismatch is a failed identity check, not a reason to bypass validation. If the primary endpoint is unavailable or fails before a protocol stage can be evaluated, record the exact stage and try a fallback. Do not attribute a relay outage to the client without corroborating evidence.

### Operator quick-start

1. Download and extract the current ARM64 Android 8+ Debug artifact linked above.
2. Calculate the extracted APK hash in PowerShell:
   `certutil -hashfile VpnM-arm64-android8.apk SHA256`
3. Connect the Xiaomi Redmi Note 10 (Android 13 / API 33, arm64-v8a) by USB and run:
   `adb devices`
   `adb shell dumpsys package vn.unlimit.vpngatepro`
4. Attempt update installation only:
   `adb install -r VpnM-arm64-android8.apk`
   If signature mismatch or update incompatibility occurs, STOP. Do not uninstall the production app or clear its data.
5. Capture focused logs before testing:
   `adb logcat -c`
   `adb logcat -v threadtime -s SSLTerminal:E SSTPController:E SstpVpnService:D AutoMode:D > sstp-device-log.txt`
6. Connect manually to the primary published SSTP hostname/port. Verify TLS identity, PPP authentication, IPv4 IPCP, DNS/routes and bidirectional traffic. TCP reachability alone is not a successful SSTP test.
7. Disconnect and verify TUN/routes/service cleanup. Repeat with fallback relays if needed.
8. Continue with negative TLS/auth cases on a controlled endpoint where available, network handover, Auto Mode, Quick Settings, at least 20 connect/disconnect cycles and a 30-minute traffic soak.
9. Stop log capture with Ctrl+C. Redact credentials, authentication material, tokens and sensitive identifiers before sharing logs.

Record each scenario in the worksheet above as PASS, FAIL, BLOCKED or NOT TESTED. A scenario not actually executed is NOT TESTED. A public-relay outage is BLOCKED for that endpoint, not automatically a client FAIL. No production-engine change or merge to `main` is authorized by this test plan.
