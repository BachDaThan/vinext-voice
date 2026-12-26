#include "vxs_archetype.h"

#include "vxs_branchless.h"

#include <string.h>

void vxs_archetype_pack_xyz(vxs_archetype_xyz_t *out,
                            const float *x, const float *y, const float *z,
                            uint32_t n) {
    if (!out) return;
    memset(out, 0, sizeof(*out));
    if (n > VXS_SOA_CAP) n = VXS_SOA_CAP;
    if (x) memcpy(out->x, x, (size_t)n * sizeof(float));
    if (y) memcpy(out->y, y, (size_t)n * sizeof(float));
    if (z) memcpy(out->z, z, (size_t)n * sizeof(float));
    out->count = n;
}

float vxs_archetype_dot_xyz(const vxs_archetype_xyz_t *a, uint32_t i,
                            float ax, float ay, float az) {
    if (!a || i >= a->count) return 0.0f;
    return a->x[i] * ax + a->y[i] * ay + a->z[i] * az;
}

uint32_t vxs_archetype_bytes_touched(uint32_t n) {
    return n * (uint32_t)(3u * sizeof(float));
}

int vxs_archetype_l1_fit(uint32_t n, uint32_t l1_bytes) {
    uint32_t budget = l1_bytes ? l1_bytes : VXS_L1_CACHE_BYTES;
    return vxs_archetype_bytes_touched(n) <= budget;
}
