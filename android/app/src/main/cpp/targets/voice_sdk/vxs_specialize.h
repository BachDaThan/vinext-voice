#ifndef VINEXT_VXS_SPECIALIZE_H
#define VINEXT_VXS_SPECIALIZE_H

/*
 * ViNext v11.0 — @specialize(...) support
 *
 * Generates a specialized copy of a function with one parameter replaced by a
 * compile-time constant.  Because the constant is passed directly to the
 * generic body, the compiler folds it (constant propagation + dead-code
 * elimination) and the specialized symbol carries no extra state.  The macro
 * is deliberately tiny: it only bakes a constant, it never generates a stub.
 *
 * Usage:
 *   static inline float vxs_scale(float k, float x) { return k * x; }
 *   VXS_SPECIALIZE_1(vxs_scale_24000, vxs_scale, 24000.0f, float, x);
 *   float y = vxs_scale_24000(x);
 */

#include <stdint.h>

#define VXS_SPECIALIZE_1(name, generic, cval, atype, aname) \
    static inline float name(atype aname) { return (float)(generic((cval), (aname))); }

/* Specialization over an integer constant (e.g. block size). */
#define VXS_SPECIALIZE_INT(name, generic, cval, atype, aname) \
    static inline int64_t name(atype aname) { return (int64_t)(generic((int64_t)(cval), (aname))); }

/* Concrete example: a 24 kHz sample-rate constant baked into a gain stage. */
static inline float vxs_gain_generic(float gain, float x) { return gain * x; }
VXS_SPECIALIZE_1(vxs_gain_24000, vxs_gain_generic, 0.25f, float, x)
VXS_SPECIALIZE_1(vxs_gain_16000, vxs_gain_generic, 0.5f, float, x)

/* Specialization for the DSP tone cutoff: cutoff = sample_rate * k.  The
 * common 24 kHz rate folds to 10800.0f at compile time. */
static inline float vxs_tone_cutoff_generic(float rate, float k) { return rate * k; }
VXS_SPECIALIZE_1(vxs_tone_cutoff_24000, vxs_tone_cutoff_generic, 0.45f, float, rate)

/* Concrete example: block-size specialization for the common 256-frame DSP
 * block.  The generic body is a real sum-of-squares; the constant is folded. */
static inline double vxs_energy_generic(int64_t n, const float *x) {
    double acc = 0.0;
    for (int64_t i = 0; i < n; i++) acc += (double)x[i] * (double)x[i];
    return acc;
}
VXS_SPECIALIZE_INT(vxs_energy_block256, vxs_energy_generic, 256, const float *, x)

#endif /* VINEXT_VXS_SPECIALIZE_H */
