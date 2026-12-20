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

For non-QoS sessions, `ts_hp` is set equal to `ts`. With QoS and at least two eligible sockets, the final socket in the snapshot is reserved as `ts_hp`, and the ordinary-traffic candidate is selected from the other eligible sockets. With only one eligible socket, both queues use it.

The two session queues are assigned as follows:
- `SendBlocks2` (QoS high priority) is assigned to `ts_hp`.
- `SendBlocks` (ordinary traffic) is assigned to `ts`.

For the ordinary TCP path, the selected queue is drained into the selected socket's `SendFifo` as a batch. After scheduling, the function iterates over all sockets and attempts to drain each socket's existing `SendFifo`.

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
1. Session packet ingestion discards a packet when `CurrentSendQueueSize > MAX_BUFFERING_PACKET_SIZE`. The local `block_all_packets` variable is initialized false and has no assignment elsewhere in the inspected `SessionMain()`; it does not currently add a second active drop condition in this function.
2. Session packet ingestion discards a newly built block when the selected `SendBlocks` / `SendBlocks2` queue has `num_item > MAX_STORED_QUEUE_NUM`. The strict `>` comparison means the queue may reach one item beyond the nominal limit before a subsequent insertion is rejected.
3. `InsertReceivedBlockToQueue()` frees an incoming block when `ReceivedBlocks->num_item >= MAX_STORED_QUEUE_NUM`. For TCP it increments `TotalRecvSize` / `TotalRecvSizeReal` before this capacity check, so traffic totals are not equivalent to successfully delivered packet totals.
4. `ConnectionSend()` drains and frees every pending block in the selected queue when the chosen socket's `SendFifo->size` is already at or above its per-socket quota. This is a batch drop, not merely rejection of one new block.
5. In `ConnectionReceive()`, before inserting received blocks, the code checks the Cedar-wide `CedarGetQueueBudgetBalance()`. When the budget is zero, the block is freed without reaching `InsertReceivedBlockToQueue()`. This applies to multiple receive paths, including TCP-decoded blocks, UDP-acceleration receive blocks, and R-UDP bulk blocks. It is a distinct global-budget drop reason and must be counted separately from the per-connection queue-cap drop.
6. TCP socket reads are limited by `CedarGetFifoBudgetBalance()`; when no FIFO budget remains, the receive path sets `SOCK_LATER` rather than reading more bytes. This is backpressure/read throttling, not an immediate packet drop. The receive FIFO budget and received-block queue budget are separate accounting layers.

These are materially different failure modes and should not be collapsed into a single generic “packet loss” counter.

### 5. UDP acceleration and R-UDP are separate paths—with a shared quota gate

When UDP acceleration is ready, queued blocks are passed to `UdpAccelSendBlock()` rather than the TCP socket FIFO. R-UDP bulk may use a dedicated `BulkSendTube`. Neither path should be described as ordinary TCP multi-socket striping.

**Additional source-level finding:** in the current `ConnectionSend()` implementation, the per-socket `SendFifo->size` quota check occurs *before* the code branches into UDP acceleration, R-UDP bulk, or ordinary TCP FIFO handling. Therefore, even when UDP acceleration is ready and the data would be sent through `UdpAccelSendBlock()`, a full TCP `SendFifo` on the selected `tss` can cause the session queue to be drained and dropped before the UDP branch is reached.

This creates a cross-transport coupling: TCP socket FIFO occupancy can gate (and potentially discard) data destined for the UDP accelerator. It may be intentional as a global backlog guard, but the source does not establish that intent. It must not be “fixed” by moving the check without examining memory bounds, queue ownership, and all transport modes.

The same ordering means the quota is also evaluated before the R-UDP bulk branch. Diagnostics must record the active egress mode at the moment the quota branch drops a queue.

## Implications

- Raising `MaxConnection` does not guarantee a proportional increase in throughput. Server policy can clamp the negotiated value; the client may still be establishing additional sockets; and the scheduler does not perform equal striping.
- `LateCount` is a coarse local send-backpressure signal, not RTT, congestion-window, loss rate, or end-to-end latency.
- A socket selected for a queue batch can have a large FIFO already; the quota check then discards the entire selected queue for that scheduling pass. The current algorithm does not first select a different socket based on available FIFO headroom.
- Because the quota check precedes the UDP acceleration and R-UDP bulk branches, TCP FIFO occupancy may gate non-TCP egress. This is a high-priority instrumentation target, not yet a justified behavior change.
- A zero Cedar-wide receive queue budget can drop packets before the per-connection receive queue is reached. Conversely, zero FIFO budget pauses TCP reads. Diagnostics must distinguish both global resource controls.
- Under saturation, increasing queue limits could increase memory and latency without fixing the bottleneck. Do not tune limits before measuring queue occupancy, age, drop reason, and per-socket send progress.
- TCP stream reliability does not prevent these application-level queue drops: once SoftEther discards a block before writing it to a socket, TCP cannot retransmit that block.

## Recommended next step: diagnostics-only instrumentation design

Before changing scheduling or backpressure, add bounded, low-overhead counters at the actual ownership sites:

| Metric | Capture point | Required dimensions |
|---|---|---|
| Send-ingress drop packets/bytes | Session packet ingestion, buffer cap branch | reason, priority queue, transport |
| Send-queue-full drop packets/bytes | queue item limit branch | `SendBlocks` vs `SendBlocks2`, transport |
| SendFifo quota batch drops | `ConnectionSend()` quota branch | selected socket ID/direction, queued blocks/bytes, quota, actual egress mode (TCP / UDP acceleration / R-UDP bulk) |
| Receive global-budget drops | `ConnectionReceive()`, zero queue-budget branches | receive path, bytes, global budget snapshot |
| Receive-queue cap drops | `InsertReceivedBlockToQueue()` | TCP/UDP path, queue occupancy at drop |
| FIFO read throttling | `CedarGetFifoBudgetBalance()` branch | socket ID/direction, FIFO bytes, available budget |
| Per-socket backpressure | `SOCK_LATER` / FIFO drain | socket ID, direction, LateCount, FIFO bytes |
| Connection state | admission, connect success/failure, removal | requested max, negotiated max, in-progress, established, direction |

Implementation constraints:
- Prefer per-session counters updated by the SessionMain/ConnectionReceive/ConnectionSend owner where possible; confirm thread ownership for each call path before adding non-atomic fields.
- Cedar-wide budget drops are observed in session receive paths but the budget itself is shared across sessions; do not mutate global Cedar accounting merely to add per-session diagnostics.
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
