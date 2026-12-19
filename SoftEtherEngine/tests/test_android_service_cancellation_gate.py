#!/usr/bin/env python3
"""Regression checks for the isolated Android test service stop/start admission race."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[2]
SERVICE = ROOT / "SoftEtherEngine" / "android" / "kotlin" / "OfficialSoftEtherTestVpnService.kt"


class ServiceCancellationGateTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.source = SERVICE.read_text(encoding="utf-8")

    def test_service_has_sticky_stop_gate_and_wakes_network_wait(self):
        self.assertIn("private val stopRequested = AtomicBoolean(false)", self.source)
        self.assertIn("stopRequested.set(true)\n        networkReady.countDown()", self.source)
        self.assertIn("networkReady.await(NETWORK_WAIT_SECONDS, TimeUnit.SECONDS)", self.source)

    def test_start_checks_stop_after_network_wait_before_native_start(self):
        wait = self.source.index("networkReady.await(NETWORK_WAIT_SECONDS, TimeUnit.SECONDS)")
        cancelled = self.source.index('CancellationException("Service stop requested while waiting for underlay network")')
        owner_publish = self.source.index("owner = sessionOwner")
        owner_guard = self.source.index('CancellationException("Service stop requested before native start")')
        native_start = self.source.index("val nativeStarted = sessionOwner.start()")
        self.assertLess(wait, cancelled)
        self.assertLess(cancelled, owner_publish)
        self.assertLess(owner_publish, owner_guard)
        self.assertLess(owner_guard, native_start)

    def test_destroy_closes_admission_even_without_owner(self):
        destroy = self.source[self.source.index("override fun onDestroy()"):]
        self.assertIn("stopRequested.set(true)", destroy)
        self.assertIn("networkReady.countDown()", destroy)
        self.assertLess(destroy.index("stopRequested.set(true)"), destroy.index("owner?.requestCancellation()"))


if __name__ == "__main__":
    unittest.main()
