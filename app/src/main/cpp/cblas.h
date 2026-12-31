/*
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * Minimal CBLAS ABI subset used by the vendored Qwen3-ASR C engine.
 * Implemented locally for Android in qwen_cblas_android.c (no external BLAS).
 */

#ifndef BCR_CBLAS_H
#define BCR_CBLAS_H

#ifdef __cplusplus
extern "C" {
#endif

typedef enum {
    CblasRowMajor = 101,
    CblasColMajor = 102
} CBLAS_ORDER;

typedef enum {
    CblasNoTrans = 111,
    CblasTrans = 112,
    CblasConjTrans = 113
} CBLAS_TRANSPOSE;

void cblas_sgemm(const CBLAS_ORDER Order,
                 const CBLAS_TRANSPOSE TransA,
                 const CBLAS_TRANSPOSE TransB,
                 const int M, const int N, const int K,
                 const float alpha,
                 const float *A, const int lda,
                 const float *B, const int ldb,
                 const float beta,
                 float *C, const int ldc);

#ifdef __cplusplus
}
#endif

#endif /* BCR_CBLAS_H */
