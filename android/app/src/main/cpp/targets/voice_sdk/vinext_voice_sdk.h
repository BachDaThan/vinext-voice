#ifndef VINEXT_VOICE_SDK_H
#define VINEXT_VOICE_SDK_H

/*
 * ViNext v10.6 native voice SDK — C11, caller-owned memory, no heap on hot paths.
 *
 * The SDK is deliberately split into small deterministic kernels.  All buffers
 * are supplied by the caller; no function in this header allocates or opens a
 * file.  The shared-library build is provided by scripts/build_voice_sdk.sh.
 */

#include "../../ai_train/ai_train.h"
#include "../../security/security.h"
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define VXS_VERSION_MAJOR 10
#define VXS_VERSION_MINOR 6
#define VXS_VOICE_PACK_COUNT 14u
#define VXS_MAX_CHARACTERS 32u
#define VXS_NO_CHARACTER ((uint32_t)VXS_MAX_CHARACTERS)
#define VXS_MAX_SEGMENTS 64u
#define VXS_CHARACTER_NAME_MAX 32u
#define VXS_TEXT_CHUNK_CODEPOINTS 120u
#define VXS_CACHE_HEADER_BYTES 16u
#define VXS_LZ77_SCRATCH_BYTES 65536u
#define VXS_STFT_WINDOW 1024u
#define VXS_STFT_HOP 768u
#define VXS_STFT_BINS (VXS_STFT_WINDOW / 2u + 1u)
#define VXS_STFT_MAX_FRAMES 192u
#define VXS_STFT_GAUSSIAN_SIGMA 16.0f
#define VXS_WSOLA_WINDOW 256u
#define VXS_WSOLA_HOP 128u
#define VXS_WSOLA_SEARCH 32u
#define VXS_WSOLA_QUEUE 8192u
#define VXS_FX_FLUSH_SAMPLES 2048u

typedef enum {
    VXS_SEGMENT_NARRATION = 0,
    VXS_SEGMENT_DIALOGUE = 1,
    VXS_SEGMENT_THOUGHT = 2,
    VXS_SEGMENT_SYSTEM = 3
} vxs_segment_kind_t;

typedef struct {
    vxs_segment_kind_t kind;
    size_t offset;                 /* byte offset in the original UTF-8 input */
    size_t length;                 /* byte length, never splits a UTF-8 scalar */
    uint32_t character_id;         /* VXS_MAX_CHARACTERS means unassigned */
    uint8_t voice_pack;            /* 0..13 */
} vxs_segment_t;

typedef struct {
    char name[VXS_CHARACTER_NAME_MAX];
    hdc_vec_t voice;               /* 2048-bit HDC, bundled across utterances */
    uint32_t utterances;
    uint8_t active;
    uint8_t voice_pack;            /* fixed for this character in the session */
} vxs_character_t;

typedef struct {
    vxs_character_t characters[VXS_MAX_CHARACTERS];
    size_t character_count;
    uint32_t next_character;
    uint32_t last_character;
    uint64_t session_id;
    uint64_t routed_segments;
} vxs_router_t;

void vxs_router_init(vxs_router_t *router, uint64_t session_id);
/* Route a complete UTF-8 passage.  Segments point into `text`; no copy is made.
 * Supported forms are narration, "..." / - ... dialogue, (...) thought and
 * [...] system notification.  Explicit `Name:` prefixes keep voice identity
 * stable for the rest of the session. */
int vxs_router_route(vxs_router_t *router, const char *text, size_t length,
                     vxs_segment_t *out, size_t capacity, size_t *count_out);
/* Enroll/lookup a character explicitly (useful for JNI speaker metadata). */
int vxs_router_character(vxs_router_t *router, const char *name,
                         uint32_t *id_out);
int vxs_router_voice_pack(const vxs_router_t *router, uint32_t character_id,
                          vxs_segment_kind_t kind, const char *text,
                          size_t length);
const char *vxs_voice_pack_name(uint8_t pack);

/* ---- Vietnamese normalizer and authenticated lexicon deltas ---- */

#define VXS_LEXICON_MAX_ENTRIES 64u
#define VXS_LEXICON_KEY_MAX 48u
#define VXS_LEXICON_VALUE_MAX 96u

typedef struct {
    uint16_t key_length;
    uint16_t value_length;
    char key[VXS_LEXICON_KEY_MAX];
    char value[VXS_LEXICON_VALUE_MAX];
} vxs_lexicon_entry_t;

typedef struct {
    vxs_lexicon_entry_t entries[VXS_LEXICON_MAX_ENTRIES];
    size_t count;
} vxs_lexicon_t;

void vxs_lexicon_init(vxs_lexicon_t *lexicon);
/* VNDELTA memory format: VXV1, u32 count, length-prefixed UTF-8 key/value
 * records, then a 17,088-byte SLH-DSA-SHAKE-128f signature over all preceding
 * bytes.  Verification is fail-closed; no unsigned patch is applied. */
int vxs_lexicon_load_vndelta(vxs_lexicon_t *lexicon, const uint8_t *delta,
                             size_t length, const slh_pk_t *public_key);
int vxs_lexicon_sign_vndelta(const vxs_lexicon_t *lexicon, const slh_sk_t *secret,
                             uint8_t *out, size_t capacity, size_t *length_out);
/* Normalize decimal numbers, Roman chapter numbers, common units and
 * abbreviations.  Output is bounded UTF-8 and is never silently truncated. */
int vxs_normalize_vietnamese(const char *input, size_t length,
                             char *out, size_t capacity, size_t *length_out);
int vxs_normalize_with_lexicon(const vxs_lexicon_t *lexicon,
                               const char *input, size_t length,
                               char *out, size_t capacity, size_t *length_out);
/* Normalize into caller-owned storage and invoke a callback for chunks of at
 * most 120 Unicode scalars.  The callback may retain no pointer after returning. */
typedef int (*vxs_text_chunk_callback)(const char *text, size_t length, void *ctx);
int vxs_normalize_chunks(const char *input, size_t length,
                         char *normalized, size_t capacity,
                         vxs_text_chunk_callback callback, void *ctx);

/* ---- Thermal/battery governor (JNI-ready scalar ABI) ---- */

typedef struct {
    double kp, ki, kd;
    double target_temp_c;
    double dt_sec;
    double integral;
    double previous_temp_c;
    uint64_t steps;
    uint8_t initialized;
} vxs_thermal_governor_t;

typedef struct {
    uint32_t recommended_threads;
    uint32_t cooldown_ms;
    uint8_t throttled;
    float frequency_scale;
} vxs_thermal_decision_t;

void vxs_thermal_init(vxs_thermal_governor_t *governor, double target_temp_c);
/* dt_sec is the actual JNI sample interval.  NaN/Inf and invalid battery
 * readings fail closed to a conservative one-thread/cooldown decision. */
int vxs_thermal_update(vxs_thermal_governor_t *governor,
                       double battery_temp_c, double battery_pct, double dt_sec,
                       vxs_thermal_decision_t *decision);

/* ---- Zero-allocation PCM cache codecs ---- */

typedef enum {
    VXS_CODEC_AUTO = 0,
    VXS_CODEC_ADPCM4 = 1,
    VXS_CODEC_LZ77 = 2,
    VXS_CODEC_RANS = 3,
    VXS_CODEC_LZ77_RANS = 4
} vxs_codec_mode_t;

typedef struct {
    int32_t predictor;
    int32_t index;
} vxs_adpcm_t;

void vxs_adpcm_init(vxs_adpcm_t *state, int16_t predictor, int index);
/* Raw IMA ADPCM helpers.  Encoding returns bytes written, or zero if the
 * output capacity is insufficient.  Decoding returns samples written. */
size_t vxs_adpcm_encode(vxs_adpcm_t *state, const int16_t *pcm, size_t samples,
                        uint8_t *out, size_t capacity);
size_t vxs_adpcm_decode(vxs_adpcm_t *state, const uint8_t *in, size_t bytes,
                        int16_t *pcm, size_t capacity);

/* Cache envelope: VX | version/mode | flags | raw_samples | payload_bytes |
 * crc32(payload), 16 bytes total.  ADPCM is explicitly lossy; LZ77/RANS modes
 * are lossless.  `scratch` is caller-owned and is only required by LZ77/RANS
 * modes.  No malloc/calloc/realloc is used. */
size_t vxs_cache_compress(vxs_codec_mode_t mode, const int16_t *pcm,
                          size_t samples, uint8_t *out, size_t out_capacity,
                          uint8_t *scratch, size_t scratch_capacity);
/* Upper bound on caller scratch needed for compression/decompression.  Zero
 * means the mode needs no scratch (ADPCM). */
size_t vxs_cache_scratch_required(vxs_codec_mode_t mode, size_t samples);
int vxs_cache_decompress(const uint8_t *in, size_t in_length,
                         int16_t *pcm, size_t pcm_capacity,
                         size_t *samples_out, uint8_t *scratch,
                         size_t scratch_capacity);

/* ---- Stateful streaming voice FX ---- */

typedef struct {
    float b0, b1, b2, a1, a2;
    float x1, x2, y1, y2;
} vxs_biquad_t;

typedef struct {
    float buffer[2048];
    uint32_t position;
    uint32_t delay;
    float feedback;
    float damp;
    float state;
} vxs_comb_t;

typedef struct {
    float buffer[512];
    uint32_t position;
    uint32_t delay;
    float feedback;
} vxs_allpass_t;

typedef struct {
    vxs_comb_t comb[4];
    vxs_allpass_t allpass[2];
    float wet;
} vxs_schroeder_reverb_t;

typedef struct {
    int16_t history[VXS_WSOLA_QUEUE];       /* pending analysis ring */
    uint32_t history_position;              /* read index */
    uint32_t history_write;
    uint32_t history_count;
    uint32_t history_actual;                /* excludes flush zero padding */
    int16_t output_queue[VXS_WSOLA_QUEUE];
    uint32_t output_read;
    uint32_t output_write;
    uint32_t output_count;
    uint64_t input_samples;
    uint64_t next_analysis;
    uint64_t output_samples;
    float previous_tail[VXS_WSOLA_WINDOW];
    uint32_t previous_tail_length;
    float rate;
    uint8_t enabled;
    uint8_t flush_done;
} vxs_wsola_t;

typedef struct {
    uint32_t sample_rate;
    vxs_biquad_t tone;
    vxs_biquad_t radio_highpass;
    vxs_biquad_t radio_lowpass;
    vxs_schroeder_reverb_t reverb;
    vxs_wsola_t wsola;
    float reverb_mix;
    float radio_drive;
    uint8_t reverb_enabled;
    uint8_t radio_enabled;
    uint8_t tone_enabled;
    uint8_t stream_ended;
    uint8_t flush_active;
    uint32_t flush_remaining;
} vxs_voice_fx_t;

void vxs_fx_init(vxs_voice_fx_t *fx, uint32_t sample_rate);
void vxs_fx_set_reverb(vxs_voice_fx_t *fx, float mix);
void vxs_fx_set_tone(vxs_voice_fx_t *fx, uint8_t enabled, float cutoff_hz);
void vxs_fx_set_radio(vxs_voice_fx_t *fx, uint8_t enabled, float drive);
void vxs_fx_set_wsola(vxs_voice_fx_t *fx, float rate);
/* Process one arbitrary-sized block.  State, including delay lines and WSOLA
 * look-ahead, is retained between calls.  Output capacity must be at least
 * `frames * 2 + 512`; the return value is the produced sample count. */
size_t vxs_fx_process(vxs_voice_fx_t *fx, const int16_t *input,
                      int16_t *output, size_t frames, size_t output_capacity);
/* Drain WSOLA/reverb tail.  Returns produced samples or zero when drained. */
size_t vxs_fx_flush(vxs_voice_fx_t *fx, int16_t *output, size_t capacity);

/* ---- STFT/ISTFT spectral-envelope tone-color transfer ---- */

/* Caller-owned complex spectral workspace (about 789 KiB for 192 frames). */
typedef struct {
    float real[VXS_STFT_MAX_FRAMES][VXS_STFT_BINS];
    float imag[VXS_STFT_MAX_FRAMES][VXS_STFT_BINS];
    size_t input_samples;
    size_t frame_count;
} vxs_stft_workspace_t;

typedef struct {
    uint32_t sample_rate;
    float window[VXS_STFT_WINDOW];
    float synthesis_window[VXS_STFT_WINDOW];
    float reference_envelope[VXS_STFT_BINS];
    float target_envelope[VXS_STFT_BINS];
    uint32_t frames;
    uint8_t initialized;
} vxs_stft_t;

void vxs_stft_init(vxs_stft_t *stft, uint32_t sample_rate);
/* Forward/inverse STFT with 1024-sample window and 768-sample hop.  The
 * inverse uses overlap-add normalization and is bit-stable across block
 * boundaries when the same complete input is supplied. */
int vxs_stft_forward(const int16_t *input, size_t samples,
                     vxs_stft_workspace_t *workspace, size_t *frames_out);
int vxs_stft_inverse(const vxs_stft_workspace_t *workspace, size_t frames,
                     int16_t *output, size_t capacity, size_t *samples_out);
/* OpenVoice-style spectral envelope transfer: Gaussian smoothing sigma=16
 * bins, reference/target log-magnitude envelopes, phase preservation and
 * ISTFT.  strength=0 is an exact PCM copy and does not require a workspace. */
int vxs_tone_color_transfer(vxs_stft_t *stft,
                            const int16_t *reference, size_t reference_samples,
                            const int16_t *target, size_t target_samples,
                            float strength, int16_t *output,
                            size_t output_capacity, size_t *samples_out,
                            vxs_stft_workspace_t *workspace);

#ifdef __cplusplus
}
#endif

#endif /* VINEXT_VOICE_SDK_H */
