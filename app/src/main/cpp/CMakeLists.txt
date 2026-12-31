# SPDX-License-Identifier: GPL-3.0-only

cmake_minimum_required(VERSION 3.22.1)
project(bcr_qwen_asr C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

set(QWEN_ASR_DIR "${CMAKE_CURRENT_SOURCE_DIR}/qwen_asr")

if(ANDROID_ABI STREQUAL "arm64-v8a" OR ANDROID_ABI STREQUAL "x86_64")
    set(QWEN_FULL_ENGINE ON)
else()
    set(QWEN_FULL_ENGINE OFF)
endif()

if(QWEN_FULL_ENGINE)
    set(QWEN_ENGINE_SOURCES
        "${QWEN_ASR_DIR}/qwen_asr.c"
        "${QWEN_ASR_DIR}/qwen_asr_audio.c"
        "${QWEN_ASR_DIR}/qwen_asr_decoder.c"
        "${QWEN_ASR_DIR}/qwen_asr_encoder.c"
        "${QWEN_ASR_DIR}/qwen_asr_kernels.c"
        "${QWEN_ASR_DIR}/qwen_asr_kernels_avx.c"
        "${QWEN_ASR_DIR}/qwen_asr_kernels_generic.c"
        "${QWEN_ASR_DIR}/qwen_asr_kernels_neon.c"
        "${QWEN_ASR_DIR}/qwen_asr_safetensors.c"
        "${QWEN_ASR_DIR}/qwen_asr_tokenizer.c"
    )

    add_library(bcr_qwen_asr SHARED
        qwen_asr_jni.c
        qwen_cblas_android.c
        ${QWEN_ENGINE_SOURCES}
    )

    target_include_directories(bcr_qwen_asr PRIVATE
        "${CMAKE_CURRENT_SOURCE_DIR}"
        "${QWEN_ASR_DIR}"
    )

    target_compile_definitions(bcr_qwen_asr PRIVATE USE_BLAS)

    target_compile_options(bcr_qwen_asr PRIVATE
        -O3
        -ffast-math
        -fvisibility=hidden
        -Wall
        -Wextra
    )

    if(ANDROID_ABI STREQUAL "x86_64")
        # Keep the JNI entry points usable on baseline x86_64. Only call the
        # optimized engine after checking the CPU and OS vector support.
        target_compile_options(bcr_qwen_asr PRIVATE -mavx2 -mfma)
        set_source_files_properties(qwen_asr_jni.c PROPERTIES
            COMPILE_OPTIONS "-mno-avx;-mno-avx2;-mno-fma"
        )
    endif()

    target_link_options(bcr_qwen_asr PRIVATE
        -Wl,-z,max-page-size=16384
        -Wl,-z,common-page-size=16384
        -Wl,--exclude-libs,ALL
    )

    target_link_libraries(bcr_qwen_asr PRIVATE m log)
else()
    add_library(bcr_qwen_asr SHARED qwen_asr_jni.c)
    target_compile_definitions(bcr_qwen_asr PRIVATE BCR_QWEN_STUB)
    target_compile_options(bcr_qwen_asr PRIVATE
        -O2
        -fvisibility=hidden
        -Wall
        -Wextra
    )
    target_link_options(bcr_qwen_asr PRIVATE
        -Wl,-z,max-page-size=16384
        -Wl,-z,common-page-size=16384
    )
endif()
