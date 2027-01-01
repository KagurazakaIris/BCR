/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#ifdef BCR_QWEN_STUB

JNIEXPORT jboolean JNICALL
Java_com_chiller3_bcr_transcription_QwenAsr_nativeAvailable(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_chiller3_bcr_transcription_QwenAsr_nativeCreate(JNIEnv *env, jclass clazz,
                                                         jstring model_dir) {
    (void)env;
    (void)clazz;
    (void)model_dir;
    return 0;
}

JNIEXPORT jbyteArray JNICALL
Java_com_chiller3_bcr_transcription_QwenAsr_nativeTranscribe(JNIEnv *env, jclass clazz,
                                                             jlong handle, jfloatArray samples) {
    (void)env;
    (void)clazz;
    (void)handle;
    (void)samples;
    return NULL;
}

JNIEXPORT jboolean JNICALL
Java_com_chiller3_bcr_transcription_QwenAsr_nativeSetLanguage(JNIEnv *env, jclass clazz,
                                                             jlong handle, jstring language) {
    (void)env;
    (void)clazz;
    (void)handle;
    (void)language;
    return JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_chiller3_bcr_transcription_QwenAsr_nativeSupportedLanguages(JNIEnv *env, jclass clazz) {
    (void)clazz;
    return (*env)->NewStringUTF(env, "");
}

JNIEXPORT void JNICALL
Java_com_chiller3_bcr_transcription_QwenAsr_nativeDestroy(JNIEnv *env, jclass clazz,
                                                          jlong handle) {
    (void)env;
    (void)clazz;
    (void)handle;
}

#else /* !BCR_QWEN_STUB */

#include <limits.h>
#include <pthread.h>
#include <unistd.h>

#include "qwen_asr.h"
#include "qwen_asr_kernels.h"
#include "qwen_cblas_android.h"

#ifndef BCR_QWEN_MAX_THREADS
#define BCR_QWEN_MAX_THREADS 4
#endif

/* 20-second segments bound encoder/decoder memory and compute per segment.
 * The engine splits longer inputs near silence boundaries. */
#define BCR_QWEN_SEGMENT_SEC 20.0f
#define BCR_QWEN_SEARCH_SEC 3.0f

/* The upstream engine has process-global state (thread pool, scratch buffers,
 * tokenizer mapping). Serialize every operation so the JNI surface stays safe
 * even if multiple QwenAsr instances are used from different threads. */
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_active_handles = 0;

static int pick_thread_count(void) {
    long cpus = sysconf(_SC_NPROCESSORS_ONLN);
    if (cpus < 1) cpus = 1;
    if (cpus > BCR_QWEN_MAX_THREADS) cpus = BCR_QWEN_MAX_THREADS;
    return (int)cpus;
}

JNIEXPORT jboolean JNICALL
Java_com_chiller3_bcr_transcription_QwenAsr_nativeAvailable(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return JNI_TRUE;
}

JNIEXPORT jlong JNICALL
Java_com_chiller3_bcr_transcription_QwenAsr_nativeCreate(JNIEnv *env, jclass clazz,
                                                         jstring model_dir) {
    (void)clazz;
    if (!model_dir) {
        return 0;
    }

    const char *path = (*env)->GetStringUTFChars(env, model_dir, NULL);
    if (!path) {
        return 0;
    }
    if (path[0] == '\0' || strlen(path) >= 512) {
        (*env)->ReleaseStringUTFChars(env, model_dir, path);
        return 0;
    }

    pthread_mutex_lock(&g_lock);
    qwen_verbose = 0;
    qwen_monitor = 0;

    if (g_active_handles == 0) {
        int threads = pick_thread_count();
        qwen_set_threads(threads);
        qwen_cblas_set_threads(threads);
    }

    qwen_ctx_t *ctx = qwen_load(path);
    (*env)->ReleaseStringUTFChars(env, model_dir, path);
    if (ctx) {
        ctx->segment_sec = BCR_QWEN_SEGMENT_SEC;
        ctx->search_sec = BCR_QWEN_SEARCH_SEC;
        g_active_handles++;
    }
    pthread_mutex_unlock(&g_lock);

    return (jlong)(intptr_t)ctx;
}

JNIEXPORT jbyteArray JNICALL
Java_com_chiller3_bcr_transcription_QwenAsr_nativeTranscribe(JNIEnv *env, jclass clazz,
                                                             jlong handle, jfloatArray samples) {
    (void)clazz;
    if (handle == 0 || !samples) {
        return NULL;
    }
    jsize len = (*env)->GetArrayLength(env, samples);
    if (len <= 0) {
        return (*env)->NewByteArray(env, 0);
    }
    if ((uint64_t)len > (uint64_t)(SIZE_MAX / sizeof(float)) ||
        len > INT_MAX / 2) {
        return NULL;
    }

    float *pcm = (float *)malloc((size_t)len * sizeof(float));
    if (!pcm) {
        return NULL;
    }

    /* Pull the array over in bounded pieces rather than pinning it. */
    const jsize COPY_CHUNK = 8192;
    for (jsize off = 0; off < len; off += COPY_CHUNK) {
        jsize n = len - off;
        if (n > COPY_CHUNK) n = COPY_CHUNK;
        (*env)->GetFloatArrayRegion(env, samples, off, n, pcm + off);
        if ((*env)->ExceptionCheck(env)) {
            free(pcm);
            return NULL;
        }
    }
    for (jsize i = 0; i < len; i++) {
        float v = pcm[i];
        uint32_t bits;
        memcpy(&bits, &v, sizeof(bits));
        if ((bits & 0x7f800000u) == 0x7f800000u) {
            v = 0.0f; /* NaN or infinity */
        } else if (v > 1.0f) {
            v = 1.0f;
        } else if (v < -1.0f) {
            v = -1.0f;
        }
        pcm[i] = v;
    }

    pthread_mutex_lock(&g_lock);
    qwen_ctx_t *ctx = (qwen_ctx_t *)(intptr_t)handle;
    char *text = qwen_transcribe_audio(ctx, pcm, (int)len);
    pthread_mutex_unlock(&g_lock);
    free(pcm);

    if (!text) {
        return NULL;
    }

    size_t text_len = strlen(text);
    if (text_len > (size_t)INT_MAX) {
        free(text);
        return NULL;
    }
    jbyteArray result = (*env)->NewByteArray(env, (jsize)text_len);
    if (result) {
        (*env)->SetByteArrayRegion(env, result, 0, (jsize)text_len,
                                   (const jbyte *)text);
    }
    free(text);
    return result;
}

JNIEXPORT jboolean JNICALL
Java_com_chiller3_bcr_transcription_QwenAsr_nativeSetLanguage(JNIEnv *env, jclass clazz,
                                                             jlong handle, jstring language) {
    (void)clazz;
    if (handle == 0) {
        return JNI_FALSE;
    }
    const char *lang = NULL;
    if (language) {
        lang = (*env)->GetStringUTFChars(env, language, NULL);
        if (!lang) {
            return JNI_FALSE;
        }
    }
    pthread_mutex_lock(&g_lock);
    qwen_ctx_t *ctx = (qwen_ctx_t *)(intptr_t)handle;
    int result = qwen_set_force_language(ctx, lang);
    pthread_mutex_unlock(&g_lock);
    if (lang) {
        (*env)->ReleaseStringUTFChars(env, language, lang);
    }
    return result == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_chiller3_bcr_transcription_QwenAsr_nativeSupportedLanguages(JNIEnv *env, jclass clazz) {
    (void)clazz;
    return (*env)->NewStringUTF(env, qwen_supported_languages_csv());
}

JNIEXPORT void JNICALL
Java_com_chiller3_bcr_transcription_QwenAsr_nativeDestroy(JNIEnv *env, jclass clazz,
                                                          jlong handle) {
    (void)env;
    (void)clazz;
    if (handle == 0) {
        return;
    }

    pthread_mutex_lock(&g_lock);
    qwen_ctx_t *ctx = (qwen_ctx_t *)(intptr_t)handle;
    qwen_free(ctx);
    if (g_active_handles > 0) {
        g_active_handles--;
    }
    if (g_active_handles == 0) {
        qwen_cblas_set_threads(1);
        qwen_set_threads(1);
    }
    pthread_mutex_unlock(&g_lock);
}

#endif /* BCR_QWEN_STUB */
