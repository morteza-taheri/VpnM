# SoftEther UDP V2 Replay-Window Design Note

**Status:** source-traced design proposal; implementation deliberately deferred  
**Upstream:** SoftEtherVPN/SoftEtherVPN Developer Edition  
**Pinned source:** `5be682bda753b65a24b9ee87edf336a105a9a87a`  
**Scope:** receive-side UDP V2 replay handling and lifecycle constraints

## 1. Confirmed upstream receive path

The pinned implementation has this production path:

1. `SessionMain()` calls `ConnectionReceive()` on its session execution path.
2. The single production call site in `Connection.c` invokes `UdpAccelSetTick()`, then `UdpAccelPoll()`.
3. `UdpAccelPoll()` drains the UDP socket, calls `UdpAccelProcessRecvPacket()` for candidate datagrams, and enqueues non-NULL blocks in `UDP_ACCEL.RecvBlockQueue`.
4. The same `ConnectionReceive()` invocation drains `RecvBlockQueue` and transfers accepted blocks into the connection receive queue.
5. The client-side protocol cleanup calls `FreeUdpAccel()` after `SessionMain()` returns. Setup paths that disable UDP acceleration release the object before tunneling starts.

The pinned source has one production call site for `UdpAccelPoll()` (in `Connection.c`) and one production call site for `UdpAccelProcessRecvPacket()` (inside `UdpAccelPoll()`). The receive queue is therefore not evidence of an independent UDP worker: polling and draining are sequenced by the session receive path. This is a useful single-owner property for a future cache, but it must be revalidated against every supported upstream update and all platform-specific call paths before relying on lock-free access.

Relevant upstream files:
- `src/Cedar/UdpAccel.c`: `UdpAccelPoll()`, `UdpAccelProcessRecvPacket()`, `NewUdpAccel()`, `FreeUdpAccel()`.
- `src/Cedar/UdpAccel.h`: `UDP_ACCEL` state and `UDP_ACCELERATION_WINDOW_SIZE_MSEC`.
- `src/Cedar/Connection.c`: production poll and receive-queue drain.
- `src/Cedar/Session.c`: `SessionMain()` invokes `ConnectionReceive()`.
- `src/Cedar/Protocol.c`: UDP accelerator creation, setup disable, and cleanup.

## 2. What the current V2 checks do—and do not do

For encrypted V2 packets, `UdpAccelProcessRecvPacket()`:
- reads the 12-byte packet IV;
- authenticates/decrypts the body with ChaCha20-Poly1305 and a 16-byte tag;
- validates the local cookie;
- parses both 64-bit tick values, the inner payload length and flag;
- validates payload and padding boundaries;
- rejects a packet only when its `my_tick` is older than `LastRecvYourTick` by at least `UDP_ACCELERATION_WINDOW_SIZE_MSEC` (30 seconds).

It then advances the remembered tick values with `MAX()`, may create a data block, updates the peer endpoint when the peer tick advances, and refreshes receive/keepalive state.

This is a peer-tick-watermark age check, not a unique-packet replay filter. The comparison is against `LastRecvYourTick`, which is the maximum accepted remote `my_tick`; it is not a direct comparison against local wall-clock time (`a->Now`). Consequently, a previously authenticated packet with the same IV and tick can pass again while the peer-tick watermark has not advanced 30,000 ms beyond that packet—even if local wall-clock time has advanced by more than 30 seconds. Only accepted packets with a newer remote tick advance this rejection watermark.

A duplicate keepalive (zero-length inner payload) is especially easy to miss in a block-only test: it returns no data block but still updates receive/keepalive state when its echoed local tick is still fresh relative to `a->Now`.

AEAD authenticates packet contents; it does not by itself reject a replay of an unchanged valid ciphertext.

## 3. Safe insertion point for a future V2 replay cache

A candidate implementation should be limited initially to encrypted V2 (`Version > 1` and `PlainTextMode == false`). Do not silently apply the V2 assumptions to V1 or plaintext mode.

The receive function already retains a pointer to the 12-byte IV before advancing the input buffer. A future exact-IV cache should:

1. Preserve/copy the received 12-byte IV before the input buffer is advanced.
2. Perform AEAD verification first. Unauthenticated packets must not consume cache entries.
3. Complete cookie, length, padding, and existing tick-window validation.
4. Check the exact 12-byte IV against the per-`UDP_ACCEL` receive-direction cache.
5. Reject an already-seen IV before changing tick state, peer endpoint state, `LastRecvTick`, stable-receive state, or returning a block.
6. Record a new IV even when `inner_size == 0`, so duplicate keepalives cannot repeat their state effects.

The cache must be scoped to one `UDP_ACCEL` object and its receive key. It must be discarded when that accelerator is freed/recreated; it must never be shared across sessions or key epochs.

A replay cache must not be a sliding monotonic sequence check. Valid out-of-order datagrams with distinct IVs must remain acceptable whenever the existing protocol tick checks accept them. Only an exact previously accepted IV is a replay.

## 4. Window, memory and overflow are unresolved design constraints

The upstream age threshold is exactly 30,000 ms, but it is measured against the advancing remote peer-tick watermark (`LastRecvYourTick`), not elapsed local wall-clock time. A cache entry for packet tick `entry.my_tick` is safe to expire only after the accepted watermark satisfies `LastRecvYourTick - entry.my_tick >= 30000` (with guarded subtraction). Expiring an entry merely because 30 seconds passed locally is unsafe: if the peer watermark has not advanced, the original datagram remains acceptable to the upstream parser and can be replayed again. If the peer sends no newer tick, old entries may therefore remain live until the accelerator/session is destroyed.

A fixed small ring is not automatically sufficient. Approximate packet-rate examples at a 1,400-byte datagram size:

| Outer traffic rate | Approximate packets/s | Entries for 30 seconds |
|---:|---:|---:|
| 100 Mbit/s | 8,929 | 267,870 |
| 300 Mbit/s | 26,786 | 803,580 |
| 1 Gbit/s | 89,286 | 2,678,580 |

These are sizing illustrations, not measured Android throughput. They approximate the traffic volume over 30 seconds when the peer tick advances normally; they are not a strict upper bound on retention duration. If the peer-tick watermark stalls while new distinct-IV packets are still accepted, entries cannot be expired by wall-clock age and the cache can grow beyond these estimates. Exact cache memory depends on entry layout, hash/index overhead, alignment, allocator overhead, and whether expiry metadata is stored per entry. A 64K-entry cache would not cover 30 seconds at even the 100-Mbit/s illustration.

Do not evict an unexpired IV merely to make room: that makes a replay acceptable again inside the advertised window. Before implementation, choose and test an explicit bounded-memory policy. On capacity exhaustion, the safe behavior is to stop accepting UDP-accelerated traffic rather than silently forget replay history. However, the current upstream fatal UDP socket path marks `UDP_ACCEL.FatalError`, and `SessionMain()` treats that as a session disconnection. Capacity exhaustion must therefore **not** reuse `FatalError` without a separate, reviewed UDP-disable-to-TCP-fallback path.

## 5. UDP fallback distinction

The pinned `Connection.c` sender falls back to the ordinary TCP send FIFO when UDP acceleration is not ready (and to the R-UDP bulk tube when that configured path is available). A temporary loss of UDP readiness is therefore different from a fatal UDP socket error.

The pinned `Session.c` checks `s->UdpAccel->FatalError` after `ConnectionReceive()` and turns it into `ERR_DISCONNECTED` / `pa_fail`. Thus it is inaccurate to claim that every UDP failure simply falls back to TCP: readiness loss has a fallback path, but fatal socket errors can tear down the session. A future cache-overflow response needs its own carefully ordered transition that disables UDP acceleration while keeping the TCP session alive, then releases the UDP object only after its owner has stopped using it.

## 6. Implementation gates

Do not patch upstream until all of these are satisfied:

- Prove the single-owner invariant for every supported client/server and platform path at the pinned revision.
- Define a memory budget and a capacity model from measured packet rates, not a guessed small ring.
- Specify expiry semantics against the remote peer-tick watermark (not local wall-clock age), including stalled-watermark behavior and session/key-epoch teardown.
- Preserve out-of-order delivery for distinct IVs.
- Track zero-length keepalives as well as data packets.
- Test replay after local time advances while the peer-tick watermark is static, and test expiry only after the watermark advances by the exact threshold.
- Prove the overflow transition disables only UDP acceleration and does not disconnect the established TCP session.
- Prove cleanup cannot free the cache while `UdpAccelPoll()` or `ConnectionReceive()` is still using it.
- Extend the existing upstream parser harness with duplicate-IV, out-of-order, expiry-boundary, full-cache, keepalive-duplicate, reconnect/key-epoch and cleanup tests.
- Run API 24 and API 29 arm64 native builds and host harness under the pinned source patcher.

## 7. Decision

**No replay-cache code change is approved in this step.** The source trace confirms a clean potential insertion point and a likely session-thread ownership model, but memory sizing and the safe overflow-to-TCP transition are not yet proven. The next investigation should quantify realistic UDP packet rates and inspect the exact session shutdown/reconnect state machine before selecting the data structure or patch location.


## 8. Deterministic harness result — 2026-12-22

The pinned-source harness `SoftEtherEngine/tests/udp_v2_replay_harness.c` ran in all three JNI POC matrix jobs on commit `e70fb135930015a2a076ca88bf6cee8372f0cb77`:

- API24 arm64, non-diagnostics: PASS
- API29 arm64, non-diagnostics: PASS
- API29 arm64, diagnostics: PASS

All three emitted:
`KNOWN_REPLAY_BEHAVIOR: identical authenticated V2 datagram delivered twice`
and
`UDP V2 parser harness: PASS (replay acceptance is reported as a known gap)`.

Interpretation is intentionally strict: the harness proves the real upstream parser accepts the exact authenticated duplicate twice within its current tick window. It also confirms the existing tests for the 30,000 ms stale boundary, independent authentication of reordered packets, and rejection of IV/ciphertext/tag corruption, truncation, wrong cookie, and invalid inner length. It does **not** prove replay mitigation. The job is green because this behavior is currently characterized as a known issue, not because a replay cache exists.

Workflow evidence: [JNI POC run 50997729439](https://github.com/morteza-taheri/VpnM/actions/runs/50997729439). No replay-cache implementation was introduced. The design gates in section 6 remain mandatory; especially measure actual packet rate/memory and prove UDP-only fallback on cache pressure before implementing.


### Replay-harness extension — 2026-12-22

The deterministic harness was extended to characterize two previously implicit edge cases:
- an identical authenticated data datagram is still accepted after local `a->Now` advances by 60 seconds if `LastRecvYourTick` has not advanced;
- after a newer accepted peer tick advances `LastRecvYourTick` by 30,000 ms, the old datagram is rejected at the exact boundary;
- an identical authenticated zero-length keepalive is processed again and refreshes `LastRecvTick` while its echoed local tick remains fresh.

The added harness markers are `PASS: UDP V2 replay age follows peer-tick watermark, not local wall-clock expiry` and `KNOWN_REPLAY_SIDE_EFFECT: duplicate authenticated zero-length keepalive refreshed receive state`. These tests characterize upstream behavior; they do not implement replay protection.

## 9. Expanded replay characterization CI — 2026-12-22

The expanded deterministic harness from commit `b8e841789f1cfafac89afd73fa4852e4a576d679` passed in all three JNI build matrix jobs:

| Variant | Job | Result |
|---|---:|---|
| API29 arm64, diagnostics enabled | `157469800831` | PASS |
| API29 arm64, diagnostics disabled | `157469801397` | PASS |
| API24 arm64 | `157469801770` | PASS |

The logs explicitly contain all of these results in every variant:
- `KNOWN_REPLAY_BEHAVIOR: identical authenticated V2 datagram delivered twice`
- `PASS: UDP V2 replay age follows peer-tick watermark, not local wall-clock expiry`
- `KNOWN_REPLAY_SIDE_EFFECT: duplicate authenticated zero-length keepalive refreshed receive state`
- `PASS: UDP V2 stale-tick comparison rejects at the exact 30000 ms boundary`
- `UDP V2 parser harness: PASS (replay acceptance is reported as a known gap)`

This confirms the characterization tests themselves pass and the documented replay gap remains present. It is not a security fix and must not be represented as replay protection.

Workflow: [JNI POC run 51005857595](https://github.com/morteza-taheri/VpnM/actions/runs/51005857595).
