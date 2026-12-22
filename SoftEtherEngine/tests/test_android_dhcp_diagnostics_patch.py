#!/usr/bin/env python3
"""Host regression tests for the official DHCP/session Logcat diagnostics patch."""
from __future__ import annotations
import importlib.util
import pathlib
import unittest

SCRIPT = pathlib.Path(__file__).resolve().parents[1] / "patches" / "apply_android_dhcp_diagnostics.py"
SPEC = importlib.util.spec_from_file_location("dhcp_diagnostics_patch", SCRIPT)
MODULE = importlib.util.module_from_spec(SPEC)
assert SPEC and SPEC.loader
SPEC.loader.exec_module(MODULE)

IPC_FIXTURE = (
    '#include "Mayaqua/Tick64.h"\n'
    """\tUINT discoverTimeout = ipc->DhcpDiscoverTimeoutMs > 0 ? ipc->DhcpDiscoverTimeoutMs : DEFAULT_DHCP_DISCOVER_TIMEOUT;
\td = IPCSendDhcpRequest(ipc, NULL, tran_id, &req, DHCP_OFFER, discoverTimeout, discon_poll_tube);
\tif (d == NULL)
\t{
\t\treturn false;
\t}
"""
    """\tif (ok == false)
\t{
\t\tFreeDHCPv4Data(d);
\t\treturn false;
\t}

\t// Send a DHCP Request
"""
    """\treq.ServerAddress = d->ParsedOptionList->ServerAddress;
\treq.RequestedIp = d->ParsedOptionList->ClientAddress;
\tIPCDhcpSetConditionalUserClass(ipc, &req);

\td2 = IPCSendDhcpRequest(ipc, NULL, tran_id, &req, DHCP_ACK, IPC_DHCP_TIMEOUT, discon_poll_tube);
\tif (d2 == NULL)
\t{
\t\tFreeDHCPv4Data(d);
\t\treturn false;
\t}
"""
    """\tif (ok == false)
\t{
\t\tFreeDHCPv4Data(d);
\t\tFreeDHCPv4Data(d2);
\t\treturn false;
\t}

\tCopy(opt, d2->ParsedOptionList, sizeof(DHCP_OPTION_LIST));
"""
    """\t// Retransmission interval
\tresend_interval = MIN(IPC_DHCP_MAX_RESEND_INTERVAL, MAX(1, (timeout / 3) - 100));
"""
    """\t\tif ((expecting_code != 0) && (now >= giveup_time))
\t\t{
\t\t\tipc->DHCPv4Awaiter.IsAwaiting = false;
"""
    """\t\t\tIPCSendIPv4(ipc, dhcp_packet->Buf, dhcp_packet->Size);

\t\t\tFreeBuf(dhcp_packet);
"""
    """\t\t\tDHCPV4_DATA *dhcp = ipc->DHCPv4Awaiter.DhcpData;
\t\t\tipc->DHCPv4Awaiter.IsAwaiting = false;
\t\t\tipc->DHCPv4Awaiter.DhcpData = NULL;
\t\t\treturn dhcp;
"""
    """\t\t{
\t\t\t// Session is disconnected
\t\t\tipc->DHCPv4Awaiter.IsAwaiting = false;
"""
    """\tWriteBuf(ret, &ip, sizeof(IPV4_HEADER));
\tWriteBuf(ret, udp, udp_size);

\tFreeBuf(b);
\tFree(ph);
"""
    """\t\t\t\t\t\t\tif (ok)
\t\t\t\t\t\t\t{
\t\t\t\t\t\t\t\t// Parse DHCP packets
\t\t\t\t\t\t\t\tbool packetConsumed = false;
\t\t\t\t\t\t\t\tif (ipc->DHCPv4Awaiter.IsAwaiting)
"""
    """\t\t\t\t\t\t\t\t\t\telse
\t\t\t\t\t\t\t\t\t\t{
\t\t\t\t\t\t\t\t\t\t\tFreeDHCPv4Data(dhcp);
\t\t\t\t\t\t\t\t\t\t}
\t\t\t\t\t\t\t\t\t}

\t\t\t\t\t\t\t\t\tFreePacketWithData(pkt);
"""
    """\t\t\t\t\t\t\telse
\t\t\t\t\t\t\t{
\t\t\t\t\t\t\t\t// This packet is discarded because it is irrelevant for me
\t\t\t\t\t\t\t\tFree(data);
\t\t\t\t\t\t\t}
"""
    """\t// Extract the IP address portion
\tUINTToIP(&ip_src, *((UINT *)(((UCHAR *)data) + 12)));
\tUINTToIP(&ip_dst, *((UINT *)(((UCHAR *)data) + 16)));

\t// Filter the source IP address
"""
)

VLAN_FIXTURE = """#include "VLanAndroid.h"

#include "Connection.h"

\t\t\telse
\t\t\t{
\t\t\t\tret = IPCDhcpAllocateIP(v->Ipc, opt, v->DhcpHaltTube);
\t\t\t}

\t\t\t\tv->DhcpLeaseSec = opt->LeaseTime;
\t\t\t\tUINTToIP(&v->DhcpServer, opt->ServerAddress);

\t\t\t\t// No server address means there is nothing to unicast a renewal to
"""

PROTOCOL_FIXTURE = """#include "Protocol.h"

\t\tc->Session->VLanId = PackGetInt(p, "vlan_id");

\t\t// R-UDP Session ?
\t\tc->Session->IsRUDPSession = s->IsRUDPSocket;
"""

SESSION_FIXTURE = ("""#include "Session.h"

\t// Reset the number of retries
\ts->CurrentRetryCount = 0;
\ts->ConnectSucceed = true;
\ts->SessionTimeOuted = false;
\ts->NumDisconnected = 0;
"""
    + """\t\t\tif (timeouted)
\t\t\t{
\t\t\t\t// Timeout occurs
\t\t\t\tDebug("** Session Timeouted.\\n");
"""
    + """\telse
\t{
\t\ts->LastTryAddConnectTime = Tick64();
\t\tc->AdditionalConnectionFailedCounter = 0;
\t\tc->LastCounterResetTick = Tick64();
\t}

\t// Remove from the processing thread
""")

CONNECTION_FIXTURE = ("""#include "Connection.h"

\t\t\t\t\tif (s2c == 0 || c2s == 0)
\t\t\t\t\t{
\t\t\t\t\t\t// Disconnect the last socket
\t\t\t\t\t\tDisconnect(ts->Sock);
\t\t\t\t\t\tDebug("Disconnect (s2c=%u, c2s=%u)\\n", s2c, c2s);
\t\t\t\t\t}
"""
    + """\t\tif (ts == NULL || ts_hp == NULL)
\t\t{
\t\t\t// The socket available to send doesn't currently exist
\t\t}
""")

JNI_FIXTURE = """#include <jni.h>

\t\tif (option.HalfConnection && option.MaxConnection < 2)
\t\t{
\t\t\toption.MaxConnection = 2;
\t\t}

\t\tdhcp = n.dhcp;
"""


class DhcpDiagnosticsPatchTest(unittest.TestCase):
    def test_ipc_logs_cover_build_send_receive_and_allocate(self):
        patched = MODULE.patch_ipc(IPC_FIXTURE)
        for marker in (
            "DHCP_ALLOCATE_BEGIN",
            "DHCP_ALLOCATE_NO_OFFER",
            "DHCP_ALLOCATE_OFFER_OK",
            "DHCP_ALLOCATE_OFFER_INVALID",
            "DHCP_ALLOCATE_REQUEST",
            "DHCP_ALLOCATE_NO_ACK",
            "DHCP_ALLOCATE_ACK_OK",
            "DHCP_ALLOCATE_ACK_INVALID",
            "DHCP_TX_BEGIN",
            "DHCP_TX_TIMEOUT",
            "DHCP_TX_SEND",
            "DHCP_RX_MATCH",
            "DHCP_TX_DISCONNECTED",
            "DHCP_BUILD",
            "DHCP_RX_L2",
            "DHCP_RX_MISMATCH",
            "DHCP_RX_NAK",
            "DHCP_RX_PARSE_FAIL",
            "DHCP_RX_DROP_DST",
            "DHCP_IP_TX",
        ):
            self.assertIn(marker, patched, marker)
        self.assertIn("flags=0x%04x ciaddr=0x%08x", patched)
        self.assertIn("DHCP_ALLOCATE_REQUEST xid=0x%08x requested_ip=%s server_id=%s", patched)
        self.assertIn("DHCP_RX_NAK xid=0x%08x server_id=0x%08x yiaddr=0x%08x", patched)
        self.assertIn("VpnMSoftEtherDHCP", patched)

    def test_vlandroid_logs_dhcp_start_and_negotiated_configuration(self):
        patched = MODULE.patch_vlandroid(VLAN_FIXTURE)
        self.assertIn("DHCP_START mac=%s discover_timeout_ms=%u", patched)
        self.assertIn("DHCP_DONE ok=%u", patched)
        self.assertIn("DHCP_CONFIG ip=%s mask=%s gw=%s dns1=%s dns2=%s server=%s lease=%u routes=%u", patched)

    def test_session_and_connection_diagnostics_expose_negotiated_limits(self):
        protocol = MODULE.patch_protocol(PROTOCOL_FIXTURE)
        session = MODULE.patch_session(SESSION_FIXTURE)
        connection = MODULE.patch_connection(CONNECTION_FIXTURE)
        self.assertIn("LH_SET_SESSION max_connection=%u half_connection=%u qos=%u enable_udp_recovery=%u", protocol)
        self.assertIn("SESSION_MAIN_ENTER max_connection=%u half_connection=%u qos=%u", session)
        self.assertIn("SESSION_TIMEOUT last_comm_age_ms=%u", session)
        self.assertIn("ADDITIONAL_CONNECT_DONE current=%u max=%u tcp_socks=%u err=%u", session)
        self.assertIn("HALF_CONN_DISCONNECT num=%u max=%u s2c=%u c2s=%u qos=%u", connection)
        self.assertIn("SEND_NO_SOCK tcp_socks=%u max_connection=%u", connection)
        self.assertIn("VpnMSoftEtherSession", protocol)
        self.assertIn("VpnMSoftEtherSession", session)
        self.assertIn("VpnMSoftEtherSession", connection)

    def test_jni_logs_effective_connect_options(self):
        patched = MODULE.patch_jni(JNI_FIXTURE)
        self.assertIn("CONNECT_OPTIONS max_connection=%u half_connection=%u disable_qos=%u use_encrypt=%u", patched)

    def test_diagnostics_never_log_credentials_or_payload(self):
        import re

        script = SCRIPT.read_text(encoding="utf-8")
        formats = re.findall(r'VPNM_(?:DHCP|SESSION)_LOG\("([^"]*)"', script)
        self.assertGreaterEqual(len(formats), 20)
        for fmt in formats:
            for forbidden in ("password", "Password", "Hashed", "Encrypted", "secret", "credential"):
                self.assertNotIn(forbidden, fmt, fmt)
        # No diagnostic call passes a packet buffer or credential field.
        calls = re.findall(r'VPNM_(?:DHCP|SESSION)_LOG\((.*?)\);', script, re.S)
        self.assertGreaterEqual(len(calls), 20)
        for call in calls:
            for forbidden in ("->Buf", "b->Buf", "Password", "PasswordField"):
                self.assertNotIn(forbidden, call, call)
        # All new log calls use one of the two fixed tags.
        for marker in ("VpnMSoftEtherDHCP", "VpnMSoftEtherSession"):
            self.assertIn(marker, script)

    def test_duplicate_anchor_is_rejected(self):
        with self.assertRaises(RuntimeError):
            MODULE.patch_protocol(PROTOCOL_FIXTURE + '\n\t\tc->Session->VLanId = PackGetInt(p, "vlan_id");\n\n\t\t// R-UDP Session ?\n\t\tc->Session->IsRUDPSession = s->IsRUDPSocket;\n')


if __name__ == "__main__":
    unittest.main()
