#include "security.h"
#include "ct.h"
#include <string.h>

static uint64_t rotl64(uint64_t x, unsigned int n) {
    return (x << n) | (x >> (64u - n));
}

static const uint64_t KECCAK_RC[24] = {
    0x0000000000000001ULL, 0x0000000000008082ULL, 0x800000000000808aULL, 0x8000000080008000ULL,
    0x000000000000808bULL, 0x0000000080000001ULL, 0x8000000080008081ULL, 0x8000000000008009ULL,
    0x000000000000008aULL, 0x0000000000000088ULL, 0x0000000080008009ULL, 0x000000008000000aULL,
    0x000000008000808bULL, 0x800000000000008bULL, 0x8000000000008089ULL, 0x8000000000008003ULL,
    0x8000000000008002ULL, 0x8000000000000080ULL, 0x000000000000800aULL, 0x800000008000000aULL,
    0x8000000080008081ULL, 0x8000000000008080ULL, 0x0000000080000001ULL, 0x8000000080008008ULL
};

static const unsigned int KECCAK_ROTC[24] = {
    1,  3,  6,  10, 15, 21, 28, 36, 45, 55, 2,  14,
    27, 41, 56, 8,  25, 43, 62, 18, 39, 61, 20, 44
};

static const int KECCAK_PILN[24] = {
    10, 7,  11, 17, 18, 3, 5,  16, 8,  21, 24, 4,
    15, 23, 19, 13, 12, 2, 20, 14, 22, 9,  6,  1
};

static void keccak_f1600(uint64_t st[25]) {
    uint64_t bc[5];
    for (int r = 0; r < 24; r++) {
        for (int i = 0; i < 5; i++)
            bc[i] = st[i] ^ st[i + 5] ^ st[i + 10] ^ st[i + 15] ^ st[i + 20];
        for (int i = 0; i < 5; i++) {
            uint64_t t = bc[(i + 4) % 5] ^ rotl64(bc[(i + 1) % 5], 1);
            for (int j = 0; j < 25; j += 5) st[j + i] ^= t;
        }
        uint64_t t = st[1];
        for (int i = 0; i < 24; i++) {
            int j = KECCAK_PILN[i];
            bc[0] = st[j];
            st[j] = rotl64(t, KECCAK_ROTC[i]);
            t = bc[0];
        }
        for (int j = 0; j < 25; j += 5) {
            for (int i = 0; i < 5; i++) bc[i] = st[j + i];
            for (int i = 0; i < 5; i++) st[j + i] ^= (~bc[(i + 1) % 5]) & bc[(i + 2) % 5];
        }
        st[0] ^= KECCAK_RC[r];
    }
}

static void keccak_sponge(size_t rate, uint8_t domain, const uint8_t *in, size_t in_len,
                          uint8_t *out, size_t out_len) {
    uint64_t st[25];
    uint8_t buf[200];
    memset(st, 0, sizeof(st));
    while (in_len >= rate) {
        for (size_t i = 0; i < rate / 8; i++) {
            uint64_t w = 0;
            for (int b = 0; b < 8; b++) w |= (uint64_t)in[i * 8 + b] << (b * 8);
            st[i] ^= w;
        }
        keccak_f1600(st);
        in += rate; in_len -= rate;
    }
    memset(buf, 0, rate);
    if (in_len > 0) memcpy(buf, in, in_len);
    buf[in_len] ^= domain;
    buf[rate - 1] ^= 0x80u;
    for (size_t i = 0; i < rate / 8; i++) {
        uint64_t w = 0;
        for (int b = 0; b < 8; b++) w |= (uint64_t)buf[i * 8 + b] << (b * 8);
        st[i] ^= w;
    }
    while (out_len > 0) {
        keccak_f1600(st);
        size_t take = out_len < rate ? out_len : rate;
        for (size_t i = 0; i < take; i++) {
            out[i] = (uint8_t)(st[i / 8] >> ((i % 8) * 8));
        }
        out += take; out_len -= take;
    }
    ct_memzero(st, sizeof(st));
    ct_memzero(buf, sizeof(buf));
}

void ct_memzero_pub(void *p, size_t n) { ct_memzero(p, n); }

void sha3_256(const uint8_t *in, size_t len, uint8_t out[32]) { keccak_sponge(136, 0x06, in, len, out, 32); }
void sha3_512(const uint8_t *in, size_t len, uint8_t out[64]) { keccak_sponge(72,  0x06, in, len, out, 64); }
void shake128(const uint8_t *in, size_t len, uint8_t *out, size_t out_len) { keccak_sponge(168, 0x1f, in, len, out, out_len); }
void shake256(const uint8_t *in, size_t len, uint8_t *out, size_t out_len) { keccak_sponge(136, 0x1f, in, len, out, out_len); }

void keccak_hex(const uint8_t *in, size_t len, char *hex) {
    static const char *h = "0123456789abcdef";
    for (size_t i = 0; i < len; i++) { hex[i * 2] = h[in[i] >> 4]; hex[i * 2 + 1] = h[in[i] & 15]; }
    hex[len * 2] = '\0';
}
