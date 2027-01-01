# Vendored Qwen3-ASR C engine

Upstream project: https://github.com/antirez/qwen-asr
Upstream commit: `924694251d9e0f18e5d86bbd06aa3ab5f870002d` (HEAD 9246942)
License: MIT (see `LICENSE` in this directory)

Only the CPU inference engine files required by the Android JNI wrapper are
vendored here, unmodified from the pinned commit:

| File | SHA-256 |
| --- | --- |
| `qwen_asr.c` | `16629c4cba633c7f564837102aa1aef3ecfb912fd6683e37d8516fa3630458f9` |
| `qwen_asr.h` | `a3a38c850e4dd3e98d16cbd52ed8157a65a16db5882b7429140483545b6cacc3` |
| `qwen_asr_audio.c` | `ddf03be0d0fe8505c20a1658c81c78b9237db70ba60dbebacad7511cc14d6fa6` |
| `qwen_asr_audio.h` | `381bf3d1af4cbcab5d8e18da22b843bf480576d18836fc2fed20790ce0a151d2` |
| `qwen_asr_decoder.c` | `6e4d06956c67aa3d72a1db5eb591aea09598386256994d7ac3c358a207424818` |
| `qwen_asr_encoder.c` | `1a6d30d59f7075550128d493b47e9c955c29b8d30a2b5017c9f915da3e2ca477` |
| `qwen_asr_kernels.c` | `c00f09aec2b0c68e75327b7789c204615e1ff13908c532d0c72a2528922628de` |
| `qwen_asr_kernels.h` | `000ad22fdb20bafdfd014a92b302687535c80ec7aa2fa6668c3b2b5c7c7b9eb8` |
| `qwen_asr_kernels_avx.c` | `e760821aa33a336ccb0497add37a30994d79a63cbe96518140c0d82ef7d4ce24` |
| `qwen_asr_kernels_generic.c` | `e5b272ee73648e7071015305bf6fd60fa2cc16dfec5cd1ce625a5d9ac5b6668a` |
| `qwen_asr_kernels_impl.h` | `f345a900b7ae02bc9d62a95932f47b517bd97e939dea6dc7cf0030ede7826917` |
| `qwen_asr_kernels_neon.c` | `cca32095c7dd335d4ec0a2afa623b8c1c62e4e91b5f6e0049e301a6850cd09a8` |
| `qwen_asr_safetensors.c` | `22d38b866de0f95afcdfd74a7fdd13ceef6de2ed2692ebee750bfabd6304c074` |
| `qwen_asr_safetensors.h` | `b4e863e6a68328ce25d61de48cb9fe51e867847b8ff315a0c65acd361a5d8b81` |
| `qwen_asr_tokenizer.c` | `b648c625abd038125aadf5279df1c4c4952e346ac44e83e6afbde214e88df67e` |
| `qwen_asr_tokenizer.h` | `dca114019c5a874ec281b7648ac9316959ffbb16f5040f168b16f26bebe97d7e` |
| `LICENSE` | `663e51edcd9a3a8f858018ce6924ad2895a24c269c26c39ad75325bcd0f7e5bc` |

The Android build defines `USE_BLAS` and supplies a local `cblas_sgemm`
implementation (`../qwen_cblas_android.c`) so no external BLAS library is
needed. GPU backends, CLI, tests and sample files are not vendored.
