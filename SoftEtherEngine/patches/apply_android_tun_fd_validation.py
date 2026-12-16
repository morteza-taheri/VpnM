#!/usr/bin/env python3
"""Make VLanAndroid TUN attachment report and validate real success.

Applied only to the disposable pinned upstream checkout used by the isolated JNI POC.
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


def patch_header(source: str) -> str:
    return once(source, "void VLanAndroidSetTunFd(VLAN_ANDROID *v, int fd);",
                "bool VLanAndroidSetTunFd(VLAN_ANDROID *v, int fd);",
                "VLanAndroidSetTunFd declaration")


def patch_vlandroid(source: str) -> str:
    old = """// Set the TUN file descriptor
void VLanAndroidSetTunFd(VLAN_ANDROID *v, int fd)
{
	if (v == NULL)
	{
		return;
	}

	if (fd >= 0)
	{
		char *buf;
		UINT dropped = 0;
		int n;

		fcntl(fd, F_SETFL, fcntl(fd, F_GETFL, 0) | O_NONBLOCK);

		// A reconnect may hand over the *same* interface (the Java side keeps the
		// VpnService interface while the session is re-dialled), and the kernel has
		// queued whatever the apps sent while no session was reading. Those packets
		// predate this session, so drop them here - before the reader thread is
		// allowed to see the descriptor - instead of pushing a stale burst through a
		// stack that has not resolved its inner ARP state yet. A fresh interface has
		// an empty queue, so this costs one EAGAIN.
		buf = Malloc(ANDROID_TUN_READ_BUF);

		while (dropped < ANDROID_TUN_STALE_DRAIN_MAX)
		{
			n = read(fd, buf, ANDROID_TUN_READ_BUF);

			if (n <= 0)
			{
				// The fd is non-blocking: n == -1 with EAGAIN/EWOULDBLOCK (or EINTR)
				// means the queue is drained; n == 0 would mean the fd is gone.
				break;
			}

			dropped++;
		}

		Free(buf);

		if (dropped != 0)
		{
			Debug("VLanAndroidSetTunFd(): dropped %u stale TUN packet(s)\\n", dropped);
		}
	}

	v->TunFd = fd;
}"""
    new = """// Set the TUN file descriptor. A true result means the descriptor was
// validated, made non-blocking, drained and published to the live adapter.
bool VLanAndroidSetTunFd(VLAN_ANDROID *v, int fd)
{
	char *buf;
	UINT dropped = 0;
	UINT interrupted = 0;
	int flags, n;

	if (v == NULL || fd < 0 || v->TunFd >= 0)
	{
		return false;
	}

	flags = fcntl(fd, F_GETFL, 0);
	if (flags < 0 || fcntl(fd, F_SETFL, flags | O_NONBLOCK) < 0)
	{
		return false;
	}

	// A reconnect may hand over the same VpnService interface. Drop queued
	// packets from the previous session before publishing the descriptor.
	buf = Malloc(ANDROID_TUN_READ_BUF);
	while (dropped < ANDROID_TUN_STALE_DRAIN_MAX)
	{
		n = read(fd, buf, ANDROID_TUN_READ_BUF);
		if (n > 0)
		{
			interrupted = 0;
			dropped++;
			continue;
		}
		if (n < 0 && errno == EINTR)
		{
			// Do not let a sustained signal storm pin native startup forever.
			if (++interrupted > 16)
			{
				Free(buf);
				return false;
			}
			continue;
		}
		if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK))
		{
			break;
		}
		Free(buf);
		return false;
	}
	Free(buf);

	if (dropped != 0)
	{
		Debug("VLanAndroidSetTunFd(): dropped %u stale TUN packet(s)\\n", dropped);
	}
	v->TunFd = fd;
	return true;
}"""
    return once(source, old, new, "VLanAndroidSetTunFd implementation")


def patch_disconnect(source: str) -> str:
    symbol = "Java_org_softether_android_SeNative_nativeDisconnect"
    if source.count(symbol) != 1:
        raise RuntimeError("nativeDisconnect JNI symbol: expected exactly one anchor")
    symbol_index = source.index(symbol)
    signature_index = source.rfind("JNIEXPORT void JNICALL", 0, symbol_index)
    if signature_index < 0:
        raise RuntimeError("nativeDisconnect JNI signature was not found")
    source = source[:signature_index] + source[signature_index:].replace(
        "JNIEXPORT void JNICALL", "JNIEXPORT jboolean JNICALL", 1
    )
    source = once(
        source,
        """\tif (v == NULL || v != g_v)
\t{
\t\tpthread_mutex_unlock(&g_lock);

\t\treturn;
\t}""",
        """\tif (v == NULL || v != g_v)
\t{
\t\tpthread_mutex_unlock(&g_lock);

\t\treturn JNI_FALSE;
\t}""",
        "nativeDisconnect stale-handle result",
    )
    source = once(
        source,
        """\t\tif (account != NULL)
\t\t{
\t\t\tCiFreeAccount(account);
\t\t}
\t}

\tpthread_mutex_unlock(&g_lock);
}""",
        """\t\tif (account != NULL)
\t\t{
\t\t\tCiFreeAccount(account);
\t\t}
\t}

\tpthread_mutex_unlock(&g_lock);
\treturn JNI_TRUE;
}""",
        "nativeDisconnect completed-join result",
    )
    return source


def patch_jni(source: str) -> str:
    source = once(source, "#include <pthread.h>", "#include <pthread.h>\n#include <fcntl.h>",
                  "fcntl include")
    source = patch_disconnect(source)
    old = """JNIEXPORT void JNICALL
Java_org_softether_android_SeNative_nativeSetTunFd(JNIEnv *env, jobject thiz, jlong handle, jint fd)
{
	Debug("set tun fd: %d", fd);

	VLanAndroidSetTunFd((VLAN_ANDROID *)handle, fd);
}"""
    new = """JNIEXPORT jboolean JNICALL
Java_org_softether_android_SeNative_nativeSetTunFd(JNIEnv *env, jobject thiz, jlong handle, jint fd)
{
	VLAN_ANDROID *v = (VLAN_ANDROID *)handle;
	bool attached = false;

	(void)env;
	(void)thiz;
	if (v == NULL || fd < 0 || fcntl(fd, F_GETFD) < 0)
	{
		return JNI_FALSE;
	}

	pthread_mutex_lock(&g_lock);
	// The handle must still be the live adapter. Serialize publication against
	// nativeDisconnect(), which uses the same lock before freeing this object.
	if (v == g_v && VLanAndroidSetTunFd(v, fd))
	{
		attached = true;
	}
	pthread_mutex_unlock(&g_lock);

	Debug("set tun fd: %d result=%d", fd, attached ? 1 : 0);
	return attached ? JNI_TRUE : JNI_FALSE;
}"""
    return once(source, old, new, "nativeSetTunFd JNI implementation")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--upstream", required=True, type=pathlib.Path)
    root = parser.parse_args().upstream.resolve()
    cedar = root / "src" / "Cedar"
    jni = root / "SoftEtherVPN-Android" / "app" / "src" / "main" / "cpp" / "se_jni.c"
    header = cedar / "VLanAndroid.h"
    vlan = cedar / "VLanAndroid.c"
    for path in (header, vlan, jni):
        if not path.is_file():
            raise RuntimeError(f"required official source not found: {path}")
    header.write_text(patch_header(header.read_text(encoding="utf-8")), encoding="utf-8", newline="")
    vlan.write_text(patch_vlandroid(vlan.read_text(encoding="utf-8")), encoding="utf-8", newline="")
    jni.write_text(patch_jni(jni.read_text(encoding="utf-8")), encoding="utf-8", newline="")
    print("Applied checked, live-handle-serialized VpnM TUN descriptor attachment.")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
