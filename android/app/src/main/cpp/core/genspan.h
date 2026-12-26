#ifndef VINEXT_GENSPAN_H
#define VINEXT_GENSPAN_H

/*
 * ViNext v11.0 — Packed 64-bit GenSpan<T>
 *
 * A span is ONE machine register (u64) that carries everything needed to
 * address a slice of an arena without a raw pointer:
 *
 *   bits  0..39  base      byte offset into the owning arena (<= 1 TiB)
 *   bits 40..55  length    element/byte count   (<= 65535, 0 == null span)
 *   bits 56..63  generation arena epoch at issue time (0..255)
 *
 * Use-after-free is detected by comparing the span's generation against the
 * arena's CURRENT epoch: once the arena is reset (epoch bump) every span
 * issued before the reset fails the check, so a stale handle cannot reach the
 * reused bytes.  Out-of-bounds is detected by the 16-bit length field.
 * Both checks are branch-cheap and keep the hot path at raw-pointer speed.
 *
 * DGM >=3 approaches compared:
 *   1. packed u64 span (CHOSEN): 1 register, no metadata, O(1) checks,
 *   2. {ptr,len,gen} struct: 24 bytes, two memory touches per access,
 *   3. tagged pointer with page generation table: needs a side table and a
 *      hash lookup per access, rejected for the 0-alloc hot path.
 */

#include <stddef.h>
#include <stdint.h>

#define VN_GENSPAN_BASE_BITS  40
#define VN_GENSPAN_LEN_BITS   16
#define VN_GENSPAN_GEN_BITS   8
#define VN_GENSPAN_BASE_MAX   ((uint64_t)1 << VN_GENSPAN_BASE_BITS)       /* 1 TiB */
#define VN_GENSPAN_LEN_MAX    (((uint32_t)1 << VN_GENSPAN_LEN_BITS) - 1u) /* 65535 */
#define VN_GENSPAN_GEN_MAX    (((uint32_t)1 << VN_GENSPAN_GEN_BITS) - 1u) /* 255   */

typedef uint64_t vn_genspan_t;

static inline vn_genspan_t vn_genspan_pack(uint64_t base, uint32_t len, uint8_t gen) {
    return (base & (VN_GENSPAN_BASE_MAX - 1u))
         | ((uint64_t)(len & VN_GENSPAN_LEN_MAX) << VN_GENSPAN_BASE_BITS)
         | ((uint64_t)(gen & VN_GENSPAN_GEN_MAX)  << (VN_GENSPAN_BASE_BITS + VN_GENSPAN_LEN_BITS));
}

static inline uint64_t vn_genspan_base(vn_genspan_t s) {
    return s & (VN_GENSPAN_BASE_MAX - 1u);
}

static inline uint32_t vn_genspan_len(vn_genspan_t s) {
    return (uint32_t)((s >> VN_GENSPAN_BASE_BITS) & VN_GENSPAN_LEN_MAX);
}

static inline uint8_t vn_genspan_gen(vn_genspan_t s) {
    return (uint8_t)((s >> (VN_GENSPAN_BASE_BITS + VN_GENSPAN_LEN_BITS)) & VN_GENSPAN_GEN_MAX);
}

static inline int vn_genspan_valid(vn_genspan_t s) { return vn_genspan_len(s) != 0u; }

#define VN_GENSPAN_NULL ((vn_genspan_t)0)

/* Check a span against the arena's current generation and an index.
 * Returns 0 when the access is legal, -1 on generation mismatch (stale /
 * use-after-free) and -2 on out-of-bounds. */
int vn_genspan_check(vn_genspan_t span, uint8_t current_gen, uint32_t index);

/* Checked byte access.  `arena` is the base of the storage the span indexes.
 * Same return convention as vn_genspan_check, plus -3 for a null arena. */
int vn_genspan_load_u8(const uint8_t *arena, vn_genspan_t span, uint8_t current_gen,
                       uint32_t index, uint8_t *out);
int vn_genspan_store_u8(uint8_t *arena, vn_genspan_t span, uint8_t current_gen,
                        uint32_t index, uint8_t value);
int vn_genspan_load_u16(const uint8_t *arena, vn_genspan_t span, uint8_t current_gen,
                        uint32_t index, uint16_t *out);
int vn_genspan_store_u16(uint8_t *arena, vn_genspan_t span, uint8_t current_gen,
                         uint32_t index, uint16_t value);
int vn_genspan_load_u32(const uint8_t *arena, vn_genspan_t span, uint8_t current_gen,
                        uint32_t index, uint32_t *out);
int vn_genspan_store_u32(uint8_t *arena, vn_genspan_t span, uint8_t current_gen,
                         uint32_t index, uint32_t value);
int vn_genspan_load_u64(const uint8_t *arena, vn_genspan_t span, uint8_t current_gen,
                        uint32_t index, uint64_t *out);
int vn_genspan_store_u64(uint8_t *arena, vn_genspan_t span, uint8_t current_gen,
                         uint32_t index, uint64_t value);

/* Sub-span of `span` starting at `start` with `len` bytes.  Fails (returns
 * null) when the range is outside the parent or the generation is stale. */
vn_genspan_t vn_genspan_slice(vn_genspan_t span, uint8_t current_gen,
                              uint32_t start, uint32_t len);

/* Fill the whole span; returns 0 on success, -1 stale, -2 null, -3 bad arena. */
int vn_genspan_fill_u8(uint8_t *arena, vn_genspan_t span, uint8_t current_gen,
                       uint8_t value);

#endif /* VINEXT_GENSPAN_H */
