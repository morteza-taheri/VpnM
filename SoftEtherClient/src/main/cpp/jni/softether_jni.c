#include "softether_jni.h"
#include "softether_protocol.h"
#include "softether_crypto.h"
#include "native_handle_registry.h"
#include <android/log.h>
#include <string.h>
#include <stdlib.h>
#include <signal.h>

// SEC-01 (TOFU fingerprint pinning): implemented in crypto/aes_wrapper.c. It is
// declared here rather than in softether_crypto.h because this phase's
// authorized file set is limited to aes_wrapper.c and this file; the signature
// is kept byte-for-byte identical to the definition so the two translation
// units agree.
extern int ssl_get_peer_cert_fingerprint(ssl_context_t* ctx, uint8_t* out_sha256, size_t out_len);

#define TAG "SoftEtherJNI"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

// ---------------------------------------------------------------------------
// v1.0.51+: native -> Kotlin physical-network socket protector.
//
// softether_additional_connect() runs on a background pthread and creates the
// additional TCP socket AFTER tun0 exists. Without VpnService.protect() before
// connect(), that connect() is routed into the tunnel it is building and the
// session dies. Kotlin therefore registers the VpnService instance once per
// connection; the hook below is what the C core calls between socket_create()
// and socket_connect_timeout().
//
// Lifetime: the struct is owned by the connection (conn->protect_socket_ctx)
// and freed only in nativeDestroy, AFTER softether_destroy() has joined the
// background additional-connect thread — so no upcall can be in flight when
// the mutex is destroyed or the struct is freed. `released` makes a late or
// concurrent call fail closed rather than touch a cleared service ref.
//
// Threading: the additional-connect thread is a plain pthread that is NOT
// attached to the JVM, so every upcall resolves JNIEnv via GetEnv and attaches
// only when detached, detaching again before returning (a leaked attachment
// would keep the thread alive across teardown).
// ---------------------------------------------------------------------------
typedef struct {
    JavaVM* vm;
    jobject service;      // global ref to the host VpnService
    int released;         // 1 once the owner has detached this protector
    pthread_mutex_t lock; // guards `service` and `released`
} jni_socket_protector_t;

static JavaVM* g_vm = NULL;

// Calls the host's fail-closed protectAndBindSocket(int) on the registered service.
// Returns 0 only when the fd is protected and bound to a validated physical network.
static int jni_protect_upcall(jni_socket_protector_t* p, int fd) {
    if (p == NULL || p->vm == NULL || fd < 0) return -1;

    JNIEnv* env = NULL;
    int attached_here = 0;
    jint get = (*p->vm)->GetEnv(p->vm, (void**)&env, JNI_VERSION_1_6);
    if (get == JNI_EDETACHED) {
        if ((*p->vm)->AttachCurrentThread(p->vm, (JNIEnv**)&env, NULL) != JNI_OK) {
            LOGE("protect: AttachCurrentThread failed (fd=%d)", fd);
            return -1;
        }
        attached_here = 1;
    } else if (get != JNI_OK || env == NULL) {
        LOGE("protect: GetEnv failed (rc=%d, fd=%d)", (int)get, fd);
        return -1;
    }

    int result = -1;

    // Take a local ref under the lock: the owner may DeleteGlobalRef() the
    // service concurrently, and an object stays reachable while any local or
    // global reference to it exists.
    pthread_mutex_lock(&p->lock);
    jobject service = NULL;
    if (!p->released && p->service != NULL) {
        service = (*env)->NewLocalRef(env, p->service);
    }
    pthread_mutex_unlock(&p->lock);

    if (service == NULL) {
        LOGE("protect: no host service registered (fd=%d)", fd);
    } else {
        jclass cls = (*env)->GetObjectClass(env, service);
        if (cls == NULL) {
            LOGE("protect: GetObjectClass failed (fd=%d)", fd);
        } else {
            jmethodID mid = (*env)->GetMethodID(env, cls, "protectAndBindSocket", "(I)Z");
            if (mid == NULL) {
                LOGE("protect: protectAndBindSocket(int) not found (fd=%d)", fd);
            } else {
                jboolean ready = (*env)->CallBooleanMethod(env, service, mid, (jint)fd);
                if ((*env)->ExceptionCheck(env)) {
                    (*env)->ExceptionClear(env);
                    LOGE("protect: protectAndBindSocket threw (fd=%d)", fd);
                } else {
                    result = (ready == JNI_TRUE) ? 0 : -1;
                }
            }
            (*env)->DeleteLocalRef(env, cls);
        }
        (*env)->DeleteLocalRef(env, service);
    }

    if (attached_here) {
        (*p->vm)->DetachCurrentThread(p->vm);
    }
    return result;
}

static int jni_protect_socket_cb(void* ctx, int fd) {
    return jni_protect_upcall((jni_socket_protector_t*)ctx, fd);
}

// Detach and free a protector. Must only be called after the connection's
// background additional-connect thread has been joined.
static void jni_socket_protector_release(JNIEnv* env, jni_socket_protector_t* p) {
    if (p == NULL) return;

    pthread_mutex_lock(&p->lock);
    jobject service = p->service;
    p->service = NULL;
    p->released = 1;
    pthread_mutex_unlock(&p->lock);

    if (service != NULL) {
        (*env)->DeleteGlobalRef(env, service);
    }
    pthread_mutex_destroy(&p->lock);
    free(p);
}


// Registry-backed opaque JNI handles. The cleanup attribute guarantees one
// release on every C return path after a successful acquire.
static void se_handle_auto_release(se_handle_lease_t* lease) {
    if (lease != NULL && lease->active) {
        se_handle_status_t status = se_handle_release(lease);
        if (status != SE_HANDLE_OK) {
            LOGE("native handle lease release failed: %d", (int)status);
        }
    }
}

static int se_handle_acquire_for_jni(jlong raw, se_handle_access_t access,
                                     se_handle_lease_t* lease) {
    if (raw == 0) return 0;
    return se_handle_acquire((se_handle_token_t)(uint64_t)raw, access, lease) == SE_HANDLE_OK;
}

typedef struct {
    JNIEnv* env;
} se_jni_close_context_t;

static void se_jni_close_interrupt(void* connection, void* context) {
    (void)context;
    if (connection != NULL) softether_force_close_socket((softether_connection_t*)connection);
}

static void se_jni_close_destroy(void* connection, void* context) {
    se_jni_close_context_t* close_context = (se_jni_close_context_t*)context;
    softether_connection_t* conn = (softether_connection_t*)connection;
    if (conn == NULL) return;

    // softether_destroy() joins the additional-connect worker before freeing
    // conn. Keep the protector context alive until that join completes: the
    // worker may already have copied the callback/context pair and be inside
    // the Java protect() upcall. Clearing the fields before the join would be
    // an unsynchronized write racing with that reader.
    jni_socket_protector_t* protector = (jni_socket_protector_t*)conn->protect_socket_ctx;
    softether_destroy(conn);
    if (close_context != NULL && close_context->env != NULL) {
        jni_socket_protector_release(close_context->env, protector);
    }
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
    (void)reserved;
    g_vm = vm;
    signal(SIGPIPE, SIG_IGN);
    LOGD("JNI_OnLoad: SIGPIPE ignored");
    return JNI_VERSION_1_6;
}

// JNI Implementation for SoftEtherClient

JNIEXPORT jlong JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeCreate(
    JNIEnv *env, jobject thiz) {
    LOGD("nativeCreate called");
    
    softether_connection_t* conn = softether_create();
    if (conn == NULL) {
        LOGE("Failed to create connection");
        return 0;
    }
    
    se_handle_token_t token = 0;
    if (se_handle_register(conn, &token) != SE_HANDLE_OK) {
        LOGE("nativeCreate: handle registry full/unavailable");
        softether_destroy(conn);
        return 0;
    }
    return (jlong)token;
}

JNIEXPORT void JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeDestroy(
    JNIEnv *env, jobject thiz, jlong handle) {
    LOGD("nativeDestroy called");
    if (handle == 0) return;
    se_jni_close_context_t close_context = { .env = env };
    se_handle_status_t status = se_handle_close(
        (se_handle_token_t)(uint64_t)handle,
        se_jni_close_interrupt,
        se_jni_close_destroy,
        &close_context);
    if (status != SE_HANDLE_OK) {
        LOGW("nativeDestroy: registry close returned %d", (int)status);
    } else {
        LOGD("nativeDestroy completed");
    }
}

// v1.0.51 (ADDITIONAL-CONNECT-PROTECT): register the host VpnService instance
// as the per-connection socket protector. `protector` only has to expose
// `boolean protect(int)` — the app passes its SoftEtherVpnService.
// Returns true when the hook is armed; false means the caller must NOT dial an
// additional connection (the C core stays fail-closed either way).
JNIEXPORT jboolean JNICALL
Java_vn_unlimit_softether_client_SoftEtherClient_nativeSetSocketProtector(
    JNIEnv *env, jobject thiz, jlong handle, jobject protector) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeSetSocketProtector: invalid or closing native handle");
        return JNI_FALSE;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    if (protector == NULL || g_vm == NULL) {
        LOGE("nativeSetSocketProtector: invalid protector or JavaVM unavailable");
        return JNI_FALSE;
    }

    // Serialize the complete JNI-side context update with connect start and
    // other setter calls. connect_mutex is recursive because the core setter
    // takes it again to enforce the same contract for non-JNI callers.
    pthread_mutex_lock(&conn->connect_mutex);
    if (conn->state != STATE_DISCONNECTED) {
        pthread_mutex_unlock(&conn->connect_mutex);
        LOGW("nativeSetSocketProtector: rejected after connect has started");
        return JNI_FALSE;
    }

    jni_socket_protector_t* p = (jni_socket_protector_t*)conn->protect_socket_ctx;
    int created = 0;
    if (p == NULL) {
        p = (jni_socket_protector_t*)calloc(1, sizeof(jni_socket_protector_t));
        if (p == NULL) {
            pthread_mutex_unlock(&conn->connect_mutex);
            LOGE("nativeSetSocketProtector: out of memory");
            return JNI_FALSE;
        }
        if (pthread_mutex_init(&p->lock, NULL) != 0) {
            pthread_mutex_unlock(&conn->connect_mutex);
            LOGE("nativeSetSocketProtector: mutex init failed");
            free(p);
            return JNI_FALSE;
        }
        p->vm = g_vm;
        created = 1;
    }

    jobject global = (*env)->NewGlobalRef(env, protector);
    if (global == NULL) {
        pthread_mutex_unlock(&conn->connect_mutex);
        LOGE("nativeSetSocketProtector: NewGlobalRef failed");
        if (created) {
            pthread_mutex_destroy(&p->lock);
            free(p);
        }
        return JNI_FALSE;
    }

    pthread_mutex_lock(&p->lock);
    jobject old = p->service;
    p->service = global;
    p->released = 0;
    pthread_mutex_unlock(&p->lock);

    if (softether_set_socket_protector(conn, jni_protect_socket_cb, p) != 0) {
        pthread_mutex_lock(&p->lock);
        p->service = old;
        pthread_mutex_unlock(&p->lock);
        (*env)->DeleteGlobalRef(env, global);
        pthread_mutex_unlock(&conn->connect_mutex);
        if (created) {
            pthread_mutex_destroy(&p->lock);
            free(p);
        }
        LOGE("nativeSetSocketProtector: core rejected registration");
        return JNI_FALSE;
    }

    pthread_mutex_unlock(&conn->connect_mutex);
    if (old != NULL) {
        (*env)->DeleteGlobalRef(env, old);
    }

    LOGD("nativeSetSocketProtector: additional-connect protection armed");
    return JNI_TRUE;
}

JNIEXPORT jint JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeConnect(
    JNIEnv *env, jobject thiz, jlong handle, jstring host, jint port, 
    jstring username, jstring password) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeConnect: invalid or closing native handle");
        return ERR_UNKNOWN;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    LOGD("nativeConnect called");
    
    if (handle == 0) {
        LOGE("Invalid handle");
        return ERR_UNKNOWN;
    }
    
    const char* host_str = (*env)->GetStringUTFChars(env, host, NULL);
    const char* username_str = (*env)->GetStringUTFChars(env, username, NULL);
    const char* password_str = (*env)->GetStringUTFChars(env, password, NULL);
    
    if (host_str == NULL || username_str == NULL || password_str == NULL) {
        LOGE("Failed to get string parameters");
        if (host_str) (*env)->ReleaseStringUTFChars(env, host, host_str);
        if (username_str) (*env)->ReleaseStringUTFChars(env, username, username_str);
        if (password_str) (*env)->ReleaseStringUTFChars(env, password, password_str);
        return ERR_UNKNOWN;
    }
    int result = softether_connect(conn, host_str, port, username_str, password_str);
    
    (*env)->ReleaseStringUTFChars(env, host, host_str);
    (*env)->ReleaseStringUTFChars(env, username, username_str);
    (*env)->ReleaseStringUTFChars(env, password, password_str);
    
    return result;
}

JNIEXPORT jint JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeConnectWithHub(
    JNIEnv *env, jobject thiz, jlong handle, jstring host, jint port, 
    jstring username, jstring password, jstring hubName, jboolean useTcp,
    jstring clientProductName, jstring clientVersion, jint clientBuild,
    jstring clientOsName, jstring clientOsVersion, jstring clientOsProductId,
    jstring clientHostName, jstring clientIpAddress, jint clientPort,
    jstring serverHostName, jstring serverIpAddress, jint serverPort) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeConnectWithHub: invalid or closing native handle");
        return ERR_UNKNOWN;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    LOGD("nativeConnectWithHub called (useTcp=%d)", (int)useTcp);    
    if (handle == 0) {
        LOGE("Invalid handle");
        return ERR_UNKNOWN;
    }
    
    const char* host_str = (*env)->GetStringUTFChars(env, host, NULL);
    const char* username_str = (*env)->GetStringUTFChars(env, username, NULL);
    const char* password_str = (*env)->GetStringUTFChars(env, password, NULL);
    const char* hub_name_str = (*env)->GetStringUTFChars(env, hubName, NULL);
    const char* client_product_name_str = (*env)->GetStringUTFChars(env, clientProductName, NULL);
    const char* client_version_str = (*env)->GetStringUTFChars(env, clientVersion, NULL);
    const char* client_os_name_str = (*env)->GetStringUTFChars(env, clientOsName, NULL);
    const char* client_os_version_str = (*env)->GetStringUTFChars(env, clientOsVersion, NULL);
    const char* client_os_product_id_str = (*env)->GetStringUTFChars(env, clientOsProductId, NULL);
    const char* client_host_name_str = (*env)->GetStringUTFChars(env, clientHostName, NULL);
    const char* client_ip_address_str = (*env)->GetStringUTFChars(env, clientIpAddress, NULL);
    const char* server_host_name_str = (*env)->GetStringUTFChars(env, serverHostName, NULL);
    const char* server_ip_address_str = (*env)->GetStringUTFChars(env, serverIpAddress, NULL);
    
    if (host_str == NULL || username_str == NULL || password_str == NULL || hub_name_str == NULL ||
        client_product_name_str == NULL || client_version_str == NULL || client_os_name_str == NULL ||
        client_os_version_str == NULL || client_os_product_id_str == NULL || client_host_name_str == NULL ||
        client_ip_address_str == NULL || server_host_name_str == NULL || server_ip_address_str == NULL) {
        LOGE("Failed to get string parameters");
        if (host_str) (*env)->ReleaseStringUTFChars(env, host, host_str);
        if (username_str) (*env)->ReleaseStringUTFChars(env, username, username_str);
        if (password_str) (*env)->ReleaseStringUTFChars(env, password, password_str);
        if (hub_name_str) (*env)->ReleaseStringUTFChars(env, hubName, hub_name_str);
        if (client_product_name_str) (*env)->ReleaseStringUTFChars(env, clientProductName, client_product_name_str);
        if (client_version_str) (*env)->ReleaseStringUTFChars(env, clientVersion, client_version_str);
        if (client_os_name_str) (*env)->ReleaseStringUTFChars(env, clientOsName, client_os_name_str);
        if (client_os_version_str) (*env)->ReleaseStringUTFChars(env, clientOsVersion, client_os_version_str);
        if (client_os_product_id_str) (*env)->ReleaseStringUTFChars(env, clientOsProductId, client_os_product_id_str);
        if (client_host_name_str) (*env)->ReleaseStringUTFChars(env, clientHostName, client_host_name_str);
        if (client_ip_address_str) (*env)->ReleaseStringUTFChars(env, clientIpAddress, client_ip_address_str);
        if (server_host_name_str) (*env)->ReleaseStringUTFChars(env, serverHostName, server_host_name_str);
        if (server_ip_address_str) (*env)->ReleaseStringUTFChars(env, serverIpAddress, server_ip_address_str);
        return ERR_UNKNOWN;
    }

    // N-16: connect_mutex is now held by softether_connect_with_hub itself;
    // see softether_protocol.c. The lock used to live here, which left
    // nativeConnect() and softether_reconnect() — the other two paths into
    // the connect code — unserialised against softether_disconnect().
    int result = softether_connect_with_hub(conn, host_str, port, username_str, password_str, hub_name_str, (int)useTcp,
        client_product_name_str, client_version_str, (int)clientBuild,
        client_os_name_str, client_os_version_str, client_os_product_id_str,
        client_host_name_str, client_ip_address_str, (int)clientPort,
        server_host_name_str, server_ip_address_str, (int)serverPort);
    
    (*env)->ReleaseStringUTFChars(env, host, host_str);
    (*env)->ReleaseStringUTFChars(env, username, username_str);
    (*env)->ReleaseStringUTFChars(env, password, password_str);
    (*env)->ReleaseStringUTFChars(env, hubName, hub_name_str);
    (*env)->ReleaseStringUTFChars(env, clientProductName, client_product_name_str);
    (*env)->ReleaseStringUTFChars(env, clientVersion, client_version_str);
    (*env)->ReleaseStringUTFChars(env, clientOsName, client_os_name_str);
    (*env)->ReleaseStringUTFChars(env, clientOsVersion, client_os_version_str);
    (*env)->ReleaseStringUTFChars(env, clientOsProductId, client_os_product_id_str);
    (*env)->ReleaseStringUTFChars(env, clientHostName, client_host_name_str);
    (*env)->ReleaseStringUTFChars(env, clientIpAddress, client_ip_address_str);
    (*env)->ReleaseStringUTFChars(env, serverHostName, server_host_name_str);
    (*env)->ReleaseStringUTFChars(env, serverIpAddress, server_ip_address_str);
    
    return result;
}

JNIEXPORT void JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeSetAuthType(
    JNIEnv *env, jobject thiz, jlong handle, jint authType) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeSetAuthType: invalid or closing native handle");
        return;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    if (handle == 0) {
        LOGE("Invalid handle");
        return;
    }
    softether_set_auth_type(conn, (int)authType);
    LOGD("Auth type set to %d via JNI", (int)authType);
}

JNIEXPORT void JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeDisconnect(
    JNIEnv *env, jobject thiz, jlong handle) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeDisconnect: invalid or closing native handle");
        return;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    LOGD("nativeDisconnect called");
    
    if (handle == 0) {
        LOGE("Invalid handle");
        return;
    }
    
    // Check if connection is in a state that can be disconnected
    softether_state_t state = softether_get_state(conn);
    if (state == STATE_DISCONNECTED || state == STATE_DISCONNECTING) {
        LOGD("Connection already disconnected or disconnecting, state=%s", 
             softether_state_string(state));
        return;
    }
    
    LOGD("Disconnecting connection in state: %s", softether_state_string(state));
    softether_disconnect(conn);
    LOGD("nativeDisconnect completed");
}

JNIEXPORT jint JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeGetState(
    JNIEnv *env, jobject thiz, jlong handle) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeGetState: invalid or closing native handle");
        return STATE_DISCONNECTED;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    if (handle == 0) {
        return STATE_DISCONNECTED;
    }
    return (jint)softether_get_state(conn);
}

JNIEXPORT jint JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeSend(
    JNIEnv *env, jobject thiz, jlong handle, jbyteArray data, jint length) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeSend: invalid or closing native handle");
        return -1;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    if (handle == 0) {
        LOGE("Invalid handle");
        return -1;
    }

    // N-01: validate the requested length against the real array size before
    // handing it to the native layer. Without this, a Java caller could pass a
    // length larger than `data` and make softether_send read past the buffer.
    // Mirrors the bounds check in nativeSendSlice.
    if (data == NULL) {
        LOGE("Invalid data array");
        return -1;
    }
    if (length < 0) {
        LOGE("Invalid length: %d", length);
        return -1;
    }
    jsize array_len = (*env)->GetArrayLength(env, data);
    if (length > array_len) {
        LOGE("Send length out of bounds: length=%d array=%d", length, array_len);
        return -1;
    }

    jbyte* data_bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (data_bytes == NULL) {
        LOGE("Failed to get data bytes");
        return -1;
    }
    int result = softether_send(conn, (const uint8_t*)data_bytes, (size_t)length);
    
    (*env)->ReleaseByteArrayElements(env, data, data_bytes, JNI_ABORT);
    
    return result;
}

// Phase 13E: send a slice of the Java buffer without any copy on the
// Kotlin side (TUN read loop passes its scratch buffer + offset directly).
JNIEXPORT jint JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeSendSlice(
    JNIEnv *env, jobject thiz, jlong handle, jbyteArray data, jint offset, jint length) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeSendSlice: invalid or closing native handle");
        return -1;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    if (handle == 0) {
        LOGE("Invalid handle");
        return -1;
    }
    if (offset < 0 || length < 0) {
        LOGE("Invalid offset/length");
        return -1;
    }
    if (data == NULL) {
        LOGE("Null data array");
        return -1;
    }

    jsize array_len = (*env)->GetArrayLength(env, data);
    if ((jlong)offset + length > array_len) {
        LOGE("Slice out of bounds: offset=%d len=%d array=%d", offset, length, array_len);
        return -1;
    }

    jbyte* data_bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (data_bytes == NULL) {
        LOGE("Failed to get data bytes");
        return -1;
    }
    int result = softether_send(conn, (const uint8_t*)data_bytes + offset, (size_t)length);

    (*env)->ReleaseByteArrayElements(env, data, data_bytes, JNI_ABORT);

    return result;
}

JNIEXPORT jint JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeReceive(
    JNIEnv *env, jobject thiz, jlong handle, jbyteArray buffer, jint maxLength) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeReceive: invalid or closing native handle");
        return -1;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    if (handle == 0) {
        LOGE("Invalid handle");
        return -1;
    }

    // N-02: validate maxLength against the real array size. Without this, a
    // Java caller could pass a maxLength larger than `buffer` and make
    // softether_receive / the RUDP path memcpy past the end of it.
    if (buffer == NULL) {
        LOGE("Invalid buffer array");
        return -1;
    }
    if (maxLength < 0) {
        LOGE("Invalid maxLength: %d", maxLength);
        return -1;
    }
    jsize buffer_len = (*env)->GetArrayLength(env, buffer);
    if (maxLength > buffer_len) {
        LOGE("Receive maxLength out of bounds: maxLength=%d buffer=%d",
             maxLength, buffer_len);
        return -1;
    }

    jbyte* buffer_bytes = (*env)->GetByteArrayElements(env, buffer, NULL);
    if (buffer_bytes == NULL) {
        LOGE("Failed to get buffer bytes");
        return -1;
    }
    int result = softether_receive(conn, (uint8_t*)buffer_bytes, (size_t)maxLength);
    
    if (result > 0) {
        (*env)->ReleaseByteArrayElements(env, buffer, buffer_bytes, 0);
    } else {
        (*env)->ReleaseByteArrayElements(env, buffer, buffer_bytes, JNI_ABORT);
    }
    
    return result;
}

JNIEXPORT jint JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeGetSocketFd(
    JNIEnv *env, jobject thiz, jlong handle) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeGetSocketFd: invalid or closing native handle");
        return -1;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    if (handle == 0) {
        LOGE("Invalid handle for getSocketFd");
        return -1;
    }
    return conn->socket_fd;
}

// Phase 13D: receive multiple frames per JNI crossing.
// Returns total bytes written into `buffer` (0 = nothing available), or -1 on
// error. lengths[0..n-1] hold per-frame sizes; entries beyond n are zeroed,
// so callers detect the frame count by scanning for the first zero.
JNIEXPORT jint JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeReceiveBatch(
    JNIEnv *env, jobject thiz, jlong handle, jbyteArray buffer, jint maxLength,
    jintArray lengths, jint maxPackets, jintArray eventOut) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeReceiveBatch: invalid or closing native handle");
        return -1;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    if (handle == 0) {
        LOGE("Invalid handle");
        return -1;
    }
    if (buffer == NULL || lengths == NULL || eventOut == NULL ||
        maxPackets <= 0 || maxLength <= 0) {
        LOGE("Invalid arguments for receiveBatch");
        return -1;
    }
    if ((*env)->GetArrayLength(env, eventOut) < 1) {
        LOGE("receiveBatch eventOut too small");
        return -1;
    }

    // N-03: the existing check only rejects non-positive values; it never
    // compares them against the real array sizes. The native layer writes up
    // to `maxLength` bytes into `buffer` and up to `maxPackets` entries into
    // `lengths`, so both bounds must hold or we corrupt the Java heap.
    {
        jsize buffer_len = (*env)->GetArrayLength(env, buffer);
        if (maxLength > buffer_len) {
            LOGE("receiveBatch maxLength out of bounds: maxLength=%d buffer=%d",
                 maxLength, buffer_len);
            return -1;
        }
        jsize lengths_len = (*env)->GetArrayLength(env, lengths);
        if (maxPackets > lengths_len) {
            LOGE("receiveBatch maxPackets out of bounds: maxPackets=%d lengths=%d",
                 maxPackets, lengths_len);
            return -1;
        }
    }

    jbyte* buffer_bytes = (*env)->GetByteArrayElements(env, buffer, NULL);
    if (buffer_bytes == NULL) {
        LOGE("Failed to get buffer bytes");
        return -1;
    }
    jint* length_elems = (*env)->GetIntArrayElements(env, lengths, NULL);
    if (length_elems == NULL) {
        (*env)->ReleaseByteArrayElements(env, buffer, buffer_bytes, JNI_ABORT);
        LOGE("Failed to get lengths array");
        return -1;
    }

    jint* event_elems = (*env)->GetIntArrayElements(env, eventOut, NULL);
    if (event_elems == NULL) {
        (*env)->ReleaseIntArrayElements(env, lengths, length_elems, JNI_ABORT);
        (*env)->ReleaseByteArrayElements(env, buffer, buffer_bytes, JNI_ABORT);
        LOGE("Failed to get event array");
        return -1;
    }
    event_elems[0] = 0;
    uint32_t count = 0;
    softether_rx_event_t rx_event = SOFTETHER_RX_ERROR;
    int result = softether_receive_batch(conn, (uint8_t*)buffer_bytes, (uint32_t)maxLength,
                                         (uint32_t*)length_elems, (uint32_t)maxPackets,
                                         &count, &rx_event);
    event_elems[0] = (jint)rx_event;

    (*env)->ReleaseIntArrayElements(env, eventOut, event_elems, 0);
    (*env)->ReleaseIntArrayElements(env, lengths, length_elems, 0);
    if (result > 0) {
        (*env)->ReleaseByteArrayElements(env, buffer, buffer_bytes, 0);
    } else {
        (*env)->ReleaseByteArrayElements(env, buffer, buffer_bytes, JNI_ABORT);
    }

    return result;
}

JNIEXPORT void JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeSetMaxConnection(
    JNIEnv *env, jobject thiz, jlong handle, jint maxConnections) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeSetMaxConnection: invalid or closing native handle");
        return;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    if (handle == 0) {
        LOGE("Invalid handle for setMaxConnection");
        return;
    }
    if (maxConnections < 1) maxConnections = 1;
    if (maxConnections > MAX_SE_CONNECTIONS) maxConnections = MAX_SE_CONNECTIONS;
    conn->max_connection = maxConnections;
    LOGD("Set max_connection to %d", conn->max_connection);
}

// Phase 17: set half/full-duplex mode. halfConnection=1 -> half-duplex (directional
// C2S/S2C split, primary becomes C2S); halfConnection=0 -> full-duplex (all BOTH).
JNIEXPORT void JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeSetHalfConnection(
    JNIEnv *env, jobject thiz, jlong handle, jboolean halfConnection) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeSetHalfConnection: invalid or closing native handle");
        return;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    if (handle == 0) {
        LOGE("Invalid handle for setHalfConnection");
        return;
    }
    conn->half_connection = halfConnection ? 1 : 0;
    LOGD("Set half_connection to %d", conn->half_connection);
}

JNIEXPORT jint JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeGetNumConnections(
    JNIEnv *env, jobject thiz, jlong handle) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeGetNumConnections: invalid or closing native handle");
        return 0;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    if (handle == 0) return 0;
    return (jint)softether_get_num_connections(conn);
}

JNIEXPORT jintArray JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeGetAllSocketFds(
    JNIEnv *env, jobject thiz, jlong handle) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeGetAllSocketFds: invalid or closing native handle");
        return NULL;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    if (handle == 0) return NULL;

    int fds[MAX_SE_CONNECTIONS + 1];
    int count = softether_get_active_socket_fds(conn, fds, MAX_SE_CONNECTIONS + 1);

    if (count == 0) return NULL;

    jintArray arr = (*env)->NewIntArray(env, count);
    if (arr == NULL) return NULL;

    jint* jfds = (jint*)malloc(sizeof(jint) * count);
    if (jfds == NULL) return NULL;
    for (int i = 0; i < count; i++) {
        jfds[i] = (jint)fds[i];
    }
    (*env)->SetIntArrayRegion(env, arr, 0, count, jfds);
    free(jfds);

    LOGD("nativeGetAllSocketFds: returned %d FDs", count);
    return arr;
}

// Phase 13G: permanent traffic/health counters.
// Returns long[9]: { txPackets, txBytes, rxPackets, rxBytes, rxSkippedBlocks,
//                    rudpOverflowCount, rudpRxPackets, rudpTickGaps, rudpDataSuspended }
// or NULL when the handle is invalid.
JNIEXPORT jlongArray JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeGetStats(
    JNIEnv *env, jobject thiz, jlong handle) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeGetStats: invalid or closing native handle");
        return NULL;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    if (handle == 0) return NULL;

    softether_stats_t st;
    softether_get_stats(conn, &st);

    enum {
        IDX_TX_PACKETS, IDX_TX_BYTES, IDX_RX_PACKETS, IDX_RX_BYTES,
        IDX_RX_SKIPPED, IDX_RUDP_OVERFLOW, IDX_RUDP_RX, IDX_RUDP_GAPS,
        IDX_RUDP_SUSPENDED, IDX_COUNT
    };

    jlongArray arr = (*env)->NewLongArray(env, IDX_COUNT);
    if (arr == NULL) return NULL;

    jlong vals[IDX_COUNT];
    vals[IDX_TX_PACKETS] = (jlong)st.tx_packets;
    vals[IDX_TX_BYTES] = (jlong)st.tx_bytes;
    vals[IDX_RX_PACKETS] = (jlong)st.rx_packets;
    vals[IDX_RX_BYTES] = (jlong)st.rx_bytes;
    vals[IDX_RX_SKIPPED] = (jlong)st.rx_skipped_blocks;
    vals[IDX_RUDP_OVERFLOW] = (jlong)st.rudp_overflow_count;
    vals[IDX_RUDP_RX] = (jlong)st.rudp_rx_packets;
    vals[IDX_RUDP_GAPS] = (jlong)st.rudp_tick_gaps;
    vals[IDX_RUDP_SUSPENDED] = (jlong)st.rudp_data_suspended;

    (*env)->SetLongArrayRegion(env, arr, 0, IDX_COUNT, vals);
    return arr;
}

JNIEXPORT jint JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeGetRudpSocketFd(
    JNIEnv *env, jobject thiz, jlong handle) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeGetRudpSocketFd: invalid or closing native handle");
        return -1;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    if (handle == 0) return -1;

    // N-02 / N-12 discipline, applied to RUDP (BLOCK v1.0.78).
    //
    // This used to read `conn->rudp` and call rudp_get_udp_fd() with no claim at
    // all. softether_disconnect() takes the RUDP context out with take_rudp_ctx()
    // (a CAS to NULL) and then rudp_destroy()s it, so the sequence
    //   read conn->rudp -> [teardown: CAS to NULL, destroy, refcount 0, free]
    //   -> rudp_get_udp_fd(freed pointer)
    // was reachable and would dereference freed memory on the poller thread. The
    // NAT-T sibling below already snapshots its fd under connect_mutex for
    // exactly this reason; RUDP now does the same. connect_mutex is RECURSIVE
    // (softether_protocol.c:1039), so a same-thread call cannot deadlock, and
    // both Java callers (ConnectionController.kt:749 and :1471) run once per
    // connect, never in a poll loop.
    int fd = -1;
    pthread_mutex_lock(&conn->connect_mutex);
    if (conn->rudp != NULL) {
        fd = rudp_get_udp_fd(conn->rudp);
    }
    pthread_mutex_unlock(&conn->connect_mutex);
    return fd;
}

JNIEXPORT jint JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeGetNatTUdpSocketFd(
    JNIEnv *env, jobject thiz, jlong handle) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeGetNatTUdpSocketFd: invalid or closing native handle");
        return -1;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    if (handle == 0) return -1;
    // N-02 / N-12: snapshot the NAT-T transport and its fd under connect_mutex.
    // softether_disconnect() (which nulls / destroys conn->nat_t_transport)
    // runs serialized by connect_mutex, so taking it here guarantees the
    // pointer and the underlying udp_fd cannot be torn down while we read them.
    // We copy the int fd out before releasing the lock, so even a subsequent
    // free of conn after unlock cannot affect the returned value.
    int fd = -1;
    pthread_mutex_lock(&conn->connect_mutex);
    if (conn->using_nat_t && conn->nat_t_transport != NULL) {
        fd = rudp_transport_get_udp_fd(conn->nat_t_transport);
    }
    pthread_mutex_unlock(&conn->connect_mutex);
    return fd;
}

JNIEXPORT void JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeSetOption(
    JNIEnv *env, jobject thiz, jlong handle, jint option, jlong value) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeSetOption: invalid or closing native handle");
        return;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    LOGD("nativeSetOption called: option=%d, value=%ld", option, (long)value);
    
    if (handle == 0) {
        LOGE("Invalid handle");
        return;
    }
    
    switch (option) {
        case 1: // OPTION_TIMEOUT
            // N-06: range-check the jlong before casting to int. A value
            // outside [100, 120000] ms would either spin (too small) or hang
            // the connect budget far too long (too large).
            if (value < 100 || value > 120000) {
                LOGE("OPTION_TIMEOUT out of range [100,120000]: %ld", (long)value);
                break;
            }
            conn->timeout_ms = (int)value;
            LOGD("Set timeout to %d ms", conn->timeout_ms);
            break;
        case 4: // OPTION_UDP_PORT (seUdpPort) — enables the direct R-UDP stage
            // N-06: a UDP port must be a valid 1..65535 port number.
            if (value < 1 || value > 65535) {
                LOGE("OPTION_UDP_PORT out of range [1,65535]: %ld", (long)value);
                break;
            }
            conn->udp_port = (int)value;
            LOGD("Set UDP port to %d", conn->udp_port);
            break;
        case 5: // OPTION_UDP_ONLY — skip the doomed direct-TCP attempt
            // N-06: this is a boolean flag; only 0 or 1 are meaningful.
            if (value != 0 && value != 1) {
                LOGE("OPTION_UDP_ONLY must be 0 or 1: %ld", (long)value);
                break;
            }
            conn->udp_only = (int)value;
            LOGD("Set UDP-only to %d", conn->udp_only);
            break;
        default:
            LOGE("Unknown option: %d", option);
            break;
    }
}

JNIEXPORT jintArray JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeDoDhcp(
    JNIEnv *env, jobject thiz, jlong handle) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeDoDhcp: invalid or closing native handle");
        return NULL;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    if (handle == 0) {
        LOGE("Invalid handle for DHCP");
        return NULL;
    }
    dhcp_result_t result;
    memset(&result, 0, sizeof(result));

    int ret = softether_do_dhcp(conn, &result);

    // After DHCP success, resolve gateway MAC via ARP
    if (ret == 0 && result.success && result.gateway != 0) {
        conn->assigned_ip = result.assigned_ip;
        LOGD("DHCP success, resolving gateway MAC...");
        int arp_ret = softether_resolve_gateway(conn, result.gateway);
        if (arp_ret != 0) {
            LOGW("Gateway ARP resolution failed, falling back to DNS server");
            if (result.dns_server != 0) {
                softether_resolve_gateway(conn, result.dns_server);
            }
        }
    }

    // Return array: [success, assigned_ip, subnet_mask, gateway, dns_server, dns_server2, lease_time]
    jintArray arr = (*env)->NewIntArray(env, 7);
    if (arr == NULL) return NULL;

    jint values[7];
    values[0] = (ret == 0 && result.success) ? 1 : 0;
    values[1] = (jint)result.assigned_ip;
    values[2] = (jint)result.subnet_mask;
    values[3] = (jint)result.gateway;
    values[4] = (jint)result.dns_server;
    values[5] = (jint)result.dns_server2;
    values[6] = (jint)result.lease_time;

    (*env)->SetIntArrayRegion(env, arr, 0, 7, values);
    return arr;
}

JNIEXPORT void JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeForceCloseSocket(
    JNIEnv *env, jobject thiz, jlong handle) {
    if (handle == 0) return;
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_INTERRUPT, &lease)) return;
    softether_force_close_socket((softether_connection_t*)lease.connection);
}

// Set a stable client MAC before connect (local-bridge ARP stability).
JNIEXPORT void JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeSetClientMac(
    JNIEnv *env, jobject thiz, jlong handle, jbyteArray mac) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeSetClientMac: invalid or closing native handle");
        return;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    if (handle == 0 || mac == NULL) return;

    // N-05: softether_set_client_mac copies exactly 6 bytes out of the array,
    // so a shorter array would read past its end. Require exactly 6.
    jsize mac_len = (*env)->GetArrayLength(env, mac);
    if (mac_len != 6) {
        LOGE("setClientMac requires a 6-byte array, got %d", mac_len);
        return;
    }

    jbyte* m = (*env)->GetByteArrayElements(env, mac, NULL);
    if (m == NULL) return;
    softether_set_client_mac(conn, (const uint8_t*)m);
    (*env)->ReleaseByteArrayElements(env, mac, m, JNI_ABORT);
}

// Benchmark/diagnostics: return this session's virtual MAC (6 bytes) or NULL.
JNIEXPORT jbyteArray JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeGetClientMac(
    JNIEnv *env, jobject thiz, jlong handle) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeGetClientMac: invalid or closing native handle");
        return NULL;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    if (handle == 0) return NULL;
    jbyteArray arr = (*env)->NewByteArray(env, 6);
    if (arr == NULL) return NULL;
    (*env)->SetByteArrayRegion(env, arr, 0, 6, (jbyte*)conn->client_mac);
    return arr;
}

// Benchmark/diagnostics: send a raw L2 Ethernet frame (bypasses the
// auto-eth-header wrapping of softether_send). Returns bytes sent or -1.
JNIEXPORT jint JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeSendRaw(
    JNIEnv *env, jobject thiz, jlong handle, jbyteArray data, jint length) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeSendRaw: invalid or closing native handle");
        return -1;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    if (handle == 0 || data == NULL || length <= 0) return -1;

    // N-04: `length > 0` alone is not enough — it must also not exceed the
    // real array size, otherwise softether_send_raw reads past `data`.
    {
        jsize array_len = (*env)->GetArrayLength(env, data);
        if (length > array_len) {
            LOGE("SendRaw length out of bounds: length=%d array=%d", length, array_len);
            return -1;
        }
    }

    jbyte* buf = (*env)->GetByteArrayElements(env, data, NULL);
    if (buf == NULL) return -1;
    int ret = softether_send_raw(conn, (const uint8_t*)buf, (size_t)length);
    (*env)->ReleaseByteArrayElements(env, data, buf, JNI_ABORT);
    return ret;
}

// SEC-01 (TOFU fingerprint pinning): the SHA-256 fingerprint (32 bytes) of the
// certificate the peer presented on this connection's completed TLS handshake.
//
// Returns a 32-byte jbyteArray, or NULL when the handle is invalid, the
// connection has no live SSL object, or no peer certificate is available. The
// Kotlin side converts the bytes to lowercase hex and performs the TOFU
// comparison; this entry point is read-only and changes no verify policy.
JNIEXPORT jbyteArray JNICALL Java_vn_unlimit_softether_client_SoftEtherClient_nativeGetPeerFingerprint(
    JNIEnv *env, jobject thiz, jlong handle) {
    se_handle_lease_t lease __attribute__((cleanup(se_handle_auto_release))) = {0};
    if (!se_handle_acquire_for_jni(handle, SE_HANDLE_ACCESS_NORMAL, &lease)) {
        LOGW("nativeGetPeerFingerprint: invalid or closing native handle");
        return NULL;
    }
    softether_connection_t* conn = (softether_connection_t*)lease.connection;

    if (handle == 0) {
        LOGE("nativeGetPeerFingerprint: invalid handle");
        return NULL;
    }
    /*
     * SEC-F9: acquire the connection's SSL lifetime lock BEFORE reading
     * conn->ssl, and hold it across the fingerprint call. Teardown takes this
     * lock in WRITE mode while NULLing the slot and freeing the context; the
     * old code read the raw pointer first and only the helper locked later,
     * so a concurrent teardown could free/replace the context in that gap.
     */
    uint8_t fingerprint[32];
    pthread_rwlock_rdlock(&conn->ssl_lifetime_lock);
    ssl_context_t* ssl = (ssl_context_t*)conn->ssl;
    if (ssl == NULL) {
        pthread_rwlock_unlock(&conn->ssl_lifetime_lock);
        LOGE("nativeGetPeerFingerprint: no SSL context (handshake not complete)");
        return NULL;
    }
    int rc = ssl_get_peer_cert_fingerprint(ssl, fingerprint, sizeof(fingerprint));
    pthread_rwlock_unlock(&conn->ssl_lifetime_lock);
    if (rc != 0) {
        return NULL;
    }

    jbyteArray arr = (*env)->NewByteArray(env, 32);
    if (arr == NULL) return NULL;
    (*env)->SetByteArrayRegion(env, arr, 0, 32, (jbyte*)fingerprint);
    return arr;
}
