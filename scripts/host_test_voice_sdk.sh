#!/usr/bin/env bash
# Host-compile + run the vendored ViNext voice SDK without the Android NDK.
# Real verification available in any Linux sandbox: builds the exact C sources
# the `-PwithNativeCore` flavor ships, syntax-checks vinext_jni.c against the
# JNI stub, then runs the kernel harness (normalize/router/governor/FX/STFT).
set -euo pipefail
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
CPP="$ROOT/android/app/src/main/cpp"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
CC=${CC:-cc}
SDK_SOURCES=(
    "$CPP/targets/voice_sdk/vxs_common.c"
    "$CPP/targets/voice_sdk/vxs_narrative.c"
    "$CPP/targets/voice_sdk/vxs_text.c"
    "$CPP/targets/voice_sdk/vxs_governor.c"
    "$CPP/targets/voice_sdk/vxs_codec.c"
    "$CPP/targets/voice_sdk/vxs_fx.c"
    "$CPP/targets/voice_sdk/vxs_stft.c"
    "$CPP/ai_train/hdc.c"
    "$CPP/security/sha3.c"
    "$CPP/security/pq_sig.c"
)
"$CC" -std=c11 -O2 -Wall -Wextra -Werror -fPIC -shared "${SDK_SOURCES[@]}" -lm \
    -o "$WORK/libvinext_voice_sdk.so"
printf 'built %s\n' "$WORK/libvinext_voice_sdk.so"
# JNI bridge syntax check (stub header mirrors the real jni.h signatures).
"$CC" -std=c11 -O2 -Wall -Wextra -Werror -I"$CPP/tests" -c "$CPP/vinext_jni.c" -o "$WORK/vinext_jni.o"
printf 'jni bridge compiles against stub ABI\n'
"$CC" -std=c11 -O2 -Wall -Wextra -Werror \
    "$CPP/tests/host_test.c" -L"$WORK" -lvinext_voice_sdk -lm -o "$WORK/host_test"
LD_LIBRARY_PATH="$WORK" "$WORK/host_test"
