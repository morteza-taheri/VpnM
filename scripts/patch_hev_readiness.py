#!/usr/bin/env python3
"""Apply the VpnM readiness-state adaptation to the pinned Hev 2.20.0 source."""
from pathlib import Path
import os

root = Path(__file__).resolve().parents[1]
hev = Path(os.environ.get("HEV_SOURCE", root / "hev-socks5-tunnel"))
main = hev / "src/hev-main.c"
jni = hev / "src/hev-jni.c"
java = hev / "android/hev/htproxy/TProxyService.java"

def replace_once(path: Path, old: str, new: str) -> None:
    data = path.read_text()
    count = data.count(old)
    if count != 1:
        raise SystemExit(f"{path}: expected one exact anchor, found {count}: {old[:90]!r}")
    path.write_text(data.replace(old, new, 1))

replace_once(main,
'''#include "hev-main.h"

static int
''',
'''#include "hev-main.h"

#ifdef ANDROID
extern void hev_android_set_ready (void);
#endif

static int
''')
replace_once(main,
'''    res = hev_socks5_tunnel_init (tun_fd);
    if (res < 0)
        goto free_task_sys;

    hev_socks5_tunnel_run ();
''',
'''    res = hev_socks5_tunnel_init (tun_fd);
    if (res < 0)
        goto free_task_sys;

#ifdef ANDROID
    hev_android_set_ready ();
#endif
    hev_socks5_tunnel_run ();
''')

replace_once(jni,
'''#include "hev-jni.h"
''',
'''#include "hev-jni.h"

#include <errno.h>
#include <fcntl.h>
''')
replace_once(jni,
'''static atomic_int is_running;
static int thread_joinable;
''',
'''enum
{
    HEV_STATE_STOPPED = 0,
    HEV_STATE_STARTING = 1,
    HEV_STATE_READY = 2,
    HEV_STATE_STOPPING = 3,
    HEV_STATE_FAILED = 4
};

static atomic_int is_running;
static atomic_int service_state;
static atomic_int stop_requested;
static atomic_int last_error;
static int thread_joinable;
''')
replace_once(jni,
'''static jboolean native_is_running (JNIEnv *env, jobject thiz);
static jlongArray native_get_stats (JNIEnv *env, jobject thiz);
''',
'''static jboolean native_is_running (JNIEnv *env, jobject thiz);
static jint native_get_state (JNIEnv *env, jobject thiz);
static jint native_get_last_error (JNIEnv *env, jobject thiz);
static jlongArray native_get_stats (JNIEnv *env, jobject thiz);
''')
replace_once(jni,
'''    { "TProxyIsRunning", "()Z", (void *)native_is_running },
    { "TProxyGetStats", "()[J", (void *)native_get_stats },
''',
'''    { "TProxyIsRunning", "()Z", (void *)native_is_running },
    { "TProxyGetState", "()I", (void *)native_get_state },
    { "TProxyGetLastError", "()I", (void *)native_get_last_error },
    { "TProxyGetStats", "()[J", (void *)native_get_stats },
''')
replace_once(jni,
'''static void *
thread_handler (void *data)
{
    ThreadData *tdata = data;

    hev_socks5_tunnel_main (tdata->path, tdata->fd);

    atomic_store_explicit (&is_running, 0, memory_order_release);
''',
'''void
hev_android_set_ready (void)
{
    int expected = HEV_STATE_STARTING;

    if (atomic_compare_exchange_strong_explicit (
            &service_state, &expected, HEV_STATE_READY,
            memory_order_acq_rel, memory_order_acquire)) {
        /* Close the READY/STOPPING race if stop arrived just before this CAS. */
        if (atomic_load_explicit (&stop_requested, memory_order_acquire)) {
            expected = HEV_STATE_READY;
            if (atomic_compare_exchange_strong_explicit (
                    &service_state, &expected, HEV_STATE_STOPPING,
                    memory_order_acq_rel, memory_order_acquire))
                hev_socks5_tunnel_quit ();
        }
    } else if (expected == HEV_STATE_STOPPING) {
        /* Stop won the race while initialization was in progress. */
        hev_socks5_tunnel_quit ();
    }
}

static void *
thread_handler (void *data)
{
    ThreadData *tdata = data;
    int res;

    res = hev_socks5_tunnel_main (tdata->path, tdata->fd);

    if (res < 0) {
        atomic_store_explicit (&last_error, res, memory_order_release);
        atomic_store_explicit (&service_state, HEV_STATE_FAILED,
                               memory_order_release);
    } else if (atomic_load_explicit (&stop_requested, memory_order_acquire)) {
        atomic_store_explicit (&last_error, 0, memory_order_release);
        atomic_store_explicit (&service_state, HEV_STATE_STOPPED,
                               memory_order_release);
    } else {
        /* run() returned without an explicit stop request. */
        atomic_store_explicit (&last_error, -ECANCELED, memory_order_release);
        atomic_store_explicit (&service_state, HEV_STATE_FAILED,
                               memory_order_release);
    }
    atomic_store_explicit (&is_running, 0, memory_order_release);
''')
replace_once(jni,
'''    if (atomic_load_explicit (&is_running, memory_order_acquire))
        goto exit;

    if (thread_joinable) {
        pthread_join (work_thread, NULL);
        thread_joinable = 0;
    }
''',
'''    {
        int state = atomic_load_explicit (&service_state, memory_order_acquire);
        if (state == HEV_STATE_STARTING || state == HEV_STATE_READY ||
            state == HEV_STATE_STOPPING)
            goto exit;
    }

    if (thread_joinable) {
        if (pthread_join (work_thread, NULL) != 0)
            goto exit;
        thread_joinable = 0;
    }

    /* Reject invalid caller-owned descriptors before a worker can race with fd reuse. */
    if (fd < 0 || fcntl (fd, F_GETFD) < 0) {
        int error = fd < 0 ? EBADF : errno;
        atomic_store_explicit (&last_error, -error, memory_order_release);
        atomic_store_explicit (&service_state, HEV_STATE_FAILED,
                               memory_order_release);
        goto exit;
    }
''')
replace_once(jni,
'''    atomic_store_explicit (&is_running, 1, memory_order_release);
    res = pthread_create (&work_thread, NULL, thread_handler, tdata);
    if (res != 0) {
        atomic_store_explicit (&is_running, 0, memory_order_release);
''',
'''    atomic_store_explicit (&stop_requested, 0, memory_order_release);
    atomic_store_explicit (&last_error, 0, memory_order_release);
    atomic_store_explicit (&service_state, HEV_STATE_STARTING, memory_order_release);
    atomic_store_explicit (&is_running, 1, memory_order_release);
    res = pthread_create (&work_thread, NULL, thread_handler, tdata);
    if (res != 0) {
        atomic_store_explicit (&is_running, 0, memory_order_release);
        atomic_store_explicit (&last_error, -res, memory_order_release);
        atomic_store_explicit (&service_state, HEV_STATE_FAILED, memory_order_release);
''')
replace_once(jni,
'''    if (atomic_load_explicit (&is_running, memory_order_acquire))
        hev_socks5_tunnel_quit ();
    res = pthread_join (work_thread, NULL);

    thread_joinable = 0;
    atomic_store_explicit (&is_running, 0, memory_order_release);
''',
'''    {
        int state = atomic_load_explicit (&service_state, memory_order_acquire);
        if (state == HEV_STATE_STARTING) {
            int expected = HEV_STATE_STARTING;
            atomic_store_explicit (&stop_requested, 1, memory_order_release);
            if (!atomic_compare_exchange_strong_explicit (
                    &service_state, &expected, HEV_STATE_STOPPING,
                    memory_order_acq_rel, memory_order_acquire)) {
                /* READY won the race; this thread now owns the stop signal. */
                if (expected == HEV_STATE_READY) {
                    atomic_store_explicit (&service_state, HEV_STATE_STOPPING,
                                           memory_order_release);
                    hev_socks5_tunnel_quit ();
                }
            }
        } else if (state == HEV_STATE_READY) {
            atomic_store_explicit (&stop_requested, 1, memory_order_release);
            atomic_store_explicit (&service_state, HEV_STATE_STOPPING,
                                   memory_order_release);
            hev_socks5_tunnel_quit ();
        }
    }
    res = pthread_join (work_thread, NULL);
    if (res == 0)
        thread_joinable = 0;
''')
replace_once(jni,
'''static jboolean
native_is_running (JNIEnv *env, jobject thiz)
{
    return atomic_load_explicit (&is_running, memory_order_acquire) ? JNI_TRUE :
                                                                      JNI_FALSE;
}

static jlongArray
''',
'''static jboolean
native_is_running (JNIEnv *env, jobject thiz)
{
    return atomic_load_explicit (&service_state, memory_order_acquire) ==
                   HEV_STATE_READY
               ? JNI_TRUE
               : JNI_FALSE;
}

static jint
native_get_state (JNIEnv *env, jobject thiz)
{
    return atomic_load_explicit (&service_state, memory_order_acquire);
}

static jint
native_get_last_error (JNIEnv *env, jobject thiz)
{
    return atomic_load_explicit (&last_error, memory_order_acquire);
}

static jlongArray
''')
replace_once(java,
'''    public static native boolean TProxyIsRunning();

    public static native long[] TProxyGetStats();
''',
'''    public static native boolean TProxyIsRunning();

    /** 0=STOPPED, 1=STARTING, 2=READY, 3=STOPPING, 4=FAILED. */
    public static native int TProxyGetState();

    /** Zero on success/clean stop; negative native error on failure. */
    public static native int TProxyGetLastError();

    public static native long[] TProxyGetStats();
''')

replace_once(jni,
'''    tdata = malloc (sizeof (ThreadData));
    if (!tdata)
        goto exit;
''',
'''    tdata = malloc (sizeof (ThreadData));
    if (!tdata) {
        atomic_store_explicit (&last_error, -ENOMEM, memory_order_release);
        atomic_store_explicit (&service_state, HEV_STATE_FAILED,
                               memory_order_release);
        goto exit;
    }
''')
replace_once(jni,
'''    if (!bytes) {
        free (tdata);
        goto exit;
    }
''',
'''    if (!bytes) {
        free (tdata);
        atomic_store_explicit (&last_error, -EINVAL, memory_order_release);
        atomic_store_explicit (&service_state, HEV_STATE_FAILED,
                               memory_order_release);
        goto exit;
    }
''')
replace_once(jni,
'''    if (!tdata->path) {
        free (tdata);
        goto exit;
    }
''',
'''    if (!tdata->path) {
        free (tdata);
        atomic_store_explicit (&last_error, -ENOMEM, memory_order_release);
        atomic_store_explicit (&service_state, HEV_STATE_FAILED,
                               memory_order_release);
        goto exit;
    }
''')

print("Applied readiness state changes to exact Hev 2.20.0 source anchors.")
