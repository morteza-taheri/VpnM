#!/usr/bin/env python3
"""Host regression tests for the official DHCP IPv4 and half-connection fix patch."""
from __future__ import annotations
import importlib.util
import pathlib
import unittest

SCRIPT = pathlib.Path(__file__).resolve().parents[1] / "patches" / "apply_android_dhcp_fix.py"
SPEC = importlib.util.spec_from_file_location("dhcp_fix_patch", SCRIPT)
MODULE = importlib.util.module_from_spec(SPEC)
assert SPEC and SPEC.loader
SPEC.loader.exec_module(MODULE)

IPC_FIXTURE = """\tph = ZeroMalloc(ph_size);
\tph->SrcIP = IPToUINT(&ipc->ClientIPAddress);
\tph->DstIP = IPToUINT(dest_ip);
\tph->Protocol = IP_PROTO_UDP;
\tph->PacketLength1 = Endian16(udp_size);
"""

JNI_FIXTURE = """\tStrCpy(o.HubName, sizeof(o.HubName), "CUPAYAM");
\to.Port = DEF_PORT;
\to.MaxConnection = 1;
\to.UseEncrypt = true;
\to.HalfConnection = true;
\to.NoRoutingTracking = true;
}

static void connect(void)
{
\t{
\t\toption = *acc->ClientOption;
\t\tauth = *acc->ClientAuth;

\t\tdhcp = n.dhcp;
\t}
}
"""


class DhcpFixPatchTest(unittest.TestCase):
    def test_broadcast_pseudo_header_matches_transmitted_ip_destination(self):
        patched = MODULE.patch_ipc(IPC_FIXTURE)
        self.assertIn(
            "ph->DstIP = (dest_ip != NULL) ? IPToUINT(dest_ip) : Endian32(0xffffffff);",
            patched,
        )
        self.assertNotIn("ph->DstIP = IPToUINT(dest_ip);", patched)
        # Unicast renewals still use the supplied destination.
        self.assertIn("IPToUINT(dest_ip)", patched)

    def test_rejects_unexpected_or_duplicate_anchor(self):
        with self.assertRaises(RuntimeError):
            MODULE.patch_ipc(IPC_FIXTURE.replace("ph->DstIP = IPToUINT(dest_ip);", ""))
        with self.assertRaises(RuntimeError):
            MODULE.patch_ipc(IPC_FIXTURE + IPC_FIXTURE)

    def test_default_profile_requests_two_connections_for_half_connection(self):
        patched = MODULE.patch_jni_default(JNI_FIXTURE)
        self.assertIn("o.MaxConnection = 2;", patched)
        self.assertNotIn("o.MaxConnection = 1;", patched)
        self.assertIn("o.HalfConnection = true;", patched)

    def test_imported_profile_with_single_connection_is_floored_for_half_connection(self):
        patched = MODULE.patch_jni_connect(JNI_FIXTURE)
        self.assertIn("if (option.HalfConnection && option.MaxConnection < 2)", patched)
        self.assertIn("option.MaxConnection = 2;", patched)
        guard = patched.index("option.MaxConnection = 2;")
        self.assertLess(patched.index("option = *acc->ClientOption;"), guard)
        self.assertLess(guard, patched.index("dhcp = n.dhcp;"))

    def test_full_connection_profiles_keep_their_single_connection(self):
        patched = MODULE.patch_jni_connect(JNI_FIXTURE)
        # The floor is guarded by HalfConnection, so a full-duplex profile with
        # MaxConnection=1 is not rewritten.
        self.assertIn("if (option.HalfConnection && option.MaxConnection < 2)", patched)
        self.assertNotIn("if (option.MaxConnection < 2)", patched)

    def test_half_connection_without_floor_reproduces_client_socket_drop_contract(self):
        # Model the upstream client contract: LH_SET_SESSION clamps the server
        # answer to ClientOption->MaxConnection and ConnectionReceive drops the
        # only socket when num >= MaxConnection and one direction is missing.
        def client_after_welcome(server_max, qos, client_option_max, half):
            max_conn = min(server_max, client_option_max)
            max_conn = max(max_conn, 1)
            if qos:
                max_conn = max(max_conn, 4 if half else 2)
            return max_conn

        def half_connection_disconnects(num_sockets, max_conn, s2c, c2s):
            return num_sockets >= max_conn and (s2c == 0 or c2s == 0)

        # Before the fix: MaxConnection=1, hub denies QoS, server grants 2.
        max_before = client_after_welcome(server_max=2, qos=False, client_option_max=1, half=True)
        self.assertEqual(1, max_before)
        self.assertTrue(half_connection_disconnects(1, max_before, s2c=0, c2s=1))

        # After the fix: MaxConnection=2, hub denies QoS, server grants 2.
        max_after = client_after_welcome(server_max=2, qos=False, client_option_max=2, half=True)
        self.assertEqual(2, max_after)
        # One C2S socket is below the limit; once the S2C connection opens the
        # half-connection invariant is satisfied.
        self.assertFalse(half_connection_disconnects(1, max_after, s2c=0, c2s=1))
        self.assertFalse(half_connection_disconnects(2, max_after, s2c=1, c2s=1))
        # With QoS the server grants 4 and the client raises to 4 as before.
        self.assertEqual(4, client_after_welcome(4, True, 2, True))


if __name__ == "__main__":
    unittest.main()
