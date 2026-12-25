/*
 * ViNext v5.0 — Constant-Time Cryptographic Primitives (C11, zero deps)
 *
 * Uses compiler optimization barriers (inline asm on GCC/Clang, volatile fallback
 * otherwise) so -O2/-O3 cannot hoist mask computations back into secret-dependent
 * conditional branches or table lookups.
 */
#ifndef VINEXT_SECURITY_CT_H
#define VINEXT_SECURITY_CT_H

#include <stddef.h>
#include <stdint.h>

static inline uint32_t ct_barrier_u32(uint32_t x) {
#if defined(__GNUC__) || defined(__clang__)
    __asm__ volatile("" : "+r"(x) : : "memory");
    return x;
#else
    volatile uint32_t v = x;
    return v;
#endif
}

static inline uint8_t ct_barrier_u8(uint8_t x) {
    return (uint8_t)ct_barrier_u32((uint32_t)x);
}

/* Returns 0xffffffff if x != 0, else 0. */
static inline uint32_t ct_u32_nz_mask(uint32_t x) {
    x = ct_barrier_u32(x);
    uint32_t t = (x | (0u - x)) >> 31;
    return 0u - t;
}

/* Returns 0xffffffff if a == b, else 0. */
static inline uint32_t ct_u32_eq_mask(uint32_t a, uint32_t b) {
    return ~ct_u32_nz_mask(a ^ b);
}

/* Returns 0xffffffff if a < b (unsigned), else 0. */
static inline uint32_t ct_u32_lt_mask(uint32_t a, uint32_t b) {
    a = ct_barrier_u32(a);
    b = ct_barrier_u32(b);
    uint32_t borrow = (a ^ ((a ^ b) | ((a - b) ^ b))) >> 31;
    return 0u - borrow;
}

/* Returns 0xffffffff if a >= b (unsigned), else 0. */
static inline uint32_t ct_u32_ge_mask(uint32_t a, uint32_t b) {
    return ~ct_u32_lt_mask(a, b);
}

/* Returns 0xffffffff if x < 0 (signed), else 0. */
static inline uint32_t ct_i32_neg_mask(int32_t x) {
    uint32_t u = ct_barrier_u32((uint32_t)x);
    return 0u - (u >> 31);
}

/* If mask == 0xff (or nonzero LSB of full-byte mask 0xff), dst[i] = src[i].
 * Caller must pass mask in {0x00, 0xff}. */
static inline void ct_cmov_bytes(uint8_t *dst, const uint8_t *src, size_t n, uint8_t mask) {
    uint8_t m = ct_barrier_u8(mask);
    uint8_t nm = (uint8_t)(~m);
    for (size_t i = 0; i < n; i++) {
        dst[i] = (uint8_t)((dst[i] & nm) | (src[i] & m));
    }
}

/* Constant-time bytewise conditional swap when mask == 0xff (mask in {0, 0xff}). */
static inline void ct_cswap_bytes(uint8_t *a, uint8_t *b, size_t n, uint8_t mask) {
    uint8_t m = ct_barrier_u8(mask);
    for (size_t i = 0; i < n; i++) {
        uint8_t t = (uint8_t)((a[i] ^ b[i]) & m);
        a[i] ^= t;
        b[i] ^= t;
    }
}

/* Constant-time linear scan: selects table[target * stride .. +stride) without
 * leaking target through cache lines or branches. Always reads all `count` slots. */
static inline void ct_select_node(uint8_t *out, const uint8_t *table,
                                  size_t count, size_t stride, uint32_t target) {
    for (size_t j = 0; j < stride; j++) out[j] = 0;
    for (size_t i = 0; i < count; i++) {
        uint8_t m = (uint8_t)ct_u32_eq_mask((uint32_t)i, target);
        const uint8_t *row = table + i * stride;
        for (size_t j = 0; j < stride; j++) {
            out[j] |= (uint8_t)(row[j] & m);
        }
    }
}

/* Constant-time equality: returns 1 if equal, 0 otherwise. */
static inline int ct_memeq(const uint8_t *a, const uint8_t *b, size_t n) {
    uint32_t diff = 0;
    for (size_t i = 0; i < n; i++) diff |= (uint32_t)(a[i] ^ b[i]);
    return (int)(ct_u32_eq_mask(diff, 0u) & 1u);
}

/* Constant-time secure zeroization that cannot be elided as dead-store. */
static inline void ct_memzero(void *p, size_t n) {
    volatile uint8_t *vp = (volatile uint8_t *)p;
    for (size_t i = 0; i < n; i++) vp[i] = 0;
#if defined(__GNUC__) || defined(__clang__)
    __asm__ volatile("" : : "r"(p) : "memory");
#endif
}

#endif
