#include "vxs_deadband.h"

#include <math.h>

static float fabsf_local(float x) { return x < 0.0f ? -x : x; }

size_t vxs_deadband_clip(const float *in, size_t n, float threshold,
                         size_t *start_out, size_t *end_out) {
    if (start_out) *start_out = n;
    if (end_out) *end_out = n;
    if (!in || n == 0 || !(threshold >= 0.0f)) return 0;
    size_t start = 0;
    while (start < n && fabsf_local(in[start]) <= threshold) start++;
    size_t end = n;
    while (end > start && fabsf_local(in[end - 1]) <= threshold) end--;
    if (start_out) *start_out = start;
    if (end_out) *end_out = end;
    return end - start;
}

size_t vxs_deadband_clip_i16(const int16_t *in, size_t n, int32_t threshold,
                             size_t *start_out, size_t *end_out) {
    if (start_out) *start_out = n;
    if (end_out) *end_out = n;
    if (!in || n == 0 || threshold < 0) return 0;
    size_t start = 0;
    while (start < n && (in[start] < 0 ? -(int32_t)in[start] : (int32_t)in[start]) <= threshold) start++;
    size_t end = n;
    while (end > start && (in[end - 1] < 0 ? -(int32_t)in[end - 1] : (int32_t)in[end - 1]) <= threshold) end--;
    if (start_out) *start_out = start;
    if (end_out) *end_out = end;
    return end - start;
}

size_t vxs_deadband_apply(const float *in, size_t n, float threshold,
                          float *out, size_t capacity) {
    size_t start = 0, end = 0;
    size_t len = vxs_deadband_clip(in, n, threshold, &start, &end);
    if (len > capacity) return 0; /* fail-closed: never truncate silently */
    for (size_t i = 0; i < len; i++) out[i] = in[start + i];
    return len;
}
