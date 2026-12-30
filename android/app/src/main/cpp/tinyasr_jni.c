#define _GNU_SOURCE
#include <jni.h>
#include <sched.h>
#include <stdio.h>
#include <stdlib.h>
#include <stdint.h>
#include <string.h>
#include <time.h>
#include <android/log.h>

#include "tinyasr.h"
#include "tinylid.h"

#define LOG_TAG "TinyASR-JNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static double monotonic_clock(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double)ts.tv_sec + (double)ts.tv_nsec * 1e-9;
}

static void throw_runtime(JNIEnv *env, const char *msg) {
    jclass cls = (*env)->FindClass(env, "java/lang/RuntimeException");
    if (cls != NULL) {
        (*env)->ThrowNew(env, cls, msg ? msg : "tinyasr native error");
    }
}

static uint8_t *read_file_bytes(const char *path, size_t *out_len) {
    FILE *f = fopen(path, "rb");
    if (!f) return NULL;
    if (fseek(f, 0, SEEK_END) != 0) { fclose(f); return NULL; }
    long sz = ftell(f);
    if (sz <= 0) { fclose(f); return NULL; }
    rewind(f);
    uint8_t *buf = (uint8_t *)malloc((size_t)sz);
    if (!buf) { fclose(f); return NULL; }
    if (fread(buf, 1, (size_t)sz, f) != (size_t)sz) {
        free(buf);
        fclose(f);
        return NULL;
    }
    fclose(f);
    *out_len = (size_t)sz;
    return buf;
}

/* Official big-core affinity helper from tinyasr.h */
static int pin_to_big_cores(void) {
    int cap[CPU_SETSIZE];
    int n = 0, max = 0, big = 0;
    for (; n < CPU_SETSIZE; n++) {
        char path[64];
        snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (f == NULL) break;
        if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        fclose(f);
        if (cap[n] > max) max = cap[n];
    }
    if (max <= 0 || n <= 0) return 0;
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int i = 0; i < n; i++) {
        if (cap[i] * 10 >= max * 9) {
            CPU_SET(i, &set);
            big++;
        }
    }
    if (big > 0) {
        sched_setaffinity(0, sizeof set, &set);
    }
    return big;
}

JNIEXPORT jint JNICALL
Java_io_github_nexol_tinyasr_TinyAsrNative_nativeVersion(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    return (jint)tinyasr_version();
}

JNIEXPORT jint JNICALL
Java_io_github_nexol_tinyasr_TinyAsrNative_nativePinBigCores(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    int big = pin_to_big_cores();
    LOGI("Pinned to %d big core(s)", big);
    return (jint)big;
}

JNIEXPORT jlong JNICALL
Java_io_github_nexol_tinyasr_TinyAsrNative_nativeLoadModels(
        JNIEnv *env, jclass clazz,
        jstring jAsrPath, jstring jVadPath, jstring jParaPath, jint threads) {
    (void)clazz;
    const char *asrPath = (*env)->GetStringUTFChars(env, jAsrPath, NULL);
    const char *vadPath = (*env)->GetStringUTFChars(env, jVadPath, NULL);
    const char *paraPath = jParaPath ? (*env)->GetStringUTFChars(env, jParaPath, NULL) : NULL;

    char err[512] = {0};
    tinyasr_models *m = tinyasr_load_file(asrPath, vadPath, err, sizeof err);
    if (m != NULL && paraPath != NULL && paraPath[0] != '\0') {
        char perr[512] = {0};
        if (!tinyasr_set_para_file(m, paraPath, perr, sizeof perr)) {
            LOGE("tinyasr_set_para_file warning: %s", perr);
        }
    }
    if (m != NULL && threads > 0) {
        tinyasr_set_threads(m, (uint32_t)threads);
    }

    (*env)->ReleaseStringUTFChars(env, jAsrPath, asrPath);
    (*env)->ReleaseStringUTFChars(env, jVadPath, vadPath);
    if (paraPath) (*env)->ReleaseStringUTFChars(env, jParaPath, paraPath);

    if (m == NULL) {
        LOGE("tinyasr_load_file failed: %s", err);
        throw_runtime(env, err[0] ? err : "Failed to load tinyasr model");
        return 0;
    }
    return (jlong)(uintptr_t)m;
}

JNIEXPORT void JNICALL
Java_io_github_nexol_tinyasr_TinyAsrNative_nativeFreeModels(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env; (void)clazz;
    if (handle != 0) {
        tinyasr_free((tinyasr_models *)(uintptr_t)handle);
    }
}

JNIEXPORT jobjectArray JNICALL
Java_io_github_nexol_tinyasr_TinyAsrNative_nativeModelLangs(JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    tinyasr_models *m = (tinyasr_models *)(uintptr_t)handle;
    uint32_t count = tinyasr_lang_count(m);
    jclass strClass = (*env)->FindClass(env, "java/lang/String");
    jobjectArray arr = (*env)->NewObjectArray(env, (jsize)count, strClass, NULL);
    for (uint32_t i = 0; i < count; i++) {
        const char *lang = tinyasr_lang(m, i);
        jstring s = (*env)->NewStringUTF(env, lang ? lang : "");
        (*env)->SetObjectArrayElement(env, arr, (jsize)i, s);
        (*env)->DeleteLocalRef(env, s);
    }
    return arr;
}

JNIEXPORT jlong JNICALL
Java_io_github_nexol_tinyasr_TinyAsrNative_nativeSessionNew(
        JNIEnv *env, jclass clazz, jlong modelHandle, jstring jLang, jint beam, jboolean lowCpu) {
    (void)clazz;
    tinyasr_models *m = (tinyasr_models *)(uintptr_t)modelHandle;
    const char *lang = (*env)->GetStringUTFChars(env, jLang, NULL);
    char err[512] = {0};
    tinyasr_session *s = tinyasr_session_new(
            m, lang, monotonic_clock, (uint32_t)(beam > 0 ? beam : 4),
            lowCpu ? 1 : 0, err, sizeof err);
    (*env)->ReleaseStringUTFChars(env, jLang, lang);
    if (s == NULL) {
        throw_runtime(env, err[0] ? err : "Failed to create tinyasr session");
        return 0;
    }
    return (jlong)(uintptr_t)s;
}

JNIEXPORT jstring JNICALL
Java_io_github_nexol_tinyasr_TinyAsrNative_nativeSessionPush(
        JNIEnv *env, jclass clazz, jlong sessionHandle, jfloatArray jPcm, jint length) {
    (void)clazz;
    if (sessionHandle == 0 || jPcm == NULL || length <= 0) {
        return (*env)->NewStringUTF(env, "[]");
    }
    tinyasr_session *s = (tinyasr_session *)(uintptr_t)sessionHandle;
    jfloat *pcm = (*env)->GetFloatArrayElements(env, jPcm, NULL);
    if (!pcm) return (*env)->NewStringUTF(env, "[]");
    const char *json = tinyasr_session_push(s, pcm, (size_t)length);
    (*env)->ReleaseFloatArrayElements(env, jPcm, pcm, JNI_ABORT);
    return (*env)->NewStringUTF(env, json ? json : "[]");
}

JNIEXPORT jstring JNICALL
Java_io_github_nexol_tinyasr_TinyAsrNative_nativeSessionFinish(
        JNIEnv *env, jclass clazz, jlong sessionHandle) {
    (void)clazz;
    if (sessionHandle == 0) return (*env)->NewStringUTF(env, "[]");
    tinyasr_session *s = (tinyasr_session *)(uintptr_t)sessionHandle;
    const char *json = tinyasr_session_finish(s);
    return (*env)->NewStringUTF(env, json ? json : "[]");
}

JNIEXPORT void JNICALL
Java_io_github_nexol_tinyasr_TinyAsrNative_nativeSessionFree(
        JNIEnv *env, jclass clazz, jlong sessionHandle) {
    (void)env; (void)clazz;
    if (sessionHandle != 0) {
        tinyasr_session_free((tinyasr_session *)(uintptr_t)sessionHandle);
    }
}

JNIEXPORT jlong JNICALL
Java_io_github_nexol_tinyasr_TinyAsrNative_nativeFileNew(
        JNIEnv *env, jclass clazz, jlong modelHandle, jstring jLang, jint beam) {
    (void)clazz;
    tinyasr_models *m = (tinyasr_models *)(uintptr_t)modelHandle;
    const char *lang = (*env)->GetStringUTFChars(env, jLang, NULL);
    char err[512] = {0};
    tinyasr_file *f = tinyasr_file_new(m, lang, (uint32_t)(beam > 0 ? beam : 4), err, sizeof err);
    (*env)->ReleaseStringUTFChars(env, jLang, lang);
    if (f == NULL) {
        throw_runtime(env, err[0] ? err : "Failed to create tinyasr file recognizer");
        return 0;
    }
    return (jlong)(uintptr_t)f;
}

JNIEXPORT void JNICALL
Java_io_github_nexol_tinyasr_TinyAsrNative_nativeFilePush(
        JNIEnv *env, jclass clazz, jlong fileHandle, jfloatArray jPcm, jint length) {
    (void)clazz;
    if (fileHandle == 0 || jPcm == NULL || length <= 0) return;
    tinyasr_file *f = (tinyasr_file *)(uintptr_t)fileHandle;
    jfloat *pcm = (*env)->GetFloatArrayElements(env, jPcm, NULL);
    if (!pcm) return;
    tinyasr_file_push(f, pcm, (size_t)length);
    (*env)->ReleaseFloatArrayElements(env, jPcm, pcm, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_io_github_nexol_tinyasr_TinyAsrNative_nativeFileFinish(
        JNIEnv *env, jclass clazz, jlong fileHandle) {
    (void)env; (void)clazz;
    if (fileHandle != 0) {
        tinyasr_file_finish((tinyasr_file *)(uintptr_t)fileHandle);
    }
}

JNIEXPORT jstring JNICALL
Java_io_github_nexol_tinyasr_TinyAsrNative_nativeFileNext(
        JNIEnv *env, jclass clazz, jlong fileHandle) {
    (void)clazz;
    if (fileHandle == 0) return NULL;
    tinyasr_file *f = (tinyasr_file *)(uintptr_t)fileHandle;
    const char *json = tinyasr_file_next(f);
    if (json == NULL) return NULL;
    return (*env)->NewStringUTF(env, json);
}

JNIEXPORT jfloat JNICALL
Java_io_github_nexol_tinyasr_TinyAsrNative_nativeFileProgress(
        JNIEnv *env, jclass clazz, jlong fileHandle) {
    (void)env; (void)clazz;
    if (fileHandle == 0) return -1.0f;
    return (jfloat)tinyasr_file_progress((tinyasr_file *)(uintptr_t)fileHandle);
}

JNIEXPORT void JNICALL
Java_io_github_nexol_tinyasr_TinyAsrNative_nativeFileFree(
        JNIEnv *env, jclass clazz, jlong fileHandle) {
    (void)env; (void)clazz;
    if (fileHandle != 0) {
        tinyasr_file_free((tinyasr_file *)(uintptr_t)fileHandle);
    }
}

JNIEXPORT jlong JNICALL
Java_io_github_nexol_tinyasr_TinyAsrNative_nativeLidLoad(
        JNIEnv *env, jclass clazz, jstring jLidPath, jstring jVadPath, jint threads) {
    (void)clazz;
    const char *lidPath = (*env)->GetStringUTFChars(env, jLidPath, NULL);
    const char *vadPath = jVadPath ? (*env)->GetStringUTFChars(env, jVadPath, NULL) : NULL;

    size_t lidLen = 0;
    uint8_t *lidBytes = read_file_bytes(lidPath, &lidLen);
    TinylidModel *m = NULL;
    if (lidBytes != NULL) {
        m = tinylid_load(lidBytes, lidLen);
        free(lidBytes);
    }
    if (m != NULL && vadPath != NULL && vadPath[0] != '\0') {
        size_t vadLen = 0;
        uint8_t *vadBytes = read_file_bytes(vadPath, &vadLen);
        if (vadBytes != NULL) {
            tinylid_set_vad(m, vadBytes, vadLen);
            free(vadBytes);
        }
    }
    if (m != NULL && threads > 0) {
        tinylid_set_threads(m, (uint32_t)threads);
    }

    (*env)->ReleaseStringUTFChars(env, jLidPath, lidPath);
    if (vadPath) (*env)->ReleaseStringUTFChars(env, jVadPath, vadPath);
    return (jlong)(uintptr_t)m;
}

JNIEXPORT jstring JNICALL
Java_io_github_nexol_tinyasr_TinyAsrNative_nativeLidDetect(
        JNIEnv *env, jclass clazz, jlong lidHandle, jfloatArray jPcm, jint length, jstring jCandidates) {
    (void)clazz;
    if (lidHandle == 0 || jPcm == NULL || length <= 0) return NULL;
    TinylidModel *m = (TinylidModel *)(uintptr_t)lidHandle;
    const char *candidates = jCandidates ? (*env)->GetStringUTFChars(env, jCandidates, NULL) : NULL;
    jfloat *pcm = (*env)->GetFloatArrayElements(env, jPcm, NULL);
    if (!pcm) {
        if (candidates) (*env)->ReleaseStringUTFChars(env, jCandidates, candidates);
        return NULL;
    }
    char langOut[32] = {0};
    float prob = 0.0f;
    int rc = tinylid_detect(m, pcm, (size_t)length, candidates, langOut, sizeof langOut, &prob);
    (*env)->ReleaseFloatArrayElements(env, jPcm, pcm, JNI_ABORT);
    if (candidates) (*env)->ReleaseStringUTFChars(env, jCandidates, candidates);
    if (rc != 1 || langOut[0] == '\0') return NULL;
    char out[64];
    snprintf(out, sizeof out, "%s:%.4f", langOut, prob);
    return (*env)->NewStringUTF(env, out);
}

JNIEXPORT void JNICALL
Java_io_github_nexol_tinyasr_TinyAsrNative_nativeLidFree(
        JNIEnv *env, jclass clazz, jlong lidHandle) {
    (void)env; (void)clazz;
    if (lidHandle != 0) {
        tinylid_free((TinylidModel *)(uintptr_t)lidHandle);
    }
}
