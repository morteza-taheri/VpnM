#!/usr/bin/env python3
"""Fix the official Android VLan/SESSION teardown order in a disposable checkout.

StopSession joins Cedar's client thread, but it does not join VLanAndroidThread.
VLanAndroidFree sets the VLan halt flag and joins its pump/IPv6 workers. The
SESSION and its PacketAdapter (whose Param points at VLAN_ANDROID) must remain
alive until those VLan workers have exited. Only then may ReleaseSession free
the SESSION/PacketAdapter, followed by the separately-owned ACCOUNT.

The Kotlin lifecycle contract also requires nativeDisconnect() to return a
Boolean. JNI does not encode the return type in the exported method name, so
the native signature must match the Kotlin declaration exactly.
"""
from __future__ import annotations

import argparse
import pathlib
import sys


def replace_exactly_once(source: str, old: str, new: str, label: str) -> str:
    count = source.count(old)
    if count != 1:
        raise RuntimeError(f"{label}: expected exactly one anchor, found {count}")
    return source.replace(old, new, 1)


def patch_connect_failure(source: str) -> str:
    # Startup failure after VLanAndroidStart() partially created its worker:
    # keep SESSION/PacketAdapter alive until VLanAndroidFree() joins that worker.
    return replace_exactly_once(
        source,
        """\t\tStopSession(s);
\t\tReleaseSession(s);

\t\tCiFreeAccount(acc);
\t\tv->Account = NULL;

\t\tVLanAndroidFree(v);""",
        """\t\tStopSession(s);
\t\tVLanAndroidFree(v);

\t\tReleaseSession(s);
\t\tCiFreeAccount(acc);""",
        "nativeConnect VLan-start failure teardown",
    )


def patch_disconnect(source: str) -> str:
    # Normal disconnect uses the same dependency order. Keep g_lock held as in
    # upstream so getters cannot observe a half-destroyed bridge; g_v is cleared
    # before teardown, making duplicate disconnect calls harmless.
    source = replace_exactly_once(
        source,
        """\t// Wake a pending DHCP wait in the pump thread before touching the session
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

\tVLanAndroidFree(v);""",
        """\t// Keep the SESSION and its PacketAdapter alive until the VLan pump and
\t// IPv6 gate have been stopped and joined. The PacketAdapter's Param points
\t// at v, and VLanAndroidThread reads both v and SESSION while it exits.
\tVLanAndroidAbortDhcp(v);

\t{
\t\tSESSION *session = v->Session;
\t\tACCOUNT *account = (ACCOUNT *)v->Account;

\t\tif (session != NULL)
\t\t{
\t\t\tStopSession(session);
\t\t}

\t\t// Sets v->Halt, wakes DHCP, joins VLan/IPv6 workers, then frees v.
\t\t// Do not ReleaseSession before this barrier.
\t\tVLanAndroidFree(v);

\t\tif (session != NULL)
\t\t{
\t\t\tReleaseSession(session);
\t\t}

\t\tif (account != NULL)
\t\t{
\t\t\tCiFreeAccount(account);
\t\t}
\t}""",
        "nativeDisconnect VLan/SESSION teardown",
    )

    # Match the Kotlin declaration: external fun nativeDisconnect(handle): Boolean.
    signature = "JNIEXPORT void JNICALL\nJava_org_softether_android_SeNative_nativeDisconnect"
    source = replace_exactly_once(
        source,
        signature,
        "JNIEXPORT jboolean JNICALL\nJava_org_softether_android_SeNative_nativeDisconnect",
        "nativeDisconnect JNI return type",
    )

    start = source.index("JNIEXPORT jboolean JNICALL\nJava_org_softether_android_SeNative_nativeDisconnect")
    end_marker = source.find("\n}", start)
    if end_marker < 0:
        raise RuntimeError("nativeDisconnect JNI function terminator not found")
    end = end_marker + 2
    if source[end:end + 1] == "\n":
        end += 1
    function = source[start:end]
    function = replace_exactly_once(
        function,
        """\t\tpthread_mutex_unlock(&g_lock);

\t\treturn;""",
        """\t\tpthread_mutex_unlock(&g_lock);

\t\t// No matching live handle remains: the idempotent stop is complete.
\t\treturn JNI_TRUE;""",
        "nativeDisconnect idempotent return",
    )
    function = replace_exactly_once(
        function,
        """\tpthread_mutex_unlock(&g_lock);
}""",
        """\tpthread_mutex_unlock(&g_lock);

\t// StopSession and VLanAndroidFree have synchronously joined their workers.
\treturn JNI_TRUE;
}""",
        "nativeDisconnect successful return",
    )
    return source[:start] + function + source[end:]


def patch_source(source: str) -> str:
    return patch_disconnect(patch_connect_failure(source))


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--upstream", required=True, type=pathlib.Path)
    args = parser.parse_args()
    jni = (args.upstream.resolve() / "SoftEtherVPN-Android" /
           "app" / "src" / "main" / "cpp" / "se_jni.c")
    if not jni.is_file():
        raise RuntimeError(f"official Android JNI source not found: {jni}")
    source = jni.read_text(encoding="utf-8")
    patched = patch_source(source)
    jni.write_text(patched, encoding="utf-8", newline="")
    print("Applied VpnM Android VLan-before-SESSION teardown and Boolean JNI result.")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
