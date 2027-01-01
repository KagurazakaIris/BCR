# SPDX-License-Identifier: GPL-3.0-only

cmake_minimum_required(VERSION 3.22.1)
project(bcr_qwen_asr C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

set(QWEN_ASR_DIR "${CMAKE_CURRENT_SOURCE_DIR}/qwen_asr")
set(TINYASR_DIR "${CMAKE_CURRENT_SOURCE_DIR}/tinyasr")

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

    # Keep the Android x86_64 baseline: some emulator and hardware CPUs do
    # not advertise AVX2/FMA. The engine uses NEON on arm64 and the portable
    # kernels when AVX2 is unavailable.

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

if(QWEN_FULL_ENGINE)
    if(ANDROID_ABI STREQUAL "arm64-v8a")
        set(TINYASR_RUST_TARGET "aarch64-linux-android")
        set(TINYASR_RUST_ENV "AARCH64_LINUX_ANDROID")
    elseif(ANDROID_ABI STREQUAL "x86_64")
        set(TINYASR_RUST_TARGET "x86_64-linux-android")
        set(TINYASR_RUST_ENV "X86_64_LINUX_ANDROID")
    endif()

    find_program(CARGO_EXECUTABLE cargo REQUIRED)
    get_filename_component(APP_BUILD_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../build" ABSOLUTE)
    set(TINYASR_TARGET_DIR "${APP_BUILD_DIR}/rust-target")
    set(TINYASR_LIB "${CMAKE_CURRENT_BINARY_DIR}/libtinyasr.a")
    file(GLOB_RECURSE TINYASR_SOURCES CONFIGURE_DEPENDS "${TINYASR_DIR}/src/*.rs")

    add_custom_command(
        OUTPUT "${TINYASR_LIB}"
        COMMAND ${CMAKE_COMMAND} -E env
            "CARGO_TARGET_DIR=${TINYASR_TARGET_DIR}"
            "CARGO_TARGET_${TINYASR_RUST_ENV}_LINKER=${CMAKE_C_COMPILER}"
            "${CARGO_EXECUTABLE}" build
            --manifest-path "${TINYASR_DIR}/Cargo.toml"
            --release
            --locked
            --features c-api
            --target "${TINYASR_RUST_TARGET}"
        COMMAND ${CMAKE_COMMAND} -E copy_if_different
            "${TINYASR_TARGET_DIR}/${TINYASR_RUST_TARGET}/release/libtinyasr.a"
            "${TINYASR_LIB}"
        DEPENDS ${TINYASR_SOURCES}
            "${TINYASR_DIR}/Cargo.toml"
            "${TINYASR_DIR}/Cargo.lock"
        WORKING_DIRECTORY "${TINYASR_DIR}"
        COMMENT "Building TinyASR for ${TINYASR_RUST_TARGET}"
        VERBATIM
    )

    add_custom_target(tinyasr_build DEPENDS "${TINYASR_LIB}")
    add_library(tinyasr STATIC IMPORTED GLOBAL)
    set_target_properties(tinyasr PROPERTIES IMPORTED_LOCATION "${TINYASR_LIB}")

    add_library(bcr_tiny_asr SHARED tinyasr_jni.c)
    add_dependencies(bcr_tiny_asr tinyasr_build)
    target_include_directories(bcr_tiny_asr PRIVATE
        "${TINYASR_DIR}/include"
    )
    target_compile_options(bcr_tiny_asr PRIVATE
        -O3
        -fvisibility=hidden
        -Wall
        -Wextra
    )
    target_link_options(bcr_tiny_asr PRIVATE
        -Wl,-z,max-page-size=16384
        -Wl,-z,common-page-size=16384
        -Wl,--exclude-libs,ALL
        -Wl,--gc-sections
    )
    target_link_libraries(bcr_tiny_asr PRIVATE tinyasr m log)
else()
    add_library(bcr_tiny_asr SHARED tinyasr_jni.c)
    target_compile_definitions(bcr_tiny_asr PRIVATE BCR_TINYASR_STUB)
    target_compile_options(bcr_tiny_asr PRIVATE
        -O2
        -fvisibility=hidden
        -Wall
        -Wextra
    )
    target_link_options(bcr_tiny_asr PRIVATE
        -Wl,-z,max-page-size=16384
        -Wl,-z,common-page-size=16384
    )
endif()
