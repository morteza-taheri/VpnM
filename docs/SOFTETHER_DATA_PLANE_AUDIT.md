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

## 4. MTU normalization observed in bridge code

`NormalizeEthMtu()` only raises the bridge Ethernet MTU when the bridge backend reports that MTU changes are supported and the received/sent packet is larger than the current MTU. It does not lower MTU in response to fragmentation, ICMP feedback, or path-MTU discovery. This bridge helper is not a dynamic path-MTU controller for the Android UDP tunnel.

## 5. Engineering decisions

1. Keep the upstream PPPoE-derived limits unchanged in this audit phase.
2. Do not equate `UdpAccelCalcMss()` with the Android TUN MTU.
3. Before any MTU/MSS adjustment, test IPv4 and IPv6 independently and capture outer UDP packet sizes; include Wi-Fi, mobile data, and constrained/fragmenting paths.
4. Add queue instrumentation before changing queue constants: per-session enqueue/dequeue bytes, FIFO high-water mark, queue-drop count/bytes, drop reason, and time spent above thresholds.
5. Evaluate whether draining the entire selected queue on FIFO quota exhaustion is acceptable for an interactive VPN. Any alternative drop policy must preserve packet ordering and TCP backpressure semantics and must be stress-tested.
6. Measure compression CPU time, compressed/uncompressed byte ratios, and latency under mixed workloads before changing compression defaults.

## 6. Evidence files

All observations above are from the pinned upstream commit, principally:
- `src/Mayaqua/TcpIp.h` — PPPoE MTU baseline;
- `src/Cedar/UdpAccel.c` and `src/Cedar/UdpAccel.h` — UDP packet sizing and MSS calculation;
- `src/Cedar/Connection.c` — queue draining, UDP accelerated send path, and bridge MTU normalization;
- `src/Cedar/Session.c` — packet admission and compression accounting;
- `src/Cedar/Cedar.h` — queue and packet constants.

No performance claim or production tuning change is implied by this source audit.
