#include "vxs_internal.h"

#ifdef VXS_JNI
#include <jni.h>
#include <stdatomic.h>

#include "vxs_gate.h"

/* Four allocation-free JNI sessions.  A handle contains a slot and a generation;
 * a stale handle cannot acquire a slot that has since been reused.  State
 * transitions also serialize update/destroy without exposing a native pointer. */
#define VXS_JNI_GOVERNOR_SLOTS 4u
#define VXS_JNI_FREE 0u
#define VXS_JNI_ACTIVE 1u
#define VXS_JNI_BUSY 2u

static vxs_thermal_governor_t jni_governors[VXS_JNI_GOVERNOR_SLOTS];
static _Atomic uint8_t jni_state[VXS_JNI_GOVERNOR_SLOTS];
static uint32_t jni_generation[VXS_JNI_GOVERNOR_SLOTS];
static vxs_gate_stats_t jni_gate_stats;

/* v11.0: every extern "C" entry funnels through the single pointer/bounds gate
 * before touching shared state; a rejection is fail-closed (no partial state). */
static int jni_gate(const void *p, size_t bytes, size_t min) {
    return vxs_gate_enter(p, bytes, min, VXS_JNI_GOVERNOR_SLOTS, &jni_gate_stats);
}

static jlong make_handle(size_t slot) {
    uint64_t generation = jni_generation[slot];
    return (jlong)((generation << 32) | (uint64_t)(slot + 1u));
}

static int handle_matches(jlong handle, size_t slot) {
    if (handle <= 0) return 0;
    uint64_t value = (uint64_t)handle;
    if ((value & 0xffffffffu) != (uint64_t)(slot + 1u)) return 0;
    return (uint32_t)(value >> 32) == jni_generation[slot];
}

static int acquire_active(jlong handle, size_t *slot_out) {
    for (size_t i = 0; i < VXS_JNI_GOVERNOR_SLOTS; i++) {
        uint8_t expected = VXS_JNI_ACTIVE;
        if (!handle_matches(handle, i)) continue;
        if (atomic_compare_exchange_strong(&jni_state[i], &expected, VXS_JNI_BUSY)) {
            *slot_out = i;
            return 0;
        }
        return -1;
    }
    return -1;
}

JNIEXPORT jlong JNICALL Java_ai_vinext_ViNextBridge_nativeVoiceThermalCreate(
    JNIEnv *env, jclass cls, jdouble target_temp_c) {
    (void)cls;
    /* v11.0 single gate: reject a null JNIEnv before any shared state is touched. */
    if (jni_gate(env, sizeof(*env), 1) != 0) return 0;
    for (size_t i = 0; i < VXS_JNI_GOVERNOR_SLOTS; i++) {
        uint8_t expected = VXS_JNI_FREE;
        if (!atomic_compare_exchange_strong(&jni_state[i], &expected, VXS_JNI_BUSY)) continue;
        vxs_thermal_init(&jni_governors[i], target_temp_c);
        jni_generation[i]++;
        if (!jni_generation[i]) jni_generation[i] = 1;
        atomic_store_explicit(&jni_state[i], VXS_JNI_ACTIVE, memory_order_release);
        return make_handle(i);
    }
    return 0;
}

JNIEXPORT void JNICALL Java_ai_vinext_ViNextBridge_nativeVoiceThermalDestroy(
    JNIEnv *env, jclass cls, jlong handle) {
    (void)cls;
    if (jni_gate(env, sizeof(*env), 1) != 0) return;
    size_t slot = 0;
    if (acquire_active(handle, &slot) != 0) return;
    memset(&jni_governors[slot], 0, sizeof(jni_governors[slot]));
    atomic_store_explicit(&jni_state[slot], VXS_JNI_FREE, memory_order_release);
}

JNIEXPORT jint JNICALL Java_ai_vinext_ViNextBridge_nativeVoiceThermalUpdate(
    JNIEnv *env, jclass cls, jlong handle, jdouble battery_temp_c,
    jdouble battery_pct, jdouble dt_sec, jintArray result) {
    vxs_thermal_decision_t decision;
    size_t slot = 0;
    (void)cls;
    /* v11.0 single gate: JNIEnv plus the result array (4 x jint bounds). */
    if (!env || jni_gate(env, sizeof(*env), 1) != 0) return -1;
    if (result && jni_gate(result, sizeof(jint) * 4, sizeof(jint) * 4) != 0)
        return -1;
    if (acquire_active(handle, &slot) != 0) return -1;
    if (vxs_thermal_update(&jni_governors[slot], battery_temp_c, battery_pct,
                           dt_sec, &decision) != 0) {
        atomic_store_explicit(&jni_state[slot], VXS_JNI_ACTIVE, memory_order_release);
        return -1;
    }
    if (result) {
        if ((*env)->GetArrayLength(env, (jarray)result) < 4) {
            atomic_store_explicit(&jni_state[slot], VXS_JNI_ACTIVE, memory_order_release);
            return -2;
        }
        jint values[4];
        uint32_t scale_bits;
        values[0] = (jint)decision.recommended_threads;
        values[1] = (jint)decision.cooldown_ms;
        values[2] = (jint)decision.throttled;
        memcpy(&scale_bits, &decision.frequency_scale, sizeof(scale_bits));
        values[3] = (jint)scale_bits;
        (*env)->SetIntArrayRegion(env, result, 0, 4, values);
        if ((*env)->ExceptionCheck(env)) {
            atomic_store_explicit(&jni_state[slot], VXS_JNI_ACTIVE, memory_order_release);
            return -3;
        }
    }
    atomic_store_explicit(&jni_state[slot], VXS_JNI_ACTIVE, memory_order_release);
    return 0;
}
#endif
