# Official SoftEther Session + TUN Integration Design

**Date:** 2026-12-14  
**Branch:** `feature/softether-native-engine`  
**Status:** Architecture decision record; no production service wiring authorized.

## 1. Decision

Reuse the pinned official Cedar/Mayaqua Session and `VLanAndroid` packet pump. Do not build a second packet-copy loop and do not route the official runtime through the legacy `ConnectionController`. The existing `SoftEtherVpnService` remains the only Android `VpnService`, and its `TunOwnershipCoordinator` remains the sole owner of the `ParcelFileDescriptor`.

The official engine is admitted only through the existing process-wide `NativeLifetimeRegistry.process` strict lease. The official runtime must never introduce a second independent native-process lock.

## 2. Required ownership graph

- **VpnService:** owns the established `ParcelFileDescriptor`, the selected physical `Network`, and the service lifetime.
- **Official session owner:** owns the native Session handle, Cedar/Mayaqua runtime-init state, callback bridge objects, and the strict process lease.
- **VLanAndroid:** borrows the TUN file descriptor; it may use it only until native disconnect has positively joined all packet-pump workers.
- **Socket/DNS JNI gates:** hold global references to their Kotlin/Service callback targets. Those references remain live until all native callback-capable workers are stopped and each gate's clear operation confirms its in-flight callback barrier.
- **Legacy SoftEther controller:** remains mutually exclusive with the official owner through the same process lease; it must not be started alongside the official packet pump.

## 3. Start protocol

All blocking native work runs on an IO executor, never on the main thread. The operation is serialized by the official owner and the strict lease.

1. Validate that the selected underlay is a validated physical `Network` (Wi-Fi, cellular or Ethernet; never a VPN network). If unavailable, defer start without entering Cedar.
2. Acquire `NativeLifetimeRegistry.process.tryAcquireStrict()`. A legacy or unresolved owner blocks admission.
3. Install socket-protection and network-scoped DNS JNI callback gates. The socket callback must call `VpnService.protect(fd)` and bind that same descriptor to the selected physical `Network`; either failure is fatal (fail closed).
4. Set hamcore/cache paths and initialize Mayaqua, Cedar and the Cedar runtime exactly once for the process. Track each successful/attempted stage so partial initialization can be unwound safely.
5. Build the account CFG from validated VpnM profile data. Certificate verification and trust anchors must follow explicit VpnM policy; never inherit the sample's `CheckServerCert=false`.
6. Call official `nativeConnect(cfg, reuseInterface)`. Store the returned handle immediately, before polling or any suspend point.
7. Poll native state with a finite connection deadline and cancellation checks. A failed, cancelled or timed-out attempt must still synchronously disconnect the exact published handle and join workers before callbacks can be cleared.
8. Read negotiated IPv4/IPv6 configuration from the native getters. Validate address, prefix/mask, gateway, DNS and classless routes. Reject malformed or contradictory configuration; do not invent defaults.
9. Map negotiated values plus the user's existing routing policy into the app's `ConnectionConfig`/VPN builder inputs. Preserve default/split/manual/ignored route semantics, app allow/deny lists, DNS policy and MTU. IPv6 must be either fully configured and routed or explicitly disabled for that session.
10. Establish the TUN through the existing service API using the captured session identity. Verify that the returned descriptor is still owned by that session.
11. Attach the borrowed FD using `nativeSetTunFd(handle, fd)`. A false result or exception is a failed/partial attach: keep the descriptor open and run native disconnect before attempting release.
12. Mark the session connected only after native configuration and TUN attachment both succeed.

## 4. Stop protocol and destruction barrier

The required order is deliberately the reverse of unsafe legacy teardown:

1. Atomically reject new starts and new TUN attachment for the session; invalidate the session's TUN installer identity.
2. Request native session stop and wait for the patched `nativeDisconnect(handle)` to confirm Session teardown plus VLan/IPv6 worker joins. A stale handle, false result, exception or timeout is **not** proof of completion.
3. Only after confirmed native join, release the service-owned TUN descriptor through `TunOwnershipCoordinator`. Native code never closes the borrowed FD.
4. Clear the DNS JNI gate and wait for its in-flight callbacks; then clear the socket-protection JNI gate and wait for its in-flight callbacks. Keep Kotlin callback objects strongly reachable until each clear returns true.
5. Release the process-global Cedar/Mayaqua runtime only after the native Session is gone and both callback gates are cleared. The lifecycle coordinator now enforces this as a distinct `releaseNativeRuntime()` barrier before strict-lease confirmation.
6. Confirm/release the strict process lease only after all previous stages have positively completed.

If any native join, TUN release, callback clear, runtime release or lease confirmation fails, retain unresolved handles/descriptors/callback owners and the strict lease for a later retry. A timer expiry is diagnostic information, never permission to free memory or close a descriptor under a live native worker.

`SoftEtherVpnService.onDestroy()` must await this owner barrier on IO before releasing official TUN/callback/runtime resources. It must not call the legacy `tunOwnership.releaseAll()` first and then asynchronously destroy the official controller. Main-thread shutdown must remain non-blocking; the bounded wait is a service policy, not a fabricated success state.

## 5. Gradle/module boundary

Do not add the nested standalone POC Gradle build as a dependency of the root build unchanged. Its source set currently compiles selected source files from `SoftEtherClient` directly; simply including it in root settings while also making `SoftEtherClient` depend on it risks duplicate class definitions and a circular dependency.

Before service composition:

1. Promote the official runtime to a root-build Android library module with its native AAR/JNI artifacts supplied by a reproducible build task.
2. Move shared account/configuration and negotiated-network mapping types into a single dependency-neutral module (or make the official runtime consume the existing owner module without copying source files).
3. Keep `OfficialSoftEtherProcessLease` in `:softEtherLeaseContract`.
4. Keep `NativeLifetimeRegistryOfficialProcessLease` in `SoftEtherClient`, because only that module owns the real process registry.
5. Make the dependency direction one-way: `SoftEtherClient` may compose the official runtime; the official runtime must not depend on `SoftEtherClient`.
6. Ensure the official native library is packaged only in the isolated development variant until all device acceptance gates pass. No production engine selection flag or fallback behavior changes in this phase.

## 6. Required test matrix

### JVM / host tests
- Runtime init partial failure at each boundary; release called exactly once only for stages actually entered.
- Strict lease contention against legacy connect, legacy teardown, and another official owner.
- Cancellation before native handle publication, immediately after publication, while connecting, after DHCP, during TUN establish and during FD attach.
- Attach-vs-stop, stale session id, stale fd, repeated stop and retry after every false/throwing cleanup operation.
- Route translation parity for IPv4/IPv6, classless routes, split routing and app exclusions.

### Physical-device instrumentation
- API 24 and API 29+ on ARM64; also a current Android release.
- Real disposable SoftEther hub: authenticated Session and negotiated DHCP.
- Real VpnService callback: verify TCP and UDP sockets are protected and bound to the selected physical Network; deliberately force protect/bind failures and verify fail-closed behavior.
- Establish exactly one TUN and attach its FD to VLanAndroid.
- Verify both directions: app-originated traffic reaches a controlled endpoint through the tunnel, and replies return to the originating app. Include DNS and MTU/fragmentation checks.
- Verify split routes and app allow/deny rules do not leak traffic to the underlay.
- Stress reconnect, physical-network handover, screen-off/doze, service destruction, process recreation and repeated start/stop.
- Capture logcat, native tombstones, `/proc/<pid>/task` snapshots, FD counts, negotiated addresses/routes, packet counters and throughput/latency.

## 7. Acceptance rule

The current CI results certify compilation, JVM ownership contracts, isolated JNI packaging and APK assembly. They do not certify a live tunnel. The official engine remains a non-production POC until the real-server + VpnService + bidirectional TUN tests and the lifecycle stress matrix pass on physical devices and are reviewed. The current production engine and `main` remain unchanged.


## 8. Lifecycle contract implementation checkpoint

The platform-neutral lifecycle coordinator now exposes a required `releaseNativeRuntime()` operation and tracks whether native runtime initialization may have been entered. Runtime release is attempted only after native worker join and both callback gates clear. A false result or exception retains the strict process lease and can be retried without repeating completed teardown stages. The Android owner delegates this operation to `OfficialSoftEtherNativeSessionLifecycle.releaseRuntime()`.

The concrete isolated implementation in `OfficialSoftEtherNativeSessionLifecycleImpl` now also polls `nativeGetStatus()` to a finite deadline, publishes and retains the Session handle before polling, fails closed for native error/disconnected states, and maps/validates negotiated IPv4/IPv6 interface configuration before reporting start success. It exposes a guarded `attachTunFd(fd)` method that borrows the service-owned descriptor and refuses attachment before successful native configuration. A timeout or failed status leaves the handle retained so the lifecycle coordinator must disconnect/join before callback/runtime cleanup.

A concrete isolated implementation now exists in `OfficialSoftEtherNativeSessionLifecycleImpl`: it loads the official JNI library, installs hamcore paths, arms partial-init cleanup before entering Mayaqua, initializes Mayaqua/Cedar, creates the Cedar runtime, obtains a CFG from an injected provider, stores the returned Session handle, synchronously disconnects it, and delegates final cleanup to `SeNative.nativeRelease()` only after the coordinator has cleared both callback gates. A failed disconnect retains the handle; a failed runtime release keeps the release obligation armed for retry. The implementation is included in the standalone official-runtime library source set.

This implementation has not yet passed the current Android CI run or a device-level exercise through `OfficialSoftEtherAndroidSessionOwner`. It still does not create the service-owned TUN, compose the `OfficialSoftEtherTunCoordinator` with the service's actual `TunOwnershipCoordinator`, or integrate with `SoftEtherVpnService`. The new `attachTunFd(fd)` method is only a guarded JNI boundary; it is not yet wired to a real descriptor owner. The direct instrumentation probe still exercises JNI lifecycle separately. Therefore this checkpoint closes the missing concrete native init/connect/disconnect/release adapter, but does not establish a working VPN tunnel or authorize production service wiring.


## Session-owned TUN bridge contract — 2026-12-14

The existing app-side `TunOwnershipCoordinator<ParcelFileDescriptor>` now exposes two narrowly scoped operations for the isolated engine:

- `withHandle(session, action)` pins the exact descriptor owner under the coordinator monitor while the bounded JNI FD-attach callback executes. A concurrent claim/release cannot close or replace the descriptor during attachment. The callback must not re-enter TUN ownership methods.
- `releaseIfOwnedOrAbsent(session)` is idempotent for an absent descriptor and refuses to touch a descriptor owned by another session.

`SoftEtherVpnService.withOfficialSessionTunFd(session, attach)` passes the service-owned `ParcelFileDescriptor.fd` directly while pinned; it deliberately does not duplicate-and-close an FD (which would leave JNI with an invalid integer). `releaseOfficialSessionTun(session)` delegates to the session-safe release operation. The isolated Android owner now accepts an atomic `withServiceTunFd` callback rather than a racy read-then-attach FD supplier.

Host JVM tests cover attach-vs-release serialization and absent/foreign-owner release behavior. This is a bridge API, not service composition: the current production `ConnectionController` still does not instantiate the official owner or call the bridge. The official session's negotiated address data still needs to be consumed by a development-only `VpnService.Builder` path, and the full start/stop ordering must be integrated without disturbing the legacy engine. Do not enable production wiring or switch engines.
