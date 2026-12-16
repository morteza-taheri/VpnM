# MS-SSTP Module Audit

Date: 2026-12-12  
Repository: `morteza-taheri/VpnM`  
Audit branch: `audit/sstp-module-wiring`  
Base: `main` at `156debe9f3bd2f3122921d7bb00b72a41b9a88cd`

## Scope

This audit follows the MS-SSTP implementation from server discovery and persistence through manual/automatic connection, the Android VPN service, TLS/SSTP/PPP negotiation, TUN routing, traffic reporting, teardown, and CI coverage. The audit branch is isolated. No changes are made to `main` or `feature/softether-native-engine`.

## Wiring map

1. **Discovery and server data**
   - Server source parsing and protocol normalization populate the SSTP capability, its own TCP port, and port provenance.
   - `VPNGateConnection` carries `sstpPort` and `sstpPortSource`; `sstpConnectPort` derives a dialable port only from SSTP's own state.
   - `VPNGateItem` persists the same fields in Room. Migration 4→5 promotes legacy SSTP-capable rows to the protocol default, rather than borrowing OpenVPN or SoftEther ports.
   - `VpnConnectionMapper` copies the SSTP fields from normalized source records.
2. **UI and manual connection**
   - `DetailScreen` exposes the SSTP protocol option and capability badge.
   - `DetailActivity` obtains Android VPN consent, writes the module's SharedPreferences contract, applies split-routing settings, and starts `SstpVpnService`.
   - Manual connection also writes excluded-app choices, IPv6/ULA settings, credentials, and the selected SSTP port.
3. **Auto Mode**
   - `AutoModeProtocol.MS_SSTP` carries the SSTP-specific port eligibility rule.
   - `AutoModeEngine` carries SSTP capability and port provenance into candidates.
   - `AndroidConnectionAdapter` resolves the hostname, writes the same service preferences, applies split-routing, and starts the same `SstpVpnService`.
   - Disconnect orchestration includes SSTP alongside OpenVPN and SoftEther.
4. **Android module/service**
   - `app` includes `:sstpClient`; the module manifest contributes the VPN service declaration to the merged application manifest.
   - `SstpVpnService` owns foreground-service lifecycle, notification, reconnection, session generation, connection state, and traffic counters.
   - `Controller` sequences TLS, SSTP control, PPP LCP, authentication, IPCP/IPv6CP, TUN establishment, packet managers, and teardown.
5. **Protocol/data plane**
   - `SSLTerminal`: TCP/proxy setup, TLS engine, certificate trust and hostname verification, SSTP HTTP setup, encrypted record I/O.
   - `SstpClient`: SSTP call negotiation, echo/control messages, compound MAC, disconnect/abort.
   - PPP clients: LCP, PAP/CHAP/MS-CHAPv2/EAP-MSCHAPv2, IPCP and IPv6CP.
   - `IPTerminal`: VPN TUN, DNS, IPv4/IPv6 addresses, included/excluded routes and per-app routing.
   - `IncomingManager` and `OutgoingManager`: PPP/SSTP framing and TUN packet transfer.
6. **Status and diagnostics**
   - `NetworkObserver` publishes assigned tunnel IP, TLS/routing diagnostics and network changes.
   - `SstpVpnService` publishes live/persisted traffic; Detail and Status screens consume the service's state and counters.
   - `SplitRoutingSettings.applySstp` supplies the bypass CIDRs to the SSTP service; the TUN route planner handles Android 13+ exclusions and the API 24–32 complement path.

## Findings and changes on this branch

### Fixed: manual SSTP path did not use the DNS-over-HTTPS resolver

Auto Mode resolved the SSTP hostname using `SstpHostResolver`, but the manual Detail connection path did not. Manual connects could therefore still fail on poisoned system DNS while Auto Mode used the resolved IP.

**Change:** manual connections now resolve using the same resolver before starting the service, preserve the hostname for TLS identity/SNI, and write the resolved address to `HOME_HOSTNAME_IP`.

### Fixed: stale resolved IP could survive a manual server change

The Auto Mode path overwrote `HOME_HOSTNAME_IP` on every attempt, including with an empty value. The manual path previously did not write this preference, so a previous Auto Mode address could be reused for a different server.

**Change:** manual connection always overwrites the preference with the current resolution or an empty string. An attempt-generation guard prevents a late DNS result from starting a tunnel after the user cancels or changes the server.

### Fixed: SSTP transport socket was protected too late

`SSLTerminal` called `VpnService.protect(socket)` only after TCP connect, TLS handshake and SSTP HTTP setup. That is too late when another VPN is already active: the initial SSTP transport connection may be routed into the existing VPN.

**Change:** the socket is now protected before its TCP connect (including the proxy socket path), and a failed `protect()` result fails closed. The socket is assigned to the owner field before connect so setup failure cleanup can close it.

### Fixed: missing Android 14+ special-use foreground-service subtype

The app targets SDK 37 and the SSTP VPN service declares `foregroundServiceType="specialUse"`, but its manifest did not declare `android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE`. The sibling SoftEther service already declares this property.

**Change:** the SSTP service manifest now declares the subtype as `vpn`, matching the service's actual foreground use.

### Fixed: Auto Mode did not carry excluded applications into SSTP

Manual SSTP populated `ROUTE_EXCLUDED_APPS` from the app's excluded-app table, while Auto Mode explicitly wrote an empty set. That made the same SSTP tunnel apply different per-app routing depending on how it was started.

**Change:** Auto Mode now reads the same excluded-app table and passes that package set to the SSTP service. The module continues to filter the app's own package before applying disallow rules.

### Fixed: proxy mode no longer performs an unnecessary direct DNS lookup

The SSTP transport ignores `HOME_HOSTNAME_IP` when an HTTP proxy is enabled and asks the proxy to connect to the original hostname. Resolving the target directly first was unnecessary and could disclose the destination outside the configured proxy path.

**Change:** manual and Auto Mode now skip system DNS/DoH resolution when the SSTP proxy setting is enabled, and the stored address is overwritten with an empty value for that attempt.

### Hardened: public DNS answer validation

The resolver rejected private, loopback, link-local and multicast addresses, but convenience flags alone do not reject all special-purpose IPv4 ranges.

**Change:** shared CGNAT, IETF protocol assignment, documentation, benchmarking, deprecated relay and reserved ranges are now rejected. Unit coverage was added for these ranges.

### Improved: CI coverage

The app unit-test task does not execute sibling library-module tests. The Android CI workflow now explicitly runs `:sstpClient:testDebugUnitTest` with routing-core and SoftEther tests.

## Second-pass hardening (2026-12-12)

### Fixed: network-observer startup/teardown race

The VPN network callback could run before `SSLTerminal` was attached or after it had begun teardown. A forced non-null access to `bridge.sslTerminal` could crash the callback thread.

**Change:** the observer now safely ignores callbacks until a valid TLS session exists. It also overwrites the connected-IP preference with an empty value when the current network has no usable assigned address, rather than retaining an old session's IP.

### Fixed: IPv6 ULA misreported as a public assigned address

Java's `InetAddress.isSiteLocalAddress()` does not classify IPv6 Unique Local Addresses (`fc00::/7`) as site-local. The previous filter could therefore display a locally generated ULA as if it were a public server-assigned IPv6 address.

**Change:** introduced a pure address policy that rejects unspecified, loopback, link-local, multicast and ULA IPv6 values. JVM tests cover those cases and a public IPv6 example.

### Fixed: Quick Settings Tile could reuse a stale resolved IP

The Tile starts the service without the app-side resolver. It previously reused `HOME_HOSTNAME_IP` from an earlier network, which could point to an obsolete address after Wi-Fi/mobile-network changes.

**Change:** a Tile-initiated connect now clears the cached resolved IP before starting the service. The stack resolves the saved hostname afresh. This prevents stale-IP dialing; unlike the app's manual/Auto Mode path, Tile reconnect still relies on Android's system DNS rather than DoH.

### Hardened: hostname and port validation

The previous hostname validator rejected header-injection characters but still accepted malformed DNS labels (empty labels, labels longer than 63 characters, and labels beginning or ending with a hyphen). It also accepted TCP port zero, which is not a usable remote SSTP/proxy destination port.

**Change:** hostname validation now checks DNS label boundaries and rejects underscores; SSTP and proxy ports must be in 1..65535. Unit tests cover malformed labels and injection cases.

## Recommended next engineering gates

These are deliberately retained as explicit follow-up tasks rather than claimed as completed:

1. **Service-boundary DNS resolver:** move hostname resolution into the SSTP module/service so manual, Auto Mode, Tile and service restarts share one resolver policy. Preserve hostname-based SNI/certificate verification and bypass direct destination DNS when an HTTP proxy is configured.
2. **Underlying-network migration:** test and, if needed, implement a controlled reconnect policy for Wi-Fi/mobile handover. The current observer reports the VPN network; it is not yet a full underlying-network migration controller.
3. **TLS policy UX:** keep certificate and hostname verification enabled by default; add a clear warning and diagnostics when a user disables verification. Never silently disable validation to make a server connect.
4. **Credential/log hygiene:** verify that passwords, proxy credentials, challenge responses and authentication material are never written to logs or diagnostic exports.
5. **Protocol state-machine tests:** add deterministic tests for SSTP call connect/abort/disconnect, PPP LCP negotiation, PAP/CHAP/MS-CHAPv2/EAP-MSCHAPv2, IPCP/IPv6CP and retry cancellation.
6. **Leak and lifecycle instrumentation:** add tests proving transport sockets are protected before connect, TUN is closed on every terminal path, DNS does not escape unexpectedly, and no stale controller can close a newer session.
7. **Real endpoint matrix:** run repeatable tests against a known-good MS-SSTP server across API 24–25, 26–32, 33+, IPv4-only/dual-stack, proxy/no-proxy, custom CA/default CA, and both app- and Tile-started sessions.

## Existing safeguards confirmed during review

- SSTP port selection is independent from OpenVPN TCP/UDP and SoftEther TCP/UDP ports.
- Port provenance distinguishes explicit, default and unknown; unknown is not silently converted into 443.
- TLS hostname verification uses the original hostname even when the socket target is a resolved IP.
- The SSTP service publishes CONNECTED only after the TUN descriptor has been established.
- Service session generations prevent stale asynchronous teardown from stopping a newer connection.
- TLS/HTTP setup has bounded connect, read, header-size and overall setup deadlines.
- The TUN route planner has separate Android 13+ and API 24–32 handling.
- The app's own package is excluded from the excluded-app disallow list to avoid blocking the app's own management traffic.

## Additional path requiring device validation

- The Quick Settings tile starts `SstpVpnService` directly using the last saved module preferences. It does not run the app-side DoH resolver itself; it relies on the last saved `HOME_HOSTNAME_IP` or the system resolver. This is acceptable for a reconnect to the same saved profile in ordinary conditions, but a stale address after network/server changes can still make tile reconnect fail. A future service-boundary resolver would remove this remaining split path.
- Auto Mode and manual mode now both pass the excluded-app table to the service. The tile intentionally reuses the currently stored profile and its existing routing preferences.

## Test coverage and remaining validation

Existing repository tests cover SSTP port presentation, Room migration and persistence, source parsing, and the pure DNS resolver contract. The module itself has limited JVM test coverage for its protocol state machines; TLS/PPP/SSTP interoperability still needs device/server validation.

The current branch's Android CI run is the authority for compilation and unit-test status. A passing CI run does not replace a real connection test against a known MS-SSTP endpoint. Device validation should include:
- manual connect and disconnect;
- Auto Mode connect, retry and teardown;
- switching from an already-active VPN;
- DNS poisoned/unavailable and resolver fallback;
- proxy mode and custom certificate mode;
- IPv4-only and dual-stack servers;
- split routing and excluded applications;
- API 24–25, API 26–32, API 33+, including foreground-service behavior.

No APK has been declared device-verified by this audit. No release, merge, or main-branch change is part of this work.

## Third-pass deep protocol and TLS review (2026-12-12)

### Fixed: TLS delegated-task state was not handled

The SSLEngine handshake loop handled NEED_WRAP and NEED_UNWRAP, but treated every other state as an implementation error. Providers can return NEED_TASK when certificate-path validation or other TLS work must be executed through delegated tasks. On those providers the connection could fail even with a valid server certificate.

**Change:** the handshake loop now drains and runs all delegated tasks whenever the engine reports NEED_TASK, and fails with an explicit TLS exception if the provider reports the state without supplying a task.

### Fixed: HTTP success detection accepted incidental 200 text

The proxy CONNECT and SSTP HTTP setup previously used substring checks for 200. A non-success response whose reason phrase or other text happened to contain 200 could be mistaken for a successful tunnel setup. Proxy authentication failures were also checked only for 403, not the standard 407.

**Change:** added a small, pure HTTP/1.0 and HTTP/1.1 status-line parser. Both handshake stages now require an explicit numeric status token equal to 200; proxy 401, 403 and 407 responses are reported as authentication failures. Unit tests cover valid responses, malformed lines, and misleading reason phrases.

### Hardened: custom CA directory and stream lifecycle

The custom-CA loader used force-unwrapped URI and DocumentFile values, and could throw if the directory permission had been revoked or a selected file could not be opened. Certificate input streams were not guaranteed to close on parse errors, and an empty directory could silently create an unusable trust store.

**Change:** invalid/missing directories, listing/open failures, malformed certificates and empty certificate directories now fail closed with a certificate diagnostic. Each opened stream is closed with use, including exceptional paths. This does not weaken default platform trust or silently fall back to it when custom trust was explicitly selected.

### Confirmed TLS policy defaults

The Verify Hostname preference now displays an in-place security warning when the setting is reviewed, while retaining the existing enabled-by-default behavior.

- SSL_DO_VERIFY defaults to true.
- Default trust uses the platform SSL context and Android network security configuration.
- When custom certificates are explicitly selected, the configured trust store is used instead of silently falling back to platform roots.
- Hostname verification remains a separate setting from certificate-chain validation. Disabling it is a security downgrade and must remain an explicit advanced choice; it is not required for IP pre-resolution because the original hostname remains the TLS peer identity.

### Remaining TLS and protocol gates

- The Verify Hostname setting now displays a persistent warning that disabling it removes server identity checks and can expose credentials to an impersonated server. A separate confirmation dialog remains a possible UX improvement.
- Verify custom SNI interaction with hostname verification and document the expected identity rules.
- Add instrumented TLS tests using a local test server for trusted CA, untrusted CA, hostname mismatch, expired certificate, custom CA, proxy CONNECT and TLS provider NEED_TASK.
- Add PPP/SSTP golden-vector tests for MS-CHAPv2 challenge/response, authenticator response and MPPE key derivation. The existing implementation uses the expected MS-CHAPv2 SHA-1/MD4/DES construction, but interoperability still requires known test vectors and a real endpoint.
- Audit remaining state-machine edges and data-plane close semantics under cancellation, socket EOF, renegotiation and network handover.

## Fourth-pass resolver and CI follow-up (2026-12-12)

### CI finding: status-parser test expectation corrected

The first CI run after adding the HTTP status parser failed one unit test. The parser correctly returned 500 for `HTTP/1.1 500 Error mentioning 200`; the test had incorrectly expected null. The assertion now explicitly expects 500, ensuring that an incidental 200 in the reason phrase cannot turn a 500 response into a successful CONNECT.

### Resolver hardening: cancellation and strict A-record parsing

- DNS-over-HTTPS lookup now rethrows coroutine CancellationException instead of swallowing cancellation as a generic network failure.
- DoH A-record data is now parsed as strict dotted-decimal IPv4 without calling InetAddress.getByName on untrusted response text. This avoids triggering a second system DNS lookup while parsing a DoH response.
- IPv4 literals must contain exactly four decimal octets in the 0..255 range; malformed dotted values are not treated as address literals.
- Added tests for malformed literals, hostname-looking A-record data, out-of-range octets and poisoned answers.

### Still open: resolver execution boundary

The resolver still lives in the app layer and is called by manual connect and Auto Mode before the SSTP service starts. The Quick Settings Tile and service restart path do not share it. System DNS is synchronous and has no strict cancellation deadline, and the DoH requests are blocking HttpURLConnection calls with per-operation timeouts. Moving the policy to the SSTP service boundary remains the preferred architecture, but must account for VpnService.protect(), the active underlying network and avoiding DNS/DoH traffic through an existing VPN. Do not move it blindly into SSLTerminal without designing that routing boundary.

### CI status note

Run 1286 failed because of the incorrect test expectation described above; the app's ProDebug unit-test task completed successfully, while the dedicated SSTP test task failed that one assertion. The assertion was corrected in commit e76957067d7db743c58b194a4d45fb69df434d10. Follow-up CI runs were started for the corrected test and the additional resolver tests; their results must be checked before calling the branch green.

### Additional DoH response hardening

- DoH query hostnames are URL-encoded before being placed in the query string.
- Automatic redirects are disabled for the fixed HTTPS resolver endpoints so the request cannot silently move to an unexpected host or scheme.
- A response that fills the configured body limit and contains further bytes is rejected rather than parsed as a truncated JSON document.
- A non-zero DNS JSON Status is rejected even if an Answer array is present.
- Added a unit test for a failed DNS status carrying a syntactically valid A record.

These are parser/request hardening changes only. They do not solve the architectural issue that the resolver is app-scoped, system DNS can block synchronously, and DoH requests are blocking I/O. That remains an explicit service-boundary design task.

### MS-CHAPv2 parser hardening

The MS-CHAPv2 implementation copied the received CHAP challenge into a fixed 16-byte buffer without first checking its length. A short challenge could leave zero-filled bytes in the challenge buffer, while an oversized value was silently truncated. Both CHAP-MSCHAPv2 and EAP-MSCHAPv2 paths now reject any server challenge that is not exactly 16 bytes and report a protocol parsing failure instead of deriving a response from malformed input. A JVM unit test covers 0, 15, 16 and 17-byte inputs.

### Diagnostic log lifecycle fix

The service previously replaced its LogWriter when starting a new session without closing the previous output stream. If the user disabled log saving between sessions, the previous writer could also remain attached and continue receiving reports. The service now closes and clears the previous writer on every new session, then creates a fresh writer only when log saving is enabled. Directory/provider failures are handled as a log I/O diagnostic rather than crashing service startup. LogWriter serializes direct writes and close, makes close idempotent, ignores late reports after closure, and treats storage I/O errors as best-effort logging failures rather than allowing them to crash the VPN service. JVM tests verify repeated close, post-close writes and a failing storage stream.


## Fifth-pass PPP/authentication and data-plane review (2026-12-12)

### Confirmed coverage gap: MS-CHAPv2 is not yet proven against RFC 2759 vectors

The existing MS-CHAPv2 unit test validates only that the server challenge has exactly 16 bytes. Source review confirms the implementation performs the expected broad sequence (SHA-1 challenge hash, MD4 password hash, DES response, authenticator response and MPPE master/session-key derivation), but there are no known-answer tests proving the byte-level results.

**Required before declaring crypto interoperability:** add RFC 2759 known-answer tests for the canonical User/clientPass vector, including ChallengeHash, NT-Response, AuthenticatorResponse and the derived MPPE key material. Refactor the calculations into deterministic internal functions that accept fixed peer/server challenges; retain SecureRandom only at the production challenge-generation boundary. Also test username/domain handling explicitly: RFC challenge hashing uses the username without the Windows domain prefix, so inputs such as `DOMAIN\\User` must be normalized consistently with the credential UI and server expectations. Do not change credential normalization until the app's accepted username formats are traced end-to-end.

### Robustness finding: malformed CHAP algorithm option takes an exception path

`LCPClient.tryCreateServerNak()` throws `NotImplementedError` when a peer sends a CHAP authentication option whose algorithm field is not exactly one byte. This is not an app crash escaping the service's coroutine exception handler, but it turns a malformed/unsupported peer option into the generic unexpected-error teardown rather than a controlled PPP negotiation rejection.

**Recommended correction:** validate the CHAP option length and algorithm as protocol input, return an appropriate Configure-Reject/Configure-Nak or a typed negotiation failure, and add tests for empty, truncated, oversized and unsupported CHAP algorithm values. Avoid throwing `NotImplementedError` for untrusted network input.

### Authentication response parsing notes

- MS-CHAPv2 server challenge length is now checked on both CHAP and EAP-MSCHAPv2 paths before fixed-buffer copying.
- The authenticator response verifier currently rejects messages shorter than the expected 42-byte `S=<40 hex chars>` value and compares the first 42 bytes. It should receive explicit tests for malformed prefix, wrong hex case/length, appended RFC extension text and a correct RFC vector before any parser tightening; RFC success messages may carry additional text after the authenticator response.
- EAP-MSCHAPv2 request parsing relies on a frame-length assertion before reading opcode/identifier/length. Add malformed EAP length tests and ensure malformed peer frames produce a protocol error rather than relying on debug assertions.
- PAP credential transmission remains protected by the TLS tunnel, but credential/log hygiene should be verified with automated log-capture tests rather than source inspection alone.

### Data-plane review: current positive findings and remaining tests

- Outgoing packet framing selects PPP IPv4/IPv6 protocol from the IP version nibble and counts payload bytes only after a packet has been accepted for framing.
- Incoming parsing now confines each parser to the declared SSTP frame boundary and rejects undersized DATA/control frames before reading their inner headers. This is an important defense against cross-frame parser desynchronization.
- The incoming DATA path still needs fuzz/property tests for declared lengths at boundaries, truncated PPP headers, unknown protocol IDs, malformed IPv4/IPv6 payload lengths and concatenated valid+invalid frames.
- The outgoing path assumes the TUN descriptor supplies a packet with at least a complete IP header and that the negotiated MTU fits the TLS application buffer. Add explicit invariants/tests for minimum packet length, IPv4 IHL/total length, IPv6 payload length, and buffer capacity so a future MTU or provider change cannot turn malformed input into a buffer exception.
- The PPP Echo Request currently uses a fixed ASCII payload. This is not a confidentiality issue, but interoperability tests should verify Echo-Reply matching, identifier handling, peer silence timeout and timer cancellation on teardown.
- IPv6CP timeout is intentionally treated as IPv4-only fallback. Validate this with servers that silently ignore IPv6CP, explicitly reject it, and negotiate a valid interface identifier; ensure an IPv6CP response arriving after fallback cannot affect the established IPv4 session.

### Status

This pass adds findings and test requirements to the audit report only. It does not alter production behavior. The last verified CI run for commit `bbef7d3240b7d96f5aae31f31498056be4de58a1` completed successfully. The next implementation pass should prioritize deterministic RFC 2759 tests and controlled handling of malformed LCP authentication options, then add packet-parser property tests.


## Sixth-pass implementation: malformed LCP CHAP algorithm option

Implemented on `audit/sstp-module-wiring`:

- Added `isValidChapAlgorithmField()`, requiring exactly one algorithm octet for CHAP authentication options.
- `LCPClient.tryCreateServerReject()` now includes a malformed CHAP authentication option in Configure-Reject, preserving the original option order.
- Removed the `NotImplementedError` path for malformed CHAP algorithm field lengths. Valid but unsupported algorithms continue through the existing authentication fallback/Configure-Nak negotiation path.
- Added `LCPChapOptionValidationTest` for zero-, one- and two-octet fields.

This is a targeted hardening change. It does not yet establish full LCP parser safety: malformed option lengths and truncated option payloads must also be fuzzed at the frame/option parser boundary, because those are decoded before LCPClient policy handling.

## Seventh-pass implementation: bounded PPP/LCP option parsing

The previous LCP CHAP validation ran after option decoding, leaving malformed option headers and lengths able to fail earlier in the parser. This pass hardens that lower boundary:

- Option headers now require two available bytes, the expected option type, a declared length of at least two bytes, and a payload fully contained in the current bounded frame.
- Option packs reject negative/oversized declared lengths, truncated one-byte tails, and options that make no forward progress or consume a different number of bytes than their declared/decoded length.
- Unknown options remain supported when their declared payload is complete.
- LCP MRU options must have their exact four-byte wire length; LCP authentication options must include the complete two-byte protocol field before any read.
- Malformed wire input now raises the module's ordinary `ParsingDataUnitException`, allowing the existing incoming parser error path to report a protocol parsing failure instead of relying on `AssertionError`.

Added JVM coverage for empty option lists, zero/one-byte option lengths, oversized and truncated options, malformed MRU/authentication options, and a valid CHAP option followed by a valid unknown option.

This pass deliberately does not yet claim every PPP frame parser is hardened. The common PPP frame header and the individual PAP/CHAP/EAP/IPCP/IPv6CP option decoders still need the same bounded-length review. The current CI run must pass before this parser change is considered verified.

### Additional PPP frame-header validation

The same exception-path issue existed one level below the option parser: the common PPP frame header used `assertAlways` for the SSTP DATA type, PPP HDLC/protocol fields and both declared lengths. Because `AssertionError` is not caught by the incoming parser's `catch (Exception)`, malformed control frames could bypass the intended `ERR_PARSING_FAILED` reporting path.

The common PPP frame decoder now validates:
- the complete fixed header is available;
- the outer packet is SSTP DATA;
- the declared SSTP frame length is at least the full PPP control header and exactly matches the bounded frame bytes;
- the PPP HDLC header and expected protocol/code match;
- the embedded PPP length equals the SSTP frame length minus the eight-byte SSTP/HDLC/protocol prefix.

Invalid values raise `ParsingDataUnitException`. Added tests for a valid minimal LCP frame, truncated header, wrong SSTP packet type, too-short outer length and inconsistent embedded PPP length.

This hardens the shared PPP control-frame boundary, but SSTP control-packet and attribute decoders still contain assertion-based validation and remain a separate follow-up. CI must pass on the latest branch head before this pass is marked verified.

### Fixed-size IPCP/IPv6CP option length checks

A follow-up review of the shared option decoder found that fixed-size IPCP address and IPv6CP interface-identifier options also needed to compare their declared wire length with their fixed payload size. Both now reject a mismatched length before reading the payload. The shared option-pack boundary additionally requires the number of bytes consumed to equal both the declared option length and the decoded option's actual length. Added malformed-length tests for both option families.

## Eighth-pass implementation: SSTP control, attribute and authentication-frame bounds

The previous CI run exposed a compile error from one stale `assertAlways` reference in the LCP option decoder. That reference has been replaced with the module's normal parse exception, and the next parser layers were reviewed rather than stopping at the first green compile.

Changes in this pass:
- SSTP control packet headers now validate minimum header availability, packet type, declared length and expected message type. The decoder temporarily bounds the ByteBuffer limit to the declared control-packet end and verifies that each message parser consumes exactly that packet before restoring the caller's limit.
- Fixed-size Call Connect Request/ACK/Connected messages and no-attribute messages validate exact lengths and attribute counts.
- Terminate messages validate their optional Status Info count and exact aggregate length.
- SSTP attribute headers validate reserved byte, ID, minimum length and payload availability. Fixed-size protocol-ID and crypto-binding attributes validate exact lengths; Status Info validates its allowed variable payload size. Reserved bytes in Status Info and crypto-binding attributes must be zero.
- LCP data-holding, Protocol-Reject and Magic-Number frames reject missing fixed fields and invalid payload sizes without assertion-based parse failures.
- PAP Authenticate-Request validates both length-prefixed credential fields and rejects trailing/missing bytes. PAP ACK/NAK validates its optional length-prefixed message.
- CHAP value/name fields validate the value length and remaining name bytes. CHAP message fields require exact bounded payload length.
- EAP Request/Response requires its type byte and exact type-data length; EAP Success/Failure rejects unexpected payload.
- Added unit tests for malformed PAP, CHAP, EAP and SSTP control/attribute frames.

The existing IncomingManager already confines each incoming frame to its declared frame boundary before dispatch. The new parsers now add their own internal length checks within that boundary; the SSTP control decoder adds a second packet-local limit so an attribute cannot consume bytes belonging to a following packet.

CI run 1338 failed at compilation because the LCP decoder retained one removed import reference. This was identified from the exact compiler output and fixed. The eighth-pass changes are not considered verified until a fresh CI run completes successfully.

## Ninth-pass implementation: validate IP datagrams before TUN injection

The incoming SSTP DATA path previously checked the SSTP/PPP envelope and minimum DATA frame size, but forwarded the IP payload to Android's TUN without validating the inner IP header. A malformed or truncated remote payload could therefore be counted as received traffic and passed to the TUN.

Added `isValidIPDataFrame` and wired it into the incoming IPv4/IPv6 path before any TUN write:
- IPv4 requires version 4, a minimum 20-byte packet, IHL of at least 20 bytes and no larger than the packet, and a Total Length exactly matching the PPP payload.
- IPv6 requires version 6, a complete 40-byte base header, and Payload Length matching the actual payload. Zero-length payload is accepted only as an exactly 40-byte base header; IPv6 jumbograms are not supported by this MTU-bounded path.
- Protocol and frame bounds are checked before absolute ByteBuffer reads.
- Invalid packets report `ERR_INVALID_PACKET_SIZE`, terminate the incoming session path, and are neither injected into TUN nor counted as received traffic.
- Added tests for minimal valid IPv4/IPv6 packets, bad IP versions, IPv4 IHL/Total Length errors, truncated IPv6 and payload-length mismatch.

This intentionally validates structural framing only; it does not attempt to validate IPv4 header checksums or transport-layer checksums. Those checks are not required for safe TUN framing and are generally handled by the IP stack.

### Bidirectional IP framing and TUN EOF handling

The same datagram validator is now shared by both directions. Outgoing packets read from Android's TUN are checked for IPv4/IPv6 version and internal length consistency before SSTP encapsulation; malformed packets are not sent or counted as outbound traffic. Empty TUN reads are ignored safely.

`IPTerminal.readPacket` now handles a missing stream and EOF without attempting to set a ByteBuffer position to -1. It returns an explicit byte count, and the retrieval coroutine exits on EOF rather than publishing an invalid packet buffer. This is a defensive lifecycle fix; device-level shutdown ordering still needs runtime validation.

### Additional control-parser boundary checks

A second pass corrected the SSTP control-header availability calculation so the declared packet length is compared against the bytes remaining after the first four header bytes. The packet end is also checked against the original ByteBuffer limit before narrowing the limit. This ensures truncated declared control packets fail with `ParsingDataUnitException`, not a ByteBuffer limit exception.

Call Connect NAK now requires at least one Status Info attribute and bounds the attribute count by the minimum legal Status Info size before iterating. Added tests for a declared packet extending beyond its bounded input and non-zero reserved bytes in Status Info.

## Tenth-pass implementation: EAP-MSCHAPv2 parsing and RFC 2759 cryptographic vector

The EAP-MSCHAPv2 handler previously read its embedded opcode, identifier and length fields without first checking that the EAP type-data contained a complete inner packet. It also used assertions for the inner length and identifier. The new pure parser rejects truncated headers, lengths below the four-byte inner header, and any declared/actual length mismatch. Challenge, Success and Failure identifiers are now checked with controlled parse errors, and unknown inner opcodes are reported explicitly. Malformed CHAP value/name fields are converted to an authentication parse error instead of escaping the handler.

MS-CHAPv2 cryptographic operations were extracted into deterministic functions for challenge hash, NT-Response, Authenticator Response and Master Key. Production still generates the peer challenge with `SecureRandom`; the deterministic functions make byte-level RFC verification possible without weakening production randomness.

Added the RFC 2759 Section 9 known-answer test using the published `User` / `clientPass` vector. It checks PasswordHash, PasswordHashHash, Challenge, NT-Response, Authenticator Response and Master Key. This test is particularly important because it exercises the in-house MD4 implementation, DES key parity expansion and SHA-1 derivation together.

Server Success-message validation now requires the exact 42-byte `S=` authenticator response and permits only the RFC-style optional ` M=` printable-text suffix. Arbitrary trailing bytes and malformed suffixes are rejected. Unit tests cover both accepted forms and malformed extensions.

CI must pass before these changes are considered verified. Username/domain normalization and end-to-end credential interoperability remain explicit follow-up items; the RFC vector uses a simple username without a Windows domain prefix.

### Outgoing EOF shutdown propagation

A final lifecycle check found that returning from the TUN reader on EOF could leave the sender coroutine suspended forever on the rendezvous channel. The retrieval side now closes the channel on EOF from either alternating buffer path, and the sender uses a close-aware receive so it exits cleanly. Explicit service cancellation remains idempotent because closing an already-closed channel is safe.

The authenticator-response parser also compares the 40 hexadecimal digits case-insensitively, as hexadecimal notation permits, while keeping the `S=` field marker and optional ` M=` delimiter exact. Tests cover lowercase hexadecimal success responses.

### RFC username/domain handling

The RFC 2759 challenge-hash input now strips a Windows `DOMAIN\\Username` prefix and hashes only the username component, while the CHAP response Name field continues to carry the configured username as supplied. The RFC vector test also confirms that `DOMAIN\\User` and `User` produce the same ChallengeHash.


## Eleventh-pass implementation: EAP-MSCHAPv2 Success response framing

A targeted review of the completed EAP-MSCHAPv2 authentication exchange found that the client acknowledged a verified MS-CHAPv2 Success by sending only the one-byte Success opcode in the EAP type-data. EAP-MSCHAPv2 carries an embedded four-byte MS-CHAPv2 header even for this terminal response: opcode, MS-CHAPv2 identifier, and a two-byte length equal to four. Omitting the identifier and length produced a malformed response and could cause otherwise-correct EAP authentication to fail at the peer.

**Change:** added a pure response builder that emits the complete four-byte inner Success packet and reuses the identifier from the matched MS-CHAPv2 challenge. Added a unit test asserting the exact wire bytes (03 07 00 04 for identifier 7).

This fix is isolated to the EAP-MSCHAPv2 acknowledgement frame; it does not alter CHAP-MSCHAPv2 framing or the cryptographic derivation. CI run 1409 was triggered for the new head and must complete before this change is considered verified. Device/server interoperability remains outstanding.


### CI follow-up: unsigned PPP protocol number assertion corrected

CI run 1410 compiled the app and completed the app unit-test task successfully, then failed one SSTP JVM test: `LCPOptionPackValidationTest.acceptsValidChapAndUnknownOptions`. Inspection showed the parser correctly retained the CHAP protocol field as a Kotlin `Short`; the test compared it to the unsigned 16-bit literal `0xC223` using signed `Short.toInt()`, yielding a negative value. This was a test expectation bug, not a parser defect. The assertion now masks the promoted value with `0xFFFF` before comparing the unsigned PPP protocol number. No production parser behavior was changed. A fresh CI run is required to verify the correction and the EAP-MSCHAPv2 response framing change together.

## Twelfth-pass implementation: preserve coalesced TLS application data

A TLS record can contain the SSTP HTTP 200 response header followed immediately by the first SSTP frame bytes. The HTTP setup parser previously stopped at the header delimiter but discarded the remaining decrypted bytes. This could desynchronize the SSTP stream when the server coalesced the first frame with its HTTP response.

**Change:** `SSLTerminal` now stores bytes remaining after the HTTP header in `PendingApplicationData`. The normal receive path drains these bytes before calling `SSLEngine.unwrap()`, preserving the original byte order and the existing read-buffer contract. The pending-data holder rejects overwriting unconsumed bytes and supports partial drains when the caller's destination has insufficient capacity.

Added JVM tests for:
- preserving the bytes after the HTTP delimiter in order across successive reads;
- retaining the remainder when a destination can only accept part of the pending stream;
- appending pending bytes after already-unread destination bytes without overwriting them;
- rejecting a second store while prior bytes remain unconsumed.

The first test commit required a follow-up correction to keep the HTTP CRLF delimiters as actual carriage-return/line-feed characters in the test fixture. The final test file was re-fetched and verified after that correction.

### Verification

- Branch: `audit/sstp-module-wiring`
- Code/test commit verified by CI run 1550: `9ece1bfec77949925b475f7458d3a2f2315c0bbf`
- Android CI run 1550: **success**.
- The CI job completed the Unit tests and the dedicated split-routing/SSTP/SoftEther unit-test step successfully, compiled Android instrumentation tests, and built the Pro Debug and Release APK outputs.
- This is CI/build verification only. It does not establish a live SSTP connection or prove interoperability against a real server/device.

### Follow-up gates retained

- Add instrumented TLS tests for trusted/untrusted CA, hostname mismatch, expiry, custom CA, proxy CONNECT and provider delegated-task behavior.
- Add deterministic stream/record tests for partial TLS records, multiple SSTP frames in one TLS read, peer EOF and TLS `close_notify`.
- Continue reviewing encrypted-buffer growth and malformed-frame fuzz/property coverage.
- Keep API 24–25, 26–32 and 33+ device/server matrix validation outstanding.

## Thirteenth-pass implementation: IPv6CP interface-identifier negotiation

A standards review against RFC 5072 §4.1 identified additional IPV6CP edge cases beyond the local random identifier bit handling.

**Changes:**
- Randomly generated 64-bit interface identifiers clear the U/L bit (bit 6 in canonical bit numbering; mask 0x02 in the first octet) and remain non-zero.
- A peer Configure-Request carrying a zero or duplicate interface identifier receives a Configure-Nak with a non-zero suggestion distinct from the local identifier and the peer's rejected value.
- The suggestion is cached for retransmissions of the same Configure-Request, avoiding a changing NAK value for an identical retransmitted request.
- If the peer omits the Interface-Identifier option, a Configure-Nak appends a suggested identifier once. A retransmission with the same Configure-Request identifier receives the same NAK; a subsequent new Configure-Request that still omits the option is accepted without another identifier NAK, following RFC 5072's interoperability rule.
- A received Configure-Nak suggestion is adopted only when it is non-zero, differs from the current local identifier, and differs from the previous Configure-Nak suggestion. Repeated suggestions cause a fresh local identifier to be generated.
- A Configure-Nak without the required Interface-Identifier option is reported as an option error.
- Duplicate Interface-Identifier options in a single IPv6CP option pack are rejected as malformed.

Added JVM tests for U/L-bit normalization, zero and duplicate identifier validation, repeated Configure-Nak suggestions, malformed option lengths and duplicate Interface-Identifier options.

### Verification status

- Previous head `e2168ee712e36d8607bf8490fbb6dd3cf713e2f7` passed Android CI run 1584 (`build-pro`).
- The latest IPv6CP negotiation changes are on the audit branch and are awaiting Android CI run 1595.
- RFC reference: RFC 5072 §4.1, Interface Identifier.
- No live endpoint interoperability test has been performed for these IPv6CP edge cases.

## Fourteenth-pass implementation: protocol state, IPv6 activation and PPP parser hardening

### IPv6CP and IP-layer activation
- Track IPv6CP Opened state explicitly. A random non-zero local IID no longer acts as a false signal that IPv6CP succeeded.
- Build IPv6 interface addresses and routes only after successful IPv6CP negotiation.
- If IPv6CP is skipped and IPv4 is disabled, fail the connection rather than establishing an empty tunnel.
- Use IPv6-compatible fallback DNS resolvers for IPv6-only tunnels; custom DNS is applied independently of IPv4.
- Classify LCP Protocol-Reject by the rejected PPP protocol. Only rejection of IPv6CP permits IPv4 fallback; unrelated protocol rejection remains fatal.
- Ignore late IPv6CP messages only when IPv6CP was actually skipped. A late reject after successful IPv6CP is no longer silently swallowed.
- Validate peer Configure-Nak suggestions against the local IID, previous suggestion and the peer's own IID. Reset the one-time omitted-option state when the peer later supplies an IID.

### PPP option parsing and ordering
- Reject duplicate instances of known singular PPP Configure options rather than silently overwriting parsed values.
- Preserve the original wire order of repeated unknown options when constructing Configure-Reject packets.
- Add tests for duplicate LCP MRU, IPCP address and IPv6CP identifier options, plus ordering of repeated unknown options.

### EAP and CHAP retransmission/state handling
- Cache the last EAP and CHAP response and replay it for an exact duplicate Request/Challenge, without re-running random challenge generation.
- Reply to EAP Notification Requests with an empty Notification Response.
- Validate EAP Success/Failure identifiers against the last Response and reject result packets while a new Request remains unanswered.
- Accept EAP Failure for a matching in-progress exchange, but accept EAP Success only after MS-CHAPv2 mutual-authentication checks complete.
- Permit legacy Nak only before the first authentication-method response; Identity and Notification exchanges do not prematurely close method negotiation.
- Ignore Identity re-query after an authentication method has started.
- Add tests for EAP/CHAP replay caches, Notification framing, result identifiers, Nak sequencing and outstanding-request gating.

### Retry and observer lifecycle
- Enforce the exact PPP Configure-Request budget: no extra request is sent after the configured count is exhausted.
- Add a five-second reporting margin to PPP and SSTP request deadlines so the retry-exhaustion result can reach the controller before its timeout.
- Guard NetworkObserver against querying an uninitialized or pre-handshake SSLEngine session.
- Clear the last displayed connected IP when the observer starts or closes, preventing stale session data.

### Verification status
- CI run 1550 passed for the TLS coalesced-data fix and its tests.
- CI run 1584 passed for the earlier IPv6CP implementation.
- CI run 1591 passed on code commit `05545ebb302252d91682e63042823e0801fe7d43`; unit tests, dedicated split-routing/SSTP/SoftEther tests, Android instrumentation compilation and APK build steps completed successfully.
- Latest code/test commit before the documentation-only commits: `646d108fe1f31ece19867f0f39e1e707944ea7ee`.
- CI run 1650 for that code/test commit was superseded and cancelled when the audit documentation was committed.
- Current branch head after the verification refresh: `7ac6340697dbe261b93e9160acc38fbe080dce5f`; CI run 1653 was pending at the time of this documentation correction.
- Earlier run 1639 passed Unit tests and the dedicated split-routing/SSTP/SoftEther test step, and was compiling Android instrumentation tests on a prior EAP revision. It is not a pass for the latest code.
- No live SSTP server/device interoperability test has been performed. TLS provider behavior, API 24–25 / 26–32 / 33+ device validation, proxy integration and malformed-frame fuzzing remain release gates.
- No changes were made to `main` or the active VPN engine.


## Sixteenth-pass lifecycle race correction (2026-12-13)

### Fixed: stale controller could stop a newly-started service session

A final generation-ownership review found that `beginSessionGeneration()` was synchronized, but `closeIfCurrent()` was not. This left a check-then-act race:

1. An old controller's cleanup reads its generation as current.
2. A new CONNECT request advances the generation.
3. The old cleanup proceeds to `close()` and calls `stopSelf()`, potentially stopping the service that now owns the new session.

**Change:** `closeIfCurrent()` now uses the same service monitor as `beginSessionGeneration()`. The generation comparison and service-stop action are therefore serialized against a new session generation transition. If the old cleanup wins the monitor first, it closes before the new session transition; if CONNECT wins first, the stale cleanup observes the changed generation and cannot stop the service.

- Source commit: `930428199a36c8f062ddc864cc2f4bd545e96225`.
- Android CI run `49085730959` passed for source commit `930428199a36c8f062ddc864cc2f4bd545e96225`; the generation-serialization correction is build-verified. The subsequent documentation-only head `c90c7baffdf0dfe212bd10b7d2843455946b48ba` also passed CI run `49085758364`.
- No change to the production VPN engine, `main`, or `feature/softether-native-engine`.

## Fifteenth-pass final audit and CI closure (2026-12-12)

### Final frame-dispatch review
- Re-reviewed `IncomingManager`, `process.kt`, `ControlPacket`, `Attribute` and `IPPacketValidation` at the final audit head.
- Confirmed each incoming SSTP frame is parsed under a ByteBuffer limit matching its declared frame length, and the aggregate receive buffer is advanced by exactly one declared frame even when a parser exits early.
- Confirmed minimum DATA, PPP control and SSTP control header sizes are checked before field access.
- Confirmed unknown PPP protocols are returned through LCP Protocol-Reject using only the current frame's information bytes.
- Confirmed IPv4/IPv6 datagrams are structurally validated before TUN injection and traffic accounting; IPv6 jumbograms are intentionally unsupported by this MTU-bounded path.
- Confirmed malformed SSTP control packets and attributes fail through bounded parse errors rather than reading into the next frame.
- Confirmed diagnostic output is best-effort and a storage I/O failure does not crash the VPN service.

### Final CI verification
- Final audit branch HEAD: `b7a1c901bef34d6637a880c1b4296e8563241243`.
- Android CI run 1655: **SUCCESS** for that exact HEAD.
- The `build-pro` job completed successfully, including the patched Hev native build verification, OpenSSL header build, unit tests, dedicated split-routing/SSTP/SoftEther tests, Android instrumentation-test compilation, SoftEther instrumentation-test compilation, and Pro Debug/Release APK build steps.
- Run: https://github.com/morteza-taheri/VpnM/actions/runs/49012118630
- Earlier run 1639 also completed successfully, but run 1655 is the authoritative final-head result.

### Audit conclusion and external release gates
The static code audit, targeted JVM test additions, Android CI build/test pipeline and final source review are complete for this branch. This is **not** a claim of successful live SSTP interoperability. A known-good MS-SSTP endpoint and physical Android devices are not available to this audit session; therefore TLS provider/device matrix, real proxy/custom-CA flows, network handover, real authentication interoperability and on-device split-routing behavior remain explicitly unverified. Malformed-frame fuzzing and long-duration soak testing also remain recommended release qualification work.

No changes were made to `main` or `feature/softether-native-engine`. No production-engine switch, merge or release was performed.


## Final audit verification refresh (2026-12-13)

- Final source correction: `930428199a36c8f062ddc864cc2f4bd545e96225` — serialize `closeIfCurrent()` with `beginSessionGeneration()`.
- Source CI run **49085730959: SUCCESS** for that exact source commit. The `build-pro` job passed unit tests, dedicated split-routing/SSTP/SoftEther tests, app and SoftEther Android instrumentation-test compilation, Pro Debug APK assembly, ARM64 Android 8+ Debug/Release APK builds, and report/artifact uploads.
- Documentation-head CI run **49085758364: SUCCESS** for `c90c7baffdf0dfe212bd10b7d2843455946b48ba`.
- Aggregated JVM report: 148 XML test suites, 1,705 tests, 0 failures, 0 errors, 1 skipped.
- CI artifact set includes unit-test reports (artifact `16664911367`), ARM64 Android 8+ Debug APK (artifact `16664492518`), and signed ARM64 Android 8+ Release APK (artifact `16664792252`).
- Extracted Debug APK SHA-256: `8d113a2c758ac8a65449ee21fac455de3f42cf68fa9782eb2f066d1036de0f77`.
- Extracted Release APK SHA-256: `213b30b39d23a7441f0fb48211d8943d4edf31bd0352cec9b413fb1f96194d9d`.
- These results close the static-source and CI verification scope for this branch. They do **not** establish live SSTP interoperability. Real-device testing with an authorized MS-SSTP endpoint remains a release gate; TLS/provider matrix, proxy/custom-CA flows, handover, authentication, data-plane, long soak and malformed-frame fuzzing remain unverified.
- No merge, production-engine switch, or changes to `main` / `feature/softether-native-engine` were performed.


## Final documentation-head CI confirmation (2026-12-13)

- Current branch HEAD: `c68179076fb72529ceb2ba12d06f2280010bf97c`.
- Android CI run `49088799951` for this exact HEAD: **SUCCESS**; `build-pro` completed successfully.
- The job passed unit tests, dedicated split-routing/SSTP/SoftEther tests, app and SoftEther instrumentation-test compilation, Pro Debug APK assembly, ARM64 Android 8+ Debug/Release APK builds, and artifact uploads.
- Aggregated JVM report remains 1,705 tests: 0 failures, 0 errors, 1 skipped.
- This closes the documentation-head CI check as well as the source CI check. It does not alter the live-device validation gate described above.


## External reference review: hoang-rio/Open-SSTP-Client (2026-12-13)

Reviewed the public fork `hoang-rio/Open-SSTP-Client`, branch `vpngate-connector`, as a read-only reference. This review does not authorize importing its implementation or replacing VpnM's SSTP stack. VpnM remains the owner of its SSTP architecture and implementation; upstream/fork code is used only for ideas and comparative review.

Repository: https://github.com/hoang-rio/Open-SSTP-Client  
Reviewed branch: `vpngate-connector` (HEAD observed during review: `2a3b7db874a7b9ffbf30d38bc4dae9db1f27b125`).

### Useful ideas to carry into VpnM

1. **Network callback isolation:** dispatch potentially expensive `LinkProperties`/status processing away from the main callback thread, while retaining API 24–25 compatibility (the Handler overload of `registerNetworkCallback` is not available on those API levels). VpnM already has related observer hardening; retain this as a regression-test requirement.
2. **Explicit VPN service integration boundaries:** keep foreground-service lifecycle, notification state, Quick Settings tile behavior and traffic-stat publication behind a well-defined service interface. Review the fork's traffic snapshot/listener concept for possible simplification, without copying its service implementation.
3. **Network diagnostics as structured state:** expose assigned tunnel addresses, DNS servers, routes and negotiated TLS parameters as structured diagnostic data, with stale values cleared on teardown or when no valid address exists. Do not let diagnostics depend on an uninitialized TLS session.
4. **Android compatibility checks as CI gates:** preserve explicit API-level tests for callback registration, foreground-service declarations and notification behavior, especially API 24–25 and newer Android foreground-service rules.
5. **Operational visibility:** consider a small, lifecycle-safe traffic snapshot API for UI consumers; counters must be tied to the active session generation and must not leak values across reconnects.

### Reference findings not adopted as implementation

The inspected fork's `SSLTerminal` still contains areas that require hardening before it could be considered a safer replacement: the direct `Socket(host, port)` path has no explicit connect timeout in the reviewed code; the HTTP proxy CONNECT response is accumulated byte-by-byte without an evident header-size bound or read deadline in that path; and the TLS handshake loop's state handling should be checked against all SSLEngine states and provider behavior. These observations reinforce the existing VpnM hardening direction; they are not claims that the entire fork is defective.

### Decision

- Continue developing and testing VpnM's existing SSTP implementation; do not replace it with this fork.
- Do not copy or merge code from the fork wholesale. Any future borrowed idea must be independently designed, implemented in VpnM, covered by tests and reviewed for licensing/attribution implications.
- Keep this work isolated on `audit/sstp-module-wiring`. No merge to `main`, no production-engine switch and no changes to `feature/softether-native-engine`.
- The next engineering focus remains VpnM's own open gates: service-boundary DNS/network policy, controlled underlying-network handover, TLS and credential/log policy, protocol state-machine coverage, lifecycle/leak instrumentation, and real endpoint/device interoperability.


## Service-boundary DNS and network-path source audit (2026-12-13)

This section records a source-level review of the current VpnM integration. It is an audit finding and implementation gate, not a claim that DNS leakage or a routing failure has been reproduced on a device.

### Observed call paths

- Manual SSTP connection in `app/src/main/java/vn/unlimit/vpngate/activities/DetailActivity.kt` calls `SstpHostResolver.resolve()` before it requests teardown of an active SoftEther session. The resolved address is then stored in `HOME_HOSTNAME_IP` before starting `SstpVpnService`.
- Auto Mode in `app/src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt` also resolves the SSTP hostname before dispatching the protocol-specific connect path. The result is passed to `connectSstp()` and persisted in the same preference.
- `SstpHostResolver` currently tries `InetAddress.getAllByName()` first, then uses ordinary `HttpURLConnection` to two DoH endpoints. Both operations use the process/default network; neither accepts an explicit Android `Network` or a service-owned network policy.
- `SSLTerminal` correctly separates the TCP socket target from TLS identity: a pre-resolved IP changes only the socket target, while `sslHostname` remains the SSLEngine peer host and hostname-verification input. The transport socket is registered and passed to `VpnService.protect()` before TCP connect. This invariant must be preserved.
- When proxy mode is enabled, `SSLTerminal` deliberately ignores `HOME_HOSTNAME_IP` and connects to the proxy; both app-side call paths skip direct hostname resolution. This is the correct privacy boundary and must remain covered by tests.
- The Quick Settings tile follows a third path: it clears `HOME_HOSTNAME_IP` and starts the service directly, bypassing the app-side resolver. The service then relies on the stack/system resolver. Consequently manual, Auto Mode and Tile do not currently share one resolution policy.
- `NetworkObserver` is created only after PPP/IP negotiation and TUN establishment. It observes the VPN network for diagnostics; it is not an underlying-physical-network selector or a pre-connect resolver.
- The existing `SstpHostResolverTest` covers address classification and a small JSON parser surface, but not Android Network selection, proxy isolation, resolver cancellation, network changes, or the three caller paths.

### Risk assessment

1. **Resolver executes before previous-tunnel teardown.** Manual and Auto Mode can perform system DNS and DoH while another VPN session may still be active. This makes the route used for bootstrap resolution dependent on the currently active VPN and can produce a false negative or an unintended resolver path. The current source alone does not prove that a leak occurs on every Android/device combination.
2. **Default-network ambiguity.** The resolver does not pin lookup/DoH to a selected physical `Network`. A process-wide resolver or URL connection may use a different network from the subsequently protected SSTP socket, particularly during VPN replacement or Wi-Fi/mobile handover.
3. **Tile policy divergence.** Tile deliberately clears the cached address and bypasses DoH, so a server reachable only through the app's DoH fallback can fail when started from Quick Settings.
4. **Cache lifetime is only per-call overwrite.** The hostname/IP pair is persisted in shared preferences. Manual and Auto Mode overwrite it on every connect, and Tile clears it, but the address is not tied to a network identity or a TTL. A handover between resolution and TCP connect can therefore leave a stale target.
5. **Good TLS/socket invariants already present.** Keep hostname-based SNI/certificate verification, proxy-target isolation, socket registration, `protect()` before connect, and bounded TCP connect. Do not move raw IP into TLS identity or resolve the destination directly when proxy mode is active.

### Required design before implementation

- Introduce one service-owned bootstrap policy used by Manual, Auto Mode and Quick Settings Tile; callers should submit a hostname/profile, not independently resolve and persist an address.
- Select and retain an explicit eligible underlying non-VPN `Network` for bootstrap. Use that same network for system DNS and DoH transport (e.g. `Network.getAllByName` and `Network.openConnection` where supported), and make selection failure explicit rather than silently switching to an unrelated default network.
- Order VPN replacement so the old tunnel is confirmed down before bootstrap lookup begins. If the selected underlying network changes during resolution or before socket connect, discard the result and retry once against the new eligible network within a bounded total deadline.
- Bind the resolved address to a short-lived in-memory attempt record (session generation + hostname + network identity + timestamp), not a durable global preference. The socket target may use that record; the original hostname must remain the TLS peer/SNI/certificate identity.
- When proxy mode is enabled, do not perform direct A/AAAA/DoH lookup for the destination. Resolve only the proxy endpoint through the explicitly selected underlying network.
- Make cancellation close/disconnect in-flight resolver I/O; late results from a stale attempt/session generation must never be published.
- Keep the observer's VPN diagnostic role separate from the physical-network bootstrap selector. On API 24–25, avoid newer Handler overloads and dispatch callback work to a worker thread, as the current `NetworkObserver` already does.
- Add tests for Manual/Auto/Tile policy parity; old-VPN teardown ordering; Wi-Fi-to-mobile handover at each bootstrap stage; proxy mode no-direct-DNS; SNI/hostname verification with IP dial target; stale-generation rejection; TTL expiry; bounded body/read/connect deadlines; and resolver cancellation.
- Add device instrumentation for actual network binding and packet-path observation. JVM tests and successful CI cannot establish that DNS uses the intended interface on OEM Android builds.

### Decision / scope

The next code change must implement this design behind an internal testable interface, with injected network-selection and transport seams. Do not perform a broad resolver rewrite until the Android API 24–25 behavior and `VpnService.protect()` interaction are covered by tests. Keep all work on `audit/sstp-module-wiring`; do not merge to `main` or alter the production engine or SoftEther branch.


## Service-owned physical-network bootstrap implementation (2026-12-14)

Implementation has now started on this branch, following the source-audit findings above.

### Changes made

- Added `sstpClient/.../SstpNetworkResolver.kt` so DNS policy lives in the SSTP module/service boundary rather than the app module.
- The resolver selects an Android `Network` with both `NET_CAPABILITY_INTERNET` and `NET_CAPABILITY_NOT_VPN`; system A-record lookup uses `Network.getAllByName()`, and DoH HTTP requests use `Network.openConnection()`. There is no process-default DNS/HTTP fallback inside this resolver.
- The resolver returns the address together with the exact `Network` used. The SSTP service retains both only in volatile, per-session state; the legacy `HOME_HOSTNAME_IP` preference is no longer consumed by `SSLTerminal`.
- Manual and Auto Mode callers no longer perform DNS resolution or persist a dial address. They configure the hostname/profile and let the service own bootstrap.
- Quick Settings Tile already starts the same service, so it now follows the service-owned resolver path instead of a separate app-side path.
- In proxy mode, the service resolves only the configured proxy endpoint; it does not directly resolve the SSTP destination. The HTTP CONNECT request continues to use the original SSTP hostname.
- Before TCP connect, `SSLTerminal` binds the transport socket to the selected `Network`, then calls `VpnService.protect()`. TLS SNI and hostname verification continue to use the original hostname. If no eligible physical network or usable hostname/proxy address is available, the attempt fails explicitly instead of silently switching to the process-default resolver.
- Results are computed locally and published only after the service session-generation check, preventing a late DNS result from an older connection attempt from overwriting a newer attempt.
- Removed the obsolete app-module resolver and its duplicate tests. Added JVM policy tests for DNS JSON parsing, public IPv4 filtering and malformed/private answers.

### Current validation status and remaining gates

- GitHub Actions passed for commit 79cc3991ba85e38047df23e5f961f982e9c9f8fe (run 49232723063). Subsequent network-callback commits are newer and require their own CI result.
- Device validation is still required on API 24/25 and a current Android release, including Wi-Fi-to-mobile handover, proxy and direct SSTP, DNS packet-path verification, and confirmation that `Network.bindSocket()` and `VpnService.protect()` cooperate on OEM builds.
- Bootstrap now pins each resolve attempt to one selected `Network`, verifies that network again before publishing the result, and retries once on a newly selected eligible network if the original network disappears during resolution.
- A service-owned `ConnectivityManager.NetworkCallback` is registered for physical networks with INTERNET + NOT_VPN capabilities. If the exact network currently backing an established SSTP session is lost or ceases to satisfy those capabilities, the service requests one controlled controller teardown/reconnect through the existing reconnection policy. Duplicate loss notifications are coalesced with an atomic guard. The callback is unregistered during service destruction.
- This callback does not yet treat every default-route preference change as a handover when the previously selected physical network remains available and eligible. A device-level Wi-Fi/mobile transition matrix is required before claiming seamless handover.
- The bootstrap operation is tied to the service session generation. A superseding connect cancels the prior bootstrap job, and the resolver registers a cancellation hook to disconnect an in-flight DoH connection. Network-loss callbacks act only on the current session's selected network; device instrumentation is still needed to verify cancellation and reconnect behavior on OEM Android networking stacks.
- Manual replacement of a different VPN service still depends on its existing teardown orchestration before SSTP service start; the SSTP service now waits for its own previous controller teardown, not every other VPN implementation's completion callback.
- No real SSTP endpoint interoperability test has been run. CI cannot establish end-to-end VPN connectivity or absence of DNS leaks.

All changes remain isolated to `audit/sstp-module-wiring`; no merge to `main`, no production-engine change, and no SoftEther branch modification.


## Physical-network loss observer (2026-12-14)

- Added a service-lifetime `ConnectivityManager.NetworkCallback` using a `NetworkRequest` constrained to `NET_CAPABILITY_INTERNET` and `NET_CAPABILITY_NOT_VPN`, so VPN networks are not treated as eligible underlays.
- `onLost` and loss of either required capability are matched against the exact `bootstrapNetwork` currently used by the SSTP transport.
- For an established session, the callback requests `Controller.kill(isReconnectionRequested = true)` once; the existing controller/service reconnect lifecycle then performs teardown and a fresh service-owned bootstrap. An atomic pending flag coalesces duplicate callback events and is reset when a new bootstrap result is installed or a user starts a new session.
- The callback is unregistered in `onDestroy`; registration/unregistration failures are logged rather than crashing the VPN service.
- During initial bootstrap, the existing pinned-network validation and one-time reselection retry remain responsible for recovery; callback events do not start a competing controller while no established tunnel exists.
- This is loss-driven recovery, not proof of seamless default-route migration. If the previous physical network remains eligible while Android prefers another network, this observer intentionally does not force a handover yet.
- CI/device validation for these latest callback changes is pending. No real endpoint or OEM device test is claimed.


## Physical-network callback CI and reconnect-path review (2026-12-14)

- Callback implementation HEAD `28c594094ffaea8e9d509d2a4d6b32ed659f0071` completed GitHub Actions run `49236989442` with conclusion **SUCCESS**; the `build-pro` job completed successfully for that exact SHA.
- Source review confirmed that `Controller.kill(true, null)` enters the existing teardown path. Reconnection remains governed by the controller's captured `RECONNECTION_ENABLED` setting and remaining `RECONNECTION_LIFE`; when unavailable, the controller closes the current service generation instead of retrying indefinitely.
- Duplicate loss callbacks are coalesced by `networkRecoveryPending`. A concurrent user CONNECT advances the session generation and resets the guard; a concurrent teardown is serialized by the controller's destruction mutex. The callback is unregistered before the service scope is cancelled in `onDestroy`.
- The callback performs no DNS or network I/O on the callback thread; it dispatches the decision to the service IO scope. It matches the exact network retained for the active SSTP transport, not arbitrary network ordering.
- This review is source-level only. It does not prove Wi-Fi/mobile handover on OEM devices, callback delivery behavior on API 24/25, or actual reconnect success against an SSTP endpoint. Those remain physical-device acceptance gates.
- No production engine switch, merge to `main`, or changes to the SoftEther/OpenVPN branches were made.


## Final caller-boundary review (2026-12-14)

- Reviewed the manual Detail connection path against the Auto Mode adapter and the service-owned bootstrap contract. Both now submit the original hostname/profile and clear the legacy resolved-IP preference; the service selects the physical network and resolves the transport target. TLS identity remains the configured hostname.
- Found and fixed one remaining nullable-metadata crash in the manual SSTP path: `countryShort` is optional in `VPNGateConnection`, but the SSTP preference writer force-unwrapped it. The manual path now normalizes a missing country code to an empty string, matching Auto Mode's null-safe behavior. This metadata is descriptive only and must not block a tunnel attempt.
- Rechecked the root Gradle wiring: `:sstpClient` is included as a library module and `:app` has an explicit project dependency; the module manifest contributes the VPN service and Quick Settings tile declarations. No standalone SSTP launcher activity is required for the integrated app.
- Latest pre-fix CI run 2068 / commit `2da196470ae96bf5dffb0ed7f9f18419e4e26c6a` passed all listed unit-test, split-routing/SSTP/SoftEther test, instrumentation-compilation, Pro Debug, Pro Release and ARM64-compatible Release build steps. The caller null-safety patch is a newer commit and requires its own CI result.
- The branch is currently 374 commits ahead and 1 commit behind `main` by GitHub's compare endpoint; it is intentionally left unmerged. The one-behind state is not reconciled as part of this SSTP audit because doing so would mix unrelated production changes into the isolated audit branch.
- End-to-end acceptance remains open: no known-good MS-SSTP endpoint test or real-device network packet-path validation is claimed. API 24/25, current Android, proxy, split routing, DNS bootstrap and physical-network handover remain device gates.

No merge, release publication, or production engine change was performed.


## DNS answer special-purpose range correction (2026-12-14)

- A second-pass inspection of the service-owned resolver found that its public IPv4 filter rejected private, shared-address, protocol-assignment, documentation, benchmarking and reserved ranges, but omitted the deprecated 192.88.99.0/24 6to4 relay anycast block (RFC 7526).
- Added an explicit rejection for 192.88.99.0/24 and extended `SstpNetworkResolverPolicyTest` with a representative address from that block. This keeps the resolver's “global unicast only” policy consistent with its audit documentation and prevents this deprecated relay range from being selected as an SSTP transport target.
- CI for the manual country-metadata null-safety change was still running when this follow-up was committed. The resolver/test changes require the newer branch run to complete before their validation can be marked PASS.



## DoH slow-response deadline hardening (2026-12-14)

- Deep review found that the resolver's 4-second readTimeout was per blocking read, not an absolute request deadline. A slow-drip DNS-over-HTTPS response could therefore keep the bootstrap operation alive far longer than intended while each individual read stayed within its timeout.
- Added an 8-second monotonic deadline per DoH HTTP request. Before response processing and every body read, the remaining deadline is recalculated and applied as the socket read timeout. The response remains capped at 16 KiB, redirects remain disabled, cancellation still disconnects the active connection, and the connection is disconnected in finally.
- Extracted the remaining-time calculation into a deterministic policy helper and added tests for the 4-second per-I/O cap, shrinking remaining time, the final 1 ms window, and expiry rejection.
- The two DoH providers can still be attempted sequentially, so their combined worst-case HTTP budget is bounded by two request deadlines (plus system DNS and scheduling). Android's blocking Network.getAllByName() path is not yet protected by a truly interruptible platform-level DNS timeout; stale session generations still prevent late results from being installed, but a blocked resolver worker may remain occupied until the platform call returns. Device-level cancellation/latency validation remains required.
- The latest branch CI must complete against the final code HEAD before these changes are marked validated. No live SSTP endpoint or packet-path test is implied by this source-level correction.


## IANA IPv4 range precision correction (2026-12-14)

- Cross-checking the resolver's special-purpose IPv4 filter against the IANA IPv4 Special-Purpose Address Registry exposed an overbroad condition: rejecting every address whose first two octets were 192.0 also rejected ordinary addresses in 192.0.1.0/24, not just the IETF protocol-assignment block and documentation block.
- Narrowed the rejection to 192.0.0.0/24 and 192.0.2.0/24, retaining the existing special-purpose checks and the separate 192.88.99.0/24 rejection. Added negative tests for 192.0.0.1 and 192.0.2.1 and a positive regression test for 192.0.1.1.
- Registry reference used: https://www.iana.org/assignments/iana-ipv4-special-registry . This is a correctness/availability fix: overly broad filtering can reject legitimate public endpoints and unnecessarily force a DoH fallback or fail bootstrap.
- This and the DoH deadline changes are pending branch CI; no test result is claimed for the latest source revision yet.



## Fifth-pass PPP/SSTP framing and TUN data-path review (2026-12-14)

This pass reviewed the current parser call chain from the TLS application buffer through SSTP control/data framing, PPP authentication frames, IP datagram validation and TUN writes. It is source-level review; no fuzzing or live server exchange is claimed.

### Safeguards confirmed in source

- `IncomingManager` confines each declared SSTP frame to a temporary ByteBuffer limit and restores the aggregate buffer limit in `finally`. It advances exactly to the declared frame end, preventing a malformed parser from consuming bytes belonging to the following frame.
- SSTP DATA frames shorter than the 8-byte SSTP+PPP prefix and PPP control frames shorter than the 9-byte prefix are rejected before protocol/code probes.
- `Frame.readHeader` checks SSTP DATA type, outer length, PPP HDLC marker, protocol, code, identifier and inner PPP length. The outer and inner lengths must agree with the consumed frame.
- SSTP control packets validate the fixed header, declared packet length and message type. The parser limits the buffer to the declared control packet and requires exact consumption. Fixed-format messages check both attribute count and expected length; StatusInfo caps its variable holder at 64 bytes and checks reserved bytes.
- PAP, CHAP and authentication frame decoders validate their embedded length fields against the bytes remaining in the current frame. Existing unit tests cover malformed/truncated PPP headers, SSTP control lengths, attribute IDs/reserved bytes/lengths and authentication-frame bounds.
- IPv4 TUN payload validation checks version, minimum/IHL bounds and exact total-length equality. IPv6 validation checks version, minimum header size and exact payload-length equality. Invalid IP frames are rejected before TUN writes.
- Unsupported PPP protocols are sent through LCP Protocol-Reject using only the current frame's payload, and TUN writes use the validated IP payload range rather than the full SSTP frame.

### Remaining protocol/data-path gates

- The current JVM tests are targeted boundary tests, not coverage-guided fuzzing. Add fuzz/property tests for arbitrary SSTP outer lengths, nested attribute counts, PPP option lengths, CHAP/EAP/PAP fields and coalesced multi-frame buffers. Assert no uncaught exception, out-of-frame read, oversized allocation or buffer-position corruption.
- Validate negotiated MRU/MTU against the actual receive-buffer capacity and server-supplied LCP values under a real peer. The parser has frame bounds, but this source pass does not establish interoperability for every legal peer MRU.
- Exercise IPv4 options, IPv6 extension headers, IPv6 jumbograms and malformed-but-length-consistent IP datagrams. Current validation is a structural length/version gate, not a full IP protocol conformance or checksum validator; IPv6 jumbograms are not represented by the ordinary 16-bit payload-length rule.
- Run packet-loss, EOF, half-close, backpressure and abrupt TUN descriptor closure tests while incoming/outgoing jobs are active. Source inspection alone cannot prove that every OEM stream implementation releases promptly.
- Run MS-CHAPv2 and EAP-MSCHAPv2 against published RFC vectors and a known-good SSTP server, including invalid authenticator responses and MPPE key agreement. Existing tests cover selected RFC 2759 and parser cases, but full authentication interoperability is still an acceptance gate.
- No new parser change was justified by this source pass. Avoid speculative protocol changes until fuzz tests or a reproducible peer trace identifies a defect.

### Validation status

The latest resolver/filter CI run `49346098038` was still pending at the time of this review; its jobs endpoint had not yet published jobs. This pass therefore does not upgrade the branch's CI status. No real endpoint, device packet-path, API 24–25 or current-Android acceptance result is claimed.


## Sixth-pass controller failure and diagnostic-log hardening (2026-12-14)

### Fixed: unexpected pre-connect exceptions could bypass the first-dial reconnect guard

- The normal protocol failure path already requests automatic reconnect only when the service session had previously reached CONNECTED.
- The coroutine exception handler used a different path and previously passed the raw Auto Reconnect preference to `kill()`. An unexpected exception during TLS/bootstrap-adjacent setup or PPP negotiation could therefore schedule a retry even when the first tunnel had never connected.
- The exception handler now uses the same `shouldRequestSstpReconnect(enabled, wasConnected)` policy as the normal failure path. A first-dial failure no longer enters a reconnect loop through the uncaught-exception path.
- Added regression coverage for the shared first-connection policy; the existing `firstConnectionFailureDoesNotEnterReconnectLoop` test covers the negative case.

### Fixed: exception messages could be persisted in diagnostic logs

- The handler's Logcat frame logger omitted exception messages, but the file log additionally used `throwable.stackTraceToString()`, which includes the exception message and nested cause messages.
- TLS and proxy exceptions can include endpoint-related or credential-derived text. The file diagnostic now records only the exception class and stack frames, excluding message/cause text.
- Added `formatSafeSstpExceptionTrace` and a regression test with a secret-like exception message to ensure that message is absent from persisted diagnostics.

### Validation boundary

- These are source and unit-test changes on the audit branch. Their GitHub Actions run must complete against the latest code commit before they are marked CI-validated.
- No live endpoint, physical-device, DNS packet capture or API 24–25 acceptance test is claimed.


## Seventh-pass transport and teardown lifecycle review (2026-12-15)

This pass traced the implementation from Controller teardown through incoming/outgoing workers, the TLS socket and Android TUN descriptor. Findings distinguish source-confirmed ordering from behavior requiring Android instrumentation.

### Source-level lifecycle safeguards confirmed

- Controller.kill() publishes a lazy cleanup job before starting it, runs cleanup in an independent IO scope and uses NonCancellable for teardown. The orchestration job is cancelled and joined before final protocol cleanup, preventing it from creating additional clients during teardown.
- The incoming dispatcher is stopped and joined before outgoing workers are stopped. OutgoingManager.cancelAndJoin() closes its rendezvous channel, cancels both data-plane jobs, closes the TUN terminal and TLS socket, then joins both workers. This ordering explicitly releases the blocking resources used by the TUN reader and TLS writer.
- TLS close marks the terminal closed, cancels setup, detaches and closes the registered socket. closeAndJoin() then waits for the setup coroutine. Socket registration and close synchronize on the same terminal monitor; a socket created after close has won the race is rejected and immediately closed.
- TLS setup has a bounded connect timeout, handshake read timeout and absolute setup deadline. Data-plane TLS reads use a socket timeout so the incoming worker can periodically return to its liveness/cancellation path. EOF is surfaced as an explicit EOF condition.
- TUN establishment checks for a null result, stores the ParcelFileDescriptor before opening streams, and closes the descriptor if stream creation fails. Terminal close detaches its references before closing the descriptor, making repeated close calls harmless.
- Service session generations and closeIfCurrent/reconnect generation checks prevent an older controller's completion from stopping or reconnecting a newer session. The service CONNECT path waits for previous controller teardown before initializing the replacement session.

### Important limits and remaining acceptance tests

- The code closes the underlying ParcelFileDescriptor to interrupt a blocking FileInputStream.read(). This is the intended release mechanism, but source inspection cannot prove prompt unblock behavior across Android API levels, OEM kernels and every concurrent-close timing. Add an instrumentation test that blocks the TUN reader, initiates teardown, and asserts bounded worker termination and descriptor release on API 24/25 and a current Android release.
- Add equivalent instrumentation for a TLS socket blocked in read and write, including peer EOF, half-close, abrupt network loss and a backpressured peer. Verify both worker jobs complete within a bounded interval and that no thread remains stuck after repeated connect/disconnect cycles.
- Controller.kill() uses cancelAndJoin() and terminal close/join without a global teardown timeout. The socket and TUN close operations are intended to unblock blocking calls; if an OEM implementation fails to do so, teardown can remain waiting. Do not add a timeout that simply abandons cleanup; first prove the unblock path on devices, then define a safe bounded fallback if required.
- IP terminal descriptor and stream fields are not independently synchronized with readPacket(). Current controller ordering stops/joins outgoing workers before final terminal close, which is the intended ownership boundary. Instrument that ordering under cancellation races rather than adding synchronization around blocking reads without a demonstrated need.
- API 24 compatibility is partially evidenced by compile-time SDK guards and CI build configuration, not by a physical/emulated API 24 runtime test. Run lifecycle instrumentation on API 24/25 before declaring compatibility accepted.
- Abrupt network loss, TLS backpressure, TUN close under concurrent read, repeated rapid CONNECT replacement and worker/thread leak checks remain device-level gates. No runtime result is implied by this source audit.

### Conclusion

No deterministic source defect was found in the reviewed teardown ordering that justified a speculative code change. The implementation has explicit socket/descriptor closure and session-generation barriers, but prompt TUN-read cancellation and OEM-specific behavior remain unproven until instrumentation/device testing. Keep this distinction in the acceptance report.


## Eighth-pass deterministic parser mutation tests (2026-12-15)

- Added dependency-free, seeded mutation smoke-fuzz tests for PPP LCP DATA frames and SSTP ECHO control packets. Each parser receives 12,000 mutations of a structurally valid seed plus 8,000 arbitrary inputs up to 256 bytes. Both suites are kept in the same test source so the CI run exercises them together.
- The tests accept the parser's typed ParsingDataUnitException as a normal malformed-peer rejection, while allowing any other unchecked exception to fail the test. They also assert the parser never leaves the ByteBuffer position outside its active limit.
- These tests improve repeatable boundary exploration and catch regressions in basic length/header handling. They are not coverage-guided fuzzing, do not exercise every PPP/authentication parser, and do not prove absence of hangs or memory exhaustion. A dedicated Jazzer/libFuzzer-style campaign and coalesced-frame corpus remain future work.
- CI must complete against the final code HEAD before this test addition is marked validated. No live server or Android device result is implied.

## Ninth-pass PPP MTU validation (2026-12-15)

### Fixed: IPv6 could be enabled with a sub-1280 PPP/TUN MTU

The settings validator previously accepted every configured PPP MTU in the generic range 68–2000, even when IPv6 was enabled. `IPTerminal` passes that value to Android's `VpnService.Builder.setMtu()`, and the same value bounds the outgoing TUN packet buffers. An MTU below 1280 is not a valid IPv6 link MTU and can produce a tunnel that reports IPv6 enabled while being unable to carry the minimum IPv6 packet size without fragmentation.

**Change:** added the pure `isValidPppMtu(mtu, ipv6Enabled)` policy and made `checkPreferences()` reject IPv6-enabled profiles below 1280. IPv4-only profiles retain the existing general 68–2000 range. The validation message now correctly identifies MTU rather than MRU.

**Regression coverage:** `PppMtuValidationTest` covers the IPv4-only lower bound, IPv6 values immediately below and at 1280, the upper bound, and out-of-range values.

**Validation status:** source change and tests are committed; the Android CI run for the final branch head must complete successfully before this change is called CI-verified. No physical-device or real-server test is implied by this unit-level policy.

## Tenth-pass negotiated PPP MRU enforcement (2026-12-15)

### Fixed: received PPP DATA frames were not bounded by the negotiated local MRU

`IncomingManager` used a fixed receive-buffer ceiling based on `MAX_MRU`, but did not enforce the MRU value negotiated through the local LCP Configure-Request. After the peer NAKed the requested MRU and `LCPClient` reduced `bridge.currentMRU`, a peer could still send PPP DATA frames larger than the applicable receive ceiling (up to the larger aggregate receive-buffer bound). RFC 1661 §6.1 also requires an implementation to keep receiving at least the default 1500-octet Information field even when it requests a smaller MRU.

**Change:** added `isWithinNegotiatedPppMru(frameSize, negotiatedMru)` and apply it to every SSTP DATA frame before dispatching PPP control or IP payloads. The eight-byte SSTP/PPP prefix is excluded from the Information-field count. The enforced ceiling is `max(1500, negotiated local MRU)`, preserving the RFC 1661 receive floor while respecting larger negotiated values. Oversized frames now fail with `ERR_INVALID_PACKET_SIZE` before parser dispatch or TUN writes.

**Regression coverage:** `IPPacketValidationTest` checks the mandatory 1500-byte floor when the configured MRU is lower, one byte over that floor, a larger negotiated MRU, an undersized frame, and an invalid negative MRU.

**Validation status:** source and test changes are committed. The current Android CI result must be checked against the final branch tree; a prior run on an earlier commit does not verify this addition.

## Eleventh-pass MS-CHAPv2 authenticator comparison hardening (2026-12-15)

### Fixed: valid authenticator proof was compared with early-exit byte-by-byte logic

`isValidMSCHAPV2SuccessMessage` previously compared the 40 hexadecimal characters of the RFC 2759 `S=` authenticator response and returned on the first mismatch. For syntactically valid proof values, this exposed comparison progress through the function's timing behavior.

**Change:** validate and decode the fixed-size hexadecimal proof, then compare the resulting 20-byte values with `MessageDigest.isEqual`. The response prefix, proof length, hexadecimal syntax and optional RFC ` M=` suffix remain separately validated. This makes the proof-byte comparison constant-time after successful syntax validation; it does not claim that the entire parser or method is constant-time for malformed inputs.

**Regression coverage:** extended `MSCHAPV2SuccessMessageValidationTest` for mixed-case hexadecimal acceptance and non-hexadecimal rejection. Existing RFC 2759 section 9 known-answer vector remains unchanged.

**Validation status:** source and regression test committed. CI for this new commit is required; the previously successful run does not include this hardening. Physical device and real SSTP server authentication remain separate acceptance gates.

## Twelfth-pass MS-CHAPv2 temporary key-material lifetime (2026-12-15)

### Hardened: clear temporary password-derived byte arrays after use

The MS-CHAPv2 implementation previously left UTF-16LE password byte arrays, NT password hashes, password-hash-hashes, the derived MPPE master key and temporary send/receive key arrays to ordinary garbage collection. The final HLAK material must remain available to the SSTP session, but these intermediate buffers do not need to remain live after their derivation step. The DES key-expansion path also created temporary seven-byte key slices, parity-expanded DES keys and a padded NT-hash buffer that previously survived until garbage collection.

**Change:** introduced scoped `withPasswordHash` and `withPasswordHashHash` helpers that wipe the UTF-16LE password byte array and intermediate hash arrays in `finally`, including exceptional exits. `calculateMSCHAPV2NTResponse()` now wipes its padded hash and per-round DES key byte arrays in `finally`. `prepareHlak()` wipes its temporary master key and temporary send/receive key copies after the combined session HLAK has been copied into `SharedBridge`. The bridge-owned HLAK remains intact because the active SSTP session needs it.

**Regression coverage:** added `MSCHAPV2TemporarySecretWipeTest` to assert the temporary hash buffers are zeroed after callbacks, verify the RFC 2759 password hash/hash-hash known values before clearing, and confirm returned independent copies remain intact.

**Limitations:** `HOME_PASSWORD` is still held as an immutable Kotlin `String` in the existing SharedBridge/preferences contract; Java/Kotlin cannot reliably zero that object. This change reduces the lifetime of derived mutable byte arrays but does not claim complete credential erasure from process memory. Per-client challenge/NT-response arrays, the immutable copy retained inside `SecretKeySpec`/provider internals, and cryptographic provider state also remain subject to their object lifetimes.

**Validation status:** source and tests committed. The final branch-head Android CI must complete before marking these changes validated. No live-server/device authentication test is implied.

## Thirteenth-pass PAP credential length validation (2026-12-15)

### Fixed: PAP one-octet credential lengths could silently wrap

PAP Authenticate-Request encodes the peer-id and password lengths in separate unsigned one-octet fields. The existing serializer wrote `ByteArray.size.toByte()` without checking the 0–255 range. A credential field longer than 255 bytes therefore wrapped its declared length while still writing the full payload, producing a malformed packet and potentially confusing peer parsing.

**Change:** added a shared 0–255 length policy, fail-closed validation in both the `PAPAuthenticateRequest.length` getter (before `ByteBuffer` allocation) and `write()`, and settings validation when PAP is selected. The check measures the actual US-ASCII byte arrays used by the wire serializer, not Kotlin character count. Other authentication modes are not unnecessarily constrained by PAP's one-octet fields.

**Regression coverage:** added `PapCredentialValidationTest` for 255/256-byte boundaries and encoded-byte counting, plus `PAPFieldLengthValidationTest` for the unsigned-octet range and serializer rejection rather than truncation/wraparound.

**Validation status:** source and tests committed; final branch-head CI is pending. Real peer authentication remains a separate test gate.


## Fourteenth-pass SSTP crypto-binding key lifetime (2026-12-15)

### Hardened: clear HLAK and temporary Compound MAC Key after use

The MS-CHAPv2 path correctly derives the SSTP client HLAK as `MasterSendKey | MasterReceiveKey`, and the SSTP crypto-binding path derives the CMK using the selected HMAC algorithm and the protocol seed/length/counter input. However, after the Compound MAC was computed and sent, the bridge-owned HLAK and temporary CMK remained reachable until ordinary garbage collection.

**Change:** `SstpClient.sendCallConnected()` now clears the local HLAK bytes and temporary CMK in a `finally` block, including when the TLS write fails. For MS-CHAPv2/EAP-MSCHAPv2, it also clears the `SharedBridge.hlak` reference after wiping the underlying bytes. PAP's temporary all-zero HLAK is wiped as well. The Compound MAC copied into the outgoing SSTP packet is retained because it is the required wire value.

**Limitations:** Java's `SecretKeySpec` and cryptographic providers may retain internal copies that application code cannot reliably erase. This is best-effort reduction of mutable application-owned key lifetime, not proof of total process-memory erasure. No protocol behavior or HLAK ordering was changed.

**Validation status:** source change committed; CI for the new branch head is required. The prior successful CI run predates this change. Live SSTP server interoperability and physical-device testing remain pending.


## Fifteenth-pass PPP authentication phase isolation (2026-12-15)

### Fixed: CHAP/EAP dispatchers remained registered after successful authentication

The controller unregistered the PAP mailbox after authentication, but did not unregister the CHAP or EAP mailbox after their respective `PROCEEDED` results. `IncomingManager` therefore continued dispatching delayed or replayed authentication frames while the controller had already advanced to SSTP crypto binding, IPCP, or IPv6CP. A duplicate CHAP Success could enqueue another `Where.CHAP/PROCEEDED` control message; a later phase could then consume a stale result and hit the phase-source assertion or otherwise mis-handle the negotiation.

**Change:** after successful CHAP-MSCHAPv2 or EAP-MSCHAPv2 authentication, the controller now unregisters that client's mailbox before proceeding. Failed/timed-out authentication exits through the existing teardown path and does not unregister prematurely. This aligns CHAP/EAP lifecycle with the existing PAP behavior.

**Validation status:** source change committed. CI must validate the current branch head; no live-server or physical-device test is implied. The client coroutine itself remains owned by the controller and is cancelled during normal teardown; this change specifically closes the inbound dispatch path after authentication.


## Sixteenth-pass authentication terminal-state race hardening (2026-12-15)

### Fixed: already-queued duplicate CHAP/EAP terminal frames could outlive mailbox unregistration

The previous pass unregistered CHAP/EAP mailboxes after the controller received the first successful authentication result. A narrow race remained: the incoming dispatcher could enqueue multiple duplicate terminal frames before the controller resumed and unregistered the mailbox. Those already-queued frames could still be consumed by the authentication coroutine and emit duplicate `PROCEEDED`/failure control messages into the next PPP phase.

**Change:** CHAP and EAP authentication clients now transition to an internal terminal state as soon as a valid terminal Success or Failure is accepted. Their receive loops discard any already-queued or subsequently received authentication frames after that point. EAP's result-acceptance policy also explicitly rejects terminal results after completion. CHAP's terminal-state policy is covered by a direct unit test; EAP's policy is covered by an extended result-correlation test. Controller-side mailbox unregistration remains in place as a second layer.

**Regression coverage:** `ChapResponseCacheTest.ignoresQueuedAuthenticationFramesAfterTerminalResult` and the extended `EapResponseCacheTest.rejectsResultWhileANewRequestIsStillOutstanding` now assert that terminal completion suppresses additional frames/results.

**Validation status:** source and tests committed. The CI run that was already executing before these changes does not cover this final head. A new branch-head CI run is required. No live-server or physical-device test is implied.


## Seventeenth-pass MD4 scratch-buffer lifetime (2026-12-15)

### Hardened: erase the padded MD4 message and word schedule

A deeper review of the password-hash helper found an overlooked scratch buffer: `hashMd4()` copied the entire input into a padded `ByteBuffer` backing array, then overwrote only its first 16 bytes with the digest before returning. The remainder of that backing array could therefore retain the original UTF-16LE password or NT-hash input after the caller's own input buffer had been wiped. The reusable 16-word `IntBuffer` also retained the final processed message block.

**Change:** `hashMd4()` now returns a copy of the 16-byte digest from inside a `try` and clears both the full padded-message backing array and the integer word schedule in `finally`, including exceptional exits. The returned digest remains caller-owned and is still cleared by the existing scoped password-hash helpers.

**Additional cleanup:** the MD4 word reader now uses the JDK's primitive byte-reversal operations instead of allocating a fresh 4/8-byte ByteBuffer for each endian conversion, avoiding further short-lived copies of message words.

**Regression basis:** the RFC 2759 known-answer test verifies the MD4 password hash and password-hash-hash outputs remain byte-for-byte unchanged. This is scratch-buffer lifetime hardening; it does not alter the MD4 algorithm.

**Validation status:** source change committed. The latest branch-head CI must complete before this change is considered validated. No live-server or physical-device test is implied.


## Eighteenth-pass client-direction MPPE/HLAK known-answer coverage (2026-12-15)

### Hardened: make RFC 3079 client/server key direction explicit and testable

The MS-SSTP specification requires an SSTP Client HLAK of `MasterSendKey | MasterReceiveKey`. RFC 3079's asymmetric derivation uses distinct Magic2/Magic3 constants depending on endpoint role and send/receive direction. The existing inline code used the client-side Magic2 for the first key and Magic3 for the second, but this critical directionality had no direct regression test.

**Change:** extracted the pure `calculateMSCHAPV2Hlak(masterKey)` function. It explicitly derives the client-side send key with RFC 3079 Magic2 and the client-side receive key with Magic3, concatenates them in the MS-SSTP-required order, and wipes its temporary pads, magic buffers and full SHA-1 digests. The caller wipes the temporary master key after HLAK derivation.

**Regression coverage:** extended `MSCHAPV2Rfc2759VectorTest` with a 32-byte client-direction HLAK known-answer test based on the RFC 2759/RFC 3079 known master key and the RFC 3079 Magic2/Magic3 formulas. It also verifies the input master-key buffer is not mutated. The RFC's printed 8B7C... send-key example uses the opposite endpoint-role selection; it must not be mistaken for the SSTP client's Magic2 send direction.

**Validation status:** source and regression test committed. Latest branch-head CI is required before validation. This is a deterministic cryptographic vector test, not proof of interoperability with every SSTP server.


## Nineteenth-pass MS-CHAPv2 digest scratch-buffer lifetime (2026-12-15)

### Hardened: clear intermediate SHA-1 outputs and derivation constants

A follow-up review of the RFC 2759 helper functions found that the full SHA-1 output used to form the 8-byte challenge hash, the first authenticator-response digest, the full MPPE master-key digest, and their temporary magic/username byte arrays were left for garbage collection after their derived outputs had been copied.

**Change:** the challenge-hash helper now clears its temporary ASCII username bytes and full 20-byte digest; the authenticator-response helper clears its first digest and both magic constants while preserving the final returned proof; and the MPPE master-key helper clears its full digest and magic constant while preserving the returned 16-byte master key. Cleanup uses `finally` so exceptional exits also clear application-owned scratch arrays.

**Limitations:** the final challenge hash, authenticator response and master key remain caller-owned outputs by design. Java cryptographic provider internals and immutable credential strings remain outside reliable application-level wiping.

**Validation status:** source change committed; branch-head CI must complete before this pass is considered CI-verified. RFC known-answer tests must remain green. No live-server or physical-device interoperability result is implied.


## Twentieth-pass PPP Configure-Nak/Reject correlation (2026-12-15)

### Hardened: peer responses must correspond to the outstanding Configure-Request

The generic PPP Configure state machine already correlated ACK/NAK/Reject identifiers and required Configure-Ack option bytes to exactly match the outstanding request. The follow-up review found that NAK and Reject payloads were not yet checked against the options actually sent by this client. A peer could therefore cause an unrequested known option to be adopted/rejected or trigger a needless renegotiation.

**Change:**
- Configure-Nak is accepted only when it is non-empty, structurally well-formed, and every returned option type was present in the outstanding request. NAK values may differ, as required for suggestions.
- Configure-Reject is accepted only when it is non-empty, structurally well-formed, and every returned option is byte-for-byte identical to an option in the outstanding request.
- Invalid, empty, unrequested, or altered Reject options are ignored without consuming another request-budget slot.
- Added focused tests for accepted subsets, unrequested options, malformed lengths, empty responses, and exact Reject echo semantics.

**Scope:** this is generic Configure response correlation used by IPCP and IPv6CP (and other ConfigClient users). It does not replace full RFC state-machine interoperability testing against diverse PPP peers.

**Validation status:** source and unit tests committed; latest branch-head CI must complete before this pass is marked CI-verified.


## Twenty-first-pass PPP Configure response subset ordering and multiplicity (2026-12-15)

### Hardened: NAK and Reject options must be an ordered, one-to-one subset

A standards cross-check of RFC 1661 §§5.3–5.4 identified a gap in the twentieth-pass correlation check. It verified that each returned option type or byte sequence appeared somewhere in the outstanding request, but did not preserve the request's option order or account for multiplicity. A peer could therefore repeat a single requested option in a response, or reorder response options, and still pass validation.

**Change:** both Configure-Nak and Configure-Reject are now matched as ordered, one-to-one subsequences of the outstanding request. Configure-Nak may change option values, and repeated option types remain supported only when the original request contains corresponding repeated instances. Configure-Reject must match the exact bytes of each corresponding requested option. Unrequested, reordered, malformed, over-repeated, or altered Reject options are discarded without advancing negotiation.

**Standards basis:** RFC 1661 §5.3 requires the Configure-Nak options to retain the request order while allowing multiple instances only for option types that support them; §5.4 requires Configure-Reject options to be an unchanged subset in request order. <Cite refs={["turn621691search0","turn621691search3"]}/>

**Regression coverage:** expanded `ConfigClientResponseOptionValidationTest` for reordered responses, duplicate response options, repeated request option instances, malformed payloads, and exact Reject echo matching.

**Validation status:** source, tests, and this audit entry are committed together. The new branch-head CI run must complete before this pass is considered CI-verified. No live SSTP server or physical-device test is implied.


## Twenty-second-pass SSTP Compound MAC official interoperability vectors (2026-12-15)

### Hardened: make Crypto Binding derivation independently testable

The existing `sendCallConnected()` implementation correctly derived the CMK and Compound MAC, but the cryptographic calculation was embedded in the network-facing client method and had no direct regression test against the complete Microsoft MS-SSTP sample packets.

**Change:** extracted `calculateSstpCompoundMac()` as a pure, internal calculation boundary. It validates the serialized 112-byte Call-Connected packet header, selected hash protocol, and zeroed 32-byte Compound MAC field before deriving the CMK. The PRF+ length is now encoded explicitly with little-endian byte order rather than relying on a manually pre-swapped big-endian Short. The temporary CMK, seed and PRF input are cleared in `finally`. `sendCallConnected()` also clears the temporary certificate digest and returned Compound MAC after copying the required wire value.

**Regression coverage:** added `SstpCryptoBindingVectorTest` using the two official Microsoft MS-SSTP examples:
- SHA-256 expected Compound MAC: `52A68EFD8CFFBF52770B8F0FE8EC73716583AF6D611EB6D179B3B20840985449`.
- SHA-1 expected Compound MAC: `69915DD583D8062FEF16F61DB2F03290EC27CB6C`, including the 12-byte certificate-hash and Compound-MAC padding layout.
- Negative checks reject a non-zero Compound MAC input field and a mismatched hash-protocol selector.

**Standards basis:** Microsoft MS-SSTP §2.2.7 defines the variable certificate-hash/Compound-MAC lengths and zero padding; §§3.2.5.2.1 and 3.2.5.2.4 define the SHA-1/SHA-256 CMK derivation and little-endian PRF+ length. <Cite refs={["turn305065search0","turn305065search2","turn305065search4","turn338588view0"]}/>

**Validation status:** the two official sample vectors were independently recomputed and matched before adding the tests. The source and regression tests are committed together; the new branch-head CI run must complete before this pass is CI-verified. No live SSTP server or physical-device test is implied.


## Twenty-third-pass EAP Request identifier reuse validation (2026-12-15)

### Fixed: a changed EAP Request could reuse the immediately previous Identifier

The EAP response cache replayed exact retransmissions correctly, but a different EAP Request carrying the same Identifier as the immediately preceding Request was treated as a new request. RFC 3748 requires retransmissions to preserve the Identifier and new Requests to change it. Accepting changed content under the same Identifier weakens duplicate detection and can make stale/replayed EAP exchanges ambiguous.

**Change:** `EapResponseCache` now tracks the last Request Identifier. Before processing a Request, `EAPClient` silently discards it if it reuses that Identifier with different packet bytes. Exact retransmissions still replay the cached response, and a new Request with a different Identifier proceeds normally. The check is scoped to the immediately preceding Request, so normal 8-bit identifier wraparound remains possible after intervening Requests.

**Regression coverage:** added `rejectsDifferentRequestReusingImmediatelyPreviousIdentifier` to `EapResponseCacheTest`, covering exact retransmission, changed content with the same Identifier, and changed content with a new Identifier.

**Standards basis:** RFC 3748 §4.1 requires retransmitted Requests to retain their Identifier, new Requests to modify it, and exact duplicate Requests to receive the original Response without reprocessing. <Cite refs={["turn531562search0","turn531562search1"]}/>

**Validation status:** source and regression test committed; the latest branch-head CI must complete before this pass is considered CI-verified. No live SSTP server or physical-device test is implied.


## Twenty-fourth-pass EAP ignored-request state cleanup (2026-12-15)

### Fixed: an ignored EAP Request could leave a stale outstanding identifier

The EAP dispatcher records each incoming Request Identifier before deciding whether that Request is legal in the current method phase. Identity re-query and EAP-Nak requests after an authentication-method response are intentionally ignored, and malformed method requests can also exit without sending a Response. In those paths, the recorded Identifier previously remained in `outstandingRequestIdentifier`. Since EAP Success/Failure acceptance requires no Request to be outstanding, this stale value could cause a legitimate result for the preceding completed exchange to be discarded.

**Change:** after processing each EAP Request, the dispatcher clears its outstanding identifier if that exact request did not result in a Response. A valid `sendResponse()` already clears the identifier, so normal request/response correlation is unchanged. Cached retransmissions retain their existing explicit clear path. The helper only clears the identifier belonging to the request just processed and cannot erase a newer identifier.

**Regression coverage:** added `clearsOnlyTheUnansweredRequestIdentifierThatWasJustProcessed` to `EapResponseCacheTest`, covering matching, non-matching and absent outstanding identifiers.

**Standards basis:** RFC 3748 §2.1 disallows Identity re-query after the authentication method begins; §4.1 requires lock-step request/response handling and matching result identifiers. Ignored requests must not corrupt the correlation state for a previously completed response. <Cite refs={["turn531562search1","turn531562search4"]}/>

**Validation status:** source and regression test committed; latest branch-head CI is required. No live SSTP server or physical-device test is implied.


## Twenty-fifth-pass EAP duplicate Request without a cached Response (2026-12-15)

### Fixed: an exact retransmission could be reprocessed when its first copy produced no Response

The EAP response cache correctly replayed a Response for an exact retransmission when one had been sent. A remaining edge existed when the original Request was intentionally ignored or rejected before a Response was generated: the repeated identical Request could reach method dispatch again because the cache had no response bytes to replay.

**Change:** `EapResponseCache` now exposes an exact-packet duplicate check independently of response lookup. The dispatcher handles every exact retransmission as a duplicate: it replays the cached Response when present, otherwise silently discards the packet and clears only the outstanding identifier for that duplicate. It does not execute the EAP method handler a second time.

**Regression coverage:** added `exactRetransmissionWithoutCachedResponseIsRecognizedAndNotReprocessed` to `EapResponseCacheTest`. It verifies first-seen versus duplicate classification, the absent cached-response case, and a new request with a different Identifier.

**Validation status:** branch-head CI for commit `b39d1afdab84a878d086a09c70009c1b5cb2dcfd` completed successfully. The Unit tests, SSTP/Split-routing/SoftEther tests, instrumentation-test compilation, Debug APK builds and signed ARM64 Release APK build all passed in that run. No physical-device or live SSTP server test is implied.


## Twenty-sixth-pass CHAP/EAP authentication cache lifetime (2026-12-15)

### Hardened: erase cached authentication packets after terminal completion or cancellation

CHAP and EAP retain the most recent challenge/request and response bytes so that exact retransmissions can be answered without recomputing authentication material. The caches previously remained populated after Success/Failure or after their authentication coroutine was cancelled, leaving challenge-response material reachable until garbage collection.

**Change:** both cache types now explicitly overwrite their application-owned request/challenge and response arrays with zeroes and drop the references. Superseded cache entries are wiped when a new exchange replaces them, and an old response is wiped before a new response is stored. CHAP clears its cache immediately after a terminal authentication result is processed. EAP clears its cache on accepted Success or Failure. Both clients also register a completion callback before cancelling the authentication coroutine, so cache wiping occurs only after that coroutine has stopped accessing the cache. Repeated clear calls are safe.

**Regression coverage:** EapResponseCacheTest.clearsCachedRequestAndResponseAfterAuthentication and ChapResponseCacheTest.clearsCachedChallengeAndResponseAfterAuthentication verify that cleared entries are no longer eligible for retransmission and that a subsequent exchange starts with an empty cache.

**Limitations:** this wipes only the mutable arrays owned by these caches. It cannot erase copies already made by TLS/provider internals, immutable Kotlin credential strings, or packet copies retained elsewhere by the runtime.

**Validation status:** CI run `49513084423` for branch head `bddafb38d928e55fe77c419b2c1e53eb2ebc6eab` completed successfully. Unit tests, SSTP/Split-routing/SoftEther tests, instrumentation-test compilation, Debug APK builds and signed ARM64 Release APK build all passed. No live SSTP server or physical-device interoperability test is implied.


## Twenty-seventh-pass CHAP duplicate Challenge without a cached Response (2026-12-15)

### Fixed: a repeated CHAP Challenge could re-run a handler that had produced no Response

CHAP's response cache replayed an exact retransmission when a response was available. If the first copy was rejected by the MS-CHAPv2 challenge validator and produced no response, an identical Challenge was treated as a new challenge and the handler ran again, potentially emitting repeated error/control messages while teardown was beginning.

**Change:** the cache now exposes exact Challenge identity independently of response lookup. The dispatcher treats every exact retransmission as a duplicate: it replays the cached response if present, otherwise discards the duplicate without invoking the challenge handler again.

**Regression coverage:** ChapResponseCacheTest.recognizesExactChallengeRetransmissionEvenWithoutCachedResponse verifies first-seen/duplicate classification, the no-response case, and a different Challenge identifier.

**Validation status:** CI run `49513084423` for branch head `bddafb38d928e55fe77c419b2c1e53eb2ebc6eab` completed successfully. Unit tests, SSTP/Split-routing/SoftEther tests, instrumentation-test compilation, Debug APK builds and signed ARM64 Release APK build all passed. No live SSTP server or physical-device interoperability test is implied.


## Twenty-eighth-pass IPCP and IPv6CP negotiation review (2026-12-15)

### Reviewed: address-option validation, interface-identifier negotiation and malformed option handling

A focused source review covered `IpcpClient`, `Ipv6cpClient`, PPP option parsing and the existing regression tests.

**IPCP findings**
- Known IPCP option types are singular within one Configure packet. The shared option parser rejects duplicate known options and verifies that each option consumes exactly its declared length.
- Peer IP-Address options are rejected when unspecified, loopback, multicast, Class-E/reserved or limited-broadcast. RFC1918 addresses remain accepted. The current policy also accepts IPv4 link-local addresses; this is explicitly covered by `IpcpAddressValidationTest` and has not been changed without interoperability evidence.
- Client Configure-Nak address suggestions are validated before adoption. Invalid DNS suggestions are ignored so the existing resolver fallback remains available.
- A peer's zero IP-Address option is not ACKed as `0.0.0.0`. The client currently rejects it because it has no authoritative server-side address to suggest. This is a deliberate interoperability-sensitive policy and remains a live-server verification item.

**IPv6CP findings**
- Interface identifiers must be exactly 64 bits, non-zero and distinct from the local identifier.
- Locally generated identifiers clear the RFC 5072 U/L bit and are forced non-zero, including the all-zero random-source edge case.
- A peer's invalid identifier receives a stable NAK suggestion for retransmission. Generated suggestions are non-zero, have the U/L bit clear, and avoid collisions with both endpoints.
- A repeated client-side NAK suggestion is not adopted again; a fresh identifier is generated. If the peer omits its identifier, the client prompts once and then permits IPv6CP to finish without claiming that IPv6 is usable. The existing service fallback policy handles the absence of a usable peer identifier.

**Decision:** no source change was justified by this review. The parser and state checks already enforce the reviewed invariants, and changing IPCP link-local or zero-address behavior without a real server trace could reduce compatibility.

**Regression coverage inspected:** `IpcpAddressValidationTest`, `IPv6CPPeerIdentifierValidationTest`, `Ipv6cpIdentifierValidationTest`, `IPv6CPInterfaceIdentifierTest`, `IPv6CPStaleMessagePolicyTest`, and the shared option-pack parser tests.

**Validation status:** the current code at `bddafb38d928e55fe77c419b2c1e53eb2ebc6eab` passed CI run `49513084423`, including unit tests and SSTP-specific tests. This review does not establish live-server interoperability, physical-device behavior, or complete RFC conformance.



## Twenty-ninth-pass TUN data-plane, descriptor ownership and route-planning review (2026-12-15)

### Reviewed: packet-buffer bounds, concurrent TUN I/O, teardown ordering and split-route fallback

A source-level review covered `IPTerminal`, `OutgoingManager`, `IncomingManager`, the SSTP `Controller`, `RoutePlanner` and the route-planner regression tests.

**TUN packet and buffer findings**
- The outgoing reader allocates both alternating packet buffers at exactly `PPP_MTU`; `IPTerminal.readPacket()` reads no more than that same configured MTU. The alternating buffers prevent the producer from overwriting the packet currently being consumed by the outgoing worker.
- Incoming SSTP DATA frames are confined to their declared frame boundary, checked against the negotiated PPP MRU, validated as IPv4/IPv6 datagrams, and only then copied to the TUN. The TUN write offset is the eight-byte SSTP/PPP prefix and the payload length is the declared frame size minus that prefix.
- `writePacket()` itself has no independent offset/length guard. Its current production caller supplies a range derived from a validated frame in the heap-backed aggregate receive buffer. No unchecked caller or direct-buffer path was found in the reviewed call chain. This remains a maintainability boundary: future callers must preserve that validation or add a local bounds check.

**Descriptor and concurrent-I/O findings**
- The established `ParcelFileDescriptor` is stored before either stream is constructed. A stream-construction exception calls `close()`, so the newly established descriptor is not orphaned.
- Teardown detaches the descriptor and stream references before closing the descriptor. Repeated close calls are harmless. The active read/write operations hold local stream references, but the underlying descriptor close is the intended mechanism to release them.
- `OutgoingManager.cancelAndJoin()` closes the TUN and TLS transports before joining the two data-plane jobs; `Controller` first stops and joins the incoming dispatcher, then tears down outgoing workers and closes terminals. The ordering prevents new incoming frames from being dispatched while the transport is being dismantled.
- Source inspection cannot prove that closing this shared descriptor reliably interrupts a blocking `FileInputStream.read()` on every supported Android release/OEM implementation. It also cannot prove absence of native/kernel-level descriptor or worker leaks under repeated connect/disconnect. These remain physical-device instrumentation gates, especially API 24/25 and current Android.

**Route-planning findings**
- API 33+ installs included routes and native exclusions only for address families that have included routes.
- API 24–32 uses `RoutePlanner.subtract()`. The planner bounds expansion, detects an already oversized input, and returns the original included routes if the result would exceed the configured route limit. The caller applies the same fallback to both families if either family exceeds the limit, avoiding a partially-subtracted split policy.
- Invalid bypass CIDRs cause the code to retain the included routes rather than partially applying exclusions. This is fail-closed with respect to tunnel routing, though it can differ from the user's requested bypass behavior and should remain visible in future UI/logging review.
- Existing tests cover IPv4 and IPv6 subtraction, disjoint exclusions, overflow fallback and oversized input.

**DNS observation (not promoted to a confirmed defect)**
- The fallback resolver selection prefers IPv4 whenever IPv4 is negotiated/enabled, even if the user has not selected an IPv4 default route. In a split configuration with IPv6 as the only included default route, reachability of the IPv4 fallback resolvers is not established by source inspection alone. Android's VPN DNS routing behavior and custom route combinations require device-level verification before changing resolver selection. No speculative source change was made.

**Decision:** no confirmed source defect was found in this pass. Buffer sizing and current caller ranges are consistent; teardown has explicit descriptor closure and join ordering; route expansion is bounded. The remaining uncertainties depend on Android runtime behavior or user-selected split-route policy and must be tested rather than guessed.

**Validation status:** branch-head commit `9cee86db82d6c372a092a0e7a3ff9b1807721513` passed CI run `49544720900`. The `build-pro` job completed successfully, including unit tests, SSTP/Split-routing/SoftEther tests, app and SoftEther instrumentation-test compilation, Pro Debug APK assembly, ARM64-compatible Debug APK assembly, and signed ARM64 Pro Release APK build. This source review does not imply that a physical device or a live SSTP server was tested.



## Thirtieth-pass network failure, physical-network binding and reconnect recovery review (2026-12-15)

### Reviewed: bootstrap network selection, DNS/DoH cancellation, socket binding, loss callbacks, reconnect generation and teardown

A source-level review covered `SstpVpnService`, `SstpNetworkResolver`, `NetworkRecoveryPolicy`, `NetworkObserver`, `SSLTerminal`, `Controller`, and `NetworkRecoveryPolicyTest`.

**Bootstrap and network-selection findings**
- Bootstrap chooses an eligible Android `Network` with both INTERNET and NOT_VPN capabilities, preferring the active physical network. Resolution is performed through that exact `Network`; there is no process-default DNS/HTTP fallback.
- A DNS/DoH lookup is bounded by an absolute eight-second request deadline, bounded response size, per-operation timeouts, and coroutine cancellation. Cancellation disconnects the active HTTP connection and is rethrown rather than converted into an ordinary DNS miss.
- Before publishing a bootstrap result, the service rechecks that the selected network still exists and remains eligible. If it became ineligible during resolution, the selection is retried once; a stale result is not installed.
- If a selected network remains eligible but name resolution returns no usable address, the service currently proceeds with an empty resolved target. `SSLTerminal` then rejects an unresolved hostname rather than falling back to the process default. The ordinary controller failure/reconnect policy handles that failure; this is fail-closed, not a DNS-leak fallback.

**Transport binding and TLS findings**
- `SSLTerminal` requires a service-selected physical network and a resolved dial target (unless the configured transport host is already an IP literal).
- The TCP socket is registered with its owner before setup, bound to the exact network used for bootstrap resolution, and protected with `VpnService.protect()` before connect. A failed bind or protect operation closes/fails the attempt rather than silently moving it to another network.
- TCP connect, TLS handshake/read, proxy/SSTP HTTP setup and the overall setup path have bounded timeouts. Socket closure is used to interrupt setup during teardown; `closeAndJoin()` waits for the setup coroutine to observe closure.
- The original configured hostname remains the TLS peer identity for SNI/hostname verification even when the transport socket dials a resolved IP.

**Loss detection and recovery findings**
- The service registers a physical-network callback filtered to INTERNET + NOT_VPN. It reacts to loss of the exact bootstrap network and to that network losing either required capability; unrelated network loss is ignored.
- Recovery is requested only after the current session has established a tunnel, and duplicate requests are coalesced with an atomic pending flag. This prevents a bootstrap-time failure from being misclassified as a dropped established tunnel.
- Recovery uses the existing controller teardown path. The controller stops the observer and orchestration, cancels data-plane workers, closes TLS/TUN resources, and only then schedules the generation-bound reconnect when retry policy permits.
- Reconnect reselects a physical network and resolves again. The old resolved IP/network are cleared before bootstrap, and generation checks prevent an old teardown/retry from replacing a newer user-requested session.
- Explicit user disconnect and a new CONNECT request retain precedence over a pending recovery: the former does not request reconnect, while the latter advances the session generation and cancels stale work.
- The recovery callback is unregistered during service destruction. Network-observer callbacks are serialized with observer close and cannot publish stale status after closure.

**Regression coverage inspected**
- `NetworkRecoveryPolicyTest` covers unrelated network loss, loss before tunnel establishment, duplicate-recovery coalescing, selected-network loss after establishment, reconnect-enabled/disabled behavior, first-dial failure behavior, and safe exception-trace formatting.
- `SstpNetworkResolverPolicyTest` covers resolver policy and bounded timeout calculations. The service/network callback and actual Android socket-binding behavior are not exercised by these pure JVM tests.

**Decision:** no confirmed source defect was established in this pass; no speculative source change was made. The selected-network binding, fail-closed DNS behavior, duplicate recovery suppression, and generation-bound reconnect flow are consistent in the reviewed call chain.

**Remaining validation gates**
1. Add Android instrumentation coverage for Wi-Fi loss with cellular fallback, cellular loss with Wi-Fi fallback, capability loss while the network object remains present, and rapid Wi-Fi/mobile transitions.
2. Verify on API 24–25 and current Android that a socket bound to the selected `Network` and protected by `VpnService` remains outside any pre-existing VPN and that teardown interrupts blocked TLS/socket I/O.
3. Verify rapid repeated loss/available events while a reconnect is already queued, including explicit user disconnect or a new manual CONNECT during teardown. Confirm exactly one retry owner and no stale controller can stop the replacement session.
4. Run real SSTP endpoint tests across Wi-Fi/mobile handover, proxy/no-proxy, IPv4-only/dual-stack and split-routing configurations. CI/JVM tests cannot establish these runtime properties.

**Validation status:** source and tests were inspected on `audit/sstp-module-wiring`. CI run `49548173622` for commit `0698e0dab574ac9a2c3202e06eb79018c01e95ce` was still in progress at the time of this review; this pass is not marked CI-verified. No physical-device or live-server test is implied.



## Thirty-first-pass SSTP/PPP state-machine, replay, retry and credential-lifetime review (2026-12-15)

### Reviewed: SSTP control dispatch, PPP Configure state, authentication exchanges, parser framing and diagnostic output

This pass inspected the current branch implementations of `SstpClient`, `IncomingManager`, `PPPClient`, `ConfigClient`, LCP/IPCP/IPv6CP clients, PAP/CHAP/EAP authentication clients, MS-CHAPv2 key derivation, SSTP/PPP frame parsers, `Controller` diagnostics, and the related parser/retry/authentication/logging tests.

**SSTP control-state findings**
- The SSTP Call-Connect request has a bounded retry count and per-attempt wait. The request consumer is active before the control dispatcher is launched; the latter is started only after the request phase completes. The two coroutines therefore do not concurrently compete to consume the same SSTP mailbox during Call-Connect negotiation.
- After Call-Connect-ACK, the selected hash protocol is constrained to the supported SHA-1/SHA-256 values and the nonce is copied into the session binding state. The Compound-MAC input checks the expected fixed packet header, hash selector, zeroed MAC/padding region and HLAK length before calculation.
- Once the request phase completes, SSTP control handling responds to Echo-Request, ignores Echo-Response, and turns peer Disconnect/Abort into terminal controller events. Other control packet types are rejected as unexpected rather than silently treated as valid state transitions.
- SSTP control packet parsing is length/count bounded and each packet parser is confined to the declared frame boundary by the incoming dispatcher. A malformed frame terminates the incoming path rather than being allowed to consume bytes from the following frame.

**PPP negotiation and ordering findings**
- `ConfigClient` tracks one outstanding local Configure identifier and the exact serialized option bytes. Configure-Ack is accepted only for that identifier and only when the options match byte-for-byte. Configure-Nak and Configure-Reject must be ordered, one-to-one subsets of the outstanding request; Reject additionally requires exact option bytes. Stale/duplicate responses are ignored.
- Configure request retries are bounded. The retry budget is consumed only when sending a new request, and is reset after both local and peer configuration reach Opened. A peer Configure-Request is independently rejected, NAKed or ACKed according to the protocol-specific policy.
- LCP Echo-Request is answered only after LCP is Opened; the Echo-Reply reflects the peer identifier/data and uses zero Magic-Number because this client does not negotiate that option. Echo replies are correlated with outstanding identifiers.
- IPv4/IPv6 control clients validate peer address/identifier material before adopting it. IPv6CP's missing/invalid peer IID handling is explicit and the controller degrades to IPv4-only only when IPv4 remains available.
- The dispatcher routes protocol frames to the currently registered phase mailbox. The controller unregisters authentication and negotiation mailboxes after their phase completes, preventing ordinary late frames from being consumed as if they belonged to the next phase.

**Authentication replay and secret handling**
- EAP caches the most recent request and response, rejects reuse of an identifier with different request bytes, and replays only a byte-identical retransmission. CHAP similarly caches the last challenge/response and suppresses duplicate challenge re-execution. Authentication terminal results are accepted only when their identifiers match the last completed response and no request remains outstanding.
- MS-CHAPv2 validates the fixed challenge size and server authenticator response, uses constant-time comparison for the decoded proof, and wipes several temporary password/hash/key derivation buffers in `finally` blocks. HLAK is also cleared after SSTP crypto-binding use.
- **Credential-lifetime hardening opportunity (confirmed source observation, not a demonstrated remote exploit):** `MSCHAPV2Client` retains its instance arrays `serverChallenge`, `clientChallenge` and especially `clientResponse` after successful authentication; the class has no explicit terminal cleanup method. Temporary derivation buffers are wiped, but these long-lived instance buffers are not. They can remain reachable through the authentication client until the controller/client graph is collected. This should be fixed by adding an explicit idempotent wipe operation and invoking it on success, authentication failure and cancellation, with tests that assert all three paths clear the arrays. The immutable username/password Strings originate from Android preferences and cannot be reliably zeroed in-place; avoid copying them into logs or diagnostic exceptions.
- PAP necessarily transmits the configured username/password inside the already-established TLS-protected PPP channel. The reviewed PAP path does not log the credential fields. Controller exception logging records exception class and stack frames while omitting exception messages, reducing the risk of persisting TLS/proxy exception text that may contain sensitive values.

**Parser and diagnostics findings**
- PPP and SSTP frame readers validate minimum header sizes, declared lengths and option/attribute bounds. The deterministic mutation tests exercise malformed and arbitrary short/medium inputs and assert parser positions remain inside the supplied buffer.
- The logging writer is best-effort and suppresses storage I/O failures. The controller's safe exception trace intentionally excludes throwable messages. This is a useful boundary, but it is not a substitute for reviewing any future new log call that formats peer-controlled or credential-derived data.
- The tests inspected cover Configure response correlation/option validation/retry budget, EAP and CHAP response caches, MS-CHAPv2 challenge/success validation and temporary derivation-buffer wiping, PPP/SSTP parser bounds, and safe logging. Pure JVM tests do not prove the Android live transport's behavior under delayed/reordered packets or a real peer's retransmission schedule.

**Decision:** the reviewed state transitions and response correlation are internally consistent; no confirmed packet-ordering or retry-budget defect was established. One concrete hardening gap remains: explicit wiping of the MS-CHAPv2 instance response/challenge buffers after terminal authentication and cancellation. No source code was changed in this pass because the cleanup must be wired across the authentication lifecycle and covered by success/failure/cancel tests rather than patched only on the happy path.

**Next source-change task**
1. Add an idempotent `MSCHAPV2Client.clearSecrets()` that wipes its instance-owned challenge/response arrays.
2. Invoke it after successful server-proof verification and HLAK derivation, after authentication failure, and after cancellation (ensuring the auth coroutine cannot race the wipe).
3. Add tests for success, failure and cancellation cleanup; ensure the existing HLAK derivation and SSTP crypto-binding tests remain unchanged.
4. Add delayed/duplicate/out-of-order live-peer test coverage where possible; retain physical-device validation for API 24–25 and current Android.

**Validation status:** the preceding network-recovery documentation commit `475e7fea9bc86d84a732ad5fb55b1250e0f189cc` completed Android CI successfully (run `49548803587`). This 31st pass is a source review only and is not yet CI-verified as a new commit. No physical-device or live SSTP-server test is implied.


## Thirty-second-pass MS-CHAPv2 secret-buffer cleanup implementation (2026-12-15)

### Source changes applied on this audit branch

The credential-lifetime hardening item from the 31st pass has now been implemented:

- Introduced `MSCHAPV2SecretBuffers` to own the client-side server challenge, client challenge and 24-byte NT response buffers. Its `clear()` operation zero-fills all three arrays and is safe to call repeatedly.
- `MSCHAPV2Client.clearSecrets()` delegates to that owner. Challenge generation, response calculation, authenticator verification and HLAK derivation now consistently use the owned buffers.
- The CHAP/MS-CHAPv2 path clears the buffers in a `finally` block after the terminal Success processing (including failed server-proof verification), and immediately on peer Failure.
- The EAP-MSCHAPv2 path clears after server-proof verification/HLAK derivation and response transmission, on inner MS-CHAPv2 Failure, and on verification failure.
- Both generic CHAP and EAP authentication clients now expose a protected cleanup hook. Their cancellation path invokes it only after the authentication coroutine has completed, preventing a concurrent wipe while that coroutine is still using the buffers. EAP outer Failure also invokes the cleanup hook immediately.
- Added `MSCHAPV2SecretBufferCleanupTest` to verify all three arrays are zero-filled and cleanup is idempotent.

**Scope note:** the test directly verifies the buffer owner and idempotence. The CHAP/EAP lifecycle call sites were source-reviewed; coroutine cancellation ordering is guarded by `Job.invokeOnCompletion`. This unit test does not simulate an Android service or a live PPP peer. Immutable preference-backed username/password Strings and packet copies already handed to the TLS send path cannot be reliably zeroed in place; no claim is made that all copies held by the JVM/provider are erased.

**Validation status:** source changes and the cleanup unit test are committed on `audit/sstp-module-wiring`. Intermediate CI runs were cancelled by the workflow's branch concurrency policy as subsequent commits superseded them. The final branch-head CI result must be checked before marking this implementation CI-verified. No physical-device or live-server validation is implied.


## Thirty-third-pass authentication transient-buffer and serialized-credential cleanup (2026-12-15)

### Confirmed source observations and changes

A follow-up review traced credential-derived data beyond the MS-CHAPv2 instance arrays into transient proof buffers and serialized PPP packets. The following hardening changes are now applied on this audit branch:

- isValidMSCHAPV2SuccessMessage now zero-fills both decoded 20-byte proof arrays in a finally block, including malformed-proof and early-return paths.
- MSCHAPV2Client.prepareClientResponse now wipes the derived 8-byte challenge hash and the temporary 24-byte NT response after copying it into the owned secret buffer.
- checkServerResponseValue now wipes the challenge hash and binary authenticator proof after converting the proof to the protocol's hexadecimal text representation.
- verifyAuthenticator wipes its temporary expected S=... byte array after comparison.
- CHAP and EAP response serialization buffers are wiped after SSLTerminal.send returns. Defensive copies used for retransmission are also wiped after the synchronous TLS send.
- PAP now wipes the username/password byte arrays, the request object's credential references, and the serialized packet backing array after SSLTerminal.send returns.

### Transport ownership verification

SSLTerminal.send(ByteBuffer) is a suspending, mutex-serialized operation. It repeatedly calls SSLEngine.wrap, writes each produced encrypted record to the socket output stream, and returns only after the supplied plaintext buffer has no remaining bytes and the output stream has been flushed. Therefore, wiping the caller-owned serialized plaintext buffer after the call returns does not race a deferred consumer in this implementation. This does not erase copies internal to the TLS provider, socket/kernel buffers, or the immutable source Strings.

### Remaining limitations / risk boundary

- HOME_USERNAME, HOME_PASSWORD, and proxy preference values are immutable JVM String objects; Kotlin/JVM cannot reliably zero their backing storage. The source must continue to avoid logging them.
- The MS-CHAPv2 authenticator proof is converted to an immutable hexadecimal String by the existing RFC helper path before it is placed into the expected S= message. That String cannot be reliably erased; changing the representation would require a wider API/test refactor and is not claimed by this pass.
- The HLAK must remain available after successful PPP authentication for SSTP crypto-binding; it is session key material, not a transient buffer to erase immediately after derivation. Existing SSTP crypto-binding teardown remains responsible for its terminal cleanup.
- PAP is inherently credential-bearing at the PPP layer. This change reduces application-owned byte-array lifetime after the synchronous TLS write; it does not alter PAP protocol semantics or TLS security assumptions.
- These are source-level lifetime improvements. They do not prove zeroization of JVM/provider copies and do not replace device/API-level or real-server interoperability tests.

**Validation status:** changes are committed on audit/sstp-module-wiring. The branch-head Android CI must complete successfully before these changes are marked CI-verified. No live SSTP peer or physical-device test is implied.


## Thirty-fourth-pass incoming mailbox publication and stale-owner teardown review (2026-12-15)

### Lifecycle review

The incoming dispatcher owns one coroutine and routes parsed SSTP/PPP frames through phase-specific buffered Channels. Controller phase transitions register a new client mailbox and unregister it after that phase reports completion. Teardown stops and joins the incoming dispatcher before client cancellation, then closes client mailboxes and terminals. This ordering prevents the dispatcher from continuing to enqueue frames while the channel owners are being destroyed.

### Hardening changes

- All eight mailbox references published by IncomingManager are now volatile. Registration/unregistration occurs in the controller coroutine while reads occur in the incoming dispatcher; volatile references provide the required cross-coroutine visibility for the currently published Channel reference.
- Unregistration now clears a slot only when the registered Channel is the exact same object as the unregistering client's Channel. A delayed cleanup for an older owner therefore cannot erase a newer registration.
- Added IncomingMailboxRegistrationTest covering stale-owner unregister, current-owner unregister, and repeated/null unregister behavior.

### Scope and remaining caveats

- The dispatcher captures the currently published mailbox reference when routing a frame. If a phase transition races a parsed frame, that frame can still be delivered to the old phase's Channel; it cannot be redirected into a different phase's Channel by this change. The next phase owns a distinct Channel. A full phase-epoch tag on every parsed frame would be a broader protocol-dispatch redesign and is not claimed here.
- Channel contents are not individually wiped on close. PPP control frames can contain authentication challenges/responses; the current bounded Channel buffers are released with their owning client and garbage-collected, but Kotlin Channel does not expose a safe public operation to zero all queued frame internals. Authentication cache and credential byte-array cleanup are separately covered in the prior pass. This remains a memory-lifetime limitation worth considering if the protocol frame model is redesigned around explicit destroyable byte storage.
- These tests are pure JVM unit tests. They do not simulate scheduler-level races under Android Dispatchers or a live SSTP server. API 24–25 and physical peer validation remain required.

**Validation status:** source and unit-test changes are committed on audit/sstp-module-wiring. The latest branch-head CI run must complete before this pass is CI-verified. No main-branch merge or production SoftEther engine change was made.


## Thirty-fourth-pass mailbox ownership and PAP terminal-state review (2026-12-15)

### CI regression diagnosis

The first CI run after adding `IncomingMailboxRegistrationTest` failed during Kotlin test compilation, not during SSTP production compilation or execution. The test imported `kotlin.test` symbols, but this Android library module exposes JUnit 4 (`org.junit`) directly and does not declare the Kotlin test artifact. The test imports were corrected to the same JUnit 4 convention used by the module's existing tests. The earlier source/test run for the mailbox helper itself had passed before that test file was added; the later failure is attributed to the test dependency mismatch.

### Mailbox registration ownership

- IncomingManager mailbox references are now volatile so the single incoming dispatcher observes phase changes published by the controller.
- Registration and identity-checked unregistration are serialized under one private lock. This closes the writer race that volatile alone cannot prevent: an old phase must not clear a replacement mailbox between a read and a write.
- The identity helper is covered by tests for old-owner unregister, current-owner unregister, and repeated unregister when no mailbox is installed.
- The producer is stopped and joined before final mailbox references are nulled, preserving the existing shutdown ordering.

### PAP duplicate terminal-result defect

A protocol-state gap was found in PAP: unlike CHAP and EAP, PAP's authentication coroutine continued treating matching ACK/NAK frames as actionable after the first terminal result. If duplicate matching results were already queued before the controller unregistered the PAP mailbox, they could emit duplicate `Where.PAP` control results and interfere with the next PPP phase.

PAP now marks the exchange terminal on the first matching ACK or NAK and ignores all subsequently dequeued authentication frames. A small state predicate and JUnit tests cover pre-terminal acceptance and post-terminal suppression. The frame identifier check remains in place.

### Remaining boundaries

- Mailbox registration locking protects writers; volatile references provide visibility to the dispatcher. It does not make dispatch-and-send an atomic transaction with phase replacement. Because the incoming dispatcher is a single coroutine and the controller only advances a phase after its result, any frame already dispatched to the old mailbox is handled by that phase's terminal-state guard or is discarded on client cancellation.
- This pass does not claim a full multi-threaded stress test or live peer validation. CI must complete on the final branch head.
- No changes were made to main or to the production SoftEther engine.

**Validation note:** the failure on run 2507 was specifically unresolved `kotlin.test` imports in the newly added mailbox test. The imports have been changed to JUnit 4; the PAP terminal-state tests and serialized mailbox-writer changes are included in the current branch head and await CI confirmation.


### PAP queued-frame credential disposal follow-up

The PAP review was extended beyond duplicate-result suppression. Parsed PAP frames can contain peer-id/password byte arrays, and a PAP frame can be waiting in the buffered mailbox when the client is cancelled. PAP frames now expose an explicit sensitive-data cleanup method: request fields and acknowledgement message payloads are zero-filled and detached. The PAP receiver invokes it in a finally block for every dequeued frame, including mismatched identifiers and frames ignored after terminal completion. Cancellation waits for the authentication coroutine to stop, drains any remaining buffered frames and clears them, then cancels the channel. JUnit coverage retains references to the original request arrays and verifies they were zero-filled, as well as idempotent cleanup.

This reduces application-owned lifetime for parsed PAP payloads. It does not prove that parser input buffers, TLS provider internals, or JVM copies are erased.


### Malformed PAP parser rollback

The PAP parser itself previously assigned the peer-id field before validating that the password-length octet and complete password payload were present. A truncated packet could therefore leave a partially parsed credential array attached to a frame object that was abandoned by the parser error path. Parsing now stages both arrays locally, publishes them to the frame only after the complete PAP payload validates, and zero-fills any staged arrays in a finally block on failure. A regression test constructs a valid serialized PAP request, truncates only the declared password payload, adjusts both enclosing length fields, and verifies that the parser rejects it without publishing either credential field.


## Thirty-fifth-pass CHAP/EAP frame ownership and queued-payload cleanup (2026-12-15)

The follow-up review found that CHAP and EAP cancellation cleared response caches and algorithm-owned secrets, but did not dispose of frames still buffered in their authentication mailboxes. EAP method payloads can contain MS-CHAPv2 response material; CHAP value fields can likewise contain challenge/response bytes.

Changes on this audit branch:
- Added idempotent frame-level clearSensitiveData hooks for CHAP value/name and message payloads, and EAP type data.
- Authentication consumers now clear each dequeued frame in finally, including terminal, ignored, and cancellation paths.
- On client cancellation, queued frames are drained and cleared only after the authentication coroutine has completed, avoiding concurrent mutation of a frame still being processed. The no-job path drains synchronously.
- EAP data-frame parsing clears any prior payload before reuse.

Scope and limits:
- This erases byte arrays owned by these frame objects. It cannot erase copies made by the TLS provider, JVM internals, immutable strings, or peer/kernel buffers.
- This is source-level hardening plus unit coverage; it does not demonstrate a live SSTP server authentication or Android device validation.


## Thirty-sixth-pass authentication mailbox handoff (2026-12-15)

The incoming dispatcher previously used suspending Channel.send for PAP/CHAP/EAP frames. If a phase mailbox was full or closed during phase teardown, the incoming coroutine could suspend or fail while retaining an authentication frame. A missing mailbox also left the parsed frame without an explicit disposal path.

PAP, CHAP, and EAP delivery now uses a non-suspending trySend ownership handoff. A successful offer transfers ownership to the consumer; a missing, full, or closed mailbox causes immediate frame payload disposal. Unit tests cover successful ownership transfer, absent/closed mailboxes, and a full rendezvous mailbox. This avoids blocking the incoming dispatcher on an obsolete authentication phase.


## Thirty-seventh-pass CHAP/EAP serialized-buffer lifetime follow-up (2026-12-16)

### Confirmed defects and fixes

A focused review of the stage-35 frame disposal and stage-36 non-blocking handoff found two remaining transient-array lifetime gaps:

- CHAP and EAP response send paths created an anonymous `bytes.copyOf()` for the TLS plaintext ByteBuffer. The original serialized array was wiped in `finally`, but the distinct transport copy had no retained reference and therefore could only be reclaimed by GC.
- EAP's conflicting-Identifier rejection used `continue` before wiping the temporary serialized request array produced by `toByteBuffer().array()`. The frame-level cleanup did not own that independent serialization copy.

Both CHAP and EAP now retain the transport copy in a local variable and zero-fill it in the same `finally` block as the original serialized array. EAP also zero-fills the temporary request serialization before rejecting a conflicting Identifier.

### Scope and validation boundary

The change relies on the already source-reviewed `SSLTerminal.send(ByteBuffer)` contract: it consumes the supplied plaintext buffer synchronously before returning. The cleanup therefore runs after the transport no longer needs the caller-owned plaintext. This does not erase TLS-provider, socket/kernel, JVM, or immutable String copies.

Focused JVM tests and branch-head CI remain necessary. This source change does not establish Android physical-device or real SSTP-server interoperability. No main-branch merge or production SoftEther engine change was made.


## Thirty-eighth-pass control mailbox and coroutine teardown audit (2026-12-16)

### Control-message ownership and phase transitions

- `SharedBridge.controlMailbox` is a single `Channel<ControlMessage>(Channel.BUFFERED)` for the lifetime of one `SharedBridge`/Controller session. It is not shared across reconnect generations: the service creates a new bridge/controller for a new session.
- `expectProceeded()` consumes one message at a time. It accepts `PROCEEDED` only after `assertAlways(received.from == where)` and treats non-IPv6CP stale errors as fatal. `awaitIpv6cpNegotiation()` likewise validates the success source and explicitly recognizes only the documented IPv6CP fallback errors.
- PAP, CHAP and EAP authentication workers set their terminal state before publishing their one terminal result. Their receive loops suppress later queued frames after completion; CHAP/EAP also clear their response caches on successful completion, and EAP clears on terminal failure. The PAP/CHAP/EAP incoming dispatcher uses non-suspending `trySend` and disposes frames when the phase mailbox is absent, closed or full. Existing `IncomingAuthFrameOfferTest` covers accepted ownership, missing/closed mailbox disposal and full-mailbox disposal.
- No source evidence was found that an ordinary duplicate PAP/CHAP/EAP terminal result can be emitted after the successful phase result. No speculative change was made to weaken phase-source assertions.

### Confirmed teardown synchronization gap (left open)

`Controller.kill()` stops the incoming dispatcher with `cancelAndJoin()`, then calls synchronous `cancelClients()`, and only afterward closes the terminals. However, client workers are launched directly in `bridge.service.scope`, not as children of the Controller orchestration coroutine. The current `cancelClients()` methods generally call `Job.cancel()` without joining those jobs. The CHAP/EAP/PAP clients defer sensitive-cache and queued-frame cleanup to `invokeOnCompletion`, while ConfigClient, PPPClient and SstpClient also do not provide a completion barrier.

Closing the TLS/TUN terminals is intended to unblock blocking I/O, but the controller does not currently prove that every client worker has completed before the teardown coroutine returns or a new service generation starts. This is a deterministic source-level synchronization gap, not proof of a reproduced descriptor leak or cross-generation corruption. A proper fix should add suspendable `cancelAndJoin()` methods per client, ensure mailbox cleanup occurs after worker completion, and have Controller await all workers before final terminal release. This pass records the finding rather than making a broad lifecycle change without focused tests for each client family.

### Remaining boundaries

- `controlMailbox` messages contain phase/result metadata rather than credential payloads; buffered messages are bounded by the Channel capacity and become unreachable with their session bridge after teardown.
- `ConfigClient`, `PPPClient` and `SstpClient` close their mailboxes but do not explicitly drain every queued object. The reviewed generic PPP/SSTP frame types do not expose the same sensitive-field wipe contract as PAP/CHAP/EAP. This is a memory-lifetime hardening opportunity; no claim is made that these non-authentication payloads contain credentials.
- CI run 2570 completed successfully, including SSTP/SoftEther unit tests, instrumentation-test compilation and Pro APK assembly. It does not substitute for physical Android testing or interoperability against the user's real SSTP server.

No production SoftEther engine change or merge to `main` was made.

## Thirty-ninth-pass client-worker teardown barrier (2026-12-16)

### Implementation

The stage-38 synchronization gap is now addressed at the client lifecycle boundary:

- ConfigClient and PPPClient expose suspendable joinAndCleanup() methods. They await their negotiation/control worker and then cancel the closed mailbox.
- SstpClient awaits both request and control workers before cancelling its mailbox.
- PAP, CHAP and EAP no longer rely on asynchronous invokeOnCompletion callbacks as the only cleanup barrier. Their suspendable joinAndCleanup() methods wait for the auth worker, drain queued frames, and then dispose of the mailbox. CHAP/EAP additionally clear their response caches and algorithm-owned authentication secrets after the worker has stopped.
- Controller.kill() now stops and joins the incoming dispatcher, requests cancellation of all clients, then invokes OutgoingManager.cancelAndJoin() to close TLS/TUN and unblock synchronous I/O. Only after that resource-unblock step does it join and clean up every client worker, before the final idempotent terminal close and service-generation transition.

The split between cancel() and joinAndCleanup() is intentional: sequentially joining a client before closing the blocking TLS/TUN resources could wait indefinitely for a worker stuck in synchronous I/O. All clients receive cancellation first; the outgoing manager then closes the resources; the controller finally waits for completion.

### Validation and limits

- Source changes are committed on audit/sstp-module-wiring only.
- Android CI was triggered for the branch head; its result must be checked before treating this pass as validated.
- This pass adds explicit completion barriers but does not yet provide a dedicated deterministic fake-terminal/controller-ordering test. CI compilation and existing JVM suites are necessary but do not prove every blocking-I/O race.
- No physical Android run or real SSTP server interoperability result is claimed.
- No production SoftEther engine change or merge to main was made.
## Fortieth-pass PPP frame disposal and queued-buffer cleanup (2026-12-16)

### Findings and changes

The stage-39 worker barrier stopped consumers before queue cleanup, but generic PPP mailboxes still retained parsed frame payload arrays when a client ended. A focused audit of Frame, LCP/IPCP/IPv6CP frame types, and option packs identified payload storage in LCP holder frames, Configure option packs, LCP authentication options, unknown options, IPCP address options, and IPv6CP identifiers.

Changes on this branch:
- Added an explicit Frame.clearPayloadData() disposal contract. LCP holder-bearing frames and LCP/IPCP/IPv6CP Configure frames recursively zero-fill and detach their owned payload arrays.
- Option packs dispose both known and unknown options; byte-array-backed option implementations zero-fill and detach their arrays.
- ConfigClient and PPPClient now clear each dequeued frame in finally, so normal handling, ignored frames, continue paths, and cancellation all dispose the consumed frame after processing.
- Their joinAndCleanup() methods now drain remaining buffered frames after joining the worker, invoke the same disposal contract, and only then cancel the mailbox. ConfigClient also wipes its outstanding Configure option snapshot.
- Added FramePayloadCleanupTest coverage for LCP holder data, known/unknown Configure option payloads, and LCP Echo payload data.

### Safety and validation boundary

Payload cleanup is performed only after the worker has stopped owning queued frames; consumed frames are wiped in the consumer's finally block. This is application-owned ByteArray cleanup and does not erase copies in TLS providers, JVM internals, socket/kernel buffers, or immutable strings.

Android CI run 2604 initially failed before Gradle could resolve project tasks because the Foojay resolver plugin artifact could not be downloaded. Its failed job was re-run; that retry is running. CI for the later fortieth-pass source changes is queued behind it and has not yet validated this pass. No claim of successful compilation or test execution is made.

No physical Android test or real SSTP server interoperability test is claimed. No production SoftEther engine change or merge to main was made.

## Forty-first-pass SSTP control-packet payload disposal (2026-12-16)

### Findings and changes

A focused ownership review found that parsed SSTP control packets could retain application-owned payload arrays after consumption or cancellation. The affected attributes include Status-Info holder bytes, Call-Connect-Ack Nonce, and Call-Connected Crypto Binding Nonce, certificate hash, and compound MAC.

- Added idempotent `clearPayloadData()` hooks to SSTP Attribute and ControlPacket models.
- Status-Info holder data is zero-filled and detached. Crypto Binding and Crypto Binding Request arrays are zero-filled.
- Call-Connect-Ack, Call-Connected, Call-Connect-NAK, and terminate packets recursively dispose their owned attributes and holder bytes.
- SSTP control and request workers dispose every dequeued packet in `finally`. The request worker copies the Call-Connect-Ack Nonce into the session bridge before packet disposal, preserving the protocol handoff.
- After both workers join, SstpClient drains and disposes any remaining buffered packets before cancelling the mailbox.

### Scope and validation boundary

This disposes only arrays owned by parsed packet/attribute objects. It does not erase copies held by TLS providers, JVM internals, socket/kernel buffers, or immutable strings. Malformed parse paths and failure to enqueue are still reviewed separately; this change does not claim those paths are covered. CI on the updated branch head is required. No physical Android test or real SSTP server interoperability test is claimed, and no merge to main or production SoftEther engine change was made.


### Stage-41 focused disposal tests

Added `SstpControlPacketCleanupTest` to verify Nonce cleanup on Call-Connect-Ack, all three Crypto Binding arrays on Call-Connected, Status-Info and trailing NAK payload disposal, and optional Status-Info disposal on terminate packets. The Call-Connect-Ack test models the post-copy ownership boundary: the packet's Nonce is cleared only after the request worker has copied it into the session bridge.


### Outgoing Crypto Binding buffer lifetime

The outgoing Call-Connected path was also checked: its HLAK cleanup already existed, but the object-owned Nonce/certificate-hash/compound-MAC arrays and the serialized zero-MAC input buffer remained live after the TLS write. The method now retains the serialized packet buffer and, in an outer `finally`, clears that transport buffer, the CMAC input buffer, and the Call-Connected object's binding arrays. This is ordered after the synchronous `SSLTerminal.send(ByteBuffer)` call returns and also runs on failure.


### Incoming parser failure and mailbox handoff

The incoming SSTP control dispatcher now disposes a packet when parsing fails after partially populating an attribute, when no phase mailbox is registered, or when channel handoff throws before ownership transfers. Successfully enqueued packets remain owned by SstpClient and are disposed by its worker or post-join queue drain.


## Forty-second-pass session secret lifetime and teardown (2026-12-16)

### Findings and changes

The reconnect-generation guards were rechecked in `SstpVpnService`: each Controller carries its creation generation; stale teardown cannot close a newer session, and reconnect scheduling checks the expected generation before scheduling and again after its delay. `IncomingManager` unregisters mailboxes by channel identity, preventing an old Controller from unregistering a newer registration.

A remaining session-lifetime gap was found: the server Nonce remained in `SharedBridge.nonce` after it had been copied into the outgoing Call-Connected Crypto Binding, and the bridge retained its authentication fields until garbage collection.

- Clear the bridge Nonce immediately after the single outgoing Crypto Binding attempt, including failure paths.
- Add `SharedBridge.clearSessionSecrets()` to zero Nonce and any remaining HLAK, then clear the HLAK reference, hash protocol selector, and authentication protocol marker.
- Invoke session-secret cleanup from `Controller.closeTerminals()` in `finally`, after all client workers have been joined and regardless of terminal close errors.
- Clear the serialized terminal control packet buffer and packet-owned payload in `sendLastPacket()`.

### Validation boundary

The generation checks and mailbox identity checks are source-reviewed; this change does not alter their synchronization. The bridge cleanup runs only after the worker join barrier, so it does not race the SSTP handshake's Nonce copy. CI is required for the updated head. No real-server SSTP or physical Android validation is claimed.


## Forty-third-pass TLS application and record-buffer lifetime (2026-12-16)

### Findings and changes

A source review of `SSLTerminal` confirmed that the socket write is synchronous, but the reusable encrypted `outboundBuffer` retained the last TLS record after `OutputStream.write()` returned. The HTTP/handshake replay queue also retained decrypted application bytes after they had been fully copied to the SSTP parser, and any unconsumed replay bytes survived until garbage collection.

- Added a bounded heap-ByteBuffer disposal helper that zero-fills the complete backing array and resets the buffer state.
- Encrypted outbound TLS records are now wiped in a `finally` immediately after each synchronous socket write returns or throws.
- `PendingApplicationData` now wipes its owned backing array when fully drained and exposes an explicit cleanup path for pending bytes abandoned during teardown.
- `SSLTerminal.closeAndJoin()` clears pending application data and the inbound encrypted-record and outbound TLS-record buffers only after setup has joined. The Controller calls this after incoming dispatch, outgoing I/O, and all protocol workers have stopped, so the cleanup does not race an active unwrap/wrap or socket write.
- Added a regression test for explicit disposal of unconsumed pending application data.

### Boundaries

This covers application-owned heap buffers only. It cannot erase SSLEngine/provider internals, JVM copies, socket/kernel buffers, immutable proxy credential strings, or the caller-owned PPP receive buffer. No TLS engine destruction API is available through the current SSLEngine contract. This is source-level hardening plus CI; it is not a physical Android test or a live SSTP interoperability result.

No change was made to `main` or the production SoftEther engine.


## Forty-fourth-pass PPP/IP plaintext buffer lifetime (2026-12-16)

### Findings and changes

The data-plane review found three application-owned plaintext retention points beyond the TLS record buffers addressed in pass 43:

- `OutgoingManager.mainBuffer` aggregates raw PPP/IP payloads before TLS wrapping and previously retained the completed batch until the next clear/reuse.
- The two TUN read buffers owned by the retrieve worker retained IP datagrams for the entire session and were not explicitly erased when that worker ended.
- `IncomingManager` used a reusable aggregate TLS-plaintext buffer. Successfully parsed SSTP frames and any partial tail could remain in its backing array after consumption or worker termination.

Changes now wipe the outgoing aggregate immediately after the TLS send attempt returns, wipe both TUN read buffers in the retrieve worker's `finally` after descriptor shutdown/join, wipe each synchronously consumed incoming frame while preserving coalesced unread frames, and wipe the complete incoming aggregate on dispatcher completion. The frame-range helper validates its bounds and is isolated for regression testing.

These changes do not wipe kernel TUN/socket buffers, SSLEngine internals, copies made by Android/JVM, or parser-owned protocol objects; those have separate ownership and cleanup paths. The changes are confined to application-owned heap buffers and do not alter packet contents or wire framing.

## Forty-fifth-pass authentication-frame disposal wiring (2026-12-16)

### Finding

A review of the generic PPP frame disposal path found that CHAP, EAP, and PAP frames implemented protocol-specific `clearSensitiveData()` methods, but did not override the generic `Frame.clearPayloadData()` hook used by PPP consumers and mailbox drains. As a result, the existing worker `finally` blocks and post-join queue cleanup did not reach those authentication payload arrays.

PAP Authenticate-Ack/NAK frame reuse also did not clear a previously parsed message before attempting to parse the next packet. A malformed or empty subsequent acknowledgement could therefore leave the prior message array attached to the reused frame object.

### Changes

- CHAP, EAP, and PAP base frame classes now delegate `clearPayloadData()` to their protocol-specific `clearSensitiveData()` implementation. The existing generic consumer and queue-drain cleanup paths now reach authentication payloads.
- PAP Authenticate-Ack/NAK parsing clears the previous message before reading a new packet, including malformed and empty packets.
- CHAP/EAP cleanup tests now invoke the generic disposal contract rather than calling the specialized helper directly.
- PAP tests cover generic credential disposal, idempotence, and acknowledgement-message disposal/reuse.

### Validation boundary

The changes are isolated to the SSTP module and this audit branch. CI on the resulting branch head is required before considering the change validated. No physical Android test or real SSTP server interoperability test is claimed. No merge to `main` or production SoftEther engine change was made.


## Forty-sixth-pass EAP-MSCHAPv2 temporary-payload lifetime (2026-12-16)

### Finding

`parseEAPMSCHAPV2Message()` intentionally copies the inner MS-CHAPv2 payload out of the EAP Request. The caller previously retained that parser-owned copy after processing Challenge, Success, Failure, malformed inner fields, and early-return paths. The parsed Challenge/Response and Success field objects also own additional byte-array copies, and the generated client response serialization created another temporary array.

### Changes

- Added an explicit `clear()` method to `EAPMSCHAPV2Message` and call it from a `finally` covering every opcode and early-return path.
- Wipe parsed server challenge value/name arrays after use.
- Wipe the generated MS-CHAPv2 response value/name arrays after serialization and wipe the temporary serialized response array after it has been copied into the EAP response.
- Wipe the parsed authenticator-success message after verification, regardless of verification outcome.
- Added unit coverage proving that the parsed inner payload is an owned copy, that disposal zeroes only that copy, and that malformed declared lengths are rejected.

### Validation boundary

Code and unit-test commits: `9f9e0df5a0259bfb11a077d6f83fa09f129eb678` and `86125a55cfb1f6b8b740ffd17cbd62a4b4f0656b`. Android CI run `49866525224` was observed pending at the time of this report; do not count this pass as CI-validated until that exact run completes successfully. This is application-owned heap-buffer cleanup only; it cannot erase JVM/provider cryptographic internals or immutable strings. No physical-device or live VPN Gate interoperability test is claimed. Changes remain isolated to `audit/sstp-module-wiring`; no merge to `main` or production engine change was made.


### CI rerun note

The first push-triggered run `49866525224` for test commit `86125a55cfb1f6b8b740ffd17cbd62a4b4f0656b` was cancelled before jobs were exposed. A later documentation commit superseded the run while it was pending. Validation remains **PENDING**; the latest branch head must receive a fresh complete Android CI run before this pass can be accepted.


## Forty-seventh-pass stale underlying-network callback isolation (2026-12-16)

### Finding

`SstpVpnService.handleUnderlyingNetworkUnavailable()` performed its initial selected-network check before launching a coroutine, but the coroutine did not retain the session generation that owned the callback. Android network callbacks are asynchronous. A delayed `onLost`/capabilities event from an older session could therefore execute after a newer session had selected the same `Network` object and established a tunnel, then mistakenly request teardown of the newer Controller.

### Change

- Capture the current session generation when the network event is received.
- Revalidate that generation inside the service monitor before inspecting the selected network, connected state, recovery coalescing flag, or active Controller.
- Retrieve the active Controller and set the recovery-pending flag in the same synchronized section. A later session transition cannot cause the callback to select a different generation's Controller.
- Ignore delayed events whose captured generation no longer matches the live session.
- Added pure JVM regression tests for both stale-generation rejection and current-generation acceptance.

The change is confined to `audit/sstp-module-wiring`. It does not alter first-connect retry policy, TLS validation, protocol negotiation, or production engine selection.

### Validation boundary

- Code commits: `5ae1d04353ac43a410ee9adfc71bc1c8b7b11f01` (policy), `eeb289a1b483bff20327b355883a8093eb3aef40` (service integration), and `ce848931198efcd56b672bc132b3541bbbbb0d3a` (regression tests).
- Android CI run `49866735376` completed successfully for the earlier EAP-MSCHAPv2 cleanup head `0ec653687d96cc8b20db93f403c577695604581e`. It is not validation of the later network-callback change.
- No push-triggered CI run was returned for the current head when checked. The new regression tests and service integration therefore remain **CI PENDING**.
- No physical Android test or live SSTP interoperability result is claimed. In particular, a deterministic Android callback/session race test remains desirable; the pure policy tests verify the generation predicate, while CI compilation/unit tests will validate integration.
- No merge to `main` or production SoftEther engine change was made.


## Forty-eighth-pass TLS/TUN teardown and descriptor ownership review (2026-12-17)

### Review scope

Re-read the current branch implementations of `SstpVpnService.onDestroy()`, `Controller.kill()`, `OutgoingManager.cancelAndJoin()`, `SSLTerminal.close()/closeAndJoin()`, and `IPTerminal.initialize()/close()`. Traced normal disconnect, service destruction, partial TLS setup, partial TUN setup, and teardown while blocking data-plane I/O is active.

### Source-level findings

- `Controller.kill()` runs teardown in an independent IO scope and enters `NonCancellable`; the service can cancel its own connection scope after requesting cleanup without cancelling the descriptor-release sequence.
- Teardown stops the network observer and orchestration first, stops inbound dispatch, cancels protocol workers, then closes TUN and TLS sockets before joining the blocking data-plane workers. This ordering is intentional: cancellation alone cannot interrupt Java socket/TUN stream calls.
- `OutgoingManager.cancelAndJoin()` closes the TUN descriptor and TLS socket independently under `runCatching`, then joins both data-plane jobs. The Controller subsequently performs idempotent terminal cleanup and waits for TLS setup to finish before wiping TLS-owned heap buffers.
- `SSLTerminal.registerSocket()` refuses to publish a socket after closure; a socket created in the close race is immediately closed. TLS setup has a bounded deadline, and `closeAndJoin()` waits for setup before clearing reusable TLS/replay buffers.
- `IPTerminal.initialize()` stores the established `ParcelFileDescriptor` before creating either stream. If stream construction fails, it closes the descriptor. A null `Builder.establish()` result is converted into a controlled connection error. `IPTerminal.close()` detaches its descriptor first, making repeated close calls harmless.
- Service destruction invalidates the session generation and unregisters the callback before requesting controller teardown. The teardown job is intentionally asynchronous and independent of the service scope; Android process termination can still pre-empt any in-process cleanup, which cannot be guaranteed away by this implementation.

### Conclusion and limits

No additional deterministic source-level descriptor leak, TLS socket publication race, or cleanup-order defect was established in this pass. No speculative code changes were made. The review does not prove that every Android device/kernel reliably interrupts a blocked TUN read or socket write when its descriptor is closed; that remains a physical-device validation item. It also does not establish successful TLS/SSTP/PPP interoperability with a live server.

### CI status refresh

- Android CI run `49883192058` (run 2826), for callback-generation commit `f0731af7231c5b6b394bbaef69f46bbd6158ce43`, completed successfully. Unit tests, SSTP/Split-routing/SoftEther tests, instrumentation-test compilation, Debug APK assembly, and signed ARM64 Release APK build/upload all succeeded.
- Android CI run `49884823385` (run 2833), for branch head `80e5053157358fc4e6f30d06a8e6e69c98b30cfa`, completed successfully. The `build-pro` job and all applicable steps succeeded; optional AAB, per-ABI, and publish steps were skipped by workflow conditions.
- The earlier formatting-cleanup run `49883237147` (run 2827) remains cancelled and is superseded by the successful head run above.

No new code or unit tests were added in this pass. No physical Android test or live VPN Gate SSTP test is claimed. Changes remain isolated to `audit/sstp-module-wiring`; no merge to `main` and no production SoftEther engine change was made.
