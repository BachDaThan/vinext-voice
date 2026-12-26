#ifndef VINEXT_VXS_MINIMALLOC_H
#define VINEXT_VXS_MINIMALLOC_H

/*
 * ViNext v11.0 — MiniMalloc: L1-pinned overlay allocator
 *
 * Intermediate DSP buffers that do not overlap in time are packed into the
 * same static 8 KiB slice, so a whole pipeline stage fits in L1.  Lifetimes are
 * recorded as half-open intervals [begin_seq, end_seq); the planner greedily
 * assigns each lifetime the lowest offset that does not collide with any
 * already-placed overlapping lifetime (interval-graph coloring).  Allocation
 * inside a lifetime is a bump pointer: O(1), zero metadata, no malloc.
 *
 * DGM >=3 approaches compared:
 *   1. interval coloring + bump (CHOSEN): optimal-enough for <=16 lifetimes,
 *      O(n^2) plan done once at init, O(1) alloc,
 *   2. first-fit free list: O(1) amortized but headers eat the 8 KiB slice,
 *   3. stack-only overlay (no reclaim): simplest but doubles memory when
 *      lifetimes interleave.
 */

#include "../../core/genspan.h"
#include <stddef.h>
#include <stdint.h>

#define VXS_L1_SLICE_BYTES     8192u
#define VXS_MINIMALLOC_MAX_LIFETIMES 16u
#define VXS_MINIMALLOC_OPEN    0xffffffffu

typedef struct {
    uint32_t tag;
    uint32_t begin_seq;
    uint32_t end_seq;
    uint32_t bytes;   /* declared size */
    uint32_t offset;  /* assigned by plan */
    uint32_t used;    /* bump pointer inside [offset, offset+bytes) */
    uint8_t  active;
    uint8_t  placed;
} vxs_lifetime_t;

typedef struct {
    uint8_t         *storage;
    uint32_t         capacity;
    uint32_t         seq;        /* monotonically increasing interval stamp */
    uint32_t         total;      /* bytes the plan currently occupies */
    uint32_t         watermark;
    uint32_t         allocs;
    uint32_t         oom;
    uint32_t         resets;
    uint8_t          gen;        /* span generation, bumped on reset */
    vxs_lifetime_t   lifetimes[VXS_MINIMALLOC_MAX_LIFETIMES];
} vxs_minimalloc_t;

void vxs_minimalloc_init(vxs_minimalloc_t *m, uint8_t *storage, uint32_t capacity);

/* Declare a lifetime and its maximum byte size.  Returns 0 on success. */
int  vxs_minimalloc_declare(vxs_minimalloc_t *m, uint32_t tag, uint32_t bytes);
/* Open/close a lifetime interval.  begin() after end() is rejected. */
int  vxs_minimalloc_begin(vxs_minimalloc_t *m, uint32_t tag);
int  vxs_minimalloc_end(vxs_minimalloc_t *m, uint32_t tag);

/* Recompute the overlay layout.  Returns 0 when the lifetimes fit in the
 * slice, -1 when they do not (fail-closed: no allocation is allowed). */
int  vxs_minimalloc_plan(vxs_minimalloc_t *m);

/* Bump-allocate inside a planned lifetime.  Returns VN_GENSPAN_NULL when the
 * lifetime is unknown, unplanned, exhausted, or the generation is stale. */
vn_genspan_t vxs_minimalloc_alloc(vxs_minimalloc_t *m, uint32_t tag,
                                  uint32_t bytes, uint32_t align);

/* O(1) reset: clears every lifetime and bumps the generation. */
void vxs_minimalloc_reset(vxs_minimalloc_t *m);

uint32_t vxs_minimalloc_total(const vxs_minimalloc_t *m);
uint32_t vxs_minimalloc_watermark(const vxs_minimalloc_t *m);
uint32_t vxs_minimalloc_oom(const vxs_minimalloc_t *m);

#endif /* VINEXT_VXS_MINIMALLOC_H */
