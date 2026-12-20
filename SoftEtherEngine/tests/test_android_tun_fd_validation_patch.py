#!/usr/bin/env python3
"""Host tests for the pinned upstream TUN-attachment validation patch."""
from __future__ import annotations
import importlib.util
import pathlib
import unittest

SCRIPT = pathlib.Path(__file__).resolve().parents[1] / "patches" / "apply_android_tun_fd_validation.py"
SPEC = importlib.util.spec_from_file_location("tun_fd_validation_patch", SCRIPT)
MODULE = importlib.util.module_from_spec(SPEC)
assert SPEC and SPEC.loader
SPEC.loader.exec_module(MODULE)


class TunFdValidationPatchTest(unittest.TestCase):
    def test_header_changes_contract_to_boolean(self):
        patched = MODULE.patch_header("void VLanAndroidSetTunFd(VLAN_ANDROID *v, int fd);")
        self.assertIn("bool VLanAndroidSetTunFd", patched)

    def test_native_adapter_rejects_invalid_fd_and_reports_attach_result(self):
        source = """// Set the TUN file descriptor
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
        patched = MODULE.patch_vlandroid(source)
        self.assertIn("flags = fcntl(fd, F_GETFL, 0)", patched)
        self.assertIn("errno == EINTR", patched)
        self.assertIn("++interrupted > 16", patched)
        self.assertIn("interrupted = 0;", patched)
        self.assertIn("dropped >= ANDROID_TUN_STALE_DRAIN_MAX", patched)
        self.assertLess(patched.index("dropped >= ANDROID_TUN_STALE_DRAIN_MAX"), patched.index("__atomic_store_n(&v->TunFd, fd, __ATOMIC_RELEASE);"))
        self.assertIn("errno == EAGAIN || errno == EWOULDBLOCK", patched)
        self.assertIn("__atomic_store_n(&v->TunFd, fd, __ATOMIC_RELEASE);", patched)
        self.assertIn("if (v == NULL || fd < 0 || __atomic_load_n(&v->TunFd, __ATOMIC_ACQUIRE) >= 0)", patched)

    def test_packet_pump_uses_acquire_load_and_atomic_fd_snapshot(self):
        source = """\t\t\tint i;

\t\t\tif (v->Halt || s->Halt || s->ForceStopFlag)
\t\t\t{
\t\t\t\tbreak;
\t\t\t}

\t\t\t// L3 event processing (ARP, DHCP renew, IPv6 ND/RA, received queues)
\t\t\tif (v->TunFd < 0)
\t\t\t{
\t\t\t\tcontinue;
\t\t\t}
\t\t\tstruct pollfd pfd;
\t\t\tpfd.fd = v->TunFd;
\t\t\ti = read(v->TunFd, tun_buf, ANDROID_TUN_READ_BUF);
\t\t\ti = write(v->TunFd, ((UCHAR *)pending->Buf) + pending_ofs,
"""
        patched = MODULE.patch_packet_pump(source)
        self.assertIn("__atomic_load_n(&v->TunFd, __ATOMIC_ACQUIRE)", patched)
        self.assertIn("pfd.fd = tun_fd;", patched)
        self.assertIn("read(tun_fd,", patched)
        self.assertIn("write(tun_fd,", patched)
        self.assertNotIn("pfd.fd = v->TunFd;", patched)
        self.assertNotIn("read(v->TunFd,", patched)
        self.assertNotIn("write(v->TunFd,", patched)

    def test_jni_checks_live_handle_under_disconnect_lock(self):
        source = """#include <pthread.h>
JNIEXPORT void JNICALL
Java_org_softether_android_SeNative_nativeDisconnect(JNIEnv *env, jobject thiz, jlong handle)
{
	VLAN_ANDROID *v = (VLAN_ANDROID *)handle;

	pthread_mutex_lock(&g_lock);

	if (v == NULL || v != g_v)
	{
		pthread_mutex_unlock(&g_lock);

		return;
	}
	g_v = NULL;
	{
		SESSION *session = v->Session;
		ACCOUNT *account = (ACCOUNT *)v->Account;

		if (session != NULL)
		{
			StopSession(session);
		}
		VLanAndroidFree(v);
		if (session != NULL)
		{
			ReleaseSession(session);
		}
		if (account != NULL)
		{
			CiFreeAccount(account);
		}
	}

	pthread_mutex_unlock(&g_lock);
}
JNIEXPORT void JNICALL
Java_org_softether_android_SeNative_nativeSetTunFd(JNIEnv *env, jobject thiz, jlong handle, jint fd)
{
	Debug("set tun fd: %d", fd);

	VLanAndroidSetTunFd((VLAN_ANDROID *)handle, fd);
}"""
        patched = MODULE.patch_jni(source)
        self.assertIn("#include <fcntl.h>", patched)
        self.assertIn("fcntl(fd, F_GETFD) < 0", patched)
        self.assertIn("pthread_mutex_lock(&g_lock)", patched)
        self.assertIn("v == g_v && VLanAndroidSetTunFd(v, fd)", patched)
        self.assertIn("return attached ? JNI_TRUE : JNI_FALSE;", patched)
        self.assertIn("JNIEXPORT jboolean JNICALL", patched)
        self.assertIn("return JNI_FALSE;", patched)
        self.assertIn("return JNI_TRUE;", patched)

    def test_patch_fails_closed_when_upstream_anchor_changes(self):
        with self.assertRaises(RuntimeError):
            MODULE.patch_jni("unrelated source")


if __name__ == "__main__":
    unittest.main()
