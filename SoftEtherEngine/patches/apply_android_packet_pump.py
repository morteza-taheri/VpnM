#!/usr/bin/env python3
"""Inject the production-shared Android IPC-to-TUN packet-pump helper."""
from __future__ import annotations
import argparse
import pathlib
import sys

def once(source: str, old: str, new: str, label: str) -> str:
    n=source.count(old)
    if n != 1:
        raise RuntimeError(f"{label}: expected exactly one anchor, found {n}")
    return source.replace(old,new,1)

def patch(source: str) -> str:
    source=once(source, '#include "VLanAndroid.h"', '#include "VLanAndroid.h"\n#include "VLanAndroidPacketPump.h"', "private helper include")
    adapters='''#ifdef UNIX_ANDROID

static void *VpnmPacketPumpDequeueIPv4(void *context)
{
	VLAN_ANDROID *v = (VLAN_ANDROID *)context;
	return IPCRecvIPv4(v->Ipc);
}

static void *VpnmPacketPumpDequeueIPv6(void *context)
{
	VLAN_ANDROID *v = (VLAN_ANDROID *)context;
	return IPCIPv6Recv(v->Ipc);
}

static size_t VpnmPacketPumpBlockSize(void *context, void *block)
{
	(void)context;
	return ((BLOCK *)block)->Size;
}

static const unsigned char *VpnmPacketPumpBlockData(void *context, void *block)
{
	(void)context;
	return (const unsigned char *)((BLOCK *)block)->Buf;
}

static void VpnmPacketPumpReleaseBlock(void *context, void *block)
{
	(void)context;
	FreeBlock((BLOCK *)block);
}

static long VpnmPacketPumpWriteTun(void *context, int fd, const unsigned char *data, size_t size)
{
	(void)context;
	return (long)write(fd, data, size);
}

static const VpnmPacketPumpOps g_vpnm_packet_pump_ops =
{
	VpnmPacketPumpDequeueIPv4,
	VpnmPacketPumpDequeueIPv6,
	VpnmPacketPumpBlockSize,
	VpnmPacketPumpBlockData,
	VpnmPacketPumpReleaseBlock,
	VpnmPacketPumpWriteTun,
};
'''
    source=once(source, '#ifdef UNIX_ANDROID\n\n\n// Prototypes', adapters + '\n\n// Prototypes', "production adapter functions")
    source=once(source, 'BLOCK *pending = NULL;\t// RX block partially written to the TUN\n\t\tint pending_ofs = 0;', 'VpnmPacketPumpState packet_pump = { NULL, 0 };', "pending state declaration")
    old='''				FreeBlock(pending);

				pending = NULL;
				pending_ofs = 0;'''
    source=once(source,old,'''				VpnmPacketPumpDrain(&packet_pump, &g_vpnm_packet_pump_ops, v, -1, v->Ipv6Enabled);''',"detached pending cleanup")
    old_loop='''			// IPC (hub) -> TUN; a partially written block is kept as the
			// head of the queue and resumed on the next pass
			while (true)
			{
				if (pending == NULL)
				{
					pending = IPCRecvIPv4(v->Ipc);

					if (pending == NULL && v->Ipv6Enabled)
					{
						pending = IPCIPv6Recv(v->Ipc);
					}

					pending_ofs = 0;

					if (pending == NULL)
					{
						break;
					}

					if (pending->Size == 0)
					{
						FreeBlock(pending);
						pending = NULL;
						continue;
					}
				}

				i = write(tun_fd, ((UCHAR *)pending->Buf) + pending_ofs,
					pending->Size - pending_ofs);

				if (i > 0)
				{
					pending_ofs += i;

					if (pending_ofs >= pending->Size)
					{
						FreeBlock(pending);
						pending = NULL;
						pending_ofs = 0;
					}
				}
				else if (i < 0 && (errno == EAGAIN || errno == EWOULDBLOCK))
				{
					// The TUN receive buffer is full; resume on the next pass
					break;
				}
				else if (i < 0 && (errno == EINTR))
				{
					continue;
				}
				else
				{
					// The TUN fd has been closed by the Java side
					break;
				}
			}'''
    source=once(source,old_loop,'''			// Execute the same pending-BLOCK state machine used by the host-native tests.
			(void)VpnmPacketPumpDrain(&packet_pump, &g_vpnm_packet_pump_ops,
				v, tun_fd, v->Ipv6Enabled);''',"production IPC-to-TUN loop")
    source=once(source,'\t\tFreeBlock(pending);','\t\t(void)VpnmPacketPumpDrain(&packet_pump, &g_vpnm_packet_pump_ops, v, -1, v->Ipv6Enabled);',"pump exit cleanup")
    return source

def main() -> int:
    p=argparse.ArgumentParser()
    p.add_argument("--upstream",required=True,type=pathlib.Path)
    p.add_argument("--vpnm-root",required=True,type=pathlib.Path)
    a=p.parse_args()
    cedar=a.upstream.resolve()/"src"/"Cedar"
    src=cedar/"VLanAndroid.c"
    helper=a.vpnm_root.resolve()/"SoftEtherEngine"/"android"/"official-runtime-library"/"consumer"/"src"/"main"/"cpp"/"VLanAndroidPacketPump.h"
    if not src.is_file() or not helper.is_file():
        raise RuntimeError("official VLanAndroid.c or VpnM shared helper is missing")
    (cedar/"VLanAndroidPacketPump.h").write_text(helper.read_text(encoding="utf-8"),encoding="utf-8",newline="")
    src.write_text(patch(src.read_text(encoding="utf-8")),encoding="utf-8",newline="")
    print("Applied production-shared Android packet-pump helper.")
    return 0
if __name__=="__main__":
    try: raise SystemExit(main())
    except Exception as e:
        print(f"ERROR: {e}",file=sys.stderr); raise SystemExit(1)
