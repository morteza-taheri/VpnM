# Mandatory Auto Connect Protocol Test Gate

**Status:** Mandatory instruction for every developer or AI agent performing physical VPN protocol validation.

**Applies to:** Every protocol tested through VpnM Auto Connect, including OpenVPN UDP, OpenVPN TCP, SSTP, SoftEther, and any future protocol.

**Detailed procedure:** [PHYSICAL_AUTOCONNECT_PROTOCOL_TEST_PLAN.md](./PHYSICAL_AUTOCONNECT_PROTOCOL_TEST_PLAN.md)

## 1. Non-negotiable protocol-selection rule

A protocol-specific test MUST NOT begin until the exact target protocol has been explicitly selected and configured in the application's own **Auto Connect protocol-selection / priority settings**.

This is not optional and is not satisfied by:
- selecting a protocol on a different screen;
- choosing a server that happens to support the protocol;
- importing or manually selecting a profile;
- leaving the target protocol somewhere in a mixed list without confirming its effective priority;
- assuming Auto Connect will infer the intended protocol.

### Required examples

| Test being performed | Required Auto Connect setting before the run |
|---|---|
| OpenVPN UDP | Explicitly select/enable **OpenVPN UDP** in Auto Connect protocol settings and set its priority there. |
| OpenVPN TCP | Explicitly select/enable **OpenVPN TCP** in Auto Connect protocol settings and set its priority there. |
| SSTP | Explicitly select/enable **SSTP** in Auto Connect protocol settings and set its priority there. |
| SoftEther | Explicitly select/enable **SoftEther** in Auto Connect protocol settings and set its priority there. |
| Any other protocol | Explicitly select that exact protocol in the same Auto Connect settings before testing it. |

**For example: when the requested test is OpenVPN UDP, the tester MUST open Auto Connect's protocol-selection/priority settings, select OpenVPN UDP there, save/apply the setting, and capture evidence of that selection before pressing Auto Connect. Selecting UDP anywhere else is not sufficient.**

## 2. Isolate each protocol

Run a separate Auto Connect round for each target protocol.

- If the UI permits it, disable every non-target protocol for that round. For an OpenVPN UDP round, disable OpenVPN TCP and all other protocols; for an OpenVPN TCP round, disable UDP and all other protocols.
- If the UI only supports ordering/priorities, put the target protocol at the highest priority, record all enabled protocols and their order, and inspect the actual protocol used on every attempt.
- Never combine UDP and TCP attempts into one result and then claim both passed.
- A fallback attempt using a different protocol is useful diagnostic evidence, but it is **not** a pass for the requested protocol.

## 3. Evidence gate — prove the effective protocol

Before the round starts, capture a screenshot or equivalent record of the Auto Connect protocol-selection and priority settings.

For every attempted server, record:
- requested target protocol;
- actual protocol used by the connection attempt, verified from logs or connection details;
- server identity and port;
- attempt outcome and relevant failure stage.

If the actual protocol cannot be verified, mark that attempt **UNVERIFIED**. Do not infer the protocol from the server name, server capabilities, port number, or the selected UI setting alone.

If Auto Connect ignores the configured protocol, silently falls back, or cannot run the requested protocol in isolation, stop claiming a protocol-specific pass. Record the behavior as a potential Auto Connect/configuration defect and report the limitation.

## 4. Test-driver and server-source requirements

- The app's real Auto Connect workflow MUST select servers from its existing local server database and perform the attempts.
- Manual server selection, manually imported profiles, shell-launched sessions, hard-coded test servers, or bypassing Auto Connect are not substitutes.
- Preserve the existing server database and its history. Do not purge records because a public server timed out once.
- Follow the detailed plan's per-round ceiling of at most 20 distinct servers; stop earlier on verified success or if the app stops unexpectedly.
- A Connected/RUNNING label alone is not proof. A pass requires a functioning Android VPN tunnel and verified real traffic through it, as specified in the detailed plan.

## 5. Required execution sequence

For EACH protocol, independently:

1. Open Auto Connect's own protocol-selection / priority settings.
2. Select/enable the exact target protocol and set its priority.
3. Disable non-target protocols if possible; otherwise document the complete priority order.
4. Save/apply settings and capture evidence.
5. Start Auto Connect using the normal app UI.
6. Verify requested versus actual protocol for each attempt.
7. Let Auto Connect choose servers from its local database and advance according to its own logic.
8. Verify real tunnel traffic before declaring success.
9. Report all attempts, failures, fallbacks, and limitations.

## 6. Invalid test conditions

The protocol round is **INVALID / NOT PROVEN** if any of the following applies:

- the target protocol was not explicitly selected in Auto Connect settings before the run;
- the settings screenshot/record is missing;
- the actual protocol used cannot be established;
- a different protocol succeeded and is incorrectly reported as the target protocol passing;
- the tester manually chose the server/profile or bypassed Auto Connect;
- only a UI status is provided without real tunnel traffic evidence.

Do not convert an invalid or inconclusive run into a PASS.

## 7. Mandatory final report

Report each protocol as a separate result: PASS, PASS WITH LIMITATIONS, FAIL — AUTO CONNECT, FAIL — PROTOCOL IMPLEMENTATION, INCONCLUSIVE — NETWORK / NO REACHABLE SERVER, or INCONCLUSIVE — INSUFFICIENT EVIDENCE.

Attach the Auto Connect settings evidence for that protocol, the per-attempt requested/actual protocol table, sanitized logs, and traffic-verification evidence.

**Final rule: select the protocol in Auto Connect settings first, then test it. Repeat this for every protocol. No exception.**
