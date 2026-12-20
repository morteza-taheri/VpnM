#!/usr/bin/env python3
"""Add compile-time-gated staged diagnostics for SoftEther native cleanup.

This patch is observation-only. It never changes teardown order, thread
behavior, ownership, timeout values, or the JNI contract. The log calls are
compiled out unless VPNM_NATIVE_CLEANUP_DIAGNOSTICS is defined by the build.
"""
from __future__ import annotations

import argparse
import pathlib
import sys

MACRO = """#ifndef VPNM_CLEANUP_DIAG
#ifdef VPNM_NATIVE_CLEANUP_DIAGNOSTICS
#if defined(UNIX_ANDROID) || defined(__ANDROID__)
#include <android/log.h>
#define VPNM_CLEANUP_DIAG(fmt, ...) __android_log_print(ANDROID_LOG_INFO, "VpnMSoftEtherCleanupDiag", fmt, ##__VA_ARGS__)
#else
#define VPNM_CLEANUP_DIAG(...) ((void)0)
#endif
#else
#define VPNM_CLEANUP_DIAG(...) ((void)0)
#endif
#endif

"""


def read_source(path: pathlib.Path) -> tuple[str, bool]:
    crlf = b"\r\n" in path.read_bytes()
    return path.read_text(encoding="utf-8"), crlf


def write_source(path: pathlib.Path, source: str, crlf: bool) -> None:
    if crlf:
        source = source.replace("\n", "\r\n")
    path.write_text(source, encoding="utf-8", newline="")


def once(source: str, old: str, new: str, label: str) -> str:
    count = source.count(old)
    if count != 1:
        raise RuntimeError(f"{label}: expected exactly one anchor, found {count}")
    return source.replace(old, new, 1)


def exactly(source: str, old: str, new: str, label: str, expected: int) -> str:
    count = source.count(old)
    if count != expected:
        raise RuntimeError(f"{label}: expected {expected} anchors, found {count}")
    return source.replace(old, new)


def patch_jni(source: str) -> str:
    source = once(
        source,
        "static CEDAR *cedar = NULL;",
        "static CEDAR *cedar = NULL;\n\n" + MACRO,
        "jni diagnostic macro",
    )

    source = once(
        source,
        """JNIEXPORT void JNICALL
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
}""",
        """JNIEXPORT void JNICALL
Java_org_softether_android_SeNative_nativeRelease(JNIEnv *env, jobject thiz)
{
\tVPNM_CLEANUP_DIAG("NATIVE_RELEASE_BEGIN tid=%u", ThreadId());
\tif (cedar != NULL)
\t{
\t\tVPNM_CLEANUP_DIAG("NATIVE_RELEASE_CEDAR_BEGIN tid=%u", ThreadId());
\t\tReleaseCedar(cedar);
\t\tcedar = NULL;
\t\tVPNM_CLEANUP_DIAG("NATIVE_RELEASE_CEDAR_END tid=%u", ThreadId());
\t}

\t// InitMayaqua and InitCedar are separate JNI calls. A failure between
\t// them must still unwind every successfully initialized subsystem.
\tif (g_cedar_initialized)
\t{
\t\tVPNM_CLEANUP_DIAG("NATIVE_FREE_CEDAR_BEGIN tid=%u", ThreadId());
\t\tFreeCedar();
\t\tg_cedar_initialized = false;
\t\tVPNM_CLEANUP_DIAG("NATIVE_FREE_CEDAR_END tid=%u", ThreadId());
\t}
\tif (g_mayaqua_initialized)
\t{
\t\tVPNM_CLEANUP_DIAG("NATIVE_FREE_MAYAQUA_BEGIN tid=%u", ThreadId());
\t\tFreeMayaqua();
\t\tg_mayaqua_initialized = false;
\t\tVPNM_CLEANUP_DIAG("NATIVE_FREE_MAYAQUA_END tid=%u", ThreadId());
\t}
\tVPNM_CLEANUP_DIAG("NATIVE_RELEASE_COMPLETE tid=%u", ThreadId());
}""",
        "nativeRelease staged diagnostics",
    )

    source = once(
        source,
        """\tif (cedar == NULL || cfg_j == NULL || SeConnectCancelled())
\t{
\t\treturn 0;
\t}""",
        """\tVPNM_CLEANUP_DIAG("NATIVE_CONNECT_ENTER tid=%u", ThreadId());
\tif (cedar == NULL || cfg_j == NULL || SeConnectCancelled())
\t{
\t\tVPNM_CLEANUP_DIAG("NATIVE_CONNECT_EXIT reason=entry_guard tid=%u", ThreadId());
\t\treturn 0;
\t}""",
        "nativeConnect entry diagnostic",
    )

    source = once(
        source,
        """\t\tif (!SeCfgLoadAccount(cfg, &acc, &n))
\t\t{
\t\t\tDebug("connect: CFG account text required");

\t\t\tFree(cfg);

\t\t\treturn 0;
\t\t}""",
        """\t\tif (!SeCfgLoadAccount(cfg, &acc, &n))
\t\t{
\t\t\tDebug("connect: CFG account text required");
\t\t\tVPNM_CLEANUP_DIAG("NATIVE_CONNECT_CFG_PARSE result=0 tid=%u", ThreadId());

\t\t\tFree(cfg);

\t\t\tVPNM_CLEANUP_DIAG("NATIVE_CONNECT_EXIT reason=cfg_parse tid=%u", ThreadId());
\t\t\treturn 0;
\t\t}
\t\tVPNM_CLEANUP_DIAG("NATIVE_CONNECT_CFG_PARSE result=1 tid=%u", ThreadId());""",
        "nativeConnect CFG diagnostic",
    )

    source = once(
        source,
        "\tv = VLanAndroidNew(cedar, (mac_valid && !random_mac) ? mac : NULL);",
        "\tVPNM_CLEANUP_DIAG(\"NATIVE_CONNECT_VLAN_NEW_BEGIN tid=%u\", ThreadId());\n"
        "\tv = VLanAndroidNew(cedar, (mac_valid && !random_mac) ? mac : NULL);",
        "nativeConnect VLAN new begin diagnostic",
    )

    source = once(
        source,
        """\tif (v == NULL)
\t{
\t\tDebug("connect: vlan new failed");

\t\tCiFreeAccount(acc);

\t\treturn 0;
\t}""",
        """\tVPNM_CLEANUP_DIAG("NATIVE_CONNECT_VLAN_NEW_END valid=%u tid=%u", v != NULL ? 1 : 0, ThreadId());
\tif (v == NULL)
\t{
\t\tDebug("connect: vlan new failed");

\t\tCiFreeAccount(acc);

\t\tVPNM_CLEANUP_DIAG("NATIVE_CONNECT_EXIT reason=vlan_new tid=%u", ThreadId());
\t\treturn 0;
\t}""",
        "nativeConnect VLAN new end diagnostic",
    )

    source = once(
        source,
        "\ts = NewClientSessionEx(cedar, &option, &auth, VLanAndroidGetPacketAdapter(v), acc);",
        "\tVPNM_CLEANUP_DIAG(\"NATIVE_CONNECT_SESSION_NEW_BEGIN tid=%u\", ThreadId());\n"
        "\ts = NewClientSessionEx(cedar, &option, &auth, VLanAndroidGetPacketAdapter(v), acc);",
        "nativeConnect session new begin diagnostic",
    )

    source = once(
        source,
        """\tif (s == NULL)
\t{
\t\tDebug("connect: session failed");

\t\tCiFreeAccount(acc);
\t\tv->Account = NULL;

\t\tVLanAndroidFree(v);

\t\treturn 0;
\t}""",
        """\tVPNM_CLEANUP_DIAG("NATIVE_CONNECT_SESSION_NEW_END valid=%u tid=%u", s != NULL ? 1 : 0, ThreadId());
\tif (s == NULL)
\t{
\t\tDebug("connect: session failed");

\t\tCiFreeAccount(acc);
\t\tv->Account = NULL;

\t\tVLanAndroidFree(v);

\t\tVPNM_CLEANUP_DIAG("NATIVE_CONNECT_EXIT reason=session_new tid=%u", ThreadId());
\t\treturn 0;
\t}""",
        "nativeConnect session new end diagnostic",
    )

    source = once(
        source,
        "\tif (!VLanAndroidStart(v))",
        "\tVPNM_CLEANUP_DIAG(\"NATIVE_CONNECT_VLAN_START_BEGIN tid=%u\", ThreadId());\n"
        "\tif (!VLanAndroidStart(v))",
        "nativeConnect VLAN start begin diagnostic",
    )

    source = exactly(
        source,
        "\t\tStopSession(s);\n\t\tVLanAndroidFree(v);",
        "\t\tVPNM_CLEANUP_DIAG(\"NATIVE_CONNECT_STOP_SESSION_BEGIN tid=%u\", ThreadId());\n"
        "\t\tStopSession(s);\n"
        "\t\tVPNM_CLEANUP_DIAG(\"NATIVE_CONNECT_VLAN_FREE_BEGIN tid=%u\", ThreadId());\n"
        "\t\tVLanAndroidFree(v);",
        "nativeConnect cleanup stop/free diagnostics",
        expected=3,
    )

    source = exactly(
        source,
        "\t\tReleaseSession(s);",
        "\t\tVPNM_CLEANUP_DIAG(\"NATIVE_CONNECT_RELEASE_SESSION_BEGIN tid=%u\", ThreadId());\n"
        "\t\tReleaseSession(s);",
        "nativeConnect cleanup release diagnostics",
        expected=3,
    )

    source = once(
        source,
        """\tpthread_mutex_lock(&g_lock);
\tg_v = v;
\tpthread_mutex_unlock(&g_lock);

\treturn (jlong)v;""",
        """\tVPNM_CLEANUP_DIAG("NATIVE_CONNECT_VLAN_START_END result=1 tid=%u", ThreadId());
\tpthread_mutex_lock(&g_lock);
\tg_v = v;
\tpthread_mutex_unlock(&g_lock);

\tVPNM_CLEANUP_DIAG("NATIVE_CONNECT_EXIT reason=success tid=%u", ThreadId());
\treturn (jlong)v;""",
        "nativeConnect success exit diagnostic",
    )

    return source


def patch_kernel(source: str) -> str:
    source = once(
        source,
        "void FreeThreading()\n{",
        MACRO + "void FreeThreading()\n{",
        "kernel diagnostic macro",
    )
    source = once(
        source,
        """void FreeThreading()
{
\twhile (true)
\t{
\t\tif (Count(thread_count) == 0)
\t\t{
\t\t\tbreak;
\t\t}

\t\tSleepThread(25);
\t}""",
        """void FreeThreading()
{
\tUINT vpnm_diag_ticks = 0;
\tVPNM_CLEANUP_DIAG("FREE_THREADING_WAIT_BEGIN tid=%u count=%u pooled=%u",
\t\tThreadId(), Count(thread_count), thread_pool != NULL ? thread_pool->num_item : 0);
\twhile (true)
\t{
\t\tif (Count(thread_count) == 0)
\t\t{
\t\t\tbreak;
\t\t}

\t\tif ((vpnm_diag_ticks % 200) == 0)
\t\t{
\t\t\tVPNM_CLEANUP_DIAG("FREE_THREADING_WAIT_TICK tid=%u count=%u running=%u pooled=%u",
\t\t\t\tThreadId(), Count(thread_count),
\t\t\t\tcurrent_num_thread != NULL ? Count(current_num_thread) : 0,
\t\t\t\tthread_pool != NULL ? thread_pool->num_item : 0);
\t\t}
\t\tvpnm_diag_ticks++;
\t\tSleepThread(25);
\t}
\tVPNM_CLEANUP_DIAG("FREE_THREADING_WAIT_END tid=%u count=%u ticks=%u",
\t\tThreadId(), Count(thread_count), vpnm_diag_ticks);""",
        "FreeThreading wait diagnostics",
    )
    source = once(
        source,
        """\tDeleteCounter(current_num_thread);
\tcurrent_num_thread = NULL;
}""",
        """\tDeleteCounter(current_num_thread);
\tcurrent_num_thread = NULL;
\tVPNM_CLEANUP_DIAG("FREE_THREADING_EXIT tid=%u", ThreadId());
}""",
        "FreeThreading exit diagnostic",
    )
    return source


def patch_network(source: str) -> str:
    source = once(
        source,
        "void FreeWaitThread()\n{",
        MACRO + "void FreeWaitThread()\n{",
        "network diagnostic macro",
    )
    source = once(
        source,
        """\t\tnum = LIST_NUM(WaitThreadList);
\t\tthreads = ToArray(WaitThreadList);
\t\tDeleteAll(WaitThreadList);""",
        """\t\tnum = LIST_NUM(WaitThreadList);
\t\tVPNM_CLEANUP_DIAG("FREE_WAIT_THREAD_BEGIN tid=%u num=%u", ThreadId(), num);
\t\tthreads = ToArray(WaitThreadList);
\t\tDeleteAll(WaitThreadList);""",
        "FreeWaitThread begin diagnostic",
    )
    source = once(
        source,
        """\t\tTHREAD *t = threads[i];
\t\tWaitThread(t, INFINITE);
\t\tReleaseThread(t);""",
        """\t\tTHREAD *t = threads[i];
\t\tVPNM_CLEANUP_DIAG("FREE_WAIT_THREAD_WAIT_BEGIN tid=%u target=%u stopped=%u",
\t\t\tThreadId(), t != NULL ? t->ThreadId : 0, t != NULL && t->Stopped ? 1 : 0);
\t\tWaitThread(t, INFINITE);
\t\tVPNM_CLEANUP_DIAG("FREE_WAIT_THREAD_WAIT_END tid=%u target=%u",
\t\t\tThreadId(), t != NULL ? t->ThreadId : 0);
\t\tReleaseThread(t);""",
        "FreeWaitThread per-thread diagnostic",
    )
    source = once(
        source,
        """\tReleaseList(WaitThreadList);
\tWaitThreadList = NULL;
}""",
        """\tReleaseList(WaitThreadList);
\tWaitThreadList = NULL;
\tVPNM_CLEANUP_DIAG("FREE_WAIT_THREAD_END tid=%u", ThreadId());
}""",
        "FreeWaitThread end diagnostic",
    )
    return source


def patch_vlandroid(source: str) -> str:
    source = once(
        source,
        "VLAN_ANDROID *VLanAndroidNew(CEDAR *cedar, const UCHAR *mac_address)\n{",
        MACRO + "VLAN_ANDROID *VLanAndroidNew(CEDAR *cedar, const UCHAR *mac_address)\n{",
        "vlan diagnostic macro",
    )
    source = once(
        source,
        """\tv = ZeroMalloc(sizeof(VLAN_ANDROID));

\tv->TunFd = -1;""",
        """\tVPNM_CLEANUP_DIAG("VLAN_NEW_BEGIN tid=%u", ThreadId());
\tv = ZeroMalloc(sizeof(VLAN_ANDROID));

\tv->TunFd = -1;""",
        "VLanAndroidNew begin diagnostic",
    )
    source = once(
        source,
        """\tNewTubePair(&v->DhcpHaltTube, &v->DhcpHaltPeer, 0);

\treturn v;
}""",
        """\tNewTubePair(&v->DhcpHaltTube, &v->DhcpHaltPeer, 0);

\tVPNM_CLEANUP_DIAG("VLAN_NEW_END tid=%u", ThreadId());
\treturn v;
}""",
        "VLanAndroidNew end diagnostic",
    )
    source = once(
        source,
        """void VLanAndroidFree(VLAN_ANDROID *v)
{
\tif (v == NULL)
\t{
\t\treturn;
\t}""",
        """void VLanAndroidFree(VLAN_ANDROID *v)
{
\tVPNM_CLEANUP_DIAG("VLAN_FREE_ENTER tid=%u v=%u", ThreadId(), v != NULL ? 1 : 0);
\tif (v == NULL)
\t{
\t\treturn;
\t}""",
        "VLanAndroidFree enter diagnostic",
    )
    source = once(
        source,
        """\tFree(v->ErrorMsg);

\tFree(v);
}""",
        """\tFree(v->ErrorMsg);

\tVPNM_CLEANUP_DIAG("VLAN_FREE_END tid=%u", ThreadId());
\tFree(v);
}""",
        "VLanAndroidFree end diagnostic",
    )
    source = once(
        source,
        """\tv->Thread = NewThread(VLanAndroidThread, v);

\treturn true;
}""",
        """\tv->Thread = NewThread(VLanAndroidThread, v);

\tVPNM_CLEANUP_DIAG("VLAN_START_END tid=%u thread=%u", ThreadId(), v->Thread != NULL ? 1 : 0);
\treturn true;
}""",
        "VLanAndroidStart end diagnostic",
    )
    return source


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--upstream", required=True, type=pathlib.Path)
    args = parser.parse_args()
    root = args.upstream.resolve()
    targets = {
        root / "SoftEtherVPN-Android/app/src/main/cpp/se_jni.c": patch_jni,
        root / "src/Mayaqua/Kernel.c": patch_kernel,
        root / "src/Mayaqua/Network.c": patch_network,
        root / "src/Cedar/VLanAndroid.c": patch_vlandroid,
    }
    for path, patcher in targets.items():
        if not path.is_file():
            raise RuntimeError(f"required official source not found: {path}")
    for path, patcher in targets.items():
        source, crlf = read_source(path)
        patched = patcher(source)
        write_source(path, patched, crlf)
        print(f"Added staged cleanup diagnostics: {path.name}")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
