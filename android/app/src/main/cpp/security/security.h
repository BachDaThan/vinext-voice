#ifndef GENESIS_SECURITY_H
#define GENESIS_SECURITY_H

#include <stddef.h>
#include <stdint.h>

/* FIPS 202: SHA-3 & SHAKE */
void sha3_256(const uint8_t *in, size_t len, uint8_t out[32]);
void sha3_512(const uint8_t *in, size_t len, uint8_t out[64]);
void shake128(const uint8_t *in, size_t len, uint8_t *out, size_t out_len);
void shake256(const uint8_t *in, size_t len, uint8_t *out, size_t out_len);
void keccak_hex(const uint8_t *in, size_t len, char *hex);

/* FIPS 203: ML-KEM-512 (constant-time C11: Barrett reduction, KyberSlash-free
 * magic-multiply compress_d, precomputed NTT zetas, barrier-masked decaps,
 * and volatile secret zeroization; sample_ntt uses public rho per FIPS 203). */
#define MLKEM512_EK_BYTES 800
#define MLKEM512_DK_BYTES 1632
#define MLKEM512_CT_BYTES 768
#define MLKEM512_SS_BYTES 32

void mlkem512_keygen(const uint8_t d[32], const uint8_t z[32],
                     uint8_t ek[MLKEM512_EK_BYTES], uint8_t dk[MLKEM512_DK_BYTES]);
void mlkem512_encaps(const uint8_t ek[MLKEM512_EK_BYTES], const uint8_t m[32],
                     uint8_t ct[MLKEM512_CT_BYTES], uint8_t ss[MLKEM512_SS_BYTES]);
void mlkem512_decaps(const uint8_t dk[MLKEM512_DK_BYTES], const uint8_t ct[MLKEM512_CT_BYTES],
                     uint8_t ss[MLKEM512_SS_BYTES]);
uint16_t mlkem512_compress_d_ct(int16_t x, int d);
void ct_memzero_pub(void *p, size_t n);

/* Hash-based Post-Quantum Signature (WOTS+ + height-3 Merkle tree, SHA3-256) */
#define WOTS_LEN   67 /* 64 message nibbles + 3 checksum nibbles for 256-bit hash, w=16 */
#define XMSS_H     3
#define XMSS_LEAVES (1 << XMSS_H)

typedef struct {
    uint8_t  sk_seed[32];
    uint8_t  pub_seed[32];
    uint8_t  root[32];
    uint32_t next_idx;
} xmss_key_t;

typedef struct {
    uint32_t idx;
    uint8_t  wots_sig[WOTS_LEN][32];
    uint8_t  auth_path[XMSS_H][32];
} xmss_sig_t;

void xmss_keygen(const uint8_t sk_seed[32], const uint8_t pub_seed[32], xmss_key_t *key);
int  xmss_sign(xmss_key_t *key, const uint8_t *msg, size_t len, xmss_sig_t *sig);
int  xmss_verify(const uint8_t root[32], const uint8_t pub_seed[32],
                 const uint8_t *msg, size_t len, const xmss_sig_t *sig);

/* Stateless Unlimited PQ Signature: FIPS 205 SLH-DSA-SHAKE-128f
 * Parameters: n=16, h=66, d=22, h'=3, a=6, k=33, w=16, m=34.
 * Constant-time C11 implementation (ViNext v5.0): 15-step CT WOTS+ chain,
 * full-scan CT FORS/XMSS sibling & leaf selection, CT swap/compare, zeroization.
 */
#define SLH_N         16
#define SLH_PK_BYTES  32
#define SLH_SK_BYTES  64
#define SLH_SIG_BYTES 17088

typedef struct {
    uint8_t raw[SLH_PK_BYTES]; /* pk_seed[16] || pk_root[16] */
} slh_pk_t;

typedef struct {
    uint8_t raw[SLH_SK_BYTES]; /* sk_seed[16] || sk_prf[16] || pk_seed[16] || pk_root[16] */
} slh_sk_t;

typedef struct {
    uint8_t raw[SLH_SIG_BYTES]; /* R[16] || SIG_FORS[3696] || SIG_HT[13376] */
} slh_sig_t;

void slh_keygen(const uint8_t seed[48], slh_pk_t *pk, slh_sk_t *sk);
int  slh_sign(const slh_sk_t *sk, const uint8_t *opt_rand,
              const uint8_t *msg, size_t msg_len, slh_sig_t *sig);
int  slh_verify(const slh_pk_t *pk, const uint8_t *msg, size_t msg_len,
                const slh_sig_t *sig);

/* Zero-Trust Capabilities + Honey-Tokens */
enum {
    CAP_READ  = 1u << 0,
    CAP_WRITE = 1u << 1,
    CAP_EXEC  = 1u << 2,
    CAP_NET   = 1u << 3,
    CAP_IO    = 1u << 4
};

typedef struct {
    uint64_t subject_id;
    uint32_t rights;
    uint32_t epoch;
    uint64_t expires_ms;
    uint8_t  is_honey;
    uint8_t  mac[32];
} cap_token_t;

typedef struct {
    uint8_t  master_key[32];
    uint32_t cur_epoch;
    uint64_t quarantined_subject;
    int      honey_triggered;
} cap_authority_t;

void cap_auth_init(cap_authority_t *a, const uint8_t master_key[32]);
cap_token_t cap_mint(const cap_authority_t *a, uint64_t subj, uint32_t rights, uint64_t exp_ms, uint8_t is_honey);
int  cap_attenuate(const cap_authority_t *a, const cap_token_t *parent, uint32_t new_rights, cap_token_t *child);
int  cap_check(cap_authority_t *a, const cap_token_t *tok, uint32_t req_right, uint64_t now_ms);

/* Userspace Polymorphic MTD handle (mmap relocation + XOR mask + volatile scrub) */
typedef struct {
    void    *ptr;
    size_t   size;
    size_t   map_size;
    uint64_t mask_key;
    uint64_t relocations;
} mtd_region_t;

int  mtd_alloc(mtd_region_t *r, size_t size, uint64_t init_key);
int  mtd_write(mtd_region_t *r, const void *src, size_t len);
int  mtd_read(const mtd_region_t *r, void *dst, size_t len);
int  mtd_relocate(mtd_region_t *r, uint64_t new_key);
void mtd_free(mtd_region_t *r);

/* MFOTL Online Runtime Monitor (bounded past-time safety guardrails) */
#define MFOTL_MAX_EVENTS 256
enum {
    MFOTL_MEDIA_PASSWORD     = 1u << 0,
    MFOTL_MEDIA_OTP          = 1u << 1,
    MFOTL_MEDIA_FLAG_SECURE  = 1u << 2,
    MFOTL_MEDIA_OTA          = 1u << 3,
    MFOTL_MEDIA_LOCAL_MOSAIC = 1u << 4
};
#define MFOTL_MEDIA_FORBIDDEN_MASK (MFOTL_MEDIA_PASSWORD | MFOTL_MEDIA_OTP | \
                                    MFOTL_MEDIA_FLAG_SECURE | MFOTL_MEDIA_OTA | \
                                    MFOTL_MEDIA_LOCAL_MOSAIC)
typedef struct {
    uint64_t ts_ms;
    char     pred[24];
    char     arg[24];
} mfotl_ev_t;

typedef struct {
    mfotl_ev_t events[MFOTL_MAX_EVENTS];
    int        len;
} mfotl_mon_t;

void mfotl_init(mfotl_mon_t *m);
void mfotl_record(mfotl_mon_t *m, uint64_t ts_ms, const char *pred, const char *arg);
int  mfotl_once(const mfotl_mon_t *m, uint64_t now_ms, uint64_t a, uint64_t b,
                const char *pred, const char *arg);
/* Policy check: returns 1 if safe, 0 if violation (e.g., exfiltrate after read_secret) */
int  mfotl_check_agent_policy(const mfotl_mon_t *m, uint64_t now_ms, const char *action, const char *target);
/* Fail-closed gate for pixels that must never enter restoration/enhancement. */
int  mfotl_media_restore_allowed(const mfotl_mon_t *m, uint64_t now_ms, uint32_t media_flags);

/* Pillar 19: Deterministic Time-Travel Replay Debugger */
#define TT_MAX_STEPS 256
#define TT_MAX_VARS  16
typedef struct {
    int     tick;
    int     var_id;
    int64_t old_val;
    int64_t new_val;
    char    label[48];
} tt_delta_t;

typedef struct {
    int64_t    vars[TT_MAX_VARS];
    int        cur_tick;
    int        total_ticks;
    tt_delta_t log[TT_MAX_STEPS];
} tt_dbg_t;

void tt_init(tt_dbg_t *d);
int  tt_exec_set(tt_dbg_t *d, int var_id, int64_t new_val, const char *label);
int  tt_seek(tt_dbg_t *d, int target_tick);
int  tt_explain_root_cause(const tt_dbg_t *d, int var_id, int vi_lang, char *out, size_t cap);

#endif
