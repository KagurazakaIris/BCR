/*
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * Small self-contained single-precision GEMM used by the vendored Qwen3-ASR
 * engine in place of OpenBLAS/Accelerate. The engine only calls SGEMM with
 * row-major NoTrans A and either NoTrans or Trans B. Other cases fall back to
 * a straightforward reference implementation.
 */

#include "cblas.h"
#include "qwen_cblas_android.h"

#include <math.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#if defined(__ARM_NEON)
#include <arm_neon.h>
#elif defined(__AVX2__) && defined(__FMA__)
#include <immintrin.h>
#endif

#define CBLAS_MAX_THREADS 8
#define MC 64
#define NC 64
#define KC 128
#define MR 4
#define NR 16

typedef void (*parallel_fn_t)(int tid, int n_threads, void *arg);

static struct {
    pthread_t threads[CBLAS_MAX_THREADS - 1];
    int tids[CBLAS_MAX_THREADS - 1];
    int n_threads;
    int shutdown;

    parallel_fn_t fn;
    void *arg;
    int generation;
    int n_done;

    pthread_mutex_t mutex;
    pthread_cond_t cond_work;
    pthread_cond_t cond_done;
} g_pool = {
    .n_threads = 1,
    .shutdown = 0,
    .generation = 0,
    .n_done = 0,
    .mutex = PTHREAD_MUTEX_INITIALIZER,
    .cond_work = PTHREAD_COND_INITIALIZER,
    .cond_done = PTHREAD_COND_INITIALIZER,
};

static void *worker_loop(void *arg) {
    int tid = *(int *)arg;
    int my_gen = 0;

    for (;;) {
        pthread_mutex_lock(&g_pool.mutex);
        while (g_pool.generation == my_gen && !g_pool.shutdown) {
            pthread_cond_wait(&g_pool.cond_work, &g_pool.mutex);
        }
        if (g_pool.shutdown) {
            pthread_mutex_unlock(&g_pool.mutex);
            return NULL;
        }
        my_gen = g_pool.generation;
        parallel_fn_t fn = g_pool.fn;
        void *a = g_pool.arg;
        int nt = g_pool.n_threads;
        pthread_mutex_unlock(&g_pool.mutex);

        fn(tid, nt, a);

        pthread_mutex_lock(&g_pool.mutex);
        if (++g_pool.n_done >= g_pool.n_threads - 1) {
            pthread_cond_signal(&g_pool.cond_done);
        }
        pthread_mutex_unlock(&g_pool.mutex);
    }
}

void qwen_cblas_set_threads(int n) {
    if (n < 1) n = 1;
    if (n > CBLAS_MAX_THREADS) n = CBLAS_MAX_THREADS;

    if (g_pool.n_threads > 1) {
        pthread_mutex_lock(&g_pool.mutex);
        g_pool.shutdown = 1;
        pthread_cond_broadcast(&g_pool.cond_work);
        pthread_mutex_unlock(&g_pool.mutex);
        for (int i = 0; i < g_pool.n_threads - 1; i++) {
            pthread_join(g_pool.threads[i], NULL);
        }
        g_pool.shutdown = 0;
        g_pool.generation = 0;
        g_pool.n_threads = 1;
    }

    if (n <= 1) return;

    int created = 0;
    for (int i = 0; i < n - 1; i++) {
        g_pool.tids[i] = i + 1;
        if (pthread_create(&g_pool.threads[i], NULL, worker_loop, &g_pool.tids[i]) != 0) {
            break;
        }
        created++;
    }
    g_pool.n_threads = created + 1;
}

static void run_parallel(parallel_fn_t fn, void *arg) {
    if (g_pool.n_threads <= 1) {
        fn(0, 1, arg);
        return;
    }

    pthread_mutex_lock(&g_pool.mutex);
    g_pool.fn = fn;
    g_pool.arg = arg;
    g_pool.n_done = 0;
    g_pool.generation++;
    pthread_cond_broadcast(&g_pool.cond_work);
    pthread_mutex_unlock(&g_pool.mutex);

    fn(0, g_pool.n_threads, arg);

    pthread_mutex_lock(&g_pool.mutex);
    while (g_pool.n_done < g_pool.n_threads - 1) {
        pthread_cond_wait(&g_pool.cond_done, &g_pool.mutex);
    }
    pthread_mutex_unlock(&g_pool.mutex);
}

/* Packed microkernel: A is MR x K (stride K), B is K x NR (stride N),
 * C is MR x NR with row stride ldc. */
static inline void microkernel(const float *A, const float *B, float *C,
                               int K, int N, int ldc, int accum) {
#if defined(__ARM_NEON) || (defined(__AVX2__) && defined(__FMA__))
    const float *a0 = A;
    const float *a1 = A + K;
    const float *a2 = A + 2 * K;
    const float *a3 = A + 3 * K;
    const float *bp = B;
    float *c0p = C;
    float *c1p = C + ldc;
    float *c2p = C + 2 * ldc;
    float *c3p = C + 3 * ldc;
#endif

#if defined(__ARM_NEON)
    (void)N;
    float32x4_t c00, c01, c02, c03;
    float32x4_t c10, c11, c12, c13;
    float32x4_t c20, c21, c22, c23;
    float32x4_t c30, c31, c32, c33;
    if (accum) {
        c00 = vld1q_f32(c0p); c01 = vld1q_f32(c0p + 4);
        c02 = vld1q_f32(c0p + 8); c03 = vld1q_f32(c0p + 12);
        c10 = vld1q_f32(c1p); c11 = vld1q_f32(c1p + 4);
        c12 = vld1q_f32(c1p + 8); c13 = vld1q_f32(c1p + 12);
        c20 = vld1q_f32(c2p); c21 = vld1q_f32(c2p + 4);
        c22 = vld1q_f32(c2p + 8); c23 = vld1q_f32(c2p + 12);
        c30 = vld1q_f32(c3p); c31 = vld1q_f32(c3p + 4);
        c32 = vld1q_f32(c3p + 8); c33 = vld1q_f32(c3p + 12);
    } else {
        c00 = c01 = c02 = c03 = vdupq_n_f32(0.0f);
        c10 = c11 = c12 = c13 = vdupq_n_f32(0.0f);
        c20 = c21 = c22 = c23 = vdupq_n_f32(0.0f);
        c30 = c31 = c32 = c33 = vdupq_n_f32(0.0f);
    }
    for (int k = 0; k < K; k++) {
        float32x4_t b0 = vld1q_f32(bp);
        float32x4_t b1 = vld1q_f32(bp + 4);
        float32x4_t b2 = vld1q_f32(bp + 8);
        float32x4_t b3 = vld1q_f32(bp + 12);
        bp += N;
        float32x4_t v0 = vdupq_n_f32(a0[k]);
        float32x4_t v1 = vdupq_n_f32(a1[k]);
        float32x4_t v2 = vdupq_n_f32(a2[k]);
        float32x4_t v3 = vdupq_n_f32(a3[k]);
        c00 = vfmaq_f32(c00, v0, b0); c01 = vfmaq_f32(c01, v0, b1);
        c02 = vfmaq_f32(c02, v0, b2); c03 = vfmaq_f32(c03, v0, b3);
        c10 = vfmaq_f32(c10, v1, b0); c11 = vfmaq_f32(c11, v1, b1);
        c12 = vfmaq_f32(c12, v1, b2); c13 = vfmaq_f32(c13, v1, b3);
        c20 = vfmaq_f32(c20, v2, b0); c21 = vfmaq_f32(c21, v2, b1);
        c22 = vfmaq_f32(c22, v2, b2); c23 = vfmaq_f32(c23, v2, b3);
        c30 = vfmaq_f32(c30, v3, b0); c31 = vfmaq_f32(c31, v3, b1);
        c32 = vfmaq_f32(c32, v3, b2); c33 = vfmaq_f32(c33, v3, b3);
    }
    vst1q_f32(c0p, c00); vst1q_f32(c0p + 4, c01);
    vst1q_f32(c0p + 8, c02); vst1q_f32(c0p + 12, c03);
    vst1q_f32(c1p, c10); vst1q_f32(c1p + 4, c11);
    vst1q_f32(c1p + 8, c12); vst1q_f32(c1p + 12, c13);
    vst1q_f32(c2p, c20); vst1q_f32(c2p + 4, c21);
    vst1q_f32(c2p + 8, c22); vst1q_f32(c2p + 12, c23);
    vst1q_f32(c3p, c30); vst1q_f32(c3p + 4, c31);
    vst1q_f32(c3p + 8, c32); vst1q_f32(c3p + 12, c33);
#elif defined(__AVX2__) && defined(__FMA__)
    (void)N;
    __m256 c00, c01, c10, c11, c20, c21, c30, c31;
    if (accum) {
        c00 = _mm256_loadu_ps(c0p); c01 = _mm256_loadu_ps(c0p + 8);
        c10 = _mm256_loadu_ps(c1p); c11 = _mm256_loadu_ps(c1p + 8);
        c20 = _mm256_loadu_ps(c2p); c21 = _mm256_loadu_ps(c2p + 8);
        c30 = _mm256_loadu_ps(c3p); c31 = _mm256_loadu_ps(c3p + 8);
    } else {
        c00 = c01 = c10 = c11 = c20 = c21 = c30 = c31 = _mm256_setzero_ps();
    }
    for (int k = 0; k < K; k++) {
        __m256 b0 = _mm256_loadu_ps(bp);
        __m256 b1 = _mm256_loadu_ps(bp + 8);
        bp += N;
        __m256 v0 = _mm256_set1_ps(a0[k]);
        __m256 v1 = _mm256_set1_ps(a1[k]);
        __m256 v2 = _mm256_set1_ps(a2[k]);
        __m256 v3 = _mm256_set1_ps(a3[k]);
        c00 = _mm256_fmadd_ps(v0, b0, c00);
        c01 = _mm256_fmadd_ps(v0, b1, c01);
        c10 = _mm256_fmadd_ps(v1, b0, c10);
        c11 = _mm256_fmadd_ps(v1, b1, c11);
        c20 = _mm256_fmadd_ps(v2, b0, c20);
        c21 = _mm256_fmadd_ps(v2, b1, c21);
        c30 = _mm256_fmadd_ps(v3, b0, c30);
        c31 = _mm256_fmadd_ps(v3, b1, c31);
    }
    _mm256_storeu_ps(c0p, c00); _mm256_storeu_ps(c0p + 8, c01);
    _mm256_storeu_ps(c1p, c10); _mm256_storeu_ps(c1p + 8, c11);
    _mm256_storeu_ps(c2p, c20); _mm256_storeu_ps(c2p + 8, c21);
    _mm256_storeu_ps(c3p, c30); _mm256_storeu_ps(c3p + 8, c31);
#else
    for (int r = 0; r < MR; r++) {
        float *cp = C + (size_t)r * (size_t)ldc;
        const float *ar = A + (size_t)r * (size_t)K;
        if (!accum) {
            for (int j = 0; j < NR; j++) cp[j] = 0.0f;
        }
        for (int k = 0; k < K; k++) {
            float av = ar[k];
            const float *br = B + (size_t)k * (size_t)N;
            for (int j = 0; j < NR; j++) cp[j] += av * br[j];
        }
    }
#endif
}

typedef struct {
    float *C;
    const float *A;
    const float *B;
    int M;
    int K;
    int N;
    int n_mb;
    int n_nb;
} gemm_task_t;

static void compute_block(const gemm_task_t *t, int i0, int i1, int j0, int j1) {
    float Apack[MC * KC];
    float Bpack[KC * NC];

    for (int k0 = 0; k0 < t->K; k0 += KC) {
        int kc = t->K - k0 < KC ? t->K - k0 : KC;
        int ic = i1 - i0;
        int jc = j1 - j0;
        int accum = k0 != 0;

        for (int r = 0; r < ic; r++) {
            memcpy(Apack + (size_t)r * (size_t)kc,
                   t->A + (size_t)(i0 + r) * (size_t)t->K + k0,
                   (size_t)kc * sizeof(float));
        }
        for (int k = 0; k < kc; k++) {
            memcpy(Bpack + (size_t)k * (size_t)jc,
                   t->B + (size_t)(k0 + k) * (size_t)t->N + j0,
                   (size_t)jc * sizeof(float));
        }

        int r = 0;
        for (; r + MR <= ic; r += MR) {
            int c = 0;
            for (; c + NR <= jc; c += NR) {
                microkernel(Apack + (size_t)r * (size_t)kc,
                            Bpack + c,
                            t->C + (size_t)(i0 + r) * (size_t)t->N + (j0 + c),
                            kc, jc, t->N, accum);
            }
            for (; c < jc; c++) {
                for (int rr = 0; rr < MR; rr++) {
                    const float *ar = Apack + (size_t)(r + rr) * (size_t)kc;
                    float *cp = t->C + (size_t)(i0 + r + rr) * (size_t)t->N + (j0 + c);
                    float sum = accum ? *cp : 0.0f;
                    for (int k = 0; k < kc; k++) {
                        sum += ar[k] * Bpack[(size_t)k * (size_t)jc + c];
                    }
                    *cp = sum;
                }
            }
        }
        for (; r < ic; r++) {
            const float *ar = Apack + (size_t)r * (size_t)kc;
            float *cbase = t->C + (size_t)(i0 + r) * (size_t)t->N + j0;
            for (int c = 0; c < jc; c++) {
                float sum = accum ? cbase[c] : 0.0f;
                for (int k = 0; k < kc; k++) {
                    sum += ar[k] * Bpack[(size_t)k * (size_t)jc + c];
                }
                cbase[c] = sum;
            }
        }
    }
}

static void gemm_worker(int tid, int n_threads, void *arg) {
    gemm_task_t *t = (gemm_task_t *)arg;
    int total = t->n_mb * t->n_nb;
    for (int task = tid; task < total; task += n_threads) {
        int bi = task / t->n_nb;
        int bj = task % t->n_nb;
        int i0 = bi * MC;
        int i1 = i0 + MC < t->M ? i0 + MC : t->M;
        int j0 = bj * NC;
        int j1 = j0 + NC < t->N ? j0 + NC : t->N;
        compute_block(t, i0, i1, j0, j1);
    }
}

static void transpose_b(const float *B, float *Bt, int N, int K, int ldb) {
    const int TILE = 32;
    for (int n0 = 0; n0 < N; n0 += TILE) {
        int n1 = n0 + TILE < N ? n0 + TILE : N;
        for (int k0 = 0; k0 < K; k0 += TILE) {
            int k1 = k0 + TILE < K ? k0 + TILE : K;
            for (int n = n0; n < n1; n++) {
                const float *src = B + (size_t)n * (size_t)ldb;
                for (int k = k0; k < k1; k++) {
                    Bt[(size_t)k * (size_t)N + (size_t)n] = src[k];
                }
            }
        }
    }
}

static void gemm_nn_fast(float *C, const float *A, const float *B,
                         int M, int K, int N) {
    gemm_task_t task = {
        .C = C,
        .A = A,
        .B = B,
        .M = M,
        .K = K,
        .N = N,
        .n_mb = (M + MC - 1) / MC,
        .n_nb = (N + NC - 1) / NC,
    };
    if (g_pool.n_threads <= 1 || task.n_mb * task.n_nb <= 1) {
        gemm_worker(0, 1, &task);
    } else {
        run_parallel(gemm_worker, &task);
    }
}

static void sgemm_reference(const CBLAS_ORDER Order,
                            const CBLAS_TRANSPOSE TransA,
                            const CBLAS_TRANSPOSE TransB,
                            int M, int N, int K,
                            float alpha,
                            const float *A, int lda,
                            const float *B, int ldb,
                            float beta,
                            float *C, int ldc) {
    int row_major = (Order == CblasRowMajor);
    for (int i = 0; i < M; i++) {
        for (int j = 0; j < N; j++) {
            float sum = 0.0f;
            for (int k = 0; k < K; k++) {
                float av, bv;
                if (row_major) {
                    av = (TransA == CblasNoTrans) ? A[(size_t)i * lda + k]
                                                  : A[(size_t)k * lda + i];
                    bv = (TransB == CblasNoTrans) ? B[(size_t)k * ldb + j]
                                                  : B[(size_t)j * ldb + k];
                } else {
                    av = (TransA == CblasNoTrans) ? A[(size_t)i + (size_t)k * lda]
                                                  : A[(size_t)k + (size_t)i * lda];
                    bv = (TransB == CblasNoTrans) ? B[(size_t)j * ldb + k]
                                                  : B[(size_t)k * ldb + j];
                }
                sum += av * bv;
            }
            size_t ci = row_major ? (size_t)i * ldc + j : (size_t)j * ldc + i;
            float old = (beta == 0.0f) ? 0.0f : beta * C[ci];
            C[ci] = old + alpha * sum;
        }
    }
}

void cblas_sgemm(const CBLAS_ORDER Order,
                 const CBLAS_TRANSPOSE TransA,
                 const CBLAS_TRANSPOSE TransB,
                 const int M, const int N, const int K,
                 const float alpha,
                 const float *A, const int lda,
                 const float *B, const int ldb,
                 const float beta,
                 float *C, const int ldc) {
    if (M <= 0 || N <= 0 || K <= 0 || !A || !B || !C) {
        return;
    }

    int fast = Order == CblasRowMajor &&
               TransA == CblasNoTrans &&
               alpha == 1.0f && beta == 0.0f &&
               lda == K && ldc == N &&
               (TransB == CblasNoTrans || TransB == CblasTrans);

    if (fast && TransB == CblasNoTrans && ldb == N) {
        gemm_nn_fast(C, A, B, M, K, N);
        return;
    }

    if (fast && TransB == CblasTrans && ldb == K) {
        size_t elems = (size_t)K * (size_t)N;
        if (elems <= SIZE_MAX / sizeof(float)) {
            float *Bt = (float *)malloc(elems * sizeof(float));
            if (Bt) {
                transpose_b(B, Bt, N, K, ldb);
                gemm_nn_fast(C, A, Bt, M, K, N);
                free(Bt);
                return;
            }
        }
    }

    sgemm_reference(Order, TransA, TransB, M, N, K, alpha, A, lda, B, ldb,
                    beta, C, ldc);
}
