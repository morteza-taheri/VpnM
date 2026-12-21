# Isolated Official SoftEther Android Runtime

This directory contains a standalone Android Library build and its consumer-only acceptance app. It is **not** wired into the production VpnM application.

## Build requirements

- JDK 25
- Android SDK platform 36 and build-tools 36.0.0
- Android NDK `30.0.16248370`
- Android SDK CMake `4.1.2`
- Host CMake and Ninja for `hamcorebuilder`
- Python 3
- Pinned vcpkg checkout from `SoftEtherEngine/UPSTREAM.lock`
- Host OpenSSL, libsodium, zlib, ncurses and readline development packages (Linux host build)

Initialize the pinned upstream source recursively before building:

```bash
git submodule update --init --recursive SoftEtherEngine/upstream
```

Set `VCPKG_ROOT` and `ANDROID_NDK_HOME`, then run from the VpnM repository root:

```bash
./gradlew -p SoftEtherEngine/android/official-runtime-library \
  :official-runtime:assembleRelease \
  :consumer:assembleDebug \
  :consumer:assembleDebugAndroidTest \
  -PsoftetherApiLevel=24 \
  -PsoftetherPocApiLevel=24
```

For the API 29 native compatibility lane, set both properties to `29`.

## What Gradle does

1. Verifies the submodule HEAD matches `SoftEtherEngine/UPSTREAM.lock` and the tracked submodule has no local changes.
2. Copies the official source to `official-runtime/build/prepared-official-softether`; the submodule itself is never patched.
3. Applies the anchor-checked VpnM Android patches, including socket/DNS callback gates, teardown ordering, TUN fd validation, the tested IPC-to-TUN packet-pump adapter, CFG bridge, cancellation, DHCP fixes and bounded diagnostics.
4. Verifies TLS key logging is absent and writes a provenance manifest with upstream commit, patch hashes and patched-source hashes.
5. Builds host `hamcorebuilder` from the prepared source and emits `hamcore.se2` into the AAR's generated asset directory. Its provenance manifest is kept under Gradle reports, not packaged as an app asset.
6. Uses the VpnM-owned CMake entry point and vcpkg/NDK chainload to build the official Cedar/Mayaqua core and `libvpnm_softether_official.so`.
7. Packages native outputs and hamcore into the AAR. Prebuilt `src/main/jniLibs` inputs are explicitly disabled.

Expected outputs:

- `official-runtime/build/outputs/aar/official-runtime-release.aar`
- `consumer/build/outputs/apk/debug/consumer-debug.apk`
- `consumer/build/outputs/apk/androidTest/debug/consumer-debug-androidTest.apk`

The AAR must contain `libvpnm_softether_official.so`, `libcedar.so`, `libmayaqua.so` for `arm64-v8a`, and `assets/hamcore.se2`. The AAR manifest must not declare a `VpnService`; the isolated consumer app owns the test VPN service declaration.

## Important production boundary

The consumer app is a test harness, not the VpnM production service. The existing `SoftEtherVpnService` remains the only production `VpnService` and the only owner of the production TUN descriptor.

The current POC AAR still includes a few app-side `SoftEtherClient` classes only to support its test fixture. These would duplicate classes in the production VpnM app. Before consuming this AAR from the production app, move the test service and those fixture dependencies into the consumer/test-support module and leave only an intentional engine API in the AAR.

No production backend switch, merge to `main`, physical data-plane acceptance, or performance certification is implied by a successful Gradle build.
