#ifndef VINEXT_VERICODE_CERT_H
#define VINEXT_VERICODE_CERT_H

/*
 * ViNext v11.0 — Proof-Carrying VeriCode binary certificates
 *
 * A certificate is a self-describing header followed by a FIPS 205
 * SLH-DSA-SHAKE-128f signature over that header.  The header commits to the
 * payload (SHA3-256), the SMT proof text produced by the Vericoding engine and
 * the proof status.  A caller can verify a .so / .vndelta / capsule payload
 * before it is loaded; verification is fail-closed (any mismatch -> 0).
 *
 * Layout (little-endian):
 *   0  4   magic "VNVC"
 *   4  1   version (1)
 *   5  1   flags (bit0: SMT proof present)
 *   6  1   status (VC_PROVED / VC_GUARDED / ...)
 *   7  1   reserved (0)
 *   8  4   payload_len
 *   12 32  SHA3-256(payload)
 *   44 4   proof_len
 *   48 N   proof text
 *   48+N 17088 SLH-DSA signature
 */

#include "security/security.h"
#include <stddef.h>
#include <stdint.h>

#define VC_CERT_MAGIC0      'V'
#define VC_CERT_MAGIC1      'N'
#define VC_CERT_MAGIC2      'V'
#define VC_CERT_MAGIC3      'C'
#define VC_CERT_VERSION     1
#define VC_CERT_HEADER_BYTES 48
#define VC_CERT_FLAG_PROOF  0x01u
#define VC_CERT_MAX_PROOF   256

typedef struct {
    uint8_t  version;
    uint8_t  flags;
    uint8_t  status;
    uint8_t  reserved;
    uint32_t payload_len;
    uint8_t  payload_digest[32];
    uint32_t proof_len;
    uint8_t  proof[VC_CERT_MAX_PROOF];
} vc_cert_t;

/* Build a signed certificate.  Returns the total length (48 + proof_len +
 * SLH_SIG_BYTES) or 0 on invalid input / overflow. */
size_t vc_cert_build(const uint8_t *payload, size_t payload_len, uint8_t status,
                     const uint8_t *proof, size_t proof_len,
                     const slh_sk_t *sk, uint8_t *out, size_t cap);

/* Parse without verifying; returns 0 when well-formed, -1 otherwise. */
int   vc_cert_parse(const uint8_t *cert, size_t cert_len, vc_cert_t *out);

/* Verify payload + certificate against a public key.
 * 1 = valid, 0 = invalid (tampered / bad signature / wrong payload), -1 = malformed. */
int   vc_cert_verify(const uint8_t *payload, size_t payload_len,
                     const uint8_t *cert, size_t cert_len, const slh_pk_t *pk);

/* Concatenate payload || certificate.  Returns total length or 0. */
size_t vc_cert_attach(const uint8_t *payload, size_t payload_len,
                      const uint8_t *cert, size_t cert_len,
                      uint8_t *out, size_t cap);

/* Locate a trailing certificate inside an attached blob.
 * Returns the certificate offset (>=0) and its length, or -1 when absent. */
long  vc_cert_find(const uint8_t *blob, size_t blob_len, size_t *cert_len_out);

#endif /* VINEXT_VERICODE_CERT_H */
