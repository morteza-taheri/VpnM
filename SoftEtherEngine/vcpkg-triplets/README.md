# VpnM Android vcpkg triplets

The pinned vcpkg revision used by the official SoftEther Android sample defines its built-in `arm64-android` triplet with `VCPKG_CMAKE_SYSTEM_VERSION 28`. That is unsuitable when the final Android application/native libraries must support API 24: vcpkg would build dependencies such as OpenSSL against API 28, and those archives can reference Bionic symbols unavailable to an API 24 link target.

The project overlay keeps the same triplet name and ABI/linkage settings but sets the system version to 24:

- `arm64-android.cmake`: arm64-v8a, static libraries, API 24.

Use it through:

```sh
VCPKG_OVERLAY_TRIPLETS=/absolute/path/to/SoftEtherEngine/vcpkg-triplets
```

The overlay must be present in the environment before Gradle configures the external native build, so the vcpkg manifest installs every target dependency with the same Android API floor as the application.

This overlay is not a change to Microsoft's pinned vcpkg checkout. Keep it project-owned and version-controlled. Add other ABI triplets only when those ABIs are included in VpnM's supported native build matrix.
