# OpenVPN lifecycle follow-up after physical execution 3

**Base commit:** a78772a9ae0d25e45264260e1e94e388d80558c0  
**Branch:** audit/openvpn-native-reproducible-build  
**Scope:** OpenVPN service callback identity and lifecycle regression coverage only.

## Findings

### OVPN-LF-01 — OpenVPN 3 no-argument completion callback lacked ownership validation

The no-argument OpenVPNService.openvpnStopped() callback previously posted endVpnService() without checking which runner reported completion. A late callback could therefore be indistinguishable from completion of the current session.

Repository inspection at the base commit established two important facts:

- VpnProfile.doUseOpenVPN3(Context) currently returns false unconditionally (comment: Never use OpenVPN3).
- The recursive Git tree contains no OpenVPNThreadv3 source or other OpenVPN 3 runner implementation. The service retains a reflective optional factory, but it cannot be audited end-to-end from the tracked source tree.

Consequently, OpenVPN 3 is dormant in the tested build. The physical acceptance report exercises the OpenVPN 2 path and does not establish runtime behavior of an OpenVPN 3 implementation.

### Correction on this follow-up branch

The no-argument callback now captures Thread.currentThread() at callback invocation and validates that exact thread against the service-owned mProcessThread on the serialized command handler before teardown. A stale or unowned callback is ignored. A small pure-JVM predicate and regression test cover current, stale, null-callback, and null-owner cases.

**Contract for any future OpenVPN 3 implementation:** it must invoke openvpnStopped() from the same service-owned process runner thread created by OpenVPNService. If its completion notification originates on a separate internal thread, the integration must be changed to pass an explicit session/runner identity instead; it must not bypass the ownership check.

This guard is fail-closed. It avoids allowing an unidentified callback to tear down a replacement, but it is not proof that an absent optional implementation can successfully complete cleanup.

### OVPN-LF-02 — sub-second Disconnect/Start ordering

The physical test passed five quick restart cycles and three cancellation-during-Connecting cycles. However, UI automation introduced a 3–5 second observation delay, so the exact sub-second race was not measured.

The current repository has plain JUnit 4 local tests but no Robolectric dependency. The existing tests do not instantiate OpenVPNService or drive its Android Handler lifecycle. A fabricated unit test that merely simulates two queued strings would not prove service correctness and is deliberately not added.

The next meaningful test should exercise the actual service command handler with controlled start IDs and a controllable fake runner/management boundary, or use Android instrumentation to send the real service intents in sequence. It must assert that a stale notification-disconnect start ID cannot stop a later start and that stale runner completion cannot retire the replacement. This test remains open; physical UI cycles are supporting evidence, not a substitute for it.

## Verification boundaries

- The callback identity predicate is JVM-testable and covered by the added regression test.
- The real Android Handler ordering and stopSelf(startId) behavior are not covered by that pure-JVM test.
- The tested physical build was commit a78772a9...; any follow-up code commit requires a new CI run and should receive a targeted device smoke test before being considered equivalent to the previously accepted APK.
- Always-on remains untested because the physical device was not configured for it.
- VPN Gate endpoint failures in Japan/Germany remain public relay availability/authentication outcomes, not module failures based on the supplied evidence.

## Isolation

This follow-up must remain on audit/openvpn-native-reproducible-build. Do not modify main, SoftEther, SSTP, or Auto Mode. Do not merge.
