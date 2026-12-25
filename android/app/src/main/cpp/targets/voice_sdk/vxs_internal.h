#ifndef VINEXT_VOICE_SDK_INTERNAL_H
#define VINEXT_VOICE_SDK_INTERNAL_H

#include "vinext_voice_sdk.h"
#include <string.h>

uint32_t vxs_load32_le(const uint8_t *p);
void vxs_store32_le(uint8_t *p, uint32_t value);
uint64_t vxs_fnv1a(const uint8_t *data, size_t length);
int vxs_utf8_scalar(const uint8_t *data, size_t length, size_t *scalar_length);
int vxs_utf8_validate(const uint8_t *data, size_t length);
void vxs_hdc_from_bytes(hdc_vec_t *out, const uint8_t *data, size_t length,
                        uint64_t domain);
uint32_t vxs_crc32_bytes(const uint8_t *data, size_t length);
int vxs_is_finite_double(double value);

#endif
