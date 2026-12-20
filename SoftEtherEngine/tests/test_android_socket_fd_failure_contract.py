#!/usr/bin/env python3
"""Source-contract tests for fail-closed ownership at Android socket hooks.

These tests do not claim to execute the patched upstream C or prove kernel FD
closure at runtime. They guard the exact patch templates and the ordering that
prevents a rejected descriptor from reaching bind/connect.
"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[2]
PATCHER = (
    ROOT / "SoftEtherEngine/patches/apply_android_socket_protector.py"
).read_text(encoding="utf-8")

class AndroidSocketFdFailureContractTest(unittest.TestCase):
    def _assignment_block(self, name: str, end_marker: str) -> str:
        start = PATCHER.index(f"{name} =")
        end = PATCHER.index(end_marker, start)
        return PATCHER[start:end]

    def test_udp4_rejection_closes_fd_and_returns_before_bind(self):
        block = self._assignment_block(
            "udp_patch", "source = replace_once_in_region("
        )
        self.assertIn("port == 0 && VpnMProtectOutboundSocket((int)s) != 0", block)
        self.assertIn("closesocket(s);", block)
        self.assertIn("return NULL;", block)
        self.assertLess(block.index("VpnMProtectOutboundSocket"), block.index("Zero(&addr"))

    def test_udp6_rejection_closes_fd_and_returns_before_bind(self):
        start = PATCHER.index("udp6_patch =")
        end = PATCHER.index('source = replace_once_in_region(source, "SOCK *NewUDP6', start)
        block = PATCHER[start:end]
        self.assertIn("port == 0 && VpnMProtectOutboundSocket((int)s) != 0", block)
        self.assertIn("closesocket(s);", block)
        self.assertIn("return NULL;", block)
        self.assertLess(block.index("VpnMProtectOutboundSocket"), block.index("Zero(&addr"))

    def test_tcp4_rejection_invalidates_fd_before_bind_connect_guard(self):
        start = PATCHER.index("tcp4_patch =")
        end = PATCHER.index('source = replace_exactly_once(source, tcp4_anchor', start)
        block = PATCHER[start:end]
        self.assertIn("closesocket(s);", block)
        self.assertIn("s = INVALID_SOCKET;", block)
        self.assertLess(block.index("s = INVALID_SOCKET;"),
                        block.index("// Top of Bind outgoing connection"))
        self.assertIn("if (s != INVALID_SOCKET)", block)

    def test_tcp6_rejection_invalidates_fd_before_bind_connect_guard(self):
        start = PATCHER.index("tcp6_patch =")
        end = PATCHER.index('source = replace_exactly_once(source, tcp6_anchor', start)
        block = PATCHER[start:end]
        self.assertIn("closesocket(s);", block)
        self.assertIn("s = INVALID_SOCKET;", block)
        self.assertLess(block.index("s = INVALID_SOCKET;"),
                        block.index("// Top of Bind outgoing connection"))
        self.assertIn("if (s != INVALID_SOCKET)", block)

    def test_only_ephemeral_udp_is_hooked_not_raw_or_listener_ports(self):
        self.assertEqual(PATCHER.count("port == 0 && VpnMProtectOutboundSocket((int)s) != 0"), 2)
        self.assertIn("Protect only ephemeral outbound UDP sockets; listeners/raw sockets are excluded.", PATCHER)
        self.assertIn("if (port == 0 && VpnMProtectOutboundSocket", PATCHER)

    def test_patch_verifier_requires_all_four_socket_family_hooks(self):
        self.assertIn('if patched_network.count(tcp_hook) != 4:', PATCHER)
        self.assertIn('expected exactly four Android outbound socket hooks', PATCHER)
        self.assertIn('patched_network.count("/* Must run before bind/connect so the fd never enters the VPN tunnel. */") != 2', PATCHER)
        self.assertIn('patched_network.count("/* Protect only ephemeral outbound UDP sockets; listeners/raw sockets are excluded. */") != 2', PATCHER)


if __name__ == "__main__":
    unittest.main()
