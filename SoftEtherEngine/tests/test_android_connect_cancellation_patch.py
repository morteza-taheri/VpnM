#!/usr/bin/env python3
"""Host regression tests for the official JNI connect-cancellation patch."""
from __future__ import annotations

import importlib.util
import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
PATCH = ROOT / "patches" / "apply_android_connect_cancellation.py"
SPEC = importlib.util.spec_from_file_location("connect_cancel_patch", PATCH)
MODULE = importlib.util.module_from_spec(SPEC)
assert SPEC and SPEC.loader
SPEC.loader.exec_module(MODULE)


FIXTURE = r"""static CEDAR *cedar = NULL;
JNIEXPORT jlong JNICALL
Java_org_softether_android_SeNative_nativeConnect
{
	if (cedar == NULL || cfg_j == NULL)
	{
		return 0;
	}

	{
	}
	Free(cfg);

	// Android-bridge policy
	v = VLanAndroidNew(cedar, (mac_valid && !random_mac) ? mac : NULL);
	if (v == NULL)
	{
		return 0;
	}

	{
		char macstr[32];

		MacToStr(macstr, sizeof(macstr), v->MacAddress);
	}

	v->Account = acc;

	s = NewClientSessionEx(cedar, &option, &auth, VLanAndroidGetPacketAdapter(v), acc);

	if (s == NULL)
	{
		return 0;
	}

	v->Session = s;

	// The account-ownership reference of the desktop connection protocol:
	// NewSessionX only stores the account pointer, and ClientThread releases
	// the account-owned session reference when the session halts. Taking it
	// here keeps the reference balance so that the disconnect-side
	// ReleaseSession is the last one (double-free otherwise).
	AddRef(s->ref);

	if (!VLanAndroidStart(v))
	{
		return 0;
	}

	pthread_mutex_lock(&g_lock);
	g_v = v;
	pthread_mutex_unlock(&g_lock);

	return (jlong)v;
}"""


class NativeConnectCancellationPatchTest(unittest.TestCase):
    def test_adds_lock_free_jni_signal_and_multiple_safe_checks(self):
        patched = MODULE.patch_source(FIXTURE)
        self.assertIn("__atomic_store_n(&g_connect_cancelled, 1, __ATOMIC_RELEASE)", patched)
        self.assertIn("__atomic_store_n(&g_connect_cancelled, 0, __ATOMIC_RELEASE)", patched)
        self.assertIn("Java_org_softether_android_SeNative_nativeRequestConnectCancellation", patched)
        self.assertGreaterEqual(patched.count("SeConnectCancelled()"), 7)

    def test_partial_vlan_and_session_objects_are_unwound_in_dependency_order(self):
        patched = MODULE.patch_source(FIXTURE)
        session_cleanup = patched.index("StopSession(s);", patched.index("AddRef(s->ref)"))
        vlan_free = patched.index("VLanAndroidFree(v);", session_cleanup)
        session_release = patched.index("ReleaseSession(s);", vlan_free)
        account_free = patched.index("CiFreeAccount(acc);", session_release)
        self.assertLess(session_cleanup, vlan_free)
        self.assertLess(vlan_free, session_release)
        self.assertLess(session_release, account_free)
        self.assertNotIn("v->Account = NULL;\n\t\treturn 0;\n\t}\n\n\tpthread_mutex_lock", patched)

    def test_kotlin_forwards_cancellation_and_checks_after_native_window_reset(self):
        lifecycle = (ROOT / "android" / "kotlin" / "OfficialSoftEtherNativeSessionLifecycleImpl.kt").read_text()
        facade = (ROOT / "android" / "official-runtime-library" / "official-runtime" /
                  "src" / "main" / "java" / "org" / "softether" / "android" / "SeNative.kt").read_text()
        request = lifecycle[lifecycle.index("override fun requestCancellation()"):]
        start = lifecycle[lifecycle.index("override fun start(): Boolean"):]
        self.assertIn("SeNative.requestConnectCancellationIfLoaded()", request)
        self.assertIn("SeNative.nativeBeginConnectCancellationWindow()", start)
        begin = start.index("nativeBeginConnectCancellationWindow")
        self.assertLess(begin, start.index("if (cancellationRequested.get())", begin))
        self.assertIn("external fun nativeRequestConnectCancellation()", facade)
        self.assertIn("if (nativeLibraryLoaded) runCatching { nativeRequestConnectCancellation() }", facade)

    def test_cancellation_after_account_is_attached_unwinds_adapter_before_account(self):
        patched = MODULE.patch_source(FIXTURE)
        account_attach = patched.index("v->Account = acc;")
        cancel_guard = patched.index("if (SeConnectCancelled())", account_attach)
        adapter_free = patched.index("VLanAndroidFree(v);", cancel_guard)
        account_free = patched.index("CiFreeAccount(acc);", adapter_free)
        session_create = patched.index("s = NewClientSessionEx", cancel_guard)
        self.assertLess(account_attach, cancel_guard)
        self.assertLess(cancel_guard, adapter_free)
        self.assertLess(adapter_free, account_free)
        self.assertLess(account_free, session_create)

    def test_post_start_cancel_joins_adapter_before_releasing_session_reference(self):
        patched = MODULE.patch_source(FIXTURE)
        start = patched.index("if (!VLanAndroidStart(v))")
        cancel = patched.index("if (SeConnectCancelled())", start)
        stop = patched.index("StopSession(s);", cancel)
        adapter_free = patched.index("VLanAndroidFree(v);", stop)
        session_release = patched.index("ReleaseSession(s);", adapter_free)
        account_free = patched.index("CiFreeAccount(acc);", session_release)
        self.assertLess(stop, adapter_free)
        self.assertLess(adapter_free, session_release)
        self.assertLess(session_release, account_free)

    def test_patch_fails_closed_if_upstream_anchor_changes(self):
        with self.assertRaises(RuntimeError):
            MODULE.patch_source("static CEDAR *cedar = NULL;")


if __name__ == "__main__":
    unittest.main()
