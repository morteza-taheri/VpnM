# OpenVPN ANR lock-order audit

Date: 2026-12-21  
Device: Redmi Note 10, Android 13 / arm64  
Package: vn.unlimit.vpngatepro  
Evidence: user-provided ANR trace and Logcat from the server-search freeze.

## Finding

Android recorded an input-dispatch ANR. The supplied trace proves a two-monitor wait cycle: the main thread held the OpenVPNService instance monitor and waited for the class monitor of obfuscated class zg4; OpenVPNManagementThread held zg4 and waited for the OpenVPNService instance monitor. OpenVPNProcessThread and another worker were collateral waiters on zg4.

The R8 mapping for zg4 was not supplied. Its mapping to VpnStatus or TotalTraffic is therefore not asserted as certain.

## Source correlation

Before remediation, VpnStatus invoked external listener code while holding its static class monitor in addByteCountListener, addStateListener, updateStateString, updateByteCount, newLogItem, setConnectedVPNProfile, and notifyProfileVersionChanged.

OpenVPNService.registerDeviceStateReceiver and unregisterDeviceStateReceiver were synchronized instance methods and called into VpnStatus while holding the service monitor. This is a concrete source-level lock-order inversion capable of producing the observed deadlock shape.

TotalTraffic also used static synchronized methods, including calcTraffic, which sent an Android broadcast while holding its class monitor. PropertiesService used a static synchronized preference accessor. Those class monitors were removed from the relevant paths as additional hardening.

## Remediation

Initial source fix: commit 31d6266ddb1b2bd282b1d4426d4016cf6fed9ab6.

Follow-up hardening:
1. VpnStatus uses a private STATUS_LOCK for snapshots and mutable collections. All listener callbacks execute after releasing it.
2. OpenVPNService receiver registration and unregistration retain their instance monitor to serialize lifecycle operations. This is now safe because VpnStatus releases STATUS_LOCK before every external listener callback, eliminating the reverse lock edge. The receiver reference is volatile, and unregister uses the supplied receiver identity.
3. TotalTraffic uses a private TRAFFIC_LOCK for counter mutation; Android broadcast delivery occurs after releasing the lock.
4. PropertiesService uses a private PREFS_LOCK instead of its class monitor.

## Regression protection

app/src/test/java/vn/unlimit/vpngate/OpenVpnListenerLockingContractTest.kt checks that VpnStatus callbacks are outside STATUS_LOCK, static synchronized declarations do not return, TotalTraffic broadcast delivery is outside its counter lock, and receiver lifecycle methods retain serialization without a reverse VpnStatus callback lock edge.

## Validation and remaining work

- Android CI run #3572 exposed an import-order compile error in the pre-existing Auto Mode adapter; corrected in commit 1805b93.
- Android CI run #3583 compiled production sources but failed compiling the new Kotlin contract test because its function declaration omitted `()`. Corrected in commit bd15ea2.
- Android CI run #3584 then reported three failures in source-contract tests that still expected pre-attempt-aware Auto Mode/SSTP call signatures. Those expectations were updated to the current signatures without removing assertions.
- Android CI run #3588 passed on exact head `b6353758e000242e08203d17ee8ef847d5d75dc6`: `:app:testProDebugUnitTest`, routingCore, SoftEtherClient and SSTP unit tests, app instrumentation-test compilation, SoftEther instrumentation-test compilation, Debug APK assembly, and signed Release APK assembly all succeeded.
- CI #3588 uploaded `vpnm-pro-arm64-android8-release-apk` (artifact ID 17415055347), `vpnm-pro-arm64-android8-debug-apk` (17414321587), and `unit-test-reports` (17414082119). The Release artifact ZIP SHA-256 is `9de9ecf3192bb999f8dc728850dc8f1c5adc4bbe32da198b31497cf7bfe7e39e` (this is the artifact ZIP digest, not the APK file digest).
- Important boundary: instrumentation tests were compiled, not executed on a physical Android device in CI. No device retest was performed by the assistant.
- Review remains open for ordering of the initial `ByteCountListener` callback versus a concurrent byte-count update; do not claim callback ordering is proven by the current source-contract test.
- Physical acceptance remains pending: repeat server-list search, OpenVPN connect/stop/reconnect, and repeated list refresh while monitoring UI responsiveness and fresh ANR traces.

Tracking issue: https://github.com/morteza-taheri/VpnM/issues/28.

All changes are limited to audit/auto-mode-strict-audit. main is unchanged. Do not mark OpenVPN or Auto Mode accepted until CI and physical-device evidence pass.
