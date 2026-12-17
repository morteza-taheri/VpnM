# OpenVPN physical acceptance — execution 3

**Date:** 2026-12-17  
**Repository:** morteza-taheri/VpnM  
**Audit branch:** audit/openvpn-native-reproducible-build  
**Tested commit:** a78772a9ae0d25e45264260e1e94e388d80558c0  
**Decision:** **ACCEPTED WITH LIMITATIONS**

## 1. Executive result

The third physical-device execution passed the critical OpenVPN lifecycle scenarios on the audit build. UDP and TCP connections succeeded on suitable public VPN Gate relays. Disconnect from the app and Android notification worked. Five disconnect/restart cycles, three start-while-connecting cycles, and ten consecutive connect/disconnect cycles completed without a reported crash, ANR, orphaned VPN interface, residual service record, or stale-session teardown of a replacement.

This is physical acceptance evidence for the tested OpenVPN build and device. It is not an unconditional release approval and does not authorize merging to main.

## 2. Build and device identity

| Item | Value |
|---|---|
| Branch | audit/openvpn-native-reproducible-build |
| Commit | a78772a9ae0d25e45264260e1e94e388d80558c0 |
| Commit subject | Avoid teardown while holding OpenVPN process lock |
| CI run | [49863526063](https://github.com/morteza-taheri/VpnM/actions/runs/49863526063) — SUCCESS |
| Artifact | [17032598102](https://github.com/morteza-taheri/VpnM/actions/runs/49863526063/artifacts/17032598102) |
| APK | VpnM-arm64-android8.apk |
| ZIP SHA-256 | fd35ac339252715a48ce117cee8f84a7a32cd13227befd2d624491cab8352b3b |
| APK SHA-256 | 594aafd91c392eddcbca7d3af1a51524302479364d2d6e1314e4fe79e8e3a728 |
| APK size | 15,848,226 bytes |
| Version | 2.4.32 (versionCode 166) |
| SDK range | minSdk 24; targetSdk 37 |
| Device | Xiaomi Redmi Note 10 (2201117TG), Android 13 / SDK 33 |
| ADB ID | 5585fecc |
| Test start | 2026-12-17, approximately 07:58 (+03:30) |

The ZIP digest and APK digest refer to different files and must not be interchanged. The previous application data and saved credentials were retained during installation.

## 3. Public test endpoints

The test used the public VPN Gate API:

- https://www.vpngate.net/en/
- http://www.vpngate.net/api/iphone/

The local API snapshot contained 1,987 relays before filtering for OpenVPN TCP/UDP support. Public relays are volunteer-operated and their availability, authentication policy, and quality can change.

| ID | Region | Relay | Transport | Result |
|---|---|---|---|---|
| S1 | Thailand | vpn701215762 / 184.82.210.233 | UDP 1321 | PASS; 110 s stable; exit IP changed to relay |
| S2 | Thailand | vpn701215762 / 184.82.210.233 | TCP 1321 | PASS; approximately 100 s stable and reconnect succeeded |
| S3 | Korea | vpn578398512 / 121.172.192.131 | UDP; TCP was also attempted | PASS for UDP reconnect; exit IP 220.126.49.175 |
| S4 | Japan | vpn686419029 / 59.130.107.100 and other JP relays | UDP/TCP | Relay-side/public endpoint failures: timeout or AUTH_FAILED |
| S5 | Germany | cached relay vpn667378035 | — | Not usable: no supported protocol with remaining reconnect allowance |

S4 failures are not classified as OpenVPN module failures. S5 was not a usable endpoint and is not counted as a protocol test.

## 4. Scenario results

| # | Scenario | Result | Evidence / notes |
|---:|---|---|---|
| 1 | Normal connection, UDP | PASS | Connected in 20.8 s; stable for 109.8 s; exit IP changed; traffic samples succeeded |
| 2 | Disconnect from app | PASS | Completed in 3.57 s; tun0 empty; service record absent; notification removed; process exit logged |
| 3 | Disconnect from Android notification | PASS | Completed in about 3.1 s; management closed; tun0 empty; stale completion ignored |
| 4 | Disconnect then immediate Start, five cycles | PASS 5/5 | All replacement sessions connected; no old stopSelf or stale callback stopped the new session |
| 5 | Start while Connecting, three cycles | PASS 3/3 | User cancellation during WAIT/AUTH; returned to Disconnected; subsequent connection succeeded |
| 6 | Unstable relay then replacement relay | INCONCLUSIVE, partial coverage PASS | Japan timed out/auth failed; Korea subsequently connected and completed disconnect/reconnect in scenario 9 |
| 7 | Ten consecutive connect/disconnect cycles | PASS 10/10 | Five notification disconnects and five app disconnects; no crash/ANR or residual service/tun0 |
| 8 | TCP | PASS | Connected in 20.8 s; stable 99.6 s; disconnect 3.37 s; reconnect 23.3 s; TCP profile confirmed |
| 9 | UDP on two suitable relays | PASS S1 and S3; S4 failed | Two independent UDP connections and different exit IPs; JP endpoint failure not attributed to module |
| 10 | Android Always-on / permanent notification policy | NOT TESTED | vpn_always_on=null, lockdown_vpn_global=null; device was not configured for Always-on |

### Timing limitation

The UI automation's uiautomator dump cost approximately 3–5 seconds. Therefore the exact sub-second interval between notification Disconnect and a new Start was not measured. The five restart cycles were performed immediately after the UI showed Disconnected, and the three Connecting-cancellation cycles passed. A dedicated Intent/Service-level race test remains desirable.

## 5. Lifecycle log review

- Old OpenVPN 2 runner completion was repeatedly logged as ignored after the old process exited.
- Replacement sessions reached MANAGEMENT: >STATE:CONNECTED,SUCCESS.
- No Refusing to start a replacement event occurred in the successful cycles; the old runner had exited before replacement startup.
- ServiceRecord=0 and empty tun0 were observed after disconnect.
- No FATAL or ANR was reported in the supplied filtered logs.
- The branch's current source uses mStarting; startRequested is not a field in the tested commit. These fields must not be treated as interchangeable. The effective post-disconnect assessment used process exit, management retirement, service record, tunnel state, and UI state.
- The retained-live-runner branch was not exercised: Retaining reference to OpenVPN runner until its thread exits was not observed. The stale-callback guard and normal process-exit path were exercised instead.
- Lock ordering and teardown outside mProcessLock were reviewed statically; this is not a dynamic deadlock proof.
- Always-on was not configured and therefore was not verified.

## 6. Auto-Reconnect interaction (out of this audit's code scope)

With Auto-Reconnect enabled, a notification disconnect may be interpreted by Auto Mode as an external tunnel loss and trigger reconnect. Auto-Reconnect was temporarily disabled to isolate OpenVPN lifecycle tests, then restored to ON. The final settings were Random Server, Auto-Reconnect ON, Disconnected, and empty tun0.

This is an interaction/ownership policy question between Auto Mode and the notification disconnect intent. It is recorded as an adjacent issue and is not changed by this OpenVPN-only audit.

## 7. Temporary settings and restoration

The test temporarily changed protocol priority (UDP → TCP → UDP), Auto-Reconnect (ON → OFF → ON), and country selection (Random → Germany/Japan/Korea → Random). The final device state was reported as:

- Random Server
- Auto-Reconnect ON
- Disconnected
- tun0 empty

The test report states that no source code, main, SoftEther, SSTP, or Auto Mode code was changed, and no merge was performed.

## 8. Evidence inventory

The execution report supplied the following evidence locations:

- APK and ZIP: .workbuddy-ai/openvpn-r3/extracted/VpnM-arm64-android8.apk, .workbuddy-ai/openvpn-r3/artifact.zip
- Test helper: .workbuddy-ai/openvpn-r3/ovpnlib.py
- VPN Gate snapshot: .workbuddy-ai/openvpn-r3/vpngate.csv, servers_parsed.json
- Per-scenario JSON: logs/01-normal-connect.json, 02b-app-disconnect.json, 03b-notification-disconnect-meta.json, 04c-disconnect-start-cycles.json, 05-start-while-connecting-cycles.json, 06b-unstable-clean.json, 07-ten-cycles.json, 08-tcp-test.json, 09-udp-server1.json, 09-udp-server3-korea.json, 10-always-on.json, final-device-state.json
- Logs: logs/*-full.txt and logs/*-filtered.txt
- Screenshots: connected, notification, both disconnect paths, restart cycles, TCP/UDP connected states, and final restored state under shots/

These paths are the locations reported by the test operator; this repository document does not claim that those local files were uploaded to GitHub.

## 9. Acceptance decision and remaining gates

**Decision: ACCEPTED WITH LIMITATIONS.**

The tested commit is accepted for the physical lifecycle scenarios listed above. Remaining gates:

1. Add/execute a deterministic service-command ordering test for Disconnect followed immediately by Start, preferably below the UI automation timing floor.
2. Keep the optional OpenVPN 3 no-identity callback fail-closed and document its contract; the current source tree does not contain the optional OpenVPN 3 implementation and the profile selector currently disables OpenVPN 3.
3. Test Android Always-on and lockdown on a configured device if those modes are part of the supported acceptance target.
4. Revisit the Auto-Reconnect notification semantics in the Auto Mode audit, not in this OpenVPN-only change set.

No merge to main is authorized by this report. Do not merge until the user explicitly approves it.
