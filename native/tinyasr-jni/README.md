# TinyASR JNI bridge

`libwmtinyasr.so` is `tinyasr_jni.c` linked against Telegram TinyASR's
prebuilt `libtinyasr.a` (Zapformer + Silero VAD, Apache-2.0; see LICENSE).
The bridge and header are carried over from the BornoBit / Bit2Board
keyboards, where this setup is proven for Bengali voice typing.

The archive is a binary and is not tracked in git. To build the library:

1. Copy `libtinyasr.a` (arm64-v8a) to `prebuilt/arm64-v8a/libtinyasr.a`.
2. Run `ANDROID_NDK=/path/to/ndk native/tinyasr-jni/build.sh`.
3. Commit the resulting
   `core/voice/src/tinyasr/jniLibs/arm64-v8a/libwmtinyasr.so`.

Without the `.so` the app still builds; TinyASR reports itself unavailable
and dictation falls back to the other engines. The Bengali model itself is
downloaded in-app with SHA-256 verification (see `TinyAsrModelStore`).
