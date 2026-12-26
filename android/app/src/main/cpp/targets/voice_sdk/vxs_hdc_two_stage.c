#include "vxs_hdc_two_stage.h"

#include <limits.h>
#include <string.h>

/* NEON is usable on both Android ABIs (arm64-v8a, armeabi-v7a).  Note that
 * __ARM_NEON alone is not enough to gate 128-bit AArch64-only intrinsics
 * (vaddvq_u8), so the reduction below uses only intrinsics that exist on
 * both ARMv7 NEON and AArch64. */
#if (defined(__ARM_NEON) || defined(__ARM_NEON__)) && \
    (defined(__aarch64__) || defined(__arm__))
#include <arm_neon.h>
#define VXS_HDC_NEON 1
#else
#define VXS_HDC_NEON 0
#endif

#if VXS_HDC_NEON
/* Horizontal sum of 16 byte counters (each <= 8, total <= 128 so no u8 lane
 * can overflow: 8 -> 4 -> 2 -> 1 pairwise folds of <=16/<=32/<=64/<=128).
 * vpadd_u8 + vget_lane_u8 are defined for both ARMv7 and AArch64 NEON. */
static inline unsigned vxs_hdc_sum16_u8(uint8x16_t c) {
    uint8x8_t p = vpadd_u8(vget_low_u8(c), vget_high_u8(c));
    p = vpadd_u8(p, p);
    p = vpadd_u8(p, p);
    p = vpadd_u8(p, p);
    return (unsigned)vget_lane_u8(p, 0);
}
#endif

static int popcount8(const hdc_vec_t *a, const hdc_vec_t *b) {
    int d = 0;
#if VXS_HDC_NEON
    for (unsigned w = 0; w < VXS_HDC_STAGE1_WORDS; w += 2) {
        /* hdc_vec_t is only 8-byte aligned (uint64_t array), so a 128-bit
         * LDR q (vld1q_u8) is not architecturally legal on every access on
         * AArch64; two 64-bit loads + vcombine keep the same math with the
         * alignment the struct actually guarantees. */
        const uint8_t *pa = (const uint8_t *)&a->w[w];
        const uint8_t *pb = (const uint8_t *)&b->w[w];
        uint8x16_t va = vcombine_u8(vld1_u8(pa), vld1_u8(pa + 8));
        uint8x16_t vb = vcombine_u8(vld1_u8(pb), vld1_u8(pb + 8));
        uint8x16_t c = vcntq_u8(veorq_u8(va, vb));
        d += (int)vxs_hdc_sum16_u8(c);
    }
#else
    for (unsigned w = 0; w < VXS_HDC_STAGE1_WORDS; w++) {
        d += __builtin_popcountll(a->w[w] ^ b->w[w]);
    }
#endif
    return d;
}

static int popcount24(const hdc_vec_t *a, const hdc_vec_t *b) {
    int d = 0;
    for (unsigned w = VXS_HDC_STAGE1_WORDS; w < VXS_HDC_TOTAL_WORDS; w++) {
        d += __builtin_popcountll(a->w[w] ^ b->w[w]);
    }
    return d;
}

void vxs_hdc_rotate_seed(hdc_vec_t *out, uint64_t seed) {
    if (!out) return;
    hdc_vec_t base, rotated;
    hdc_random(&base, seed);
    int shift = (int)(seed % (uint64_t)(HDC_WORDS * 64));
    hdc_permute(&base, shift, &rotated);
    *out = rotated;
}

int vxs_hdc_two_stage_route(const hdc_vec_t *query, const hdc_vec_t *items,
                            int n, int threshold, uint64_t seed,
                            vxs_hdc_route_result_t *out) {
    if (!out) return -1;
    memset(out, 0, sizeof(*out));
    out->best = -1;
    out->seed = seed;
    if (!query || !items || n <= 0) {
        out->stage = 2;
        return 0;
    }
    int best = -1, second = -1, bd = INT_MAX, sd = INT_MAX;
    for (int i = 0; i < n; i++) {
        int d = popcount8(query, &items[i]);
        if (d < bd) {
            sd = bd; second = best;
            bd = d; best = i;
        } else if (d < sd) {
            sd = d; second = i;
        }
    }
    int margin = threshold > 0 ? threshold : 64;
    if (bd <= margin || (second >= 0 && sd - bd >= margin) || second < 0) {
        out->stage = 1;
        out->best = best;
        out->distance = bd;
        out->full_distance = bd;
        return 1;
    }
    int full_best = -1, full_d = INT_MAX;
    for (int i = 0; i < n; i++) {
        int d1 = popcount8(query, &items[i]);
        if (d1 > bd + margin) continue; /* unambiguous, already ranked */
        int d = d1 + popcount24(query, &items[i]);
        if (d < full_d) { full_d = d; full_best = i; }
    }
    if (full_best < 0) { full_best = best; full_d = bd; }
    out->stage = 2;
    out->best = full_best;
    out->distance = full_d;
    out->full_distance = full_d;
    return 2;
}
