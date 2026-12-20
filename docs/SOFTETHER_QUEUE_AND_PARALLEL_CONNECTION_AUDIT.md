# SoftEther Queue, Backpressure and Parallel TCP Audit

**Status:** source-traced; no queue limits or connection defaults changed  
**VpnM branch snapshot inspected:** `24f54470be34e74e7762219dc40776c1c593768a`  
**Official SoftEther source:** `5be682bda753b65a24b9ee87edf336a105a9a87a`

## 1. Android configuration requests eight connections, not eight guaranteed live sockets

The current VpnM `ConnectionConfig.maxConnections` default is 8. The controller applies it to the native handle before the initial handshake and reapplies it to a fresh native handle during reconnect. The controller also periodically reads the active connection count and logs it alongside the requested value.

These values are not interchangeable:
- requested `maxConnections`: client-side target;
- negotiated `s->MaxConnection`: may be reduced by server policy and protocol rules;
- current active TCP sockets: can be lower while additional connections are still being established or after failures.

Upstream server login processing clamps the request by the account policy's `MaxConnection` and `MAX_TCP_CONNECTION`, with a lower bound of 1. Half-connection mode requires at least 2. QoS may also require at least 2 (or at least 4 when combined with half-connection mode). R-UDP behavior differs: when UDP recovery is disabled the server limits the session to one TCP connection; with UDP recovery it uses the dedicated recovery connection count.

Consequently, a configured value of 8 is not evidence that eight TCP streams are active or beneficial.

## 2. Additional connections are opened opportunistically

The upstream `ClientAdditionalConnectChance()` runs from the client session loop. It checks:
- client mode and TCP transport;
- R-UDP recovery constraints;
- current active count against negotiated `s->MaxConnection`;
- `AdditionalConnectionInterval` and next eligible time;
- session halt state.

It calls `SessionAdditionalConnect()` when another socket is allowed. This is not a synchronous guarantee that all requested sockets exist before user traffic begins. R-UDP sessions have additional retry restrictions and may disable additional connections depending on recovery mode.

The performance question is therefore not “is maxConnections set to 8?” but “how quickly does the server accept additional sockets, how many become active, and do they improve useful goodput under the current RTT/loss/CPU conditions?”

## 3. Queue limits in the pinned normal-memory build

Upstream `src/Cedar/Cedar.h` defines the normal-memory defaults:
- `MAX_SEND_SOCKET_QUEUE_SIZE = 1600 * 1600 = 2,560,000` bytes;
- `MIN_SEND_SOCKET_QUEUE_SIZE = 1600 * 200 = 320,000` bytes;
- `MAX_STORED_QUEUE_NUM = 1024` blocks per queue;
- `MAX_BUFFERING_PACKET_SIZE = 1600 * 1600 = 2,560,000` bytes.

The per-socket send FIFO quota is:
`max(MAX_SEND_SOCKET_QUEUE_SIZE / s->MaxConnection, MIN_SEND_SOCKET_QUEUE_SIZE)`.

For negotiated connection counts 1, 2, 4, 8, 16 or 32, the resulting normal-build quota is respectively 2,560,000; 1,280,000; 640,000; 320,000; 320,000; 320,000 bytes per socket.

This is a queue ceiling, not a target to fill. Large queues can absorb bursts but also add latency under congestion (bufferbloat) and consume memory across multiple sockets. Raising these limits without measuring queue delay and memory pressure would be unsafe.

## 4. Queue saturation currently drops data blocks

Several upstream paths discard blocks instead of applying producer backpressure:
- Session packet ingestion checks the selected `SendBlocks` or `SendBlocks2` queue against `MAX_STORED_QUEUE_NUM`; if exceeded, it frees the new block.
- TCP receive insertion drops and frees a block when `ReceivedBlocks` reaches the same block-count limit.
- `ConnectionSend()` checks each socket's `SendFifo` against its byte quota. If the quota is already reached, it drains and frees every queued block from that selected priority queue in that pass.

The send queue count check uses `>` before insertion, so it can briefly reach one block beyond the nominal count. Receive queue uses `<` before insertion.

These are not equivalent to a smooth backpressure mechanism. Under overload they can cause packet loss and TCP retransmission, which can then amplify latency. The TCP send FIFO path's queue-drain behavior is especially important: a transiently full per-socket FIFO can discard a whole pending queue, not merely reject one newest packet.

Do not “fix” this by simply increasing limits. A correct upstream-compatible change needs explicit congestion policy, queue accounting, fairness between priority queues and sockets, cancellation behavior, and proof that it cannot deadlock the session loop.

## 5. Low-memory build variant must be distinguished

When upstream is compiled with `USE_STRATEGY_LOW_MEMORY`, the constants differ:
- send queue global ceiling: 320,000 bytes;
- minimum per-socket quota: 80,000 bytes;
- stored queue count: 384;
- maximum buffering packet size: 480,000 bytes.

The current Android official-runtime CMake configuration does not explicitly define `USE_STRATEGY_LOW_MEMORY`; therefore the source defaults indicate the normal-memory constants above. CI/build compile-command inspection should remain the final authority if build flags change.

## 6. Parallelism is not a universal speed multiplier

More TCP connections may improve aggregate throughput when one stream is constrained by per-flow congestion control or a high-bandwidth/high-RTT path. They can also:
- increase TLS/socket/native memory and file-descriptor use;
- increase CPU and scheduling overhead;
- compete more aggressively with other applications;
- increase packet reordering and queue pressure;
- worsen performance on lossy mobile links;
- provide no benefit when the server policy caps the count or the bottleneck is radio capacity, CPU, MTU/fragmentation or the server.

Half-connection mode divides upload/download direction across sockets, while full-duplex sockets can carry both directions. The correct mode depends on directionality and server behavior; the configured mode should be benchmarked rather than inferred from the number of sockets.

## 7. Recommended controlled experiment

No production default should change until tests compare requested counts 1, 2, 4, 8 and 16 (bounded by the server's accepted maximum), with both duplex modes where supported. For each run record:
- requested, negotiated and actual active connection counts;
- TCP vs UDP acceleration / R-UDP mode;
- upload and download goodput separately and simultaneously;
- median and p95 latency while idle and under load;
- retransmissions, packet loss and reconnects;
- CPU, memory, battery and socket count;
- queue occupancy / time-in-queue if diagnostics can be added safely.

Use identical server, route, payload, duration and radio conditions; repeat runs and compare medians. Test Wi-Fi and cellular independently. Do not compare a run where the server negotiated fewer sockets as if it tested the requested count.

## 8. Decision

Keep the existing client default and upstream queue constants unchanged for now. The next safe engineering step is observability: expose requested vs negotiated vs active connection counts and queue-drop counters, then benchmark. Only after those measurements should we consider adaptive connection counts, queue limits or a backpressure patch.
