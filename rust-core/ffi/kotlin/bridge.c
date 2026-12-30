#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include "goydpi.h"

#define API(method) Java_org_goydpi_core_GoyDpi_##method

JNIEXPORT jint JNICALL API(abiVersion)(JNIEnv *env, jobject self) {
    (void)env; (void)self;
    return (jint)goydpi_abi_version();
}

JNIEXPORT jbyteArray JNICALL API(metadata)(JNIEnv *env, jobject self, jboolean capabilities) {
    (void)self;
    const char *s = capabilities ? goydpi_v1_capabilities() : goydpi_v1_version();
    if (!s || strlen(s) > INT32_MAX) {
        jclass error = (*env)->FindClass(env, "java/lang/IllegalStateException");
        if (error) (*env)->ThrowNew(env, error, "Native metadata unavailable");
        return NULL;
    }
    jsize n = (jsize)strlen(s);
    jbyteArray out = (*env)->NewByteArray(env, n);
    if (out) (*env)->SetByteArrayRegion(env, out, 0, n, (const jbyte *)s);
    return out;
}

JNIEXPORT jint JNICALL API(applyProfile)(JNIEnv *env, jobject self, jint op, jbyteArray bytes) {
    (void)self;
    if (!bytes) return GOYDPI_NULL;
    jsize n = (*env)->GetArrayLength(env, bytes);
    if (n > 16384) return GOYDPI_TOO_LARGE;
    // Do not pin JVM memory during a potentially blocking native operation.
    uint8_t *copy = malloc((size_t)n + 1);
    if (!copy) return GOYDPI_INTERNAL;
    if (n) (*env)->GetByteArrayRegion(env, bytes, 0, n, (jbyte *)copy);
    jint rc = GOYDPI_INTERNAL;
    if (!(*env)->ExceptionCheck(env)) {
        switch (op) {
        case 0: rc = goydpi_v1_validate_profile(copy, n); break;
        case 1: rc = goydpi_v1_start(copy, n); break;
        case 2: rc = goydpi_v1_reload(copy, n); break;
        }
    }
    free(copy);
    return rc;
}

#define SIMPLE(method, function) \
    JNIEXPORT jint JNICALL API(method)(JNIEnv *env, jobject self) { \
        (void)env; (void)self; return function(); \
    }
SIMPLE(stopNative, goydpi_v1_stop)
SIMPLE(stateNative, goydpi_v1_status)
SIMPLE(port, goydpi_v1_port)

JNIEXPORT jint JNICALL API(readNative)(JNIEnv *env, jobject self, jboolean event, jlongArray out) {
    (void)self;
    if (!out || (*env)->GetArrayLength(env, out) < (event ? 4 : 7)) return GOYDPI_INTERNAL;
    if (event) {
        goydpi_event_v1 item;
        jint rc = goydpi_v1_poll_event(&item);
        if (rc != GOYDPI_OK) return rc;
        jlong data[] = {(jlong)item.sequence, (jlong)item.session_id, item.kind, item.code};
        (*env)->SetLongArrayRegion(env, out, 0, 4, data);
    } else {
        goydpi_stats_v1 s;
        jint rc = goydpi_v1_stats(&s);
        if (rc != GOYDPI_OK) return rc;
        jlong data[] = {(jlong)s.admitted, (jlong)s.active, (jlong)s.rejected_limit,
                        (jlong)s.tcp_up, (jlong)s.tcp_down, (jlong)s.udp_up, (jlong)s.udp_down};
        (*env)->SetLongArrayRegion(env, out, 0, 7, data);
    }
    return GOYDPI_OK;
}
