#!/usr/bin/env python3
"""Guard the Kotlin facade against skipping cleanup after partial native init."""
from pathlib import Path
import unittest

SOURCE = Path(__file__).resolve().parents[1] / "android" / "official-runtime-library" / "official-runtime" / "src" / "main" / "java" / "org" / "softether" / "android" / "SeNative.kt"


class KotlinPartialCleanupTest(unittest.TestCase):
    def test_cleanup_is_armed_before_first_native_initializer(self):
        source = SOURCE.read_text(encoding="utf-8")
        self.assertIn("var releaseRequired = false", source)
        armed = source.index("releaseRequired = true")
        init = source.index("nativeInitMayaqua()", armed)
        self.assertLess(armed, init)

    def test_finally_releases_when_any_native_init_stage_was_attempted(self):
        source = SOURCE.read_text(encoding="utf-8")
        finally_block = source[source.index("        } finally {"):]
        self.assertIn("if (releaseRequired)", finally_block)
        self.assertIn("nativeRelease()", finally_block)
        self.assertNotIn("if (initialized)", finally_block)


    def test_injected_failure_hook_is_after_mayaqua_and_before_cedar(self):
        source = SOURCE.read_text(encoding="utf-8")
        mayaqua = source.index("            nativeInitMayaqua()")
        injection = source.index("            afterMayaquaInitialized()")
        cedar = source.index("            nativeInitCedar()", injection)
        self.assertLess(mayaqua, injection)
        self.assertLess(injection, cedar)

    def test_release_completion_marker_is_after_native_release(self):
        source = SOURCE.read_text(encoding="utf-8")
        finally_block = source[source.index("        } finally {"):]
        release = finally_block.index("nativeRelease()")
        marker = finally_block.index('stage("Native runtime release completed.")')
        self.assertLess(release, marker)


    def test_native_connect_handle_is_treated_as_opaque_pointer(self):
        path = Path(__file__).resolve().parents[1] / "android" / "kotlin" / "OfficialSoftEtherNativeSessionLifecycleImpl.kt"
        source = path.read_text(encoding="utf-8")
        self.assertIn("val handleValid = handle != 0L", source)
        self.assertIn("if (!handleValid) return@synchronized false", source)
        self.assertIn("handleHex=${java.lang.Long.toHexString(handle)}", source)
        self.assertNotIn("handle > 0L", source)
        self.assertNotIn("handle <= 0L", source)


if __name__ == "__main__":
    unittest.main()
