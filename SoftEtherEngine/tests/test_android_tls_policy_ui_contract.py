#!/usr/bin/env python3
"""Static safety contract for the isolated SoftEther consumer TLS controls."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
ACTIVITY = ROOT / "android/official-runtime-library/consumer/src/main/java/vn/unlimit/softether/engine/consumer/MainActivity.kt"
SERVICE = ROOT / "android/kotlin/OfficialSoftEtherTestVpnService.kt"
NATIVE = ROOT / "android/official-runtime-library/official-runtime/src/main/java/org/softether/android/SeNative.kt"


class TlsPolicyUiContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.activity = ACTIVITY.read_text(encoding="utf-8")
        cls.service = SERVICE.read_text(encoding="utf-8")
        cls.native = NATIVE.read_text(encoding="utf-8")

    def test_standard_mode_is_default_and_secure(self):
        self.assertIn('TLS_MODE_STANDARD = "STANDARD"', self.service)
        self.assertIn('intent.getStringExtra(EXTRA_TLS_MODE) ?: TLS_MODE_STANDARD', self.service)
        self.assertIn('else -> OfficialSoftEtherTestVpnService.TLS_MODE_STANDARD', self.activity)
        self.assertIn('checkServerCert = true', self.service)

    def test_custom_ca_is_validated_normalized_and_added_before_connect(self):
        self.assertIn("certificate.basicConstraints >= 0", self.activity)
        self.assertIn("keyUsage == null || (keyUsage.size > 5 && keyUsage[5])", self.activity)
        self.assertIn("certificate.notBefore.time <= now && certificate.notAfter.time > now", self.activity)
        self.assertIn("der.size <= 65_536", self.activity)
        self.assertIn("MAX_CA_CERT_BYTES = 65_536", self.service)
        self.assertIn("caFile.length() in 1..MAX_CA_CERT_BYTES.toLong()", self.service)
        self.assertLess(self.service.index("caFile.length() in 1..MAX_CA_CERT_BYTES.toLong()"), self.service.index("caFile.readBytes()"))
        self.assertIn("val der = certificate.encoded", self.activity)
        # Custom anchors must use the shared DER validation facade, not call JNI directly.
        self.assertIn("SeNative.addValidatedCaAnchor(caDer)", self.service)
        self.assertIn("fun addValidatedCaAnchor(", self.native)
        self.assertIn("Trust an additional CA certificate?", self.activity)
        self.assertIn("This is not a pin to one server certificate", self.activity)
        self.assertIn("Choose Trust selected CA for the next session", self.activity)
        self.assertIn("multiple certificates from that CA", self.activity)
        self.assertIn("nativeAddCaCert(canonicalDer) == 1", self.native)
        self.assertIn("caDer.fill(0)", self.service)
        self.assertIn("checkServerCert = true", self.service)
        self.assertLess(self.service.index("addValidatedCaAnchor(caDer)"), self.service.index("sessionOwner.start()"))
        self.assertIn("TLS_CUSTOM_CA_INSTALLED", self.service)

    def test_insecure_mode_is_not_exposed_or_accepted(self):
        self.assertNotIn("TLS_MODE_INSECURE", self.activity)
        self.assertNotIn("TLS_MODE_INSECURE", self.service)
        self.assertNotIn("EXTRA_INSECURE_CONFIRMED", self.activity)
        self.assertNotIn("Disable validation (dangerous", self.activity)
        self.assertIn("tlsMode !in setOf(TLS_MODE_STANDARD, TLS_MODE_CUSTOM_CA)", self.service)
        self.assertGreaterEqual(self.service.count("checkServerCert = true"), 2)
        self.assertIn("seedPlatformTrustAnchors = true", self.service)
        self.assertNotIn("RUNNING_TLS_VALIDATION_DISABLED_UNSAFE", self.service)

    def test_custom_ca_does_not_disable_hostname_or_chain_validation(self):
        self.assertIn("TLS_MODE_CUSTOM_CA ->", self.service)
        self.assertIn("TLS validation enabled (additional trusted CA)", self.service)
        self.assertIn("TLS chain and hostname validation remain enabled", self.activity)
        self.assertNotIn("checkServerCert = false", self.service)


if __name__ == "__main__":
    unittest.main()
