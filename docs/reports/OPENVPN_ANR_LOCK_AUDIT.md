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

- Android CI run #3572 failed before tests completed because the pre-existing Auto Mode adapter file had four Kotlin constants placed before its import declarations. The import order was corrected in commit 1805b93. The #3572 failure was a compile-order error, not a test assertion against the ANR changes. Current CI is tracked in the latest branch run; no pass is claimed.
- No local Gradle build was performed.
- No APK was installed and no physical-device retest was performed by the assistant.
- Physical acceptance remains pending: repeat server-list search, OpenVPN connect/stop/reconnect, and repeated list refresh while monitoring UI responsiveness and fresh ANR traces.

Tracking issue: https://github.com/morteza-taheri/VpnM/issues/28.

All changes are limited to audit/auto-mode-strict-audit. main is unchanged. Do not mark OpenVPN or Auto Mode accepted until CI and physical-device evidence pass.
