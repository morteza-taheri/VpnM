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


if __name__ == "__main__":
    unittest.main()
