#include "vxs_internal.h"

#include <math.h>
#include <limits.h>

#define VXS_STFT_PI 3.14159265358979323846f
#define VXS_STFT_GAUSSIAN_RADIUS 48u

static float stft_window(size_t n) {
    /* A half-sample-shifted periodic Hann window with a conservative floor.
     * The floor avoids amplifying float roundoff at the two outer samples;
     * inverse OLA divides by the exact same window squared. */
    float w = 0.5f - 0.5f * cosf(2.0f * VXS_STFT_PI * ((float)n + 0.5f) /
                                 (float)VXS_STFT_WINDOW);
    return w < 0.25f ? 0.25f : w;
}

static int16_t stft_pcm(float x) {
    float scaled;
    int32_t rounded;
    if (!isfinite(x)) return 0;
    scaled = x * 32768.0f;
    if (scaled >= 32767.0f) return 32767;
    if (scaled <= -32768.0f) return -32768;
    rounded = (int32_t)(scaled + (scaled >= 0.0f ? 0.5f : -0.5f));
    if (rounded > 32767) rounded = 32767;
    if (rounded < -32768) rounded = -32768;
    return (int16_t)rounded;
}

static void fft1024(float *real, float *imag, int inverse) {
    for (size_t i = 1, j = 0; i < VXS_STFT_WINDOW; i++) {
        size_t bit = VXS_STFT_WINDOW >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) {
            float t = real[i]; real[i] = real[j]; real[j] = t;
            t = imag[i]; imag[i] = imag[j]; imag[j] = t;
        }
    }
    for (size_t len = 2; len <= VXS_STFT_WINDOW; len <<= 1) {
        float angle = (inverse ? 2.0f : -2.0f) * VXS_STFT_PI / (float)len;
        float step_real = cosf(angle);
        float step_imag = sinf(angle);
        size_t half = len / 2u;
        for (size_t start = 0; start < VXS_STFT_WINDOW; start += len) {
            float wr = 1.0f;
            float wi = 0.0f;
            for (size_t j = 0; j < half; j++) {
                size_t a = start + j;
                size_t b = a + half;
                float vr = real[b] * wr - imag[b] * wi;
                float vi = real[b] * wi + imag[b] * wr;
                float ur = real[a];
                float ui = imag[a];
                float next_wr;
                real[a] = ur + vr;
                imag[a] = ui + vi;
                real[b] = ur - vr;
                imag[b] = ui - vi;
                next_wr = wr * step_real - wi * step_imag;
                wi = wr * step_imag + wi * step_real;
                wr = next_wr;
            }
        }
    }
    if (inverse) {
        for (size_t i = 0; i < VXS_STFT_WINDOW; i++) {
            real[i] /= (float)VXS_STFT_WINDOW;
            imag[i] /= (float)VXS_STFT_WINDOW;
        }
    }
}

void vxs_stft_init(vxs_stft_t *stft, uint32_t sample_rate) {
    if (!stft) return;
    if (sample_rate < 8000u || sample_rate > 192000u) sample_rate = 16000u;
    memset(stft, 0, sizeof(*stft));
    stft->sample_rate = sample_rate;
    for (size_t i = 0; i < VXS_STFT_WINDOW; i++) {
        stft->window[i] = stft_window(i);
        stft->synthesis_window[i] = stft->window[i];
    }
    stft->initialized = 1;
}

int vxs_stft_forward(const int16_t *input, size_t samples,
                     vxs_stft_workspace_t *workspace, size_t *frames_out) {
    size_t frames;
    float real[VXS_STFT_WINDOW];
    float imag[VXS_STFT_WINDOW];
    if (frames_out) *frames_out = 0;
    if (!workspace || !frames_out || (!input && samples)) return -1;
    workspace->input_samples = 0;
    workspace->frame_count = 0;
    if (samples == 0) return 0;
    frames = samples / VXS_STFT_HOP + (samples % VXS_STFT_HOP != 0 ? 1u : 0u);
    if (frames == 0 || frames > VXS_STFT_MAX_FRAMES) return -1;
    for (size_t frame = 0; frame < frames; frame++) {
        size_t start = frame * VXS_STFT_HOP;
        for (size_t n = 0; n < VXS_STFT_WINDOW; n++) {
            size_t index = start + n;
            float sample = index < samples ? (float)input[index] / 32768.0f : 0.0f;
            real[n] = sample * stft_window(n);
            imag[n] = 0.0f;
        }
        fft1024(real, imag, 0);
        for (size_t k = 0; k < VXS_STFT_BINS; k++) {
            workspace->real[frame][k] = real[k];
            workspace->imag[frame][k] = imag[k];
        }
    }
    workspace->input_samples = samples;
    workspace->frame_count = frames;
    *frames_out = frames;
    return 0;
}

int vxs_stft_inverse(const vxs_stft_workspace_t *workspace, size_t frames,
                     int16_t *output, size_t capacity, size_t *samples_out) {
    float real[VXS_STFT_WINDOW];
    float imag[VXS_STFT_WINDOW];
    float current[VXS_STFT_WINDOW];
    float tail[VXS_WSOLA_WINDOW];
    float tail_norm[VXS_WSOLA_WINDOW];
    size_t required;
    size_t produced = 0;
    if (samples_out) *samples_out = 0;
    if (!workspace || !samples_out || frames > VXS_STFT_MAX_FRAMES ||
        frames != workspace->frame_count) return -1;
    required = workspace->input_samples;
    if (required > capacity || (!output && required)) return -1;
    if (required == 0) return 0;
    memset(tail, 0, sizeof(tail));
    memset(tail_norm, 0, sizeof(tail_norm));
    for (size_t frame = 0; frame < frames && produced < required; frame++) {
        for (size_t k = 0; k < VXS_STFT_WINDOW; k++) {
            if (k < VXS_STFT_BINS) {
                real[k] = workspace->real[frame][k];
                imag[k] = workspace->imag[frame][k];
            } else {
                real[k] = workspace->real[frame][VXS_STFT_WINDOW - k];
                imag[k] = -workspace->imag[frame][VXS_STFT_WINDOW - k];
            }
        }
        fft1024(real, imag, 1);
        for (size_t n = 0; n < VXS_STFT_WINDOW; n++) {
            float w = stft_window(n);
            current[n] = real[n] * w;
        }
        for (size_t n = 0; n < VXS_STFT_HOP && produced < required; n++) {
            float w = stft_window(n);
            float denominator = w * w;
            float value = current[n];
            if (n < VXS_WSOLA_WINDOW) {
                value += tail[n];
                denominator += tail_norm[n];
            }
            if (denominator > 1.0e-20f) output[produced++] = stft_pcm(value / denominator);
            else output[produced++] = 0;
        }
        for (size_t i = 0; i < VXS_WSOLA_WINDOW; i++) {
            size_t n = VXS_STFT_HOP + i;
            float w = stft_window(n);
            tail[i] = current[n];
            tail_norm[i] = w * w;
        }
    }
    for (size_t i = 0; i < VXS_WSOLA_WINDOW && produced < required; i++) {
        if (tail_norm[i] > 1.0e-20f) output[produced++] = stft_pcm(tail[i] / tail_norm[i]);
        else output[produced++] = 0;
    }
    if (produced != required) return -1;
    *samples_out = produced;
    return 0;
}

static int make_envelope(const vxs_stft_workspace_t *workspace, size_t frames,
                         float envelope[VXS_STFT_BINS]) {
    float average[VXS_STFT_BINS] = {0};
    if (!workspace || !envelope || frames == 0 || frames > VXS_STFT_MAX_FRAMES) return -1;
    for (size_t frame = 0; frame < frames; frame++) {
        for (size_t k = 0; k < VXS_STFT_BINS; k++) {
            float re = workspace->real[frame][k];
            float im = workspace->imag[frame][k];
            float magnitude = sqrtf(re * re + im * im);
            if (!isfinite(magnitude)) return -1;
            average[k] += logf(1.0f + magnitude);
        }
    }
    for (size_t k = 0; k < VXS_STFT_BINS; k++) average[k] /= (float)frames;
    for (size_t k = 0; k < VXS_STFT_BINS; k++) {
        size_t first = k > VXS_STFT_GAUSSIAN_RADIUS ? k - VXS_STFT_GAUSSIAN_RADIUS : 0;
        size_t last = k + VXS_STFT_GAUSSIAN_RADIUS;
        float sum = 0.0f;
        float weight_sum = 0.0f;
        if (last >= VXS_STFT_BINS) last = VXS_STFT_BINS - 1u;
        for (size_t j = first; j <= last; j++) {
            float distance = ((float)k - (float)j) / VXS_STFT_GAUSSIAN_SIGMA;
            float weight = expf(-0.5f * distance * distance);
            sum += average[j] * weight;
            weight_sum += weight;
        }
        envelope[k] = weight_sum > 0.0f ? sum / weight_sum : average[k];
    }
    return 0;
}

int vxs_tone_color_transfer(vxs_stft_t *stft,
                            const int16_t *reference, size_t reference_samples,
                            const int16_t *target, size_t target_samples,
                            float strength, int16_t *output,
                            size_t output_capacity, size_t *samples_out,
                            vxs_stft_workspace_t *workspace) {
    size_t reference_frames = 0;
    size_t target_frames = 0;
    if (samples_out) *samples_out = 0;
    if (!stft || !stft->initialized || !samples_out || !isfinite(strength)) return -1;
    if (strength < 0.0f) strength = 0.0f;
    if (strength > 1.0f) strength = 1.0f;
    /* This branch deliberately does not touch the workspace or any float
     * transform: it is the bit-exact identity contract. */
    if (strength == 0.0f) {
        if (target_samples > output_capacity || (!target && target_samples) ||
            (!output && target_samples)) return -1;
        if (target_samples) memmove(output, target, target_samples * sizeof(*output));
        *samples_out = target_samples;
        return 0;
    }
    if (target_samples == 0) return 0;
    if (reference_samples == 0 || target_samples > output_capacity ||
        (!reference && reference_samples) || (!target && target_samples) ||
        !output || !workspace) return -1;
    if (vxs_stft_forward(reference, reference_samples, workspace, &reference_frames) != 0 ||
        make_envelope(workspace, reference_frames, stft->reference_envelope) != 0) return -1;
    if (vxs_stft_forward(target, target_samples, workspace, &target_frames) != 0 ||
        make_envelope(workspace, target_frames, stft->target_envelope) != 0) return -1;
    for (size_t frame = 0; frame < target_frames; frame++) {
        for (size_t k = 0; k < VXS_STFT_BINS; k++) {
            float ratio = expf((stft->reference_envelope[k] - stft->target_envelope[k]) * strength);
            if (!isfinite(ratio)) return -1;
            if (ratio < 0.0001f) ratio = 0.0001f;
            if (ratio > 10000.0f) ratio = 10000.0f;
            workspace->real[frame][k] *= ratio;
            workspace->imag[frame][k] *= ratio;
        }
    }
    stft->frames = (uint32_t)target_frames;
    return vxs_stft_inverse(workspace, target_frames, output, output_capacity, samples_out);
}
