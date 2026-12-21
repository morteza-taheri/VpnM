# SoftEther Android packet ownership and fairness audit — 2026-12-21

## Scope and provenance

This is a source-level continuation of the Android data-plane audit. The official reference is SoftEtherVPN/SoftEtherVPN at commit `b930bfa4cde79b63e582694a89aa0f33d0e2c2a4`. VpnM's isolated source baseline remains pinned by `SoftEtherEngine/UPSTREAM.lock` to `5be682bda753b65a24b9ee87edf336a105a9a87a`; the source excerpts below were checked against the official master snapshot used in the preceding comparison. No upstream source or production runtime was changed by this audit.

Relevant upstream files:
- `src/Mayaqua/Network.c`: TubeSendEx/TubeSendEx2, TubeRecvSync, NewTubeData, FreeTubeData.
- `src/Cedar/IPC.c`: IPCSendL2, IPCRecvL2, IPCRecvIPv4, IPCProcessL3EventsEx, IPv4/IPv6 frame conversion.
- `src/Cedar/VLanAndroid.c`: VLanAndroidPaGetNextPacket, VLanAndroidPaPutPacket, VLanAndroidThread.
- `src/Cedar/Session.c`: SessionMain's PacketAdapter calls and SendBlocks construction.
- `src/Cedar/Connection.c`: HalfConnection directional socket accounting.
- `src/Cedar/Protocol.c`: server-side LH_SET_SESSION parameter assignment.

## Confirmed ownership contracts

### Tube API

- `TubeSendEx()` delegates to `TubeSendEx2()`.
- With the ordinary `max_num_in_queue == 0` path used here, TubeSendEx2 creates a new TUBEDATA using `NewTubeData(data, size, ...)` and inserts it into the Tube queue.
- `NewTubeData()` performs `Clone(data, size)`; it does not retain the caller's buffer pointer. Therefore the caller may free or reuse its source buffer after TubeSendEx returns.
- `TubeRecvSync()` removes and returns a TUBEDATA item from the queue. The receiver owns that returned item and must release it; VLanAndroidPaGetNextPacket correctly calls `FreeTubeData(d)`.
- Tube queue insertion/removal is protected by `LockQueue(t->Queue)`. This is the Tube's queue synchronization, not a wake-up mechanism for the separate Android TUN poll.
- `TubeSendEx2()` returns true after its insertion path even though it does not propagate a possible allocation failure from `NewTubeData()`; callers must not interpret true as a byte-delivery acknowledgement. This return-value semantic deserves a dedicated fault-injection test before relying on it for accounting.

### PacketAdapter contract as exercised by SessionMain

- `SessionMain` calls `pa->GetNextPacket(s, &packet)`; it treats `INFINITE` as adapter failure and frees the returned packet itself after either queueing or discarding it.
- It constructs a Cedar `BLOCK` from the returned packet before adding it to the session send queues.
- For receive direction, `SessionMain` passes `b->Buf` to `pa->PutPacket(s, b->Buf, b->Size)`. The Android adapter frees the passed buffer. If PutPacket returns false, SessionMain frees it as failure cleanup. Therefore a successful Android PutPacket consumes ownership; it must not retain the pointer after returning.
- VLanAndroidPaGetNextPacket's explicit allocation+copy is required by this current ownership interface: the Tube's TUBEDATA is released immediately, while SessionMain later frees the adapter-returned packet. Returning `d->Data` directly and then freeing `d` would be a use-after-free; returning it without freeing `d` would leak/transfer a structure whose ownership contract is not represented in PacketAdapter.
- VLanAndroidPaPutPacket sends through TubeSendEx and then frees the caller's buffer. This is safe specifically because TubeSendEx clones the bytes into its own TUBEDATA.

### IPC queues and blocks

- `IPCRecvIPv4()` and `IPCIPv6Recv()` dequeue a `BLOCK*` from their respective receive queues and return it to the caller. The Android TUN pump owns and releases each returned BLOCK.
- `IPCRecvL2()` dequeues a Tube item, creates a new BLOCK from its data, then frees the Tube item. This is another explicit copy boundary.
- `IPCProcessL3EventsEx()` drains the entire L2 receive Tube in a `while(true)` loop until IPCRecvL2 returns NULL. For IPv4 and IPv6 it clones the IP payload out of the Ethernet frame, then creates/enqueues a BLOCK in the IP receive queue. This work is not bounded by a packet or byte budget in the inspected upstream implementation.
- On uplink, `IPCSendIPv4WithDestMacAddr()` and `IPCIPv6SendWithDestMacAddr()` construct an Ethernet frame in a stack buffer and call IPCSendL2; IPCSendL2 calls TubeSendEx, which clones that frame into the Tube. Thus there are real copy/allocation boundaries beyond the one Malloc+Copy in VLanAndroidPaGetNextPacket.

## Confirmed scheduling/fairness concern

The Android main loop currently orders work as follows:

1. Call `IPCProcessL3EventsEx()`.
2. Run IPv6/DHCP maintenance.
3. Poll/read at most one TUN packet when the local buffer is empty.
4. Feed that packet into IPCSendIPv4/IPCIPv6.
5. After the configured TUN uplink batch budget (packet or byte threshold), call IPCProcessL3EventsEx again.
6. Drain IPC IPv4/IPv6 receive queues to TUN in an unbounded `while(true)` loop until empty or write EAGAIN/error.

Two separate unbounded drains are therefore relevant:
- **L2 ingress processing:** IPCProcessL3EventsEx drains every currently queued Ethernet frame before the loop gets to its next TUN read.
- **IP-to-TUN egress:** the Android worker drains every queued IPv4/IPv6 BLOCK until empty or TUN backpressure.

Under sustained load, either phase may consume a long scheduling interval. The first can delay TUN uplink reads while processing inbound L2 frames; the second can delay the next TUN uplink read while writing downlink packets. The previous audit highlighted the second issue; this trace adds the first. These are credible full-duplex fairness and tail-latency candidates, not proof of measured starvation or a fixed throughput ceiling.

A fair prototype should budget **both** phases independently (packet and byte caps), preserve a pending BLOCK plus offset across iterations, and guarantee periodic TUN readiness checks. It must also ensure DHCP, ARP, ND/RA and interrupt processing still make progress; simply truncating IPCProcessL3EventsEx without preserving protocol-control work could break configuration or neighbor resolution.

## Copy/allocation map: what is proven and what remains open

Proven explicit boundaries:
- TUN packet is read into the Android worker's stack buffer.
- IPv4/IPv6 conversion may copy the IP packet into an Ethernet frame stack buffer.
- IPCSendL2 -> TubeSendEx -> NewTubeData clones the outgoing Ethernet frame.
- IPCRecvL2 -> NewBlock copies the received Ethernet frame.
- IPCProcessL3EventsEx clones the IP payload out of the Ethernet frame and stores it in a new BLOCK.
- VLanAndroidPaGetNextPacket allocates and copies TUBEDATA into the PacketAdapter-owned buffer.
- SessionMain then wraps the PacketAdapter buffer in a Cedar BLOCK; exact NewBlock allocation/copy semantics should be recorded from its implementation before counting it as another copy.

The receive path therefore has multiple explicit copies before the packet reaches TUN; the transmit path also has multiple copies. Do not describe the current design as “one copy per packet” end-to-end. The optimization target should be the measured hottest copies/allocations, not an assumed zero-copy redesign.

A zero-copy or buffer-pool proposal must first prove:
1. who owns each buffer at every callback boundary;
2. how long the producer may reuse it;
3. how cancellation/teardown drains outstanding buffers;
4. how queue-full/drop paths release the buffer exactly once;
5. whether compression, QoS, packet inspection or delayed queues retain references.

## HalfConnection correction status

The upstream client-side ConnectionReceive logic counts C2S and S2C sockets. Once the socket count reaches `MaxConnection`, if either direction count is zero, it disconnects the last socket. Protocol.c assigns the negotiated `max_connection` and `half_connection` values to the server SESSION. This supports the failure mechanism documented in VpnM's DHCP/connection patch: a half-connection configuration with a one-socket ceiling cannot sustain both directions when the server declines QoS and the first socket is only C2S.

The floor `MaxConnection >= 2` when HalfConnection is enabled is therefore a compatibility/correctness guard, not a throughput tuning claim. The precise negotiated values and actual socket directions still need to be logged in real-server tests.

## Next experiments (not performed in this audit)

1. Add counters for L2 frames/bytes drained per IPCProcessL3EventsEx invocation, IPv4/IPv6 BLOCKs/bytes drained per TUN egress pass, TUN uplink packets/bytes between those passes, max pass duration, queue high-water marks and EAGAIN counts.
2. Run an isolated native harness with controlled continuous downlink, continuous uplink, and full-duplex traffic. Compare current unbounded behavior against bounded L2 and bounded TUN-egress variants.
3. Record goodput in each direction, p50/p95/p99 RTT, jitter, CPU per GiB, allocations/packet, bytes copied/packet, and queue high-water/drop counters.
4. Add tests for fairness under a permanently non-empty L2 queue and permanently non-empty IPv4/IPv6 egress queues; verify ARP/DHCP/ND/RA control-plane progress.
5. Inspect `NewBlock()` implementation and all Cedar queue/Compression/QoS ownership paths before designing a buffer pool or zero-copy adapter.
6. Keep all prototypes isolated from the production runtime until host tests, Android API matrix, descriptor tests and physical acceptance all pass.

## Status

- Source inspection only; no physical-device test or throughput benchmark was performed in this audit.
- No production runtime or upstream submodule source was modified.
- The next safe implementation step is instrumentation and a host-native fairness harness, not changing the live packet loop.
