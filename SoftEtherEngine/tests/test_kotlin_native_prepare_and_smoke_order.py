#!/usr/bin/env python3
"""Host contract tests for the run-3 Kotlin fixes (D1, D2, D3, D5).

These tests read the checked-in Kotlin sources so the CI build verifies the
fixes even before the Android instrumentation suite runs on a device.
"""
from __future__ import annotations

import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
ANDROID = ROOT / "android"
CONSUMER = ANDROID / "official-runtime-library" / "consumer"


def read(relative: str) -> str:
    return (ANDROID / relative).read_text(encoding="utf-8")


class NativePrepareOrderContractTest(unittest.TestCase):
    def test_coordinator_prepares_native_runtime_before_any_callback_install(self):
        source = read("kotlin-core/OfficialSoftEtherLifecycleCoordinator.kt")
        self.assertIn("fun prepareNativeRuntime(): Boolean", source)
        start = source[source.index("fun start(): Boolean"):source.index("fun stop(): Boolean")]
        prepare = start.index("operations.prepareNativeRuntime()")
        self.assertLess(prepare, start.index("operations.installSocketProtection()"))
        self.assertLess(prepare, start.index("operations.installDnsResolver()"))
        self.assertLess(prepare, start.index("operations.startNativeSession()"))
        failure = start[prepare:start.index("operations.installSocketProtection()")]
        self.assertIn("releaseLeaseAfterCleanFailure()", failure)

    def test_owner_wires_prepare_to_native_session(self):
        source = read("kotlin/OfficialSoftEtherAndroidSessionOwner.kt")
        interface = source[source.index("internal interface OfficialSoftEtherNativeSessionLifecycle"):]
        self.assertIn("fun prepareNativeRuntime(): Boolean", interface)
        operations = source[source.index("object : OfficialSoftEtherLifecycleOperations"):]
        self.assertIn("override fun prepareNativeRuntime(): Boolean", operations)
        self.assertIn("nativeSession.prepareNativeRuntime()", operations)
        wiring = operations.index("nativeSession.prepareNativeRuntime()")
        self.assertLess(wiring, operations.index("socketProtector.install(service)"))

    def test_native_session_prepares_before_first_native_initializer(self):
        source = read("kotlin/OfficialSoftEtherNativeSessionLifecycleImpl.kt")
        prepare = source[source.index("override fun prepareNativeRuntime()"):]
        self.assertIn("SeNative.prepareNativeRuntime(appContext)", prepare)
        self.assertIn("runtimePrepared = true", prepare)
        start = source[source.index("override fun start(): Boolean"):]
        self.assertLess(start.index("prepareNativeRuntime()"), start.index("SeNative.nativeInitMayaqua()"))
        self.assertNotIn("SeNative.ensureHamcoreInstalled(appContext)", start)
        release = source[source.index("override fun releaseRuntime()"):]
        self.assertIn("runtimePrepared = false", release)

    def test_platform_ca_roots_are_seeded_after_cedar_and_before_account_cfg(self):
        source = read("kotlin/OfficialSoftEtherNativeSessionLifecycleImpl.kt")
        start = source[source.index("override fun start(): Boolean"):]
        cedar = start.index("SeNative.nativeCreateCedar()")
        seed = start.index("SeNative.seedPlatformCaAnchors()")
        account = start.index("val cfg = accountCfgProvider()")
        self.assertLess(cedar, seed)
        self.assertLess(seed, account)
        self.assertIn("seedPlatformTrustAnchors: Boolean = true", source)
        service = read("kotlin/OfficialSoftEtherTestVpnService.kt")
        self.assertIn("seedPlatformTrustAnchors = tlsMode != TLS_MODE_INSECURE", service)

    def test_platform_ca_seed_uses_effective_default_trust_manager_fail_closed(self):
        source = read("official-runtime-library/official-runtime/src/main/java/org/softether/android/SeNative.kt")
        seed = source[source.index("fun seedPlatformCaAnchors()"):source.index("fun buildPasswordAccountCfg(")]
        self.assertIn("TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())", seed)
        self.assertIn("factory.init(null as KeyStore?)", seed)
        self.assertIn("filterIsInstance<X509TrustManager>()", seed)
        self.assertIn("trustManager.acceptedIssuers", seed)
        self.assertIn("check(anchors.isNotEmpty())", seed)
        # Platform anchors go through the shared DER/CA validation and native insertion path.
        self.assertIn("addCaAnchor(der, requireCurrentValidity = false)", seed)
        self.assertIn("nativeAddCaCert(canonicalDer) == 1", source)
        self.assertIn("check(accepted == anchors.size)", seed)
        self.assertIn("addCaAnchor(der, validateUserSelectedCa = false)", seed)
        self.assertIn("if (validateUserSelectedCa)", seed)
        self.assertIn("assume that user-installed CAs are included by the platform policy", source)
        policy = (ROOT / "TLS_SECURITY_POLICY.md").read_text(encoding="utf-8")
        self.assertIn("user-added CAs are not implicitly trusted", policy)
        self.assertIn("targets Android API 36", policy)

    def test_ca_native_insertion_is_private_and_custom_anchors_are_validated(self):
        source = read("official-runtime-library/official-runtime/src/main/java/org/softether/android/SeNative.kt")
        self.assertIn("private external fun nativeAddCaCert(der: ByteArray): Int", source)
        validator = source[source.index("fun addValidatedCaAnchor("):source.index("fun seedPlatformCaAnchors()")]
        for marker in (
            "CertificateFactory.getInstance(\"X.509\")",
            "input.available() == 0",
            "canonicalDer.contentEquals(der)",
            "certificate.basicConstraints >= 0",
            "certificate.keyUsage",
            "validateUserSelectedCa = true",
            "nativeAddCaCert(canonicalDer) == 1",
            "canonicalDer.fill(0)",
        ):
            self.assertIn(marker, validator)
        service = read("kotlin/OfficialSoftEtherTestVpnService.kt")
        self.assertIn("SeNative.addValidatedCaAnchor(caDer)", service)
        self.assertNotIn("SeNative.nativeAddCaCert(", service)
        for test_name in ("SoftEtherRealServerIntegrationTest.kt", "SoftEtherInvalidCertificateTest.kt"):
            test = (CONSUMER / "src/androidTest/java/vn/unlimit/softether/engine/consumer" / test_name).read_text(encoding="utf-8")
            self.assertIn("SeNative.addValidatedCaAnchor(caDer)", test)
            self.assertNotIn("SeNative.nativeAddCaCert(", test)

    def test_se_native_has_controlled_idempotent_load_and_hamcore_verification(self):
        source = read("official-runtime-library/official-runtime/src/main/java/org/softether/android/SeNative.kt")
        load = source[source.index("fun loadNativeLibrary()"):source.index("fun isNativeLibraryLoaded()")]
        self.assertIn("if (nativeLibraryLoaded) return", load)
        self.assertIn('System.loadLibrary("vpnm_softether_official")', load)
        self.assertIn("catch (error: UnsatisfiedLinkError)", load)
        self.assertIn("IllegalStateException", load)
        self.assertLess(load.index("System.loadLibrary"), load.index("nativeLibraryLoaded = true"))
        prepare = source[source.index("fun prepareNativeRuntime(context: Context): Boolean"):]
        self.assertLess(prepare.index("loadNativeLibrary()"), prepare.index("ensureHamcoreInstalled(context)"))
        self.assertIn("hamcore.canRead()", prepare)
        self.assertIn("nativeSetPaths(", prepare)


class SmokeButtonContractTest(unittest.TestCase):
    def test_run_button_is_assigned_before_use(self):
        source = read("official-runtime-library/consumer/src/main/java/vn/unlimit/softether/engine/consumer/MainActivity.kt")
        self.assertIn("runButton = Button(this).apply", source)
        self.assertIn("form.addView(runButton)", source)
        self.assertLess(source.index("runButton = Button(this).apply"), source.index("form.addView(runButton)"))
        self.assertNotIn('form.addView(Button(this).apply {\n            text = "Run offline JNI smoke test"', source)

    def test_smoke_test_has_concurrency_guard_and_always_restores_button(self):
        source = read("official-runtime-library/consumer/src/main/java/vn/unlimit/softether/engine/consumer/MainActivity.kt")
        start = source[source.index("private fun startSmokeTest()"):source.index("private fun addField(")]
        self.assertIn("smokeTestRunning.compareAndSet(false, true)", start)
        self.assertIn("smokeTestRunning.set(false)", start)
        self.assertIn("finally {", start)
        self.assertIn("if (::runButton.isInitialized)", start)
        self.assertIn("runButton.isEnabled = false", start)
        self.assertIn("runButton.isEnabled = true", start)

    def test_instrumentation_regression_tests_exist(self):
        smoke = CONSUMER / "src/androidTest/java/vn/unlimit/softether/engine/consumer/MainActivitySmokeButtonTest.kt"
        self.assertTrue(smoke.is_file())
        smoke_text = smoke.read_text(encoding="utf-8")
        self.assertIn("startActivitySync", smoke_text)
        self.assertIn("button.performClick()", smoke_text)
        self.assertIn("Offline test finished: PASS", smoke_text)

        start_order = CONSUMER / "src/androidTest/java/vn/unlimit/softether/engine/consumer/OfficialSoftEtherNativeStartOrderTest.kt"
        self.assertTrue(start_order.is_file())
        order_text = start_order.read_text(encoding="utf-8")
        self.assertIn("prepareNativeRuntimeLoadsLibraryAndHamcoreBeforeCallbackInstall", order_text)
        self.assertIn("runUnreachableStartPathForInstrumentation", order_text)
        service = read("kotlin/OfficialSoftEtherTestVpnService.kt")
        self.assertIn("fun runUnreachableStartPathForInstrumentation(", service)
        self.assertIn("OfficialSoftEtherAndroidSessionOwner(", service)


class PasswordSecretFieldContractTest(unittest.TestCase):
    def test_integration_test_checks_sensitive_fields_not_whole_cfg(self):
        source = (CONSUMER / "src/androidTest/java/vn/unlimit/softether/engine/consumer/"
                  "SoftEtherRealServerIntegrationTest.kt").read_text(encoding="utf-8")
        self.assertIn("OfficialSoftEtherCfgSecretChecks.passwordLeakViolations(", source)
        self.assertNotIn("!cfg.contains(password)", source)
        self.assertNotIn("cfg.contains(password)", source)
        smoke = read("official-runtime-library/official-runtime/src/main/java/org/softether/android/SeNative.kt")
        self.assertIn("OfficialSoftEtherCfgSecretChecks.passwordLeakViolations(", smoke)
        self.assertNotIn("!mappedCfg.contains(smokePassword)", smoke)

    def test_secret_checks_are_compiled_into_the_runtime_library(self):
        build = (ANDROID / "official-runtime-library" / "official-runtime" / "build.gradle").read_text(encoding="utf-8")
        self.assertIn("**/OfficialSoftEtherCfgSecretChecks.kt", build)
        helper = (ANDROID / "kotlin-core" / "OfficialSoftEtherCfgSecretChecks.kt").read_text(encoding="utf-8")
        for marker in (
            "HashedPassword contains the plaintext password",
            "EncryptedPassword must be 0 for hashed-password authentication",
            "HashedPassword decodes to the plaintext password",
            "HashedPassword is not valid Base64",
            "OFFICIAL_HASH_SIZE = 20",
        ):
            self.assertIn(marker, helper)
        self.assertIn("object OfficialSoftEtherCfgSecretChecks", helper)

    def test_secret_field_tests_cover_short_long_and_substring_passwords(self):
        tests = (ANDROID / "dns-tests" / "src" / "test" / "kotlin" / "vn" / "unlimit" / "softether" /
                 "engine" / "OfficialSoftEtherCfgSecretChecksTest.kt").read_text(encoding="utf-8")
        for name in (
            "shortPasswordSharedWithUsernameAndHostnameIsNotReported",
            "longPasswordIsNotReported",
            "passwordThatIsSubstringOfUsernameAndHubIsNotReported",
            "passwordThatContainsTheUsernameIsNotReported",
            "hashedPasswordEqualToPlaintextBase64IsRejected",
            "encryptedPasswordFieldContainingPlaintextIsRejected",
        ):
            self.assertIn(name, tests)


class TlsVerificationContractTest(unittest.TestCase):
    def test_acceptance_test_enables_server_certificate_verification(self):
        source = (CONSUMER / "src/androidTest/java/vn/unlimit/softether/engine/consumer/"
                  "SoftEtherRealServerIntegrationTest.kt").read_text(encoding="utf-8")
        self.assertNotIn("checkServerCert = false", source)
        self.assertIn("checkServerCert = true", source)
        self.assertIn('args.getString("tls_trust_source")', source)
        self.assertIn('trustSource == "custom-ca" || trustSource == "platform"', source)
        self.assertIn('caBase64.isBlank()', source)
        self.assertIn("SeNative.addValidatedCaAnchor(caDer)", source)
        self.assertIn('== "true"', source)
        for path in (ANDROID / "kotlin").rglob("*.kt"):
            text = path.read_text(encoding="utf-8")
            self.assertNotIn("X509TrustManager", text, str(path))
            self.assertNotIn("checkServerTrusted", text, str(path))

    def test_negative_certificate_test_exists(self):
        negative = CONSUMER / "src/androidTest/java/vn/unlimit/softether/engine/consumer/SoftEtherInvalidCertificateTest.kt"
        self.assertTrue(negative.is_file())
        source = negative.read_text(encoding="utf-8")
        self.assertIn("checkServerCert = true", source)
        self.assertIn("rejectsCertificateOutsidePlatformTrustStoreWhenNoCustomAnchorIsInstalled", source)
        self.assertIn("SeNative.seedPlatformCaAnchors()", source)
        self.assertIn('cfgValues["AccountDatabase/Account0/AddDefaultCA"] == "false"', source)
        self.assertIn("rejectsHostnameMismatchWhenCertificateChainIsTrusted", source)
        self.assertIn("runCertificateRejectionProbe(installTrustAnchor = false)", source)
        self.assertIn("runCertificateRejectionProbe(installTrustAnchor = true)", source)
        self.assertIn("TLS verification should have rejected", source)
        self.assertIn("expectedNativeError = if (installTrustAnchor) 149 else 85", source)
        self.assertIn("assertEquals(", source)
        self.assertIn("assumeTrue", source)
        self.assertIn("if (installTrustAnchor)", source)

    def test_service_uses_certificate_verification(self):
        service = read("kotlin/OfficialSoftEtherTestVpnService.kt")
        self.assertIn("checkServerCert = true", service)
        self.assertNotIn("checkServerCert = false", service)


if __name__ == "__main__":
    unittest.main()
