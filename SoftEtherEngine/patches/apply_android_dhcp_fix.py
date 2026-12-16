#!/usr/bin/env python3
"""Fix two DHCP IPv4 defects in the pinned official SoftEther runtime.

D4a (IPC.c, IPCBuildDhcpRequest): the UDP pseudo header used IPToUINT(dest_ip)
with dest_ip == NULL (zero) for DHCPDISCOVER/DHCPREQUEST broadcasts while the
IPv4 header transmitted 255.255.255.255, so the UDP checksum was computed for
a different destination than the packet on the wire.

D4b (se_jni.c, nativeConnect/nativeCfgDefault): the bridge stored
MaxConnection=1 together with HalfConnection=true. The client hello then asks
for a single half-duplex connection; LH_SET_SESSION clamps the server's
max_connection to ClientOption->MaxConnection (1) whenever the hub refuses QoS,
leaving one C2S-only TCP socket that ConnectionReceive disconnects on the next
pass (num >= MaxConnection with s2c == 0). Half connection requires at least
two sockets (one per direction), so enforce MaxConnection >= 2 when
HalfConnection is enabled.

Applied only to the disposable pinned upstream checkout used by the isolated JNI POC.
"""
from __future__ import annotations
import argparse
import pathlib
import sys


def read_source(path: pathlib.Path) -> tuple[str, bool]:
    """Read text with LF anchors while remembering the file's line endings."""
    crlf = b"\r\n" in path.read_bytes()
    return path.read_text(encoding="utf-8"), crlf


def write_source(path: pathlib.Path, source: str, crlf: bool) -> None:
    if crlf:
        source = source.replace("\n", "\r\n")
    path.write_text(source, encoding="utf-8", newline="")


def once(source: str, old: str, new: str, label: str) -> str:
    count = source.count(old)
    if count != 1:
        raise RuntimeError(f"{label}: expected exactly one anchor, found {count}")
    return source.replace(old, new, 1)


def patch_ipc(source: str) -> str:
    old = """\tph = ZeroMalloc(ph_size);
\tph->SrcIP = IPToUINT(&ipc->ClientIPAddress);
\tph->DstIP = IPToUINT(dest_ip);
\tph->Protocol = IP_PROTO_UDP;"""
    new = """\tph = ZeroMalloc(ph_size);
\tph->SrcIP = IPToUINT(&ipc->ClientIPAddress);
\t// The IPv4 header below sends DHCP broadcasts to 255.255.255.255 when
\t// dest_ip is NULL. The UDP pseudo header must carry the same destination
\t// address, otherwise the checksum describes a packet that is never sent.
\tph->DstIP = (dest_ip != NULL) ? IPToUINT(dest_ip) : Endian32(0xffffffff);
\tph->Protocol = IP_PROTO_UDP;"""
    return once(source, old, new, "DHCP UDP pseudo header destination")


def patch_jni_default(source: str) -> str:
    old = """\tStrCpy(o.HubName, sizeof(o.HubName), "CUPAYAM");
\to.Port = DEF_PORT;
\to.MaxConnection = 1;
\to.UseEncrypt = true;
\to.HalfConnection = true;"""
    new = """\tStrCpy(o.HubName, sizeof(o.HubName), "CUPAYAM");
\to.Port = DEF_PORT;
\t// Half connection splits TX and RX over separate TCP sockets, so the
\t// client option must never ask for fewer than two connections.
\to.MaxConnection = 2;
\to.UseEncrypt = true;
\to.HalfConnection = true;"""
    return once(source, old, new, "default client MaxConnection for half connection")


def patch_jni_connect(source: str) -> str:
    old = """\t\toption = *acc->ClientOption;
\t\tauth = *acc->ClientAuth;

\t\tdhcp = n.dhcp;"""
    new = """\t\toption = *acc->ClientOption;
\t\tauth = *acc->ClientAuth;

\t\t// Half-duplex sessions need one C2S and one S2C TCP socket. The
\t\t// LH_SET_SESSION handler clamps max_connection to this option value,
\t\t// so a stored MaxConnection of 1 leaves a half connection with a
\t\t// single C2S socket that ConnectionReceive disconnects as soon as the
\t\t// hub disables QoS. Enforce the protocol minimum for imported profiles.
\t\tif (option.HalfConnection && option.MaxConnection < 2)
\t\t{
\t\t\toption.MaxConnection = 2;
\t\t}

\t\tdhcp = n.dhcp;"""
    return once(source, old, new, "nativeConnect half-connection MaxConnection floor")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--upstream", required=True, type=pathlib.Path)
    root = parser.parse_args().upstream.resolve()
    ipc = root / "src" / "Cedar" / "IPC.c"
    jni = root / "SoftEtherVPN-Android" / "app" / "src" / "main" / "cpp" / "se_jni.c"
    for path in (ipc, jni):
        if not path.is_file():
            raise RuntimeError(f"required official source not found: {path}")
    ipc_source, ipc_crlf = read_source(ipc)
    jni_source, jni_crlf = read_source(jni)
    ipc_source = patch_ipc(ipc_source)
    jni_source = patch_jni_default(jni_source)
    jni_source = patch_jni_connect(jni_source)
    write_source(ipc, ipc_source, ipc_crlf)
    write_source(jni, jni_source, jni_crlf)
    print("Applied VpnM DHCP broadcast checksum and half-connection MaxConnection fixes.")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
