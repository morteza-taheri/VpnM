#!/usr/bin/env python3
"""Regression tests for the pinned disposable upstream preparation pipeline."""
from __future__ import annotations

import importlib.util
import pathlib
import subprocess
import tempfile
import unittest


ROOT = pathlib.Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "SoftEtherEngine/patches/prepare_android_runtime_source.py"
SPEC = importlib.util.spec_from_file_location("prepare_android_runtime_source", SCRIPT)
MODULE = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
SPEC.loader.exec_module(MODULE)


class PrepareOfficialRuntimeSourceTests(unittest.TestCase):
    def test_lock_contains_exact_official_commit(self):
        self.assertEqual(
            MODULE.pinned_commit(ROOT),
            "5be682bda753b65a24b9ee87edf336a105a9a87a",
        )

    def test_every_declared_patcher_exists(self):
        patches = ROOT / "SoftEtherEngine/patches"
        for filename, _ in MODULE.PATCH_STEPS:
            with self.subTest(patcher=filename):
                self.assertTrue((patches / filename).is_file())
        verifier = ROOT / "SoftEtherEngine/tests/verify_android_tls_keylog_absent.py"
        self.assertTrue(verifier.is_file())
        self.assertIn("verify_android_tls_keylog_absent.py", SCRIPT.read_text(encoding="utf-8"))

    def test_patch_order_preserves_dependency_and_lifecycle_order(self):
        names = [name for name, _ in MODULE.PATCH_STEPS]
        self.assertLess(names.index("apply_android_api24_compat.py"),
                        names.index("apply_android_socket_protector.py"))
        self.assertLess(names.index("apply_android_socket_protector.py"),
                        names.index("apply_android_session_teardown.py"))
        self.assertLess(names.index("apply_android_session_teardown.py"),
                        names.index("apply_android_tun_fd_validation.py"))
        self.assertLess(names.index("apply_android_tun_fd_validation.py"),
                        names.index("apply_android_packet_pump.py"))
        self.assertLess(names.index("apply_android_packet_pump.py"),
                        names.index("apply_android_cfg_no_banner.py"))
        self.assertLess(names.index("apply_android_cfg_no_banner.py"),
                        names.index("apply_android_runtime_lifecycle.py"))
        self.assertLess(names.index("apply_android_connect_cancellation.py"),
                        names.index("apply_android_dhcp_fix.py"))
        self.assertLess(names.index("apply_android_dhcp_fix.py"),
                        names.index("apply_android_native_cleanup_diagnostics.py"))

    def test_dirty_source_status_is_visible_to_the_preparation_guard(self):
        with tempfile.TemporaryDirectory() as temp:
            source = pathlib.Path(temp) / "source"
            source.mkdir()
            subprocess.run(["git", "init", str(source)], check=True,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            subprocess.run(["git", "-C", str(source), "config", "user.email", "test@example.invalid"], check=True)
            subprocess.run(["git", "-C", str(source), "config", "user.name", "Test"], check=True)
            (source / "README").write_text("pinned baseline", encoding="utf-8")
            subprocess.run(["git", "-C", str(source), "add", "README"], check=True)
            subprocess.run(["git", "-C", str(source), "commit", "-m", "baseline"],
                           check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            (source / "untracked.patch").write_text("unreviewed edit", encoding="utf-8")
            self.assertIn("untracked.patch", MODULE.source_status(source))

    def test_wrong_source_revision_is_rejected_before_output_is_touched(self):
        with tempfile.TemporaryDirectory() as temp:
            temp_root = pathlib.Path(temp)
            source = temp_root / "source"
            output = temp_root / "generated"
            source.mkdir()
            output.mkdir()
            sentinel = output / "keep.txt"
            sentinel.write_text("do not delete", encoding="utf-8")
            subprocess.run(["git", "init", str(source)], check=True,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            subprocess.run(["git", "-C", str(source), "config", "user.email", "test@example.invalid"], check=True)
            subprocess.run(["git", "-C", str(source), "config", "user.name", "Test"], check=True)
            (source / "README").write_text("wrong revision", encoding="utf-8")
            subprocess.run(["git", "-C", str(source), "add", "README"], check=True)
            subprocess.run(["git", "-C", str(source), "commit", "-m", "wrong revision"],
                           check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

            with self.assertRaisesRegex(RuntimeError, "upstream pin mismatch"):
                MODULE.prepare(source, output, ROOT, "python3")
            self.assertEqual(sentinel.read_text(encoding="utf-8"), "do not delete")

    def test_native_cmake_uses_vpnm_owned_jni_target(self):
        cmake = (ROOT / "SoftEtherEngine/android/official-runtime/CMakeLists.txt").read_text(encoding="utf-8")
        self.assertIn('add_library(vpnm_softether_official SHARED', cmake)
        self.assertIn('set_target_properties(vpnm_softether_official', cmake)
        self.assertIn('SE_UPSTREAM_ROOT', cmake)
        self.assertIn('vpnm_socket_protector_jni.c', cmake)
        self.assertIn('vpnm_dns_resolver_jni.c', cmake)

    def test_gradle_library_builds_native_source_instead_of_prebuilt_jni_libs(self):
        gradle = (ROOT / "SoftEtherEngine/android/official-runtime-library/official-runtime/build.gradle").read_text(encoding="utf-8")
        self.assertIn("externalNativeBuild", gradle)
        self.assertIn("prepareOfficialSoftEtherSource", gradle)
        self.assertIn("prepare_android_runtime_source.py", gradle)
        self.assertIn("jniLibs.srcDirs = []", gradle)
        self.assertIn("SoftEtherEngine/upstream", gradle)

    def test_hamcore_is_a_gradle_generated_library_asset(self):
        gradle = (ROOT / "SoftEtherEngine/android/official-runtime-library/official-runtime/build.gradle").read_text(encoding="utf-8")
        script = ROOT / "SoftEtherEngine/patches/prepare_android_hamcore_asset.py"
        self.assertTrue(script.is_file())
        self.assertIn("prepareOfficialHamcoreAsset", gradle)
        self.assertIn("prepare_android_hamcore_asset.py", gradle)
        self.assertIn("generated/softether-assets", gradle)
        self.assertIn("assets.srcDirs", gradle)
        source = script.read_text(encoding="utf-8")
        self.assertIn("--target", source)
        self.assertIn("hamcorebuilder", source)
        self.assertIn("--manifest-output", source)
        self.assertIn("upstream_commit", source)
        self.assertIn("sha256", source)
        preparation_source = SCRIPT.read_text(encoding="utf-8")
        self.assertIn("AUTHORS.TXT", preparation_source)
        self.assertIn("authors.txt", preparation_source)

    def test_runtime_aar_does_not_register_a_competing_vpn_service(self):
        library_manifest = (ROOT / "SoftEtherEngine/android/official-runtime-library/official-runtime/src/main/AndroidManifest.xml").read_text(encoding="utf-8")
        consumer_manifest = (ROOT / "SoftEtherEngine/android/official-runtime-library/consumer/src/main/AndroidManifest.xml").read_text(encoding="utf-8")
        self.assertNotIn("OfficialSoftEtherTestVpnService", library_manifest)
        self.assertIn("OfficialSoftEtherTestVpnService", consumer_manifest)


    def test_android_jni_attach_uses_android_jni_env_pointer_type(self):
        source = (ROOT / "SoftEtherEngine/android/vpnm_dns_resolver_jni.c").read_text(encoding="utf-8")
        self.assertIn("GetEnv(resolver->vm, (void **)&env", source)
        self.assertIn("resolver->vm, (JNIEnv **)&env, NULL", source)
        self.assertNotIn("resolver->vm, (void **)&env, NULL", source)


    def test_production_socket_protector_uses_android_jni_env_pointer_type(self):
        source = (ROOT / "SoftEtherClient/src/main/cpp/jni/softether_jni.c").read_text(encoding="utf-8")
        self.assertIn("GetEnv(p->vm, (void**)&env", source)
        self.assertIn("AttachCurrentThread(p->vm, (JNIEnv**)&env, NULL)", source)
        self.assertNotIn("AttachCurrentThread(p->vm, (void**)&env, NULL)", source)


if __name__ == "__main__":
    unittest.main()
