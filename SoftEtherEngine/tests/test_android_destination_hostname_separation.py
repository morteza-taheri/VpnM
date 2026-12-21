#!/usr/bin/env python3
"""Static contract for direct destination IP with an independent TLS hostname."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SERVICE = ROOT / "android/kotlin/OfficialSoftEtherTestVpnService.kt"
ACTIVITY = ROOT / "android/official-runtime-library/consumer/src/main/java/vn/unlimit/softether/engine/consumer/MainActivity.kt"
OWNER = ROOT / "android/kotlin/OfficialSoftEtherAndroidSessionOwner.kt"
RESOLVER = ROOT / "android/kotlin/NetworkScopedDnsResolver.kt"
HELPER = ROOT / "android/kotlin-core/ScopedDnsHostOverride.kt"


class DestinationHostnameSeparationContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.service = SERVICE.read_text(encoding="utf-8")
        cls.activity = ACTIVITY.read_text(encoding="utf-8")
        cls.owner = OWNER.read_text(encoding="utf-8")
        cls.resolver = RESOLVER.read_text(encoding="utf-8")
        cls.helper = HELPER.read_text(encoding="utf-8")

    def test_service_exposes_independent_endpoint_identity_fields(self):
        self.assertIn('EXTRA_TLS_HOSTNAME = "tls_hostname"', self.service)
        self.assertIn('EXTRA_DESTINATION_IPV4 = "destination_ipv4"', self.service)
        self.assertIn("hostname = tlsHostname", self.service)
        self.assertIn("ScopedDnsHostOverride(tlsHostname", self.service)

    def test_service_rejects_unsafe_or_malformed_separation_inputs(self):
        self.assertIn("(directDestination && !useIpv4)", self.service)
        self.assertIn("(directDestination && !isIpv4Literal(destinationIpv4))", self.service)
        self.assertIn("(directDestination && !isDnsHostname(tlsHostname))", self.service)
        self.assertIn("private fun isDnsHostname(value: String): Boolean", self.service)

    def test_dns_override_is_session_scoped_and_fail_closed(self):
        self.assertIn("private val dnsHostOverride: ScopedDnsHostOverride? = null", self.owner)
        self.assertIn("updateAndroidDnsNetwork(dnsNetworkState, network, dnsHostOverride)", self.owner)
        self.assertIn("hostOverride: ScopedDnsHostOverride? = null", self.resolver)
        self.assertIn("override.resolve(requested) ?: delegate.resolve(requested)", self.helper)

    def test_ui_explains_and_passes_the_independent_destination(self):
        self.assertIn("private lateinit var destinationField: EditText", self.activity)
        self.assertIn("Destination IPv4 override (optional)", self.activity)
        self.assertIn("EXTRA_TLS_HOSTNAME, host", self.activity)
        self.assertIn("EXTRA_DESTINATION_IPV4, destination", self.activity)
        self.assertIn("SNI and certificate hostname verification still use the TLS hostname", self.activity)

    def test_separation_does_not_disable_certificate_validation(self):
        self.assertIn("checkServerCert = true", self.service)
        self.assertNotIn("TLS_MODE_INSECURE", self.service)
        self.assertNotIn("checkServerCert = false", self.service)

    def test_anonymous_auth_does_not_require_an_invented_password(self):
        self.assertIn('AUTH_ANONYMOUS = "ANONYMOUS"', self.service)
        self.assertIn("buildAnonymousAccountCfg(", self.service)
        self.assertIn("(passwordAuth && username.isBlank())", self.service)
        self.assertIn("(passwordAuth && password.isEmpty())", self.service)
        self.assertIn("Anonymous authentication (no password)", self.activity)
        self.assertIn("EXTRA_AUTH_METHOD, authMethod", self.activity)


if __name__ == "__main__":
    unittest.main()
