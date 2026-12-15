#!/usr/bin/env python3
"""Add a lock-free cancellation gate to the pinned official Android JNI dial path.

This does not attempt to asynchronously kill arbitrary Cedar/Mayaqua code. It
lets a concurrent Java stop request be observed at safe ownership boundaries
inside nativeConnect(), where partially-created objects can be unwound in the
same dependency order as normal teardown.
"""
from __future__ import annotations

import argparse
import pathlib
import sys


def once(source: str, old: str, new: str, label: str) -> str:
    count = source.count(old)
    if count != 1:
        raise RuntimeError(f"{label}: expected exactly one anchor, found {count}")
    return source.replace(old, new, 1)


def patch_source(source: str) -> str:
    source = once(
        source,
        "static CEDAR *cedar = NULL;",
        """static CEDAR *cedar = NULL;

/* Lock-free stop signal: nativeConnect checks it only at safe ownership boundaries. */
static volatile int g_connect_cancelled = 0;

static bool SeConnectCancelled(void)
{
	return __atomic_load_n(&g_connect_cancelled, __ATOMIC_ACQUIRE) != 0;
}""",
        "connect cancellation state",
    )

    source = once(
        source,
        "JNIEXPORT jlong JNICALL\nJava_org_softether_android_SeNative_nativeConnect",
        """JNIEXPORT void JNICALL
Java_org_softether_android_SeNative_nativeBeginConnectCancellationWindow(JNIEnv *env, jobject thiz)
{
	(void)env;
	(void)thiz;
	__atomic_store_n(&g_connect_cancelled, 0, __ATOMIC_RELEASE);
}

JNIEXPORT void JNICALL
Java_org_softether_android_SeNative_nativeRequestConnectCancellation(JNIEnv *env, jobject thiz)
{
	(void)env;
	(void)thiz;
	__atomic_store_n(&g_connect_cancelled, 1, __ATOMIC_RELEASE);
}

JNIEXPORT jlong JNICALL
Java_org_softether_android_SeNative_nativeConnect""",
        "JNI cancellation entry points",
    )

    source = once(
        source,
        """	if (cedar == NULL || cfg_j == NULL)
	{
		return 0;
	}

	{""",
        """	if (cedar == NULL || cfg_j == NULL || SeConnectCancelled())
	{
		return 0;
	}

	{""",
        "nativeConnect entry cancellation guard",
    )

    source = once(
        source,
        """	Free(cfg);

	// Android-bridge policy""",
        """	Free(cfg);

	if (SeConnectCancelled())
	{
		CiFreeAccount(acc);
		return 0;
	}

	// Android-bridge policy""",
        "post-CFG cancellation cleanup",
    )

    source = once(
        source,
        """	v = VLanAndroidNew(cedar, (mac_valid && !random_mac) ? mac : NULL);
	if (v == NULL)""",
        """	if (SeConnectCancelled())
	{
		CiFreeAccount(acc);
		return 0;
	}

	v = VLanAndroidNew(cedar, (mac_valid && !random_mac) ? mac : NULL);
	if (v == NULL)""",
        "pre-VLan allocation cancellation guard",
    )

    source = once(
        source,
        """	{
		char macstr[32];

		MacToStr(macstr, sizeof(macstr), v->MacAddress);""",
        """	if (SeConnectCancelled())
	{
		VLanAndroidFree(v);
		CiFreeAccount(acc);
		return 0;
	}

	{
		char macstr[32];

		MacToStr(macstr, sizeof(macstr), v->MacAddress);""",
        "post-VLan allocation cancellation cleanup",
    )

    source = once(
        source,
        """	s = NewClientSessionEx(cedar, &option, &auth, VLanAndroidGetPacketAdapter(v), acc);

	if (s == NULL)""",
        """	if (SeConnectCancelled())
	{
		VLanAndroidFree(v);
		CiFreeAccount(acc);
		return 0;
	}

	s = NewClientSessionEx(cedar, &option, &auth, VLanAndroidGetPacketAdapter(v), acc);

	if (s == NULL)""",
        "pre-session creation cancellation guard",
    )

    source = once(
        source,
        """\t// The account-ownership reference of the desktop connection protocol:
\t// NewSessionX only stores the account pointer, and ClientThread releases
\t// the account-owned session reference when the session halts. Taking it
\t// here keeps the reference balance so that the disconnect-side
\t// ReleaseSession is the last one (double-free otherwise).
\tAddRef(s->ref);""",
        """\t// The account-ownership reference of the desktop connection protocol:
\t// NewSessionX only stores the account pointer, and ClientThread releases
\t// the account-owned session reference when the session halts. Taking it
\t// here keeps the reference balance so that the disconnect-side
\t// ReleaseSession is the last one (double-free otherwise).
\tAddRef(s->ref);

\tif (SeConnectCancelled())
\t{
\t\tStopSession(s);
\t\tVLanAndroidFree(v);
\t\tReleaseSession(s);
\t\tCiFreeAccount(acc);
\t\treturn 0;
\t}""",
        "post-session creation cancellation cleanup",
    )

    source = once(
        source,
        """	pthread_mutex_lock(&g_lock);
	g_v = v;
	pthread_mutex_unlock(&g_lock);

	return (jlong)v;""",
        """	if (SeConnectCancelled())
	{
		StopSession(s);
		VLanAndroidFree(v);
		ReleaseSession(s);
		CiFreeAccount(acc);
		v->Account = NULL;
		return 0;
	}

	pthread_mutex_lock(&g_lock);
	g_v = v;
	pthread_mutex_unlock(&g_lock);

	return (jlong)v;""",
        "post-VLan-start cancellation cleanup",
    )
    return source


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--upstream", required=True, type=pathlib.Path)
    args = parser.parse_args()
    jni = (args.upstream.resolve() / "SoftEtherVPN-Android" /
           "app" / "src" / "main" / "cpp" / "se_jni.c")
    if not jni.is_file():
        raise RuntimeError(f"official Android JNI source not found: {jni}")
    original = jni.read_text(encoding="utf-8")
    patched = patch_source(original)
    jni.write_text(patched, encoding="utf-8", newline="")
    print("Applied safe-boundary nativeConnect cancellation gate.")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
