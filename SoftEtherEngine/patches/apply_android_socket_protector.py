#!/usr/bin/env python3
"""Patch the pinned SoftEther Mayaqua socket creation sites for Android only.

The script is intended for a disposable upstream checkout. It copies the
platform-neutral VpnM callback gate into src/Mayaqua (whose CMakeLists uses
file(GLOB "*.c")), then inserts fail-closed calls immediately after creation of
outbound TCP sockets and ephemeral UDP sockets. Listeners, raw sockets and the
IPv6 capability probe are intentionally untouched.
"""

from __future__ import annotations

import argparse
import pathlib
import shutil
import sys


def replace_exactly_once(text: str, old: str, new: str, label: str) -> str:
    count = text.count(old)
    if count != 1:
        raise RuntimeError(f"{label}: expected exactly one anchor, found {count}")
    return text.replace(old, new, 1)


def replace_once_in_region(text: str, start: str, end: str,
                            old: str, new: str, label: str) -> str:
    start_at = text.find(start)
    if start_at < 0:
        raise RuntimeError(f"{label}: function start not found")
    end_at = text.find(end, start_at + len(start))
    if end_at < 0:
        raise RuntimeError(f"{label}: function end not found")
    region = text[start_at:end_at]
    count = region.count(old)
    if count != 1:
        raise RuntimeError(f"{label}: expected one anchor in target function, found {count}")
    region = region.replace(old, new, 1)
    return text[:start_at] + region + text[end_at:]


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--upstream", required=True, type=pathlib.Path)
    parser.add_argument("--vpnm-root", required=True, type=pathlib.Path)
    args = parser.parse_args()

    mayaqua = args.upstream.resolve() / "src" / "Mayaqua"
    if not (mayaqua / "Network.c").is_file() or not (mayaqua / "Network.h").is_file():
        raise RuntimeError(f"not a SoftEther source checkout: {mayaqua}")

    vpnm_root = args.vpnm_root.resolve()
    shutil.copy2(vpnm_root / "SoftEtherEngine/android/vpnm_socket_protector.h",
                 mayaqua / "vpnm_socket_protector.h")
    shutil.copy2(vpnm_root / "SoftEtherEngine/android/vpnm_socket_protector.c",
                 mayaqua / "vpnm_socket_protector.c")
    shutil.copy2(vpnm_root / "SoftEtherEngine/android/vpnm_dns_resolver.h",
                 mayaqua / "vpnm_dns_resolver.h")
    shutil.copy2(vpnm_root / "SoftEtherEngine/android/vpnm_dns_resolver.c",
                 mayaqua / "vpnm_dns_resolver.c")

    # The JNI adapter is VpnM-owned and is copied into the disposable Android
    # sample project only. It is not added to the tracked upstream submodule.
    android_cpp = (args.upstream.resolve() / "SoftEtherVPN-Android" /
                   "app" / "src" / "main" / "cpp")
    android_cmake = args.upstream.resolve() / "SoftEtherVPN-Android" / "CMakeLists.txt"
    if not android_cpp.is_dir() or not android_cmake.is_file():
        raise RuntimeError("official Android JNI/CMake entry point not found")

    shutil.copy2(vpnm_root / "SoftEtherEngine/android/vpnm_socket_protector_jni.c",
                 android_cpp / "vpnm_socket_protector_jni.c")
    shutil.copy2(vpnm_root / "SoftEtherEngine/android/vpnm_dns_resolver_jni.c",
                 android_cpp / "vpnm_dns_resolver_jni.c")

    cmake_source = android_cmake.read_text(encoding="utf-8")
    cmake_anchor = '''add_library(softether SHARED
  "${CMAKE_CURRENT_SOURCE_DIR}/app/src/main/cpp/se_jni.c"
  "${CMAKE_CURRENT_SOURCE_DIR}/app/src/main/cpp/se_cfg.c")'''
    cmake_patch = '''add_library(softether SHARED
  "${CMAKE_CURRENT_SOURCE_DIR}/app/src/main/cpp/se_jni.c"
  "${CMAKE_CURRENT_SOURCE_DIR}/app/src/main/cpp/se_cfg.c"
  "${CMAKE_CURRENT_SOURCE_DIR}/app/src/main/cpp/vpnm_socket_protector_jni.c"
  "${CMAKE_CURRENT_SOURCE_DIR}/app/src/main/cpp/vpnm_dns_resolver_jni.c")'''
    cmake_source = replace_exactly_once(
        cmake_source, cmake_anchor, cmake_patch, "official JNI CMake source list")
    android_cmake.write_text(cmake_source, encoding="utf-8", newline="")

    network_c = mayaqua / "Network.c"
    source = network_c.read_text(encoding="utf-8")
    include_anchor = '#include "Network.h"'
    include_patch = '''#include "Network.h"

#ifdef UNIX_ANDROID
#include "vpnm_socket_protector.h"
#include "vpnm_dns_resolver.h"
#endif'''
    source = replace_exactly_once(source, include_anchor, include_patch,
                                  "Network.c Android include")

    # IPv4 and IPv6 UDP: only ordinary ephemeral datagram sockets (port == 0).
    udp_anchor = '''if (s == INVALID_SOCKET)
	{
		return NULL;
	}

	Zero(&addr, sizeof(addr));'''
    udp_patch = '''if (s == INVALID_SOCKET)
	{
		return NULL;
	}

#ifdef UNIX_ANDROID
	/* Protect only ephemeral outbound UDP sockets; listeners/raw sockets are excluded. */
	if (port == 0 && VpnMProtectOutboundSocket((int)s) != 0)
	{
		closesocket(s);
		return NULL;
	}
#endif

	Zero(&addr, sizeof(addr));'''
    source = replace_once_in_region(source, "SOCK *NewUDP4(UINT port, IP *ip)", "SOCK *NewUDP6(", udp_anchor, udp_patch, "NewUDP4 hook")

    udp6_anchor = '''if (s == INVALID_SOCKET)
	{
		return NULL;
	}

	Zero(&addr, sizeof(addr));
	addr.sin6_family = AF_INET6;'''
    udp6_patch = '''if (s == INVALID_SOCKET)
	{
		return NULL;
	}

#ifdef UNIX_ANDROID
	/* Protect only ephemeral outbound UDP sockets; listeners/raw sockets are excluded. */
	if (port == 0 && VpnMProtectOutboundSocket((int)s) != 0)
	{
		closesocket(s);
		return NULL;
	}
#endif

	Zero(&addr, sizeof(addr));
	addr.sin6_family = AF_INET6;'''
    source = replace_once_in_region(source, "SOCK *NewUDP6(UINT port, IP *ip)", "// Select function", udp6_anchor, udp6_patch, "NewUDP6 hook")

    # Outbound IPv4 TCP. Hook is before optional local bind and connect.
    tcp4_anchor = '''s = socket(AF_INET, SOCK_STREAM, 0);

	// Top of Bind outgoing connection
	if (s != INVALID_SOCKET) {'''
    tcp4_patch = '''s = socket(AF_INET, SOCK_STREAM, 0);

#ifdef UNIX_ANDROID
	/* Must run before bind/connect so the fd never enters the VPN tunnel. */
	if (s != INVALID_SOCKET && VpnMProtectOutboundSocket((int)s) != 0)
	{
		closesocket(s);
		s = INVALID_SOCKET;
	}
#endif

	// Top of Bind outgoing connection
	if (s != INVALID_SOCKET) {'''
    source = replace_exactly_once(source, tcp4_anchor, tcp4_patch, "IPv4 outbound TCP hook")

    # Outbound IPv6 TCP worker. This is the serial-connect worker's socket,
    # not the IPv6 TCP listener; hook before local bind/connect.
    tcp6_anchor = '''s = socket(AF_INET6, SOCK_STREAM, 0);

		// Top of Bind outgoing connection
		if (s != INVALID_SOCKET){'''
    tcp6_patch = '''s = socket(AF_INET6, SOCK_STREAM, 0);

#ifdef UNIX_ANDROID
		/* Must run before bind/connect so the fd never enters the VPN tunnel. */
		if (s != INVALID_SOCKET && VpnMProtectOutboundSocket((int)s) != 0)
		{
			closesocket(s);
			s = INVALID_SOCKET;
		}
#endif

		// Top of Bind outgoing connection
		if (s != INVALID_SOCKET){'''
    source = replace_exactly_once(source, tcp6_anchor, tcp6_patch, "IPv6 outbound TCP hook")

    # Android is a VPN client here, not a LAN name-service client. Avoid
    # GetHostName() falling through to NetBIOS UDP/137 after PTR lookup fails.
    # The caller then uses its numeric IP/original configured hostname fallback.
    source = replace_once_in_region(
        source,
        "bool GetHostName(char *hostname, UINT size, IP *ip)",
        "#define\tNUM_NBT_QUERYS_SEND",
        "\tif (IsIP4(ip) && GetNetBiosName(hostname, size, ip))\n\t{\n\t\tDnsCacheReverseUpdate(ip, hostname);\n\t\treturn true;\n\t}\n\n\treturn false;\n}",
        "#ifndef UNIX_ANDROID\n\t/* NetBIOS name probing is not part of the Android VPN-client resolver path. */\n\tif (IsIP4(ip) && GetNetBiosName(hostname, size, ip))\n\t{\n\t\tDnsCacheReverseUpdate(ip, hostname);\n\t\treturn true;\n\t}\n#endif\n\n\treturn false;\n}",
        "Android GetHostName NetBIOS fallback exclusion",
    )

    network_c.write_text(source, encoding="utf-8", newline="")

    # Replace Android's libc getaddrinfo path with the VpnM callback gate.
    # No callback means DNS fails closed; there is no process-default fallback.
    dns_c = mayaqua / "DNS.c"
    dns_source = dns_c.read_text(encoding="utf-8")
    dns_include_anchor = '#include "Network.h"'
    dns_include_patch = '''#include "Network.h"

#ifdef UNIX_ANDROID
#include "vpnm_dns_resolver.h"
#endif'''
    dns_source = replace_exactly_once(
        dns_source, dns_include_anchor, dns_include_patch, "DNS.c Android include")

    resolver_start = dns_source.find("void DnsResolver(THREAD *t, void *param)")
    resolver_end = dns_source.find("\nbool DnsResolveReverse(", resolver_start)
    if resolver_start < 0 or resolver_end < 0:
        raise RuntimeError("DnsResolver function boundaries not found")
    resolver_region = dns_source[resolver_start:resolver_end]
    block_start = resolver_region.find("\tstruct addrinfo hints;")
    block_end = resolver_region.find("\n\tReleaseDnsResolver(resolver);", block_start)
    if block_start < 0 or block_end < 0:
        raise RuntimeError("DnsResolver getaddrinfo block anchors not found")

    original_block = resolver_region[block_start:block_end]
    android_block = '''#ifdef UNIX_ANDROID
    VpnMDnsAddress vpnm_addresses[VPNM_DNS_MAX_ADDRESSES];
    unsigned int vpnm_address_count = 0;
    if (VpnMResolveHostName(resolver->Hostname, vpnm_addresses,
                            VPNM_DNS_MAX_ADDRESSES, &vpnm_address_count) == 0)
    {
        for (unsigned int i = 0; i < vpnm_address_count; ++i)
        {
            IP ip;
            if (vpnm_addresses[i].family == AF_INET)
            {
                struct in_addr address4;
                Copy(&address4, vpnm_addresses[i].bytes, sizeof(address4));
                InAddrToIP(&ip, &address4);
                if (IsIP4(&ip))
                {
                    AddHostIPAddressToList(resolver->IPList_v4, &ip);
                }
            }
            else if (vpnm_addresses[i].family == AF_INET6)
            {
                struct in6_addr address6;
                Copy(&address6, vpnm_addresses[i].bytes, sizeof(address6));
                InAddrToIP6(&ip, &address6);
                if (IsIP6(&ip))
                {
                    AddHostIPAddressToList(resolver->IPList_v6, &ip);
                }
            }
        }
        resolver->OK = LIST_NUM(resolver->IPList_v4) > 0 ||
                       LIST_NUM(resolver->IPList_v6) > 0;
    }
#else
''' + original_block + '''
#endif'''
    resolver_region = (resolver_region[:block_start] + android_block +
                       resolver_region[block_end:])
    dns_source = dns_source[:resolver_start] + resolver_region + dns_source[resolver_end:]
    # Reverse PTR metadata is optional for VpnM's client role. Do not call
    # libc getnameinfo() on Android; callers already fall back to numeric IP
    # or the configured hostname when GetHostName() returns false.
    reverse_start = dns_source.find("void DnsResolverReverse(THREAD *t, void *param)")
    reverse_end = dns_source.find("\nbool GetIPEx(", reverse_start)
    if reverse_start < 0 or reverse_end < 0:
        raise RuntimeError("DnsResolverReverse function boundaries not found")
    reverse_region = dns_source[reverse_start:reverse_end]
    reverse_block_start = reverse_region.find("\tstruct sockaddr_in6 in;")
    reverse_block_end = reverse_region.find("\n\tReleaseDnsResolverReverse(resolver);",
                                            reverse_block_start)
    if reverse_block_start < 0 or reverse_block_end < 0:
        raise RuntimeError("DnsResolverReverse getnameinfo block anchors not found")
    original_reverse_block = reverse_region[reverse_block_start:reverse_block_end]
    reverse_region = (
        reverse_region[:reverse_block_start] +
        "#ifndef UNIX_ANDROID\n" + original_reverse_block +
        "\n#endif /* !UNIX_ANDROID: client PTR lookup is intentionally disabled */" +
        reverse_region[reverse_block_end:]
    )
    dns_source = dns_source[:reverse_start] + reverse_region + dns_source[reverse_end:]

    dns_c.write_text(dns_source, encoding="utf-8", newline="")

    # Verify the exact disposable checkout that will be compiled, not merely
    # that the textual replacements above returned without error.
    patched_network = network_c.read_text(encoding="utf-8")
    tcp_hook = "VpnMProtectOutboundSocket((int)s)"
    if patched_network.count(tcp_hook) != 4:
        raise RuntimeError(
            "expected exactly four Android outbound socket hooks "
            "(TCP4/TCP6/ephemeral UDP4/UDP6)"
        )
    if patched_network.count("/* Must run before bind/connect so the fd never enters the VPN tunnel. */") != 2:
        raise RuntimeError("outbound TCP4/TCP6 hook verification failed")
    if patched_network.count("/* Protect only ephemeral outbound UDP sockets; listeners/raw sockets are excluded. */") != 2:
        raise RuntimeError("ephemeral UDP4/UDP6 hook verification failed")
    if '#include "vpnm_socket_protector.h"' not in patched_network:
        raise RuntimeError("Network.c does not include the socket-protector gate")
    if "-DUNIX_ANDROID" not in android_cmake.read_text(encoding="utf-8"):
        raise RuntimeError("official Android CMake target does not define UNIX_ANDROID")

    patched_cmake = android_cmake.read_text(encoding="utf-8")
    for source_name in ("vpnm_socket_protector_jni.c", "vpnm_dns_resolver_jni.c"):
        if source_name not in patched_cmake:
            raise RuntimeError(f"official JNI target is missing {source_name}")

    print("Verified Android socket-protection and DNS hooks in disposable source:")
    print("- exactly one outbound TCP IPv4 hook")
    print("- exactly one outbound TCP IPv6 hook")
    print("- exactly one ephemeral UDP IPv4 hook")
    print("- exactly one ephemeral UDP IPv6 hook")
    print("- UNIX_ANDROID enabled in the Android CMake target")
    print("- socket and DNS JNI adapters included in the JNI target")
    print("Android socket-protection and DNS hooks applied:")
    print("- outbound TCP IPv4")
    print("- outbound TCP IPv6")
    print("- ephemeral UDP IPv4")
    print("- ephemeral UDP IPv6")
    print("- NetBIOS reverse-name fallback disabled on Android")
    print("- Android forward DNS uses VpnM callback gate; libc fallback disabled")
    print("- Android PTR lookup disabled; libc getnameinfo fallback excluded")
    print("Listeners, raw sockets and IPv6 capability probes unchanged.")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
