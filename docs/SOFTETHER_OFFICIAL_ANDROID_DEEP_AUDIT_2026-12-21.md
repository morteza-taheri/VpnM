# Deep Audit: Official SoftEtherVPN-Android Reference

**Date:** 2026-12-21  
**Branch:** `feature/softether-native-engine`  
**Audit type:** source-level review; no physical device test and no performance result claimed.  
**Official reference:** `https://github.com/SoftEtherVPN/SoftEtherVPN/tree/master/SoftEtherVPN-Android`  
**Current upstream master inspected:** `b930bfa4cde79b63e582694a89aa0f33d0e2c2a4`  
**Pinned VpnM source:** `5be682bda753b65a24b9ee87edf336a105a9a87a`

## 1. Why this audit was repeated

The Android directory is not a separate VPN implementation. It is a Kotlin/Android service and JNI integration layer over the official Cedar/Mayaqua core, with the Android-specific L3 adapter in `src/Cedar/VLanAndroid.c`. The complete path must therefore be read across:
- `SoftEtherVPN-Android/app/src/main/java/org/softether/android/VpnEngine.kt`;
- `SeNative.kt` and `SeConfig.kt`;
- `app/src/main/cpp/se_jni.c` and `se_cfg.c`;
- `src/Cedar/VLanAndroid.c/.h`;
- Cedar Session, IPC, Connection and UDP acceleration code;
- Android CMake/Gradle build configuration.

The moving upstream master is only three commits ahead of VpnM's pinned source. The GitHub compare reports no changes to `SoftEtherVPN-Android`, `VLanAndroid.c/.h`, or the Cedar data-plane files in those three commits; the changed files are `src/Cedar/SW.c` and `src/Cedar/WinUi.c`. Thus the pinned commit remains a valid source baseline for the Android implementation reviewed here. Builds must nevertheless stay pinned, never track moving master.

## 2. Official Android data path

The official design is predominantly native after the TUN descriptor is attached:

1. Kotlin's `VpnEngine` creates/retains a `VpnService.Builder` interface and passes its file descriptor once through `nativeSetTunFd()`.
2. JNI creates a Cedar client session with `NewClientSessionEx()` and a `VLanAndroid` packet adapter.
3. `VLanAndroidThread` owns the Android TUN packet loop.
4. TUN-to-server packets are read natively and passed to `IPCSendIPv4()` / `IPCIPv6Send()`.
5. Server-to-TUN packets are taken from `IPCRecvIPv4()` / `IPCIPv6Recv()` and written natively to the TUN fd.
6. Cedar's Session/Connection code performs the SoftEther transport, encryption and optional UDP acceleration.

There is no Kotlin/JNI call per packet in this data path. JNI is used for lifecycle/configuration/status and descriptor attachment, not for every packet. This is an important positive architectural property; a new VpnM implementation should preserve it.

## 3. Packet-pump details that matter for speed

### 3.1 TUN descriptor mode

The Kotlin sample calls `Builder.setBlocking(true)`, but the native `VLanAndroidSetTunFd()` changes the shared descriptor flags to `O_NONBLOCK` before publishing it. Therefore the effective native packet-pump behavior is non-blocking. The descriptor is drained for stale packets on reconnect, with a bounded drain of 512 packets.

Do not infer effective blocking behavior from the Kotlin Builder call alone; inspect the native `fcntl(F_SETFL, ... O_NONBLOCK)` path.

### 3.2 Two distinct 10 ms waits

The source uses `ANDROID_GETNEXT_TIMEOUT_MS = 10` in two different places:

- `VLanAndroidPaGetNextPacket()` calls `TubeRecvSync(TubeFromIpc, 10 ms)` for the device-to-hub packet-adapter path.
- `VLanAndroidThread` calls `poll(TunFd, POLLIN, 10 ms)` when its local TUN input buffer is empty.

These waits must not be conflated. They are idle/empty-queue waits, not a fixed 10 ms delay applied to every packet. When the TUN fd is already readable, `poll()` should return immediately; when the Tube already contains a packet, `TubeRecvSync()` should return immediately.

However, the main VLAN worker's `poll()` watches only the TUN fd. A packet newly arriving in Cedar's IPC receive queues does not directly wake that poll. If the worker is asleep in the poll when a downlink packet is enqueued, the packet may wait for the remaining poll timeout (up to approximately 10 ms, excluding scheduler delay) before the next receive-queue drain. This is a credible downlink latency/jitter candidate, not proof of a 10 ms per-packet delay or a hard throughput cap.

A wake fd/eventfd/pipe signalled by the IPC receive-queue producer is a possible experiment, but it would require a carefully designed producer/consumer lifetime and lost-wakeup proof. Do not simply remove the timeout or introduce a busy loop.

### 3.3 Asymmetric drain policy / possible full-duplex starvation

The main loop limits the TUN-to-IPC direction's burst before calling `IPCProcessL3EventsEx()`: `ANDROID_TUN_DRAIN_PKTS = 128` or `ANDROID_TUN_DRAIN_BYTES = 128 KiB`.

The opposite IPC-to-TUN direction uses a `while(true)` drain until:
- no IPv4/IPv6 block remains, or
- a TUN write returns `EAGAIN`/ `EWOULDBLOCK`, or
- a fatal descriptor error occurs.

There is no corresponding packet/byte fairness budget for this downlink drain. Under a continuously replenished downlink queue, the loop may spend a long time draining receive blocks before returning to the top and checking TUN uplink readiness again. This is a source-level starvation/fairness candidate, especially for simultaneous download+upload or a saturated downlink. It is not yet a measured defect.

**High-priority experiment:** add counters and a bounded-drain prototype (packet and byte budgets) in a disposable test branch. Preserve the pending BLOCK and offset across iterations. Compare downlink goodput, uplink goodput, full-duplex goodput, p95/p99 latency, queue high-water marks and CPU/GiB. Do not change production behavior until this comparison shows a repeatable improvement without harming downlink throughput.

### 3.4 Per-packet allocation/copy on the packet-adapter receive path

`VLanAndroidPaGetNextPacket()` obtains a `TUBEDATA`, allocates a new buffer with `Malloc(d->DataSize)`, copies the complete packet, and frees the tube item. This is one explicit allocation and full-packet copy on each packet returned from the Android packet adapter to Cedar's Session path.

This may contribute CPU and memory-bandwidth overhead at high packets-per-second, particularly for small packets. It is a candidate for profiling, not an established bottleneck. Any zero-copy or ownership-transfer replacement must respect the Session packet-adapter contract and the tube item's lifetime; do not simply return `d->Data` and free the tube wrapper.

The reverse adapter function `VLanAndroidPaPutPacket()` queues the packet using `TubeSendEx()` and frees the caller's packet buffer. Measure the actual tube copy/ownership behavior before estimating total copies.

### 3.5 One TUN read per loop pass

The worker reads one packet into a 2048-byte stack buffer per loop iteration. If the TUN remains readable, the next `poll()` should return immediately, so this is not automatically a one-packet-per-10-ms throttle. It can nevertheless affect syscall rate and fairness under load. Measure packets per pass, poll return reason, bytes/packets per second and time spent in each direction before considering batching.

### 3.6 Partial TUN writes

The upstream loop retains a pending BLOCK and offset after a positive short write, then attempts to write the suffix on a later pass. VpnM's extracted `VpnmPacketPumpDrain()` deliberately preserves this state machine. Because Android TUN is packet-oriented, the exact semantics of a positive short write must be validated on a real descriptor; a suffix write could be semantically different from retrying the original packet if such a short write can occur.

Keep the current descriptor-level packet-boundary tests as a release gate. Do not declare the helper correct for real Android TUN solely because fake-writer host tests pass.

## 4. Official Kotlin service behavior

The official sample has several useful lifecycle optimizations:

- It keeps the same TUN interface across reconnects when the profile's interface fingerprint remains unchanged.
- It keeps a stable inner MAC per profile and caches the hub's IPv4 lease and IPv6 RA-derived information, so reconnect can avoid repeating DHCP/RA acquisition when valid.
- It uses a worker thread and a partial wake lock for the active VPN lifetime.
- It checks native connection status every 500 ms; this is a control-plane liveness loop, not the per-packet data path.
- It uses a 90-second connection-progress timeout that is extended when the native phase changes.
- It configures a fixed TUN MTU of 1500.

These features reduce reconnection/setup cost and Android network churn. They do not, by themselves, explain sustained throughput. The fixed MTU must be compared with the actual server/transport path; do not assume 1500 is always optimal on every mobile underlay.

## 5. Important official sample defaults that VpnM must not copy blindly

### 5.1 Certificate verification is disabled by default in the sample

The official sample's default CFG writes `CheckServerCert=false`; `SeConfig.checkServerCert` also defaults to false. The app seeds Android trust anchors into Cedar, but that alone does not turn certificate validation on.

This is a security policy choice in the sample, not a speed optimization. VpnM's intended policy remains strict certificate validation (`checkServerCert=true`) with validated CA injection. Do not weaken TLS verification for benchmark parity or speed.

### 5.2 HalfConnection and MaxConnection default mismatch

The official sample default sets `HalfConnection=true` and `MaxConnection=1`. VpnM's isolated build applies `apply_android_dhcp_fix.py`, which raises the minimum to two when half-connection is enabled (including imported profiles). The patch documents the Cedar negotiation failure mode when the hub does not grant QoS: a one-connection half-duplex session can be left with only the C2S socket and the receive side can disconnect it.

This is a compatibility/correctness fix, not a proven throughput improvement. Retain it in the isolated VpnM build and test both QoS-enabled and QoS-disabled servers. Do not treat the upstream sample's default as an ideal production configuration.

### 5.3 Android socket protection and DNS

The official sample JNI does not install VpnM's `VpnService.protect()` callback for native outbound sockets. VpnM's disposable build patches outbound TCP4/TCP6 and ephemeral UDP4/UDP6 socket creation to fail closed unless the socket-protection callback succeeds, and routes Android forward DNS through the VpnM resolver callback. This is necessary to prevent the VPN transport/control sockets from recursively entering the VPN tunnel and to preserve the app's chosen underlay path. It is not a throughput tuning feature, but it is a required Android integration difference.

## 6. Build configuration and comparison implications

The official Android project currently declares:
- Android Gradle Plugin 9.5.1;
- Kotlin Compose plugin 2.4.21;
- NDK 30.0.16248370;
- CMake 4.1.2;
- `minSdk=29`, `targetSdk=35`, `compileSdk=36`;
- vcpkg Android triplets for OpenSSL, libsodium and zlib;
- `-DNDEBUG -DVPN_SPEED` for non-Debug native builds.

VpnM's API29 isolated matrix builds the pinned official source with a separate CMake/JNI harness and VpnM-specific lifecycle, socket-protection, DNS and diagnostics patches. It is not a direct reproduction of the official APK build unless every build input, patch and variant is matched. The official sample APK and VpnM consumer APK must not be compared for speed as if they were identical clients.

## 7. What the source audit says about the original Android-vs-PC speed gap

The source review has identified three concrete Android-path candidates that merit measurement:

1. **Downlink wake-up latency:** the 10 ms TUN-only poll is not directly signalled by IPC downlink queue arrival.
2. **Full-duplex fairness:** IPC-to-TUN drains until empty without the packet/byte budget used by the TUN-to-IPC path.
3. **Per-packet allocation/copy:** the packet-adapter receive callback allocates and copies every packet from the Tube.

A fourth candidate is TUN packet-pump scheduling/syscall rate (one TUN read per loop). The Cedar-side queue and UDP acceleration concerns documented in `docs/SOFTETHER_DATA_PLANE_AUDIT.md` remain relevant but should be measured separately from these Android adapter costs.

None of these findings proves the original speed gap. The next controlled benchmark must measure the same pinned SoftEther core, same server, same underlay, same transport mode and same endpoint on Android and desktop. Report download, upload and full-duplex separately; include p95/p99 RTT, jitter, CPU/GiB, packet rate and queue drops. Alternate test order and retain raw samples.

## 8. VpnM integration boundary and current status

The upstream source submodule is candidate-only and not part of the production app's Gradle graph. The isolated CI workflow clones pinned commit `5be682b...`, applies VpnM-specific patches in a disposable workspace and builds an isolated consumer/runtime test package. Production `SoftEtherVpnService` has not yet been switched to this runtime.

The packet-pump helper is production-shared source code in the VpnM repository, but the compiled official runtime and current physical test harness remain isolated. Do not present their CI builds as production app integration or their host tests as physical TUN validation.

No physical Android test was performed during this audit. No throughput number was measured. No production runtime behavior was changed.

## 9. Next research and measurement sequence

1. Trace the exact packet-adapter contract and Tube ownership in Cedar/Session/IPC to determine whether the per-packet copy can be safely eliminated.
2. Add sampled instrumentation around poll wait, IPC queue drain, TUN read/write, packet counts and bytes; avoid synchronous per-packet logging.
3. Build a reproducible host-native fairness harness for continuous downlink + concurrent uplink and a real Android descriptor test for packet boundaries.
4. Compare baseline and bounded downlink drain with identical workload and collect goodput, latency, CPU/GiB and drops.
5. Evaluate eventfd/pipe wakeup only after measuring poll residence time and queue arrival-to-TUN-write latency.
6. Only after those measurements, make one isolated optimization at a time and rerun RXQ, lifecycle and real-server integration tests.
7. Then run the same-server/same-network Android-vs-desktop benchmark that is the project's original performance acceptance objective.

## 10. Primary source files reviewed

Official upstream:
- `SoftEtherVPN-Android/CMakeLists.txt`
- `SoftEtherVPN-Android/app/build.gradle.kts`
- `SoftEtherVPN-Android/app/src/main/AndroidManifest.xml`
- `SoftEtherVPN-Android/app/src/main/java/org/softether/android/VpnEngine.kt`
- `SoftEtherVPN-Android/app/src/main/java/org/softether/android/SeNative.kt`
- `SoftEtherVPN-Android/app/src/main/java/org/softether/android/SeConfig.kt`
- `SoftEtherVPN-Android/app/src/main/cpp/se_jni.c`
- `src/Cedar/VLanAndroid.c`
- `src/Cedar/VLanAndroid.h`
- `src/Cedar/Client.c`, `Session.c`, `Connection.c`, `IPC.c`, `UdpAccel.c`

VpnM:
- `SoftEtherEngine/UPSTREAM.lock`
- `SoftEtherEngine/patches/apply_android_packet_pump.py`
- `SoftEtherEngine/patches/apply_android_tun_fd_validation.py`
- `SoftEtherEngine/patches/apply_android_session_teardown.py`
- `SoftEtherEngine/patches/apply_android_socket_protector.py`
- `SoftEtherEngine/patches/apply_android_dhcp_fix.py`
- `SoftEtherEngine/android/official-runtime-library/consumer/src/main/cpp/VLanAndroidPacketPump.h`
- `docs/SOFTETHER_DATA_PLANE_AUDIT.md`
