#ifndef VINEXT_VXS_ARCHETYPE_H
#define VINEXT_VXS_ARCHETYPE_H

/*
 * ViNext v11.0 — archetype (SoA) layouts pinned to L1
 *
 * Structure-of-arrays keeps the hot fields contiguous: a DSP pass walks one
 * array at a time and never touches a cold field.  The capacity is a compile
 * time constant so the whole archetype can live in a static 8 KiB L1 slice.
 */

#include <stdint.h>

#define VXS_SOA_CAP 1024u

typedef struct {
    float    x[VXS_SOA_CAP];
    float    y[VXS_SOA_CAP];
    float    z[VXS_SOA_CAP];
    uint32_t count;
} vxs_archetype_xyz_t;

void   vxs_archetype_pack_xyz(vxs_archetype_xyz_t *out,
                              const float *x, const float *y, const float *z,
                              uint32_t n);
float  vxs_archetype_dot_xyz(const vxs_archetype_xyz_t *a, uint32_t i,
                             float ax, float ay, float az);
/* Bytes a pass over `n` archetype elements touches. */
uint32_t vxs_archetype_bytes_touched(uint32_t n);
/* 1 when the archetype working set fits in the L1 budget. */
int      vxs_archetype_l1_fit(uint32_t n, uint32_t l1_bytes);

#endif /* VINEXT_VXS_ARCHETYPE_H */
