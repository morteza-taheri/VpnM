#!/usr/bin/env python3
"""Regression checks for the isolated real-server probe's endpoint and TLS inputs."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "tools" / "run_real_server_probe.ps1"
TEST = (
    ROOT
    / "android"
    / "official-runtime-library"
    / "consumer"
    / "src"
    / "androidTest"
    / "java"
    / "vn"
    / "unlimit"
    / "softether"
    / "engine"
    / "consumer"
    / "SoftEtherRealServerIntegrationTest.kt"
)
DOC = ROOT / "REAL_SERVER_PROBE.md"


class RealServerProbeContractTest(unittest.TestCase):
    def test_powershell_supports_custom_ca_and_platform_root_modes(self):
        source = SCRIPT.read_text(encoding="utf-8")
        self.assertIn('[ValidateSet("custom-ca", "platform")]', source)
        self.assertIn('[string]$TlsTrustSource = "custom-ca"', source)
        self.assertIn('[string]$CaCertificateDerPath = ""', source)
        self.assertIn('if ($TlsTrustSource -eq "custom-ca")', source)
        self.assertIn('[IO.File]::ReadAllBytes', source)
        self.assertIn('"ca_der_base64", $caDerBase64', source)
        self.assertIn('"tls_trust_source", $TlsTrustSource', source)
        self.assertIn('[ValidateSet("real-server", "negative-tls")]', source)
        self.assertIn("SoftEtherInvalidCertificateTest", source)
        self.assertIn("OK (2 tests)", source)
        self.assertIn("INVALID_CERT_REJECTED_PASS trust_anchor=false", source)
        self.assertIn("INVALID_CERT_REJECTED_PASS trust_anchor=true", source)
        self.assertIn("INVALID_CERT_SESSION_TEARDOWN_PASS trust_anchor=false", source)
        self.assertIn("INVALID_CERT_SESSION_TEARDOWN_PASS trust_anchor=true", source)
        self.assertIn("Do not pass -CaCertificateDerPath in platform mode", source)
        self.assertEqual(source.count("$testArgs = @("), 1)
        self.assertEqual(source.count("if ($ServerIPv4 -notmatch"), 1)
        self.assertEqual(sum(line == "try {" for line in source.splitlines()), 1)
        self.assertEqual(sum(line == "catch {" for line in source.splitlines()), 1)
        self.assertEqual(sum(line == "finally {" for line in source.splitlines()), 1)
        self.assertEqual(source.count("exit $scriptExitCode"), 1)
        self.assertIn("$caDerBase64 = $null", source)
        self.assertIn("$caDerBase64 = [Convert]::ToBase64String($caDerBytes)", source)
        self.assertIn('"ca_der_base64", $caDerBase64', source)

    def test_real_server_probe_supports_anonymous_auth_without_password_staging(self):
        script = SCRIPT.read_text(encoding="utf-8")
        test = TEST.read_text(encoding="utf-8")
        self.assertIn('[ValidateSet("password", "anonymous")]', script)
        self.assertIn('[string]$AuthMethod = "password"', script)
        self.assertIn('if ($AuthMethod -eq "password")', script)
        self.assertIn('"-e", "auth_method", $AuthMethod', script)
        self.assertIn('if ($AuthMethod -eq "anonymous")', test)
        self.assertIn('SeNative.buildAnonymousAccountCfg(', test)
        self.assertIn('cfgValues[authRoot + "AuthType"] == "0"', test)
        self.assertIn('cfgValues[OfficialSoftEtherCfgSecretChecks.ACCOUNT_ROOT + "CheckServerCert"] == "true"', test)
        self.assertIn('if ($AuthMethod -eq "password") {', script)
        self.assertIn('Anonymous authentication selected; no password is requested or staged.', script)

    def test_probe_dns_callback_uses_explicit_numeric_endpoint(self):
        source = TEST.read_text(encoding="utf-8")
        self.assertIn('required("dns_ipv4")', source)
        self.assertIn("arrayOf(resolvedAddress.copyOf())", source)
        self.assertNotIn("underlay.getAllByName(requested)", source)
        self.assertNotIn("underlay.getAllByName(hostname)", source)

    def test_documentation_matches_required_ca_argument_and_dns_mapping(self):
        source = DOC.read_text(encoding="utf-8")
        self.assertIn("-CaCertificateDerPath", source)
        self.assertIn("maps that name directly to", source)
        self.assertIn("Anonymous authentication mode for VPN Gate public relays", source)
        self.assertIn("-AuthMethod anonymous", source)
        self.assertIn("certificate SAN", source)


if __name__ == "__main__":
    unittest.main()
