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

	if (v == NULL || fd < 0 || __atomic_load_n(&v->TunFd, __ATOMIC_ACQUIRE) >= 0)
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
	for (;;)
	{
		n = read(fd, buf, ANDROID_TUN_READ_BUF);
		if (n > 0)
		{
			interrupted = 0;
			// Read one packet beyond the drop budget to prove the queue is
			// actually empty. If it is still busy, fail closed rather than
			// publishing a descriptor with an unknown stale backlog.
			if (dropped >= ANDROID_TUN_STALE_DRAIN_MAX)
			{
				Free(buf);
				return false;
			}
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
	__atomic_store_n(&v->TunFd, fd, __ATOMIC_RELEASE);
	return true;
}"""
    return once(source, old, new, "VLanAndroidSetTunFd implementation")



def patch_packet_pump(source: str) -> str:
    anchor = """\t\t\tint i;

\t\t\tif (v->Halt || s->Halt || s->ForceStopFlag)
\t\t\t{
\t\t\t\tbreak;
\t\t\t}

\t\t\t// L3 event processing (ARP, DHCP renew, IPv6 ND/RA, received queues)"""
    replacement = """\t\t\tint i;
\t\t\tint tun_fd;

\t\t\tif (v->Halt || s->Halt || s->ForceStopFlag)
\t\t\t{
\t\t\t\tbreak;
\t\t\t}

\t\t\t// TunFd is published by JNI after this worker has started. Use an
\t\t\t// acquire load so descriptor publication is race-free and visible here.
\t\t\ttun_fd = __atomic_load_n(&v->TunFd, __ATOMIC_ACQUIRE);

\t\t\t// L3 event processing (ARP, DHCP renew, IPv6 ND/RA, received queues)"""
    source = once(source, anchor, replacement, "atomic TUN fd snapshot in packet pump")
    source = once(source, "if (v->TunFd < 0)", "if (tun_fd < 0)", "packet-pump TUN availability")
    source = once(source, "pfd.fd = v->TunFd;", "pfd.fd = tun_fd;", "packet-pump poll fd")
    source = once(source, "i = read(v->TunFd, tun_buf, ANDROID_TUN_READ_BUF);",
                  "i = read(tun_fd, tun_buf, ANDROID_TUN_READ_BUF);", "packet-pump TUN read")
    source = once(source, "i = write(v->TunFd, ((UCHAR *)pending->Buf) + pending_ofs,",
                  "i = write(tun_fd, ((UCHAR *)pending->Buf) + pending_ofs,", "packet-pump TUN write")
    return source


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
    vlan_source = patch_vlandroid(vlan.read_text(encoding="utf-8"))
    vlan_source = patch_packet_pump(vlan_source)
    vlan.write_text(vlan_source, encoding="utf-8", newline="")
    jni.write_text(patch_jni(jni.read_text(encoding="utf-8")), encoding="utf-8", newline="")
    print("Applied checked, live-handle-serialized VpnM TUN descriptor attachment.")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
