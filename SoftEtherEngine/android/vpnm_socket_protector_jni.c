/*
 * VpnM-owned JNI adapter for the official Cedar/Mayaqua socket-protection gate.
 *
 * Kotlin host contract:
 *   package vn.unlimit.softether.engine
 *   class OfficialSoftEtherSocketProtector {
 *       external fun nativeInstall(service: android.app.Service): Boolean
 *       external fun nativeClear(): Boolean
 *   }
 *
 * The supplied service must expose:
 *   @Keep fun protectAndBindSocket(fd: Int): Boolean
 *
 * IMPORTANT: nativeClear() is a lifetime barrier, not a native-session stop.
 * The caller must first stop and join every Cedar/Mayaqua worker that can
 * create sockets. nativeClear() then closes callback admission, waits for any
 * callback already in Java, and only afterwards releases the global reference.
 */

#include <jni.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>

#include "Mayaqua/Network.h"

#include "Mayaqua/vpnm_socket_protector.h"

typedef struct VpnMJniSocketProtector
{
    JavaVM *vm;
    jobject service_global;
    jmethodID protect_and_bind;
} VpnMJniSocketProtector;

static pthread_mutex_t g_registration_lock = PTHREAD_MUTEX_INITIALIZER;
static VpnMJniSocketProtector *g_registration = NULL;

static void clear_pending_exception(JNIEnv *env)
{
    if ((*env)->ExceptionCheck(env))
    {
        (*env)->ExceptionClear(env);
    }
}

static int vpnm_jni_protect_callback(void *context, int socket_fd)
{
    VpnMJniSocketProtector *protector = (VpnMJniSocketProtector *)context;
    JNIEnv *env = NULL;
    jobject service_local = NULL;
    jint get_result;
    int attached_here = 0;
    int result = -1;

    if (protector == NULL || protector->vm == NULL ||
        protector->service_global == NULL ||
        protector->protect_and_bind == NULL || socket_fd < 0)
    {
        return -1;
    }

    get_result = (*protector->vm)->GetEnv(
        protector->vm, (void **)&env, JNI_VERSION_1_6);

    if (get_result == JNI_EDETACHED)
    {
        if ((*protector->vm)->AttachCurrentThread(
                protector->vm, &env, NULL) != JNI_OK)
        {
            return -1;
        }
        attached_here = 1;
    }
    else if (get_result != JNI_OK || env == NULL)
    {
        return -1;
    }

    service_local = (*env)->NewLocalRef(env, protector->service_global);
    if (service_local == NULL || (*env)->ExceptionCheck(env))
    {
        clear_pending_exception(env);
        goto cleanup;
    }

    {
        jboolean protected_and_bound = (*env)->CallBooleanMethod(
            env, service_local, protector->protect_and_bind, (jint)socket_fd);

        if ((*env)->ExceptionCheck(env))
        {
            /* A Java exception is a protection failure, never a fallback. */
            clear_pending_exception(env);
            goto cleanup;
        }

        result = protected_and_bound == JNI_TRUE ? 0 : -1;
    }

cleanup:
    if (service_local != NULL)
    {
        (*env)->DeleteLocalRef(env, service_local);
    }

    if (attached_here)
    {
        (*protector->vm)->DetachCurrentThread(protector->vm);
    }

    return result;
}

/*
 * Register before Cedar/Mayaqua starts any worker capable of opening sockets.
 * A second registration is rejected; replacing a live service reference would
 * make teardown ownership ambiguous.
 */
JNIEXPORT jboolean JNICALL
Java_vn_unlimit_softether_engine_OfficialSoftEtherSocketProtector_nativeInstall(
    JNIEnv *env, jobject thiz, jobject service)
{
    VpnMJniSocketProtector *candidate = NULL;
    jclass service_class = NULL;
    jmethodID method = NULL;
    jobject global = NULL;
    JavaVM *vm = NULL;
    int installed = 0;

    (void)thiz;

    if (env == NULL || service == NULL ||
        (*env)->GetJavaVM(env, &vm) != JNI_OK || vm == NULL)
    {
        return JNI_FALSE;
    }

    service_class = (*env)->GetObjectClass(env, service);
    if (service_class == NULL || (*env)->ExceptionCheck(env))
    {
        clear_pending_exception(env);
        return JNI_FALSE;
    }

    method = (*env)->GetMethodID(
        env, service_class, "protectAndBindSocket", "(I)Z");
    if (method == NULL || (*env)->ExceptionCheck(env))
    {
        clear_pending_exception(env);
        (*env)->DeleteLocalRef(env, service_class);
        return JNI_FALSE;
    }

    global = (*env)->NewGlobalRef(env, service);
    (*env)->DeleteLocalRef(env, service_class);
    if (global == NULL || (*env)->ExceptionCheck(env))
    {
        clear_pending_exception(env);
        return JNI_FALSE;
    }

    candidate = (VpnMJniSocketProtector *)calloc(1, sizeof(*candidate));
    if (candidate == NULL)
    {
        (*env)->DeleteGlobalRef(env, global);
        return JNI_FALSE;
    }

    candidate->vm = vm;
    candidate->service_global = global;
    candidate->protect_and_bind = method;

    if (pthread_mutex_lock(&g_registration_lock) != 0)
    {
        (*env)->DeleteGlobalRef(env, global);
        free(candidate);
        return JNI_FALSE;
    }

    if (g_registration == NULL &&
        VpnMInstallSocketProtectCallback(
            vpnm_jni_protect_callback, candidate) == 0)
    {
        g_registration = candidate;
        installed = 1;
    }

    (void)pthread_mutex_unlock(&g_registration_lock);

    if (!installed)
    {
        (*env)->DeleteGlobalRef(env, global);
        free(candidate);
        return JNI_FALSE;
    }

    return JNI_TRUE;
}

/*
 * Call only after native session workers have been stopped and joined.
 * The gate's clear operation waits for every admitted Java callback before
 * this function deletes the global reference or frees its context.
 */
JNIEXPORT jboolean JNICALL
Java_vn_unlimit_softether_engine_OfficialSoftEtherSocketProtector_nativeClear(
    JNIEnv *env, jobject thiz)
{
    VpnMJniSocketProtector *old = NULL;

    (void)thiz;

    if (env == NULL || pthread_mutex_lock(&g_registration_lock) != 0)
    {
        return JNI_FALSE;
    }

    old = g_registration;
    if (old != NULL)
    {
        if (VpnMClearSocketProtectCallback() != 0)
        {
            /* Keep both the registration and global ref if the gate cannot
             * prove that every callback has left the context. */
            (void)pthread_mutex_unlock(&g_registration_lock);
            return JNI_FALSE;
        }
        g_registration = NULL;
    }

    (void)pthread_mutex_unlock(&g_registration_lock);

    if (old != NULL)
    {
        if (old->service_global != NULL)
        {
            (*env)->DeleteGlobalRef(env, old->service_global);
        }
        free(old);
    }
    return JNI_TRUE;
}

/*
 * Deterministic wiring probe for the exact Mayaqua IPv4 TCP connector patched
 * by apply_android_socket_protector.py. It attempts loopback 127.0.0.1:1;
 * the caller verifies that the installed Java callback was reached. The
 * expected connection refusal is harmless and no external host is contacted.
 */
JNIEXPORT jboolean JNICALL
Java_vn_unlimit_softether_engine_OfficialSoftEtherSocketProtector_nativeRunTcpLoopbackProbe(
    JNIEnv *env, jobject thiz)
{
    IP loopback;
    bool cancel_flag = false;
    SOCKET socket_fd;

    (void)env;
    (void)thiz;

    if (!StrToIP(&loopback, "127.0.0.1"))
    {
        return JNI_FALSE;
    }

    socket_fd = ConnectTimeoutIPv4(&loopback, 1, 1000, &cancel_flag);
    if (socket_fd != INVALID_SOCKET)
    {
        closesocket(socket_fd);
    }

    /* Callback reachability is measured independently by the bound Service. */
    return JNI_TRUE;
}


/*
 * Exercises the complete official NewTcpPair() path. This creates a real
 * loopback listener, protects/binds the outbound 127.0.0.1 client socket via
 * the patched Connect() funnel, accepts the peer, and releases both sockets.
 * No external endpoint is contacted.
 */
JNIEXPORT jboolean JNICALL
Java_vn_unlimit_softether_engine_OfficialSoftEtherSocketProtector_nativeRunTcpPairProbe(
    JNIEnv *env, jobject thiz)
{
    SOCK *left = NULL;
    SOCK *right = NULL;
    char outbound[] = "VpnM-NewTcpPair";
    char inbound[sizeof(outbound)] = {0};
    bool ok;
    bool transfer_ok = false;

    (void)env;
    (void)thiz;

    ok = NewTcpPair(&left, &right);
    if (!ok)
    {
        return JNI_FALSE;
    }

    if (left != NULL && right != NULL)
    {
        SetTimeout(left, 2000);
        SetTimeout(right, 2000);
        transfer_ok = SendAll(left, outbound, sizeof(outbound), false) &&
                      RecvAll(right, inbound, sizeof(inbound), false) &&
                      memcmp(outbound, inbound, sizeof(outbound)) == 0;
    }

    if (left != NULL)
    {
        Disconnect(left);
        ReleaseSock(left);
    }
    if (right != NULL)
    {
        Disconnect(right);
        ReleaseSock(right);
    }

    return transfer_ok ? JNI_TRUE : JNI_FALSE;
}

/*
 * Deterministic AF_INET6 stream-socket probe for the Android socket callback.
 * The production IPv6 connector callsite is independently guarded by the
 * patcher's exact-source anchor. This verifies the IPv6 TCP fd traverses the
 * fail-closed native/JNI/Service callback path without contacting a remote host.
 */
JNIEXPORT jboolean JNICALL
Java_vn_unlimit_softether_engine_OfficialSoftEtherSocketProtector_nativeRunTcp6LoopbackProbe(
    JNIEnv *env, jobject thiz)
{
    SOCKET socket_fd;
    int protect_result;

    (void)env;
    (void)thiz;

    socket_fd = socket(AF_INET6, SOCK_STREAM, IPPROTO_TCP);
    if (socket_fd == INVALID_SOCKET)
    {
        return JNI_FALSE;
    }

    protect_result = VpnMProtectOutboundSocket((int)socket_fd);
    closesocket(socket_fd);
    return protect_result == 0 ? JNI_TRUE : JNI_FALSE;
}

/*
 * Deterministic wiring probe for the patched ephemeral UDP constructors.
 * NewUDP4/NewUDP6 create a port-0 socket, which is the exact outbound UDP
 * path protected by apply_android_socket_protector.py. The Java Service
 * measures callback reachability; bind failure after protection is harmless.
 */
JNIEXPORT jboolean JNICALL
Java_vn_unlimit_softether_engine_OfficialSoftEtherSocketProtector_nativeRunUdpLoopbackProbe(
    JNIEnv *env, jobject thiz, jboolean ipv6)
{
    SOCK *sock;

    (void)env;
    (void)thiz;

    sock = ipv6 == JNI_TRUE ? NewUDP6(0, NULL) : NewUDP4(0, NULL);
    if (sock == NULL)
    {
        /* A failed protect/bind callback makes NewUDP return NULL: fail the probe. */
        return JNI_FALSE;
    }

    Disconnect(sock);
    ReleaseSock(sock);

    /* The caller also asserts that the bound Service observed the callback. */
    return JNI_TRUE;
}
