#!/usr/bin/env python3
"""Guard the isolated Android VpnService -> native VLan TUN ownership contract."""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SERVICE = ROOT / "SoftEtherEngine/android/kotlin/OfficialSoftEtherTestVpnService.kt"
OWNER = ROOT / "SoftEtherEngine/android/kotlin/OfficialSoftEtherAndroidSessionOwner.kt"

service = SERVICE.read_text(encoding="utf-8")
owner = OWNER.read_text(encoding="utf-8")

start = service[service.index("private fun startTunnel("):service.index("private fun registerPhysicalNetworkCallback()")]
assert start.index("sessionOwner.start()") < start.index("sessionOwner.negotiatedAddresses()")
assert start.index("sessionOwner.negotiatedAddresses()") < start.index("tunOwnership.install(sessionId)")
assert start.index("tunOwnership.install(sessionId)") < start.index("sessionOwner.attachOwnedTunFd()")
assert start.index("sessionOwner.attachOwnedTunFd()") < start.index('serviceStatus = "RUNNING_TLS_VALIDATION_ENABLED"')
assert '"RUNNING_TLS_VALIDATION_ENABLED"' in start
assert "checkServerCert = true" in start
assert "TLS_MODE_INSECURE" not in start
assert "TLS_MODE_INSECURE" not in service
assert ".addAddress(address, prefix)" in start
assert '.addRoute(InetAddress.getByName("0.0.0.0"), 0)' in start
assert '.addRoute(InetAddress.getByName("::"), 0)' in start
assert "EXTRA_USE_IPV4" in start and "EXTRA_USE_IPV6" in start
assert "useIpv4 = useIpv4" in start and "useIpv6 = useIpv6" in start
assert "EXTRA_DNS_IPV6" in start and "isIpv6Literal(dnsIpv6)" in start
assert "builder.establish()" in start

# The service owns the PFD; the native owner may borrow its FD only while the
# ownership coordinator has pinned that exact session descriptor.
assert "tunOwnership.withHandle(sessionId) { descriptor -> attach(descriptor.fd) }" in start
assert 'releaseServiceTun = { releaseTunWithTrace(sessionId, "owner_teardown") }' in start

failure = start[start.index("} catch (failure: Throwable) {"):]
assert failure.index("owner?.stop()") < failure.index('releaseTunWithTrace(sessionId, "service_fallback")'), (
    "failed startup must stop/join native workers before releasing the service-owned TUN"
)

stop = service[service.index("private fun stopTunnel() {"):service.index("private fun unregisterPhysicalNetworkCallback()")]
assert stop.index("current.stop()") < stop.index('releaseTunWithTrace(sessionId, "normal_stop")'), (
    "normal stop must confirm native teardown before closing the borrowed TUN descriptor"
)
assert "if (!stopped)" in stop and "FAILED_RETAINED" in stop
assert 'releaseTunWithTrace(sessionId, "normal_stop")' in stop

# Actual close markers live in one helper so all release paths use identical
# instrumentation. A missing descriptor is logged as SKIP, not as a second close.
release = service[service.index("private fun releaseTunWithTrace("):service.index("private fun unregisterPhysicalNetworkCallback()")]
assert release.index("releaseIfOwnedOrAbsent(sessionId)") < release.index("SERVICE_TUN_CLOSE_SKIP") < release.index("SERVICE_TUN_CLOSE_BEGIN") < release.rindex("releaseIfOwnedOrAbsent(sessionId)") < release.index("SERVICE_TUN_CLOSE_RETURN")
assert "SERVICE_TUN_CLOSE_SKIP" in release
assert "ownershipReleased=$released" in release
assert "SystemClock.elapsedRealtimeNanos()" in release

attach_start = owner.index("fun attachOwnedTunFd(): Boolean")
attach = owner[attach_start:owner.index("/** Negotiated interface addresses", attach_start)]
assert "if (lifecycle.state != OfficialSoftEtherLifecycleState.RUNNING) return false" in attach
assert "withServiceTunFd" in attach
assert "nativeSession.attachTunFd(ownedFd)" in attach

callback = service[service.index("private fun updateSelectedNetwork("):service.index("/** JNI callback:")]
assert callback.index("networkRevision.get() != revision") < callback.index("owner?.onSelectedPhysicalNetworkChanged(next)")
assert callback.index("owner?.onSelectedPhysicalNetworkChanged(next)") < callback.index("setUnderlyingNetworks(")

protect = service[service.index("fun protectAndBindSocket(fd: Int): Boolean {"):]
protect = protect[:protect.index("\n    }") + 6]
assert "synchronized(networkLock)" in protect
assert protect.index("selectedNetwork.get()") < protect.index("network.bindSocket(")

print("PASS: isolated VpnService session/configure/establish/attach ordering, borrowed-FD ownership, fail-safe stop-before-release, timestamped TUN close boundary, underlay callback revision ordering, and socket protect/bind lock are guarded.")
