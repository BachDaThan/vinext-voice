#!/usr/bin/env bash
# Host-compile + run the vendored ViNext voice SDK (v11.0) without the Android NDK.
# Real verification available in any Linux sandbox: builds the exact C sources
# the `-PwithNativeCore` flavor ships, syntax-checks vinext_jni.c against the
# JNI stub, then runs the kernel harness (single gate, normalize/router/governor/
# FX/STFT, budget tiers, VeriCode certificates).
#
# The same source list is what android/app/src/main/cpp/CMakeLists.txt builds,
# so a green run here means the NDK build only has to agree about the ABI.
set -euo pipefail
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
CPP="$ROOT/android/app/src/main/cpp"
WORK=${WORK:-$(mktemp -d)}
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
    # v11.0 kernels synced from BachDaThan/ViNext@main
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
# -O2 keeps the host build close to the NDK release flags; -I"$CPP" is what
# makes the upstream `security/security.h` include path resolve.
"$CC" -std=c11 -O2 -Wall -Wextra -Werror -fPIC -shared -I"$CPP" \
    "${SDK_SOURCES[@]}" -lm -o "$WORK/libvinext_voice_sdk.so"
printf 'built %s\n' "$WORK/libvinext_voice_sdk.so"
# JNI bridge syntax check (stub header mirrors the real jni.h signatures).
"$CC" -std=c11 -O2 -Wall -Wextra -Werror -I"$CPP" -I"$CPP/tests" \
    -c "$CPP/vinext_jni.c" -o "$WORK/vinext_jni.o"
printf 'jni bridge compiles against stub ABI (vxs_gate_enter wired)\n'
"$CC" -std=c11 -O2 -Wall -Wextra -Werror -I"$CPP" \
    "$CPP/tests/host_test.c" -L"$WORK" -lvinext_voice_sdk -lm -o "$WORK/host_test"
LD_LIBRARY_PATH="$WORK" "$WORK/host_test"
