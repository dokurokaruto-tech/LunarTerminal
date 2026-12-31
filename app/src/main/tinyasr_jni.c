#define _GNU_SOURCE
#include <jni.h>
#include <android/log.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "tinyasr.h"

#define LOG_TAG "TinyAsrJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static double monotonic_clock_sec(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double)ts.tv_sec + (double)ts.tv_nsec * 1e-9;
}

static void set_error_out(JNIEnv *env, jobjectArray errOut, const char *msg) {
    if (errOut == NULL || msg == NULL) return;
    if ((*env)->GetArrayLength(env, errOut) <= 0) return;
    jstring jmsg = (*env)->NewStringUTF(env, msg);
    if (jmsg != NULL) {
        (*env)->SetObjectArrayElement(env, errOut, 0, jmsg);
        (*env)->DeleteLocalRef(env, jmsg);
    }
}

JNIEXPORT jint JNICALL
Java_com_example_kennys_1dokidoki_1wallpaper_TinyAsrNative_nativeVersion(
        JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    return (jint)tinyasr_version();
}

JNIEXPORT jint JNICALL
Java_com_example_kennys_1dokidoki_1wallpaper_TinyAsrNative_nativePinToBigCores(
        JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    int caps[64];
    int n = 0;
    int max_cap = 0;
    for (int i = 0; i < 64; i++) {
        char path[96];
        snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpu_capacity", i);
        FILE *f = fopen(path, "r");
        if (!f) break;
        int c = 0;
        if (fscanf(f, "%d", &c) == 1) {
            caps[i] = c;
            if (c > max_cap) max_cap = c;
            n = i + 1;
        } else {
            caps[i] = 0;
        }
        fclose(f);
    }
    if (n <= 0 || max_cap <= 0) return 0;

    cpu_set_t set;
    CPU_ZERO(&set);
    int pinned = 0;
    int threshold = (max_cap * 60) / 100;
    for (int i = 0; i < n; i++) {
        if (caps[i] >= threshold) {
            CPU_SET(i, &set);
            pinned++;
        }
    }
    if (pinned > 0) {
        if (sched_setaffinity(0, sizeof(set), &set) == 0) {
            LOGI("Pinned worker thread to %d big/prime CPU cores (max_cap=%d)", pinned, max_cap);
            return (jint)pinned;
        }
    }
    return 0;
}

JNIEXPORT jlong JNICALL
Java_com_example_kennys_1dokidoki_1wallpaper_TinyAsrNative_nativeLoadFile(
        JNIEnv *env, jobject thiz, jstring jAsrPath, jstring jVadPath, jobjectArray errOut) {
    (void)thiz;
    if (jAsrPath == NULL || jVadPath == NULL) {
        set_error_out(env, errOut, "Model path is null");
        return 0;
    }
    const char *asr_path = (*env)->GetStringUTFChars(env, jAsrPath, NULL);
    const char *vad_path = (*env)->GetStringUTFChars(env, jVadPath, NULL);
    char err[512];
    memset(err, 0, sizeof(err));

    tinyasr_models *m = tinyasr_load_file(asr_path, vad_path, err, sizeof(err));

    (*env)->ReleaseStringUTFChars(env, jAsrPath, asr_path);
    (*env)->ReleaseStringUTFChars(env, jVadPath, vad_path);

    if (m == NULL) {
        LOGE("tinyasr_load_file failed: %s", err[0] ? err : "unknown error");
        set_error_out(env, errOut, err[0] ? err : "tinyasr_load_file failed");
        return 0;
    }
    return (jlong)(uintptr_t)m;
}

JNIEXPORT jint JNICALL
Java_com_example_kennys_1dokidoki_1wallpaper_TinyAsrNative_nativeSetParaFile(
        JNIEnv *env, jobject thiz, jlong handle, jstring jParaPath, jobjectArray errOut) {
    (void)thiz;
    tinyasr_models *m = (tinyasr_models *)(uintptr_t)handle;
    if (m == NULL || jParaPath == NULL) return -1;
    const char *para_path = (*env)->GetStringUTFChars(env, jParaPath, NULL);
    char err[512];
    memset(err, 0, sizeof(err));

    int rc = tinyasr_set_para_file(m, para_path, err, sizeof(err));

    (*env)->ReleaseStringUTFChars(env, jParaPath, para_path);
    if (rc != 0) {
        LOGE("tinyasr_set_para_file failed: %s", err[0] ? err : "unknown error");
        set_error_out(env, errOut, err[0] ? err : "tinyasr_set_para_file failed");
    }
    return (jint)rc;
}

JNIEXPORT void JNICALL
Java_com_example_kennys_1dokidoki_1wallpaper_TinyAsrNative_nativeSetThreads(
        JNIEnv *env, jobject thiz, jlong handle, jint threads) {
    (void)env;
    (void)thiz;
    tinyasr_models *m = (tinyasr_models *)(uintptr_t)handle;
    if (m == NULL) return;
    if (threads < 1) threads = 1;
    tinyasr_set_threads(m, (uint32_t)threads);
}

JNIEXPORT jint JNICALL
Java_com_example_kennys_1dokidoki_1wallpaper_TinyAsrNative_nativeChunkMs(
        JNIEnv *env, jobject thiz, jlong handle) {
    (void)env;
    (void)thiz;
    tinyasr_models *m = (tinyasr_models *)(uintptr_t)handle;
    if (m == NULL) return 0;
    return (jint)tinyasr_chunk_ms(m);
}

JNIEXPORT void JNICALL
Java_com_example_kennys_1dokidoki_1wallpaper_TinyAsrNative_nativeFree(
        JNIEnv *env, jobject thiz, jlong handle) {
    (void)env;
    (void)thiz;
    tinyasr_models *m = (tinyasr_models *)(uintptr_t)handle;
    if (m != NULL) {
        tinyasr_free(m);
    }
}

JNIEXPORT jlong JNICALL
Java_com_example_kennys_1dokidoki_1wallpaper_TinyAsrNative_nativeSessionNew(
        JNIEnv *env, jobject thiz, jlong modelHandle, jstring jLang, jint beam, jboolean lowCpu, jobjectArray errOut) {
    (void)thiz;
    tinyasr_models *m = (tinyasr_models *)(uintptr_t)modelHandle;
    if (m == NULL || jLang == NULL) {
        set_error_out(env, errOut, "Model handle or lang is null");
        return 0;
    }
    const char *lang = (*env)->GetStringUTFChars(env, jLang, NULL);
    char err[512];
    memset(err, 0, sizeof(err));

    tinyasr_session *s = tinyasr_session_new(
            m,
            lang,
            monotonic_clock_sec,
            (uint32_t)(beam < 0 ? 0 : beam),
            lowCpu == JNI_TRUE ? 1 : 0,
            err,
            sizeof(err));

    (*env)->ReleaseStringUTFChars(env, jLang, lang);

    if (s == NULL) {
        LOGE("tinyasr_session_new failed: %s", err[0] ? err : "unknown error");
        set_error_out(env, errOut, err[0] ? err : "tinyasr_session_new failed");
        return 0;
    }
    return (jlong)(uintptr_t)s;
}

JNIEXPORT void JNICALL
Java_com_example_kennys_1dokidoki_1wallpaper_TinyAsrNative_nativeSessionSetContext(
        JNIEnv *env, jobject thiz, jlong sessionHandle,
        jstring jTitle, jstring jDescription, jstring jCaption, jfloat score) {
    (void)thiz;
    tinyasr_session *s = (tinyasr_session *)(uintptr_t)sessionHandle;
    if (s == NULL) return;

    const char *title = jTitle ? (*env)->GetStringUTFChars(env, jTitle, NULL) : NULL;
    const char *desc = jDescription ? (*env)->GetStringUTFChars(env, jDescription, NULL) : NULL;
    const char *caption = jCaption ? (*env)->GetStringUTFChars(env, jCaption, NULL) : NULL;

    tinyasr_session_set_context(s, title, desc, caption, (float)score);

    if (title) (*env)->ReleaseStringUTFChars(env, jTitle, title);
    if (desc) (*env)->ReleaseStringUTFChars(env, jDescription, desc);
    if (caption) (*env)->ReleaseStringUTFChars(env, jCaption, caption);
}

JNIEXPORT jstring JNICALL
Java_com_example_kennys_1dokidoki_1wallpaper_TinyAsrNative_nativeSessionPush(
        JNIEnv *env, jobject thiz, jlong sessionHandle, jfloatArray jPcm, jint count) {
    (void)thiz;
    tinyasr_session *s = (tinyasr_session *)(uintptr_t)sessionHandle;
    if (s == NULL || jPcm == NULL || count <= 0) return NULL;

    jsize arrLen = (*env)->GetArrayLength(env, jPcm);
    if (count > arrLen) count = arrLen;

    jfloat *pcm = (*env)->GetFloatArrayElements(env, jPcm, NULL);
    if (pcm == NULL) return NULL;

    const char *json = tinyasr_session_push(s, (const float *)pcm, (size_t)count);

    (*env)->ReleaseFloatArrayElements(env, jPcm, pcm, JNI_ABORT);

    if (json == NULL) return NULL;
    return (*env)->NewStringUTF(env, json);
}

JNIEXPORT jstring JNICALL
Java_com_example_kennys_1dokidoki_1wallpaper_TinyAsrNative_nativeSessionFinish(
        JNIEnv *env, jobject thiz, jlong sessionHandle) {
    (void)thiz;
    tinyasr_session *s = (tinyasr_session *)(uintptr_t)sessionHandle;
    if (s == NULL) return NULL;

    const char *json = tinyasr_session_finish(s);
    if (json == NULL) return NULL;
    return (*env)->NewStringUTF(env, json);
}

JNIEXPORT void JNICALL
Java_com_example_kennys_1dokidoki_1wallpaper_TinyAsrNative_nativeSessionFree(
        JNIEnv *env, jobject thiz, jlong sessionHandle) {
    (void)env;
    (void)thiz;
    tinyasr_session *s = (tinyasr_session *)(uintptr_t)sessionHandle;
    if (s != NULL) {
        tinyasr_session_free(s);
    }
}
