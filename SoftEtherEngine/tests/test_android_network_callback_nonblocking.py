#!/usr/bin/env python3
"""Structural regression guards for SoftEther underlay callback lock ordering."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
OWNER = (ROOT / "android/kotlin/OfficialSoftEtherAndroidSessionOwner.kt").read_text()
SERVICE = (ROOT / "android/kotlin/OfficialSoftEtherTestVpnService.kt").read_text()


class AndroidNetworkCallbackOrderingTest(unittest.TestCase):
    def test_underlay_callback_does_not_take_native_start_monitor(self):
        start = OWNER.index("@Synchronized\n    fun start(): Boolean")
        callback = OWNER.index("fun onSelectedPhysicalNetworkChanged(network: Network?)")
        callback_end = OWNER.index("/**", callback)
        callback_body = OWNER[callback:callback_end]
        self.assertNotIn("@Synchronized", OWNER[max(0, callback - 32):callback])
        self.assertIn("synchronized(dnsNetworkLock)", callback_body)
        self.assertLess(start, callback)

    def test_start_reads_and_publishes_selected_network_under_same_short_lock(self):
        start = OWNER.index("@Synchronized\n    fun start(): Boolean")
        start_end = OWNER.index("/**", start)
        start_body = OWNER[start:start_end]
        lock = start_body.index("synchronized(dnsNetworkLock)")
        read = start_body.index("selectedNetworkProvider()", lock)
        publish = start_body.index("updateSelectedPhysicalNetwork(current)", read)
        lifecycle_start = start_body.index("return lifecycle.start()", publish)
        self.assertLess(lock, read)
        self.assertLess(read, publish)
        self.assertLess(publish, lifecycle_start)

    def test_dns_backend_clear_is_serialized_with_network_callbacks(self):
        clear = OWNER.index("override fun clearDnsResolver(): Boolean")
        clear_end = OWNER.index("override fun clearSocketProtection()", clear)
        body = OWNER[clear:clear_end]
        self.assertIn("synchronized(dnsNetworkLock)", body)
        self.assertLess(body.index("dnsNetworkState.clear()"), body.index("dnsResolverClosed = true"))

    def test_underlying_network_metadata_updates_share_callback_lock(self):
        callback = SERVICE.index("private fun updateSelectedNetwork")
        callback_end = SERVICE.index("@Keep", callback)
        callback_body = SERVICE[callback:callback_end]
        self.assertIn("synchronized(networkNotificationLock)", callback_body)
        self.assertIn("setUnderlyingNetworks", callback_body)

        start = SERVICE.index("private fun startTunnel")
        start_end = SERVICE.index("private fun registerPhysicalNetworkCallback", start)
        start_body = SERVICE[start:start_end]
        self.assertIn("synchronized(networkNotificationLock)", start_body)
        self.assertIn("setUnderlyingNetworks(selectedNetwork.get()", start_body)


if __name__ == "__main__":
    unittest.main()
