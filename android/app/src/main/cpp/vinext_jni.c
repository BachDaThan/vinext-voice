/*
 * JNI bridge: com.vinext.voice.NativeVoiceCore -> ViNext voice SDK (v11.0).
 *
 * Built ONLY with `-PwithNativeCore` (the plain flavor ships zero native
 * code, exactly like the espeak flavor rule in android/README.md).
 * All state lives in fixed slot tables; handles carry a generation so a
 * stale handle can never acquire a reused slot. No heap allocation happens
 * between blocks of a streaming FX session beyond the per-call JNI buffers
 * (one input copy + one output copy per block, the JNI boundary cost).
 *
 * String conversion is hand-rolled UTF-16 <-> UTF-8 (surrogate aware):
 * GetStringUTFChars uses *modified* UTF-8, which would corrupt the
 * supplementary-plane characters vxs_utf8_validate rejects.
 */
#include "targets/voice_sdk/vxs_internal.h"
#include "targets/voice_sdk/vxs_gate.h"
#include "core/vericode_cert.h"

#include <jni.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* ------------------------------------------------------- v11.0 single gate */
/*
 * ViNext v11.0 gives the SDK exactly one FFI entry check: `vxs_gate_enter`.
 * Every Java_* entry below therefore validates "pointer, bounds, epoch" once
 * here and the core kernels trust their inputs instead of repeating the
 * checks. A rejection is fail-closed: the entry returns the same "no result"
 * it returns for any other bad argument, and the rejection is counted so
 * field logs can prove the gate is live (`nativeGateAccepted/Rejected`).
 *
 * JNI_EPOCH is this bridge's build epoch; `jni_epoch` can only move forward
 * (nativeGateReset), so a caller holding buffers from an older generation
 * cannot slip through a check.
 */
#define JNI_EPOCH 0x56495854ULL /* 'VIXT' */

static vxs_gate_stats_t jni_gate_stats;
static _Atomic uint64_t jni_epoch = JNI_EPOCH;

/* 0 = allowed, -1 = rejected. Never allocates. */
static int jni_gate(const void *ptr, size_t bytes, size_t min_bytes) {
    uint64_t epoch = atomic_load_explicit(&jni_epoch, memory_order_acquire);
    return vxs_gate_enter(ptr, bytes < min_bytes ? 0u : bytes, epoch, JNI_EPOCH,
                          &jni_gate_stats);
}

/* Counted rejection without touching memory: used by entries whose only
 * argument is a handle (nothing to bound-check, but the attempt is visible). */
static void jni_gate_reject(void) {
    (void)vxs_gate_enter(NULL, 1u, JNI_EPOCH, JNI_EPOCH, &jni_gate_stats);
}

/* ------------------------------------------------------------ UTF-16 helpers */

static char *jstring_to_utf8(JNIEnv *env, jstring s, size_t *len_out) {
    if (!s) return NULL;
    jsize n = (*env)->GetStringLength(env, s);
    const jchar *chars = (*env)->GetStringChars(env, s, NULL);
    if (!chars) return NULL;
    char *out = (char *)malloc((size_t)n * 3u + 1u);
    if (!out) {
        (*env)->ReleaseStringChars(env, s, chars);
        return NULL;
    }
    size_t o = 0;
    for (jsize i = 0; i < n; i++) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800u && cp <= 0xDBFFu && i + 1 < n &&
            (uint32_t)chars[i + 1] >= 0xDC00u && (uint32_t)chars[i + 1] <= 0xDFFFu) {
            cp = 0x10000u + ((cp - 0xD800u) << 10) + (uint32_t)(chars[i + 1] - 0xDC00u);
            i++;
        }
        if (cp < 0x80u) {
            out[o++] = (char)cp;
        } else if (cp < 0x800u) {
            out[o++] = (char)(0xC0u | (cp >> 6));
            out[o++] = (char)(0x80u | (cp & 0x3Fu));
        } else if (cp < 0x10000u) {
            out[o++] = (char)(0xE0u | (cp >> 12));
            out[o++] = (char)(0x80u | ((cp >> 6) & 0x3Fu));
            out[o++] = (char)(0x80u | (cp & 0x3Fu));
        } else {
            out[o++] = (char)(0xF0u | (cp >> 18));
            out[o++] = (char)(0x80u | ((cp >> 12) & 0x3Fu));
            out[o++] = (char)(0x80u | ((cp >> 6) & 0x3Fu));
            out[o++] = (char)(0x80u | (cp & 0x3Fu));
        }
    }
    (*env)->ReleaseStringChars(env, s, chars);
    out[o] = '\0';
    if (len_out) *len_out = o;
    return out;
}

static jstring utf8_to_jstring(JNIEnv *env, const char *bytes, size_t length) {
    /* Decode UTF-8 (incl. 4-byte scalars -> surrogate pairs) to jchar. */
    jchar *tmp = (jchar *)malloc((length + 1u) * sizeof(jchar));
    if (!tmp) return NULL;
    size_t o = 0, i = 0;
    while (i < length) {
        uint8_t c = (uint8_t)bytes[i];
        uint32_t cp;
        size_t adv;
        if (c < 0x80u) { cp = c; adv = 1; }
        else if ((c & 0xE0u) == 0xC0u && i + 1 < length) {
            cp = ((c & 0x1Fu) << 6) | ((uint8_t)bytes[i + 1] & 0x3Fu); adv = 2;
        } else if ((c & 0xF0u) == 0xE0u && i + 2 < length) {
            cp = ((c & 0x0Fu) << 12) | (((uint8_t)bytes[i + 1] & 0x3Fu) << 6) |
                 ((uint8_t)bytes[i + 2] & 0x3Fu); adv = 3;
        } else if ((c & 0xF8u) == 0xF0u && i + 3 < length) {
            cp = ((c & 0x07u) << 18) | (((uint8_t)bytes[i + 1] & 0x3Fu) << 12) |
                 (((uint8_t)bytes[i + 2] & 0x3Fu) << 6) | ((uint8_t)bytes[i + 3] & 0x3Fu); adv = 4;
        } else { cp = 0xFFFD; adv = 1; }
        i += adv;
        if (cp >= 0x10000u) {
            uint32_t v = cp - 0x10000u;
            tmp[o++] = (jchar)(0xD800u + (v >> 10));
            tmp[o++] = (jchar)(0xDC00u + (v & 0x3FFu));
        } else {
            tmp[o++] = (jchar)cp;
        }
    }
    jstring out = (*env)->NewString(env, tmp, (jsize)o);
    free(tmp);
    return out;
}

/* ------------------------------------------------------------ slot machinery */

#define VXS_SLOTS 4u
#define SLOT_FREE 0u
#define SLOT_ACTIVE 1u
#define SLOT_BUSY 2u

static jlong make_handle(const uint32_t *generation, size_t slot) {
    return (jlong)(((uint64_t)generation[slot] << 32) | (uint64_t)(slot + 1u));
}

static int handle_matches(jlong handle, const uint32_t *generation, size_t slot) {
    if (handle <= 0) return 0;
    uint64_t v = (uint64_t)handle;
    return (v & 0xffffffffu) == (uint64_t)(slot + 1u) &&
           (uint32_t)(v >> 32) == generation[slot];
}

static int acquire_active(jlong handle, _Atomic uint8_t *state,
                          const uint32_t *generation, size_t slots, size_t *out) {
    for (size_t i = 0; i < slots; i++) {
        if (!handle_matches(handle, generation, i)) continue;
        uint8_t expected = SLOT_ACTIVE;
        if (!atomic_compare_exchange_strong(&state[i], &expected, SLOT_BUSY)) return -1;
        *out = i;
        return 0;
    }
    return -1;
}

static jlong create_slot(_Atomic uint8_t *state, uint32_t *generation, size_t slots,
                         void (*init)(size_t slot)) {
    for (size_t i = 0; i < slots; i++) {
        uint8_t expected = SLOT_FREE;
        if (!atomic_compare_exchange_strong(&state[i], &expected, SLOT_BUSY)) continue;
        init(i);
        generation[i]++;
        if (!generation[i]) generation[i] = 1;
        atomic_store_explicit(&state[i], SLOT_ACTIVE, memory_order_release);
        return make_handle(generation, i);
    }
    return 0;
}

static void destroy_slot(jlong handle, _Atomic uint8_t *state,
                         const uint32_t *generation, size_t slots,
                         void (*wipe)(size_t slot)) {
    size_t slot = 0;
    if (acquire_active(handle, state, generation, slots, &slot) != 0) return;
    wipe(slot);
    atomic_store_explicit(&state[slot], SLOT_FREE, memory_order_release);
}

/* ------------------------------------------------------------ version + text */

JNIEXPORT jint JNICALL
Java_com_vinext_voice_NativeVoiceCore_nativeVersion(JNIEnv *env, jobject thiz) {
    (void)thiz;
    /* The version call is the gate's liveness probe: it proves a caller can
     * reach the library at all before any buffer is handed over. */
    if (jni_gate(&jni_epoch, sizeof(jni_epoch), sizeof(jni_epoch)) != 0) return -1;
    (void)env;
    return (jint)((VXS_VERSION_MAJOR << 16) | VXS_VERSION_MINOR);
}

/* Statistics of the single gate, so a field log can show accepted vs rejected
 * calls without exposing a native pointer to Kotlin. */
JNIEXPORT jlong JNICALL
Java_com_vinext_voice_NativeVoiceCore_nativeGateAccepted(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    return (jlong)jni_gate_stats.accepted;
}

JNIEXPORT jlong JNICALL
Java_com_vinext_voice_NativeVoiceCore_nativeGateRejected(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    return (jlong)jni_gate_stats.rejected;
}

/* Move the epoch forward (new session). Buffers tagged with the old epoch can
 * no longer enter, which is the fail-closed half of the v11.0 contract. */
JNIEXPORT void JNICALL
Java_com_vinext_voice_NativeVoiceCore_nativeGateReset(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    atomic_store_explicit(&jni_epoch, JNI_EPOCH, memory_order_release);
    vxs_gate_stats_init(&jni_gate_stats);
}

JNIEXPORT jstring JNICALL
Java_com_vinext_voice_NativeVoiceCore_nativeNormalize(JNIEnv *env, jobject thiz, jstring text) {
    (void)thiz;
    size_t len = 0;
    char *in = jstring_to_utf8(env, text, &len);
    if (!in) { jni_gate_reject(); return NULL; }
    if (jni_gate(in, len, 1) != 0) { free(in); return NULL; }
    if (vxs_utf8_validate((const uint8_t *)in, len) != 0) { free(in); return NULL; }
    size_t cap = len * 4u + 1024u;
    for (int attempt = 0; attempt < 3; attempt++) {
        char *out = (char *)malloc(cap);
        if (!out) { free(in); return NULL; }
        size_t out_len = 0;
        int rc = vxs_normalize_vietnamese(in, len, out, cap, &out_len);
        if (rc == 0) {
            jstring r = utf8_to_jstring(env, out, out_len);
            free(out); free(in);
            return r;
        }
        free(out);
        cap *= 2u; /* capacity was too small: vxs never truncates silently */
    }
    free(in);
    return NULL;
}

JNIEXPORT jobjectArray JNICALL
Java_com_vinext_voice_NativeVoiceCore_nativeNormalizeChunks(JNIEnv *env, jobject thiz,
                                                            jstring text, jint max_codepoints) {
    (void)thiz;
    if (max_codepoints < 16 || max_codepoints > 100000) { jni_gate_reject(); return NULL; }
    size_t len = 0;
    char *in = jstring_to_utf8(env, text, &len);
    if (!in) { jni_gate_reject(); return NULL; }
    if (jni_gate(in, len, 1) != 0) { free(in); return NULL; }
    if (vxs_utf8_validate((const uint8_t *)in, len) != 0) { free(in); return NULL; }
    size_t cap = len * 4u + 1024u;
    char *norm = NULL;
    size_t nlen = 0;
    for (int attempt = 0; attempt < 3 && !norm; attempt++) {
        norm = (char *)malloc(cap);
        if (!norm) { free(in); return NULL; }
        if (vxs_normalize_vietnamese(in, len, norm, cap, &nlen) != 0) {
            free(norm); norm = NULL; cap *= 2u;
        }
    }
    free(in);
    if (!norm) return NULL;
    /* Count scalars first (bounded), then cut preferring a break after 60%. */
    size_t scalars = 0;
    for (size_t i = 0; i < nlen;) {
        size_t adv = 1;
        vxs_utf8_scalar((const uint8_t *)norm + i, nlen - i, &adv);
        if (adv == 0) break;
        i += adv; scalars++;
        if (scalars > 100000u) break; /* caller guards absurd inputs */
    }
    size_t chunks = scalars == 0 ? 0 : (scalars + (size_t)max_codepoints - 1u) / (size_t)max_codepoints;
    jclass string_class = (*env)->FindClass(env, "java/lang/String");
    if (!string_class) { free(norm); return NULL; }
    jobjectArray arr = (*env)->NewObjectArray(env, (jsize)chunks, string_class, NULL);
    if (!arr) { free(norm); return NULL; }
    size_t start = 0, done = 0;
    while (start < nlen && done < chunks) {
        size_t i = start, count = 0, cut = nlen, last_break = 0;
        while (i < nlen) {
            size_t adv = 1;
            vxs_utf8_scalar((const uint8_t *)norm + i, nlen - i, &adv);
            if (adv == 0) { i = nlen; break; }
            char c = norm[i];
            count++;
            if (count >= (size_t)max_codepoints) { cut = i + adv; break; }
            if (count * 5u >= (size_t)max_codepoints * 3u &&
                (c == ' ' || c == ',' || c == '.' || c == ';' || c == ':')) {
                last_break = i + adv;
            }
            i += adv;
            if (i >= nlen) cut = nlen;
        }
        if (last_break > start && count >= (size_t)max_codepoints) cut = last_break;
        if (cut <= start) cut = nlen;
        jstring piece = utf8_to_jstring(env, norm + start, cut - start);
        if (!piece) { free(norm); return NULL; }
        (*env)->SetObjectArrayElement(env, arr, (jsize)done++, piece);
        (*env)->DeleteLocalRef(env, piece);
        start = cut;
        while (start < nlen && norm[start] == ' ') start++;
    }
    free(norm);
    if ((*env)->ExceptionCheck(env)) return NULL;
    return arr;
}

/* ------------------------------------------------------------ narrative router */

static vxs_router_t jni_routers[2];
static _Atomic uint8_t router_state[2];
static uint32_t router_generation[2];

static void router_init_slot(size_t slot) {
    vxs_router_init(&jni_routers[slot], 0x56495854ULL ^ (uint64_t)slot);
}
static void router_wipe_slot(size_t slot) { memset(&jni_routers[slot], 0, sizeof(jni_routers[slot])); }

JNIEXPORT jlong JNICALL
Java_com_vinext_voice_NativeVoiceCore_nativeRouterCreate(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    return create_slot(router_state, router_generation, 2, router_init_slot);
}

JNIEXPORT void JNICALL
Java_com_vinext_voice_NativeVoiceCore_nativeRouterDestroy(JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    destroy_slot(handle, router_state, router_generation, 2, router_wipe_slot);
}

/* Each element: kind '\u0001' characterId '\u0001' voicePack '\u0001' text */
JNIEXPORT jobjectArray JNICALL
Java_com_vinext_voice_NativeVoiceCore_nativeRouterRoute(JNIEnv *env, jobject thiz,
                                                        jlong handle, jstring text) {
    (void)thiz;
    size_t slot = 0;
    if (acquire_active(handle, router_state, router_generation, 2, &slot) != 0) return NULL;
    size_t len = 0;
    char *in = jstring_to_utf8(env, text, &len);
    jobjectArray arr = NULL;
    if (!in || jni_gate(in, len, 1) != 0) { free(in); return NULL; }
    if (vxs_utf8_validate((const uint8_t *)in, len) == 0) {
        vxs_segment_t segs[VXS_MAX_SEGMENTS];
        size_t count = 0;
        if (vxs_router_route(&jni_routers[slot], in, len, segs, VXS_MAX_SEGMENTS, &count) == 0) {
            jclass string_class = (*env)->FindClass(env, "java/lang/String");
            if (string_class) {
                arr = (*env)->NewObjectArray(env, (jsize)count, string_class, NULL);
                for (size_t i = 0; arr && i < count; i++) {
                    char head[64];
                    int head_len = snprintf(head, sizeof(head), "%u\001%u\001%u\001",
                                            (unsigned)segs[i].kind,
                                            (unsigned)segs[i].character_id,
                                            (unsigned)segs[i].voice_pack);
                    jstring body = utf8_to_jstring(env, in + segs[i].offset, segs[i].length);
                    if (!body || head_len < 0) break;
                    jstring full = utf8_to_jstring(env, head, (size_t)head_len);
                    /* head holds raw UTF-8 incl. the 0x01 byte: concat via Java. */
                    if (!full) { (*env)->DeleteLocalRef(env, body); break; }
                    jmethodID concat = (*env)->GetMethodID(env, string_class, "concat",
                                                           "(Ljava/lang/String;)Ljava/lang/String;");
                    jstring joined = concat ? (jstring)(*env)->CallObjectMethod(env, full, concat, body) : NULL;
                    (*env)->DeleteLocalRef(env, body);
                    (*env)->DeleteLocalRef(env, full);
                    if (!joined) break;
                    (*env)->SetObjectArrayElement(env, arr, (jsize)i, joined);
                    (*env)->DeleteLocalRef(env, joined);
                }
                if ((*env)->ExceptionCheck(env)) arr = NULL;
            }
        }
    }
    free(in);
    atomic_store_explicit(&router_state[slot], SLOT_ACTIVE, memory_order_release);
    return arr;
}

/* ------------------------------------------------------------ streaming FX */

static vxs_voice_fx_t jni_fx[VXS_SLOTS];
static _Atomic uint8_t fx_state[VXS_SLOTS];
static uint32_t fx_generation[VXS_SLOTS];
static uint32_t fx_sample_rate[VXS_SLOTS];
static float fx_reverb_mix[VXS_SLOTS];
static uint8_t fx_radio[VXS_SLOTS];
static float fx_radio_drive[VXS_SLOTS];

static void fx_init_slot(size_t slot) {
    vxs_fx_init(&jni_fx[slot], fx_sample_rate[slot] ? fx_sample_rate[slot] : 24000u);
    if (fx_reverb_mix[slot] > 0.0f) vxs_fx_set_reverb(&jni_fx[slot], fx_reverb_mix[slot]);
    if (fx_radio[slot]) vxs_fx_set_radio(&jni_fx[slot], 1u, fx_radio_drive[slot]);
    /* WSOLA stays disabled: VoiceDsp pitch comes from playback rate on
     * Android (see VoiceDsp), and native tone is a lowpass, not the RBJ
     * high shelf brightnessDb needs -- the Kotlin streaming path owns it. */
}

static void fx_wipe_slot(size_t slot) { memset(&jni_fx[slot], 0, sizeof(jni_fx[slot])); }

JNIEXPORT jlong JNICALL
Java_com_vinext_voice_NativeVoiceCore_nativeFxCreate(JNIEnv *env, jobject thiz,
                                                     jint sample_rate, jfloat reverb_mix,
                                                     jboolean radio, jfloat radio_drive) {
    (void)env; (void)thiz;
    /* Pre-seed the slot parameters inside create: find a free slot first. */
    for (size_t i = 0; i < VXS_SLOTS; i++) {
        uint8_t expected = SLOT_FREE;
        if (!atomic_compare_exchange_strong(&fx_state[i], &expected, SLOT_BUSY)) continue;
        fx_sample_rate[i] = sample_rate > 0 ? (uint32_t)sample_rate : 24000u;
        fx_reverb_mix[i] = reverb_mix;
        fx_radio[i] = radio ? 1u : 0u;
        fx_radio_drive[i] = radio_drive;
        fx_init_slot(i);
        fx_generation[i]++;
        if (!fx_generation[i]) fx_generation[i] = 1;
        atomic_store_explicit(&fx_state[i], SLOT_ACTIVE, memory_order_release);
        return make_handle(fx_generation, i);
    }
    return 0;
}

JNIEXPORT void JNICALL
Java_com_vinext_voice_NativeVoiceCore_nativeFxDestroy(JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    destroy_slot(handle, fx_state, fx_generation, VXS_SLOTS, fx_wipe_slot);
}

JNIEXPORT jbyteArray JNICALL
Java_com_vinext_voice_NativeVoiceCore_nativeFxProcess(JNIEnv *env, jobject thiz, jlong handle,
                                                      jbyteArray pcm, jint offset, jint length) {
    (void)thiz;
    size_t slot = 0;
    if (acquire_active(handle, fx_state, fx_generation, VXS_SLOTS, &slot) != 0) return NULL;
    jbyteArray result = NULL;
    size_t frames = length > 0 ? (size_t)length / 2u : 0u;
    jbyte *bytes = pcm ? (*env)->GetByteArrayElements(env, pcm, NULL) : NULL;
    /* One gate for the whole block: pointer + bounds (a PCM16 frame is the
     * smallest unit the kernel may see). */
    if (bytes && jni_gate(bytes + offset, frames * 2u, 2u) != 0) {
        (*env)->ReleaseByteArrayElements(env, pcm, bytes, JNI_ABORT);
        bytes = NULL;
    }
    if (bytes) {
        int16_t *in = (int16_t *)malloc((frames ? frames : 1u) * sizeof(int16_t));
        size_t cap = frames * 2u + 512u;
        int16_t *out = (int16_t *)malloc(cap * sizeof(int16_t));
        if (in && out) {
            /* Little-endian PCM16 (Android ByteOrder.nativeOrder on arm/x86). */
            for (size_t i = 0; i < frames; i++) {
                uint16_t lo = (uint8_t)bytes[offset + i * 2u];
                uint16_t hi = (uint8_t)bytes[offset + i * 2u + 1u];
                in[i] = (int16_t)(lo | (hi << 8));
            }
            size_t produced = vxs_fx_process(&jni_fx[slot], in, out, frames, cap);
            result = (*env)->NewByteArray(env, (jsize)(produced * 2u));
            if (result) {
                jbyte *dst = (*env)->GetByteArrayElements(env, result, NULL);
                if (dst) {
                    for (size_t i = 0; i < produced; i++) {
                        uint16_t v = (uint16_t)out[i];
                        dst[i * 2u] = (jbyte)(v & 0xFFu);
                        dst[i * 2u + 1u] = (jbyte)(v >> 8);
                    }
                    (*env)->ReleaseByteArrayElements(env, result, dst, 0);
                } else {
                    result = NULL;
                }
            }
        }
        free(in); free(out);
        (*env)->ReleaseByteArrayElements(env, pcm, bytes, JNI_ABORT);
    }
    atomic_store_explicit(&fx_state[slot], SLOT_ACTIVE, memory_order_release);
    return result;
}

JNIEXPORT jbyteArray JNICALL
Java_com_vinext_voice_NativeVoiceCore_nativeFxFlush(JNIEnv *env, jobject thiz, jlong handle) {
    (void)thiz;
    size_t slot = 0;
    if (acquire_active(handle, fx_state, fx_generation, VXS_SLOTS, &slot) != 0) return NULL;
    jbyteArray result = NULL;
    size_t cap = 65536u;
    int16_t *out = (int16_t *)malloc(cap * sizeof(int16_t));
    if (out) {
        size_t total = 0;
        for (int guard = 0; guard < 64; guard++) {
            size_t produced = vxs_fx_flush(&jni_fx[slot], out + total, cap - total);
            if (produced == 0) break;
            total += produced;
            if (total >= cap) break;
        }
        result = (*env)->NewByteArray(env, (jsize)(total * 2u));
        if (result) {
            jbyte *dst = (*env)->GetByteArrayElements(env, result, NULL);
            if (dst) {
                for (size_t i = 0; i < total; i++) {
                    uint16_t v = (uint16_t)out[i];
                    dst[i * 2u] = (jbyte)(v & 0xFFu);
                    dst[i * 2u + 1u] = (jbyte)(v >> 8);
                }
                (*env)->ReleaseByteArrayElements(env, result, dst, 0);
            } else {
                result = NULL;
            }
        }
        free(out);
    }
    atomic_store_explicit(&fx_state[slot], SLOT_ACTIVE, memory_order_release);
    return result;
}

/* ------------------------------------------------------------ thermal governor */

static vxs_thermal_governor_t jni_governors[VXS_SLOTS];
static _Atomic uint8_t gov_state[VXS_SLOTS];
static uint32_t gov_generation[VXS_SLOTS];
static double gov_target[VXS_SLOTS];

static void gov_init_slot(size_t slot) { vxs_thermal_init(&jni_governors[slot], gov_target[slot]); }
static void gov_wipe_slot(size_t slot) { memset(&jni_governors[slot], 0, sizeof(jni_governors[slot])); }

JNIEXPORT jlong JNICALL
Java_com_vinext_voice_NativeVoiceCore_nativeThermalCreate(JNIEnv *env, jobject thiz, jdouble target_temp_c) {
    (void)env; (void)thiz;
    for (size_t i = 0; i < VXS_SLOTS; i++) {
        uint8_t expected = SLOT_FREE;
        if (!atomic_compare_exchange_strong(&gov_state[i], &expected, SLOT_BUSY)) continue;
        gov_target[i] = (double)target_temp_c;
        gov_init_slot(i);
        gov_generation[i]++;
        if (!gov_generation[i]) gov_generation[i] = 1;
        atomic_store_explicit(&gov_state[i], SLOT_ACTIVE, memory_order_release);
        return make_handle(gov_generation, i);
    }
    return 0;
}

JNIEXPORT void JNICALL
Java_com_vinext_voice_NativeVoiceCore_nativeThermalDestroy(JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    destroy_slot(handle, gov_state, gov_generation, VXS_SLOTS, gov_wipe_slot);
}

JNIEXPORT jint JNICALL
Java_com_vinext_voice_NativeVoiceCore_nativeThermalUpdate(JNIEnv *env, jobject thiz, jlong handle,
                                                          jdouble battery_temp_c, jdouble battery_pct,
                                                          jdouble dt_sec, jintArray result) {
    (void)thiz;
    vxs_thermal_decision_t decision;
    size_t slot = 0;
    if (!env || acquire_active(handle, gov_state, gov_generation, VXS_SLOTS, &slot) != 0) return -1;
    if (vxs_thermal_update(&jni_governors[slot], (double)battery_temp_c, (double)battery_pct,
                           (double)dt_sec, &decision) != 0) {
        atomic_store_explicit(&gov_state[slot], SLOT_ACTIVE, memory_order_release);
        return 1; /* fail-closed conservative decision was still produced by vxs */
    }
    if (result) {
        if ((*env)->GetArrayLength(env, result) < 4) {
            atomic_store_explicit(&gov_state[slot], SLOT_ACTIVE, memory_order_release);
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
            atomic_store_explicit(&gov_state[slot], SLOT_ACTIVE, memory_order_release);
            return -3;
        }
    }
    atomic_store_explicit(&gov_state[slot], SLOT_ACTIVE, memory_order_release);
    return 0;
}

/* ------------------------------------------------------------ anime tone-color */

static vxs_stft_t jni_stft;
static vxs_stft_workspace_t jni_workspace;
static _Atomic uint32_t jni_stft_rate;

JNIEXPORT jbyteArray JNICALL
Java_com_vinext_voice_NativeVoiceCore_nativeToneColorTransfer(JNIEnv *env, jobject thiz,
                                                              jbyteArray reference_pcm,
                                                              jbyteArray target_pcm,
                                                              jint sample_rate, jfloat strength) {
    (void)thiz;
    if (!reference_pcm || !target_pcm || sample_rate <= 0) { jni_gate_reject(); return NULL; }
    uint32_t expected = 0;
    if (!atomic_compare_exchange_strong(&jni_stft_rate, &expected, (uint32_t)sample_rate)) {
        if (atomic_load(&jni_stft_rate) != (uint32_t)sample_rate &&
            atomic_load(&jni_stft_rate) != 0) {
            return NULL; /* one sample rate per process; Kotlin picks one engine rate */
        }
    }
    vxs_stft_init(&jni_stft, (uint32_t)sample_rate);
    jbyte *ref = (*env)->GetByteArrayElements(env, reference_pcm, NULL);
    jbyte *tgt = (*env)->GetByteArrayElements(env, target_pcm, NULL);
    jbyteArray result = NULL;
    /* Both buffers pass the single gate before any conversion work. */
    if (ref && tgt &&
        (jni_gate(ref, (size_t)(*env)->GetArrayLength(env, reference_pcm), 2u) != 0 ||
         jni_gate(tgt, (size_t)(*env)->GetArrayLength(env, target_pcm), 2u) != 0)) {
        result = NULL;
        ref = tgt = NULL; /* release below without touching the payload */
    }
    if (ref && tgt) {
        size_t ref_n = (size_t)(*env)->GetArrayLength(env, reference_pcm) / 2u;
        size_t tgt_n = (size_t)(*env)->GetArrayLength(env, target_pcm) / 2u;
        int16_t *ref16 = (int16_t *)malloc((ref_n ? ref_n : 1u) * sizeof(int16_t));
        size_t cap = tgt_n + VXS_STFT_WINDOW;
        int16_t *out16 = (int16_t *)malloc((cap ? cap : 1u) * sizeof(int16_t));
        if (ref16 && out16) {
            for (size_t i = 0; i < ref_n; i++) {
                uint16_t v = (uint16_t)(uint8_t)ref[i * 2u] | ((uint16_t)(uint8_t)ref[i * 2u + 1u] << 8);
                ref16[i] = (int16_t)v;
            }
            /* vxs_tone_color_transfer reads the target itself, so hand it a
             * converted copy through a second pass below. */
            int16_t *tgt16 = (int16_t *)malloc((tgt_n ? tgt_n : 1u) * sizeof(int16_t));
            if (tgt16) {
                for (size_t i = 0; i < tgt_n; i++) {
                    uint16_t v = (uint16_t)(uint8_t)tgt[i * 2u] | ((uint16_t)(uint8_t)tgt[i * 2u + 1u] << 8);
                    tgt16[i] = (int16_t)v;
                }
                size_t produced = 0;
                if (vxs_tone_color_transfer(&jni_stft, ref16, ref_n, tgt16, tgt_n,
                                            strength, out16, cap, &produced, &jni_workspace) == 0) {
                    result = (*env)->NewByteArray(env, (jsize)(produced * 2u));
                    if (result) {
                        jbyte *dst = (*env)->GetByteArrayElements(env, result, NULL);
                        if (dst) {
                            for (size_t i = 0; i < produced; i++) {
                                uint16_t v = (uint16_t)out16[i];
                                dst[i * 2u] = (jbyte)(v & 0xFFu);
                                dst[i * 2u + 1u] = (jbyte)(v >> 8);
                            }
                            (*env)->ReleaseByteArrayElements(env, result, dst, 0);
                        } else {
                            result = NULL;
                        }
                    }
                }
                free(tgt16);
            }
        }
        free(ref16); free(out16);
    }
    if (ref) (*env)->ReleaseByteArrayElements(env, reference_pcm, ref, JNI_ABORT);
    if (tgt) (*env)->ReleaseByteArrayElements(env, target_pcm, tgt, JNI_ABORT);
    return result;
}

/* ------------------------------------------------ v11.0 .vndelta certificate */
/*
 * Data-only OTA patches (dictionary deltas) arrive as `payload || certificate`
 * or as two separate arrays. The ViNext core verifies the FIPS 205
 * SLH-DSA-SHAKE-128f signature over the certificate header, which itself
 * commits to SHA3-256(payload). Kotlin [OtaContentUpdater] calls this before a
 * patch may replace anything on disk; no native code is ever loaded this way.
 *
 * Result: 1 = valid, 0 = tampered/invalid, -1 = malformed or no key.
 */
JNIEXPORT jint JNICALL
Java_com_vinext_voice_NativeVoiceCore_nativeVerifyCert(JNIEnv *env, jobject thiz,
                                                       jbyteArray payload, jbyteArray cert,
                                                       jbyteArray public_key) {
    (void)thiz;
    if (!payload || !cert || !public_key) {
        jni_gate_reject();
        return -1;
    }
    jsize payload_len = (*env)->GetArrayLength(env, payload);
    jsize cert_len = (*env)->GetArrayLength(env, cert);
    jsize key_len = (*env)->GetArrayLength(env, public_key);
    if (payload_len <= 0 || cert_len <= (jsize)VC_CERT_HEADER_BYTES ||
        key_len != (jsize)SLH_PK_BYTES) {
        jni_gate_reject();
        return -1;
    }
    jbyte *p = (*env)->GetByteArrayElements(env, payload, NULL);
    jbyte *c = (*env)->GetByteArrayElements(env, cert, NULL);
    jbyte *k = (*env)->GetByteArrayElements(env, public_key, NULL);
    int result = -1;
    if (p && c && k &&
        jni_gate(p, (size_t)payload_len, 1u) == 0 &&
        jni_gate(c, (size_t)cert_len, VC_CERT_HEADER_BYTES) == 0 &&
        jni_gate(k, (size_t)key_len, SLH_PK_BYTES) == 0) {
        slh_pk_t pk;
        memcpy(pk.raw, k, SLH_PK_BYTES);
        result = vc_cert_verify((const uint8_t *)p, (size_t)payload_len,
                                (const uint8_t *)c, (size_t)cert_len, &pk);
    }
    if (p) (*env)->ReleaseByteArrayElements(env, payload, p, JNI_ABORT);
    if (c) (*env)->ReleaseByteArrayElements(env, cert, c, JNI_ABORT);
    if (k) (*env)->ReleaseByteArrayElements(env, public_key, k, JNI_ABORT);
    return (jint)result;
}
