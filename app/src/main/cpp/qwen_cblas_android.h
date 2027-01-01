/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

#ifndef BCR_QWEN_CBLAS_ANDROID_H
#define BCR_QWEN_CBLAS_ANDROID_H

#ifdef __cplusplus
extern "C" {
#endif

/* Set the number of threads used by the local SGEMM implementation.
 * Passing 1 shuts the worker pool down. */
void qwen_cblas_set_threads(int n);

#ifdef __cplusplus
}
#endif

#endif /* BCR_QWEN_CBLAS_ANDROID_H */
