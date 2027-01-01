# TinyASR vendored source

This directory contains the unmodified Rust sources and C headers from
https://github.com/dkaraush/tinyasr at commit
`388ffb2eb7d3ba39d9c6b39272f2d6a47b1dc454`.

It is built as a static library with `--features c-api --release` for
`aarch64-linux-android` and `x86_64-linux-android` by `CMakeLists.txt` and
linked into the `bcr_tiny_asr` JNI library. The Android build adds only
`../tinyasr_jni.c`; the upstream source is not modified.

License: Apache-2.0 (see `LICENSE` and `app/src/main/assets/licenses/Apache-2.0.txt`).
Model files are downloaded at runtime from
https://huggingface.co/TelegramMessenger/TinyASR and are not bundled in the APK.
