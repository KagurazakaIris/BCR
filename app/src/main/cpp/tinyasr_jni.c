/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

#ifndef BCR_TINYASR_STUB
#define _GNU_SOURCE
#endif

#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#ifdef BCR_TINYASR_STUB

JNIEXPORT jboolean JNICALL
Java_com_chiller3_bcr_transcription_TinyAsr_nativeAvailable(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_chiller3_bcr_transcription_TinyAsr_nativeCreate(JNIEnv *env, jclass clazz,
                                                         jstring asr_path, jstring vad_path,
                                                         jstring para_path, jint threads) {
    (void)env;
    (void)clazz;
    (void)asr_path;
    (void)vad_path;
    (void)para_path;
    (void)threads;
    return 0;
}

JNIEXPORT jbyteArray JNICALL
Java_com_chiller3_bcr_transcription_TinyAsr_nativeTranscribe(JNIEnv *env, jclass clazz,
                                                             jlong handle, jstring language,
                                                             jfloatArray samples) {
    (void)env;
    (void)clazz;
    (void)handle;
    (void)language;
    (void)samples;
    return NULL;
}

JNIEXPORT void JNICALL
Java_com_chiller3_bcr_transcription_TinyAsr_nativeDestroy(JNIEnv *env, jclass clazz,
                                                          jlong handle) {
    (void)env;
    (void)clazz;
    (void)handle;
}

#else /* !BCR_TINYASR_STUB */

#include <limits.h>
#include <sched.h>
#include <stdio.h>
#include <unistd.h>

#include <android/log.h>

#include "tinyasr.h"

#define LOG_TAG "BcrTinyAsr"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

#define BCR_TINYASR_MAX_THREADS 4

typedef struct {
    tinyasr_models *models;
} bcr_tinyasr_t;

static int read_big_core_count(void) {
    int cap[CPU_SETSIZE], n = 0, max = 0, big = 0;
    for (; n < CPU_SETSIZE; n++) {
        char path[64];
        snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (f == NULL) break;
        if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        fclose(f);
        if (cap[n] > max) max = cap[n];
    }
    for (int i = 0; i < n; i++) {
        if (max > 0 && cap[i] * 10 >= max * 9) big++;
    }
    return big;
}

/* Pin the calling thread to the fastest CPU cluster, as recommended by tinyasr.h. */
static int pin_to_big_cores(cpu_set_t *old_set) {
    if (sched_getaffinity(0, sizeof(*old_set), old_set) != 0) return 0;
    int cap[CPU_SETSIZE], n = 0, max = 0, big = 0;
    for (; n < CPU_SETSIZE; n++) {
        char path[64];
        snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (f == NULL) break;
        if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        fclose(f);
        if (cap[n] > max) max = cap[n];
    }
    if (max <= 0) return 0;
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int i = 0; i < n; i++) {
        if (cap[i] * 10 >= max * 9) {
            CPU_SET(i, &set);
            big++;
        }
    }
    if (big > 0 && sched_setaffinity(0, sizeof set, &set) == 0) {
        return 1;
    }
    return 0;
}

static void restore_affinity(const cpu_set_t *old_set) {
    sched_setaffinity(0, sizeof(*old_set), old_set);
}

static int default_thread_count(void) {
    int big = read_big_core_count();
    if (big > 0) {
        return big > BCR_TINYASR_MAX_THREADS ? BCR_TINYASR_MAX_THREADS : big;
    }
    long cpus = sysconf(_SC_NPROCESSORS_ONLN);
    if (cpus < 1) cpus = 1;
    if (cpus > BCR_TINYASR_MAX_THREADS) cpus = BCR_TINYASR_MAX_THREADS;
    return (int)cpus;
}

JNIEXPORT jboolean JNICALL
Java_com_chiller3_bcr_transcription_TinyAsr_nativeAvailable(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return tinyasr_version() == 10 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_chiller3_bcr_transcription_TinyAsr_nativeCreate(JNIEnv *env, jclass clazz,
                                                         jstring asr_path, jstring vad_path,
                                                         jstring para_path, jint threads) {
    (void)clazz;
    if (!asr_path || !vad_path) return 0;

    const char *asr = (*env)->GetStringUTFChars(env, asr_path, NULL);
    if (!asr) return 0;
    const char *vad = (*env)->GetStringUTFChars(env, vad_path, NULL);
    if (!vad) {
        (*env)->ReleaseStringUTFChars(env, asr_path, asr);
        return 0;
    }
    const char *para = NULL;
    if (para_path) {
        para = (*env)->GetStringUTFChars(env, para_path, NULL);
    }

    char err[512] = {0};
    tinyasr_models *models = tinyasr_load_file(asr, vad, err, sizeof err);
    if (models && para && para[0] != '\0') {
        char para_err[512] = {0};
        if (tinyasr_set_para_file(models, para, para_err, sizeof para_err) != 1) {
            LOGW("tinypar was not loaded: %s", para_err);
        }
    }

    (*env)->ReleaseStringUTFChars(env, asr_path, asr);
    (*env)->ReleaseStringUTFChars(env, vad_path, vad);
    if (para) {
        (*env)->ReleaseStringUTFChars(env, para_path, para);
    }

    if (!models) {
        LOGW("tinyasr_load_file failed: %s", err);
        return 0;
    }

    int n_threads = threads > 0 ? threads : default_thread_count();
    if (n_threads < 1) n_threads = 1;
    if (n_threads > BCR_TINYASR_MAX_THREADS) n_threads = BCR_TINYASR_MAX_THREADS;
    tinyasr_set_threads(models, (uint32_t)n_threads);

    bcr_tinyasr_t *handle = (bcr_tinyasr_t *)calloc(1, sizeof(*handle));
    if (!handle) {
        tinyasr_free(models);
        return 0;
    }
    handle->models = models;
    return (jlong)(intptr_t)handle;
}

JNIEXPORT jbyteArray JNICALL
Java_com_chiller3_bcr_transcription_TinyAsr_nativeTranscribe(JNIEnv *env, jclass clazz,
                                                             jlong handle, jstring language,
                                                             jfloatArray samples) {
    (void)clazz;
    if (handle == 0 || !language || !samples) return NULL;

    jsize len = (*env)->GetArrayLength(env, samples);
    if (len <= 0) return (*env)->NewByteArray(env, 0);
    if ((uint64_t)len > (uint64_t)(SIZE_MAX / sizeof(float))) return NULL;

    const char *lang = (*env)->GetStringUTFChars(env, language, NULL);
    if (!lang) return NULL;
    if (lang[0] == '\0' || strlen(lang) >= 64) {
        (*env)->ReleaseStringUTFChars(env, language, lang);
        return NULL;
    }

    float *pcm = (float *)malloc((size_t)len * sizeof(float));
    if (!pcm) {
        (*env)->ReleaseStringUTFChars(env, language, lang);
        return NULL;
    }

    const jsize COPY_CHUNK = 8192;
    for (jsize off = 0; off < len; off += COPY_CHUNK) {
        jsize n = len - off;
        if (n > COPY_CHUNK) n = COPY_CHUNK;
        (*env)->GetFloatArrayRegion(env, samples, off, n, pcm + off);
        if ((*env)->ExceptionCheck(env)) {
            free(pcm);
            (*env)->ReleaseStringUTFChars(env, language, lang);
            return NULL;
        }
    }
    for (jsize i = 0; i < len; i++) {
        float v = pcm[i];
        uint32_t bits;
        memcpy(&bits, &v, sizeof(bits));
        if ((bits & 0x7f800000u) == 0x7f800000u) {
            v = 0.0f;
        } else if (v > 1.0f) {
            v = 1.0f;
        } else if (v < -1.0f) {
            v = -1.0f;
        }
        pcm[i] = v;
    }

    cpu_set_t old_affinity;
    int pinned = pin_to_big_cores(&old_affinity);

    bcr_tinyasr_t *native = (bcr_tinyasr_t *)(intptr_t)handle;
    char err[512] = {0};
    tinyasr_file *file = tinyasr_file_new(native->models, lang, 0, err, sizeof err);
    (*env)->ReleaseStringUTFChars(env, language, lang);
    if (!file) {
        LOGW("tinyasr_file_new failed: %s", err);
        if (pinned) restore_affinity(&old_affinity);
        free(pcm);
        return NULL;
    }

    tinyasr_file_push(file, pcm, (size_t)len);
    tinyasr_file_finish(file);
    free(pcm);

    char *out = NULL;
    size_t out_len = 0;
    size_t out_cap = 0;
    const char *words;
    while ((words = tinyasr_file_next(file)) != NULL) {
        size_t n = strlen(words);
        if (n == 0) continue;
        size_t need = out_len + (out_len > 0 ? 1 : 0) + n;
        if (need + 1 > out_cap) {
            size_t new_cap = out_cap ? out_cap : 1024;
            while (new_cap < need + 1) {
                if (new_cap > SIZE_MAX / 2) {
                    new_cap = need + 1;
                    break;
                }
                new_cap *= 2;
            }
            char *tmp = (char *)realloc(out, new_cap);
            if (!tmp) {
                free(out);
                tinyasr_file_free(file);
                if (pinned) restore_affinity(&old_affinity);
                return NULL;
            }
            out = tmp;
            out_cap = new_cap;
        }
        if (out_len > 0) out[out_len++] = '\n';
        memcpy(out + out_len, words, n);
        out_len += n;
    }
    tinyasr_file_free(file);

    if (!out) out_len = 0;
    if (pinned) restore_affinity(&old_affinity);
    if (out_len > (size_t)INT_MAX) {
        free(out);
        return NULL;
    }
    jbyteArray result = (*env)->NewByteArray(env, (jsize)out_len);
    if (result && out_len > 0) {
        (*env)->SetByteArrayRegion(env, result, 0, (jsize)out_len, (const jbyte *)out);
    }
    free(out);
    return result;
}

JNIEXPORT void JNICALL
Java_com_chiller3_bcr_transcription_TinyAsr_nativeDestroy(JNIEnv *env, jclass clazz,
                                                          jlong handle) {
    (void)env;
    (void)clazz;
    if (handle == 0) return;
    bcr_tinyasr_t *native = (bcr_tinyasr_t *)(intptr_t)handle;
    tinyasr_free(native->models);
    free(native);
}

#endif /* BCR_TINYASR_STUB */
