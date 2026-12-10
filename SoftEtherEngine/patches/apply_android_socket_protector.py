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

    # The JNI adapter is VpnM-owned and is copied into the disposable Android
    # sample project only. It is not added to the tracked upstream submodule.
    android_cpp = (args.upstream.resolve() / "SoftEtherVPN-Android" /
                   "app" / "src" / "main" / "cpp")
    android_cmake = args.upstream.resolve() / "SoftEtherVPN-Android" / "CMakeLists.txt"
    if not android_cpp.is_dir() or not android_cmake.is_file():
        raise RuntimeError("official Android JNI/CMake entry point not found")

    shutil.copy2(vpnm_root / "SoftEtherEngine/android/vpnm_socket_protector_jni.c",
                 android_cpp / "vpnm_socket_protector_jni.c")

    cmake_source = android_cmake.read_text(encoding="utf-8")
    cmake_anchor = '''add_library(softether SHARED
  "${CMAKE_CURRENT_SOURCE_DIR}/app/src/main/cpp/se_jni.c"
  "${CMAKE_CURRENT_SOURCE_DIR}/app/src/main/cpp/se_cfg.c")'''
    cmake_patch = '''add_library(softether SHARED
  "${CMAKE_CURRENT_SOURCE_DIR}/app/src/main/cpp/se_jni.c"
  "${CMAKE_CURRENT_SOURCE_DIR}/app/src/main/cpp/se_cfg.c"
  "${CMAKE_CURRENT_SOURCE_DIR}/app/src/main/cpp/vpnm_socket_protector_jni.c")'''
    cmake_source = replace_exactly_once(
        cmake_source, cmake_anchor, cmake_patch, "official JNI CMake source list")
    android_cmake.write_text(cmake_source, encoding="utf-8", newline="")

    network_c = mayaqua / "Network.c"
    source = network_c.read_text(encoding="utf-8")
    include_anchor = '#include "Network.h"'
    include_patch = '''#include "Network.h"

#ifdef UNIX_ANDROID
#include "vpnm_socket_protector.h"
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

    print("Android socket-protection hooks applied:")
    print("- outbound TCP IPv4")
    print("- outbound TCP IPv6")
    print("- ephemeral UDP IPv4")
    print("- ephemeral UDP IPv6")
    print("- NetBIOS reverse-name fallback disabled on Android")
    print("Listeners, raw sockets and IPv6 capability probes unchanged.")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
