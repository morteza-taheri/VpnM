#!/usr/bin/env python3
"""Add Logcat diagnostics for the official DHCP IPv4 and TCP session path.

These logs are deliberately limited to addressing, ports, checksums, message
types, transaction ids, connection counts and option flags. No credential,
password hash or packet payload is ever logged.

Applied only to the disposable pinned upstream checkout used by the isolated JNI POC.
"""
from __future__ import annotations
import argparse
import pathlib
import sys

DHCP_MACRO = """#ifdef UNIX_ANDROID
#include <android/log.h>
#define VPNM_DHCP_LOG(fmt, ...) __android_log_print(ANDROID_LOG_INFO, "VpnMSoftEtherDHCP", fmt, ##__VA_ARGS__)
#else
#define VPNM_DHCP_LOG(...) ((void)0)
#endif
"""

SESSION_MACRO = """#if defined(UNIX_ANDROID) || defined(__ANDROID__)
#include <android/log.h>
#define VPNM_SESSION_LOG(fmt, ...) __android_log_print(ANDROID_LOG_INFO, "VpnMSoftEtherSession", fmt, ##__VA_ARGS__)
#else
#define VPNM_SESSION_LOG(...) ((void)0)
#endif
"""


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
    source = once(source, '#include "Mayaqua/Tick64.h"',
                  '#include "Mayaqua/Tick64.h"\n\n' + DHCP_MACRO, "IPC.c log include")

    source = once(
        source,
        """\tUINT discoverTimeout = ipc->DhcpDiscoverTimeoutMs > 0 ? ipc->DhcpDiscoverTimeoutMs : DEFAULT_DHCP_DISCOVER_TIMEOUT;
\td = IPCSendDhcpRequest(ipc, NULL, tran_id, &req, DHCP_OFFER, discoverTimeout, discon_poll_tube);
\tif (d == NULL)
\t{
\t\treturn false;
\t}""",
        """\tUINT discoverTimeout = ipc->DhcpDiscoverTimeoutMs > 0 ? ipc->DhcpDiscoverTimeoutMs : DEFAULT_DHCP_DISCOVER_TIMEOUT;
\tVPNM_DHCP_LOG("DHCP_ALLOCATE_BEGIN xid=0x%08x discover_timeout_ms=%u hostname=%s",
\t\ttran_id, discoverTimeout, ipc->ClientHostname);
\td = IPCSendDhcpRequest(ipc, NULL, tran_id, &req, DHCP_OFFER, discoverTimeout, discon_poll_tube);
\tif (d == NULL)
\t{
\t\tVPNM_DHCP_LOG("DHCP_ALLOCATE_NO_OFFER xid=0x%08x", tran_id);
\t\treturn false;
\t}""",
        "DHCP allocate begin",
    )

    source = once(
        source,
        """\tif (ok == false)
\t{
\t\tFreeDHCPv4Data(d);
\t\treturn false;
\t}

\t// Send a DHCP Request""",
        """\tif (ok == false)
\t{
\t\tVPNM_DHCP_LOG("DHCP_ALLOCATE_OFFER_INVALID xid=0x%08x client=0x%08x server=0x%08x mask=0x%08x",
\t\t\ttran_id, d->ParsedOptionList->ClientAddress, d->ParsedOptionList->ServerAddress,
\t\t\td->ParsedOptionList->SubnetMask);
\t\tFreeDHCPv4Data(d);
\t\treturn false;
\t}
\tVPNM_DHCP_LOG("DHCP_ALLOCATE_OFFER_OK xid=0x%08x client=0x%08x server=0x%08x mask=0x%08x lease=%u",
\t\ttran_id, d->ParsedOptionList->ClientAddress, d->ParsedOptionList->ServerAddress,
\t\td->ParsedOptionList->SubnetMask, d->ParsedOptionList->LeaseTime);

\t// Send a DHCP Request""",
        "DHCP allocate offer validation",
    )

    source = once(
        source,
        """\treq.ServerAddress = d->ParsedOptionList->ServerAddress;
\treq.RequestedIp = d->ParsedOptionList->ClientAddress;
\tIPCDhcpSetConditionalUserClass(ipc, &req);

\td2 = IPCSendDhcpRequest(ipc, NULL, tran_id, &req, DHCP_ACK, IPC_DHCP_TIMEOUT, discon_poll_tube);""",
        """\treq.ServerAddress = d->ParsedOptionList->ServerAddress;
\treq.RequestedIp = d->ParsedOptionList->ClientAddress;
\tIPCDhcpSetConditionalUserClass(ipc, &req);
\t{
\t\tchar vpnm_requested_ip[64], vpnm_server_id[64];
\t\tvpnm_requested_ip[0] = 0;
\t\tvpnm_server_id[0] = 0;
\t\tIPToStr32(vpnm_requested_ip, sizeof(vpnm_requested_ip), req.RequestedIp);
\t\tIPToStr32(vpnm_server_id, sizeof(vpnm_server_id), req.ServerAddress);
\t\tVPNM_DHCP_LOG("DHCP_ALLOCATE_REQUEST xid=0x%08x requested_ip=%s server_id=%s",
\t\t\ttran_id, vpnm_requested_ip, vpnm_server_id);
\t}

\td2 = IPCSendDhcpRequest(ipc, NULL, tran_id, &req, DHCP_ACK, IPC_DHCP_TIMEOUT, discon_poll_tube);""",
        "DHCP allocation request details",
    )

    source = once(
        source,
        """\td2 = IPCSendDhcpRequest(ipc, NULL, tran_id, &req, DHCP_ACK, IPC_DHCP_TIMEOUT, discon_poll_tube);
\tif (d2 == NULL)
\t{
\t\tFreeDHCPv4Data(d);
\t\treturn false;
\t}""",
        """\td2 = IPCSendDhcpRequest(ipc, NULL, tran_id, &req, DHCP_ACK, IPC_DHCP_TIMEOUT, discon_poll_tube);
\tif (d2 == NULL)
\t{
\t\tVPNM_DHCP_LOG("DHCP_ALLOCATE_NO_ACK xid=0x%08x", tran_id);
\t\tFreeDHCPv4Data(d);
\t\treturn false;
\t}""",
        "DHCP allocate request result",
    )

    source = once(
        source,
        """\tif (ok == false)
\t{
\t\tFreeDHCPv4Data(d);
\t\tFreeDHCPv4Data(d2);
\t\treturn false;
\t}

\tCopy(opt, d2->ParsedOptionList, sizeof(DHCP_OPTION_LIST));""",
        """\tif (ok == false)
\t{
\t\tVPNM_DHCP_LOG("DHCP_ALLOCATE_ACK_INVALID xid=0x%08x client=0x%08x server=0x%08x mask=0x%08x",
\t\t\ttran_id, d2->ParsedOptionList->ClientAddress, d2->ParsedOptionList->ServerAddress,
\t\t\td2->ParsedOptionList->SubnetMask);
\t\tFreeDHCPv4Data(d);
\t\tFreeDHCPv4Data(d2);
\t\treturn false;
\t}
\tVPNM_DHCP_LOG("DHCP_ALLOCATE_ACK_OK xid=0x%08x client=0x%08x server=0x%08x mask=0x%08x gateway=0x%08x dns1=0x%08x dns2=0x%08x lease=%u",
\t\ttran_id, d2->ParsedOptionList->ClientAddress, d2->ParsedOptionList->ServerAddress,
\t\td2->ParsedOptionList->SubnetMask, d2->ParsedOptionList->Gateway,
\t\td2->ParsedOptionList->DnsServer, d2->ParsedOptionList->DnsServer2,
\t\td2->ParsedOptionList->LeaseTime);

\tCopy(opt, d2->ParsedOptionList, sizeof(DHCP_OPTION_LIST));""",
        "DHCP allocate ack validation",
    )

    source = once(
        source,
        """\t// Retransmission interval
\tresend_interval = MIN(IPC_DHCP_MAX_RESEND_INTERVAL, MAX(1, (timeout / 3) - 100));""",
        """\t{
\t\tchar vpnm_dhcp_dest[64];

\t\tvpnm_dhcp_dest[0] = 0;
\t\tif (dest_ip != NULL)
\t\t{
\t\t\tIPToStr(vpnm_dhcp_dest, sizeof(vpnm_dhcp_dest), dest_ip);
\t\t}
\t\telse
\t\t{
\t\t\tStrCpy(vpnm_dhcp_dest, sizeof(vpnm_dhcp_dest), "broadcast");
\t\t}
\t\tVPNM_DHCP_LOG("DHCP_TX_BEGIN opcode=%u xid=0x%08x dest=%s expect=%u timeout_ms=%u",
\t\t\topt->Opcode, tran_id, vpnm_dhcp_dest, expecting_code, timeout);
\t}

\t// Retransmission interval
\tresend_interval = MIN(IPC_DHCP_MAX_RESEND_INTERVAL, MAX(1, (timeout / 3) - 100));""",
        "DHCP request begin",
    )

    source = once(
        source,
        """\t\tif ((expecting_code != 0) && (now >= giveup_time))
\t\t{
\t\t\tipc->DHCPv4Awaiter.IsAwaiting = false;""",
        """\t\tif ((expecting_code != 0) && (now >= giveup_time))
\t\t{
\t\t\tVPNM_DHCP_LOG("DHCP_TX_TIMEOUT opcode=%u xid=0x%08x expect=%u timeout_ms=%u",
\t\t\t\topt->Opcode, tran_id, expecting_code, timeout);
\t\t\tipc->DHCPv4Awaiter.IsAwaiting = false;""",
        "DHCP request timeout",
    )

    source = once(
        source,
        """\t\t\tIPCSendIPv4(ipc, dhcp_packet->Buf, dhcp_packet->Size);

\t\t\tFreeBuf(dhcp_packet);""",
        """\t\t\tIPCSendIPv4(ipc, dhcp_packet->Buf, dhcp_packet->Size);
\t\t\tVPNM_DHCP_LOG("DHCP_TX_SEND opcode=%u xid=0x%08x size=%u",
\t\t\t\topt->Opcode, tran_id, dhcp_packet->Size);

\t\t\tFreeBuf(dhcp_packet);""",
        "DHCP request send",
    )

    source = once(
        source,
        """\t\t\tDHCPV4_DATA *dhcp = ipc->DHCPv4Awaiter.DhcpData;
\t\t\tipc->DHCPv4Awaiter.IsAwaiting = false;
\t\t\tipc->DHCPv4Awaiter.DhcpData = NULL;
\t\t\treturn dhcp;""",
        """\t\t\tDHCPV4_DATA *dhcp = ipc->DHCPv4Awaiter.DhcpData;
\t\t\tVPNM_DHCP_LOG("DHCP_RX_MATCH xid=0x%08x expect=%u opcode=%u client=0x%08x server=0x%08x mask=0x%08x",
\t\t\t\ttran_id, expecting_code, dhcp->OpCode,
\t\t\t\tdhcp->ParsedOptionList->ClientAddress, dhcp->ParsedOptionList->ServerAddress,
\t\t\t\tdhcp->ParsedOptionList->SubnetMask);
\t\t\tipc->DHCPv4Awaiter.IsAwaiting = false;
\t\t\tipc->DHCPv4Awaiter.DhcpData = NULL;
\t\t\treturn dhcp;""",
        "DHCP request matched response",
    )

    source = once(
        source,
        """\t\t{
\t\t\t// Session is disconnected
\t\t\tipc->DHCPv4Awaiter.IsAwaiting = false;""",
        """\t\t{
\t\t\t// Session is disconnected
\t\t\tVPNM_DHCP_LOG("DHCP_TX_DISCONNECTED opcode=%u xid=0x%08x", opt->Opcode, tran_id);
\t\t\tipc->DHCPv4Awaiter.IsAwaiting = false;""",
        "DHCP request disconnected",
    )

    source = once(
        source,
        """\tWriteBuf(ret, &ip, sizeof(IPV4_HEADER));
\tWriteBuf(ret, udp, udp_size);

\tFreeBuf(b);
\tFree(ph);""",
        """\tWriteBuf(ret, &ip, sizeof(IPV4_HEADER));
\tWriteBuf(ret, udp, udp_size);

\t{
\t\tchar vpnm_dhcp_src[64], vpnm_dhcp_dst[64];

\t\tvpnm_dhcp_src[0] = 0;
\t\tvpnm_dhcp_dst[0] = 0;
\t\tIPToStr(vpnm_dhcp_src, sizeof(vpnm_dhcp_src), &ipc->ClientIPAddress);
\t\tif (dest_ip != NULL)
\t\t{
\t\t\tIPToStr(vpnm_dhcp_dst, sizeof(vpnm_dhcp_dst), dest_ip);
\t\t}
\t\telse
\t\t{
\t\t\tStrCpy(vpnm_dhcp_dst, sizeof(vpnm_dhcp_dst), "255.255.255.255");
\t\t}
\t\tVPNM_DHCP_LOG("DHCP_BUILD opcode=%u xid=0x%08x src=%s dst=%s size=%u ip_len=%u udp_len=%u udp_cksum=0x%04x flags=0x%04x ciaddr=0x%08x yiaddr=0x%08x siaddr=0x%08x",
\t\t\topt->Opcode, tran_id, vpnm_dhcp_src, vpnm_dhcp_dst, ret->Size,
\t\t\t(UINT)sizeof(IPV4_HEADER) + udp_size, udp_size, (UINT)Endian16(udp->Checksum),
\t\t\t(UINT)Endian16(dhcp.Flags), dhcp.ClientIP, dhcp.YourIP, dhcp.ServerIP);
\t}

\tFreeBuf(b);
\tFree(ph);""",
        "DHCP packet build log",
    )

    source = once(
        source,
        """\t\t\t\t\t\t\tif (ok)
\t\t\t\t\t\t\t{
\t\t\t\t\t\t\t\t// Parse DHCP packets
\t\t\t\t\t\t\t\tbool packetConsumed = false;
\t\t\t\t\t\t\t\tif (ipc->DHCPv4Awaiter.IsAwaiting)""",
        """\t\t\t\t\t\t\tif (ok)
\t\t\t\t\t\t\t{
\t\t\t\t\t\t\t\t// Parse DHCP packets
\t\t\t\t\t\t\t\tbool packetConsumed = false;
\t\t\t\t\t\t\t\tif (size >= 28 && data[9] == IP_PROTO_UDP)
\t\t\t\t\t\t\t\t{
\t\t\t\t\t\t\t\t\tUINT vpnm_ihl = (UINT)(data[0] & 0x0f) * 4;

\t\t\t\t\t\t\t\t\tif (vpnm_ihl >= 20 && size >= vpnm_ihl + 4)
\t\t\t\t\t\t\t\t\t{
\t\t\t\t\t\t\t\t\t\tUINT vpnm_sport = ((UINT)data[vpnm_ihl] << 8) | (UINT)data[vpnm_ihl + 1];
\t\t\t\t\t\t\t\t\t\tUINT vpnm_dport = ((UINT)data[vpnm_ihl + 2] << 8) | (UINT)data[vpnm_ihl + 3];

\t\t\t\t\t\t\t\t\t\tif (vpnm_sport == 67 || vpnm_dport == 67 || vpnm_sport == 68 || vpnm_dport == 68)
\t\t\t\t\t\t\t\t\t\t{
\t\t\t\t\t\t\t\t\t\t\tchar vpnm_dhcp_src[64], vpnm_dhcp_dst[64];

\t\t\t\t\t\t\t\t\t\t\tvpnm_dhcp_src[0] = 0;
\t\t\t\t\t\t\t\t\t\t\tvpnm_dhcp_dst[0] = 0;
\t\t\t\t\t\t\t\t\t\t\tIPToStr(vpnm_dhcp_src, sizeof(vpnm_dhcp_src), &ip_src);
\t\t\t\t\t\t\t\t\t\t\tIPToStr(vpnm_dhcp_dst, sizeof(vpnm_dhcp_dst), &ip_dst);
\t\t\t\t\t\t\t\t\t\t\tVPNM_DHCP_LOG("DHCP_RX_L2 src=%s dst=%s sport=%u dport=%u size=%u awaiting=%u expect_xid=0x%08x expect_op=%u",
\t\t\t\t\t\t\t\t\t\t\t\tvpnm_dhcp_src, vpnm_dhcp_dst, vpnm_sport, vpnm_dport, size,
\t\t\t\t\t\t\t\t\t\t\t\tipc->DHCPv4Awaiter.IsAwaiting ? 1 : 0,
\t\t\t\t\t\t\t\t\t\t\t\tipc->DHCPv4Awaiter.TransCode, ipc->DHCPv4Awaiter.OpCode);
\t\t\t\t\t\t\t\t\t\t}
\t\t\t\t\t\t\t\t\t}
\t\t\t\t\t\t\t\t}
\t\t\t\t\t\t\t\tif (ipc->DHCPv4Awaiter.IsAwaiting)""",
        "DHCP receive L2 log",
    )

    source = once(
        source,
        """\t\t\t\t\t\t\t\t\t\telse
\t\t\t\t\t\t\t\t\t\t{
\t\t\t\t\t\t\t\t\t\t\tFreeDHCPv4Data(dhcp);
\t\t\t\t\t\t\t\t\t\t}
\t\t\t\t\t\t\t\t\t}

\t\t\t\t\t\t\t\t\tFreePacketWithData(pkt);""",
        """\t\t\t\t\t\t\t\t\t\telse
\t\t\t\t\t\t\t\t\t\t{
\t\t\t\t\t\t\t\t\t\t\tif (dhcp->OpCode == 6 &&
\t\t\t\t\t\t\t\t\t\t\t    Endian32(dhcp->Header->TransactionId) == ipc->DHCPv4Awaiter.TransCode &&
\t\t\t\t\t\t\t\t\t\t\t    ipc->DHCPv4Awaiter.OpCode == 5)
\t\t\t\t\t\t\t\t\t\t\t{
\t\t\t\t\t\t\t\t\t\t\t\tVPNM_DHCP_LOG("DHCP_RX_NAK xid=0x%08x server_id=0x%08x yiaddr=0x%08x",
\t\t\t\t\t\t\t\t\t\t\t\t\tEndian32(dhcp->Header->TransactionId),
\t\t\t\t\t\t\t\t\t\t\t\t\tdhcp->ParsedOptionList->ServerAddress,
\t\t\t\t\t\t\t\t\t\t\t\t\tdhcp->ParsedOptionList->ClientAddress);
\t\t\t\t\t\t\t\t\t\t\t}
\t\t\t\t\t\t\t\t\t\t\tVPNM_DHCP_LOG("DHCP_RX_MISMATCH xid=0x%08x opcode=%u expect_xid=0x%08x expect_op=%u",
\t\t\t\t\t\t\t\t\t\t\t\tEndian32(dhcp->Header->TransactionId), dhcp->OpCode,
\t\t\t\t\t\t\t\t\t\t\t\tipc->DHCPv4Awaiter.TransCode, ipc->DHCPv4Awaiter.OpCode);
\t\t\t\t\t\t\t\t\t\t\tFreeDHCPv4Data(dhcp);
\t\t\t\t\t\t\t\t\t\t}
\t\t\t\t\t\t\t\t\t}
\t\t\t\t\t\t\t\t\telse
\t\t\t\t\t\t\t\t\t{
\t\t\t\t\t\t\t\t\t\tVPNM_DHCP_LOG("DHCP_RX_PARSE_FAIL size=%u expect_xid=0x%08x expect_op=%u",
\t\t\t\t\t\t\t\t\t\t\tsize, ipc->DHCPv4Awaiter.TransCode, ipc->DHCPv4Awaiter.OpCode);
\t\t\t\t\t\t\t\t\t}

\t\t\t\t\t\t\t\t\tFreePacketWithData(pkt);""",
        "DHCP receive mismatch log",
    )

    source = once(
        source,
        """\t\t\t\t\t\t\telse
\t\t\t\t\t\t\t{
\t\t\t\t\t\t\t\t// This packet is discarded because it is irrelevant for me
\t\t\t\t\t\t\t\tFree(data);
\t\t\t\t\t\t\t}""",
        """\t\t\t\t\t\t\telse
\t\t\t\t\t\t\t{
\t\t\t\t\t\t\t\t// This packet is discarded because it is irrelevant for me
\t\t\t\t\t\t\t\tif (size >= 28 && data[9] == IP_PROTO_UDP)
\t\t\t\t\t\t\t\t{
\t\t\t\t\t\t\t\t\tUINT vpnm_ihl = (UINT)(data[0] & 0x0f) * 4;

\t\t\t\t\t\t\t\t\tif (vpnm_ihl >= 20 && size >= vpnm_ihl + 4)
\t\t\t\t\t\t\t\t\t{
\t\t\t\t\t\t\t\t\t\tUINT vpnm_sport = ((UINT)data[vpnm_ihl] << 8) | (UINT)data[vpnm_ihl + 1];
\t\t\t\t\t\t\t\t\t\tUINT vpnm_dport = ((UINT)data[vpnm_ihl + 2] << 8) | (UINT)data[vpnm_ihl + 3];

\t\t\t\t\t\t\t\t\t\tif (vpnm_sport == 67 || vpnm_dport == 67 || vpnm_sport == 68 || vpnm_dport == 68)
\t\t\t\t\t\t\t\t\t\t{
\t\t\t\t\t\t\t\t\t\t\tchar vpnm_dhcp_src[64], vpnm_dhcp_dst[64];

\t\t\t\t\t\t\t\t\t\t\tvpnm_dhcp_src[0] = 0;
\t\t\t\t\t\t\t\t\t\t\tvpnm_dhcp_dst[0] = 0;
\t\t\t\t\t\t\t\t\t\t\tIPToStr(vpnm_dhcp_src, sizeof(vpnm_dhcp_src), &ip_src);
\t\t\t\t\t\t\t\t\t\t\tIPToStr(vpnm_dhcp_dst, sizeof(vpnm_dhcp_dst), &ip_dst);
\t\t\t\t\t\t\t\t\t\t\tVPNM_DHCP_LOG("DHCP_RX_DROP_DST src=%s dst=%s client=0x%08x broadcast=0x%08x",
\t\t\t\t\t\t\t\t\t\t\t\tvpnm_dhcp_src, vpnm_dhcp_dst,
\t\t\t\t\t\t\t\t\t\t\t\tIPToUINT(&ipc->ClientIPAddress), IPToUINT(&ipc->BroadcastAddress));
\t\t\t\t\t\t\t\t\t\t}
\t\t\t\t\t\t\t\t\t}
\t\t\t\t\t\t\t\t}
\t\t\t\t\t\t\t\tFree(data);
\t\t\t\t\t\t\t}""",
        "DHCP receive drop log",
    )

    source = once(
        source,
        """\t// Extract the IP address portion
\tUINTToIP(&ip_src, *((UINT *)(((UCHAR *)data) + 12)));
\tUINTToIP(&ip_dst, *((UINT *)(((UCHAR *)data) + 16)));

\t// Filter the source IP address""",
        """\t// Extract the IP address portion
\tUINTToIP(&ip_src, *((UINT *)(((UCHAR *)data) + 12)));
\tUINTToIP(&ip_dst, *((UINT *)(((UCHAR *)data) + 16)));

\tif (size >= 28 && ((UCHAR *)data)[9] == IP_PROTO_UDP)
\t{
\t\tUINT vpnm_ihl = (UINT)(((UCHAR *)data)[0] & 0x0f) * 4;

\t\tif (vpnm_ihl >= 20 && size >= vpnm_ihl + 4)
\t\t{
\t\t\tUINT vpnm_sport = ((UINT)((UCHAR *)data)[vpnm_ihl] << 8) | (UINT)((UCHAR *)data)[vpnm_ihl + 1];
\t\t\tUINT vpnm_dport = ((UINT)((UCHAR *)data)[vpnm_ihl + 2] << 8) | (UINT)((UCHAR *)data)[vpnm_ihl + 3];

\t\t\tif (vpnm_sport == 68 || vpnm_dport == 67)
\t\t\t{
\t\t\t\tchar vpnm_dhcp_src[64], vpnm_dhcp_dst[64];

\t\t\t\tvpnm_dhcp_src[0] = 0;
\t\t\t\tvpnm_dhcp_dst[0] = 0;
\t\t\t\tIPToStr(vpnm_dhcp_src, sizeof(vpnm_dhcp_src), &ip_src);
\t\t\t\tIPToStr(vpnm_dhcp_dst, sizeof(vpnm_dhcp_dst), &ip_dst);
\t\t\t\tVPNM_DHCP_LOG("DHCP_IP_TX src=%s dst=%s size=%u client_zero=%u",
\t\t\t\t\tvpnm_dhcp_src, vpnm_dhcp_dst, size, IsZeroIP(&ipc->ClientIPAddress) ? 1 : 0);
\t\t\t}
\t\t}
\t}

\t// Filter the source IP address""",
        "DHCP IPv4 send log",
    )
    return source


def patch_vlandroid(source: str) -> str:
    source = once(source, '#include "VLanAndroid.h"',
                  '#include "VLanAndroid.h"\n\n' + DHCP_MACRO, "VLanAndroid.c log include")
    source = once(
        source,
        """\t\t\telse
\t\t\t{
\t\t\t\tret = IPCDhcpAllocateIP(v->Ipc, opt, v->DhcpHaltTube);
\t\t\t}""",
        """\t\t\telse
\t\t\t{
\t\t\t\tchar vpnm_mac[32];

\t\t\t\tvpnm_mac[0] = 0;
\t\t\t\tMacToStr(vpnm_mac, sizeof(vpnm_mac), v->MacAddress);
\t\t\t\tVPNM_DHCP_LOG("DHCP_START mac=%s discover_timeout_ms=%u",
\t\t\t\t\tvpnm_mac, v->Ipc->DhcpDiscoverTimeoutMs);
\t\t\t\tret = IPCDhcpAllocateIP(v->Ipc, opt, v->DhcpHaltTube);
\t\t\t\tVPNM_DHCP_LOG("DHCP_DONE ok=%u", ret ? 1 : 0);
\t\t\t}""",
        "VLanAndroid DHCP start/result log",
    )
    source = once(
        source,
        """\t\t\t\tv->DhcpLeaseSec = opt->LeaseTime;
\t\t\t\tUINTToIP(&v->DhcpServer, opt->ServerAddress);

\t\t\t\t// No server address means there is nothing to unicast a renewal to""",
        """\t\t\t\tv->DhcpLeaseSec = opt->LeaseTime;
\t\t\t\tUINTToIP(&v->DhcpServer, opt->ServerAddress);

\t\t\t\t{
\t\t\t\t\tIP vpnm_dns1, vpnm_dns2;
\t\t\t\t\tchar vpnm_ip[64], vpnm_mask[64], vpnm_gw[64], vpnm_dns1s[64], vpnm_dns2s[64], vpnm_srv[64];

\t\t\t\t\tvpnm_ip[0] = vpnm_mask[0] = vpnm_gw[0] = 0;
\t\t\t\t\tvpnm_dns1s[0] = vpnm_dns2s[0] = vpnm_srv[0] = 0;
\t\t\t\t\tUINTToIP(&vpnm_dns1, opt->DnsServer);
\t\t\t\t\tUINTToIP(&vpnm_dns2, opt->DnsServer2);
\t\t\t\t\tIPToStr(vpnm_ip, sizeof(vpnm_ip), &ip);
\t\t\t\t\tIPToStr(vpnm_mask, sizeof(vpnm_mask), &mask);
\t\t\t\t\tIPToStr(vpnm_gw, sizeof(vpnm_gw), &gw);
\t\t\t\t\tIPToStr(vpnm_dns1s, sizeof(vpnm_dns1s), &vpnm_dns1);
\t\t\t\t\tIPToStr(vpnm_dns2s, sizeof(vpnm_dns2s), &vpnm_dns2);
\t\t\t\t\tIPToStr(vpnm_srv, sizeof(vpnm_srv), &v->DhcpServer);
\t\t\t\t\tVPNM_DHCP_LOG("DHCP_CONFIG ip=%s mask=%s gw=%s dns1=%s dns2=%s server=%s lease=%u routes=%u",
\t\t\t\t\t\tvpnm_ip, vpnm_mask, vpnm_gw, vpnm_dns1s, vpnm_dns2s, vpnm_srv,
\t\t\t\t\t\tv->DhcpLeaseSec, opt->ClasslessRoute.NumExistingRoutes);
\t\t\t\t}

\t\t\t\t// No server address means there is nothing to unicast a renewal to""",
        "VLanAndroid DHCP configuration log",
    )
    return source


def patch_protocol(source: str) -> str:
    source = once(source, '#include "Protocol.h"',
                  '#include "Protocol.h"\n\n' + SESSION_MACRO, "Protocol.c log include")
    source = once(
        source,
        """\t\tc->Session->VLanId = PackGetInt(p, "vlan_id");

\t\t// R-UDP Session ?
\t\tc->Session->IsRUDPSession = s->IsRUDPSocket;""",
        """\t\tc->Session->VLanId = PackGetInt(p, "vlan_id");

\t\tVPNM_SESSION_LOG("LH_SET_SESSION max_connection=%u half_connection=%u qos=%u enable_udp_recovery=%u timeout=%u client_option_max=%u",
\t\t\tc->Session->MaxConnection, c->Session->HalfConnection ? 1 : 0, c->Session->QoS ? 1 : 0,
\t\t\tc->Session->EnableUdpRecovery ? 1 : 0, c->Session->Timeout,
\t\t\t(c->Session->ClientOption != NULL) ? c->Session->ClientOption->MaxConnection : 0);

\t\t// R-UDP Session ?
\t\tc->Session->IsRUDPSession = s->IsRUDPSocket;""",
        "LH_SET_SESSION diagnostics",
    )
    return source


def patch_session(source: str) -> str:
    source = once(source, '#include "Session.h"',
                  '#include "Session.h"\n\n' + SESSION_MACRO, "Session.c log include")
    source = once(
        source,
        """\t// Reset the number of retries
\ts->CurrentRetryCount = 0;
\ts->ConnectSucceed = true;
\ts->SessionTimeOuted = false;
\ts->NumDisconnected = 0;""",
        """\t// Reset the number of retries
\ts->CurrentRetryCount = 0;
\ts->ConnectSucceed = true;
\ts->SessionTimeOuted = false;
\ts->NumDisconnected = 0;
\tVPNM_SESSION_LOG("SESSION_MAIN_ENTER max_connection=%u half_connection=%u qos=%u timeout=%u client_option_max=%u",
\t\ts->MaxConnection, s->HalfConnection ? 1 : 0, s->QoS ? 1 : 0, s->Timeout,
\t\t(s->ClientOption != NULL) ? s->ClientOption->MaxConnection : 0);""",
        "SessionMain enter diagnostics",
    )
    source = once(
        source,
        """\t\t\tif (timeouted)
\t\t\t{
\t\t\t\t// Timeout occurs
\t\t\t\tDebug("** Session Timeouted.\\n");""",
        """\t\t\tif (timeouted)
\t\t\t{
\t\t\t\t// Timeout occurs
\t\t\t\tVPNM_SESSION_LOG("SESSION_TIMEOUT last_comm_age_ms=%u timeout_ms=%u tcp_socks=%u max_connection=%u half_connection=%u qos=%u",
\t\t\t\t\t(UINT)(Tick64() - s->LastCommTime), s->Timeout,
\t\t\t\t\t(s->Connection->Tcp != NULL) ? LIST_NUM(s->Connection->Tcp->TcpSockList) : 0,
\t\t\t\t\ts->MaxConnection, s->HalfConnection ? 1 : 0, s->QoS ? 1 : 0);
\t\t\t\tDebug("** Session Timeouted.\\n");""",
        "SessionMain timeout diagnostics",
    )
    source = once(
        source,
        """\telse
\t{
\t\ts->LastTryAddConnectTime = Tick64();
\t\tc->AdditionalConnectionFailedCounter = 0;
\t\tc->LastCounterResetTick = Tick64();
\t}

\t// Remove from the processing thread""",
        """\telse
\t{
\t\ts->LastTryAddConnectTime = Tick64();
\t\tc->AdditionalConnectionFailedCounter = 0;
\t\tc->LastCounterResetTick = Tick64();
\t}

\tVPNM_SESSION_LOG("ADDITIONAL_CONNECT_DONE current=%u max=%u tcp_socks=%u err=%u",
\t\tCount(c->CurrentNumConnection), s->MaxConnection,
\t\t(c->Tcp != NULL) ? LIST_NUM(c->Tcp->TcpSockList) : 0, c->Err);

\t// Remove from the processing thread""",
        "additional connection result diagnostics",
    )
    return source


def patch_connection(source: str) -> str:
    source = once(source, '#include "Connection.h"',
                  '#include "Connection.h"\n\n' + SESSION_MACRO, "Connection.c log include")
    source = once(
        source,
        """\t\t\t\t\tif (s2c == 0 || c2s == 0)
\t\t\t\t\t{
\t\t\t\t\t\t// Disconnect the last socket
\t\t\t\t\t\tDisconnect(ts->Sock);
\t\t\t\t\t\tDebug("Disconnect (s2c=%u, c2s=%u)\\n", s2c, c2s);
\t\t\t\t\t}""",
        """\t\t\t\t\tif (s2c == 0 || c2s == 0)
\t\t\t\t\t{
\t\t\t\t\t\t// Disconnect the last socket
\t\t\t\t\t\tVPNM_SESSION_LOG("HALF_CONN_DISCONNECT num=%u max=%u s2c=%u c2s=%u qos=%u",
\t\t\t\t\t\t\tnum, s->MaxConnection, s2c, c2s, s->QoS ? 1 : 0);
\t\t\t\t\t\tDisconnect(ts->Sock);
\t\t\t\t\t\tDebug("Disconnect (s2c=%u, c2s=%u)\\n", s2c, c2s);
\t\t\t\t\t}""",
        "half connection disconnect diagnostics",
    )
    source = once(
        source,
        """\t\tif (ts == NULL || ts_hp == NULL)
\t\t{
\t\t\t// The socket available to send doesn't currently exist
\t\t}""",
        """\t\tif (ts == NULL || ts_hp == NULL)
\t\t{
\t\t\t// The socket available to send doesn't currently exist
\t\t\tstatic UINT64 vpnm_last_no_sock_log = 0;
\t\t\tUINT64 vpnm_no_sock_now = Tick64();

\t\t\tif (s != NULL && (c->SendBlocks->num_item != 0 || c->SendBlocks2->num_item != 0) &&
\t\t\t\t(vpnm_last_no_sock_log == 0 || vpnm_no_sock_now >= vpnm_last_no_sock_log + 1000))
\t\t\t{
\t\t\t\tvpnm_last_no_sock_log = vpnm_no_sock_now;
\t\t\t\tVPNM_SESSION_LOG("SEND_NO_SOCK tcp_socks=%u max_connection=%u half_connection=%u qos=%u queued=%u",
\t\t\t\t\t(c->Tcp != NULL) ? LIST_NUM(c->Tcp->TcpSockList) : 0,
\t\t\t\t\ts->MaxConnection, s->HalfConnection ? 1 : 0, s->QoS ? 1 : 0,
\t\t\t\t\tc->SendBlocks->num_item + c->SendBlocks2->num_item);
\t\t\t}
\t\t}""",
        "send without socket diagnostics",
    )
    return source


def patch_jni(source: str) -> str:
    source = once(source, '#include <jni.h>',
                  '#include <jni.h>\n\n' + SESSION_MACRO, "se_jni.c log include")
    source = once(
        source,
        """\t\tif (option.HalfConnection && option.MaxConnection < 2)
\t\t{
\t\t\toption.MaxConnection = 2;
\t\t}

\t\tdhcp = n.dhcp;""",
        """\t\tif (option.HalfConnection && option.MaxConnection < 2)
\t\t{
\t\t\toption.MaxConnection = 2;
\t\t}

\t\tVPNM_SESSION_LOG("CONNECT_OPTIONS max_connection=%u half_connection=%u disable_qos=%u use_encrypt=%u",
\t\t\toption.MaxConnection, option.HalfConnection ? 1 : 0, option.DisableQoS ? 1 : 0,
\t\t\toption.UseEncrypt ? 1 : 0);

\t\tdhcp = n.dhcp;""",
        "se_jni connect options diagnostics",
    )
    return source


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--upstream", required=True, type=pathlib.Path)
    root = parser.parse_args().upstream.resolve()
    cedar = root / "src" / "Cedar"
    jni = root / "SoftEtherVPN-Android" / "app" / "src" / "main" / "cpp" / "se_jni.c"
    targets = {
        cedar / "IPC.c": patch_ipc,
        cedar / "VLanAndroid.c": patch_vlandroid,
        cedar / "Protocol.c": patch_protocol,
        cedar / "Session.c": patch_session,
        cedar / "Connection.c": patch_connection,
        jni: patch_jni,
    }
    for path, patcher in targets.items():
        if not path.is_file():
            raise RuntimeError(f"required official source not found: {path}")
    for path, patcher in targets.items():
        source, crlf = read_source(path)
        write_source(path, patcher(source), crlf)
    print("Applied VpnM DHCP/session Logcat diagnostics.")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
