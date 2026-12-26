#ifndef VINEXT_VXS_GATE_H
#define VINEXT_VXS_GATE_H

/*
 * ViNext v11.0 — Single-Gate FFI entry check
 *
 * Every extern "C" entry point calls vxs_gate_enter exactly once.  The gate
 * validates the pointer, the length and the arena generation, so duplicate
 * checks inside the core are unnecessary and a stale GenSpan cannot reach
 * memory.  Rejections are counted and fail-closed.
 */

#include "../../core/genspan.h"
#include <stddef.h>
#include <stdint.h>

typedef struct {
    uint64_t accepted;
    uint64_t rejected;
} vxs_gate_stats_t;

void vxs_gate_stats_init(vxs_gate_stats_t *stats);

/* 0 = allowed, -1 = rejected (null pointer, zero length, epoch mismatch). */
int vxs_gate_enter(const void *ptr, size_t len, uint64_t epoch,
                   uint64_t expected_epoch, vxs_gate_stats_t *stats);

/* Span-aware gate: returns the live pointer or NULL. */
void *vxs_gate_enter_span(void *storage, vn_genspan_t span, uint8_t current_gen,
                          vxs_gate_stats_t *stats);

#endif /* VINEXT_VXS_GATE_H */
