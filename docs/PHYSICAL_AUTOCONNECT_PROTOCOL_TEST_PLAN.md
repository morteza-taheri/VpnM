# Physical VPN Protocol Test Plan — Auto Connect Required

**Status:** Test procedure / not a test result  
**Repository:** `morteza-taheri/VpnM`  
**Required test branch:** `audit/openvpn-native-reproducible-build`  
**Baseline commit:** `e3dc5876ede48b04a10c6f0c7ceca7d0fc15a94e`

## 1. Purpose

Validate real VPN connectivity on a physical Android device by using the application's own **Auto Connect** workflow and its locally stored server database.

The current network may block many VPNGate servers. The goal is therefore to let Auto Connect try distinct stored servers and find one that is reachable on this network—not to require every VPNGate server to work.

**Manual server selection, manually imported profiles, shell-launched OpenVPN sessions, or a server chosen in advance are not substitutes for this test.** The app's actual Auto Connect path must select and attempt the servers.

## 2. Critical rule: select the protocol in Auto Connect settings before every protocol test

This rule is mandatory and applies to **every protocol**, not only OpenVPN UDP.

Before testing a protocol, open the app's settings page that controls the protocols used by Auto Connect and their priority/order. Explicitly select/enable the protocol being tested and configure its priority there.

Examples:

- To test **OpenVPN UDP**, select/enable **OpenVPN UDP** in Auto Connect's protocol selection and priority settings. For an isolated UDP result, disable other protocols for that test run, including OpenVPN TCP, if the UI permits it.
- To test **OpenVPN TCP**, select/enable **OpenVPN TCP** in those same Auto Connect settings. Disable UDP and other protocols for an isolated TCP run, if possible.
- To test any other protocol, select that exact protocol in Auto Connect's protocol selection/priority settings before starting the run, and isolate it from other protocols where possible.

Do not assume that choosing a protocol elsewhere in the app, selecting a server, or merely leaving a protocol somewhere in a mixed priority list is equivalent to configuring Auto Connect.

**A protocol-specific test is valid only when the actual attempt is proven to have used the requested protocol.** Capture the settings state and confirm the protocol from app logs / connection details for each attempted server.

If the UI supports only priorities and does not allow disabling alternatives, put the target protocol at the highest priority, record all enabled alternatives, and verify the actual protocol used on every attempt. If Auto Connect falls back to another protocol, that attempt does not count as a pass for the target protocol. Report the limitation rather than claiming a target-protocol success.

Run separate Auto Connect rounds for TCP and UDP. Do not combine them into one ambiguous result.

## 3. Scope and safety boundaries

- Work only on `audit/openvpn-native-reproducible-build`.
- Do not modify `main`.
- Do not modify `audit/auto-mode-strict-audit`.
- The Auto Connect feature is used as the required test driver. If it hangs, stops early, repeats servers, or fails to advance, record the evidence and report it as an Auto Connect issue; do not silently bypass it with manual connection.
- Do not make unrelated UI, startup, or protocol changes.
- Do not delete healthy or previously stored server records as part of testing.
- Do not claim success without evidence of real traffic through the VPN tunnel.

## 4. Prepare the device and app

1. Install the Debug ARM64 APK built from the stated baseline / tested commit.
2. Record APK filename, SHA-256, app version, commit SHA, device model, Android version, and test date/time.
3. Confirm ordinary internet access before VPN connection.
4. Disconnect any pre-existing VPN and verify Android reports no active VPN tunnel.
5. Inspect the app's local server database and record the number of stored servers.
6. Back up app settings and the server database if the app supports it.
7. Do not clear app data or refresh/replace the database in a way that discards existing records.
8. If the database is empty or clearly incomplete, use the app's normal server-refresh mechanism first; record what changed.

## 5. Configure and run one protocol at a time

For each protocol under test, perform a separate complete Auto Connect round:

1. Open Auto Connect protocol selection / priority settings.
2. Explicitly select the target protocol and set its priority.
3. For a clean protocol-specific test, disable all other protocols for this round if the UI allows it.
4. Save/apply the settings.
5. Capture a screenshot or otherwise record the selected protocol and priority order.
6. Start Auto Connect from the normal app UI.
7. Let the app choose servers from its existing local database and attempt them in its own ranking/selection order.
8. Allow it to move to the next distinct server after a failed attempt.
9. Try at most **20 distinct servers per round**. This is a ceiling, not a requirement to make 20 attempts if a valid connection succeeds earlier.
10. Stop the round after a verified successful connection, or after 20 distinct attempts, or if the app itself stops unexpectedly. Record which condition ended the round.
11. Confirm from logs/connection details that each attempt used the requested protocol. A fallback to a different protocol must not be counted as success for this round.

At minimum, run independent rounds for OpenVPN TCP and OpenVPN UDP. If another protocol is being evaluated, repeat the same settings-selection and isolation procedure for that protocol.

Do not hard-code a server order or inject a known-good server. The app must exercise its own Auto Connect selection logic.

## 6. Per-attempt evidence

Record one row for every distinct server attempt:

| Field | Required evidence |
|---|---|
| Attempt number | 1–20 |
| Server identity | Stored server ID / hostname / address |
| Requested protocol | Protocol selected in Auto Connect settings |
| Actual protocol | Protocol confirmed by logs or connection details |
| Port | Port used |
| Start time | Timestamp |
| Duration | Elapsed time to outcome |
| Outcome | Connected / failed / timeout / skipped |
| Failure stage | Config retrieval, process launch, TLS, management, tunnel setup, traffic, or other |
| Error detail | Relevant sanitized log message |
| Auto Connect action | Next server attempted, stopped, or stalled |

Redact passwords, private keys, tokens, and other secrets from screenshots and logs.

## 7. What counts as a real successful connection

A UI label such as Connected or a service state such as RUNNING is not sufficient on its own.

For a protocol round to pass, verify all of the following:

1. The selected server and actual protocol match the round's settings.
2. OpenVPN process/session startup completes without an immediate teardown.
3. The management channel reaches the expected active state.
4. Android establishes the VPN interface/tunnel.
5. Public IP before and after connection is checked; the post-connect public IP should reflect the VPN exit rather than the original network.
6. Several independent websites load while the VPN is connected.
7. Actual upload/download traffic is observed through the tunnel (not merely a connected status).
8. The tunnel remains stable for at least several minutes.

If the app says Connected but the public IP does not change or traffic does not pass through the tunnel, classify it as **not a successful connection**.

## 8. Disconnect, notification, and reconnect checks

After a verified connection:

### A. Disconnect from the app
- Use the app's Disconnect action.
- Confirm the VPN interface and service stop.
- Confirm ordinary internet access returns through the non-VPN route.

### B. Disconnect from Android notification
- Reconnect using Auto Connect with the same protocol-specific settings.
- Trigger Disconnect from the Android VPN notification.
- Confirm the tunnel and service stop.
- Confirm a stale notification/action does not terminate a newer connection.

### C. Reconnect
- Start Auto Connect again.
- Let the app select a server from its local database.
- Verify the selected protocol and real traffic again.

Repeat the connect/disconnect/reconnect cycle at least five times where a reachable server is available. Record each cycle separately. If a later Auto Connect round selects a different server, record that server; do not force the previous server manually.

## 9. Interpreting failures correctly

This network may block many public VPNGate endpoints. Therefore:

- One server failure is not evidence that the OpenVPN module is broken.
- A timeout or refusal on a particular endpoint may be a network/server reachability result.
- Auto Connect should proceed to the next distinct eligible server according to its configured protocol selection and ranking.
- Repeatedly trying the same server without a documented reason, stopping before the configured search ceiling, hanging, or becoming unresponsive must be recorded separately as an Auto Connect behavior.
- A successful TCP connection does not prove UDP works, and a successful UDP connection does not prove TCP works.
- A connection using a fallback protocol does not prove the requested protocol works.
- Do not delete a server from the database merely because it failed once; preserve server history and records.

## 10. Separate Auto Connect findings from OpenVPN findings

Use the following attribution:

**Potential Auto Connect issue**
- It does not start the search.
- It does not honor the protocol selection/priority.
- It repeats the same server unexpectedly.
- It does not advance after a failed server.
- It stops or hangs before the round's attempt limit without a documented reason.

**Potential OpenVPN issue**
- Auto Connect selected an eligible server and the correct OpenVPN protocol, but OpenVPN process startup, management communication, tunnel establishment, or traffic forwarding fails.
- A specific OpenVPN lifecycle failure is supported by logs or reproducible device evidence.

Do not change the separate `audit/auto-mode-strict-audit` branch as part of this task. Report Auto Connect defects with reproduction steps and sanitized evidence for separate handling.

## 11. Required final report

Include:

1. APK version, commit SHA, filename, and SHA-256.
2. Device model and Android version.
3. Network type and relevant connectivity conditions.
4. Number of servers in the local database.
5. A screenshot/text capture of Auto Connect protocol selection and priority settings for each round.
6. Per-protocol attempt table (up to 20 distinct servers per round).
7. Requested versus actual protocol for each attempt.
8. Successful server/protocol, if any, and time to connect.
9. Before/after public IP result (do not expose the user's original IP in a public report; redact it).
10. Evidence of actual traffic through the tunnel.
11. App disconnect, notification disconnect, and reconnect results.
12. Results of at least five cycles, where possible.
13. Sanitized logs and exact failure stages.
14. A clear separation between Auto Connect behavior, network/server reachability, and OpenVPN module behavior.

Use one of these conclusions:

- **PASS:** The requested protocol was selected in Auto Connect settings, a server was selected by Auto Connect, and real tunnel traffic was verified; lifecycle checks also passed.
- **PASS WITH LIMITATIONS:** Real traffic was verified, but one or more secondary checks were limited or incomplete.
- **FAIL — OPENVPN:** The correct protocol and server were selected, but reproducible OpenVPN process/management/tunnel/traffic failure is supported by evidence.
- **FAIL — AUTO CONNECT:** Auto Connect did not honor settings, advance through eligible servers, or complete its search as expected.
- **INCONCLUSIVE — NETWORK / NO REACHABLE SERVER:** No server was reachable within 20 distinct attempts, and evidence does not isolate an OpenVPN implementation defect.
- **INCONCLUSIVE — INSUFFICIENT EVIDENCE:** Logs or traffic verification are insufficient to attribute the result.

## 12. Final mandatory instruction

**Every protocol must be explicitly selected in Auto Connect's own protocol selection/priority settings before its test.** To test UDP, select UDP there; to test TCP, select TCP there; to test any other protocol, select that protocol there. Isolate other protocols where possible, and always verify the actual protocol used.

**Auto Connect must perform the server selection and connection attempts using the app's local database.** Manual server selection or a manually imported configuration cannot replace this test.

A protocol is accepted only after real traffic through its VPN tunnel is verified. Keep all work on the designated OpenVPN audit branch; do not merge to `main` without explicit approval.
