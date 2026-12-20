#!/usr/bin/env python3
"""Guard the isolated SoftEther socket probe's Android permission and ordering contract."""
from pathlib import Path
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
manifest_path = ROOT / "SoftEtherEngine/android/official-runtime-library/consumer/src/main/AndroidManifest.xml"
test_path = ROOT / "SoftEtherEngine/android/official-runtime-library/consumer/src/androidTest/java/vn/unlimit/softether/engine/consumer/SoftEtherHeadlessRuntimeTest.kt"
jni_path = ROOT / "SoftEtherEngine/android/vpnm_socket_protector_jni.c"
workflow_path = ROOT / ".github/workflows/softether-official-jni-poc.yml"
socket_patcher_path = ROOT / "SoftEtherEngine/patches/apply_android_socket_protector.py"
service_path = ROOT / "SoftEtherEngine/android/kotlin/OfficialSoftEtherTestVpnService.kt"

android = "{http://schemas.android.com/apk/res/android}"
manifest = ET.parse(manifest_path).getroot()
permissions = {
    node.attrib.get(android + "name")
    for node in manifest.findall("uses-permission")
}
assert "android.permission.INTERNET" in permissions, (
    "consumer POC must request INTERNET so Android permits AF_INET socket creation"
)

test = test_path.read_text(encoding="utf-8")
assert test.count("@Test") == 1, (
    "all native lifecycle cases must run in one ordered test; JUnit method ordering is not a lifecycle guarantee"
)
session_test_start = test.index("fun nativeSessionLoopbackStartStopJoinsWorkers")
session_test = test[session_test_start:]
install_socket = session_test.index("protector.install(service)")
install_dns = session_test.index("dnsResolver.install()")
lifecycle_matrix = session_test.index("runOfflineRuntimeLifecycleMatrix(context)")
init_mayaqua = session_test.index("SeNative.nativeInitMayaqua()")
assert install_socket < lifecycle_matrix < init_mayaqua and install_dns < lifecycle_matrix, (
    "socket and DNS callback gates must precede every lifecycle-matrix and Session Mayaqua/Cedar initialization"
)
assert "context.checkSelfPermission(Manifest.permission.INTERNET)" in test
assert '127.0.0.1:1' in test

jni = jni_path.read_text(encoding="utf-8")
assert "Java_vn_unlimit_softether_engine_OfficialSoftEtherSocketProtector_nativeRunTcpLoopbackProbe" in jni
assert "Java_vn_unlimit_softether_engine_OfficialSoftEtherSocketProtector_nativeRunTcpPairProbe" in jni
tcp_pair_probe = jni[jni.index("Java_vn_unlimit_softether_engine_OfficialSoftEtherSocketProtector_nativeRunTcpPairProbe"):]
assert "NewTcpPair(&left, &right)" in tcp_pair_probe
assert "SendAll(left, outbound, sizeof(outbound), false)" in tcp_pair_probe
assert "RecvAll(right, inbound, sizeof(inbound), false)" in tcp_pair_probe
assert "memcmp(outbound, inbound, sizeof(outbound)) == 0" in tcp_pair_probe
assert "Disconnect(left);" in tcp_pair_probe and "Disconnect(right);" in tcp_pair_probe
assert "ReleaseSock(left);" in tcp_pair_probe and "ReleaseSock(right);" in tcp_pair_probe
assert "Java_vn_unlimit_softether_engine_OfficialSoftEtherSocketProtector_nativeRunTcp6LoopbackProbe" in jni
tcp6_probe = jni[jni.index("Java_vn_unlimit_softether_engine_OfficialSoftEtherSocketProtector_nativeRunTcp6LoopbackProbe"):]
assert "socket(AF_INET6, SOCK_STREAM, IPPROTO_TCP)" in tcp6_probe
assert "VpnMProtectOutboundSocket((int)socket_fd)" in tcp6_probe
assert "Java_vn_unlimit_softether_engine_OfficialSoftEtherSocketProtector_nativeRunUdpLoopbackProbe" in jni
assert "NewUDP4(0, NULL)" in jni and "NewUDP6(0, NULL)" in jni
udp_probe = jni[jni.index("Java_vn_unlimit_softether_engine_OfficialSoftEtherSocketProtector_nativeRunUdpLoopbackProbe"):]
assert "if (sock == NULL)" in udp_probe and "return JNI_FALSE;" in udp_probe
assert "return JNI_TRUE;" in udp_probe
kotlin_protector = (ROOT / "SoftEtherEngine/android/kotlin/OfficialSoftEtherSocketProtector.kt").read_text(encoding="utf-8")
assert "nativeRunTcp6LoopbackProbe()" in kotlin_protector
assert "nativeRunUdpLoopbackProbe(ipv6: Boolean)" in kotlin_protector
assert "runNativeTcpPairProbe()" in test
assert "LIFECYCLE_CASE_6_TCP_PAIR_PASS" in test
assert "runNativeTcp6LoopbackProbe()" in test
assert "runNativeUdpLoopbackProbe(false)" in test and "runNativeUdpLoopbackProbe(true)" in test
patcher = socket_patcher_path.read_text(encoding="utf-8")
# All four production socket-family hooks must fail closed before bind/connect.
assert patcher.count("VpnMProtectOutboundSocket((int)s) != 0") >= 4
assert patcher.count("closesocket(s);") >= 4
assert "s = INVALID_SOCKET;" in patcher
assert "return NULL;" in patcher
assert "NewUDP4 hook" in patcher and "NewUDP6 hook" in patcher
assert "IPv4 outbound TCP hook" in patcher and "IPv6 outbound TCP hook" in patcher

service = service_path.read_text(encoding="utf-8")
protect_method = service[service.index("fun protectAndBindSocket(fd: Int): Boolean {"):]
protect_method = protect_method[:protect_method.index("\n    }") + 6]
assert "synchronized(networkLock)" in protect_method
assert protect_method.index("synchronized(networkLock)") < protect_method.index("selectedNetwork.get()")
assert protect_method.index("selectedNetwork.get()") < protect_method.index("network.bindSocket(")
assert "return@synchronized false" in protect_method

workflow = workflow_path.read_text(encoding="utf-8")
assert "Java_vn_unlimit_softether_engine_OfficialSoftEtherSocketProtector_nativeRunTcpLoopbackProbe" in workflow
assert "Java_vn_unlimit_softether_engine_OfficialSoftEtherSocketProtector_nativeRunTcp6LoopbackProbe" in workflow

print("PASS: INTERNET permission, callback-before-init ordering, TCP4/TCP6 plus fail-closed ephemeral UDP4/UDP6 probe wiring, all four production hooks' fail-closed guards, and JNI exports are guarded.")
