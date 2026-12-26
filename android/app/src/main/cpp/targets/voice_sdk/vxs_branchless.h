#ifndef VINEXT_VXS_BRANCHLESS_H
#define VINEXT_VXS_BRANCHLESS_H

/*
 * ViNext v11.0 — branchless SIMD helpers + cache-footprint gated unrolling
 *
 * Short if/else blocks inside DSP loops become bit-mask selects so the CPU
 * never pays a branch-misprediction penalty.  On ARM NEON the same operations
 * use VBSL / VMIN / VMAX / VABS on 128-bit vectors; the scalar path uses the
 * identical bit-trick semantics so results are bit-identical across targets.
 *
 * DGM >=3 approaches compared:
 *   1. bit-mask select + NEON VBSL (CHOSEN): no branch, no divergence,
 *   2. predicated integer arithmetic only: portable but 2-3 extra ALU ops and
 *      no vector width,
 *   3. lookup tables: cache traffic on the L1 slice, rejected.
 */

#include <stdint.h>

#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#define VXS_HAVE_NEON 1
#else
#define VXS_HAVE_NEON 0
#endif

static inline uint32_t vxs_mask_u32(int cond) {
    return (uint32_t)(-(int64_t)(cond != 0));
}

static inline uint32_t vxs_select_u32(uint32_t a, uint32_t b, int cond) {
    uint32_t m = vxs_mask_u32(cond);
    return (a & m) | (b & ~m);
}

static inline int vxs_select_int(int a, int b, int cond) {
    return (int)vxs_select_u32((uint32_t)a, (uint32_t)b, cond);
}

static inline float vxs_select_f32(float a, float b, int cond) {
    uint32_t ua, ub, ur;
    union { float f; uint32_t u; } conv;
    conv.f = a; ua = conv.u;
    conv.f = b; ub = conv.u;
    ur = vxs_select_u32(ua, ub, cond);
    conv.u = ur;
    return conv.f;
}

/* NaN policy: a false comparison selects the second operand (documented,
 * deterministic; callers that need NaN propagation must pre-sanitize). */
static inline float vxs_min_f32(float a, float b) { return vxs_select_f32(a, b, a < b); }
static inline float vxs_max_f32(float a, float b) { return vxs_select_f32(a, b, a > b); }

static inline float vxs_abs_f32(float x) {
    union { float f; uint32_t u; } c;
    c.f = x;
    c.u &= 0x7fffffffu;
    return c.f;
}

static inline float vxs_clamp_f32(float x, float lo, float hi) {
    /* max(x, lo) then min(., hi) without a branch */
    float y = vxs_select_f32(x, lo, x > lo);   /* max(x, lo) */
    return vxs_select_f32(y, hi, y <= hi);     /* min(y, hi) */
}

/* ---- cache-footprint gated unrolling ---- */

#define VXS_L1_CACHE_BYTES 16384u
#define VXS_UNROLL_MAX     8u

/* How many loop bodies fit in the L1 budget.  1 disables unrolling. */
static inline uint32_t vxs_unroll_factor(uint32_t bytes_per_iter, uint32_t l1_bytes) {
    uint32_t budget = l1_bytes ? l1_bytes : VXS_L1_CACHE_BYTES;
    if (bytes_per_iter == 0u) return 1u;
    uint32_t fit = budget / bytes_per_iter;
    if (fit > VXS_UNROLL_MAX) fit = VXS_UNROLL_MAX;
    if (fit < 1u) fit = 1u;
    return fit;
}

static inline uint32_t vxs_bytes_touched(uint32_t iters, uint32_t bytes_per_iter) {
    return iters * bytes_per_iter;
}

/* Macro used at a loop site to select the unroll factor at compile time. */
#define VXS_GATED_UNROLL(bytes_per_iter) \
    vxs_unroll_factor((bytes_per_iter), VXS_L1_CACHE_BYTES)

#if VXS_HAVE_NEON
static inline float32x4_t vxs_clamp4_f32(float32x4_t x, float lo, float hi) {
    float32x4_t l = vdupq_n_f32(lo);
    float32x4_t h = vdupq_n_f32(hi);
    x = vmaxq_f32(x, l);
    return vminq_f32(x, h);
}
static inline float32x4_t vxs_abs4_f32(float32x4_t x) { return vabsq_f32(x); }
static inline float32x4_t vxs_select4_f32(float32x4_t a, float32x4_t b,
                                          uint32x4_t mask) {
    return vbslq_f32(mask, a, b);
}
#endif

#endif /* VINEXT_VXS_BRANCHLESS_H */
