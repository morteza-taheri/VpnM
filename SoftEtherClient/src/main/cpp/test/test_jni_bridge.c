#include "../jni/softether_jni.h"
#include "native_test.h"
#include "softether_protocol.h"
#include <string.h>
#include <stdlib.h>
#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/if_tun.h>
#include <net/if.h>
#include <poll.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/uio.h>
#include <unistd.h>

#define TAG "TestJNIBridge"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

// Helper function to create NativeTestResult jobject from native_test_result_t
static jobject create_test_result(JNIEnv *env, const native_test_result_t* native_result) {
    jclass result_class = (*env)->FindClass(env, "vn/unlimit/softether/test/model/NativeTestResult");
    if (result_class == NULL) {
        LOGE("Failed to find NativeTestResult class");
        return NULL;
    }
    
    jmethodID constructor = (*env)->GetMethodID(env, result_class, "<init>",
                                                 "(ZILjava/lang/String;J)V");
    if (constructor == NULL) {
        LOGE("Failed to find NativeTestResult constructor");
        return NULL;
    }
    
    jstring message = (*env)->NewStringUTF(env, native_result->message);
    
    jobject result = (*env)->NewObject(env, result_class, constructor,
                                       native_result->success ? JNI_TRUE : JNI_FALSE,
                                       native_result->error_code,
                                       message,
                                       (jlong)native_result->duration_ms);
    
    (*env)->DeleteLocalRef(env, message);
    (*env)->DeleteLocalRef(env, result_class);
    
    return result;
}

// JNI implementations for test functions

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestTcpConnection(
    JNIEnv *env, jobject thiz, jstring host, jint port, jint timeoutMs) {
    
    LOGD("nativeTestTcpConnection called");
    
    native_test_config_t config = {0};
    config.host = (*env)->GetStringUTFChars(env, host, NULL);
    config.port = port;
    config.timeout_ms = timeoutMs;
    config.packet_count = 0;
    config.packet_size = 0;
    config.duration_seconds = 0;
    
    if (config.host == NULL) {
        native_test_result_t error_result = {0};
        test_result_init(&error_result, false, ERR_TCP_CONNECT,
                        "Failed to get host string", 0);
        return create_test_result(env, &error_result);
    }
    
    native_test_result_t result = test_tcp_connection(&config);
    
    (*env)->ReleaseStringUTFChars(env, host, config.host);
    
    return create_test_result(env, &result);
}

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestTlsHandshake(
    JNIEnv *env, jobject thiz, jstring host, jint port, jint timeoutMs) {
    
    LOGD("nativeTestTlsHandshake called");
    
    native_test_config_t config = {0};
    config.host = (*env)->GetStringUTFChars(env, host, NULL);
    config.port = port;
    config.timeout_ms = timeoutMs;
    
    if (config.host == NULL) {
        native_test_result_t error_result = {0};
        test_result_init(&error_result, false, ERR_TLS_HANDSHAKE,
                        "Failed to get host string", 0);
        return create_test_result(env, &error_result);
    }
    
    native_test_result_t result = test_tls_handshake(&config);
    
    (*env)->ReleaseStringUTFChars(env, host, config.host);
    
    return create_test_result(env, &result);
}

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestSoftEtherHandshake(
    JNIEnv *env, jobject thiz, jstring host, jint port, jint timeoutMs) {
    
    LOGD("nativeTestSoftEtherHandshake called");
    
    native_test_config_t config = {0};
    config.host = (*env)->GetStringUTFChars(env, host, NULL);
    config.port = port;
    config.timeout_ms = timeoutMs;
    
    if (config.host == NULL) {
        native_test_result_t error_result = {0};
        test_result_init(&error_result, false, ERR_PROTOCOL_VERSION,
                        "Failed to get host string", 0);
        return create_test_result(env, &error_result);
    }
    
    native_test_result_t result = test_softether_handshake(&config);
    
    (*env)->ReleaseStringUTFChars(env, host, config.host);
    
    return create_test_result(env, &result);
}

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestAuthentication(
    JNIEnv *env, jobject thiz, jstring host, jint port,
    jstring username, jstring password, jint timeoutMs) {
    
    LOGD("nativeTestAuthentication called");
    
    native_test_config_t config = {0};
    config.host = (*env)->GetStringUTFChars(env, host, NULL);
    config.port = port;
    config.username = (*env)->GetStringUTFChars(env, username, NULL);
    config.password = (*env)->GetStringUTFChars(env, password, NULL);
    config.timeout_ms = timeoutMs;
    
    if (config.host == NULL || config.username == NULL || config.password == NULL) {
        if (config.host) (*env)->ReleaseStringUTFChars(env, host, config.host);
        if (config.username) (*env)->ReleaseStringUTFChars(env, username, config.username);
        if (config.password) (*env)->ReleaseStringUTFChars(env, password, config.password);
        
        native_test_result_t error_result = {0};
        test_result_init(&error_result, false, ERR_AUTHENTICATION,
                        "Failed to get parameters", 0);
        return create_test_result(env, &error_result);
    }
    
    native_test_result_t result = test_authentication(&config);
    
    (*env)->ReleaseStringUTFChars(env, host, config.host);
    (*env)->ReleaseStringUTFChars(env, username, config.username);
    (*env)->ReleaseStringUTFChars(env, password, config.password);
    
    return create_test_result(env, &result);
}

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestSession(
    JNIEnv *env, jobject thiz, jstring host, jint port,
    jstring username, jstring password, jint timeoutMs) {
    
    LOGD("nativeTestSession called");
    
    native_test_config_t config = {0};
    config.host = (*env)->GetStringUTFChars(env, host, NULL);
    config.port = port;
    config.username = (*env)->GetStringUTFChars(env, username, NULL);
    config.password = (*env)->GetStringUTFChars(env, password, NULL);
    config.timeout_ms = timeoutMs;
    
    if (config.host == NULL || config.username == NULL || config.password == NULL) {
        if (config.host) (*env)->ReleaseStringUTFChars(env, host, config.host);
        if (config.username) (*env)->ReleaseStringUTFChars(env, username, config.username);
        if (config.password) (*env)->ReleaseStringUTFChars(env, password, config.password);
        
        native_test_result_t error_result = {0};
        test_result_init(&error_result, false, ERR_SESSION,
                        "Failed to get parameters", 0);
        return create_test_result(env, &error_result);
    }
    
    native_test_result_t result = test_session(&config);
    
    (*env)->ReleaseStringUTFChars(env, host, config.host);
    (*env)->ReleaseStringUTFChars(env, username, config.username);
    (*env)->ReleaseStringUTFChars(env, password, config.password);
    
    return create_test_result(env, &result);
}

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestDataTransmission(
    JNIEnv *env, jobject thiz, jstring host, jint port,
    jstring username, jstring password, jint packetCount,
    jint packetSize, jint timeoutMs) {
    
    LOGD("nativeTestDataTransmission called");
    
    native_test_config_t config = {0};
    config.host = (*env)->GetStringUTFChars(env, host, NULL);
    config.port = port;
    config.username = (*env)->GetStringUTFChars(env, username, NULL);
    config.password = (*env)->GetStringUTFChars(env, password, NULL);
    config.timeout_ms = timeoutMs;
    config.packet_count = packetCount;
    config.packet_size = packetSize;
    
    if (config.host == NULL || config.username == NULL || config.password == NULL) {
        if (config.host) (*env)->ReleaseStringUTFChars(env, host, config.host);
        if (config.username) (*env)->ReleaseStringUTFChars(env, username, config.username);
        if (config.password) (*env)->ReleaseStringUTFChars(env, password, config.password);
        
        native_test_result_t error_result = {0};
        test_result_init(&error_result, false, ERR_DATA_TRANSMISSION,
                        "Failed to get parameters", 0);
        return create_test_result(env, &error_result);
    }
    
    native_test_result_t result = test_data_transmission(&config);
    
    (*env)->ReleaseStringUTFChars(env, host, config.host);
    (*env)->ReleaseStringUTFChars(env, username, config.username);
    (*env)->ReleaseStringUTFChars(env, password, config.password);
    
    return create_test_result(env, &result);
}

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestKeepalive(
    JNIEnv *env, jobject thiz, jstring host, jint port,
    jstring username, jstring password, jint durationSeconds, jint timeoutMs) {
    
    LOGD("nativeTestKeepalive called");
    
    native_test_config_t config = {0};
    config.host = (*env)->GetStringUTFChars(env, host, NULL);
    config.port = port;
    config.username = (*env)->GetStringUTFChars(env, username, NULL);
    config.password = (*env)->GetStringUTFChars(env, password, NULL);
    config.timeout_ms = timeoutMs;
    config.duration_seconds = durationSeconds;
    
    if (config.host == NULL || config.username == NULL || config.password == NULL) {
        if (config.host) (*env)->ReleaseStringUTFChars(env, host, config.host);
        if (config.username) (*env)->ReleaseStringUTFChars(env, username, config.username);
        if (config.password) (*env)->ReleaseStringUTFChars(env, password, config.password);
        
        native_test_result_t error_result = {0};
        test_result_init(&error_result, false, ERR_DATA_TRANSMISSION,
                        "Failed to get parameters", 0);
        return create_test_result(env, &error_result);
    }
    
    native_test_result_t result = test_keepalive(&config);
    
    (*env)->ReleaseStringUTFChars(env, host, config.host);
    (*env)->ReleaseStringUTFChars(env, username, config.username);
    (*env)->ReleaseStringUTFChars(env, password, config.password);
    
    return create_test_result(env, &result);
}

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestFullLifecycle(
    JNIEnv *env, jobject thiz, jstring host, jint port,
    jstring username, jstring password, jint timeoutMs) {
    
    LOGD("nativeTestFullLifecycle called");
    
    native_test_config_t config = {0};
    config.host = (*env)->GetStringUTFChars(env, host, NULL);
    config.port = port;
    config.username = (*env)->GetStringUTFChars(env, username, NULL);
    config.password = (*env)->GetStringUTFChars(env, password, NULL);
    config.timeout_ms = timeoutMs;
    
    if (config.host == NULL || config.username == NULL || config.password == NULL) {
        if (config.host) (*env)->ReleaseStringUTFChars(env, host, config.host);
        if (config.username) (*env)->ReleaseStringUTFChars(env, username, config.username);
        if (config.password) (*env)->ReleaseStringUTFChars(env, password, config.password);
        
        native_test_result_t error_result = {0};
        test_result_init(&error_result, false, ERR_UNKNOWN,
                        "Failed to get parameters", 0);
        return create_test_result(env, &error_result);
    }
    
    native_test_result_t result = test_full_lifecycle(&config);
    
    (*env)->ReleaseStringUTFChars(env, host, config.host);
    (*env)->ReleaseStringUTFChars(env, username, config.username);
    (*env)->ReleaseStringUTFChars(env, password, config.password);
    
    return create_test_result(env, &result);
}

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestDhcp(
    JNIEnv *env, jobject thiz, jstring host, jint port,
    jstring username, jstring password, jint timeoutMs) {
    
    LOGD("nativeTestDhcp called");
    
    native_test_config_t config = {0};
    config.host = (*env)->GetStringUTFChars(env, host, NULL);
    config.port = port;
    config.username = (*env)->GetStringUTFChars(env, username, NULL);
    config.password = (*env)->GetStringUTFChars(env, password, NULL);
    config.timeout_ms = timeoutMs;
    
    if (config.host == NULL || config.username == NULL || config.password == NULL) {
        if (config.host) (*env)->ReleaseStringUTFChars(env, host, config.host);
        if (config.username) (*env)->ReleaseStringUTFChars(env, username, config.username);
        if (config.password) (*env)->ReleaseStringUTFChars(env, password, config.password);
        
        native_test_result_t error_result = {0};
        test_result_init(&error_result, false, ERR_SESSION,
                        "Failed to get parameters", 0);
        return create_test_result(env, &error_result);
    }
    
    native_test_result_t result = test_dhcp(&config);
    
    (*env)->ReleaseStringUTFChars(env, host, config.host);
    (*env)->ReleaseStringUTFChars(env, username, config.username);
    (*env)->ReleaseStringUTFChars(env, password, config.password);
    
    return create_test_result(env, &result);
}

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestInternetConnectivity(
    JNIEnv *env, jobject thiz, jstring host, jint port,
    jstring username, jstring password, jint timeoutMs) {
    
    LOGD("nativeTestInternetConnectivity called");
    
    native_test_config_t config = {0};
    config.host = (*env)->GetStringUTFChars(env, host, NULL);
    config.port = port;
    config.username = (*env)->GetStringUTFChars(env, username, NULL);
    config.password = (*env)->GetStringUTFChars(env, password, NULL);
    config.timeout_ms = timeoutMs;
    
    if (config.host == NULL || config.username == NULL || config.password == NULL) {
        if (config.host) (*env)->ReleaseStringUTFChars(env, host, config.host);
        if (config.username) (*env)->ReleaseStringUTFChars(env, username, config.username);
        if (config.password) (*env)->ReleaseStringUTFChars(env, password, config.password);
        
        native_test_result_t error_result = {0};
        test_result_init(&error_result, false, ERR_DATA_TRANSMISSION,
                        "Failed to get parameters", 0);
        return create_test_result(env, &error_result);
    }
    
    native_test_result_t result = test_internet_connectivity(&config);
    
    (*env)->ReleaseStringUTFChars(env, host, config.host);
    (*env)->ReleaseStringUTFChars(env, username, config.username);
    (*env)->ReleaseStringUTFChars(env, password, config.password);
    
    return create_test_result(env, &result);
}

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestRudpV2Loopback(
    JNIEnv *env, jobject thiz) {
    
    LOGD("nativeTestRudpV2Loopback called");
    
    native_test_result_t result = test_rudp_v2_loopback();
    
    return create_test_result(env, &result);
}

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestRudpTransportLoopback(
    JNIEnv *env, jobject thiz) {
    
    LOGD("nativeTestRudpTransportLoopback called");
    
    native_test_result_t result = test_rudp_transport_loopback();
    
    return create_test_result(env, &result);
}

// F.28AI — JNI bridge for native race stress tests

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestA3NatTForceCloseVsDestroy(
    JNIEnv *env, jobject thiz, jint iterations) {
    
    LOGD("nativeTestA3NatTForceCloseVsDestroy called with iterations=%d", iterations);
    
    native_test_result_t result = test_a3_nat_t_force_close_vs_destroy((int)iterations);
    
    return create_test_result(env, &result);
}

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestA6NatTStress(
    JNIEnv *env, jobject thiz, jint iterations) {
    
    LOGD("nativeTestA6NatTStress called with iterations=%d", iterations);
    
    native_test_result_t result = test_a6_nat_t_stress((int)iterations);
    
    return create_test_result(env, &result);
}

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestB3DhcpVsDisconnect(
    JNIEnv *env, jobject thiz, jint iterations) {
    
    LOGD("nativeTestB3DhcpVsDisconnect called with iterations=%d", iterations);
    
    native_test_result_t result = test_b3_dhcp_vs_disconnect((int)iterations);
    
    return create_test_result(env, &result);
}

// F.28AL-B — JNI bridge for the B3s DHCP success/disconnect race harness.
// Case IDs mirror native_test.h B3S_CASE_* (1=C1, 2=C2, 3=C3, 4=C4, 5=C5, 6=C6).
// TEST-ONLY: exercises the raw framed data channel with a test-side responder;
// no production code path is altered.
JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestB3sDhcpSuccessRace(
    JNIEnv *env, jobject thiz, jint caseId, jint iterations) {

    LOGD("nativeTestB3sDhcpSuccessRace called with caseId=%d iterations=%d",
         caseId, iterations);

    native_test_result_t result =
        test_b3s_dhcp_success_race((int)caseId, (int)iterations);

    return create_test_result(env, &result);
}

// FIX-NATIVE-P0-BOUNDS — bridge wrappers for the JNI array-length validation
// tests (N-01..N-05) and the RUDP lock-leak test (N-08). The length tests need
// the live JNIEnv to build the deliberately wrong arrays, so they are driven
// from here; the assertions themselves live in native_test.c.

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestNativeSendRejectsOversizedLength(
    JNIEnv *env, jobject thiz) {
    LOGD("nativeTestNativeSendRejectsOversizedLength called");
    native_test_result_t result = test_nativeSend_rejectsOversizedLength(env);
    return create_test_result(env, &result);
}

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestNativeReceiveRejectsOversizedMaxLength(
    JNIEnv *env, jobject thiz) {
    LOGD("nativeTestNativeReceiveRejectsOversizedMaxLength called");
    native_test_result_t result = test_nativeReceive_rejectsOversizedMaxLength(env);
    return create_test_result(env, &result);
}

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestNativeReceiveBatchRejectsOversizedLengthsArray(
    JNIEnv *env, jobject thiz) {
    LOGD("nativeTestNativeReceiveBatchRejectsOversizedLengthsArray called");
    native_test_result_t result =
        test_nativeReceiveBatch_rejectsOversizedLengthsArray(env);
    return create_test_result(env, &result);
}

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestNativeSendRawRejectsOversizedLength(
    JNIEnv *env, jobject thiz) {
    LOGD("nativeTestNativeSendRawRejectsOversizedLength called");
    native_test_result_t result = test_nativeSendRaw_rejectsOversizedLength(env);
    return create_test_result(env, &result);
}

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestNativeSetClientMacRejectsWrongLengthArray(
    JNIEnv *env, jobject thiz) {
    LOGD("nativeTestNativeSetClientMacRejectsWrongLengthArray called");
    native_test_result_t result =
        test_nativeSetClientMac_rejectsWrongLengthArray(env);
    return create_test_result(env, &result);
}

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestRudpRecvSmallBufferReleasesLock(
    JNIEnv *env, jobject thiz) {
    LOGD("nativeTestRudpRecvSmallBufferReleasesLock called");
    native_test_result_t result = test_rudp_recv_smallBufferReleasesLock();
    return create_test_result(env, &result);
}

// N-15 — lifetime reference counting tests. No VPN server required: each test
// creates its own rudp_context_t and drives rudp_destroy() directly.
JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestRudpDestroyDuringPoll(
    JNIEnv *env, jobject thiz) {
    LOGD("nativeTestRudpDestroyDuringPoll called");
    native_test_result_t result = test_rudp_destroy_during_poll();
    return create_test_result(env, &result);
}

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestRudpDestroyIsIdempotent(
    JNIEnv *env, jobject thiz) {
    LOGD("nativeTestRudpDestroyIsIdempotent called");
    native_test_result_t result = test_rudp_destroy_is_idempotent();
    return create_test_result(env, &result);
}

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestRudpRefBalance(
    JNIEnv *env, jobject thiz) {
    LOGD("nativeTestRudpRefBalance called");
    native_test_result_t result = test_rudp_ref_balance();
    return create_test_result(env, &result);
}

// N-16 — connect_mutex ownership. See native_test.c for the rationale.
JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestSoftetherConnectWithHubTakesLock(
    JNIEnv *env, jobject thiz) {
    LOGD("nativeTestSoftetherConnectWithHubTakesLock called");
    native_test_result_t result = test_softether_connect_with_hub_takes_lock();
    return create_test_result(env, &result);
}

JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestReconnectNoInfoReturns(
    JNIEnv *env, jobject thiz) {
    LOGD("nativeTestReconnectNoInfoReturns called");
    native_test_result_t result = test_reconnect_no_info_returns();
    return create_test_result(env, &result);
}


// SPLIT-ROUTING SPIKE — hermetic Android SOCK_DGRAM packet-channel test.
// This proves the Android kernel's packet-preserving full-duplex socketpair
// behavior used by the proposed Hev adapter. It does NOT load or start Hev.
JNIEXPORT jobject JNICALL Java_vn_unlimit_softether_test_PacketSocketPairInstrumentationTest_nativeTestPacketSocketPairRoundTrip(
    JNIEnv *env, jobject thiz) {
    int fds[2] = {-1, -1};
    int flags0, flags1;
    int nonblock = 1;
    struct ifreq tun_ifr;
    int error = 0;
    const char *message = "SOCK_DGRAM socketpair packet round-trip passed";
    const uint8_t packet_a[] = {
        0x45, 0x00, 0x00, 0x14, 0x12, 0x34, 0x40, 0x00,
        0x40, 0x3b, 0x00, 0x00, 0xc0, 0x00, 0x02, 0x01,
        0xc6, 0x33, 0x64, 0x02
    };
    const uint8_t packet_b[] = {
        0x60, 0x00, 0x00, 0x00, 0x00, 0x00, 0x3b, 0x40,
        0x20, 0x01, 0x0d, 0xb8, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01,
        0x20, 0x01, 0x0d, 0xb8, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x02
    };
    uint8_t received[128];
    struct pollfd pfd;
    struct iovec iov[2];
    ssize_t n;

    if (socketpair(AF_UNIX, SOCK_DGRAM, 0, fds) != 0) {
        error = errno;
        message = "socketpair(AF_UNIX, SOCK_DGRAM) failed";
        goto done;
    }

    // Mirror Hev's tunnel_init(): it enables O_NONBLOCK through FIONBIO.
    if (ioctl(fds[0], FIONBIO, &nonblock) != 0) {
        error = errno;
        message = "Hev-compatible FIONBIO ioctl failed on packet socketpair";
        goto done;
    }
    flags0 = fcntl(fds[0], F_GETFL, 0);
    if (flags0 < 0 || !(flags0 & O_NONBLOCK)) {
        error = (flags0 < 0) ? errno : EPROTO;
        message = "FIONBIO did not enable non-blocking mode";
        goto done;
    }

    // Hev probes TUNGETIFF for offload. Socketpairs must fall back to plain packets.
    memset(&tun_ifr, 0, sizeof(tun_ifr));
    errno = 0;
    if (ioctl(fds[0], TUNGETIFF, &tun_ifr) == 0 || errno == 0) {
        error = EPROTO;
        message = "socketpair unexpectedly passed TUNGETIFF offload probe";
        goto done;
    }

    flags0 = fcntl(fds[0], F_GETFL, 0);
    flags1 = fcntl(fds[1], F_GETFL, 0);
    if (flags0 < 0 || flags1 < 0 ||
        fcntl(fds[0], F_SETFL, flags0 | O_NONBLOCK) != 0 ||
        fcntl(fds[1], F_SETFL, flags1 | O_NONBLOCK) != 0) {
        error = errno;
        message = "failed to set socketpair non-blocking mode";
        goto done;
    }

    // Hev's packet writer uses writev for chained packet buffers.
    iov[0].iov_base = (void *)packet_a;
    iov[0].iov_len = 7;
    iov[1].iov_base = (void *)(packet_a + 7);
    iov[1].iov_len = sizeof(packet_a) - 7;
    n = writev(fds[0], iov, 2);
    if (n != (ssize_t)sizeof(packet_a)) {
        error = (n < 0) ? errno : EIO;
        message = "writev did not enqueue one complete datagram";
        goto done;
    }
    n = write(fds[0], packet_b, sizeof(packet_b));
    if (n != (ssize_t)sizeof(packet_b)) {
        error = (n < 0) ? errno : EIO;
        message = "second packet write failed";
        goto done;
    }

    pfd.fd = fds[1];
    pfd.events = POLLIN;
    pfd.revents = 0;
    if (poll(&pfd, 1, 1000) != 1 || !(pfd.revents & POLLIN)) {
        error = (errno != 0) ? errno : ETIMEDOUT;
        message = "poll did not report packet readiness";
        goto done;
    }

    n = read(fds[1], received, sizeof(received));
    if (n != (ssize_t)sizeof(packet_a) ||
        memcmp(received, packet_a, sizeof(packet_a)) != 0) {
        error = EPROTO;
        message = "first datagram boundary or payload was not preserved";
        goto done;
    }
    n = read(fds[1], received, sizeof(received));
    if (n != (ssize_t)sizeof(packet_b) ||
        memcmp(received, packet_b, sizeof(packet_b)) != 0) {
        error = EPROTO;
        message = "second datagram boundary or payload was not preserved";
        goto done;
    }

    // Reverse direction: emulate Hev's generated packet returned to the app.
    n = write(fds[1], packet_b, sizeof(packet_b));
    if (n != (ssize_t)sizeof(packet_b)) {
        error = (n < 0) ? errno : EIO;
        message = "reverse packet write failed";
        goto done;
    }
    pfd.fd = fds[0];
    pfd.revents = 0;
    if (poll(&pfd, 1, 1000) != 1 || !(pfd.revents & POLLIN)) {
        error = (errno != 0) ? errno : ETIMEDOUT;
        message = "reverse poll did not report packet readiness";
        goto done;
    }
    n = read(fds[0], received, sizeof(received));
    if (n != (ssize_t)sizeof(packet_b) ||
        memcmp(received, packet_b, sizeof(packet_b)) != 0) {
        error = EPROTO;
        message = "reverse datagram boundary or payload was not preserved";
        goto done;
    }

    errno = 0;
    n = recv(fds[0], received, sizeof(received), MSG_DONTWAIT);
    if (n >= 0 || (errno != EAGAIN && errno != EWOULDBLOCK)) {
        error = (errno != 0) ? errno : EPROTO;
        message = "non-blocking empty-queue behavior was unexpected";
        goto done;
    }

done:
    if (fds[0] >= 0) close(fds[0]);
    if (fds[1] >= 0) close(fds[1]);

    native_test_result_t result = {0};
    test_result_init(&result, error == 0, error, message, 0);
    return create_test_result(env, &result);
}


// Test-only packet socketpair API used to pass a caller-owned fd into Hev.
// The fd is deliberately not wrapped in a TUN device: this validates the
// packet-oriented socketpair adapter and keeps all descriptors in the test APK.
JNIEXPORT jintArray JNICALL
Java_vn_unlimit_softether_test_NativePacketSocketPair_nativeCreate (
    JNIEnv *env, jclass clazz)
{
    int fds[2] = {-1, -1};
    jint values[2];
    jintArray result;

    if (socketpair (AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0, fds) != 0)
        return NULL;

    values[0] = fds[0];
    values[1] = fds[1];
    result = (*env)->NewIntArray (env, 2);
    if (!result) {
        close (fds[0]);
        close (fds[1]);
        return NULL;
    }
    (*env)->SetIntArrayRegion (env, result, 0, 2, values);
    if ((*env)->ExceptionCheck (env)) {
        close (fds[0]);
        close (fds[1]);
        return NULL;
    }
    return result;
}

JNIEXPORT jint JNICALL
Java_vn_unlimit_softether_test_NativePacketSocketPair_nativeWrite (
    JNIEnv *env, jclass clazz, jint fd, jbyteArray packet)
{
    jsize length;
    jbyte *bytes;
    ssize_t written;

    if (fd < 0 || packet == NULL)
        return -EINVAL;
    length = (*env)->GetArrayLength (env, packet);
    if (length <= 0 || length > 65535)
        return -EINVAL;
    bytes = (*env)->GetByteArrayElements (env, packet, NULL);
    if (!bytes)
        return -ENOMEM;
    written = write (fd, bytes, (size_t)length);
    (*env)->ReleaseByteArrayElements (env, packet, bytes, JNI_ABORT);
    if (written < 0)
        return -errno;
    return written == length ? (jint)written : -EIO;
}

JNIEXPORT jbyteArray JNICALL
Java_vn_unlimit_softether_test_NativePacketSocketPair_nativeRead (
    JNIEnv *env, jclass clazz, jint fd, jint timeout_ms)
{
    uint8_t buffer[65535];
    struct pollfd pfd;
    ssize_t count;
    jbyteArray result;

    if (fd < 0 || timeout_ms < 0)
        return NULL;
    pfd.fd = fd;
    pfd.events = POLLIN;
    pfd.revents = 0;
    do {
        count = poll (&pfd, 1, timeout_ms);
    } while (count < 0 && errno == EINTR);
    if (count <= 0 || !(pfd.revents & POLLIN))
        return NULL;

    count = read (fd, buffer, sizeof (buffer));
    if (count <= 0)
        return NULL;
    result = (*env)->NewByteArray (env, (jsize)count);
    if (!result)
        return NULL;
    (*env)->SetByteArrayRegion (env, result, 0, (jsize)count,
                                (const jbyte *)buffer);
    return result;
}

JNIEXPORT void JNICALL
Java_vn_unlimit_softether_test_NativePacketSocketPair_nativeClose (
    JNIEnv *env, jclass clazz, jint fd)
{
    if (fd >= 0)
        close (fd);
}

JNIEXPORT jobject JNICALL
Java_vn_unlimit_softether_test_NativeSecurityTest_nativeTestPeerFingerprintPin(
    JNIEnv *env, jobject thiz)
{
    native_test_result_t result = test_peer_fingerprint_pin();
    return create_test_result(env, &result);
}


JNIEXPORT jobject JNICALL
Java_vn_unlimit_softether_test_NativeConnectionTest_nativeTestAbortLatchBeforeConnect(
    JNIEnv *env, jobject thiz)
{
    native_test_result_t result = test_connect_abort_latched_before_entry();
    return create_test_result(env, &result);
}


/* AM-015 — hermetic bounded resolver lifecycle and worker-cap test. */
JNIEXPORT jobject JNICALL
Java_vn_unlimit_softether_test_BoundedResolverInstrumentationTest_nativeTestBoundedResolverLifecycle(
    JNIEnv *env, jobject thiz)
{
    native_test_result_t result = test_bounded_resolver_lifecycle();
    return create_test_result(env, &result);
}
