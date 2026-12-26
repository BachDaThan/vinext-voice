#include "vericode_cert.h"

#include <string.h>

static void put_u32_le(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)v;
    p[1] = (uint8_t)(v >> 8);
    p[2] = (uint8_t)(v >> 16);
    p[3] = (uint8_t)(v >> 24);
}

static uint32_t get_u32_le(const uint8_t *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) |
           ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

static int cert_magic_ok(const uint8_t *c) {
    return c[0] == VC_CERT_MAGIC0 && c[1] == VC_CERT_MAGIC1 &&
           c[2] == VC_CERT_MAGIC2 && c[3] == VC_CERT_MAGIC3;
}

size_t vc_cert_build(const uint8_t *payload, size_t payload_len, uint8_t status,
                     const uint8_t *proof, size_t proof_len,
                     const slh_sk_t *sk, uint8_t *out, size_t cap) {
    if (!out || cap < VC_CERT_HEADER_BYTES + SLH_SIG_BYTES) return 0;
    if (proof_len > VC_CERT_MAX_PROOF) return 0;
    if (payload_len > 0 && !payload) return 0;
    if (!sk) return 0;
    if (payload_len > UINT32_MAX) return 0;

    uint8_t *h = out;
    memset(h, 0, VC_CERT_HEADER_BYTES);
    h[0] = VC_CERT_MAGIC0; h[1] = VC_CERT_MAGIC1;
    h[2] = VC_CERT_MAGIC2; h[3] = VC_CERT_MAGIC3;
    h[4] = VC_CERT_VERSION;
    h[5] = proof_len ? VC_CERT_FLAG_PROOF : 0u;
    h[6] = status;
    h[7] = 0;
    put_u32_le(h + 8, (uint32_t)payload_len);
    sha3_256(payload ? payload : (const uint8_t *)"", payload_len, h + 12);
    put_u32_le(h + 44, (uint32_t)proof_len);
    if (proof_len) memcpy(h + 48, proof, proof_len);

    slh_sig_t sig;
    if (slh_sign(sk, NULL, h, VC_CERT_HEADER_BYTES + proof_len, &sig) != 0) return 0;
    memcpy(h + VC_CERT_HEADER_BYTES + proof_len, sig.raw, SLH_SIG_BYTES);
    return VC_CERT_HEADER_BYTES + proof_len + SLH_SIG_BYTES;
}

int vc_cert_parse(const uint8_t *cert, size_t cert_len, vc_cert_t *out) {
    if (!cert || !out || cert_len < VC_CERT_HEADER_BYTES + SLH_SIG_BYTES) return -1;
    if (!cert_magic_ok(cert)) return -1;
    if (cert[4] != VC_CERT_VERSION) return -1;
    uint32_t payload_len = get_u32_le(cert + 8);
    uint32_t proof_len = get_u32_le(cert + 44);
    if (proof_len > VC_CERT_MAX_PROOF) return -1;
    if (VC_CERT_HEADER_BYTES + proof_len + SLH_SIG_BYTES != cert_len) return -1;
    if (payload_len > 0 && payload_len > cert_len) {
        /* payload itself is not part of the certificate; nothing to check */
    }
    out->version = cert[4];
    out->flags = cert[5];
    out->status = cert[6];
    out->reserved = cert[7];
    out->payload_len = payload_len;
    memcpy(out->payload_digest, cert + 12, 32);
    out->proof_len = proof_len;
    if (proof_len) memcpy(out->proof, cert + 48, proof_len);
    return 0;
}

int vc_cert_verify(const uint8_t *payload, size_t payload_len,
                   const uint8_t *cert, size_t cert_len, const slh_pk_t *pk) {
    vc_cert_t parsed;
    if (vc_cert_parse(cert, cert_len, &parsed) != 0) return -1;
    if (!pk) return -1;
    if (payload_len != parsed.payload_len) return 0;
    uint8_t digest[32];
    sha3_256(payload ? payload : (const uint8_t *)"", payload_len, digest);
    if (memcmp(digest, parsed.payload_digest, 32) != 0) return 0;
    slh_sig_t sig;
    memcpy(sig.raw, cert + VC_CERT_HEADER_BYTES + parsed.proof_len, SLH_SIG_BYTES);
    if (slh_verify(pk, cert, VC_CERT_HEADER_BYTES + parsed.proof_len, &sig) != 1) return 0;
    return 1;
}

size_t vc_cert_attach(const uint8_t *payload, size_t payload_len,
                      const uint8_t *cert, size_t cert_len,
                      uint8_t *out, size_t cap) {
    if (!out || payload_len + cert_len > cap) return 0;
    if (payload_len && !payload) return 0;
    if (cert_len && !cert) return 0;
    if (payload_len) memcpy(out, payload, payload_len);
    if (cert_len) memcpy(out + payload_len, cert, cert_len);
    return payload_len + cert_len;
}

long vc_cert_find(const uint8_t *blob, size_t blob_len, size_t *cert_len_out) {
    if (!blob || blob_len < VC_CERT_HEADER_BYTES + SLH_SIG_BYTES) return -1;
    size_t search_start = blob_len - (VC_CERT_HEADER_BYTES + SLH_SIG_BYTES);
    /* The certificate may carry up to VC_CERT_MAX_PROOF proof bytes. */
    size_t span = VC_CERT_MAX_PROOF + 8u;
    if (search_start > span) search_start -= span;
    else search_start = 0;
    for (size_t i = search_start; i + VC_CERT_HEADER_BYTES + SLH_SIG_BYTES <= blob_len; i++) {
        if (!cert_magic_ok(blob + i)) continue;
        uint32_t proof_len = get_u32_le(blob + i + 44);
        if (proof_len > VC_CERT_MAX_PROOF) continue;
        size_t total = VC_CERT_HEADER_BYTES + proof_len + SLH_SIG_BYTES;
        if (i + total != blob_len) continue;
        if (cert_len_out) *cert_len_out = total;
        return (long)i;
    }
    return -1;
}
