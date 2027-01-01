#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <jni.h>
#include <android/log.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "tinyasr.h"

#define LOG_TAG "WmTinyAsr"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static double monotonic_clock_sec(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0.0;
    return (double)ts.tv_sec + (double)ts.tv_nsec * 1e-9;
}

static int pin_calling_thread_to_big_cores(int min_pct) {
    int cap[CPU_SETSIZE];
    int n = 0;
    int max_cap = 0;
    for (; n < CPU_SETSIZE; n++) {
        char path[80];
        snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (!f) break;
        if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        fclose(f);
        if (cap[n] > max_cap) max_cap = cap[n];
    }
    if (n <= 0 || max_cap <= 0) return 0;

    cpu_set_t set;
    CPU_ZERO(&set);
    int big = 0;
    for (int i = 0; i < n; i++) {
        if (cap[i] * 100 >= max_cap * min_pct) {
            CPU_SET(i, &set);
            big++;
        }
    }
    if (big > 0) {
        if (sched_setaffinity(0, sizeof(set), &set) != 0) {
            return 0;
        }
    }
    return big;
}

static void store_error(JNIEnv *env, jobjectArray err_out, const char *msg) {
    if (!err_out || !msg) return;
    if ((*env)->GetArrayLength(env, err_out) <= 0) return;
    jstring js = (*env)->NewStringUTF(env, msg);
    if (js) {
        (*env)->SetObjectArrayElement(env, err_out, 0, js);
        (*env)->DeleteLocalRef(env, js);
    }
}

JNIEXPORT jint JNICALL
Java_com_wasimaster_wmkeyboard_core_voice_tinyasr_TinyAsrEngine_nativeVersion(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    return (jint)tinyasr_version();
}

JNIEXPORT jint JNICALL
Java_com_wasimaster_wmkeyboard_core_voice_tinyasr_TinyAsrEngine_nativePinBigCores(
    JNIEnv *env,
    jobject thiz,
    jint minPct
) {
    (void)env;
    (void)thiz;
    int pct = minPct > 0 && minPct <= 100 ? (int)minPct : 90;
    int big = pin_calling_thread_to_big_cores(pct);
    LOGI("nativePinBigCores(pct=%d) -> %d cores", pct, big);
    return (jint)big;
}

JNIEXPORT jlong JNICALL
Java_com_wasimaster_wmkeyboard_core_voice_tinyasr_TinyAsrEngine_nativeLoadFile(
    JNIEnv *env,
    jobject thiz,
    jstring asrPath,
    jstring vadPath,
    jstring paraPath,
    jint threads,
    jobjectArray errOut
) {
    (void)thiz;
    if (!asrPath || !vadPath) {
        store_error(env, errOut, "Missing model or VAD path");
        return 0L;
    }
    const char *c_asr = (*env)->GetStringUTFChars(env, asrPath, NULL);
    const char *c_vad = (*env)->GetStringUTFChars(env, vadPath, NULL);
    const char *c_para = paraPath ? (*env)->GetStringUTFChars(env, paraPath, NULL) : NULL;
    if (!c_asr || !c_vad) {
        if (c_asr) (*env)->ReleaseStringUTFChars(env, asrPath, c_asr);
        if (c_vad) (*env)->ReleaseStringUTFChars(env, vadPath, c_vad);
        if (c_para) (*env)->ReleaseStringUTFChars(env, paraPath, c_para);
        store_error(env, errOut, "Failed to read path string");
        return 0L;
    }

    char err[512];
    err[0] = '\0';
    tinyasr_models *m = tinyasr_load_file(c_asr, c_vad, err, sizeof(err));
    if (!m) {
        LOGE("tinyasr_load_file failed (%s): %s", c_asr, err);
        store_error(env, errOut, err[0] ? err : "tinyasr_load_file failed");
    } else {
        if (c_para && c_para[0] != '\0') {
            char para_err[256];
            para_err[0] = '\0';
            if (tinyasr_set_para_file(m, c_para, para_err, sizeof(para_err)) != 1) {
                LOGW("tinyasr_set_para_file skipped (%s): %s", c_para, para_err);
            }
        }
        uint32_t t = threads > 0 ? (uint32_t)threads : 1u;
        tinyasr_set_threads(m, t);
        LOGI("Loaded TinyASR v%u from %s (langs=%u, chunk=%ums, threads=%u)",
             tinyasr_version(), c_asr, tinyasr_lang_count(m), tinyasr_chunk_ms(m), t);
    }

    (*env)->ReleaseStringUTFChars(env, asrPath, c_asr);
    (*env)->ReleaseStringUTFChars(env, vadPath, c_vad);
    if (c_para) (*env)->ReleaseStringUTFChars(env, paraPath, c_para);
    return (jlong)(intptr_t)m;
}

JNIEXPORT void JNICALL
Java_com_wasimaster_wmkeyboard_core_voice_tinyasr_TinyAsrEngine_nativeSetThreads(
    JNIEnv *env,
    jobject thiz,
    jlong modelsPtr,
    jint threads
) {
    (void)env;
    (void)thiz;
    tinyasr_models *m = (tinyasr_models *)(intptr_t)modelsPtr;
    if (!m) return;
    uint32_t t = threads > 0 ? (uint32_t)threads : 1u;
    tinyasr_set_threads(m, t);
}

JNIEXPORT jint JNICALL
Java_com_wasimaster_wmkeyboard_core_voice_tinyasr_TinyAsrEngine_nativeChunkMs(
    JNIEnv *env,
    jobject thiz,
    jlong modelsPtr
) {
    (void)env;
    (void)thiz;
    const tinyasr_models *m = (const tinyasr_models *)(intptr_t)modelsPtr;
    return m ? (jint)tinyasr_chunk_ms(m) : 0;
}

JNIEXPORT jobjectArray JNICALL
Java_com_wasimaster_wmkeyboard_core_voice_tinyasr_TinyAsrEngine_nativeLangs(
    JNIEnv *env,
    jobject thiz,
    jlong modelsPtr
) {
    (void)thiz;
    jclass strCls = (*env)->FindClass(env, "java/lang/String");
    if (!strCls) return NULL;
    const tinyasr_models *m = (const tinyasr_models *)(intptr_t)modelsPtr;
    uint32_t count = m ? tinyasr_lang_count(m) : 0u;
    jobjectArray arr = (*env)->NewObjectArray(env, (jsize)count, strCls, NULL);
    if (!arr) return NULL;
    for (uint32_t i = 0; i < count; i++) {
        const char *code = tinyasr_lang(m, i);
        if (code) {
            jstring js = (*env)->NewStringUTF(env, code);
            if (js) {
                (*env)->SetObjectArrayElement(env, arr, (jsize)i, js);
                (*env)->DeleteLocalRef(env, js);
            }
        }
    }
    return arr;
}

JNIEXPORT void JNICALL
Java_com_wasimaster_wmkeyboard_core_voice_tinyasr_TinyAsrEngine_nativeFree(
    JNIEnv *env,
    jobject thiz,
    jlong modelsPtr
) {
    (void)env;
    (void)thiz;
    tinyasr_models *m = (tinyasr_models *)(intptr_t)modelsPtr;
    if (m) {
        tinyasr_free(m);
        LOGI("nativeFree: released TinyASR model");
    }
}

JNIEXPORT jlong JNICALL
Java_com_wasimaster_wmkeyboard_core_voice_tinyasr_TinyAsrEngine_nativeSessionNew(
    JNIEnv *env,
    jobject thiz,
    jlong modelsPtr,
    jstring lang,
    jint beam,
    jboolean lowCpu,
    jobjectArray errOut
) {
    (void)thiz;
    const tinyasr_models *m = (const tinyasr_models *)(intptr_t)modelsPtr;
    if (!m || !lang) {
        store_error(env, errOut, "TinyASR model not loaded or missing language");
        return 0L;
    }
    const char *c_lang = (*env)->GetStringUTFChars(env, lang, NULL);
    if (!c_lang) {
        store_error(env, errOut, "Failed to read language code");
        return 0L;
    }
    char err[512];
    err[0] = '\0';
    uint32_t b = beam > 0 ? (uint32_t)beam : 0u;
    tinyasr_session *s = tinyasr_session_new(
        m,
        c_lang,
        monotonic_clock_sec,
        b,
        lowCpu == JNI_TRUE ? 1 : 0,
        err,
        sizeof(err)
    );
    (*env)->ReleaseStringUTFChars(env, lang, c_lang);
    if (!s) {
        LOGE("tinyasr_session_new failed: %s", err);
        store_error(env, errOut, err[0] ? err : "tinyasr_session_new failed");
        return 0L;
    }
    return (jlong)(intptr_t)s;
}

JNIEXPORT void JNICALL
Java_com_wasimaster_wmkeyboard_core_voice_tinyasr_TinyAsrEngine_nativeSessionSetContext(
    JNIEnv *env,
    jobject thiz,
    jlong sessionPtr,
    jstring title,
    jstring description,
    jstring caption,
    jfloat score
) {
    (void)thiz;
    tinyasr_session *s = (tinyasr_session *)(intptr_t)sessionPtr;
    if (!s) return;
    const char *c_title = title ? (*env)->GetStringUTFChars(env, title, NULL) : NULL;
    const char *c_desc = description ? (*env)->GetStringUTFChars(env, description, NULL) : NULL;
    const char *c_cap = caption ? (*env)->GetStringUTFChars(env, caption, NULL) : NULL;
    tinyasr_session_set_context(s, c_title, c_desc, c_cap, (float)score);
    if (c_title) (*env)->ReleaseStringUTFChars(env, title, c_title);
    if (c_desc) (*env)->ReleaseStringUTFChars(env, description, c_desc);
    if (c_cap) (*env)->ReleaseStringUTFChars(env, caption, c_cap);
}

JNIEXPORT jstring JNICALL
Java_com_wasimaster_wmkeyboard_core_voice_tinyasr_TinyAsrEngine_nativeSessionPush(
    JNIEnv *env,
    jobject thiz,
    jlong sessionPtr,
    jfloatArray pcm
) {
    (void)thiz;
    tinyasr_session *s = (tinyasr_session *)(intptr_t)sessionPtr;
    if (!s || !pcm) return NULL;
    jsize len = (*env)->GetArrayLength(env, pcm);
    if (len <= 0) return NULL;
    jfloat *elems = (*env)->GetFloatArrayElements(env, pcm, NULL);
    if (!elems) return NULL;
    const char *json = tinyasr_session_push(s, elems, (size_t)len);
    (*env)->ReleaseFloatArrayElements(env, pcm, elems, JNI_ABORT);
    return json ? (*env)->NewStringUTF(env, json) : NULL;
}

JNIEXPORT jstring JNICALL
Java_com_wasimaster_wmkeyboard_core_voice_tinyasr_TinyAsrEngine_nativeSessionFinish(
    JNIEnv *env,
    jobject thiz,
    jlong sessionPtr
) {
    (void)thiz;
    tinyasr_session *s = (tinyasr_session *)(intptr_t)sessionPtr;
    if (!s) return NULL;
    const char *json = tinyasr_session_finish(s);
    return json ? (*env)->NewStringUTF(env, json) : NULL;
}

JNIEXPORT void JNICALL
Java_com_wasimaster_wmkeyboard_core_voice_tinyasr_TinyAsrEngine_nativeSessionSetPause(
    JNIEnv *env,
    jobject thiz,
    jlong sessionPtr,
    jint minPauseMs,
    jboolean autoPunctuate
) {
    (void)env;
    (void)thiz;
    tinyasr_session *s = (tinyasr_session *)(intptr_t)sessionPtr;
    if (!s) return;
    uint32_t ms = minPauseMs > 0 ? (uint32_t)minPauseMs : 0u;
    tinyasr_session_set_pause(s, ms, autoPunctuate == JNI_TRUE ? 1 : 0);
}

JNIEXPORT void JNICALL
Java_com_wasimaster_wmkeyboard_core_voice_tinyasr_TinyAsrEngine_nativeSessionFree(
    JNIEnv *env,
    jobject thiz,
    jlong sessionPtr
) {
    (void)env;
    (void)thiz;
    tinyasr_session *s = (tinyasr_session *)(intptr_t)sessionPtr;
    if (s) {
        tinyasr_session_free(s);
    }
}
