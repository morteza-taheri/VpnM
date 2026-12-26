# VpnM-G `d8cb93f` review and selective integration

- Source repository: `morteza-taheri/VpnM-G`
- Source branch: `main`
- Source commit: `d8cb93f3b75ffcf2fc54d31f650855c7de27e2e9`
- Source title: `refactor(vpn): update application ID and enhance active tunnel tracking`
- Destination repository: `morteza-taheri/VpnM`
- Destination branch: `feature/ui-visual-refresh-test`
- Destination base before integration: `c4b8b5d51191362d3e04be90e9d3d208a15bb8d7`

## Scope

The source commit changes 12 paths: three VPN service implementations, manual connection switching in `DetailActivity`, `AndroidConnectionAdapter`, `GlobalVpnTracker`, notification policy, the developer log palette, app identity/build configuration, an instrumentation test, and two screenshot assets.

This is a selective integration, not a wholesale cherry-pick. The source and destination trees have different histories and the destination contains substantial local changes (including routing, DNS, service lifecycle, native ownership, Auto Mode and packaging work). Replacing complete source files would discard destination-specific behavior.

## Integrated

The following notification-ownership behavior was adapted to the destination architecture:

1. Added `cancelActiveNotifications(Context)` to:
   - `SoftEtherClient/src/main/java/vn/unlimit/softether/SoftEtherVpnService.kt`
   - `sstpClient/src/main/java/kittoku/osc/service/SstpVpnService.kt`
   - `vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVPNService.java`
2. Added `NotificationPolicy.enforceSingleActiveTunnelNotification(Context, activeProtocol)`. It clears the transient Auto Mode notification and cancels stale notifications belonging to the other protocol stacks. It does not stop or disconnect services.
3. Adapted `GlobalVpnTracker.updateState` to invoke that policy only after the tracker has published a confirmed `CONNECTED` state, and only after leaving `stateLock`. This avoids treating a button press or a mere connection attempt as ownership.

Destination commits created for this integration:
- `f92e33bde2c872535f71944775d7f6660e820ef4` — SoftEther notification cleanup
- `34f75957066664c036357bb4c577f2dc15766611` — SSTP notification cleanup
- `7ea7659fc032eda648bd0c6f7ae901aa08561ab1` — OpenVPN notification cleanup
- `719174615abfb351dd2d9a1ce4aff1a75a854786` — shared notification policy
- `67c96a43e169c507121edc4e1e2c8a97d04c9512` — confirmed-owner integration in GlobalVpnTracker

## Deliberately not integrated

| Source path/change | Decision | Reason |
|---|---|---|
| `app/build.gradle`: applicationId changed to `com.aistudio.vpnm.kqzmxp` | Rejected | This would change the Android package identity and prevent a normal in-place update over the existing `vn.unlimit.vpngatepro` installation. |
| Source instrumentation test asserting the new application ID | Not copied | It is coupled to the rejected package rename. Destination keeps an assertion compatible with its package identity. |
| `DetailActivity.kt` manual cross-protocol stop/delay changes | Deferred | The changes touch three service lifecycles and delayed UI callbacks. They need a dedicated review against destination teardown ownership and race handling; no wholesale replacement was made. |
| `AndroidConnectionAdapter.kt` pre-connect notification cancellation calls | Not copied | The destination now performs cleanup from the authoritative confirmed-`CONNECTED` tracker transition. Clearing notifications before connection is confirmed could hide the old foreground notification too early. |
| `DeveloperLogPanel.kt` theme-aware palette | Deferred | This is a separate UI change; source and destination versions differ substantially. It needs a UI-focused patch/review, not file replacement. |
| Two `public/assets/aistudio/*.jpg` screenshots | Not copied | Reference screenshots are not runtime source changes and are not required by the notification fix. |
| Remaining SoftEther/SSTP/OpenVPN service lifecycle changes in the source commit | Deferred | Only the small notification-cancellation entry points were integrated. The broader `onRevoke`, `onDestroy`, foreground-service and reconnect behavior requires independent lifecycle/race tests before adoption. |

## Build identity and release safety

Destination identity remains `vn.unlimit.vpngatepro`. At review time the destination build configuration reports `versionName 2.4.46` and `versionCode 181`. No version bump or installable APK build was performed as part of this source-change integration. Before the next installable build, re-read the current branch value and increment `versionCode` again.

## Validation status

- Source commit and its 12 changed paths were inspected.
- The five destination files listed under **Integrated** were changed on the authorized feature branch only.
- CI for the resulting head is being checked separately; this report does not claim that compilation, unit tests, physical VPN switching, or notification behavior has passed.
- `VpnM-G/main` was not modified.
- `VpnM/main` was not modified.
