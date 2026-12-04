# Hev Android readiness and integration plan

Date: 2026-12-04
Branch: `feature/iran-split-routing-completion`
Upstream: `heiher/hev-socks5-tunnel`, tag `2.20.0`

## Confirmed test status

- The user reports that the Android device instrumentation test completed successfully.
- The test covers the packet-oriented Unix `SOCK_DGRAM` socketpair behavior, full-duplex packet return, Hev's `FIONBIO` requirement, and the expected harmless failure of `TUNGETIFF` on a socketpair.
- GitHub Actions run [47362661622](https://github.com/morteza-taheri/VpnM/actions/runs/47362661622), commit `008c9cead3fe53c7da19e506d6b1269a35871b9b`, completed successfully. Unit tests, split-routing/SoftEther tests, Android instrumentation APK compilation, and debug/release APK assembly/upload all passed.
- This proves the packet-channel compatibility test, not the Hev-to-SOCKS5 end-to-end path. No Hev binary is integrated into VpnM yet, and no production packet forwarding has changed.

## Additional upstream source finding: startup readiness

The tagged upstream source was inspected directly:

- `hev-jni.c` sets its process-global `is_running` flag immediately before creating the worker thread.
- The worker calls `hev_socks5_tunnel_main(path, fd)`, but currently discards its integer return value and only clears `is_running` after the call returns.
- `hev_socks5_tunnel_main_from_file()` returns `-1` if configuration parsing fails; the main inner routine also returns an error if tunnel initialization fails.
- The main inner routine calls `hev_socks5_tunnel_init(tun_fd)` before entering `hev_socks5_tunnel_run()`. A successful init is the earliest reliable point at which the adapter can report READY.
- Therefore `TProxyIsRunning()==true` only means that the worker thread was created. It does not mean configuration parsing, socket initialization, or the Hev packet loop succeeded.

## Required JNI lifecycle patch before importing the AAR

Do not build production code around polling `TProxyIsRunning()`. The pinned upstream source should be rebuilt with an explicit state contract:

| State | Meaning |
|---|---|
| STOPPED | No worker is active |
| STARTING | Worker created; config/init not yet confirmed |
| READY | Config parsed and `hev_socks5_tunnel_init()` succeeded |
| STOPPING | Shutdown requested; worker join in progress |
| FAILED | Worker exited with an error; expose the native return code |

Implementation outline:

1. Add an atomic readiness/state value to the Hev JNI layer, initially STOPPED.
2. Set STARTING before `pthread_create()`; if thread creation fails, restore STOPPED and return failure.
3. Add a small exported native readiness signal at the successful boundary immediately after `hev_socks5_tunnel_init()` and before `hev_socks5_tunnel_run()`. Clear it during `hev_socks5_tunnel_fini()`.
4. Expose `TProxyGetState()` (and optionally `TProxyGetLastError()`) to Java. Keep `TProxyIsRunning()` for backward compatibility, but never use it as READY.
5. Capture the return value from `hev_socks5_tunnel_main()` in the worker. If it exits before READY or returns an error, transition to FAILED; after an orderly stop/join, transition to STOPPED.
6. Ensure a new start cannot overlap a previous worker and that the caller-owned socketpair descriptors remain open until stop/join returns.
7. Add native/JVM tests for malformed config, closed fd, init failure, early worker exit, stop during startup, repeated start/stop and state transitions.

The JNI change must be built from the exact 2.20.0 source tag (or its resolved commit) and the upstream MIT license/notice must be retained. The AAR and all packaged ABI libraries must be checksum-verified.

## End-to-end proof after the lifecycle patch

The next Android instrumentation milestone must start the actual Hev library against a loopback fake SOCKS5 server, not merely exercise socketpair syscalls:

- TCP: feed a synthetic IPv4 TCP SYN packet through the app side of the socketpair; assert a SOCKS5 CONNECT request reaches the fake server and a valid response packet returns through Hev.
- UDP: feed a synthetic UDP packet; assert UDP ASSOCIATE and the SOCKS5 UDP datagram framing are correct, then verify the reply packet returns intact.
- Failure cases: malformed configuration, unavailable SOCKS5 relay, closed channel, stop during startup, queue saturation, MTU overflow and repeated start/stop.
- Verify IPv4 and IPv6 behavior and that the Hev worker reaches READY only after successful initialization.

## Physical-network relay requirements

Hev's configured SOCKS5 upstream must be a loopback relay owned by VpnM. The relay must decide which network to use and create the outbound sockets itself:

- DIRECT socket: create unconnected socket, require `VpnService.protect(fd)`, require binding to a verified non-VPN physical `Network`, and only then connect/send.
- VPN socket: leave it unprotected so Android routes it through the currently active VpnM TUN and existing VPN engine. This must be proven for each protocol engine; do not assume identical behavior across OpenVPN, SoftEther and SSTP.
- Any protect/bind/connect failure is fail-closed. Never retry by silently changing a DIRECT socket into a VPN socket or vice versa.
- TCP CONNECT and UDP ASSOCIATE need separate correct implementations. UDP must preserve datagram boundaries, SOCKS5 UDP headers, address types, relay endpoint and fragmentation semantics.
- The listener must bind only to loopback and must not be reachable from the LAN.
- Network callbacks must retain and validate the actual physical `Network`; the Android default network may be the VPN itself. On Wi-Fi/mobile handover, invalidate and recreate affected sockets.

## Architecture decision still open

The socketpair test removes one important compatibility risk, but it does not solve hostname attribution or unify the three VPN engines.

- Existing static Iranian IP/CIDR bypass remains separate and unchanged.
- Domain rules must not be converted to IP bypasses using a one-time DNS lookup.
- A shared CDN IP can represent Iranian and non-Iranian hostnames; route decisions must remain per exact flow.
- Unknown, stale, ambiguous, fragmented or unsupported flows stay on VPN.
- OpenVPN, SoftEther and SSTP each need an independently proven VPN-bound return path. No protocol may be declared supported based only on the SoftEther prototype.
- The production DIRECT switch remains OFF. No new Hev dependency or production forwarding path is introduced by this plan.

## Upstream source references

- https://github.com/heiher/hev-socks5-tunnel/tree/2.20.0
- https://github.com/heiher/hev-socks5-tunnel/blob/2.20.0/src/hev-jni.c
- https://github.com/heiher/hev-socks5-tunnel/blob/2.20.0/src/hev-main.c
- https://github.com/heiher/hev-socks5-tunnel/blob/2.20.0/src/hev-socks5-tunnel.c
- https://github.com/heiher/hev-socks5-tunnel/blob/2.20.0/conf/main.yml
