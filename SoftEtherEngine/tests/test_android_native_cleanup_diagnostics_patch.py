#!/usr/bin/env python3
"""Guards the observation-only native cleanup diagnostics patch."""
from __future__ import annotations

import importlib.util
import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "patches" / "apply_android_native_cleanup_diagnostics.py"
SPEC = importlib.util.spec_from_file_location("cleanup_diag_patch", SCRIPT)
MODULE = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
SPEC.loader.exec_module(MODULE)

JNI_FIXTURE = """static CEDAR *cedar = NULL;

JNIEXPORT void JNICALL
Java_org_softether_android_SeNative_nativeRelease(JNIEnv *env, jobject thiz)
{
\tif (cedar != NULL)
\t{
\t\tReleaseCedar(cedar);
\t\tcedar = NULL;
\t}

\t// InitMayaqua and InitCedar are separate JNI calls. A failure between
\t// them must still unwind every successfully initialized subsystem.
\tif (g_cedar_initialized)
\t{
\t\tFreeCedar();
\t\tg_cedar_initialized = false;
\t}
\tif (g_mayaqua_initialized)
\t{
\t\tFreeMayaqua();
\t\tg_mayaqua_initialized = false;
\t}
}

JNIEXPORT jlong JNICALL
Java_org_softether_android_SeNative_nativeConnect(JNIEnv *env, jobject thiz, jstring cfg_j,
\tjboolean reuse_iface)
{
\tif (cedar == NULL || cfg_j == NULL || SeConnectCancelled())
\t{
\t\treturn 0;
\t}

\t{
\t\tif (!SeCfgLoadAccount(cfg, &acc, &n))
\t\t{
\t\t\tDebug("connect: CFG account text required");

\t\t\tFree(cfg);

\t\t\treturn 0;
\t\t}
\t}

\tv = VLanAndroidNew(cedar, (mac_valid && !random_mac) ? mac : NULL);
\tif (v == NULL)
\t{
\t\tDebug("connect: vlan new failed");

\t\tCiFreeAccount(acc);

\t\treturn 0;
\t}

\ts = NewClientSessionEx(cedar, &option, &auth, VLanAndroidGetPacketAdapter(v), acc);
\tif (s == NULL)
\t{
\t\tDebug("connect: session failed");

\t\tCiFreeAccount(acc);
\t\tv->Account = NULL;

\t\tVLanAndroidFree(v);

\t\treturn 0;
\t}

\tif (!VLanAndroidStart(v))
\t{
\t\tDebug("connect: vlan start failed");

\t\tStopSession(s);
\t\tVLanAndroidFree(v);

\t\tReleaseSession(s);
\t\tCiFreeAccount(acc);

\t\treturn 0;
\t}

\tif (SeConnectCancelled())
\t{
\t\tStopSession(s);
\t\tVLanAndroidFree(v);
\t\tReleaseSession(s);
\t\tCiFreeAccount(acc);
\t\treturn 0;
\t}

\tif (SeConnectCancelled())
\t{
\t\tStopSession(s);
\t\tVLanAndroidFree(v);
\t\tReleaseSession(s);
\t\tCiFreeAccount(acc);
\t\treturn 0;
\t}

\tpthread_mutex_lock(&g_lock);
\tg_v = v;
\tpthread_mutex_unlock(&g_lock);

\treturn (jlong)v;
}
"""

KERNEL_FIXTURE = """void FreeThreading()
{
\twhile (true)
\t{
\t\tif (Count(thread_count) == 0)
\t\t{
\t\t\tbreak;
\t\t}

\t\tSleepThread(25);
\t}

\tDeleteCounter(current_num_thread);
\tcurrent_num_thread = NULL;
}
"""

NETWORK_FIXTURE = """void FreeWaitThread()
{
\tLockList(WaitThreadList);
\t{
\t\tnum = LIST_NUM(WaitThreadList);
\t\tthreads = ToArray(WaitThreadList);
\t\tDeleteAll(WaitThreadList);
\t}
\tUnlockList(WaitThreadList);

\tfor (i = 0; i < num; i++)
\t{
\t\tTHREAD *t = threads[i];
\t\tWaitThread(t, INFINITE);
\t\tReleaseThread(t);
\t}

\tReleaseList(WaitThreadList);
\tWaitThreadList = NULL;
}
"""

VLAN_FIXTURE = """VLAN_ANDROID *VLanAndroidNew(CEDAR *cedar, const UCHAR *mac_address)
{
\tv = ZeroMalloc(sizeof(VLAN_ANDROID));

\tv->TunFd = -1;

\tNewTubePair(&v->DhcpHaltTube, &v->DhcpHaltPeer, 0);

\treturn v;
}

void VLanAndroidFree(VLAN_ANDROID *v)
{
\tif (v == NULL)
\t{
\t\treturn;
\t}

\tFree(v->ErrorMsg);

\tFree(v);
}

bool VLanAndroidStart(VLAN_ANDROID *v)
{
\tv->Thread = NewThread(VLanAndroidThread, v);

\treturn true;
}
"""


class NativeCleanupDiagnosticsPatchTest(unittest.TestCase):
    def test_release_stages_are_logged_in_order(self):
        patched = MODULE.patch_jni(JNI_FIXTURE)
        stages = [
            "NATIVE_RELEASE_BEGIN", "NATIVE_RELEASE_CEDAR_BEGIN",
            "NATIVE_RELEASE_CEDAR_END", "NATIVE_FREE_CEDAR_BEGIN",
            "NATIVE_FREE_CEDAR_END", "NATIVE_FREE_MAYAQUA_BEGIN",
            "NATIVE_FREE_MAYAQUA_END", "NATIVE_RELEASE_COMPLETE",
        ]
        positions = [patched.index(stage) for stage in stages]
        self.assertEqual(positions, sorted(positions))

    def test_release_order_and_calls_are_unchanged(self):
        patched = MODULE.patch_jni(JNI_FIXTURE)
        self.assertLess(patched.index("ReleaseCedar(cedar);"), patched.index("FreeCedar();"))
        self.assertLess(patched.index("FreeCedar();"), patched.index("FreeMayaqua();"))
        for call in ("ReleaseCedar(cedar);", "FreeCedar();", "FreeMayaqua();",
                     "StopSession(s);", "VLanAndroidFree(v);", "ReleaseSession(s);"):
            self.assertIn(call, patched)

    def test_diagnostics_are_compile_time_gated(self):
        for patched in (MODULE.patch_jni(JNI_FIXTURE), MODULE.patch_kernel(KERNEL_FIXTURE),
                        MODULE.patch_network(NETWORK_FIXTURE), MODULE.patch_vlandroid(VLAN_FIXTURE)):
            self.assertIn("#ifdef VPNM_NATIVE_CLEANUP_DIAGNOSTICS", patched)
            self.assertIn("#define VPNM_CLEANUP_DIAG(...) ((void)0)", patched)

    def test_connect_failure_evidence_is_logged(self):
        patched = MODULE.patch_jni(JNI_FIXTURE)
        for marker in ("NATIVE_CONNECT_CFG_PARSE", "NATIVE_CONNECT_VLAN_NEW_END",
                       "NATIVE_CONNECT_SESSION_NEW_END", "NATIVE_CONNECT_STOP_SESSION_BEGIN",
                       "NATIVE_CONNECT_VLAN_FREE_BEGIN", "NATIVE_CONNECT_RELEASE_SESSION_BEGIN"):
            self.assertIn(marker, patched)

    def test_free_threading_wait_is_periodic_and_observational(self):
        patched = MODULE.patch_kernel(KERNEL_FIXTURE)
        self.assertIn("FREE_THREADING_WAIT_BEGIN", patched)
        self.assertIn("FREE_THREADING_WAIT_TICK", patched)
        self.assertIn("FREE_THREADING_WAIT_END", patched)
        self.assertIn("FREE_THREADING_EXIT", patched)
        self.assertIn("SleepThread(25);", patched)
        self.assertIn("Count(thread_count) == 0", patched)

    def test_free_wait_thread_begin_wait_and_end_are_logged(self):
        patched = MODULE.patch_network(NETWORK_FIXTURE)
        for marker in ("FREE_WAIT_THREAD_BEGIN", "FREE_WAIT_THREAD_WAIT_BEGIN",
                       "FREE_WAIT_THREAD_WAIT_END", "FREE_WAIT_THREAD_END"):
            self.assertIn(marker, patched)
        self.assertIn("WaitThread(t, INFINITE);", patched)

    def test_vlan_worker_evidence_is_logged(self):
        patched = MODULE.patch_vlandroid(VLAN_FIXTURE)
        for marker in ("VLAN_NEW_BEGIN", "VLAN_NEW_END", "VLAN_FREE_ENTER",
                       "VLAN_FREE_END", "VLAN_START_END"):
            self.assertIn(marker, patched)

    def test_patch_fails_closed_on_unexpected_source(self):
        with self.assertRaises(RuntimeError):
            MODULE.patch_jni("static CEDAR *cedar = NULL;")
        with self.assertRaises(RuntimeError):
            MODULE.patch_kernel("void unrelated(void) {}")
        with self.assertRaises(RuntimeError):
            MODULE.patch_network("void unrelated(void) {}")
        with self.assertRaises(RuntimeError):
            MODULE.patch_vlandroid("void unrelated(void) {}")


if __name__ == "__main__":
    unittest.main()
