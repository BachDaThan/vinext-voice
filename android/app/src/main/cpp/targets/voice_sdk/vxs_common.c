#include "vxs_internal.h"
#include <math.h>

uint32_t vxs_load32_le(const uint8_t *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) |
           ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

void vxs_store32_le(uint8_t *p, uint32_t value) {
    p[0] = (uint8_t)value;
    p[1] = (uint8_t)(value >> 8);
    p[2] = (uint8_t)(value >> 16);
    p[3] = (uint8_t)(value >> 24);
}

uint64_t vxs_fnv1a(const uint8_t *data, size_t length) {
    uint64_t h = 0xcbf29ce484222325ULL;
    for (size_t i = 0; i < length; i++) {
        h ^= data[i];
        h *= 1099511628211ULL;
    }
    return h;
}

/* Strict UTF-8 decoder: rejects overlong forms, surrogates and values above
 * U+10FFFF.  The returned length is always within the supplied buffer. */
int vxs_utf8_scalar(const uint8_t *data, size_t length, size_t *scalar_length) {
    if (!data || length == 0 || !scalar_length) return 0;
    uint8_t c = data[0];
    size_t n = 0;
    uint32_t cp = 0;
    if (c < 0x80u) { n = 1; cp = c; }
    else if (c >= 0xc2u && c <= 0xdfu) {
        n = 2; cp = c & 0x1fu;
        if (length < 2 || (data[1] & 0xc0u) != 0x80u) return 0;
        cp = (cp << 6) | (data[1] & 0x3fu);
    } else if (c >= 0xe0u && c <= 0xefu) {
        n = 3;
        if (length < 3 || (data[1] & 0xc0u) != 0x80u ||
            (data[2] & 0xc0u) != 0x80u) return 0;
        cp = ((uint32_t)(c & 0x0fu) << 12) |
             ((uint32_t)(data[1] & 0x3fu) << 6) | (data[2] & 0x3fu);
        if (cp < 0x800u || (cp >= 0xd800u && cp <= 0xdfffu)) return 0;
    } else if (c >= 0xf0u && c <= 0xf4u) {
        n = 4;
        if (length < 4 || (data[1] & 0xc0u) != 0x80u ||
            (data[2] & 0xc0u) != 0x80u || (data[3] & 0xc0u) != 0x80u) return 0;
        cp = ((uint32_t)(c & 0x07u) << 18) |
             ((uint32_t)(data[1] & 0x3fu) << 12) |
             ((uint32_t)(data[2] & 0x3fu) << 6) | (data[3] & 0x3fu);
        if (cp < 0x10000u || cp > 0x10ffffu) return 0;
    } else return 0;
    if (n == 2 && cp < 0x80u) return 0;
    *scalar_length = n;
    return 1;
}

int vxs_utf8_validate(const uint8_t *data, size_t length) {
    if (!data && length != 0) return 0;
    size_t p = 0;
    while (p < length) {
        size_t n = 0;
        if (!vxs_utf8_scalar(data + p, length - p, &n)) return 0;
        p += n;
    }
    return 1;
}

void vxs_hdc_from_bytes(hdc_vec_t *out, const uint8_t *data, size_t length,
                        uint64_t domain) {
    uint64_t seed = vxs_fnv1a(data, length) ^ domain;
    hdc_random(out, seed);
}

uint32_t vxs_crc32_bytes(const uint8_t *data, size_t length) {
    return crc32_ieee(data, length);
}

int vxs_is_finite_double(double value) {
    return isfinite(value) != 0;
}
