# APK Packaging Regression: resources.arsc (Android 11+)

## Incident

On the Xiaomi Redmi Note 11 test device (Android 13 / API 33), installing the compact
ARM64 Release APK produced PackageInstaller error `-124`:

```
Targeting R+ (version 30 and above) requires the resources.arsc of installed APKs
to be stored uncompressed and aligned on a 4-byte boundary
```

The device ABI was verified as `arm64-v8a` with `zygote64_32`; this was not an
ABI compatibility failure.

## Root cause

The compact-APK Python recompression step rewrote every ZIP entry using
`ZIP_DEFLATED`, including `resources.arsc`. Re-signing the resulting APK did not
make that ZIP layout valid for Android 11 and newer.

## Required packaging contract

1. Keep `resources.arsc` uncompressed (`ZIP_STORED`).
2. Run `zipalign -f -v 4` after recompression and before signing.
3. Sign only the aligned APK.
4. Verify the signature and run `zipalign -c -v 4` on the final signed APK.
5. Inspect the final signed APK and fail CI unless `resources.arsc` is stored
   and its local-file data offset is divisible by four.
6. Keep the compact APK size limit at 16 MiB and retain the ARM64 native-library
   checks.

## Regression protection

The compact Release workflow contains a Python validation immediately after
final `zipalign -c -v 4`. It checks the compression method and calculates the
actual local ZIP data offset for `resources.arsc`; either violation fails CI
before artifact upload.

The device-level acceptance check remains:

```cmd
adb install -r VpnM-<version>-code<code>-arm64-compact.apk
```

A successful CI ZIP-layout check is necessary but does not replace installation
on the physical Android 13 test phone.

## History

- Fix: `de396e5e521dcd9486e6f28b1e721da8dcb8474d`
- Automated guard: `731b11e7de7a1f1659d43b0d68a3c2d638635e0a`
- Scope: `feature/ui-visual-refresh-test` only. Main branches remain untouched.
