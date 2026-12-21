# SoftEther Next-Stage Build and TUN-06 Audit — 2026-12-21

**Branch:** `feature/softether-native-engine`  
**Scope:** verify the actual build boundary, distinguish instrumentation compilation from execution, and record the next safe implementation gate.  
**Production status:** no adoption approved; `main` and the production SoftEther backend remain unchanged.

## 1. Current branch relationship

A live GitHub compare reports:

- `main` base SHA: `30bd7c798ecf2a3606bc6ff29888da8761e09be5`
- Merge base: `9e45ac64f53cbaf821ddb38c71da99635b85c8b2`
- `feature/softether-native-engine`: 939 commits ahead and 12 behind.
- Compare status: `diverged`.

Do not merge the 12 commits without a targeted compatibility review. The branch contains native lifecycle, JNI, TUN, network-binding and isolated consumer changes whose assumptions need to be preserved.

## 2. Build boundary: two separate Gradle projects

The root `settings.gradle` includes `:SoftEtherClient` and `:softEtherLeaseContract`, but does not include the standalone project at `SoftEtherEngine/android/official-runtime-library`.

The standalone project has its own `settings.gradle` and includes:

- `:official-runtime`
- `:consumer`
- `:lease-contract`

Therefore, root Android CI tasks targeting `:SoftEtherClient` do not compile or test the standalone consumer unless a workflow explicitly invokes Gradle with `-p SoftEtherEngine/android/official-runtime-library`.

This is intentional isolation today, but it means root CI success is not evidence for the standalone consumer.

## 3. What the dedicated JNI workflow actually proves

The branch workflow `.github/workflows/softether-official-jni-poc.yml` explicitly:

1. Builds pinned official Cedar/Mayaqua and the VpnM JNI bridge for API 24/API 29 matrix variants.
2. Stages the resulting native libraries into the standalone `official-runtime` library.
3. Runs Gradle with `-p "$MODULE"` and tasks:
   - `:official-runtime:assembleRelease`
   - `:consumer:assembleDebug`
   - `:consumer:assembleDebugAndroidTest`
4. Verifies AAR/APK native library packaging, hamcore asset, selected manifest entries and selected DEX classes.
5. Uploads the AAR, consumer APK and instrumentation APK as artifacts.

**Important limit:** `:consumer:assembleDebugAndroidTest` compiles/packages the instrumentation APK. The inspected workflow does not invoke `connectedDebugAndroidTest`, `deviceDebugAndroidTest`, or another instrumentation execution task. Thus this CI workflow proves instrumentation packaging, not that the instrumentation tests ran or passed on an Android runtime.

The physical instrumentation execution is a separate evidence item and must be reported with its own device/build identity and test output.

## 4. Consumer lifecycle probe is not a real VPN acceptance test

The inspected `SoftEtherHeadlessRuntimeTest.nativeSessionLoopbackStartStopJoinsWorkers()` is deliberately limited:

- It uses a loopback destination (`127.0.0.1:1`) and an isolated test service.
- `NativeSessionProbeService.protectAndBindSocket()` only validates the FD and increments a callback counter.
- The test service explicitly does not call `VpnService.protect()` and does not bind a real physical network.
- The probe does not request VPN consent or establish an Android TUN descriptor.
- It tests native initialization, callback reachability and teardown/worker join contracts, not authenticated remote connection, bidirectional VPN traffic, DNS correctness on a selected underlay, or leak-free TUN routing.

A pass here must not be described as end-to-end VPN connectivity or proof of production socket protection.

## 5. TUN-06 production-shared packet-pump finding

The current `VLanAndroidPacketPump.h` state machine stores `pending` and `offset`. After a positive `write_tun()` result it increments `offset`; if the block is not complete, the loop calls `write_tun()` again with the remaining suffix.

That behavior is explicitly stream-like. A TUN descriptor is packet-oriented, so a positive short write followed by a second write could be interpreted as a separate malformed packet rather than continuation of the original packet.

Evidence boundary:

- Host harnesses can validate the helper's state machine, but cannot establish real Android VPN descriptor semantics.
- The public Android 13 Redmi Note 11 kernel source inspected in the TUN-06 design returns the original packet length on successful paths and negative errors on failure; no positive-short success path was found in the inspected function.
- The exact handset kernel has not yet been matched against the source tree because `uname -r`, `/proc/version`, device codename and build fingerprint have not been captured in the acceptance evidence.

**Decision:** keep the production helper unchanged until a real descriptor probe establishes the behavior. TUN-06 must perform exactly one native `write(fd, packet, packet_length)` per packet, capture the raw return value and errno, and stop on a positive short result. It must never retry the suffix as a second packet.

## 6. Security/provenance boundary

`SoftEtherEngine/UPSTREAM.lock` still marks the official upstream snapshot as candidate-only and production adoption as not approved. The pinned source is `SoftEtherVPN/SoftEtherVPN` at `5be682bda753b65a24b9ee87edf336a105a9a87a`. The submodule is source provenance and is not itself the production Gradle/CMake runtime dependency.

The Android adapter must continue to preserve the VpnM security requirements: certificate validation enabled by default, explicit CA injection where required, fail-closed outbound socket protection, and no silent insecure fallback.

## 7. Next implementation gates

### Gate A — handset kernel identity
Capture on the target device:

```sh
adb shell uname -r
adb shell cat /proc/version
adb shell getprop ro.product.device
adb shell getprop ro.build.fingerprint
```

Compare the output to the kernel source revision before claiming source-level behavior matches the handset.

### Gate B — instrumentation-only TUN prototype
In the isolated consumer package only:

1. Establish a minimal `VpnService` TUN with a test-only address and route.
2. Prove local UDP delivery with a Kotlin-only packet builder/receiver first.
3. Add a test-only JNI method that performs exactly one `write()` per packet and never owns/closes the borrowed FD.
4. Record requested length, returned length, errno (only for -1), packet ID and monotonic timestamp.
5. Verify packet identity, exact datagram length, duplicate/missing packets, bounded pressure and stop-before-close ordering.
6. Keep the probe out of the release AAR and production JNI exports.

### Gate C — explicit CI semantics
Keep separate status labels for:
- native compile and symbol checks;
- AAR/APK packaging;
- instrumentation APK compilation;
- instrumentation execution on emulator/device;
- physical real-server/TUN acceptance.

Do not collapse these into one generic “SoftEther CI passed” claim.

### Gate D — production integration
Only after the isolated gates pass, integrate the official runtime behind the existing VpnM `VpnService` and single TUN owner. Do not introduce a competing VPN service or second packet pump. Keep `main` unchanged until the complete acceptance matrix and explicit rollout approval.

## 8. Current acceptance statement

The current evidence supports native build and packaging, exported JNI surface checks, isolated host contract tests, and some physical native lifecycle/real-server probes recorded elsewhere. It does **not** yet establish a complete production-ready Android SoftEther engine.

TUN-06 remains **NOT IMPLEMENTED / NOT RUN**. The next physical evidence required is the exact handset kernel identity plus execution of the isolated real-descriptor probe.
