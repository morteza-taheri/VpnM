/*
 * VpnM JNI bridge for Mayaqua's Android forward-DNS callback gate.
 *
 * Kotlin contract:
 *   OfficialSoftEtherDnsResolver.resolveHostAddresses(String): Array<ByteArray>?
 * Each array is exactly 4 bytes (IPv4) or 16 bytes (IPv6).
 *
 * nativeClear() is a lifetime barrier, not a native-session stop. Stop and
 * join every Cedar/Mayaqua worker that can enter DnsResolver() before clear.
 */

#include <jni.h>
#include <pthread.h>
#include <stdlib.h>
#include <sys/socket.h>

#include "Mayaqua/vpnm_dns_resolver.h"

typedef struct VpnMJniDnsResolver
{
    JavaVM *vm;
    jobject resolver_global;
    jmethodID resolve_host_addresses;
} VpnMJniDnsResolver;

static pthread_mutex_t g_dns_registration_lock = PTHREAD_MUTEX_INITIALIZER;
static VpnMJniDnsResolver *g_dns_registration = NULL;

static void clear_exception(JNIEnv *env)
{
    if ((*env)->ExceptionCheck(env))
    {
        (*env)->ExceptionClear(env);
    }
}

static int vpnm_jni_dns_callback(void *opaque, const char *hostname,
                                 VpnMDnsAddress *addresses,
                                 unsigned int capacity,
                                 unsigned int *address_count)
{
    VpnMJniDnsResolver *resolver = (VpnMJniDnsResolver *)opaque;
    JNIEnv *env = NULL;
    jobject local_resolver = NULL;
    jstring j_hostname = NULL;
    jobjectArray java_addresses = NULL;
    jclass byte_array_class = NULL;
    jint env_result;
    int attached_here = 0;
    int result = -1;
    jsize length;
    jsize i;
    unsigned int count = 0;

    if (address_count != NULL)
    {
        *address_count = 0;
    }

    if (resolver == NULL || resolver->vm == NULL ||
        resolver->resolver_global == NULL ||
        resolver->resolve_host_addresses == NULL || hostname == NULL ||
        addresses == NULL || address_count == NULL || capacity == 0)
    {
        return -1;
    }

    env_result = (*resolver->vm)->GetEnv(resolver->vm, (void **)&env,
                                         JNI_VERSION_1_6);
    if (env_result == JNI_EDETACHED)
    {
        if ((*resolver->vm)->AttachCurrentThread(
                resolver->vm, (JNIEnv **)&env, NULL) != JNI_OK)
        {
            return -1;
        }
        attached_here = 1;
    }
    else if (env_result != JNI_OK || env == NULL)
    {
        return -1;
    }

    local_resolver = (*env)->NewLocalRef(env, resolver->resolver_global);
    if (local_resolver == NULL || (*env)->ExceptionCheck(env))
    {
        clear_exception(env);
        goto cleanup;
    }

    j_hostname = (*env)->NewStringUTF(env, hostname);
    if (j_hostname == NULL || (*env)->ExceptionCheck(env))
    {
        clear_exception(env);
        goto cleanup;
    }

    java_addresses = (jobjectArray)(*env)->CallObjectMethod(
        env, local_resolver, resolver->resolve_host_addresses, j_hostname);
    if ((*env)->ExceptionCheck(env))
    {
        clear_exception(env);
        goto cleanup;
    }
    if (java_addresses == NULL)
    {
        goto cleanup;
    }

    length = (*env)->GetArrayLength(env, java_addresses);
    /* Never silently truncate or return a partial DNS answer. */
    if (length <= 0 || (unsigned int)length > capacity)
    {
        goto cleanup;
    }

    byte_array_class = (*env)->FindClass(env, "[B");
    if (byte_array_class == NULL || (*env)->ExceptionCheck(env))
    {
        clear_exception(env);
        goto cleanup;
    }

    for (i = 0; i < length; ++i)
    {
        jobject item_object = (*env)->GetObjectArrayElement(
            env, java_addresses, i);
        jbyteArray item;
        jsize item_length;
        if (item_object == NULL || (*env)->ExceptionCheck(env))
        {
            clear_exception(env);
            goto cleanup;
        }
        if (!(*env)->IsInstanceOf(env, item_object, byte_array_class) ||
            (*env)->ExceptionCheck(env))
        {
            clear_exception(env);
            (*env)->DeleteLocalRef(env, item_object);
            goto cleanup;
        }
        item = (jbyteArray)item_object;
        item_length = (*env)->GetArrayLength(env, item);
        if ((*env)->ExceptionCheck(env) ||
            (item_length != 4 && item_length != 16))
        {
            clear_exception(env);
            (*env)->DeleteLocalRef(env, item);
            goto cleanup;
        }

        addresses[count].family = item_length == 4 ? AF_INET : AF_INET6;
        (*env)->GetByteArrayRegion(env, item, 0, item_length,
                                   (jbyte *)addresses[count].bytes);
        if ((*env)->ExceptionCheck(env))
        {
            clear_exception(env);
            (*env)->DeleteLocalRef(env, item);
            goto cleanup;
        }
        ++count;
        (*env)->DeleteLocalRef(env, item);
    }

    if (count > 0)
    {
        *address_count = count;
        result = 0;
    }

cleanup:
    if (byte_array_class != NULL) (*env)->DeleteLocalRef(env, byte_array_class);
    if (java_addresses != NULL) (*env)->DeleteLocalRef(env, java_addresses);
    if (j_hostname != NULL) (*env)->DeleteLocalRef(env, j_hostname);
    if (local_resolver != NULL) (*env)->DeleteLocalRef(env, local_resolver);
    if (attached_here) (*resolver->vm)->DetachCurrentThread(resolver->vm);
    return result;
}

JNIEXPORT jboolean JNICALL
Java_vn_unlimit_softether_engine_OfficialSoftEtherDnsResolver_nativeInstall(
    JNIEnv *env, jobject thiz)
{
    VpnMJniDnsResolver *candidate;
    jclass resolver_class;
    jmethodID method;
    jobject global;
    JavaVM *vm = NULL;
    int installed = 0;

    if (env == NULL || thiz == NULL ||
        (*env)->GetJavaVM(env, &vm) != JNI_OK || vm == NULL)
    {
        return JNI_FALSE;
    }

    resolver_class = (*env)->GetObjectClass(env, thiz);
    if (resolver_class == NULL || (*env)->ExceptionCheck(env))
    {
        clear_exception(env);
        return JNI_FALSE;
    }

    method = (*env)->GetMethodID(
        env, resolver_class, "resolveHostAddresses",
        "(Ljava/lang/String;)[[B");
    if (method == NULL || (*env)->ExceptionCheck(env))
    {
        clear_exception(env);
        (*env)->DeleteLocalRef(env, resolver_class);
        return JNI_FALSE;
    }

    global = (*env)->NewGlobalRef(env, thiz);
    (*env)->DeleteLocalRef(env, resolver_class);
    if (global == NULL || (*env)->ExceptionCheck(env))
    {
        clear_exception(env);
        return JNI_FALSE;
    }

    candidate = (VpnMJniDnsResolver *)calloc(1, sizeof(*candidate));
    if (candidate == NULL)
    {
        (*env)->DeleteGlobalRef(env, global);
        return JNI_FALSE;
    }
    candidate->vm = vm;
    candidate->resolver_global = global;
    candidate->resolve_host_addresses = method;

    if (pthread_mutex_lock(&g_dns_registration_lock) != 0)
    {
        (*env)->DeleteGlobalRef(env, global);
        free(candidate);
        return JNI_FALSE;
    }

    if (g_dns_registration == NULL &&
        VpnMInstallDnsResolveCallback(vpnm_jni_dns_callback, candidate) == 0)
    {
        g_dns_registration = candidate;
        installed = 1;
    }
    (void)pthread_mutex_unlock(&g_dns_registration_lock);

    if (!installed)
    {
        (*env)->DeleteGlobalRef(env, global);
        free(candidate);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_vn_unlimit_softether_engine_OfficialSoftEtherDnsResolver_nativeClear(
    JNIEnv *env, jobject thiz)
{
    VpnMJniDnsResolver *old = NULL;
    (void)thiz;

    if (env == NULL || pthread_mutex_lock(&g_dns_registration_lock) != 0)
    {
        return JNI_FALSE;
    }

    old = g_dns_registration;
    if (old != NULL)
    {
        if (VpnMClearDnsResolveCallback() != 0)
        {
            (void)pthread_mutex_unlock(&g_dns_registration_lock);
            return JNI_FALSE;
        }
        g_dns_registration = NULL;
    }
    (void)pthread_mutex_unlock(&g_dns_registration_lock);

    if (old != NULL)
    {
        if (old->resolver_global != NULL)
        {
            (*env)->DeleteGlobalRef(env, old->resolver_global);
        }
        free(old);
    }
    return JNI_TRUE;
}
