# SoftEther Official Data-Plane Audit

**Status:** source audit only; no runtime tuning approved  
**Upstream:** SoftEtherVPN/SoftEtherVPN, Developer Edition 5.02  
**Pinned source:** `5be682bda753b65a24b9ee87edf336a105a9a87a`  
**Scope:** Cedar connection queues, UDP acceleration packet sizing, MTU/MSS assumptions, compression accounting.

## 1. UDP acceleration sizing

The pinned source defines `MTU_FOR_PPPOE` as `1500 - 46 = 1454` in `src/Mayaqua/TcpIp.h`.

At UDP accelerator creation, `UDP_ACCEL.MaxUdpPacketSize` is derived from that fixed baseline by subtracting the outer IP header (20 bytes for IPv4 or 40 for IPv6) and UDP header (8 bytes). This yields a maximum UDP payload budget of:

| Outer transport | Baseline | IP + UDP overhead | UDP payload budget |
|---|---:|---:|---:|
| IPv4 | 1454 | 28 | 1426 bytes |
| IPv6 | 1454 | 48 | 1406 bytes |

This is a fixed PPPoE-oriented assumption, not a measured path-MTU result. The current implementation does not prove that the path supports this size end-to-end. Tunnels, mobile carriers, NATs, and additional encapsulation can impose a smaller effective MTU. Do not raise this limit without packet-capture and loss/fragmentation tests.

### Calculated inner MSS

`UdpAccelCalcMss()` starts from the same 1454-byte baseline and subtracts:
- outer IP header: 20 bytes (IPv4) or 40 bytes (IPv6);
- outer UDP header: 8 bytes;
- encrypted V1 packet IV: 20 bytes;
- cookie: 4 bytes;
- local and remote ticks: 16 bytes total;
- payload length and compression flag: 3 bytes;
- encrypted packet verification field: 20 bytes;
- inner Ethernet, IPv4, and TCP headers: 14 + 20 + 20 bytes.

Therefore, the source formula gives **1309 bytes for IPv4 outer transport** and **1289 bytes for IPv6 outer transport** in encrypted mode. In plaintext mode, the IV and verification deductions are omitted, giving 1349 and 1329 bytes respectively.

The function uses V1-sized deductions (20-byte IV and 20-byte verification field) even when the negotiated accelerator version is greater than 1. V2 uses a 12-byte IV and a 16-byte Poly1305 tag with ChaCha20-Poly1305, so this formula is 12 bytes more conservative for V2. The negotiated version and actual packet format must still be verified before changing the formula.

The calculated MSS is also not a universal Android TUN MTU setting. It is an estimate for the inner TCP payload in the UDP-accelerated path. Keep it separate from the MTU configured on VpnService's TUN interface.

The pinned `src/Cedar/Hub.c` path consumes `UdpAccelMss`: when TCP MSS adjustment is enabled, it takes the minimum of the hub-level target, the session-level adjustment, and the UDP-acceleration MSS (or the R-UDP MSS when UDP acceleration is not established), then applies `AdjustTcpMssL2()`. Thus the calculated value participates in TCP MSS clamping; it is not merely diagnostic metadata. The exact applicability depends on the packet path and whether the Hub option has disabled TCP MSS adjustment.

## 2. Cedar queue limits and backpressure

In `src/Cedar/Cedar.h`, normal-build defaults include:
- `MAX_PACKET_SIZE = 1600` bytes;
- `UDP_BUF_SIZE = 32 KiB`;
- `MAX_SEND_SOCKET_QUEUE_SIZE = 1600 × 1600 = 2,560,000` bytes;
- `MIN_SEND_SOCKET_QUEUE_SIZE = 1600 × 200 = 320,000` bytes;
- `MAX_BUFFERING_PACKET_SIZE = 1600 × 1600 = 2,560,000` bytes;
- `MAX_SEND_SOCKET_QUEUE_NUM = 128` packets per processing batch.

With `USE_STRATEGY_LOW_MEMORY`, the corresponding defaults are 320,000 bytes maximum send-socket queue, 80,000 bytes minimum send-socket queue, and 480,000 bytes per-connection buffering cap. The 128-packet processing batch and 1600-byte packet limit remain separately defined.

The connection sender computes a per-socket FIFO quota as:

`max(MAX_SEND_SOCKET_QUEUE_SIZE / Session.MaxConnection, MIN_SEND_SOCKET_QUEUE_SIZE)`

When that socket's `SendFifo->size` reaches the quota, the current code drains and frees every block in the selected connection send queue rather than applying a bounded oldest-packet or newest-packet drop policy. This is an important congestion/backpressure behavior: a slow or blocked socket can cause a burst of queued data to be discarded. The exact user-visible impact depends on the active TCP socket set, queue state, and session configuration.

Separately, `Session.c` stops admitting packets once `CurrentSendQueueSize` exceeds `MAX_BUFFERING_PACKET_SIZE`; it frees newly acquired packets while over the limit. The queue item limit is also checked against `MAX_STORED_QUEUE_NUM` (default 1024, or 384 in low-memory mode).

## 3. Compression accounting

The session packet adapter calls `NewBlock(packet, packet_size, s->UseCompress ? 1 : 0)`. When compression is enabled, `NewBlock` stores the compressed representation in `BLOCK.Size` and preserves the original size in `BLOCK.SizeofData`.

The current queue byte accounting increments `CurrentSendQueueSize` by `b->Size`, i.e. compressed bytes, while traffic statistics can use `SizeofData` for original payload bytes. This distinction must be preserved in any future queue instrumentation or tuning. Compression can reduce queued memory for compressible traffic but adds CPU cost; it should not be assumed to improve latency or throughput for already-compressed/encrypted payloads.

## 4. UDP acceleration readiness, keepalive, and transport fallback

`UdpAccelIsSendReady()` does not mean merely that a UDP socket exists. It first requires an initialized accelerator and a known peer IP/port. When the caller requests the keepalive check, it also requires a recent receive timestamp and a continuous stable receive period. The source constants are:

| Mode | Keepalive interval | Receive timeout | Stable receive period before considered ready |
|---|---:|---:|---:|
| Normal detection | randomized 1–3 s | 9 s | 10 s |
| Fast detection | randomized 0.5–1 s | 2.1 s | 10 s |

The intervals are randomized in the source. A missed receive timeout resets `FirstStableReceiveTick`; UDP acceleration is not considered ready again until the stable receive window is re-established. Fast detection therefore reacts much sooner to an inactive UDP path, but it does not shorten the 10-second stable qualification period.

`Connection.c` shows an important resilience property: UDP acceleration is an alternate data path, not the only transport for an established session. When the accelerator is ready, queued packets are sent with `UdpAccelSendBlock()`. If it is not ready, the sender falls through to the R-UDP bulk path when that feature is enabled and its bulk tube is available; otherwise it writes through the ordinary TCP send FIFO. The receive loop separately polls the UDP accelerator and admits received UDP blocks only while its configured session path is active. Thus a failed UDP probe should normally mean loss of acceleration and fallback to the established stream path, not necessarily loss of the VPN session.

There is also a receive-side fairness/drop condition: after UDP packet parsing, `Connection.c` frees a received block when the Cedar queue-budget balance is zero. This is a deliberate overload guard, but it means UDP packets can be discarded under global processing-budget pressure even when authentication and packet parsing succeeded. Any future telemetry should distinguish malformed/authentication-failed packets from valid packets dropped due to queue budget.

`UdpAccel.c` V2 packet handling uses a 12-byte IV and 16-byte AEAD tag; packet encryption/decryption is performed with `CipherProcessAead()`. The V2 sender can add up to `UDP_ACCELERATION_MAX_PADDING_SIZE` (32 bytes) of random padding, bounded by the selected `max_size`, before AEAD sealing. Consequently, observed UDP datagram size can be larger than the encoded inner data plus fixed protocol headers, and packet-size measurements must include padding.

## 5. V2 AEAD packet handling and replay-window observations

The pinned `UdpAccel.c` implements V2 with separate send and receive `ChaCha20-Poly1305` cipher contexts. Each UDP accelerator generates a 128-byte V2 common key and an initial 12-byte IV using the SoftEther random-byte helper. During initialization, the encrypt context is keyed with the local V2 key and the decrypt context with the peer-provided key. The 12-byte IV is carried in the datagram; the packet body (cookie, ticks, payload length, flags, data, and optional padding) is authenticated/encrypted, with a 16-byte AEAD tag appended. No associated-data bytes are supplied to `CipherProcessAead()` in these call sites.

After a successful send, the next IV is updated from the first 12 bytes of the just-produced ciphertext. The receive path uses the transmitted IV for AEAD verification/decryption. This is a stateful IV evolution scheme, so packet loss/reordering behavior and independent direction state need careful end-to-end testing; do not replace it with a conventional counter or random-per-packet IV without protocol compatibility analysis.

On receive, the cookie must match the local accelerator cookie before packet fields are accepted. The code also checks peer ticks against `LastRecvYourTick` and `UDP_ACCELERATION_WINDOW_SIZE_MSEC`; an old tick outside the configured window is rejected. It updates the remembered tick values using `MAX()` and refreshes the source IP/port only when the received tick advances beyond the last source-update tick. This is a bounded time-window check, not an obvious strict monotonically increasing packet sequence/replay bitmap: duplicate packets whose tick remains inside the accepted window are not rejected by that comparison alone. AEAD prevents undetected modification, but it does not by itself prevent replay of a previously valid datagram. Whether other session-level checks close this gap must be established before making a security claim.

V2 padding is added before AEAD sealing to make protocol identification harder. The current implementation fills the selected padding bytes with zeroes and uses `rand() % pad_size` to choose a length up to 32 bytes (subject to `max_size`). This padding is not a cryptographic secret and should not be treated as entropy. The security property comes from AEAD, not from padding.

### Follow-up tests required

1. Send duplicate authenticated datagrams within and outside the tick window and record whether each is delivered.
2. Reorder valid datagrams and drop selected datagrams to test IV evolution and recovery.
3. Verify both directions use independent key/IV state and that reconnects create fresh key material.
4. Test cookie mismatch, tag corruption, truncation, and oversized padding boundaries.
5. Confirm whether Cedar/session layers add any replay protection beyond the tick-window check before describing V2 as replay-resistant.

## 6. MTU normalization observed in bridge code

`NormalizeEthMtu()` only raises the bridge Ethernet MTU when the bridge backend reports that MTU changes are supported and the received/sent packet is larger than the current MTU. It does not lower MTU in response to fragmentation, ICMP feedback, or path-MTU discovery. This bridge helper is not a dynamic path-MTU controller for the Android UDP tunnel.

## 7. Engineering decisions

1. Keep the upstream PPPoE-derived limits unchanged in this audit phase.
2. Do not equate `UdpAccelCalcMss()` with the Android TUN MTU.
3. Before any MTU/MSS adjustment, test IPv4 and IPv6 independently and capture outer UDP packet sizes; include Wi-Fi, mobile data, and constrained/fragmenting paths.
4. Add queue instrumentation before changing queue constants: per-session enqueue/dequeue bytes, FIFO high-water mark, queue-drop count/bytes, drop reason, and time spent above thresholds.
5. Evaluate whether draining the entire selected queue on FIFO quota exhaustion is acceptable for an interactive VPN. Any alternative drop policy must preserve packet ordering and TCP backpressure semantics and must be stress-tested.
6. Measure compression CPU time, compressed/uncompressed byte ratios, and latency under mixed workloads before changing compression defaults.

## 8. Evidence files

All observations above are from the pinned upstream commit, principally:
- `src/Mayaqua/TcpIp.h` — PPPoE MTU baseline;
- `src/Cedar/UdpAccel.c` and `src/Cedar/UdpAccel.h` — UDP packet sizing and MSS calculation;
- `src/Cedar/Connection.c` — queue draining, UDP accelerated send path, and bridge MTU normalization;
- `src/Cedar/Session.c` — packet admission and compression accounting;
- `src/Cedar/Cedar.h` — queue and packet constants.

No performance claim or production tuning change is implied by this source audit.


## 6. V2 key sizing, AEAD implementation, and endpoint migration

A closer trace through `src/Mayaqua/Encrypt.c` refines the V2 key-size description:

- `NewCipher("ChaCha20-Poly1305")` resolves the OpenSSL cipher and records `EVP_CIPHER_key_length()` in `CIPHER.KeySize`.
- For OpenSSL ChaCha20-Poly1305, the cipher key length is 32 bytes. `SetCipherKey()` passes the supplied key pointer to `EVP_CipherInit()`, which consumes the cipher's defined key length.
- Cedar's V2 common-key fields and PACK exchange are 128 bytes, but the AEAD cipher does not thereby use a 128-byte ChaCha20 key. The source passes the 128-byte buffer directly; the effective key consumed by this cipher is 32 bytes. The remaining bytes are not additional key bits for ChaCha20-Poly1305. This is a source-level observation, not a recommendation to resize the protocol field; preserve the wire format unless interoperability analysis proves a safe change.

The AEAD helper reinitializes the operation IV with `EVP_CipherInit_ex()`, sets the received tag before decryption, runs `EVP_CipherUpdate()`, and relies on `EVP_CipherFinal_ex()` to authenticate the tag. A failed final operation returns zero, and Cedar drops the packet. The V2 receive parser performs this AEAD verification before parsing the cookie, ticks, payload length, or flags. Thus unauthenticated header bytes are not processed as trusted packet metadata. The current call sites pass no AAD.

### NAT mapping and source endpoint updates

The accelerator starts with the peer's detected IP and reported IP/port supplied by the control-plane exchange. During receive processing, it can update the active peer IP/port from the actual UDP source address, but only when the packet's acknowledged peer tick (`your_tick`) advances beyond `LastSetSrcIpAndPortTick`. This is more selective than blindly adopting the source address of every authenticated datagram. The update still depends on the tick protocol and should be tested under NAT rebinding and path migration.

The NAT-T helper resolves a generated registration hostname through `GetIP4Ex()`. Before successful resolution, its retry wait grows linearly from the configured 5-second interval up to a 150-second cap; the constants also define a 5-minute post-success refresh interval. The helper is bypassed when `NoNatT` is set, and IPv6 accelerators force `NoNatT = true`. This lookup is a separate NAT-T discovery mechanism; it should not be confused with the peer's detected UDP source address or with the VPN server's TLS hostname identity.

### Additional validation cases

6. Capture the effective `EVP_CIPHER_key_length()` in the Android build and assert it is 32 for the resolved ChaCha20-Poly1305 implementation; verify both endpoints interoperate using the unchanged 128-byte control-plane field.
7. Test NAT rebinding with authenticated packets whose `your_tick` is unchanged, stale, and advancing; confirm exactly when the peer endpoint is updated.
8. Test NAT-T DNS resolution failure/recovery, retry backoff cap, IPv4-only behavior, and the `NoNatT` path independently from ordinary UDP acceleration.
9. Verify malformed/truncated V2 payloads and authenticated packets with trailing padding are bounded by the datagram size and cannot cause out-of-bounds parsing.


## 7. UDP V2 negotiation, transport fallback, NAT rebinding, and Android socket path

This section traces the pinned upstream commit `5be682bda753b65a24b9ee87edf336a105a9a87a` across `Cedar/Protocol.c`, `Cedar/Connection.c`, `Cedar/UdpAccel.c`, and `Mayaqua/Encrypt.c`, then compares the Android-only VpnM patch contract.

### Negotiation and directional key exchange

- Client capability advertisement includes `udp_acceleration_max_version = 2` and a client-generated V2 common-key field. The server selects V2 when the client maximum is at least 2; otherwise it selects V1. The server response carries its own V2 common-key field, cookies, peer address/port and selected version. The control exchange is part of the authenticated SoftEther session; do not move these fields to an unauthenticated side channel.
- `NewUdpAccel()` independently randomizes a 128-byte local V2 key field and a 12-byte initial IV. Each peer's local key is its send-direction key; the remote key is installed as the receive-direction key. This gives independent send/receive key contexts in each direction.
- The 128-byte V2 protocol field is not a 128-byte ChaCha20 key. `NewCipher("ChaCha20-Poly1305")` sets `CIPHER.KeySize` from `EVP_CIPHER_key_length()`; OpenSSL ChaCha20-Poly1305 consumes 32 bytes. `SetCipherKey()` passes the field pointer to EVP, so the effective cipher key is the first 32 bytes. Keep the 128-byte protocol field unchanged for wire compatibility; a future diagnostic should assert the runtime cipher key size and test both directions.
- The server can disable UDP acceleration at Hub level. The client can decline it. A same-LAN/VPN-Azure guard also disables it to avoid a packet loop. Failure to allocate or initialize the UDP accelerator disables the feature rather than preventing the TCP session from existing.

### Data transport fallback is explicit

In `ConnectionSend()`, the send priority is:
1. UDP acceleration when `UdpAccelIsSendReady(..., true)` succeeds;
2. R-UDP bulk when enabled and a bulk tube is available;
3. ordinary TCP socket framing otherwise.

Therefore UDP acceleration is opportunistic, not a hard dependency. A UDP path that is not yet stable should normally result in TCP carrying the traffic. This is a key resilience property for cellular networks, restrictive NATs and UDP-blocked Wi-Fi. However, the code also marks the UDP accelerator fatal on certain non-ignored SendTo/RecvFrom errors; session-level behavior for those errors must be verified against the surrounding Session fatal-error handling.

### Keepalive and qualification thresholds

- Normal keepalive interval: randomized 1–3 seconds; receive timeout: 9 seconds.
- Fast detection: randomized 0.5–1 second; receive timeout: 2.1 seconds.
- Both modes require a 10-second stable receive interval before UDP is considered ready. A timeout resets the stable-window start.
- When the peer is not ready, the sender may send keepalives to alternate reported/NAT-T IP and port combinations. This is a recovery probe, not proof that the alternate endpoint has authenticated or become the active peer.

### NAT rebinding and source-address learning

- The receiver accepts a packet only after AEAD authentication (V2), cookie match, structural bounds checks and the Tick-window check.
- It updates the remembered peer source IP/port only when the packet's `your_tick` advances beyond `LastSetSrcIpAndPortTick`. This prevents every authenticated packet from arbitrarily replacing the endpoint, but it is not cryptographic address validation by itself. Test NAT rebinding with stale, equal and advancing acknowledgements, including simultaneous path changes.
- TCP keepalive frames carry the local NAT-T-observed IP and port. The peer parses those markers and records alternate destination candidates. During UDP recovery it probes combinations of current, reported and NAT-T endpoints.
- NAT-T discovery is IPv4-only in this helper: IPv6 accelerators set `NoNatT`. It resolves a generated registration hostname and retries with a linearly increasing delay capped at the configured maximum. Direct-IP VPN destination override and NAT-T discovery are distinct DNS/network paths.

### Replay and receive-queue implications

- The V2 Tick check rejects packets that are older than the 30-second window; an equal Tick is not rejected by this condition. The stored values are updated with `MAX()`. This is not a strict sequence-number replay bitmap. An authenticated duplicate inside the window may therefore pass this specific gate. Whether duplicate inner packets are suppressed later is not established by this source trace; do not call this a confirmed exploitable replay vulnerability without an end-to-end test.
- After packet parsing, `ConnectionReceive()` can still discard a valid UDP block if Cedar's global queue-budget balance is zero. It also rejects blocks larger than `MAX_PACKET_SIZE`. Instrumentation should count authenticated packets, queue-budget drops, oversized blocks, and delivered packets separately.

### Android outbound socket-protection coverage

The VpnM Android-only patch inserts fail-closed protection at four central Mayaqua creation sites in the disposable pinned checkout:
- outbound TCP IPv4 and IPv6, before optional local bind/connect;
- ephemeral UDP IPv4 and IPv6 (`port == 0`), before bind.

Listeners, raw sockets and the IPv6 capability probe are intentionally excluded. A source scan of pinned `Network.c` found the other direct TCP socket constructors are the IPv4/IPv6 listeners or the non-networking IPv6 capability probe; the ordinary outbound IPv4 connector and IPv6 connect worker are the two TCP hooks. The UDP constructors cover Cedar's ephemeral UDP accelerator/R-UDP sockets. Still verify at runtime that every actual Cedar/Mayaqua outbound path reaches these constructors; future upstream changes must fail the exact-anchor patch and require a fresh audit.

The Java callback protects the descriptor first and then binds the same socket to the selected validated physical Android `Network`. No callback, no selected physical network, a Java exception, protect failure or bind failure is fail-closed. The native callback gate counts in-flight JNI callbacks and its clear barrier waits for them to exit. The isolated instrumentation probes cover TCP4, TCP6, UDP4 and UDP6 callback wiring; these are not yet evidence of end-to-end VPN traffic on a production service.

### Android TUN and production boundary

The current Android session owner and `OfficialSoftEtherTestVpnService` are isolated development/acceptance code. The owner borrows the exact service-owned TUN descriptor only while the ownership coordinator pins it; teardown stops and joins native VLan workers before releasing the descriptor and then clears callback gates. The production VpnM VPN service is not yet wired to this owner. The official JNI CI success proves compilation/package and source-contract checks, not production socket routing, TUN traffic or leak prevention.

### Next high-value tests

10. Add a deterministic V2 packet harness for duplicate/reordered/lost datagrams, same-Tick duplicates, stale Tick boundaries and both send directions; assert exact delivered inner-packet counts.
11. Add NAT rebinding tests for source IP/port change with unchanged, stale and increasing `your_tick`; include NAT-T alternate endpoint discovery and recovery.
12. Add counters/diagnostics for UDP AEAD failure, cookie mismatch, Tick-window rejection, malformed length, Cedar queue-budget drop, UDP send/receive fatal errors, and TCP/R-UDP fallback transitions. Avoid logging keys, IV secrets or payloads.
13. On Android, run the four socket hooks against a validated physical Network while a VPN TUN exists; confirm the control TCP connection, NAT-T UDP and accelerator UDP never route recursively into the VPN. Repeat across Wi-Fi/mobile handover.
14. Do not tune MTU, MSS, keepalive, compression or queue quotas until packet-size, loss, retransmit, CPU, queue-depth and latency telemetry is available on representative networks.


### Correction / qualification: UDP fallback versus fatal socket errors

The ordinary send-path fallback described above applies when UDP is not qualified as ready (for example, keepalive timeout or stability window reset). It must **not** be generalized to all UDP failures:

- `UdpAccelSend()` sets `FatalError = true` when `SendTo()` fails and the socket does not have `IgnoreSendErr` enabled.
- `UdpAccelPoll()` similarly marks a fatal error on a serious `RecvFrom()` error, or after the configured tolerated-error count is exceeded.
- `Session.c` checks `UdpAccel->FatalError` and turns it into `ERR_DISCONNECTED` / session failure.
- Thus a transient loss of UDP readiness normally falls back to TCP, but a hard UDP socket error can still terminate the whole SoftEther session. This distinction matters for Android network handover, where an old-network UDP socket may become unusable after Wi-Fi/mobile transitions.

A required Android acceptance test is to force an underlay handover while UDP acceleration is active and observe whether Mayaqua's bound UDP socket remains valid, is recreated/rebound, or triggers `FatalError`. Do not claim seamless UDP-to-TCP recovery for hard socket errors until that test passes. The TCP control/data socket and UDP accelerator socket may have different lifetimes across Android `Network` changes.


### UDP socket-error classification detail (important for Android handover)

The fatal-error path is narrower than a blanket statement that any network error disconnects the session:

- `SendToEx()` / `SendTo6Ex()` classify common datagram errors such as `ECONNREFUSED`, `ECONNRESET`, `EMSGSIZE`, `ENOBUFS`, `ENOMEM`, `EINTR`, `ENETUNREACH`, `EHOSTUNREACH`, `EADDRNOTAVAIL` and `EINVAL` as ignorable (`IgnoreSendErr=true`). `UdpAccelSend()` does not set `FatalError` for these classified failures. Unclassified send errors can set it immediately.
- `RecvFrom()` / `RecvFrom6()` similarly classify a set of common errors as ignorable. In `UdpAccelPoll()`, more than `MAX_NUM_IGNORE_ERRORS=1024` ignored receive errors in a single polling drain also becomes fatal; unclassified receive errors are fatal immediately.
- `SOCK_LATER` is a no-data/nonblocking condition, not a fatal socket error.

So the correct engineering conclusion is: SoftEther tolerates many expected UDP network errors and falls back to TCP while UDP readiness is lost, but it does not guarantee survival of every socket invalidation or unclassified Android underlay error. Test the actual errno/error distribution during Android Wi-Fi/mobile handover before changing error policy. Do not broadly convert all errors to ignorable: that could hide a permanently broken descriptor and cause silent stalls.


## 9. UDP V2 replay, duplicate delivery, and IV reordering — deeper source trace

This section follows one authenticated V2 datagram from `UdpAccelProcessRecvPacket()` through `UdpAccelPoll()`, `ConnectionReceive()`, and `SessionMain()` in the pinned upstream commit.

### Duplicate acceptance is not prevented by the observed Tick gate

The V2 receive parser:
1. Reads the 12-byte IV from the datagram and authenticates/decrypts the body with `CipherProcessAead()`.
2. Checks the local cookie.
3. Reads `my_tick` and `your_tick`.
4. Rejects only when `my_tick < LastRecvYourTick` **and** the difference is at least `UDP_ACCELERATION_WINDOW_SIZE_MSEC`.
5. Updates both remembered values with `MAX()`.
6. Creates a new `BLOCK` for every non-empty inner payload that passes those checks.

Consequences from the exact condition:
- A packet with the same `my_tick` as the previously accepted packet is not rejected by the stale-tick condition.
- A previously captured, byte-identical V2 datagram replayed while its tick remains within the accepted window can authenticate again (AEAD authenticates integrity/origin under the session key; it does not provide freshness).
- This is not merely theoretical at the parser boundary: each accepted copy becomes a new block and is inserted into `UDP_ACCEL.RecvBlockQueue`.

### No subsequent duplicate filter found in the traced Cedar delivery path

`ConnectionReceive()` drains `RecvBlockQueue`, checks packet size and Cedar queue budget, then calls `InsertReceivedBlockToQueue(c, b, true)`. That function enqueues the block subject to the queue-count limit; it does not compare packet contents, ticks, or a packet sequence number.

`SessionMain()` then drains `c->ReceivedBlocks` and calls `pa->PutPacket(s, b->Buf, b->Size)` for each block. No duplicate-suppression check is present in this traced handoff. Therefore, for the SoftEther UDP-acceleration receive path audited here, a duplicate accepted by the Tick gate can be delivered again to the packet adapter. Whether a particular Android TUN/network stack or higher-layer protocol masks the effect is outside this source-level conclusion.

This is a concrete replay-hardening gap in the observed path, but it is **not** by itself a complete exploitability assessment. The control-plane session keys, cookies, attacker position, packet capture/replay capability, tick window and traffic semantics all matter. Do not claim that arbitrary unauthenticated parties can inject packets.

### V2 IV evolution: loss/reordering does not create a receive-side IV chain

The sender copies `NextIv_V2` into the datagram, encrypts the packet body using that explicit IV, then copies the first 12 bytes of the resulting ciphertext into `NextIv_V2` for the next send.

The receiver does not derive its decryption IV from a previously received packet and does not compare the received IV to an expected chained value. It passes the IV carried in each datagram directly to `CipherProcessAead()`. Thus:
- A lost datagram does not desynchronize a receiver-side IV chain.
- Reordered datagrams can still be independently authenticated/decrypted, assuming each packet's IV/key/tag and contents are valid.
- Replaying a previously valid datagram reuses its original IV and tag and can authenticate again; the IV evolution is not a replay counter.
- The next-IV update occurs before the socket send result is checked. A failed send can consume an IV value, but because each subsequent datagram carries its own IV, this does not create a peer decryption sequence gap.

These are source-derived protocol properties; validate against both client and server implementations in an interoperability harness before any protocol change.

### Required deterministic regression/security tests

1. Submit one valid V2 datagram twice with identical bytes and identical tick; assert whether the packet adapter receives one or two copies. Current source trace predicts two if both copies pass queue admission.
2. Submit an old-tick packet just inside and exactly at the rejection boundary; verify the strict comparison and boundary behavior.
3. Deliver valid packets in reverse order and with one intermediate packet dropped; verify each is independently authenticated and the subsequent packet still succeeds.
4. Corrupt IV, ciphertext and tag independently; all must be rejected without a block reaching `RecvBlockQueue`.
5. Repeat for both client and server roles, and separately record queue-budget drops so overload does not masquerade as replay rejection.

No upstream protocol behavior or production code was changed by this audit.


## 10. UDP accelerator lifecycle across connection establishment and underlay changes

The pinned client-side control flow in `Protocol.c` establishes a useful boundary:

- A UDP accelerator socket is created during direct-TCP connection negotiation when UDP acceleration is allowed and the session has no existing accelerator.
- The server's authenticated Welcome/control response supplies the selected UDP version, server key material, cookies, peer address and port. Only then does `UdpAccelInitClient()` install the directional cipher contexts and mark the accelerator initialized.
- If UDP acceleration is declined or initialization is unsuccessful, the client frees the provisional accelerator and sets the session's UDP acceleration state off.
- The active session's `SessionMain()` checks `UdpAccel->FatalError`; when set, it marks the session disconnected. The normal send fallback is therefore not a general in-place UDP socket replacement mechanism.
- Session teardown frees the accelerator, drains its receive queue, releases its UDP socket and cipher contexts, and stops/joins its NAT-T resolver thread.

No active-session path was found in this traced control flow that recreates/rebinds the existing UDP accelerator socket after an Android `Network` handover while preserving the same SoftEther session. The source supports initial creation and final teardown, but not a proven hot-rebind/recreate operation for the active accelerator. A full connection/session reconnect may create a fresh accelerator during the next negotiation; that is materially different from seamless UDP recovery.

**Engineering implication:** Android underlay handover should be treated as a potential session-lifecycle event, not merely a UDP endpoint update. The existing TCP socket, UDP accelerator socket and Android `Network` binding can have different validity after handover. Do not promise that TCP fallback alone preserves the session after a fatal UDP descriptor error.

**Acceptance test:** while V2 acceleration is active, switch Wi-Fi to mobile data and back. Record (without secrets) the selected Android Network identity, socket protect/bind results, UDP send/receive errno classes, `FatalError`, UDP-ready state, TCP control/data socket state, session state and whether a fresh authenticated negotiation occurs. Verify that no socket silently routes through the VPN TUN recursively.


## 11. TLS certificate verification path — account policy to OpenSSL

The pinned upstream trace across `Session.c`, `Client.c`, and `Mayaqua/Network.c` establishes the following behavior for a normal client account:

1. `Session.c` creates an `SSL_VERIFY_OPTION` only when `ACCOUNT.CheckServerCert` is true. It sets both `VerifyPeer=true` and `VerifyHostname=true`, copies the account's `AddDefaultCA`, clones `ServerCert` into `SavedCert`, and clones Cedar's configured CA list into the session TLS options.
2. `Client.c` passes the session's SSL options and `c->ServerName` to `StartSSLEx3()`. The server name used for TLS is therefore kept distinct from the resolved socket destination in the direct-IP DNS-override POC.
3. In client mode, `Network.c` adds OpenSSL default verify paths only when `ssl_option->AddDefaultCA` is true. It also adds the explicit Cedar CA list to the OpenSSL certificate store, enables `X509_V_FLAG_PARTIAL_CHAIN`, configures hostname verification with `X509_VERIFY_PARAM_set1_host()`, and sets SNI with `SSL_set_tlsext_host_name()`.
4. After the handshake, `Network.c` checks `SSL_get_verify_result()`. An unsuccessful verification is mapped to explicit SoftEther errors such as untrusted certificate and hostname mismatch, unless the saved-certificate exception below applies.

### Important saved-certificate exception

The upstream `Network.c` code has a `SavedCert` exception: if verification failed, but the peer certificate exactly matches the configured saved certificate (`CompareX`) and is currently within its validity dates (`CheckXDateNow`), the verification result is changed to `X509_V_OK`.

This is full-certificate equality, not SPKI fingerprint pinning. It is not the same as trusting a CA. It can override a chain or hostname verification error for that exact, unexpired saved leaf certificate. The current VpnM account mapper does not explicitly populate `ServerCert`, and the Android test CFGs do not intentionally exercise this exception. Do not expose or describe this behavior as a supported pinning feature without a separate explicit product policy and dedicated tests. A future test must verify both the intended exact-certificate acceptance and rejection of a different certificate.

### Android default trust-store integration: confirmed source behavior and VpnM gap

The pinned official Android JNI implementation at `SoftEtherVPN-Android/app/src/main/cpp/se_jni.c` explicitly writes `AddDefaultCA=false` in `nativeCfgDefault()` (alongside `CheckServerCert=false`). VpnM's account mapper changes `CheckServerCert` but intentionally leaves `AddDefaultCA` untouched. Therefore a newly built VpnM account has `AddDefaultCA=false`.

When `CheckServerCert=true`, `Session.c` copies that false value into `SSL_VERIFY_OPTION`. In client mode, `Network.c` calls `SSL_CTX_set_default_verify_paths()` only when this flag is true, so the Android account does not rely on OpenSSL's default file/directory paths.

The official Android client solves this by explicitly harvesting the platform trust manager's effective accepted issuers in `SeNative.kt` using `TrustManagerFactory.getDefaultAlgorithm()`, `init(null as KeyStore?)`, and `X509TrustManager.acceptedIssuers`. It submits each DER certificate through `nativeAddCaCert()`. `Network.c` always adds the Cedar CA list to the OpenSSL store when peer verification is active, independently of `AddDefaultCA`. This is the intended Android trust path: platform trust anchors are inserted into Cedar, not inferred from OpenSSL's default paths.

**Confirmed VpnM gap before this change:** the VpnM isolated runtime exposed `nativeAddCaCert()` and the custom-CA tests used it, but its `SeNative.kt` did not seed the Android platform trust manager's accepted issuers. Thus a public-CA server could fail verification even with `CheckServerCert=true`; the existing private-CA integration test did not cover platform-root seeding.

The VpnM runtime now has `seedPlatformCaAnchors()`, which:
- obtains the app's effective default `X509TrustManager` accepted issuers;
- rejects an empty trust set, malformed/oversized DER, or any native CA insertion failure;
- installs the anchors after Cedar creation and before session creation;
- returns accepted/total counts for diagnostics.

The real-server and negative-certificate instrumentation probes now call this method before creating a session and assert that `AddDefaultCA=false` remains explicit. The negative untrusted-chain case therefore means “no custom trust anchor”; it still runs with the platform trust anchors installed.

Do **not** claim that user-installed Android CAs are included automatically. The actual accepted issuer set is governed by the app's Android trust configuration and target SDK; the helper intentionally consumes that effective set rather than bypassing platform policy. If VpnM later wants user-added CAs, make that a separately documented, explicit user-trust policy and test it independently.

### CA insertion ownership and session snapshot

The pinned JNI implementation bounds the input to 1..65536 bytes, converts it with `BufToX()`, calls `AddCa(cedar, x)`, then frees its temporary `X`. `AddCa()` deduplicates by full-certificate comparison and stores `CloneX(x)`, so Cedar owns an independent copy; the JNI caller may safely free its temporary object. Important: upstream `AddCa()` itself does **not** enforce X.509 CA basic constraints, key-usage policy, or current validity. A successful JNI return means the DER parsed and was passed to Cedar; it is not proof that the input is a suitable CA.
 
The VpnM Kotlin facade now keeps the raw JNI method private and exposes `addValidatedCaAnchor()`. Before native insertion it requires a single canonical DER X.509 certificate with no trailing bytes, CA basic constraints, and (when key usage is present) `keyCertSign`. User-selected CA anchors must also be currently valid. Platform anchors are sourced from Android's effective `X509TrustManager.acceptedIssuers`; they are not filtered by the stricter user-import CA constraints/key-usage/current-validity checks, because doing so could discard a legacy anchor that Android itself exposes as trusted. The canonical temporary DER buffer is zeroed after JNI returns, and the calling service/test also zeroes its imported input buffer.

When a new client session is created with certificate verification enabled, `Session.c` clones Cedar's current `CaList` into that session's `SSL_VERIFY_OPTION`. This means:
- seed platform roots and add imported/custom roots **before** `nativeConnect()`;
- adding a CA after a session is already created does not update that session's cloned trust list;
- Cedar owns its stored copy until deletion or runtime teardown;
- duplicate calls do not add duplicate certificate objects, although the JNI wrapper's return value indicates successful parsing/insertion path, not whether the list size increased.

The implementation does not set `AddDefaultCA=true` as a workaround. Android system trust is passed through Cedar's explicit CA list, which is independently consumed by the upstream TLS verification path.

### Negative TLS test acceptance quality

`SoftEtherInvalidCertificateTest` now seeds the platform trust anchors before the Session is created and asserts exact native error codes parsed from native status text:
- `85`: the presented certificate chain is not trusted by platform or explicitly injected Cedar anchors.
- `149`: the chain is trusted, but the certificate hostname does not match the TLS identity.

This is stronger than keyword matching, but the instrumentation test has only been compiled by CI so far; it has not yet been executed against a controlled endpoint on a physical Android device. The endpoint and supplied arguments must still satisfy:
- For the untrusted-chain case, the endpoint must present a chain not anchored by the platform trust manager or any explicit Cedar CA.
- For the hostname-mismatch case, the supplied trusted CA must validate the presented chain while the certificate SAN intentionally does not match the TLS hostname.
- Both negative cases must prove teardown completes and that no connection reaches configured state.

**Current conclusion:** the official peer-chain and hostname verification path is coherent when `CheckServerCert=true`. Platform trust-anchor harvesting and Cedar insertion are now wired into the isolated secure-session lifecycle; production VpnM integration and physical acceptance remain open. The exact saved-certificate exception remains a separate policy item. No TLS verification setting was weakened by this audit.

### Deterministic UDP V2 parser harness

A host-native deterministic harness now compiles and links against the pinned upstream `libcedar.so` and `libmayaqua.so`, then calls the real exported `UdpAccelProcessRecvPacket()`. It does not substitute a mock parser. The workflow verifies the symbol is exported before linking the harness.

The harness exercises:
1. The same authenticated datagram twice, with identical IV, ciphertext, tag and tick values.
2. The strict stale-tick boundary immediately inside and exactly at 30,000 ms.
3. Two independently authenticated packets delivered out of order.
4. IV, ciphertext and tag corruption, truncation, cookie mismatch and an inner length larger than the authenticated payload.

The host harness passed in the API24, API29 normal and API29 diagnostics matrix jobs in CI run `50642494552`. The completed API24 and API29 normal jobs emitted:
- `KNOWN_REPLAY_BEHAVIOR: identical authenticated V2 datagram delivered twice`
- `PASS: UDP V2 stale-tick comparison rejects at the exact 30000 ms boundary`
- `PASS: valid V2 packets remain independently decryptable when delivered out of order`
- `PASS: IV, ciphertext, tag, truncation, cookie, and inner-length failures are rejected`

This is parser-level evidence on the host build, not an Android TUN or physical-device test. The separate source trace through `ConnectionReceive()` and `SessionMain()` found no later duplicate filter in the traced delivery path. Therefore a replay accepted by this parser can proceed as a second Cedar packet block. No replay mitigation or wire-protocol change has been applied; the memory/CPU cost and false-positive trade-offs of a bounded replay cache still require design work.

### Android UTF-8 conversion hardening

The upstream Android `AndroidUtf8ToWide()` decoder accepted broad lead-byte patterns and checked continuation bytes, but did not reject overlong encodings, UTF-16 surrogate code points or values above U+10FFFF. The API24 compatibility patch now replaces that decoder with strict scalar validation and U+FFFD replacement for invalid input.

The public `size` argument is a byte count, not a count of `wchar_t` elements. The decoder therefore uses `size / sizeof(wchar_t)`, reserves one wide element for the NUL terminator, and preserves the existing `dst == NULL` size-query path. The companion Android UTF-8 encoder deliberately retains SoftEther's `size == 0` unbounded-destination convention used by `Format(..., 0, ...)` and CFG declaration serialization. The whole `AndroidUtf8.h` helper from `main` was not copied because its zero-size destination contract differs; only the compatible strict decoder behavior was adapted.

A new host C test compiles the exact decoder embedded in the patch and covers valid 1–4 byte sequences, overlong input, surrogate encodings, out-of-range scalars, truncated sequences and byte-capacity boundaries. The existing encoder test remains in place. The patch also remains fail-closed against the pinned upstream source block.

### UDP V2 replay mitigation design — not yet implemented

The existing V2 wire format must remain unchanged for compatibility. A receiver-side replay filter can use the authenticated 12-byte packet IV as the packet identity: the sender evolves its next IV from the previous encrypted packet's ciphertext, while each datagram carries its own IV and can be decrypted independently. This allows a receiver to remember recently accepted IVs without requiring in-order delivery or changing the tick fields.

A safe insertion point is **after successful AEAD authentication, cookie validation, structural-length validation and tick-window validation, but before creating/enqueuing the inner packet block**. The check-and-insert operation must be atomic if multiple receive workers can reach the parser concurrently. Do not mark an IV before AEAD authentication: otherwise unauthenticated traffic could poison the replay state. The cache must be scoped to one UDP accelerator/session and discarded with that session.

A simple exact IV cache has predictable memory cost but scales with packet rate. Assuming a 30-second retention window and 16 bytes per entry for IV plus compact age/metadata, raw storage alone is approximately:

| Receive rate | Entries retained | Raw storage |
|---:|---:|---:|
| 1,000 packets/s | 30,000 | 0.46 MiB |
| 10,000 packets/s | 300,000 | 4.58 MiB |
| 100,000 packets/s | 3,000,000 | 45.78 MiB |

A hash table adds substantial overhead. A rotating Bloom filter can reduce memory, but introduces false-positive packet drops; at a target false-positive probability of 10^-6, the idealized Bloom sizing is about 28.8 bits per retained packet (before allocator/segment metadata): roughly 0.10 MiB, 1.03 MiB and 10.3 MiB at those same rates. The number of hash operations and cache-clearing behavior also need benchmarking.

Recommended engineering sequence:
1. Instrument per-session V2 packet rate, duplicate IV observations, receive reordering, parser latency and memory before choosing a data structure.
2. Build a deterministic harness test for same-IV replay, unique-IV reordering, loss, burst rates, concurrent duplicate arrival and filter expiry.
3. Compare an exact bounded hash/LRU cache with a rotating Bloom filter under representative mobile throughput and memory limits.
4. Expose counters for duplicate rejection and filter saturation without logging IVs, keys or payloads.
5. Keep V1 unchanged and do not alter V2 packet fields. If a strict sequence-number replay window is eventually required, negotiate a new protocol version rather than silently changing V2.

A bounded cache that evicts before the 30-second tick acceptance window is only a best-effort mitigation; it must not be described as complete replay protection. No replay filter has been added to the upstream parser yet.

