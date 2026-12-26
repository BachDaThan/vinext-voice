#ifndef VINEXT_VXS_DEADBAND_H
#define VINEXT_VXS_DEADBAND_H

/*
 * ViNext v11.0 — Static Dead-Band Elision
 *
 * DSP windows are frequently padded with digital silence at both ends.  The
 * clipper finds the first and last sample whose magnitude exceeds a static
 * threshold and reports the interior half-open range; the DSP loop then touches
 * only that range.  This is a pure pointer/length adjustment: no copy, no
 * allocation, and the caller keeps the original buffer.
 */

#include <stddef.h>
#include <stdint.h>

/* Returns the interior length and writes [start,end).  When every sample is
 * inside the dead-band the range is empty (start == end == n). */
size_t vxs_deadband_clip(const float *in, size_t n, float threshold,
                         size_t *start_out, size_t *end_out);

size_t vxs_deadband_clip_i16(const int16_t *in, size_t n, int32_t threshold,
                             size_t *start_out, size_t *end_out);

/* Copy the interior into caller storage.  Returns samples written. */
size_t vxs_deadband_apply(const float *in, size_t n, float threshold,
                          float *out, size_t capacity);

#endif /* VINEXT_VXS_DEADBAND_H */
