# ViNext voice SDK (MIT, see VINEXT_LICENSE.txt) — built ONLY under
# `gradle -PwithNativeCore`. The plain flavor has no externalNativeBuild
# block at all, so the default APK keeps shipping zero hand-built native
# code (ONNX Runtime's libonnxruntime*.so are the only ones), exactly like
# the espeak-ng flavor rule. Layout mirrors upstream ViNext:
# targets/voice_sdk/ + ai_train/ + security/ (relative includes preserved).
cmake_minimum_required(VERSION 3.22.1)
project(vinext_voice_sdk LANGUAGES C)

add_library(vinext_voice_sdk SHARED
    targets/voice_sdk/vxs_common.c
    targets/voice_sdk/vxs_narrative.c
    targets/voice_sdk/vxs_text.c
    targets/voice_sdk/vxs_governor.c
    targets/voice_sdk/vxs_codec.c
    targets/voice_sdk/vxs_fx.c
    targets/voice_sdk/vxs_stft.c
    ai_train/hdc.c
    security/sha3.c
    security/pq_sig.c
    vinext_jni.c
)
target_compile_features(vinext_voice_sdk PRIVATE c_std_11)
target_compile_options(vinext_voice_sdk PRIVATE -O2 -Wall -Wextra -Werror)
target_link_libraries(vinext_voice_sdk PRIVATE m)
# Android 15+ 16 KB page size: every PT_LOAD segment must be 16 KB aligned.
target_link_options(vinext_voice_sdk PRIVATE
    -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384)
