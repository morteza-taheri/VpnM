# SoftEther Cedar Global Receive-Budget Audit

**Status:** source audit only; no runtime behavior changed.  
**Upstream:** SoftEtherVPN `5be682bda753b65a24b9ee87edf336a105a9a87a`.  
**VpnM branch:** `feature/softether-native-engine`.

## Executive summary

SoftEther has two distinct Cedar-wide receive resource budgets:

- `QUEUE_BUDGET`: a count of queued `BLOCK` items, not a byte budget.
- `FIFO_BUDGET`: a byte budget for TCP receive FIFOs.

The normal-memory defaults in the inspected upstream headers are 2,048 queue items and 10,240,000 FIFO bytes. The `USE_STRATEGY_LOW_MEMORY` definitions are 1,024 queue items and 1,000,000 FIFO bytes. The Android official-runtime CMake configuration previously audited does not define the low-memory strategy, so the normal-memory constants are the expected build configuration; the final compile definitions remain authoritative.

These budgets are global to a `CEDAR` instance, not per TCP socket. Their current implementation is a soft admission check followed by accounting, rather than an atomic reservation. The queue budget is particularly important: because it counts blocks rather than bytes, it is not a strict upper bound on receive memory.

## 1. Queue budget is an item count, not a byte cap

The upstream definitions are:
- Normal-memory: `QUEUE_BUDGET = 2048`.
- Low-memory: `QUEUE_BUDGET = 1024`.
- Per-connection `ReceivedBlocks` queue cap: `MAX_STORED_QUEUE_NUM = 1024` (normal-memory), or 384 (low-memory).

`CedarGetQueueBudgetBalance()` computes `QUEUE_BUDGET - Cedar->QueueBudget`. The counter is updated from differences in `ReceivedBlocks->num_item`, both periodically and at the end of `ConnectionReceive()`; cleanup subtracts the connection's last accounted receive-block count.

Consequences:
- 2,048 blocks do not imply a fixed number of bytes. A queue of large blocks consumes substantially more memory than the same number of small blocks.
- The per-connection 1,024-item cap and Cedar-wide 2,048-item budget interact. With multiple active connections/sessions, the global budget can be reached before any one local queue reaches its own cap.
- This is a pressure guard, not a byte-accurate memory governor. A byte budget or weighted block accounting would be a different design and must account for allocator overhead, decompression expansion, and all queues before it can safely replace the current guard.

## 2. FIFO budget is byte-based and controls TCP reads

The upstream definitions are:
- Normal-memory: `FIFO_BUDGET = 1600 * 1600 * 4 = 10,240,000` bytes.
- Low-memory: `FIFO_BUDGET = 1,000,000` bytes.

In `ConnectionReceive()`, the TCP path asks `CedarGetFifoBudgetBalance()` for remaining capacity and limits each `TcpSockRecv()` read to that balance (and `RECV_BUF_SIZE`). If the receive FIFO is already at or above the available balance, the code sets `SOCK_LATER` rather than reading more bytes. This is read throttling/backpressure; it is not itself a packet drop.

After bytes are read, they are accounted into the Cedar FIFO budget and written to the per-socket `RecvFifo`. The function later reconciles the aggregate FIFO size delta and the bytes added during the current receive pass. Cleanup releases the last accounted FIFO size.

The distinction matters:
- FIFO budget exhaustion should manifest as paused reads and upstream TCP flow-control pressure.
- Queue budget exhaustion occurs after a complete protocol block is decoded and can free/drop that block.
- A full per-connection `ReceivedBlocks` queue is a third, separate drop condition.

## 3. Global budget admission is not an atomic reservation

The source pattern is:
1. Read `CedarGetQueueBudgetBalance()`.
2. If zero, free the decoded block.
3. Otherwise insert into the connection's `ReceivedBlocks`.
4. Update `Cedar->QueueBudget` later from the change in queue item count.

`CedarAddQueueBudget()` serializes writes with `QueueBudgetLock`, but `CedarGetQueueBudgetConsuming()` and `CedarGetQueueBudgetBalance()` read the shared counter without taking that lock. The check and the later insertion/accounting are not one atomic reservation.

Implications:
- Concurrent receive paths can observe the same remaining capacity and both admit work before either increments the global count. The nominal limit can therefore be exceeded transiently.
- The check is not a strict hard cap. It is a best-effort pressure signal combined with per-connection caps.
- The raw unlocked getter should be reviewed under the project's C memory-model and target-architecture assumptions. Aligned `UINT` reads may be indivisible on supported Android ABIs, but that does not by itself make an unsynchronized C read/write race formally data-race-free.
- A correct hard-cap redesign would need a reservation/commit/release API with explicit rollback on failed insertion and exact decrement on dequeue/cleanup. It must not be implemented by simply adding a lock around the getter without analyzing lock ordering and hot-path contention.

## 4. Accounting granularity and a UDP-acceleration hot-path issue

For ordinary TCP stream receive, `current_packet_index` is scoped across the decoded block loop for the socket. The code can update the global queue counter in batches, then reconciles the final queue-size delta at the end of the receive pass.

In the UDP-acceleration receive drain, the code declares `current_packet_index = 0` inside the outer `while (true)` loop that obtains one `BLOCK` from `RecvBlockQueue`. It then tests `current_packet_index % 32 == 0` and increments it. Since the variable is reinitialized on every loop iteration, the condition is true for every accepted block. The intended 32-block batching is therefore not achieved on this path: it takes the budget update path once per accepted datagram/block.

This is a performance/locking observation, not evidence of incorrect queue accounting by itself. It may add avoidable lock traffic to the receive hot path under high UDP acceleration packet rates. Confirm with a targeted benchmark before changing it. The safe minimal correction, if accepted after review, is to move the counter outside that drain loop and retain the final reconciliation; do not change the budget semantics at the same time.

## 5. Read-side backpressure versus drop behavior

| Condition | Upstream behavior | Interpretation |
|---|---|---|
| Cedar FIFO budget exhausted | TCP read returns `SOCK_LATER` | Backpressure; no immediate decoded-block drop |
| Cedar queue budget exhausted | Decoded block freed before enqueue | Global queue-pressure drop |
| Per-connection `ReceivedBlocks` cap reached | `InsertReceivedBlockToQueue()` frees block | Local queue-cap drop |
| Invalid/oversized decoded block | Block freed | Validation/size rejection, not budget pressure |

Do not merge these into one generic packet-loss counter. Diagnostics need reason-specific block/byte counters, global budget snapshots, per-connection queue occupancy, and FIFO bytes.

## 6. Diagnostics proposal

First phase should be read-only counters/snapshots:
- Current and high-water `QueueBudget` item count and remaining balance.
- Current and high-water `FifoBudget` bytes and remaining balance.
- Queue-budget admission rejections by ingress path: TCP stream, UDP acceleration, R-UDP bulk, in-process tube.
- Per-connection `ReceivedBlocks` queue cap rejections.
- FIFO read throttling count and cumulative duration/bytes deferred, without per-packet logging.
- Per-connection queue item count and decoded bytes where available.
- Number of times the UDP-acceleration budget accounting branch runs per 1,000 received blocks, to verify whether batching is functioning.

Counter ownership:
- Keep Cedar-wide budget snapshots at Cedar scope.
- Keep per-connection rejection counters at the connection/session owner.
- Avoid acquiring a new global lock for every packet solely for diagnostics.
- Snapshot on demand or periodically; never log every packet.
- Do not change queue limits or transport behavior in this phase.

## 7. Recommended engineering sequence

1. Add diagnostics-only counters at existing rejection/throttle sites, preserving behavior.
2. Add host tests for counter deltas and cleanup balance using the official upstream source/harness.
3. Measure UDP-acceleration receive CPU/lock pressure and confirm the per-packet budget-update behavior.
4. If justified, make the UDP batching-scope correction alone, with a regression test that verifies budget convergence after queue drain and teardown.
5. Only then consider a hard reservation model or byte-weighted budget; require concurrency tests and memory-bound proofs.

## Decision

No queue budget, FIFO budget, queue cap, or backpressure behavior is changed. The current limits remain untouched. The most actionable near-term finding is the UDP-acceleration per-block budget update caused by counter scope; it is a candidate for a narrowly isolated optimization after diagnostics and tests are prepared.
