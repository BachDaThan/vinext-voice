#include "vxs_internal.h"
#include "vxs_specialize.h"

#include <math.h>
#include <limits.h>

#define VXS_PI 3.14159265358979323846f
#define VXS_WSOLA_REQUIRED (VXS_WSOLA_WINDOW + 2u * VXS_WSOLA_SEARCH)
#define VXS_QUEUE_MASK (VXS_WSOLA_QUEUE - 1u)

static int16_t float_to_pcm(float x) {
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

static void biquad_lowpass(vxs_biquad_t *b, uint32_t sample_rate, float cutoff) {
    float w0;
    float alpha;
    float c;
    float a0;
    if (cutoff < 20.0f) cutoff = 20.0f;
    if (cutoff > (float)sample_rate * 0.45f) cutoff = (float)sample_rate * 0.45f;
    w0 = 2.0f * VXS_PI * cutoff / (float)sample_rate;
    c = cosf(w0);
    alpha = sinf(w0) / (2.0f * 0.70710678118654752f);
    a0 = 1.0f + alpha;
    b->b0 = ((1.0f - c) * 0.5f) / a0;
    b->b1 = (1.0f - c) / a0;
    b->b2 = b->b0;
    b->a1 = (-2.0f * c) / a0;
    b->a2 = (1.0f - alpha) / a0;
    b->x1 = b->x2 = b->y1 = b->y2 = 0.0f;
}

static void biquad_highpass(vxs_biquad_t *b, uint32_t sample_rate, float cutoff) {
    float w0;
    float alpha;
    float c;
    float a0;
    if (cutoff < 20.0f) cutoff = 20.0f;
    if (cutoff > (float)sample_rate * 0.45f) cutoff = (float)sample_rate * 0.45f;
    w0 = 2.0f * VXS_PI * cutoff / (float)sample_rate;
    c = cosf(w0);
    alpha = sinf(w0) / (2.0f * 0.70710678118654752f);
    a0 = 1.0f + alpha;
    b->b0 = ((1.0f + c) * 0.5f) / a0;
    b->b1 = -(1.0f + c) / a0;
    b->b2 = b->b0;
    b->a1 = (-2.0f * c) / a0;
    b->a2 = (1.0f - alpha) / a0;
    b->x1 = b->x2 = b->y1 = b->y2 = 0.0f;
}

static float biquad_process(vxs_biquad_t *b, float x) {
    float y = b->b0 * x + b->b1 * b->x1 + b->b2 * b->x2 -
              b->a1 * b->y1 - b->a2 * b->y2;
    b->x2 = b->x1;
    b->x1 = x;
    b->y2 = b->y1;
    b->y1 = y;
    if (!isfinite(y)) {
        b->x1 = b->x2 = b->y1 = b->y2 = 0.0f;
        return 0.0f;
    }
    return y;
}

static uint32_t scaled_delay(uint32_t base, uint32_t sample_rate, uint32_t cap) {
    uint64_t d = ((uint64_t)base * sample_rate) / 44100u;
    if (d == 0) d = 1;
    if (d >= cap) d = cap - 1u;
    return (uint32_t)d;
}

static void reverb_init(vxs_schroeder_reverb_t *r, uint32_t sample_rate) {
    static const uint32_t comb_delays[4] = { 1116u, 1188u, 1277u, 1356u };
    static const uint32_t allpass_delays[2] = { 556u, 441u };
    memset(r, 0, sizeof(*r));
    for (size_t i = 0; i < 4; i++) {
        uint32_t delay = scaled_delay(comb_delays[i], sample_rate, 2048u);
        r->comb[i].feedback = 0.77f;
        r->comb[i].damp = 0.20f;
        r->comb[i].position = 0;
        r->comb[i].delay = delay;
    }
    for (size_t i = 0; i < 2; i++) {
        uint32_t delay = scaled_delay(allpass_delays[i], sample_rate, 512u);
        r->allpass[i].feedback = 0.50f;
        r->allpass[i].position = 0;
        r->allpass[i].delay = delay;
    }
}

static float comb_process(vxs_comb_t *c, float x) {
    uint32_t write = (c->position + c->delay) & 2047u;
    float delayed = c->buffer[c->position];
    float stored;
    c->state = delayed * (1.0f - c->damp) + c->state * c->damp;
    stored = x + c->state * c->feedback;
    c->buffer[write] = isfinite(stored) ? stored : 0.0f;
    c->position = (c->position + 1u) & 2047u;
    return delayed;
}

static float allpass_process(vxs_allpass_t *a, float x) {
    uint32_t write = (a->position + a->delay) & 511u;
    float delayed = a->buffer[a->position];
    float y = delayed - x;
    float stored = x + delayed * a->feedback;
    a->buffer[write] = isfinite(stored) ? stored : 0.0f;
    a->position = (a->position + 1u) & 511u;
    return y;
}

static float reverb_process(vxs_schroeder_reverb_t *r, float x) {
    float sum = 0.0f;
    for (size_t i = 0; i < 4; i++) sum += comb_process(&r->comb[i], x);
    sum *= 0.25f;
    sum = allpass_process(&r->allpass[0], sum);
    sum = allpass_process(&r->allpass[1], sum);
    return isfinite(sum) ? sum : 0.0f;
}

static void wsola_reset(vxs_wsola_t *w, float rate) {
    memset(w, 0, sizeof(*w));
    w->rate = rate;
    w->enabled = fabsf(rate - 1.0f) > 0.000001f ? 1u : 0u;
}

static int wsola_append(vxs_wsola_t *w, int16_t sample, int actual) {
    if (w->history_count >= VXS_WSOLA_QUEUE) return -1;
    w->history[w->history_write] = sample;
    w->history_write = (w->history_write + 1u) & VXS_QUEUE_MASK;
    w->history_count++;
    if (actual) {
        w->history_actual++;
        w->input_samples++;
    }
    return 0;
}

static int16_t wsola_at(const vxs_wsola_t *w, uint32_t relative) {
    return w->history[(w->history_position + relative) & VXS_QUEUE_MASK];
}

static void wsola_consume(vxs_wsola_t *w, uint32_t count) {
    for (uint32_t i = 0; i < count && w->history_count; i++) {
        w->history_position = (w->history_position + 1u) & VXS_QUEUE_MASK;
        w->history_count--;
        if (w->history_actual) w->history_actual--;
    }
}

static int wsola_output_push(vxs_wsola_t *w, int16_t sample) {
    if (w->output_count >= VXS_WSOLA_QUEUE) return -1;
    w->output_queue[w->output_write] = sample;
    w->output_write = (w->output_write + 1u) & VXS_QUEUE_MASK;
    w->output_count++;
    return 0;
}

static int wsola_output_pop(vxs_wsola_t *w, int16_t *sample) {
    if (!w->output_count || !sample) return -1;
    *sample = w->output_queue[w->output_read];
    w->output_read = (w->output_read + 1u) & VXS_QUEUE_MASK;
    w->output_count--;
    return 0;
}

/* Generate one 256-sample analysis window.  The best nearby offset minimizes
 * squared error against the preceding overlap; the overlap is crossfaded before
 * it enters the synthesis queue.  This is WSOLA, not a full-utterance render. */
static size_t wsola_generate_one(vxs_voice_fx_t *fx) {
    vxs_wsola_t *w = &fx->wsola;
    uint32_t best = VXS_WSOLA_SEARCH;
    uint32_t synth;
    uint32_t overlap;
    uint32_t previous;
    float generated[VXS_WSOLA_WINDOW];
    uint64_t best_score = UINT64_MAX;
    if (w->history_count < VXS_WSOLA_REQUIRED || w->output_count > VXS_WSOLA_QUEUE - VXS_WSOLA_WINDOW)
        return 0;
    if (w->previous_tail_length) {
        uint32_t n = w->previous_tail_length < VXS_WSOLA_HOP ? w->previous_tail_length : VXS_WSOLA_HOP;
        for (uint32_t candidate = 0; candidate <= 2u * VXS_WSOLA_SEARCH; candidate++) {
            uint64_t score = 0;
            if (candidate + VXS_WSOLA_WINDOW > w->history_count) continue;
            for (uint32_t i = 0; i < n; i++) {
                int64_t d = (int64_t)wsola_at(w, candidate + i) - (int64_t)w->previous_tail[i];
                score += (uint64_t)(d * d);
                if (score >= best_score) break;
            }
            if (score < best_score) {
                best_score = score;
                best = candidate;
            }
        }
    }
    synth = (uint32_t)((float)VXS_WSOLA_HOP * w->rate + 0.5f);
    if (synth < 1u) synth = 1u;
    if (synth > VXS_WSOLA_WINDOW) synth = VXS_WSOLA_WINDOW;
    overlap = synth < VXS_WSOLA_HOP ? synth : VXS_WSOLA_HOP;
    previous = w->previous_tail_length < overlap ? w->previous_tail_length : overlap;
    for (uint32_t i = 0; i < synth; i++) {
        float current = (float)wsola_at(w, best + i);
        float value = current;
        if (i < previous) {
            float t = (float)(i + 1u) / (float)(previous + 1u);
            value = w->previous_tail[i] * (1.0f - t) + current * t;
        }
        generated[i] = value;
        if (wsola_output_push(w, float_to_pcm(value / 32768.0f)) != 0) return 0;
    }
    w->previous_tail_length = overlap;
    for (uint32_t i = 0; i < overlap; i++) w->previous_tail[i] = generated[synth - overlap + i];
    wsola_consume(w, VXS_WSOLA_HOP);
    w->next_analysis += VXS_WSOLA_HOP;
    w->output_samples += synth;
    return synth;
}

static int16_t fx_process_sample(vxs_voice_fx_t *fx, int16_t sample) {
    float x = (float)sample / 32768.0f;
    if (fx->radio_enabled) {
        x = biquad_process(&fx->radio_highpass, x);
        x = x / (1.0f + fabsf(x) * fx->radio_drive);
        x = biquad_process(&fx->radio_lowpass, x);
    }
    if (fx->tone_enabled) x = biquad_process(&fx->tone, x);
    if (fx->reverb_enabled) {
        float dry = x;
        float wet = reverb_process(&fx->reverb, x);
        x = dry * (1.0f - fx->reverb_mix) + wet * fx->reverb_mix;
    }
    return float_to_pcm(x);
}

static size_t drain_wsola(vxs_voice_fx_t *fx, int16_t *output, size_t capacity) {
    size_t produced = 0;
    int16_t sample;
    while (produced < capacity && wsola_output_pop(&fx->wsola, &sample) == 0) {
        output[produced++] = fx_process_sample(fx, sample);
    }
    return produced;
}

/* v11.0 @specialize: the tone cutoff is sample_rate * 0.45.  For the common
 * 24 kHz rate the specialized helper folds the constant to 10800.0f at
 * compile time, while the generic path stays for arbitrary rates.  Both paths
 * produce identical biquad coefficients. */
static float tone_cutoff_for_rate(uint32_t sample_rate) {
    if (sample_rate == 24000u) return vxs_tone_cutoff_24000(24000.0f);
    return (float)sample_rate * 0.45f;
}

void vxs_fx_init(vxs_voice_fx_t *fx, uint32_t sample_rate) {
    if (!fx) return;
    if (sample_rate < 8000u || sample_rate > 192000u) sample_rate = 16000u;
    memset(fx, 0, sizeof(*fx));
    fx->sample_rate = sample_rate;
    fx->radio_drive = 1.0f;
    biquad_lowpass(&fx->tone, sample_rate, tone_cutoff_for_rate(sample_rate));
    biquad_highpass(&fx->radio_highpass, sample_rate, 300.0f);
    biquad_lowpass(&fx->radio_lowpass, sample_rate, 3400.0f);
    reverb_init(&fx->reverb, sample_rate);
    wsola_reset(&fx->wsola, 1.0f);
}

void vxs_fx_set_reverb(vxs_voice_fx_t *fx, float mix) {
    if (!fx || !isfinite(mix)) return;
    if (mix < 0.0f) mix = 0.0f;
    if (mix > 1.0f) mix = 1.0f;
    fx->reverb_mix = mix;
    fx->reverb_enabled = mix > 0.0f ? 1u : 0u;
}

void vxs_fx_set_tone(vxs_voice_fx_t *fx, uint8_t enabled, float cutoff_hz) {
    if (!fx || !isfinite(cutoff_hz)) return;
    fx->tone_enabled = enabled ? 1u : 0u;
    biquad_lowpass(&fx->tone, fx->sample_rate, cutoff_hz);
}

void vxs_fx_set_radio(vxs_voice_fx_t *fx, uint8_t enabled, float drive) {
    if (!fx || !isfinite(drive)) return;
    if (drive < 0.0f) drive = 0.0f;
    if (drive > 8.0f) drive = 8.0f;
    fx->radio_enabled = enabled ? 1u : 0u;
    fx->radio_drive = drive;
}

void vxs_fx_set_wsola(vxs_voice_fx_t *fx, float rate) {
    if (!fx || !isfinite(rate)) return;
    if (rate < 0.5f) rate = 0.5f;
    if (rate > 2.0f) rate = 2.0f;
    wsola_reset(&fx->wsola, rate);
    fx->stream_ended = 0;
    fx->flush_active = 0;
    fx->flush_remaining = 0;
}

size_t vxs_fx_process(vxs_voice_fx_t *fx, const int16_t *input,
                      int16_t *output, size_t frames, size_t output_capacity) {
    size_t ip = 0;
    size_t op = 0;
    if (!fx || fx->stream_ended || (!input && frames) || (!output && output_capacity)) return 0;
    if (frames == 0) return 0;
    if (!fx->wsola.enabled) {
        if (output_capacity < frames || !output) return 0;
        for (size_t i = 0; i < frames; i++) output[i] = fx_process_sample(fx, input[i]);
        return frames;
    }
    if (frames > (SIZE_MAX - 512u) / 2u || output_capacity < frames * 2u + 512u || !output) return 0;
    while (ip < frames) {
        if (fx->wsola.history_count >= VXS_WSOLA_QUEUE) {
            op += drain_wsola(fx, output + op, output_capacity - op);
            while (fx->wsola.history_count >= VXS_WSOLA_REQUIRED &&
                   fx->wsola.output_count <= VXS_WSOLA_QUEUE - VXS_WSOLA_WINDOW) {
                if (!wsola_generate_one(fx)) break;
            }
            op += drain_wsola(fx, output + op, output_capacity - op);
            continue;
        }
        if (wsola_append(&fx->wsola, input[ip++], 1) != 0) break;
        while (fx->wsola.history_count >= VXS_WSOLA_REQUIRED &&
               fx->wsola.output_count <= VXS_WSOLA_QUEUE - VXS_WSOLA_WINDOW) {
            if (!wsola_generate_one(fx)) break;
        }
        op += drain_wsola(fx, output + op, output_capacity - op);
        if (op == output_capacity && ip < frames) break;
    }
    op += drain_wsola(fx, output + op, output_capacity - op);
    return op;
}

size_t vxs_fx_flush(vxs_voice_fx_t *fx, int16_t *output, size_t capacity) {
    size_t op = 0;
    if (!fx || (!output && capacity) || fx->stream_ended || capacity == 0) return 0;
    if (fx->wsola.enabled && !fx->wsola.flush_done) {
        while (fx->wsola.history_actual) {
            while (fx->wsola.history_count < VXS_WSOLA_REQUIRED) {
                if (wsola_append(&fx->wsola, 0, 0) != 0) return op;
            }
            if (fx->wsola.output_count > VXS_WSOLA_QUEUE - VXS_WSOLA_WINDOW) {
                op += drain_wsola(fx, output + op, capacity - op);
                if (op == capacity) return op;
            }
            if (!wsola_generate_one(fx)) return op;
            op += drain_wsola(fx, output + op, capacity - op);
            if (op == capacity) return op;
        }
        fx->wsola.history_position = fx->wsola.history_write;
        fx->wsola.history_count = 0;
        fx->wsola.history_actual = 0;
        fx->wsola.flush_done = 1;
    }
    op += drain_wsola(fx, output + op, capacity - op);
    if (op == capacity && capacity != 0) return op;
    if (!fx->flush_active) {
        fx->flush_active = 1;
        fx->flush_remaining = (fx->reverb_enabled || fx->radio_enabled || fx->tone_enabled)
                                  ? VXS_FX_FLUSH_SAMPLES : 0u;
    }
    while (fx->flush_remaining && op < capacity) {
        output[op++] = fx_process_sample(fx, 0);
        fx->flush_remaining--;
    }
    if (!fx->flush_remaining) {
        fx->flush_active = 0;
        fx->stream_ended = 1;
    }
    return op;
}
