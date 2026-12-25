#include "ai_train.h"
#include <stdio.h>
#include <string.h>

static uint64_t sm64(uint64_t *x) {
    uint64_t z = (*x += 0x9e3779b97f4a7c15ULL);
    z = (z ^ (z >> 30)) * 0xbf58476d1ce4e5b9ULL;
    z = (z ^ (z >> 27)) * 0x94d049bb133111ebULL;
    return z ^ (z >> 31);
}

void hdc_random(hdc_vec_t *v, uint64_t seed) {
    uint64_t s = seed;
    for (int i = 0; i < HDC_WORDS; i++) v->w[i] = sm64(&s);
}

void hdc_bind(const hdc_vec_t *a, const hdc_vec_t *b, hdc_vec_t *out) {
    for (int i = 0; i < HDC_WORDS; i++) out->w[i] = a->w[i] ^ b->w[i];
}

void hdc_permute(const hdc_vec_t *a, int shift, hdc_vec_t *out) {
    int bits = HDC_WORDS * 64;
    shift = ((shift % bits) + bits) % bits;
    int ws = shift / 64, bs = shift % 64;
    for (int i = 0; i < HDC_WORDS; i++) {
        uint64_t hi = a->w[(i - ws + HDC_WORDS) % HDC_WORDS];
        uint64_t lo = a->w[(i - ws - 1 + HDC_WORDS * 2) % HDC_WORDS];
        out->w[i] = (bs == 0) ? hi : ((hi << bs) | (lo >> (64 - bs)));
    }
}

void hdc_bundle(const hdc_vec_t *vecs, int count, hdc_vec_t *out) {
    memset(out, 0, sizeof(*out));
    for (int i = 0; i < HDC_WORDS; i++) {
        for (int b = 0; b < 64; b++) {
            int ones = 0;
            for (int k = 0; k < count; k++) ones += (int)((vecs[k].w[i] >> b) & 1ULL);
            /* Deterministic tie-break using bit parity when count is even */
            if (ones * 2 > count || (ones * 2 == count && ((i + b) & 1))) {
                out->w[i] |= (1ULL << b);
            }
        }
    }
}

int hdc_hamming(const hdc_vec_t *a, const hdc_vec_t *b) {
    int d = 0;
    for (int i = 0; i < HDC_WORDS; i++) d += __builtin_popcountll(a->w[i] ^ b->w[i]);
    return d;
}

int hdc_query_nearest(const hdc_vec_t *q, const hdc_vec_t *items, int n, int *best_dist) {
    int best = -1, bd = HDC_WORDS * 64 + 1;
    for (int i = 0; i < n; i++) {
        int d = hdc_hamming(q, &items[i]);
        if (d < bd) { bd = d; best = i; }
    }
    if (best_dist) *best_dist = bd;
    return best;
}

uint32_t crc32_ieee(const void *data, size_t len) {
    const uint8_t *p = (const uint8_t *)data;
    uint32_t crc = 0xffffffffu;
    for (size_t i = 0; i < len; i++) {
        crc ^= p[i];
        for (int b = 0; b < 8; b++) crc = (crc >> 1) ^ (0xedb88320u & (0u - (crc & 1u)));
    }
    return ~crc;
}

int flashdb_append(const char *path, const char *key, const hdc_vec_t *v) {
    flashdb_rec_t rec;
    memset(&rec, 0, sizeof(rec));
    size_t kl = strlen(key);
    if (kl >= sizeof(rec.key)) kl = sizeof(rec.key) - 1;
    memcpy(rec.key, key, kl);
    rec.vec = *v;
    rec.crc32 = crc32_ieee(&rec, offsetof(flashdb_rec_t, crc32));
    FILE *f = fopen(path, "ab");
    if (!f) return -1;
    size_t w = fwrite(&rec, sizeof(rec), 1, f);
    fclose(f);
    return w == 1 ? 0 : -1;
}

int flashdb_load(const char *path, flashdb_rec_t *recs, int max_recs) {
    FILE *f = fopen(path, "rb");
    if (!f) return -1;
    int cnt = 0;
    while (cnt < max_recs) {
        flashdb_rec_t r;
        if (fread(&r, sizeof(r), 1, f) != 1) break;
        uint32_t chk = crc32_ieee(&r, offsetof(flashdb_rec_t, crc32));
        if (chk != r.crc32) continue; /* skip corrupted tail record */
        recs[cnt++] = r;
    }
    fclose(f);
    return cnt;
}
