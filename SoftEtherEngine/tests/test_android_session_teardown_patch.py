#!/usr/bin/env python3
"""Host tests for the pinned SoftEther Android teardown patch."""
from __future__ import annotations

import importlib.util
import pathlib
import unittest

SCRIPT = pathlib.Path(__file__).resolve().parents[1] / "patches" / "apply_android_session_teardown.py"
SPEC = importlib.util.spec_from_file_location("session_teardown_patch", SCRIPT)
MODULE = importlib.util.module_from_spec(SPEC)
assert SPEC and SPEC.loader
SPEC.loader.exec_module(MODULE)


class SessionTeardownPatchTest(unittest.TestCase):
    def test_disconnect_joins_vlans_before_releasing_session_and_account(self):
        fixture = """void disconnect(void)
{
\t// Wake a pending DHCP wait in the pump thread before touching the session
\tVLanAndroidAbortDhcp(v);

\tif (v->Session != NULL)
\t{
\t\tStopSession(v->Session);
\t\tReleaseSession(v->Session);
\t\tv->Session = NULL;
\t}

\t// Safe after ReleaseSession joined the session thread (the session reads
\t// its Account copy members until termination)
\tif (v->Account != NULL)
\t{
\t\tCiFreeAccount((ACCOUNT *)v->Account);
\t\tv->Account = NULL;
\t}

\tVLanAndroidFree(v);
}"""
        patched = MODULE.patch_disconnect(fixture)
        stop = patched.index("StopSession(session)")
        vlan_free = patched.index("VLanAndroidFree(v)", stop)
        release = patched.index("ReleaseSession(session)", vlan_free)
        account_free = patched.index("CiFreeAccount(account)", release)
        self.assertLess(stop, vlan_free)
        self.assertLess(vlan_free, release)
        self.assertLess(release, account_free)
        self.assertIn("SESSION *session = v->Session", patched)

    def test_partial_start_failure_joins_vlans_before_releasing_session(self):
        fixture = """void connect(void)
{
\t\tStopSession(s);
\t\tReleaseSession(s);

\t\tCiFreeAccount(acc);
\t\tv->Account = NULL;

\t\tVLanAndroidFree(v);
}"""
        patched = MODULE.patch_connect_failure(fixture)
        stop = patched.index("StopSession(s)")
        vlan_free = patched.index("VLanAndroidFree(v)", stop)
        release = patched.index("ReleaseSession(s)", vlan_free)
        account_free = patched.index("CiFreeAccount(acc)", release)
        self.assertLess(stop, vlan_free)
        self.assertLess(vlan_free, release)
        self.assertLess(release, account_free)
        self.assertNotIn("v->Account = NULL", patched)

    def test_patch_fails_closed_when_upstream_anchor_changes(self):
        with self.assertRaises(RuntimeError):
            MODULE.patch_source("void unrelated(void) {}")


if __name__ == "__main__":
    unittest.main()
