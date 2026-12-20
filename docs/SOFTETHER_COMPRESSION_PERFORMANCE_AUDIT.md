# SoftEther Compression and Android Performance Audit

**Status:** source-traced; no compression behavior changed  
**VpnM branch snapshot inspected:** `0b45e00a331f2d21fd0a086ae896ab3f2be63f86`  
**Official SoftEther source:** `5be682bda753b65a24b9ee87edf336a105a9a87a`  
**Compression library pin:** zlib 1.4

## 1. Current Android default is compression OFF

The official runtime account builder in `SeNative.buildPasswordAccountCfg()` and `buildAnonymousAccountCfg()` writes:
- `useEncrypt = true`
- `useCompress = false`

Therefore the current VpnM SoftEther runtime requests encrypted transport but does not request SoftEther packet compression. This is a deliberate and sensible default for modern internet traffic; it should not be changed based on theoretical bandwidth savings alone.

## 2. What SoftEther's compression flag actually does

The pinned upstream negotiates `UseCompress` as a session option. It is not a continuous stream compressor:
- `SessionMain()` takes each packet from the virtual adapter and creates a `BLOCK`.
- When `s->UseCompress` is true, `NewBlock(packet, packet_size, 1)` compresses that individual packet before it enters the send queue.
- `NewBlock(..., -1)` expands a received compressed block.
- TCP framing relies on the negotiated session flag to know whether received blocks must be expanded.
- UDP acceleration carries a per-datagram compression flag; `UdpAccelSendBlock()` passes `b->Compressed`, and `UdpAccelProcessRecvPacket()` expands the inner data when that flag is set.
- The R-UDP bulk path uses the `CONNECTION_BULK_COMPRESS_SIGNATURE` marker for compressed blocks.

The implementation uses zlib `compress2()` through `CompressEx()`, with `Z_DEFAULT_COMPRESSION`. The current pinned implementation does not choose compression level based on Android CPU, radio type, packet class, or observed compressibility.

## 3. Important inefficiency: no per-packet "only if smaller" decision

`NewBlock()` allocates `CalcCompress(size) = size * 2 + 256`, calls `Compress()`, and marks the result compressed. It does not compare the compressed length with the original packet length and revert to raw data when compression expands the packet.

Consequences when compression is enabled:
- already-compressed or encrypted application payloads (HTTPS/TLS, QUIC, many media formats) generally offer little size reduction;
- zlib work and temporary allocations still occur per packet;
- a poorly compressible packet may become slightly larger before SoftEther framing;
- more CPU per byte can reduce battery efficiency and throughput on constrained mobile CPUs.

This does not prove compression is always slower: highly repetitive or compressible payloads can save substantial radio bytes on a constrained link. The correct decision depends on the ratio between saved airtime and added CPU/latency.

## 4. Security and privacy considerations

Compression is performed on individual packet blocks rather than maintaining one long cross-packet compression dictionary, which limits cross-packet history leakage. It does not make compression length leakage impossible: the compressed size remains observable to an on-path observer, and chosen data mixed with secret material inside the same packet can create a length side channel.

Do not enable compression globally for sensitive mixed-content traffic without an explicit threat review. Encryption remains mandatory; compression is not an alternative to encryption and does not change TLS certificate verification.

## 5. Recommendation for the Android engine

**Keep `UseCompress=false` as the default.** Do not add an automatic enable heuristic yet.

If a future user-facing option is considered, it should be an explicit opt-in and should explain the trade-off:
- potential lower traffic volume for highly compressible data;
- additional CPU, allocations and latency;
- little benefit or possible expansion for HTTPS/QUIC/media traffic;
- possible compression-length side channels.

A future adaptive compressor would require an upstream-compatible wire-format design. It cannot simply skip compression on one endpoint while the peer still assumes every block is compressed under the negotiated `UseCompress` flag. For TCP, the negotiated mode controls receive expansion; for UDP V2, the flag is carried per packet, but the session negotiation and all fallback paths still need compatibility review.

## 6. Required benchmark matrix before any change

Compare compression OFF vs ON using the same server, transport, route and workload. Measure:
- useful application goodput and total wire bytes;
- median and p95 latency;
- CPU time / utilization per transferred GiB;
- energy or battery drain where measurable;
- allocation rate / GC pressure in the Android process;
- packet loss and reconnect behavior;
- behavior on both TCP and UDP acceleration.

Workloads must include:
1. HTTPS downloads and uploads (already compressed/encrypted payloads).
2. QUIC/HTTP3 traffic.
3. compressible large files (text, CSV, uncompressed logs).
4. mixed small interactive traffic (DNS, messaging, browsing).
5. sustained high-throughput traffic on Wi-Fi and cellular.

Use at least repeated runs and compare medians; do not infer CPU benefit from wire-byte reduction alone.

## 7. Decision

No production compression change is warranted. The current Android runtime already keeps compression disabled. Retain that default until physical-device measurements demonstrate a meaningful net benefit on mobile workloads and a separate security review approves the opt-in semantics.
