# SoftEther TCP Parallel-Connection Scheduler Audit

**Status:** source audit only; no scheduler, queue, or transport behavior changed.  
**Upstream:** SoftEtherVPN commit `5be682bda753b65a24b9ee87edf336a105a9a87a`.  
**VpnM branch:** `feature/softether-native-engine`.

## Scope

This audit traces the official upstream client session loop, additional-connection admission, TCP socket selection, queue assignment, and receive-queue insertion. It distinguishes parallel TCP scheduling from UDP acceleration and R-UDP bulk transport. Findings are source-derived, not throughput measurements.

## Findings

### 1. Additional TCP connections are interval-driven, not throughput-adaptive

`SessionMain()` calls `ClientAdditionalConnectChance()` during its main session loop, before `ConnectionReceive()`. The admission function:

- runs only for client-side `CONNECTION_TCP` sessions;
- refuses additional connections for R-UDP when UDP recovery is disabled;
- for R-UDP, also suppresses repeated attempts after the configured failure counter threshold;
- compares `Count(Connection->CurrentNumConnection)` with negotiated `Session->MaxConnection`;
- starts an attempt when `NextConnectionTime` is due, or when `AdditionalConnectionInterval == 0`;
- advances `NextConnectionTime` by the configured interval.

`SessionAdditionalConnect()` starts `ClientAdditionalThread` and waits only for thread initialization. The additional thread increments `CurrentNumConnection` before it attempts the new connection and decrements it on failure. Therefore this counter includes in-progress attempts; it is not a pure count of established sockets.

There is no observed throughput, RTT, congestion-window, queue-depth, or radio-quality trigger in this admission decision. Reaching the configured/negotiated count is opportunistic and paced by the interval; it is not evidence that all sockets are already established or beneficial.

### 2. TCP data is not evenly striped across all sockets

In `ConnectionSend()`, the TCP socket list is snapshotted. Eligible send sockets must be connected, asynchronous, and satisfy `IS_SEND_TCP_SOCK()` for their direction.

The scheduler then chooses:
- `ts`: among eligible sockets, the socket with the smallest `LateCount` for ordinary TCP; ties use `<=`, so the last tied socket encountered wins.
- For R-UDP, the selected socket instead has the greatest `LastRecvTime`.
- `ts_hp`: the last eligible send socket encountered, used for the QoS high-priority queue.

For non-QoS sessions, `ts_hp` is set equal to `ts`. The two session queues are then assigned as follows:
- `SendBlocks2` (QoS high priority) is assigned to `ts_hp`.
- `SendBlocks` (ordinary traffic) is assigned to `ts`.

The selected queue is drained into the selected socket's `SendFifo` as a batch. After scheduling, the function iterates over all sockets and attempts to drain each socket's existing `SendFifo`.

This is **not equal round-robin striping** and does not split each packet over every socket. It is a delay-counter-based choice for the next queue batch, while already-buffered FIFOs on other sockets continue to drain. With QoS and multiple eligible sockets, ordinary and high-priority traffic can be directed to different sockets.

### 3. Direction matters

The `IS_SEND_TCP_SOCK` and `IS_RECV_TCP_SOCK` macros combine `TCPSOCK.Direction` with `Session.ServerMode`. A socket that is valid for sending in one session role may be receive-only in the opposite role. Any instrumentation must label direction and role; simply counting list entries as equivalent bidirectional throughput sockets is incorrect.

### 4. Existing queue observability is incomplete for diagnosing loss

The upstream scheduler maintains:
- aggregate `Connection->CurrentSendQueueSize`;
- aggregate TCP socket FIFO bytes (summed as `tcp_queue_size`);
- `TCPSOCK.LateCount`, incremented when `TcpSockSend()` returns `SOCK_LATER` and reset after a full FIFO drain;
- `Session.TotalSendSize/TotalRecvSize` and real-size counters.

The code updates Cedar's aggregate current TCP queue size from deltas, but the inspected send/receive drop sites do not increment a per-session drop counter or preserve a drop reason.

Observed drop sites:
1. Session packet ingestion discards a packet when `CurrentSendQueueSize > MAX_BUFFERING_PACKET_SIZE` or `block_all_packets` is set.
2. Session packet ingestion discards a newly built block when the selected `SendBlocks` / `SendBlocks2` queue has `num_item > MAX_STORED_QUEUE_NUM`. The strict `>` comparison means the queue may reach one item beyond the nominal limit before a subsequent insertion is rejected.
3. `InsertReceivedBlockToQueue()` frees an incoming block when `ReceivedBlocks->num_item >= MAX_STORED_QUEUE_NUM`. For TCP it increments `TotalRecvSize` / `TotalRecvSizeReal` before this capacity check, so traffic totals are not equivalent to successfully delivered packet totals.
4. `ConnectionSend()` drains and frees every pending block in the selected queue when the chosen socket's `SendFifo->size` is already at or above its per-socket quota. This is a batch drop, not merely rejection of one new block.

These are materially different failure modes and should not be collapsed into a single generic “packet loss” counter.

### 5. UDP acceleration and R-UDP are separate paths

When UDP acceleration is ready, queued blocks are passed to `UdpAccelSendBlock()` rather than the TCP socket FIFO. R-UDP bulk may use a dedicated `BulkSendTube`. Neither path should be described as ordinary TCP multi-socket striping. Diagnostics must tag the actual data path.

## Implications

- Raising `MaxConnection` does not guarantee a proportional increase in throughput. Server policy can clamp the negotiated value; the client may still be establishing additional sockets; and the scheduler does not perform equal striping.
- `LateCount` is a coarse local send-backpressure signal, not RTT, congestion-window, loss rate, or end-to-end latency.
- A socket selected for a queue batch can have a large FIFO already; the quota check then discards the entire selected queue for that scheduling pass. The current algorithm does not first select a different socket based on available FIFO headroom.
- Under saturation, increasing queue limits could increase memory and latency without fixing the bottleneck. Do not tune limits before measuring queue occupancy, age, drop reason, and per-socket send progress.
- TCP stream reliability does not prevent these application-level queue drops: once SoftEther discards a block before writing it to a socket, TCP cannot retransmit that block.

## Recommended next step: diagnostics-only instrumentation design

Before changing scheduling or backpressure, add bounded, low-overhead counters at the actual ownership sites:

| Metric | Capture point | Required dimensions |
|---|---|---|
| Send-ingress drop packets/bytes | Session packet ingestion, buffer cap / block-all branch | reason, priority queue, transport |
| Send-queue-full drop packets/bytes | queue item limit branch | `SendBlocks` vs `SendBlocks2`, transport |
| SendFifo quota batch drops | `ConnectionSend()` quota branch | selected socket ID/direction, queued blocks/bytes, quota |
| Receive-queue drop packets/bytes | `InsertReceivedBlockToQueue()` | TCP/UDP path, queue occupancy at drop |
| Per-socket backpressure | `SOCK_LATER` / FIFO drain | socket ID, direction, LateCount, FIFO bytes |
| Connection state | admission, connect success/failure, removal | requested max, negotiated max, in-progress, established, direction |

Implementation constraints:
- Prefer per-session counters updated by the thread that owns each decision; avoid a global lock on packet hot paths.
- Use saturating or wide counters and snapshot/reset semantics that cannot race with teardown.
- Do not log per packet. Emit periodic or on-demand snapshots only.
- Keep diagnostics behind a compile-time flag or a no-op Release implementation; verify Release binary behavior and cost.
- Include bytes as well as packet counts. Record queue occupancy/high-water marks and, if practical without invasive timestamping, oldest queued-block age.
- Keep the existing queue caps and socket selection unchanged during the first instrumentation phase.

## Test plan after instrumentation

Run controlled tests at negotiated connection counts 1, 2, 4, and 8 (only where the server allows them), separately for upload, download, and full duplex. Include ordinary TCP, TCP with UDP acceleration, and R-UDP as separate cases; Wi-Fi and cellular; low and high RTT; stable path and underlay handover. Record throughput, latency under load, retransmissions, CPU, memory, active/in-progress sockets, per-socket FIFO occupancy, and every queue-drop counter.

No performance conclusion or default change is justified until these measurements exist.

## Decision

**No code behavior changed.** Keep current connection limits, queue caps, scheduler, and transport defaults unchanged. Implement observability first, then evaluate any scheduling/backpressure change against measured results.
