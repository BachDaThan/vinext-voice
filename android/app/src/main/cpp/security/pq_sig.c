/* Hash-based Post-Quantum Signature (WOTS+ w=16 + Merkle Tree, SHA3-256)
 * & FIPS 205 SLH-DSA-SHAKE-128f — Constant-time signing & zeroization (v5.0). */
#include "security.h"
#include "ct.h"
#include <string.h>

static void wots_chain(uint8_t out[32], const uint8_t in[32], const uint8_t pub_seed[32],
                       uint32_t leaf, uint32_t chain_i, int start, int steps) {
    memcpy(out, in, 32);
    uint8_t buf[32 + 32 + 12];
    memcpy(buf + 32, pub_seed, 32);
    for (int s = start; s < start + steps; s++) {
        memcpy(buf, out, 32);
        buf[64] = (uint8_t)leaf; buf[65] = (uint8_t)(leaf >> 8);
        buf[66] = (uint8_t)chain_i; buf[67] = (uint8_t)(chain_i >> 8);
        buf[68] = (uint8_t)s; buf[69] = 0x57; /* domain sep 'W' */
        memset(buf + 70, 0, 6);
        sha3_256(buf, sizeof(buf), out);
    }
    ct_memzero(buf, sizeof(buf));
}

/* Constant-time WOTS+ chain from 0: always executes all 15 hashes, capturing at target. */
static void wots_chain_ct(uint8_t out[32], const uint8_t in[32], const uint8_t pub_seed[32],
                          uint32_t leaf, uint32_t chain_i, uint32_t target) {
    uint8_t cur[32], buf[32 + 32 + 12];
    memcpy(cur, in, 32);
    memcpy(out, in, 32);
    memcpy(buf + 32, pub_seed, 32);
    for (uint32_t s = 0; s < 15u; s++) {
        memcpy(buf, cur, 32);
        buf[64] = (uint8_t)leaf; buf[65] = (uint8_t)(leaf >> 8);
        buf[66] = (uint8_t)chain_i; buf[67] = (uint8_t)(chain_i >> 8);
        buf[68] = (uint8_t)s; buf[69] = 0x57;
        memset(buf + 70, 0, 6);
        sha3_256(buf, sizeof(buf), cur);
        uint8_t hit = (uint8_t)ct_u32_eq_mask(s + 1u, target);
        ct_cmov_bytes(out, cur, 32, hit);
    }
    ct_memzero(cur, sizeof(cur));
    ct_memzero(buf, sizeof(buf));
}

static void wots_sk_elem(const uint8_t sk_seed[32], uint32_t leaf, uint32_t i, uint8_t out[32]) {
    uint8_t buf[40];
    memcpy(buf, sk_seed, 32);
    buf[32] = (uint8_t)leaf; buf[33] = (uint8_t)(leaf >> 8);
    buf[34] = (uint8_t)i;    buf[35] = (uint8_t)(i >> 8);
    buf[36] = 0x53; buf[37] = 0x4b; buf[38] = 0; buf[39] = 0;
    sha3_256(buf, sizeof(buf), out);
    ct_memzero(buf, sizeof(buf));
}

static void wots_digits(const uint8_t digest[32], uint8_t dig[WOTS_LEN]) {
    int csum = 0;
    for (int i = 0; i < 32; i++) {
        dig[2 * i]     = (uint8_t)(digest[i] >> 4);
        dig[2 * i + 1] = (uint8_t)(digest[i] & 15);
        csum += (15 - dig[2 * i]) + (15 - dig[2 * i + 1]);
    }
    dig[64] = (uint8_t)((csum >> 8) & 15);
    dig[65] = (uint8_t)((csum >> 4) & 15);
    dig[66] = (uint8_t)(csum & 15);
}

static void wots_leaf_pk(const uint8_t sk_seed[32], const uint8_t pub_seed[32], uint32_t leaf, uint8_t pk[32]) {
    uint8_t all[WOTS_LEN * 32], sk[32];
    for (uint32_t i = 0; i < WOTS_LEN; i++) {
        wots_sk_elem(sk_seed, leaf, i, sk);
        wots_chain(all + i * 32, sk, pub_seed, leaf, i, 0, 15);
    }
    sha3_256(all, sizeof(all), pk);
    ct_memzero(sk, sizeof(sk));
}

static void merkle_parent(const uint8_t l[32], const uint8_t r[32], const uint8_t pub_seed[32],
                          int level, uint32_t idx, uint8_t out[32]) {
    uint8_t buf[32 * 3 + 4];
    memcpy(buf, pub_seed, 32);
    memcpy(buf + 32, l, 32);
    memcpy(buf + 64, r, 32);
    buf[96] = (uint8_t)level; buf[97] = (uint8_t)idx; buf[98] = 0x4d; buf[99] = 0;
    sha3_256(buf, sizeof(buf), out);
}

static void build_tree(const uint8_t sk_seed[32], const uint8_t pub_seed[32],
                       uint8_t tree[XMSS_H + 1][XMSS_LEAVES][32]) {
    for (uint32_t i = 0; i < XMSS_LEAVES; i++) wots_leaf_pk(sk_seed, pub_seed, i, tree[0][i]);
    for (int lv = 0; lv < XMSS_H; lv++) {
        uint32_t cnt = XMSS_LEAVES >> (lv + 1);
        for (uint32_t i = 0; i < cnt; i++) {
            merkle_parent(tree[lv][2 * i], tree[lv][2 * i + 1], pub_seed, lv + 1, i, tree[lv + 1][i]);
        }
    }
}

void xmss_keygen(const uint8_t sk_seed[32], const uint8_t pub_seed[32], xmss_key_t *key) {
    uint8_t tree[XMSS_H + 1][XMSS_LEAVES][32];
    memcpy(key->sk_seed, sk_seed, 32);
    memcpy(key->pub_seed, pub_seed, 32);
    key->next_idx = 0;
    build_tree(sk_seed, pub_seed, tree);
    memcpy(key->root, tree[XMSS_H][0], 32);
}

int xmss_sign(xmss_key_t *key, const uint8_t *msg, size_t len, xmss_sig_t *sig) {
    if (key->next_idx >= XMSS_LEAVES) return -1;
    uint32_t idx = key->next_idx++;
    uint8_t digest[32], dig[WOTS_LEN], sk[32];
    sha3_256(msg, len, digest);
    wots_digits(digest, dig);
    sig->idx = idx;
    for (uint32_t i = 0; i < WOTS_LEN; i++) {
        wots_sk_elem(key->sk_seed, idx, i, sk);
        wots_chain_ct(sig->wots_sig[i], sk, key->pub_seed, idx, i, dig[i]);
    }
    uint8_t tree[XMSS_H + 1][XMSS_LEAVES][32];
    build_tree(key->sk_seed, key->pub_seed, tree);
    uint32_t cur = idx;
    for (int lv = 0; lv < XMSS_H; lv++) {
        size_t cnt = (size_t)(XMSS_LEAVES >> lv);
        ct_select_node(sig->auth_path[lv], &tree[lv][0][0], cnt, 32, cur ^ 1u);
        cur >>= 1;
    }
    ct_memzero(sk, sizeof(sk));
    ct_memzero(tree, sizeof(tree));
    return 0;
}

int xmss_verify(const uint8_t root[32], const uint8_t pub_seed[32],
                const uint8_t *msg, size_t len, const xmss_sig_t *sig) {
    if (sig->idx >= XMSS_LEAVES) return 0;
    uint8_t digest[32], dig[WOTS_LEN], all[WOTS_LEN * 32], node[32];
    sha3_256(msg, len, digest);
    wots_digits(digest, dig);
    for (uint32_t i = 0; i < WOTS_LEN; i++) {
        wots_chain(all + i * 32, sig->wots_sig[i], pub_seed, sig->idx, i, dig[i], 15 - dig[i]);
    }
    sha3_256(all, sizeof(all), node);
    uint32_t cur = sig->idx;
    for (int lv = 0; lv < XMSS_H; lv++) {
        uint8_t l[32], r[32];
        memcpy(l, node, 32);
        memcpy(r, sig->auth_path[lv], 32);
        ct_cswap_bytes(l, r, 32, (uint8_t)ct_u32_nz_mask(cur & 1u));
        merkle_parent(l, r, pub_seed, lv + 1, cur >> 1, node);
        cur >>= 1;
    }
    return ct_memeq(node, root, 32);
}

/* =========================================================================
 * FIPS 205 SLH-DSA-SHAKE-128f (Stateless, Unlimited Signatures, Pure C11)
 * n=16, h=66, d=22, h'=3, a=6, k=33, w=16 (len1=32, len2=3, len=35), m=34
 * ========================================================================= */
#include <stdlib.h>

enum {
    SLH_H_VAL   = 66,
    SLH_D_VAL   = 22,
    SLH_HP_VAL  = 3,
    SLH_LEAVES  = 8,   /* 2^h' */
    SLH_A_VAL   = 6,
    SLH_K_VAL   = 33,
    SLH_LEN1    = 32,
    SLH_LEN2    = 3,
    SLH_LEN     = 35,
    SLH_M_VAL   = 34,
    ADRS_WOTS_HASH  = 0,
    ADRS_WOTS_PK    = 1,
    ADRS_TREE       = 2,
    ADRS_FORS_TREE  = 3,
    ADRS_FORS_ROOTS = 4,
    ADRS_WOTS_PRF   = 5,
    ADRS_FORS_PRF   = 6
};

static void be32(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v >> 24); p[1] = (uint8_t)(v >> 16);
    p[2] = (uint8_t)(v >> 8);  p[3] = (uint8_t)v;
}

static void adrs_set_layer(uint8_t a[32], uint32_t l) { be32(a + 0, l); }
static void adrs_set_tree(uint8_t a[32], uint64_t t) {
    memset(a + 4, 0, 4);
    be32(a + 8, (uint32_t)(t >> 32));
    be32(a + 12, (uint32_t)t);
}
static void adrs_set_type(uint8_t a[32], uint32_t y) {
    be32(a + 16, y);
    memset(a + 20, 0, 12);
}
static void adrs_set_kp(uint8_t a[32], uint32_t kp)     { be32(a + 20, kp); }
static void adrs_set_chain(uint8_t a[32], uint32_t c)   { be32(a + 24, c); }
static void adrs_set_height(uint8_t a[32], uint32_t h)  { be32(a + 24, h); }
static void adrs_set_hash(uint8_t a[32], uint32_t h)    { be32(a + 28, h); }
static void adrs_set_index(uint8_t a[32], uint32_t idx) { be32(a + 28, idx); }
static void adrs_copy_kp(uint8_t dst[32], const uint8_t src[32]) { memcpy(dst + 20, src + 20, 4); }

static void slh_prf(const uint8_t pk_seed[SLH_N], const uint8_t sk_seed[SLH_N],
                    const uint8_t adrs[32], uint8_t out[SLH_N]) {
    uint8_t buf[SLH_N + 32 + SLH_N];
    memcpy(buf, pk_seed, SLH_N);
    memcpy(buf + SLH_N, adrs, 32);
    memcpy(buf + SLH_N + 32, sk_seed, SLH_N);
    shake256(buf, sizeof(buf), out, SLH_N);
    ct_memzero(buf, sizeof(buf));
}

static void slh_f(const uint8_t pk_seed[SLH_N], const uint8_t adrs[32],
                  const uint8_t m1[SLH_N], uint8_t out[SLH_N]) {
    uint8_t buf[SLH_N + 32 + SLH_N];
    memcpy(buf, pk_seed, SLH_N);
    memcpy(buf + SLH_N, adrs, 32);
    memcpy(buf + SLH_N + 32, m1, SLH_N);
    shake256(buf, sizeof(buf), out, SLH_N);
}

static void slh_h(const uint8_t pk_seed[SLH_N], const uint8_t adrs[32],
                  const uint8_t l[SLH_N], const uint8_t r[SLH_N], uint8_t out[SLH_N]) {
    uint8_t buf[SLH_N + 32 + 2 * SLH_N];
    memcpy(buf, pk_seed, SLH_N);
    memcpy(buf + SLH_N, adrs, 32);
    memcpy(buf + SLH_N + 32, l, SLH_N);
    memcpy(buf + SLH_N + 32 + SLH_N, r, SLH_N);
    shake256(buf, sizeof(buf), out, SLH_N);
}

static void slh_tlen(const uint8_t pk_seed[SLH_N], const uint8_t adrs[32],
                     const uint8_t *ml, size_t count, uint8_t out[SLH_N]) {
    uint8_t buf[SLH_N + 32 + SLH_LEN * SLH_N];
    memcpy(buf, pk_seed, SLH_N);
    memcpy(buf + SLH_N, adrs, 32);
    memcpy(buf + SLH_N + 32, ml, count * SLH_N);
    shake256(buf, SLH_N + 32 + count * SLH_N, out, SLH_N);
}

/* SHAKE256(prefix || 0x00 || 0x00 || msg, out_len) — pure SLH-DSA empty ctx */
static int slh_shake_mp(const uint8_t *prefix, size_t plen,
                        const uint8_t *msg, size_t mlen,
                        uint8_t *out, size_t out_len) {
    uint8_t stk[384];
    size_t total = plen + 2 + mlen;
    uint8_t *buf = (total <= sizeof(stk)) ? stk : (uint8_t *)malloc(total);
    if (!buf) return -1;
    memcpy(buf, prefix, plen);
    buf[plen] = 0x00;
    buf[plen + 1] = 0x00;
    if (mlen > 0) memcpy(buf + plen + 2, msg, mlen);
    shake256(buf, total, out, out_len);
    ct_memzero(buf, total);
    if (buf != stk) free(buf);
    return 0;
}

static void base_2b(const uint8_t *x, int b, uint32_t *out, int out_len) {
    int in = 0, bits = 0;
    uint32_t total = 0, mask = (1u << b) - 1u;
    for (int i = 0; i < out_len; i++) {
        while (bits < b) { total = (total << 8) | x[in++]; bits += 8; }
        bits -= b;
        out[i] = (total >> bits) & mask;
    }
}

static void slh_chain(const uint8_t x[SLH_N], uint32_t i, uint32_t s,
                      const uint8_t pk_seed[SLH_N], uint8_t adrs[32], uint8_t out[SLH_N]) {
    uint8_t tmp[SLH_N];
    memcpy(tmp, x, SLH_N);
    for (uint32_t j = i; j < i + s; j++) {
        adrs_set_hash(adrs, j);
        slh_f(pk_seed, adrs, tmp, tmp);
    }
    memcpy(out, tmp, SLH_N);
    ct_memzero(tmp, sizeof(tmp));
}

/* Constant-time WOTS+ chain from 0: executes all 15 slh_f calls regardless of target. */
static void slh_chain_ct(const uint8_t x[SLH_N], uint32_t target,
                         const uint8_t pk_seed[SLH_N], uint8_t adrs[32], uint8_t out[SLH_N]) {
    uint8_t tmp[SLH_N];
    memcpy(tmp, x, SLH_N);
    memcpy(out, x, SLH_N);
    for (uint32_t j = 0; j < 15u; j++) {
        adrs_set_hash(adrs, j);
        slh_f(pk_seed, adrs, tmp, tmp);
        uint8_t hit = (uint8_t)ct_u32_eq_mask(j + 1u, target);
        ct_cmov_bytes(out, tmp, SLH_N, hit);
    }
    ct_memzero(tmp, sizeof(tmp));
}

static void slh_wots_msg(const uint8_t m[SLH_N], uint32_t msg[SLH_LEN]) {
    base_2b(m, 4, msg, SLH_LEN1);
    uint32_t csum = 0;
    for (int i = 0; i < SLH_LEN1; i++) csum += 15u - msg[i];
    csum <<= 4; /* (8 - ((len2 * lg_w) % 8)) % 8 = 4 */
    uint8_t cb[2] = { (uint8_t)(csum >> 8), (uint8_t)csum };
    base_2b(cb, 4, msg + SLH_LEN1, SLH_LEN2);
}

static void slh_wots_pkgen(const uint8_t sk_seed[SLH_N], const uint8_t pk_seed[SLH_N],
                           const uint8_t adrs[32], uint8_t pk[SLH_N]) {
    uint8_t sk_a[32], h_a[32], pk_a[32];
    memcpy(sk_a, adrs, 32); adrs_set_type(sk_a, ADRS_WOTS_PRF); adrs_copy_kp(sk_a, adrs);
    memcpy(h_a, adrs, 32);
    uint8_t tmp[SLH_LEN * SLH_N];
    for (uint32_t i = 0; i < SLH_LEN; i++) {
        uint8_t sk_i[SLH_N];
        adrs_set_chain(sk_a, i);
        slh_prf(pk_seed, sk_seed, sk_a, sk_i);
        adrs_set_chain(h_a, i);
        slh_chain(sk_i, 0, 15, pk_seed, h_a, tmp + i * SLH_N);
        ct_memzero(sk_i, sizeof(sk_i));
    }
    memcpy(pk_a, adrs, 32); adrs_set_type(pk_a, ADRS_WOTS_PK); adrs_copy_kp(pk_a, adrs);
    slh_tlen(pk_seed, pk_a, tmp, SLH_LEN, pk);
}

static void slh_wots_sign(const uint8_t m[SLH_N], const uint8_t sk_seed[SLH_N],
                          const uint8_t pk_seed[SLH_N], const uint8_t adrs[32],
                          uint8_t *sig_out) {
    uint32_t msg[SLH_LEN];
    slh_wots_msg(m, msg);
    uint8_t sk_a[32], h_a[32];
    memcpy(sk_a, adrs, 32); adrs_set_type(sk_a, ADRS_WOTS_PRF); adrs_copy_kp(sk_a, adrs);
    memcpy(h_a, adrs, 32);
    for (uint32_t i = 0; i < SLH_LEN; i++) {
        uint8_t sk_i[SLH_N];
        adrs_set_chain(sk_a, i);
        slh_prf(pk_seed, sk_seed, sk_a, sk_i);
        adrs_set_chain(h_a, i);
        slh_chain_ct(sk_i, msg[i], pk_seed, h_a, sig_out + i * SLH_N);
        ct_memzero(sk_i, sizeof(sk_i));
    }
    ct_memzero(msg, sizeof(msg));
}

static void slh_wots_pk_from_sig(const uint8_t *sig, const uint8_t m[SLH_N],
                                 const uint8_t pk_seed[SLH_N], const uint8_t adrs[32],
                                 uint8_t pk[SLH_N]) {
    uint32_t msg[SLH_LEN];
    slh_wots_msg(m, msg);
    uint8_t h_a[32], pk_a[32];
    memcpy(h_a, adrs, 32);
    uint8_t tmp[SLH_LEN * SLH_N];
    for (uint32_t i = 0; i < SLH_LEN; i++) {
        adrs_set_chain(h_a, i);
        slh_chain(sig + i * SLH_N, msg[i], 15u - msg[i], pk_seed, h_a, tmp + i * SLH_N);
    }
    memcpy(pk_a, adrs, 32); adrs_set_type(pk_a, ADRS_WOTS_PK); adrs_copy_kp(pk_a, adrs);
    slh_tlen(pk_seed, pk_a, tmp, SLH_LEN, pk);
}

/* Compute height-3 XMSS subtree (8 leaves) and optional auth path for leaf idx */
static void slh_xmss_tree(const uint8_t sk_seed[SLH_N], const uint8_t pk_seed[SLH_N],
                          const uint8_t base_adrs[32], int32_t want_idx,
                          uint8_t *auth_out, uint8_t root_out[SLH_N]) {
    uint8_t lvl[SLH_LEAVES][SLH_N];
    uint8_t a[32];
    memcpy(a, base_adrs, 32);
    for (uint32_t i = 0; i < SLH_LEAVES; i++) {
        adrs_set_type(a, ADRS_WOTS_HASH);
        adrs_set_kp(a, i);
        slh_wots_pkgen(sk_seed, pk_seed, a, lvl[i]);
    }
    uint32_t cnt = SLH_LEAVES;
    for (uint32_t z = 0; z < SLH_HP_VAL; z++) {
        if (want_idx >= 0 && auth_out) {
            uint32_t sib = ((uint32_t)want_idx >> z) ^ 1u;
            ct_select_node(auth_out + z * SLH_N, &lvl[0][0], cnt, SLH_N, sib);
        }
        adrs_set_type(a, ADRS_TREE);
        adrs_set_height(a, z + 1);
        for (uint32_t i = 0; i < cnt / 2; i++) {
            adrs_set_index(a, i);
            slh_h(pk_seed, a, lvl[2 * i], lvl[2 * i + 1], lvl[i]);
        }
        cnt /= 2;
    }
    memcpy(root_out, lvl[0], SLH_N);
    ct_memzero(lvl, sizeof(lvl));
}

static void slh_xmss_pk_from_sig(uint32_t idx, const uint8_t *sig_xmss,
                                 const uint8_t m[SLH_N], const uint8_t pk_seed[SLH_N],
                                 const uint8_t base_adrs[32], uint8_t root_out[SLH_N]) {
    uint8_t a[32], node[SLH_N];
    memcpy(a, base_adrs, 32);
    adrs_set_type(a, ADRS_WOTS_HASH);
    adrs_set_kp(a, idx);
    slh_wots_pk_from_sig(sig_xmss, m, pk_seed, a, node);
    const uint8_t *auth = sig_xmss + SLH_LEN * SLH_N;
    adrs_set_type(a, ADRS_TREE);
    for (uint32_t k = 0; k < SLH_HP_VAL; k++) {
        adrs_set_height(a, k + 1);
        adrs_set_index(a, idx >> (k + 1));
        uint8_t l[SLH_N], r[SLH_N];
        memcpy(l, node, SLH_N);
        memcpy(r, auth + k * SLH_N, SLH_N);
        ct_cswap_bytes(l, r, SLH_N, (uint8_t)ct_u32_nz_mask((idx >> k) & 1u));
        slh_h(pk_seed, a, l, r, node);
    }
    memcpy(root_out, node, SLH_N);
}

static void slh_fors_skgen(const uint8_t sk_seed[SLH_N], const uint8_t pk_seed[SLH_N],
                           const uint8_t adrs[32], uint32_t idx, uint8_t out[SLH_N]) {
    uint8_t sk_a[32];
    memcpy(sk_a, adrs, 32);
    adrs_set_type(sk_a, ADRS_FORS_PRF);
    adrs_copy_kp(sk_a, adrs);
    adrs_set_index(sk_a, idx);
    slh_prf(pk_seed, sk_seed, sk_a, out);
}

static void slh_fors_tree(const uint8_t sk_seed[SLH_N], const uint8_t pk_seed[SLH_N],
                          const uint8_t base_adrs[32], uint32_t tree_idx,
                          uint32_t leaf_idx, uint8_t *sk_out,
                          uint8_t *auth_out, uint8_t root_out[SLH_N]) {
    enum { FL = 1 << SLH_A_VAL };
    uint8_t lvl[FL][SLH_N];
    uint8_t a[32];
    memcpy(a, base_adrs, 32);
    uint32_t off = tree_idx * FL;
    if (sk_out) memset(sk_out, 0, SLH_N);
    for (uint32_t i = 0; i < FL; i++) {
        uint8_t sk_i[SLH_N];
        slh_fors_skgen(sk_seed, pk_seed, a, off + i, sk_i);
        if (sk_out) {
            uint8_t hit = (uint8_t)ct_u32_eq_mask(i, leaf_idx);
            ct_cmov_bytes(sk_out, sk_i, SLH_N, hit);
        }
        adrs_set_height(a, 0);
        adrs_set_index(a, off + i);
        slh_f(pk_seed, a, sk_i, lvl[i]);
        ct_memzero(sk_i, sizeof(sk_i));
    }
    uint32_t cnt = FL;
    for (uint32_t z = 0; z < SLH_A_VAL; z++) {
        uint32_t sib = (leaf_idx >> z) ^ 1u;
        ct_select_node(auth_out + z * SLH_N, &lvl[0][0], cnt, SLH_N, sib);
        adrs_set_height(a, z + 1);
        for (uint32_t i = 0; i < cnt / 2; i++) {
            adrs_set_index(a, (off >> (z + 1)) + i);
            slh_h(pk_seed, a, lvl[2 * i], lvl[2 * i + 1], lvl[i]);
        }
        cnt /= 2;
    }
    memcpy(root_out, lvl[0], SLH_N);
    ct_memzero(lvl, sizeof(lvl));
}

static void slh_fors_sign_and_pk(const uint8_t md[25], const uint8_t sk_seed[SLH_N],
                                 const uint8_t pk_seed[SLH_N], const uint8_t adrs[32],
                                 uint8_t *sig_fors, uint8_t pk_out[SLH_N]) {
    uint32_t idxs[SLH_K_VAL];
    base_2b(md, SLH_A_VAL, idxs, SLH_K_VAL);
    uint8_t roots[SLH_K_VAL * SLH_N];
    uint8_t *p = sig_fors;
    for (uint32_t i = 0; i < SLH_K_VAL; i++) {
        slh_fors_tree(sk_seed, pk_seed, adrs, i, idxs[i], p, p + SLH_N, roots + i * SLH_N);
        p += (1 + SLH_A_VAL) * SLH_N;
    }
    uint8_t pk_a[32];
    memcpy(pk_a, adrs, 32); adrs_set_type(pk_a, ADRS_FORS_ROOTS); adrs_copy_kp(pk_a, adrs);
    slh_tlen(pk_seed, pk_a, roots, SLH_K_VAL, pk_out);
    ct_memzero(idxs, sizeof(idxs));
}

static void slh_fors_pk_from_sig(const uint8_t *sig_fors, const uint8_t md[25],
                                 const uint8_t pk_seed[SLH_N], const uint8_t base_adrs[32],
                                 uint8_t pk_out[SLH_N]) {
    uint32_t idxs[SLH_K_VAL];
    base_2b(md, SLH_A_VAL, idxs, SLH_K_VAL);
    uint8_t roots[SLH_K_VAL * SLH_N];
    uint8_t a[32];
    memcpy(a, base_adrs, 32);
    const uint8_t *p = sig_fors;
    for (uint32_t i = 0; i < SLH_K_VAL; i++) {
        uint8_t node[SLH_N];
        uint32_t gidx = i * (1u << SLH_A_VAL) + idxs[i];
        adrs_set_height(a, 0);
        adrs_set_index(a, gidx);
        slh_f(pk_seed, a, p, node);
        p += SLH_N;
        for (uint32_t j = 0; j < SLH_A_VAL; j++) {
            adrs_set_height(a, j + 1);
            gidx >>= 1;
            adrs_set_index(a, gidx);
            uint8_t l[SLH_N], r[SLH_N];
            memcpy(l, node, SLH_N);
            memcpy(r, p + j * SLH_N, SLH_N);
            ct_cswap_bytes(l, r, SLH_N, (uint8_t)ct_u32_nz_mask((idxs[i] >> j) & 1u));
            slh_h(pk_seed, a, l, r, node);
        }
        p += SLH_A_VAL * SLH_N;
        memcpy(roots + i * SLH_N, node, SLH_N);
    }
    uint8_t pk_a[32];
    memcpy(pk_a, base_adrs, 32); adrs_set_type(pk_a, ADRS_FORS_ROOTS); adrs_copy_kp(pk_a, base_adrs);
    slh_tlen(pk_seed, pk_a, roots, SLH_K_VAL, pk_out);
}

void slh_keygen(const uint8_t seed[48], slh_pk_t *pk, slh_sk_t *sk) {
    const uint8_t *sk_seed = seed;
    const uint8_t *sk_prf  = seed + SLH_N;
    const uint8_t *pk_seed = seed + 2 * SLH_N;
    uint8_t adrs[32];
    memset(adrs, 0, sizeof(adrs));
    adrs_set_layer(adrs, SLH_D_VAL - 1);
    uint8_t root[SLH_N];
    slh_xmss_tree(sk_seed, pk_seed, adrs, -1, NULL, root);
    memcpy(pk->raw, pk_seed, SLH_N);
    memcpy(pk->raw + SLH_N, root, SLH_N);
    memcpy(sk->raw, sk_seed, SLH_N);
    memcpy(sk->raw + SLH_N, sk_prf, SLH_N);
    memcpy(sk->raw + 2 * SLH_N, pk_seed, SLH_N);
    memcpy(sk->raw + 3 * SLH_N, root, SLH_N);
}

int slh_sign(const slh_sk_t *sk, const uint8_t *opt_rand,
             const uint8_t *msg, size_t msg_len, slh_sig_t *sig) {
    const uint8_t *sk_seed = sk->raw;
    const uint8_t *sk_prf  = sk->raw + SLH_N;
    const uint8_t *pk_seed = sk->raw + 2 * SLH_N;
    const uint8_t *pk_root = sk->raw + 3 * SLH_N;
    const uint8_t *rnd     = opt_rand ? opt_rand : pk_seed;

    uint8_t prf_in[2 * SLH_N];
    memcpy(prf_in, sk_prf, SLH_N);
    memcpy(prf_in + SLH_N, rnd, SLH_N);
    uint8_t *R = sig->raw;
    if (slh_shake_mp(prf_in, sizeof(prf_in), msg, msg_len, R, SLH_N) != 0) {
        ct_memzero(prf_in, sizeof(prf_in));
        return -1;
    }

    uint8_t hmsg_in[3 * SLH_N];
    memcpy(hmsg_in, R, SLH_N);
    memcpy(hmsg_in + SLH_N, pk_seed, SLH_N);
    memcpy(hmsg_in + 2 * SLH_N, pk_root, SLH_N);
    uint8_t digest[SLH_M_VAL];
    if (slh_shake_mp(hmsg_in, sizeof(hmsg_in), msg, msg_len, digest, SLH_M_VAL) != 0) return -1;

    uint64_t idx_tree = 0;
    for (int i = 0; i < 8; i++) idx_tree = (idx_tree << 8) | digest[25 + i];
    idx_tree &= ((1ULL << 63) - 1ULL);
    uint32_t idx_leaf = digest[33] & (SLH_LEAVES - 1u);

    uint8_t adrs[32];
    memset(adrs, 0, sizeof(adrs));
    adrs_set_tree(adrs, idx_tree);
    adrs_set_type(adrs, ADRS_FORS_TREE);
    adrs_set_kp(adrs, idx_leaf);

    uint8_t pk_fors[SLH_N];
    slh_fors_sign_and_pk(digest, sk_seed, pk_seed, adrs, sig->raw + SLH_N, pk_fors);

    uint8_t *ht_p = sig->raw + SLH_N + SLH_K_VAL * (1 + SLH_A_VAL) * SLH_N;
    uint8_t root[SLH_N];
    memcpy(root, pk_fors, SLH_N);
    for (uint32_t j = 0; j < SLH_D_VAL; j++) {
        memset(adrs, 0, sizeof(adrs));
        adrs_set_layer(adrs, j);
        adrs_set_tree(adrs, idx_tree);
        adrs_set_type(adrs, ADRS_WOTS_HASH);
        adrs_set_kp(adrs, idx_leaf);
        slh_wots_sign(root, sk_seed, pk_seed, adrs, ht_p);
        slh_xmss_tree(sk_seed, pk_seed, adrs, (int32_t)idx_leaf,
                      ht_p + SLH_LEN * SLH_N, root);
        ht_p += (SLH_LEN + SLH_HP_VAL) * SLH_N;
        idx_leaf = (uint32_t)(idx_tree & (SLH_LEAVES - 1u));
        idx_tree >>= SLH_HP_VAL;
    }
    ct_memzero(prf_in, sizeof(prf_in));
    ct_memzero(hmsg_in, sizeof(hmsg_in));
    ct_memzero(digest, sizeof(digest));
    ct_memzero(pk_fors, sizeof(pk_fors));
    ct_memzero(root, sizeof(root));
    ct_memzero(adrs, sizeof(adrs));
    return 0;
}

int slh_verify(const slh_pk_t *pk, const uint8_t *msg, size_t msg_len,
               const slh_sig_t *sig) {
    const uint8_t *pk_seed = pk->raw;
    const uint8_t *pk_root = pk->raw + SLH_N;
    const uint8_t *R       = sig->raw;

    uint8_t hmsg_in[3 * SLH_N];
    memcpy(hmsg_in, R, SLH_N);
    memcpy(hmsg_in + SLH_N, pk_seed, SLH_N);
    memcpy(hmsg_in + 2 * SLH_N, pk_root, SLH_N);
    uint8_t digest[SLH_M_VAL];
    if (slh_shake_mp(hmsg_in, sizeof(hmsg_in), msg, msg_len, digest, SLH_M_VAL) != 0) return 0;

    uint64_t idx_tree = 0;
    for (int i = 0; i < 8; i++) idx_tree = (idx_tree << 8) | digest[25 + i];
    idx_tree &= ((1ULL << 63) - 1ULL);
    uint32_t idx_leaf = digest[33] & (SLH_LEAVES - 1u);

    uint8_t adrs[32];
    memset(adrs, 0, sizeof(adrs));
    adrs_set_tree(adrs, idx_tree);
    adrs_set_type(adrs, ADRS_FORS_TREE);
    adrs_set_kp(adrs, idx_leaf);

    uint8_t node[SLH_N];
    slh_fors_pk_from_sig(sig->raw + SLH_N, digest, pk_seed, adrs, node);

    const uint8_t *ht_p = sig->raw + SLH_N + SLH_K_VAL * (1 + SLH_A_VAL) * SLH_N;
    for (uint32_t j = 0; j < SLH_D_VAL; j++) {
        memset(adrs, 0, sizeof(adrs));
        adrs_set_layer(adrs, j);
        adrs_set_tree(adrs, idx_tree);
        slh_xmss_pk_from_sig(idx_leaf, ht_p, node, pk_seed, adrs, node);
        ht_p += (SLH_LEN + SLH_HP_VAL) * SLH_N;
        idx_leaf = (uint32_t)(idx_tree & (SLH_LEAVES - 1u));
        idx_tree >>= SLH_HP_VAL;
    }
    return ct_memeq(node, pk_root, SLH_N);
}
