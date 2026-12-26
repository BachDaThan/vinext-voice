#!/usr/bin/env bash
# Build the ViNext v11.0 voice SDK for the *host* CPU so the Python render
# path (scripts/voice_fx.py -> scripts/native_sdk.py) can use the same C11
# kernels the Android APK ships. Kaggle's CPU is x86_64, so -march=native is
# safe here (the APK build uses -march=armv8-a+simd instead, see CMakeLists).
#
#   bash scripts/build_native_sdk.sh              # build/libvinext_voice_sdk.so
#   VINEXT_SDK_LIB=/tmp/x.so bash scripts/build_native_sdk.sh
#   bash scripts/build_native_sdk.sh --check      # build + self-test
set -euo pipefail
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
CPP="$ROOT/android/app/src/main/cpp"
OUT="${VINEXT_SDK_LIB:-$ROOT/build/libvinext_voice_sdk.so}"
CC=${CC:-cc}
mkdir -p "$(dirname -- "$OUT")"

SOURCES=(
    "$CPP/targets/voice_sdk/vxs_common.c"
    "$CPP/targets/voice_sdk/vxs_narrative.c"
    "$CPP/targets/voice_sdk/vxs_text.c"
    "$CPP/targets/voice_sdk/vxs_governor.c"
    "$CPP/targets/voice_sdk/vxs_codec.c"
    "$CPP/targets/voice_sdk/vxs_fx.c"
    "$CPP/targets/voice_sdk/vxs_stft.c"
    "$CPP/targets/voice_sdk/vxs_gate.c"
    "$CPP/targets/voice_sdk/vxs_budget.c"
    "$CPP/targets/voice_sdk/vxs_stream.c"
    "$CPP/targets/voice_sdk/vxs_archetype.c"
    "$CPP/targets/voice_sdk/vxs_deadband.c"
    "$CPP/targets/voice_sdk/vxs_minimalloc.c"
    "$CPP/targets/voice_sdk/vxs_hdc_two_stage.c"
    "$CPP/core/smt.c"
    "$CPP/core/vericode.c"
    "$CPP/core/vericode_cert.c"
    "$CPP/ai_train/hdc.c"
    "$CPP/security/sha3.c"
    "$CPP/security/pq_sig.c"
)

"$CC" -std=c11 -O3 -march=native -fPIC -shared -I"$CPP" \
    "${SOURCES[@]}" -lm -o "$OUT"
printf 'built %s\n' "$OUT"

if [ "${1:-}" = "--check" ]; then
    VINEXT_SDK_LIB="$OUT" python3 "$ROOT/scripts/native_sdk.py" --self-test
fi
