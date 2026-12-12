#!/usr/bin/env python3
"""Host tests for split Mayaqua/Cedar initialization and partial cleanup."""
from __future__ import annotations

import importlib.util
import pathlib
import unittest

SCRIPT = pathlib.Path(__file__).resolve().parents[1] / "patches" / "apply_android_runtime_lifecycle.py"
SPEC = importlib.util.spec_from_file_location("runtime_lifecycle_patch", SCRIPT)
MODULE = importlib.util.module_from_spec(SPEC)
assert SPEC and SPEC.loader
SPEC.loader.exec_module(MODULE)


class RuntimeLifecyclePatchTest(unittest.TestCase):
    def fixture(self):
        return """static CEDAR *cedar = NULL;
void Java_org_softether_android_SeNative_nativeInitMayaqua(void)
{
\t(void)env; (void)thiz;
\tif (cedar != NULL) return;
\tDebug("init-step: begin Mayaqua");
#ifdef SE_DEBUG_LOG
\tInitMayaqua(false, true, 1, argv);
#else
\tInitMayaqua(false, false, 1, argv);
#endif
\tDebug("init-step: Mayaqua complete");
}
void Java_org_softether_android_SeNative_nativeInitCedar(void)
{
\t(void)env; (void)thiz;
\tDebug("init-step: begin Cedar");
\tInitCedar();
\tDebug("init-step: Cedar complete");
}
void Java_org_softether_android_SeNative_nativeCreateCedar(void)
{
\t(void)env; (void)thiz;
\tDebug("init-step: begin NewCedar");
\tcedar = NewCedar(NULL, NULL);
\tDebug("init-step: NewCedar complete");
}
void Java_org_softether_android_SeNative_nativeRelease(void)
{
\tif (cedar == NULL)
\t{
\t\treturn;
\t}

\tReleaseCedar(cedar);
\tcedar = NULL;

\tFreeCedar();
\tFreeMayaqua();
}"""

    def test_tracks_each_initialized_subsystem(self):
        patched = MODULE.patch_source(self.fixture())
        self.assertIn("static bool g_mayaqua_initialized = false;", patched)
        self.assertIn("static bool g_cedar_initialized = false;", patched)
        self.assertIn("if (g_mayaqua_initialized) return;", patched)
        self.assertIn("if (!g_mayaqua_initialized || g_cedar_initialized) return;", patched)
        self.assertIn("if (!g_cedar_initialized || cedar != NULL) return;", patched)

    def test_release_unwinds_partial_mayaqua_initialization(self):
        patched = MODULE.patch_source(self.fixture())
        release = patched[patched.index("void Java_org_softether_android_SeNative_nativeRelease"):]
        self.assertIn("if (g_mayaqua_initialized)", release)
        self.assertIn("FreeMayaqua();", release)
        self.assertIn("g_mayaqua_initialized = false;", release)
        self.assertNotIn("if (cedar == NULL)", release)

    def test_release_orders_cedar_before_mayaqua_and_is_repeat_safe(self):
        patched = MODULE.patch_source(self.fixture())
        release = patched[patched.index("void Java_org_softether_android_SeNative_nativeRelease"):]
        self.assertLess(release.index("FreeCedar();"), release.index("FreeMayaqua();"))
        self.assertIn("g_cedar_initialized = false;", release)
        self.assertIn("g_mayaqua_initialized = false;", release)

    def test_patch_fails_closed_on_unexpected_upstream_source(self):
        with self.assertRaises(RuntimeError):
            MODULE.patch_source("static CEDAR *cedar = NULL;")

if __name__ == "__main__":
    unittest.main()
