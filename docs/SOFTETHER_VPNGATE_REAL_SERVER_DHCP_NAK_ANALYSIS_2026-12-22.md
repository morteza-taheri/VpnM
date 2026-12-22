# SoftEther VPN Gate Real-Server DHCP NAK Analysis

**Date:** 2026-12-22  
**Branch:** `feature/softether-native-engine`  
**Pinned upstream:** `SoftEtherVPN/SoftEtherVPN@5be682bda753b65a24b9ee87edf336a105a9a87a`  
**Device evidence:** Redmi Note 10, Android 13 / API 33, arm64-v8a  
**Endpoint:** VPN Gate `219.100.37.185:443`, hub `VPNGATE`, anonymous user `vpn`  
**Scope:** source-level DHCP diagnosis and test-only observability; no production behavior change.

## 1. Physical test evidence

The operator reports that the corrected API29 instrumentation bundle produced both markers on the second run:

- `REAL_SERVER_AUTH_DHCP_PASS auth_method=anonymous dnsCallbacks=1 socketCallbacks=4`
- `REAL_SERVER_SESSION_TEARDOWN_PASS`
- instrumentation result: `OK (1 test)`

The successful run negotiated IPv4 `10.244.236.126/16`, gateway/DHCP server `10.244.254.254`, DNS `10.244.254.254` and `8.8.8.8`, lease 3600 seconds. Native teardown reported zero memory blocks and balanced thread/lock/ref counters.

The first run on the same device, package and endpoint received a DHCP OFFER for `10.244.231.249`, then sent DHCPREQUEST. The operator reports three DHCPNAK (opcode 6) responses and eventual `DHCP_ALLOCATE_NO_ACK`. Thus DHCP was present and responding; the run failed because the client did not receive the expected ACK. This is not a DHCP-discovery timeout.

These observations establish one successful real-server DHCP exchange and one NAK-denied exchange. Two runs do not establish a stable DHCP success rate.

## 2. Pinned upstream source trace

### Client request construction — `src/Cedar/IPC.c`

At the pinned revision, `IPCDhcpAllocateIP()`:
1. Sends DHCPDISCOVER and waits for DHCPOFFER.
2. Validates the offered client address, server address and subnet mask.
3. Builds DHCPREQUEST with:
   - `req.ServerAddress = d->ParsedOptionList->ServerAddress` (DHCP option 54, server identifier);
   - `req.RequestedIp = d->ParsedOptionList->ClientAddress` (DHCP option 50, requested address);
   - the same transaction ID as the DISCOVER/OFFER exchange.
4. Calls `IPCSendDhcpRequest(..., DHCP_ACK, ...)`, so only opcode 5 is accepted as the expected response.

`IPCBuildDhcpRequestOptions()` serializes ServerAddress as option 54 and RequestedIp as option 50 when nonzero. The request also includes client identity/hostname and the configured parameter request list. The DHCP header is zero-initialized before the BOOTP fields are populated.

### Why the NAK is ignored — `src/Cedar/IPC.c`

The receive awaiter accepts a packet only when both transaction ID and opcode equal the awaited values. During the REQUEST phase the expected opcode is DHCP_ACK (5). A DHCPNAK (6), even with the correct transaction ID, falls into the mismatch branch and is freed rather than returned to `IPCDhcpAllocateIP()`.

The REQUEST wait loop continues retransmitting until its timeout. The caller then receives `NULL` and returns false. Therefore a real NAK is currently collapsed into the same failure return as no response/timeout.

### Why the server can legitimately send NAK — `src/Cedar/Virtual.c`

At the pinned revision, `VirtualDhcpServer()` handles DHCPREQUEST by calling `ServeDhcpRequestEx()`. That path can return no assignable address when the requested IP is no longer assignable (for example, it is outside the active allocation range or its lease/pending-lease ownership does not match the requesting MAC). The server then emits DHCPNAK.

There is also an explicit server-side guard: if the incoming IPv4 source address is nonzero and the selected address differs from that source address, the server rejects the request and sends NAK.

The public NAK itself does not explain which server-side condition caused rejection. Without VPN Gate server-side lease/NAT logs, the exact cause cannot be concluded from opcode 6 alone. Do not assert that the pool was exhausted or that option 50/54 was malformed without packet-level evidence.

## 3. Confirmed diagnostic defect

`src/Cedar/VLanAndroid.c` currently reports:

> No DHCP server responded on this hub. The hub's virtual LAN has no DHCP server...

That message is misleading for the observed run: the server sent an OFFER and then NAK. The failure should be distinguished as at least:
- no OFFER before discovery timeout;
- OFFER received but REQUEST explicitly NAKed;
- REQUEST sent but no matching ACK/NAK response before timeout;
- ACK received but failed validation.

Do not change production error handling until the status propagation design is reviewed. A safe later fix should preserve the existing allocation semantics while carrying a distinct NAK outcome to the VLanAndroid status layer.

## 4. Test-only diagnostic improvement

The isolated JNI POC's upstream patch generator `SoftEtherEngine/patches/apply_android_dhcp_diagnostics.py` was extended to emit:
- `DHCP_ALLOCATE_REQUEST` with transaction ID, requested IP (option 50) and server ID (option 54);
- `DHCP_RX_NAK` when opcode 6 matches the currently awaited transaction ID and the awaiter expects ACK;
- the existing generic `DHCP_RX_MISMATCH` remains for other mismatches.

The source patch only adds bounded diagnostic log statements; it does not accept NAK as ACK, change retry timing, change DHCP options, or modify production authentication/TLS/VpnService/TUN behavior. Regression fixture coverage was updated in `SoftEtherEngine/tests/test_android_dhcp_diagnostics_patch.py`.

Commits:
- `19cef5caa1c199031792349219432e407c03f667` — diagnostic patch generator.
- `749b8f9ef33bf4f65e37584b68a742f939ed854b` — diagnostic patch contract test.

## 5. Next physical-test protocol

Use the same endpoint and same APK build, and run a bounded series (recommended 10 independent fresh sessions, one at a time). For every attempt preserve:
- `DHCP_ALLOCATE_OFFER_OK` offered address, server identifier and lease;
- `DHCP_ALLOCATE_REQUEST` requested address and option-54 server ID;
- `DHCP_RX_NAK` and `DHCP_RX_L2` source/destination for matching XID;
- `DHCP_ALLOCATE_ACK_OK` on success;
- session status, teardown markers and Mayaqua leak counters.

Compare whether NAKs correlate with a repeated offered address, changing server identifier, same/different inner client MAC, or source-IP behavior. The same inner MAC is expected to remain stable across retries within a session. Do not run parallel DHCP probes against this same public relay; serialize sessions to avoid creating a test-induced lease race.

If the new diagnostic logs confirm a matching-XID NAK, treat it as a server rejection, not as "no DHCP server". If no NAK appears and there is only `DHCP_TX_TIMEOUT`, investigate packet delivery/response matching separately.

## 6. Scope and safety

- The successful real-server run proves SoftEther TCP/TLS, Anonymous authentication, Hub session, DHCP IPv4 negotiation and native teardown for that run.
- It does not prove VpnService TUN ownership, application traffic routing, DNS behavior through the production VPN, or sustained throughput.
- TLS certificate validation remains enabled.
- Keep all changes on `feature/softether-native-engine`; do not merge or synchronize the divergent branch with `main` during this audit.


### Diagnostic coverage extension

The diagnostic patch now also records BOOTP header fields on each DHCP packet build: flags, ciaddr, yiaddr and siaddr. Together with `DHCP_ALLOCATE_REQUEST` (option 50 requested IP and option 54 server identifier), `DHCP_RX_NAK` (matching transaction ID, server identifier and yiaddr), and `DHCP_RX_L2` (packet source/destination), the next device run can distinguish:
- a matching NAK from a different-XID or unrelated DHCP response;
- the exact requested address/server identifier from the subsequent NAK;
- the client BOOTP flags and address fields used for the request.

These remain observation-only diagnostics. No packet fields or DHCP behavior are changed. Latest diagnostic/test commits: `3cb4782561ec519cefcc24f632ecdbea7b5d0f8e` and `e70fb135930015a2a076ca88bf6cee8372f0cb77`.


## 7. CI validation of the diagnostic build

The diagnostic patch/test revision `e70fb135930015a2a076ca88bf6cee8372f0cb77` completed these workflows successfully on 2026-12-22:

| Workflow | Run | Result | Evidence |
|---|---:|---|---|
| SoftEther official JNI library build-inclusion POC | [50997729439](https://github.com/morteza-taheri/VpnM/actions/runs/50997729439) | success, 3/3 jobs | API24, API29 standard, API29 diagnostics native builds; all 46 job steps passed in each matrix job |
| API29 comparison probe | [50997729443](https://github.com/morteza-taheri/VpnM/actions/runs/50997729443) | success | upstream API29 arm64 sample compatibility artifact |
| API24 compatibility probe | [50997729498](https://github.com/morteza-taheri/VpnM/actions/runs/50997729498) | success | upstream API24 arm64 sample compatibility artifact |

The API29 diagnostics artifact contains the release runtime AAR, consumer debug APK, and consumer instrumentation APK. It was uploaded as artifact ID `17522775310` (21,568,222 bytes as reported by GitHub); archive SHA-256: `67aa7a58c5e06cf464a45182313f3bea641d4aef3e42d1c2fc7b140602a280d6`.

Download: https://github.com/morteza-taheri/VpnM/actions/runs/50997729439/artifacts/17522775310

The Android CI run [50997747739](https://github.com/morteza-taheri/VpnM/actions/runs/50997747739), at documentation commit `ced48319b639c2ccfbb21f9f9bc3b82d25361e0a`, also completed successfully: both Gradle AAR jobs (API24/API29) and `build-pro` passed. Its AAR checks confirmed the runtime AAR contains the required JNI libraries and hamcore asset, excludes the test-only VPN service and app-owned lifecycle/TUN classes, exports the expected JNI entry points, and has the service present in consumer DEX. This is build/package evidence, not a physical Android real-server or TUN traffic result.

The JNI workflow's deterministic UDP V2 harness also completed. Its output deliberately reports `KNOWN_REPLAY_BEHAVIOR: identical authenticated V2 datagram delivered twice`; the harness process exits successfully because it is a characterization test, not because replay protection is implemented. See `docs/SOFTETHER_UDP_V2_REPLAY_WINDOW_DESIGN.md`. This known gap is independent of DHCP NAK handling.

## 8. Next device run

For the next physical DHCP diagnostic run, download the API29 diagnostics artifact above and extract:
- `consumer-debug.apk`
- `consumer-debug-androidTest.apk`

into `API29\\` under the bundle root. Use the checked-in `SoftEtherEngine/tools/run_real_server_probe.ps1` runner with the same endpoint inputs recorded in section 5. The script expects the two APKs in that API29 directory. Run one session at a time and preserve the complete Logcat output; compare the new request/NAK markers before changing any DHCP behavior.

The archive hash above identifies the downloaded artifact ZIP, not either APK individually. Verify the extracted APKs against local SHA-256 values before installing and retain those values with the physical test report.

## 9. Follow-up CI and API29 diagnostics bundle — 2026-12-22

The expanded JNI/test revision `b8e841789f1cfafac89afd73fa4852e4a576d679` completed successfully:
- JNI POC [run 51005857595](https://github.com/morteza-taheri/VpnM/actions/runs/51005857595): 3/3 jobs successful (API24, API29, API29 diagnostics); each job completed all 46 steps.
- API24 upstream compatibility probe [run 51005857637](https://github.com/morteza-taheri/VpnM/actions/runs/51005857637): successful, 19 steps.
- API29 upstream compatibility probe [run 51005857625](https://github.com/morteza-taheri/VpnM/actions/runs/51005857625): successful, 19 steps.
- Android CI [run 51005921608](https://github.com/morteza-taheri/VpnM/actions/runs/51005921608), at docs commit `3d6960f85c9feeb287d5166f512adf764197a059`: `build-pro`, API24 Gradle AAR and API29 Gradle AAR all successful. The AAR jobs ran their packaging/boundary validation; this is not physical tunnel evidence.

Fresh API29 diagnostics bundle:
- Artifact: `softether-official-runtime-api29-arm64-diagnostics`
- Artifact ID: `17524567987`
- Size: 21,568,142 bytes
- Archive SHA-256: `3a2e28b762bc5b9f8a4d8586f970065a9b94dce5b41c5ca0c36e3f2dd5d9983b`
- Download: https://github.com/morteza-taheri/VpnM/actions/runs/51005857595/artifacts/17524567987

The archive contains three outputs: the official runtime AAR, `consumer-debug.apk`, and `consumer-debug-androidTest.apk`. The hash above identifies the ZIP artifact, not the individual APK files. Verify each extracted APK's SHA-256 before installation.

The API29 diagnostics artifact is the appropriate bundle for the next physical DHCP NAK capture. The upstream API24/API29 compatibility probe artifacts are sample compatibility outputs and are not substitutes for this consumer bundle.

## 10. Alternate VPN Gate server reachability check — 2026-12-22

An additional public VPN Gate candidate shown in a user-provided screenshot was tested from the Redmi Note 10 and a desktop host:

- Destination: `133.123.63.104:1424`
- Hub/user/auth: `VPNGATE` / `vpn` / anonymous
- TLS policy remained fail-closed: platform trust, `checkServerCert=true`; no insecure fallback was used.
- Two independent probe runs both timed out at the TCP reachability stage (about 11.4 seconds each). Device `toybox nc -w 5` timed out twice; desktop TCP connection also timed out; ping had 100% loss.
- Control endpoint `219.100.37.185:443` remained reachable from the same phone.
- No TLS handshake, SoftEther session, authentication, hub negotiation, or DHCP exchange occurred. Both target success markers were absent.
- Native process cleanup completed with zero reported memory blocks and balanced thread counts, but no live-session teardown was exercised.

Interpretation: this is a reachability failure for this destination from the tested networks at the test time, not evidence of a VpnM protocol, TLS, authentication, or DHCP defect. It also does not establish that the public server is globally offline; the server may be filtered or unreachable from these networks. The failed endpoint must not be used as a substitute for the reachable control server in DHCP analysis.

The user reported that the prior endpoint `219.100.37.185:443` had 11 successful runs out of 12. That is user-provided physical-test evidence, not a CI result. Further DHCP diagnosis should continue against that reachable endpoint and capture the full BOOTP/DHCP request/NAK tuple; do not alter the DHCP client based solely on the unreachable alternate endpoint.

The Android CI run after the current branch revision completed successfully: [run 51022047652](https://github.com/morteza-taheri/VpnM/actions/runs/51022047652), with API24 AAR, API29 AAR and `build-pro` all successful. This CI result is independent of, and does not supersede, physical network reachability evidence.

## 11. Reachable IP with TLS hostname mismatch — 2026-12-22

A second alternate endpoint from a user-provided screenshot was reachable at TCP level but correctly rejected during TLS hostname verification:

- Numeric endpoint: `220.126.212.97:995`
- Probe inputs: `HostName=220.126.212.97`, `ServerIPv4=220.126.212.97`, port `995`, hub `VPNGATE`, anonymous user `vpn`.
- TCP connectivity succeeded from both the phone and desktop.
- TLS platform trust anchors were seeded (129/129); `checkServerCert=true`, `cert=true`, `pinned=false`.
- OpenSSL inspection from the desktop reported certificate SANs `DNS:*.opengw.net` and `DNS:opengw.net`, with no IP SAN for `220.126.212.97`.
- Native log: `StartSSL: SSL verification error 62`; SoftEther error 149: destination certificate does not match the specified hostname.
- No TLS session was established; no SoftEther authentication, hub session, DHCP exchange, or live-session teardown occurred. Native runtime cleanup reported zero memory blocks and balanced worker counts.

This is expected fail-closed behavior, not a client defect. The probe deliberately separates the configured TLS identity (`-HostName`) from the numeric DNS callback destination (`-ServerIPv4`). The script passes these as separate instrumentation arguments, and the integration test injects the numeric address only when resolving the configured hostname. Therefore, the correct follow-up—if an authoritative hostname for this IP becomes available—is to rerun with that exact DNS hostname as `-HostName` and keep `-ServerIPv4 220.126.212.97`. Do not disable certificate or hostname verification, do not use an IP literal as the TLS identity for a DNS-only certificate, and do not guess an `opengw.net` hostname from the certificate wildcard.

The user reports that neither `220.126.212.97` nor the previously tested `133.123.63.104` appears in the current public VPN Gate API list, and that PTR lookup for `220.126.212.97` returned no record. These observations do not establish a valid DNS identity for this endpoint. Until an authoritative hostname is supplied, keep it out of successful real-server TLS/auth/DHCP test coverage.

The existing reachable control endpoint `219.100.37.185:443` remains the suitable target for DHCP diagnosis. Its previously reported 11/12 successful real-server runs are user-supplied physical-test evidence, not CI evidence.

## 12. Three successful real-server runs using the authoritative DNS hostname — 2026-12-22

A further physical test supplied the authoritative DNS hostname for the previously reachable IP endpoint and completed three consecutive real-server probes successfully:

- Hostname: `vpn868315099.opengw.net`
- Injected destination IPv4: `220.126.212.97`
- Port: `995`
- Hub/user/auth: `VPNGATE` / `vpn` / anonymous
- Device: Redmi Note 10, Android 13 / API 33, arm64-v8a
- TLS remained fail-closed: platform trust, `checkServerCert=true`; Android CA seed reported `accepted=129 total=129`.
- Server identified itself as SoftEther VPN Server (64 bit), version 438.
- All three runs emitted both `REAL_SERVER_AUTH_DHCP_PASS` and `REAL_SERVER_SESSION_TEARDOWN_PASS`.

Per-run user-supplied physical evidence:

| Run | Duration | Session | Assigned IPv4 | DHCP NAK | Native memory |
|---|---:|---|---|---:|---|
| 1 | 6.657 s | `SID-VPN-9464-47D260AFC0` | `10.211.1.66/16` | 0 | 0 blocks |
| 2 | 6.123 s | `SID-VPN-9493-D7C2CBA34D` | `10.211.1.67/16` | 0 | 0 blocks |
| 3 | 6.152 s | `SID-VPN-9495-5714FB69DF` | `10.211.1.8/16` | 0 | 0 blocks |

The DHCP request fields were coherent in all three runs: requested IP matched the OFFER, server identifier was `10.211.254.254`, flags `0x0000`, `ciaddr=0.0.0.0`, and source `0.0.0.0`. The server returned ACK and the client recorded negotiated IPv4 configuration. DHCP packets from other clients on the shared L2 hub had different transaction IDs and were correctly ignored; those `DHCP_RX_MISMATCH` records are not failures of this client's transaction.

This resolves the prior IP-literal TLS mismatch for this endpoint: using the exact DNS identity `vpn868315099.opengw.net` while keeping `220.126.212.97` as the injected numeric destination allowed certificate hostname verification to pass. The previous rejection with an IP literal remains correct and must not be weakened.

Scope limitation: this probe validates SoftEther TCP/TLS, anonymous authentication, hub session, IPv4 DHCP configuration, and native teardown. It does not validate VpnM production TUN ownership, `VpnService.protect()`, routing, DNS forwarding for app traffic, or bidirectional application traffic through the tunnel.

Evidence source: user-provided physical-device logs in `C:\VpnM-SoftEther-Test3\results-vpn868315099-run1.txt` through `run3.txt`; these are physical test reports, not GitHub CI logs. Keep this distinction explicit.
