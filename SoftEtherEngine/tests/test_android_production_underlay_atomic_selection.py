#!/usr/bin/env python3
"""Regression guards for production SoftEther underlay selection atomicity."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[2]
SERVICE = (
    ROOT
    / "SoftEtherClient/src/main/java/vn/unlimit/softether/SoftEtherVpnService.kt"
).read_text()
GATE = (
    ROOT
    / "SoftEtherClient/src/main/java/vn/unlimit/softether/network/PhysicalNetworkSocketBindingGate.kt"
).read_text()


class ProductionUnderlayAtomicSelectionTest(unittest.TestCase):
    def test_capability_update_and_selection_are_one_critical_section(self):
        start = SERVICE.index("override fun onCapabilitiesChanged")
        end = SERVICE.index("override fun onLost", start)
        body = SERVICE[start:end]
        lock_start = body.index("synchronized(physicalNetworkSelectionLock)")
        lock_end = body.index("\n            }", lock_start)
        critical = body[lock_start:lock_end]
        self.assertIn("physicalNetworkCapabilities[network]", critical)
        self.assertIn("physicalNetworkCapabilities.remove(network)", critical)
        self.assertIn("selectPhysicalNetworkLocked()", critical)
        self.assertIn("publishPhysicalNetworkChange(change)", body)
        self.assertLess(body.index("selectPhysicalNetworkLocked()"), body.index("publishPhysicalNetworkChange(change)"))

    def test_network_loss_and_reselection_are_atomic(self):
        start = SERVICE.index("override fun onLost")
        end = SERVICE.index("\n        }", start)
        body = SERVICE[start:end]
        lock_start = body.index("synchronized(physicalNetworkSelectionLock)")
        lock_end = body.index("\n            }", lock_start)
        critical = body[lock_start:lock_end]
        self.assertIn("physicalNetworkCapabilities.remove(network)", critical)
        self.assertIn("selectPhysicalNetworkLocked()", critical)
        self.assertIn("publishPhysicalNetworkChange(change)", body)

    def test_native_protect_and_bind_use_the_same_selection_lock(self):
        self.assertIn("private val physicalNetworkSelectionLock = Any()", SERVICE)
        self.assertIn("PhysicalNetworkSocketBindingGate<Network>(physicalNetworkSelectionLock)", SERVICE)
        self.assertIn("val snapshot = synchronized(lock)", GATE)
        self.assertIn("generation == snapshot.generation", GATE)
        self.assertIn("selectedNetwork == snapshot.network", GATE)
        protect = GATE.index("fun protectAndBind(")
        snapshot = GATE.index("val snapshot = synchronized(lock)", protect)
        binder_calls = GATE.index("bind(snapshot.network, fd)", snapshot)
        final_check = GATE.index("return synchronized(lock)", binder_calls)
        self.assertLess(snapshot, binder_calls)
        self.assertLess(binder_calls, final_check)
        self.assertIn("VpnService.protect / Network.bindSocket", GATE)

    def test_reconnect_notification_is_not_inside_selection_lock(self):
        publish = SERVICE.index("private fun publishPhysicalNetworkChange")
        end = SERVICE.index("/**", publish)
        body = SERVICE[publish:end]
        self.assertIn("controller?.onUnderlyingNetworkChanged()", body)
        self.assertIn("controller?.onNetworkChanged(next != null)", body)
        self.assertNotIn("synchronized(physicalNetworkSelectionLock)", body)


if __name__ == "__main__":
    unittest.main()
