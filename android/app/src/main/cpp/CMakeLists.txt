# ViNext voice SDK (MIT, see VINEXT_LICENSE.txt) — built ONLY under
# `gradle -PwithNativeCore`. The plain flavor has no externalNativeBuild
# block at all, so the default APK keeps shipping zero hand-built native
# code (ONNX Runtime's libonnxruntime*.so are the only ones), exactly like
# the espeak-ng flavor rule. Layout mirrors upstream ViNext:
# targets/voice_sdk/ + core/ + ai_train/ + security/ (relative includes
# preserved; `-I.` resolves upstream's "security/security.h").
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
    # v11.0 (BachDaThan/ViNext@main): single FFI gate, budget tiers,
    # stream state, archetype/deadband helpers, 2-stage HDC, VeriCode.
    targets/voice_sdk/vxs_gate.c
    targets/voice_sdk/vxs_budget.c
    targets/voice_sdk/vxs_stream.c
    targets/voice_sdk/vxs_archetype.c
    targets/voice_sdk/vxs_deadband.c
    targets/voice_sdk/vxs_minimalloc.c
    targets/voice_sdk/vxs_hdc_two_stage.c
    core/smt.c
    core/vericode.c
    core/smt.c
    core/vericode.cert.c
    ai_train/hdc.c
    security/sha3.c
    security/pq_sig.c
    vinext_jni.c
)
# Upstream includes like "security/security.h" are rooted at the repo tree.
target_include_directories(vinext_voice_sdk PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}/tests)
target_compile_features(vinext_voice_sdk PRIVATE c_std_11)
target_compile_options(vinext_voice_sdk PRIVATE -O2 -Wall -Wextra -Werror)
target_link_libraries(vinext_voice_sdk PRIVATE m)

# arm64-v8a: enable the AArch64 Advanced SIMD baseline explicitly so the
# branchless/HDC kernels compile their NEON paths (vxs_branchless.h,
# vxs_hdc_two_stage.c). Harmless on x86_64 emulators (not a target ABI here).
if(ANDROID_ABI STREQUAL "arm64-v8a")
    target_compile_options(vinext_voice_sdk PRIVATE -march=armv8-a+simd)
endif()

# Android 15+ 16 KB page size: every PT_LOAD segment must be 16 KB aligned
# (Play requires this for apps targeting SDK 35+).
target_link_options(vinext_voice_sdk PRIVATE
    -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384)
