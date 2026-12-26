#ifndef VINEXT_VXS_HDC_TWO_STAGE_H
#define VINEXT_VXS_HDC_TWO_STAGE_H

/*
 * ViNext v11.0 — Two-Stage ApproxHDC router (2048-bit)
 *
 * Stage 1 scans the first 512 bits (8 x u64 = 4 x 128-bit NEON registers).
 * When the best candidate is clearly separated from the runner-up, the router
 * returns after stage 1 (< 0.8 us on the reference NEON target) without
 * touching the remaining 1536 bits.  Ambiguous inputs fall through to stage 2,
 * which completes the full 2048-bit Hamming distance.  Rotation vectors are
 * generated from a 64-bit seed so no per-item randomness is stored.
 */

#include "../../ai_train/ai_train.h"
#include <stdint.h>

#define VXS_HDC_STAGE1_WORDS 8u   /* 512 bits  */
#define VXS_HDC_STAGE2_WORDS 24u  /* 1536 bits */
#define VXS_HDC_TOTAL_WORDS  HDC_WORDS

typedef struct {
    int      stage;          /* 1 = resolved in the first 512 bits, 2 = full */
    int      best;           /* index of the nearest item (-1 when n == 0) */
    int      distance;       /* Hamming distance over the scanned bits */
    int      full_distance;  /* full 2048-bit distance (stage 2 only) */
    uint64_t seed;           /* rotation seed */
} vxs_hdc_route_result_t;

/* Generate a rotated HDC vector from a 64-bit seed. */
void vxs_hdc_rotate_seed(hdc_vec_t *out, uint64_t seed);

/* Two-stage route.  threshold <= 0 disables the early-exit margin. */
int vxs_hdc_two_stage_route(const hdc_vec_t *query, const hdc_vec_t *items,
                            int n, int threshold, uint64_t seed,
                            vxs_hdc_route_result_t *out);

#endif /* VINEXT_VXS_HDC_TWO_STAGE_H */
