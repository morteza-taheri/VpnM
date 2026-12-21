# SoftEther DHCP Patch and TCP Scheduler Reconciliation

**Date:** 2026-12-21  
**Branch:** `feature/softether-native-engine`  
**Upstream source lock:** `5be682bda753b65a24b9ee87edf336a105a9a87a`  
**Scope:** source/document audit only; no production runtime behavior changed.

## 1. GitHub access and branch safety

The GitHub connector successfully read repository metadata for `morteza-taheri/VpnM`. The authenticated permissions reported by GitHub are `pull=true`, `push=true`, and `admin=true`; the default branch is `main`.

At the time of this audit, comparing `main` with `feature/softether-native-engine` reported a diverged history: the feature branch was 1,034 commits ahead and 12 commits behind, with merge base `9e45ac64f53cbaf821ddb38c71da99635b85c8b2`. This is not a routine fast-forward situation. Do not merge, rebase, force-push, or update the feature branch from `main` as part of this audit. Keep `main` untouched. Re-evaluate divergence before any future integration.

## 2. What the Android DHCP patch actually changes

The existing `SoftEtherEngine/patches/apply_android_dhcp_fix.py` contains two independent fixes. They must not be conflated.

### D4a — DHCP broadcast UDP pseudo-header destination

In upstream `src/Cedar/IPC.c`, the patch changes the UDP pseudo-header destination from an unconditional `IPToUINT(dest_ip)` to:

```c
ph->DstIP = (dest_ip != NULL) ? IPToUINT(dest_ip) : Endian32(0xffffffff);
```

The patch rationale is that DHCP broadcast construction can pass a null `dest_ip` while the transmitted IPv4 header uses `255.255.255.255`. The UDP checksum pseudo-header must use the same destination as the transmitted IPv4 packet. Unicast requests continue to use the supplied destination.

This is a DHCP packet-correctness fix, not a throughput optimization. Keep it isolated from the connection-count discussion.

### D4b — minimum client connection count for half-connection mode

The patch changes the sample JNI default from `MaxConnection=1` to `2` when `HalfConnection=true`. More importantly, it also applies a guarded floor to copied/imported account options in `nativeConnect`:

```c
if (option.HalfConnection && option.MaxConnection < 2)
{
    option.MaxConnection = 2;
}
```

The guard is essential: full-connection profiles with `HalfConnection=false` are not rewritten, even if they request one connection.

The patch rationale is specific to the no-QoS case. The client-side session negotiation can clamp the server's maximum connection count to the stored client option. If that option remains one while half-connection is enabled, the client can end up with only one directional TCP socket; the receive-side connection invariant then rejects the incomplete half-connection. The floor of two preserves one socket per direction.

This patch does **not** set every half-connection session to four sockets. The separate upstream QoS negotiation rule raises the requirement to at least four when QoS and half-connection are both enabled. Therefore:
- half-connection without QoS: client floor of two is the relevant safeguard;
- QoS without half-connection: upstream QoS policy requires at least two;
- QoS plus half-connection: upstream policy requires at least four;
- R-UDP: separate rules apply; do not apply TCP assumptions blindly.

The patch's floor of two is not evidence that the server will or should negotiate exactly two in every mode.

## 3. Existing regression tests and their limits

`SoftEtherEngine/tests/test_android_dhcp_fix_patch.py` has six host-side tests covering:
- the DHCP broadcast pseudo-header anchor and unicast preservation;
- failure on missing or duplicate patch anchors;
- the default half-connection setting;
- the imported-profile guarded floor;
- preservation of one-connection full-connection profiles;
- a small model of the no-QoS half-connection failure and QoS-plus-half-connection minimum.

These are patch-contract tests over source fixtures and a simplified negotiation model. They do not compile the patched upstream source, run a live VPN session, or prove DHCP delivery on a physical Android device. Keep those claims separate in reports.

## 4. TCP scheduler findings already recorded in the branch

The existing `docs/SOFTETHER_TCP_PARALLEL_SCHEDULER_AUDIT.md` records a source trace against the pinned upstream revision. Key points to retain:

1. Additional TCP connections are opportunistic and interval-driven, not throughput-adaptive. The active/in-progress counter is not necessarily a count of established sockets.
2. Ordinary TCP scheduling is not equal round-robin striping. The scheduler selects an ordinary socket using `LateCount`; QoS high-priority traffic can be assigned to a separate eligible socket.
3. `SendBlocks2` is the high-priority queue; `SendBlocks` is ordinary traffic.
4. Queue saturation has several distinct drop sites: send ingress byte cap, per-priority queue item cap, per-socket FIFO quota batch drop, global Cedar receive queue budget, and per-session `ReceivedBlocks` item cap.
5. The `ConnectionSend()` per-socket FIFO quota check occurs before branching into ordinary TCP, UDP acceleration, or R-UDP bulk egress. Consequently, a selected TCP FIFO quota can gate data destined for a non-TCP egress path. This is a high-priority instrumentation target, not a justified behavior change.
6. TCP FIFO budget exhaustion that returns `SOCK_LATER` is read throttling/backpressure, not the same event as a block drop.

The full scheduler audit contains the detailed selection logic, ownership sites, and diagnostic plan. Do not duplicate or weaken it with historical-source assumptions.

## 5. Required observability before optimization

Keep the existing scheduler, queue limits, and connection defaults unchanged until the following are measured independently:

- requested, negotiated, in-progress, and established connection counts;
- ordinary versus QoS queue enqueue/dequeue/drop packets and bytes;
- per-socket FIFO bytes, quota, drain progress, and batch-drop counts;
- active egress mode at each FIFO-quota decision (TCP, UDP acceleration, R-UDP bulk);
- global receive queue-budget drops versus per-session receive-queue-cap drops;
- FIFO-budget read throttling / `SOCK_LATER` events;
- queue high-water marks and, where safely measurable, oldest-item age;
- goodput, RTT under load, retransmissions, CPU, memory, battery, and thermal state.

Do not log per packet. Prefer bounded counters and periodic/on-demand snapshots. Confirm thread ownership and teardown synchronization before adding counters.

## 6. Decisions

- Keep `apply_android_dhcp_fix.py` unchanged pending a separate source-level compile/integration check.
- Keep upstream queue limits and the TCP scheduler unchanged.
- Do not interpret `-DVPN_SPEED` alone as a general speed profile.
- Keep TLS certificate validation enabled; no performance experiment may disable certificate validation.
- Do not claim throughput improvement from source inspection or host fixture tests.
- Keep all work on `feature/softether-native-engine`; do not touch `main` or merge the diverged branch during this audit.
