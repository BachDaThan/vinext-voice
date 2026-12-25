#include "vxs_internal.h"

#include <limits.h>

#define VXS_RANS_BITS 12u
#define VXS_RANS_SCALE (1u << VXS_RANS_BITS)
#define VXS_RANS_L (1u << 23)
#define VXS_LZ_WINDOW 4095u
#define VXS_LZ_MAX_MATCH 18u
#define VXS_LZ_BUCKETS 4096u
#define VXS_LZ_CANDIDATES 4u
#define VXS_RANS_TMP_EXTRA 64u

static const int8_t ADPCM_INDEX[16] = {
    -1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8
};
static const int16_t ADPCM_STEP[89] = {
    7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31,
    34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143,
    157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544,
    598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878,
    2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894,
    6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818,
    18500, 20350, 22385, 24623, 27086, 29794, 32767
};

static int16_t clamp_pcm(int32_t x) {
    if (x > 32767) return 32767;
    if (x < -32768) return -32768;
    return (int16_t)x;
}

void vxs_adpcm_init(vxs_adpcm_t *state, int16_t predictor, int index) {
    if (!state) return;
    state->predictor = predictor;
    state->index = index < 0 ? 0 : (index > 88 ? 88 : index);
}

static uint8_t adpcm_encode_nibble(vxs_adpcm_t *state, int16_t sample) {
    int32_t step = ADPCM_STEP[state->index];
    int32_t diff = (int32_t)sample - state->predictor;
    uint8_t nibble = 0;
    if (diff < 0) {
        nibble = 8;
        diff = -diff;
    }
    int32_t vpdiff = step >> 3;
    if (diff >= step) {
        nibble |= 4;
        diff -= step;
        vpdiff += step;
    }
    step >>= 1;
    if (diff >= step) {
        nibble |= 2;
        diff -= step;
        vpdiff += step;
    }
    step >>= 1;
    if (diff >= step) {
        nibble |= 1;
        vpdiff += step;
    }
    state->predictor = clamp_pcm(state->predictor + ((nibble & 8) ? -vpdiff : vpdiff));
    state->index += ADPCM_INDEX[nibble];
    if (state->index < 0) state->index = 0;
    if (state->index > 88) state->index = 88;
    return nibble;
}

static int16_t adpcm_decode_nibble(vxs_adpcm_t *state, uint8_t nibble) {
    int32_t step;
    int32_t vpdiff;
    nibble &= 15u;
    step = ADPCM_STEP[state->index];
    vpdiff = step >> 3;
    if (nibble & 4) vpdiff += step;
    if (nibble & 2) vpdiff += step >> 1;
    if (nibble & 1) vpdiff += step >> 2;
    state->predictor = clamp_pcm(state->predictor + ((nibble & 8) ? -vpdiff : vpdiff));
    state->index += ADPCM_INDEX[nibble];
    if (state->index < 0) state->index = 0;
    if (state->index > 88) state->index = 88;
    return (int16_t)state->predictor;
}

size_t vxs_adpcm_encode(vxs_adpcm_t *state, const int16_t *pcm, size_t samples,
                        uint8_t *out, size_t capacity) {
    size_t needed;
    size_t w = 0;
    if (!state || (!pcm && samples) || (!out && capacity) || samples > SIZE_MAX - 1u) return 0;
    needed = (samples + 1u) / 2u;
    if (capacity < needed || (needed && !out)) return 0;
    for (size_t i = 0; i < samples; i += 2) {
        uint8_t lo = adpcm_encode_nibble(state, pcm[i]);
        uint8_t hi = (i + 1 < samples) ? adpcm_encode_nibble(state, pcm[i + 1]) : 0;
        out[w++] = (uint8_t)(lo | (uint8_t)(hi << 4));
    }
    return w;
}

size_t vxs_adpcm_decode(vxs_adpcm_t *state, const uint8_t *in, size_t bytes,
                        int16_t *pcm, size_t capacity) {
    size_t w = 0;
    if (!state || (!in && bytes) || (!pcm && capacity)) return 0;
    for (size_t i = 0; i < bytes && w < capacity; i++) {
        pcm[w++] = adpcm_decode_nibble(state, in[i] & 15u);
        if (w < capacity) pcm[w++] = adpcm_decode_nibble(state, in[i] >> 4);
    }
    return w;
}

static int put_byte(uint8_t *out, size_t capacity, size_t *position, uint8_t value) {
    if (*position >= capacity) return -1;
    out[(*position)++] = value;
    return 0;
}

static int put_sample_le(uint8_t *out, size_t capacity, size_t *position, int16_t value) {
    uint16_t v = (uint16_t)value;
    if (put_byte(out, capacity, position, (uint8_t)v) != 0 ||
        put_byte(out, capacity, position, (uint8_t)(v >> 8)) != 0) return -1;
    return 0;
}

static uint32_t table_get(const uint8_t *scratch, uint32_t index) {
    return vxs_load32_le(scratch + (size_t)index * 4u);
}

static void table_put(uint8_t *scratch, uint32_t index, uint32_t value) {
    vxs_store32_le(scratch + (size_t)index * 4u, value);
}

static uint32_t lz_hash(const int16_t *pcm, size_t position) {
    uint32_t a = (uint16_t)pcm[position];
    uint32_t b = (uint16_t)pcm[position + 1];
    uint32_t c = (uint16_t)pcm[position + 2];
    return (a * 33u + b * 17u + c * 11u) & (VXS_LZ_BUCKETS - 1u);
}

static void lz_touch(uint8_t *scratch, const int16_t *pcm, size_t samples,
                     size_t position) {
    uint32_t bucket;
    if (position + 2u >= samples) return;
    bucket = lz_hash(pcm, position) * VXS_LZ_CANDIDATES;
    for (uint32_t j = VXS_LZ_CANDIDATES - 1u; j > 0; j--) {
        table_put(scratch, bucket + j, table_get(scratch, bucket + j - 1u));
    }
    table_put(scratch, bucket, (uint32_t)position + 1u);
}

static size_t lz_best_match(const int16_t *pcm, size_t samples, size_t position,
                            const uint8_t *scratch, size_t *distance_out) {
    uint32_t bucket;
    size_t max_len;
    size_t best_len = 0;
    size_t best_distance = 0;
    if (position + 2u >= samples) return 0;
    bucket = lz_hash(pcm, position) * VXS_LZ_CANDIDATES;
    max_len = samples - position;
    if (max_len > VXS_LZ_MAX_MATCH) max_len = VXS_LZ_MAX_MATCH;
    for (uint32_t j = 0; j < VXS_LZ_CANDIDATES; j++) {
        uint32_t encoded = table_get(scratch, bucket + j);
        size_t candidate;
        size_t len = 0;
        if (!encoded) continue;
        candidate = (size_t)encoded - 1u;
        if (candidate >= position || position - candidate > VXS_LZ_WINDOW) continue;
        while (len < max_len && pcm[candidate + len] == pcm[position + len]) len++;
        if (len > best_len) {
            best_len = len;
            best_distance = position - candidate;
            if (len == max_len) break;
        }
    }
    if (best_len < 3) return 0;
    *distance_out = best_distance;
    return best_len;
}

static size_t lz77_compress_samples(const int16_t *pcm, size_t samples,
                                    uint8_t *out, size_t capacity,
                                    uint8_t *scratch) {
    size_t ip = 0;
    size_t op = 0;
    if (!pcm || !out || !scratch || samples == 0 || samples > UINT32_MAX) return 0;
    memset(scratch, 0, VXS_LZ77_SCRATCH_BYTES);
    while (ip < samples) {
        size_t flag_position = op;
        uint8_t flags = 0;
        if (put_byte(out, capacity, &op, 0) != 0) return 0;
        for (unsigned bit = 0; bit < 8 && ip < samples; bit++) {
            size_t distance = 0;
            size_t match = lz_best_match(pcm, samples, ip, scratch, &distance);
            if (match >= 3) {
                uint16_t token;
                flags |= (uint8_t)(1u << bit);
                token = (uint16_t)(((distance - 1u) & 0xfffu) |
                                   (((match - 3u) & 0xfu) << 12));
                if (put_byte(out, capacity, &op, (uint8_t)token) != 0 ||
                    put_byte(out, capacity, &op, (uint8_t)(token >> 8)) != 0) return 0;
                for (size_t k = 0; k < match; k++) lz_touch(scratch, pcm, samples, ip + k);
                ip += match;
            } else {
                if (put_sample_le(out, capacity, &op, pcm[ip]) != 0) return 0;
                lz_touch(scratch, pcm, samples, ip);
                ip++;
            }
        }
        out[flag_position] = flags;
    }
    return op;
}

static size_t lz77_decompress_samples(const uint8_t *in, size_t in_length,
                                      int16_t *out, size_t samples) {
    size_t ip = 0;
    size_t op = 0;
    if (!in || !out || in_length == 0) return 0;
    while (op < samples) {
        uint8_t flags;
        unsigned consumed = 0;
        if (ip >= in_length) return 0;
        flags = in[ip++];
        for (unsigned bit = 0; bit < 8 && op < samples; bit++) {
            consumed = bit + 1u;
            if (flags & (1u << bit)) {
                uint16_t token;
                size_t distance;
                size_t len;
                if (in_length - ip < 2u) return 0;
                token = (uint16_t)(in[ip] | ((uint16_t)in[ip + 1] << 8));
                ip += 2;
                distance = (token & 0xfffu) + 1u;
                len = (token >> 12) + 3u;
                if (distance > op || len > samples - op) return 0;
                for (size_t k = 0; k < len; k++) out[op + k] = out[op - distance + k];
                op += len;
            } else {
                uint16_t v;
                if (in_length - ip < 2u) return 0;
                v = (uint16_t)(in[ip] | ((uint16_t)in[ip + 1] << 8));
                ip += 2;
                out[op++] = (int16_t)v;
            }
        }
        if (op == samples && consumed < 8u &&
            (flags & (uint8_t)(0xffu << consumed)) != 0) return 0;
    }
    return ip == in_length ? op : 0;
}

static void normalize_freqs(const uint32_t raw[256], size_t total, uint16_t freq[256]) {
    uint32_t sum = 0;
    uint32_t max_raw = 0;
    int max_symbol = 0;
    memset(freq, 0, 256u * sizeof(uint16_t));
    if (total == 0) return;
    for (int i = 0; i < 256; i++) {
        if (raw[i]) {
            uint32_t f = (uint32_t)(((uint64_t)raw[i] * VXS_RANS_SCALE) / total);
            if (!f) f = 1;
            freq[i] = (uint16_t)f;
            sum += f;
            if (raw[i] > max_raw) {
                max_raw = raw[i];
                max_symbol = i;
            }
        }
    }
    while (sum < VXS_RANS_SCALE) {
        int best = -1;
        uint32_t best_raw = 0;
        for (int i = 0; i < 256; i++) {
            if (raw[i] && raw[i] >= best_raw) {
                best = i;
                best_raw = raw[i];
            }
        }
        if (best < 0) break;
        freq[best]++;
        sum++;
        if (best == max_symbol && sum >= VXS_RANS_SCALE) break;
    }
    while (sum > VXS_RANS_SCALE) {
        int best = -1;
        uint16_t best_freq = 1;
        for (int i = 0; i < 256; i++) {
            if (freq[i] > best_freq) {
                best = i;
                best_freq = freq[i];
            }
        }
        if (best < 0) break;
        freq[best]--;
        sum--;
    }
}

static size_t rans_compress_zero(const uint8_t *in, size_t length,
                                 uint8_t *out, size_t capacity,
                                 uint8_t *tmp, size_t tmp_capacity) {
    uint32_t raw[256] = {0};
    uint16_t freq[256];
    uint32_t cumulative[256];
    size_t header;
    size_t ptr;
    size_t body;
    size_t p;
    uint32_t state = VXS_RANS_L;
    int symbols = 0;
    if (!in || !out || !tmp || length == 0 || length > UINT32_MAX ||
        tmp_capacity < length * 2u + VXS_RANS_TMP_EXTRA || capacity < 7u) return 0;
    for (size_t i = 0; i < length; i++) raw[in[i]]++;
    normalize_freqs(raw, length, freq);
    {
        uint32_t cumulative_value = 0;
        for (int i = 0; i < 256; i++) {
            cumulative[i] = cumulative_value;
            cumulative_value += freq[i];
            if (freq[i]) symbols++;
        }
        if (cumulative_value != VXS_RANS_SCALE) return 0;
    }
    header = 7u + (size_t)symbols * 3u + 4u;
    ptr = tmp_capacity;
    for (size_t i = length; i-- > 0;) {
        uint8_t symbol = in[i];
        uint32_t f = freq[symbol];
        uint32_t start = cumulative[symbol];
        uint64_t x_max = ((uint64_t)(VXS_RANS_L >> VXS_RANS_BITS) << 8) * f;
        while ((uint64_t)state >= x_max) {
            if (ptr == 0) goto raw_fallback;
            tmp[--ptr] = (uint8_t)state;
            state >>= 8;
        }
        {
            uint64_t next = (((uint64_t)state / f) << VXS_RANS_BITS) +
                            ((uint64_t)state % f) + start;
            if (next > UINT32_MAX) goto raw_fallback;
            state = (uint32_t)next;
        }
    }
    body = tmp_capacity - ptr;
    if (header + body <= 5u + length && header + body <= capacity) {
        out[0] = 1;
        vxs_store32_le(out + 1, (uint32_t)length);
        out[5] = (uint8_t)symbols;
        out[6] = (uint8_t)(symbols >> 8);
        p = 7;
        for (int i = 0; i < 256; i++) {
            if (freq[i]) {
                out[p++] = (uint8_t)i;
                out[p++] = (uint8_t)freq[i];
                out[p++] = (uint8_t)(freq[i] >> 8);
            }
        }
        vxs_store32_le(out + p, state);
        p += 4;
        memcpy(out + p, tmp + ptr, body);
        return p + body;
    }
raw_fallback:
    if (length > SIZE_MAX - 5u || capacity < length + 5u) return 0;
    out[0] = 0;
    vxs_store32_le(out + 1, (uint32_t)length);
    memcpy(out + 5, in, length);
    return length + 5u;
}

static size_t rans_decompress_zero(const uint8_t *in, size_t in_length,
                                   uint8_t *out, size_t output_capacity) {
    uint8_t mode;
    uint32_t original;
    unsigned symbols;
    size_t p;
    uint16_t freq[256] = {0};
    uint32_t cumulative[256] = {0};
    uint8_t seen[256] = {0};
    uint8_t lut[VXS_RANS_SCALE];
    uint32_t cumulative_value = 0;
    uint32_t state;
    if (!in || !out || in_length < 5u) return 0;
    mode = in[0];
    original = vxs_load32_le(in + 1);
    if (original > output_capacity) return 0;
    if (mode == 0) {
        if ((size_t)original + 5u != in_length) return 0;
        if (original) memcpy(out, in + 5, original);
        return original;
    }
    if (mode != 1 || in_length < 11u) return 0;
    symbols = (unsigned)(in[5] | ((unsigned)in[6] << 8));
    if (symbols == 0 || symbols > 256u) return 0;
    p = 7;
    if (p > in_length || in_length - p < (size_t)symbols * 3u + 4u) return 0;
    for (unsigned i = 0; i < symbols; i++) {
        uint8_t symbol = in[p++];
        uint16_t f = (uint16_t)(in[p] | ((uint16_t)in[p + 1] << 8));
        p += 2;
        if (seen[symbol] || !f) return 0;
        seen[symbol] = 1;
        freq[symbol] = f;
    }
    for (int i = 0; i < 256; i++) {
        cumulative[i] = cumulative_value;
        for (uint32_t k = 0; k < freq[i] && cumulative_value < VXS_RANS_SCALE; k++) {
            lut[cumulative_value++] = (uint8_t)i;
        }
    }
    if (cumulative_value != VXS_RANS_SCALE) return 0;
    state = vxs_load32_le(in + p);
    p += 4;
    if (state < VXS_RANS_L) return 0;
    for (uint32_t i = 0; i < original; i++) {
        uint32_t slot = state & (VXS_RANS_SCALE - 1u);
        uint8_t symbol = lut[slot];
        uint64_t next;
        if (!freq[symbol]) return 0;
        out[i] = symbol;
        next = (uint64_t)freq[symbol] * (state >> VXS_RANS_BITS) + slot - cumulative[symbol];
        if (next > UINT32_MAX) return 0;
        state = (uint32_t)next;
        while (state < VXS_RANS_L && p < in_length) state = (state << 8) | in[p++];
    }
    return p == in_length ? original : 0;
}

static int cache_header(uint8_t *out, size_t capacity, vxs_codec_mode_t mode,
                        size_t samples, size_t payload, uint32_t crc, int lossy) {
    if (!out || capacity < VXS_CACHE_HEADER_BYTES || samples > UINT32_MAX ||
        payload > UINT32_MAX) return -1;
    /* Compact VX envelope: magic(2), version/mode(1), flags(1),
     * raw_samples(4), payload_bytes(4), crc32(4) = 16 bytes. */
    out[0] = 'V';
    out[1] = 'X';
    out[2] = (uint8_t)(0x10u | (uint8_t)mode);
    out[3] = lossy ? 1u : 0u;
    vxs_store32_le(out + 4, (uint32_t)samples);
    vxs_store32_le(out + 8, (uint32_t)payload);
    vxs_store32_le(out + 12, crc);
    return 0;
}

static int samples_to_bytes(const int16_t *pcm, size_t samples,
                            uint8_t *bytes, size_t capacity) {
    if (samples > SIZE_MAX / 2u || capacity < samples * 2u || (!pcm && samples) ||
        (!bytes && samples)) return -1;
    for (size_t i = 0; i < samples; i++) {
        uint16_t v = (uint16_t)pcm[i];
        bytes[i * 2] = (uint8_t)v;
        bytes[i * 2 + 1] = (uint8_t)(v >> 8);
    }
    return 0;
}

static int bytes_to_samples(const uint8_t *bytes, size_t samples,
                            int16_t *pcm, size_t capacity) {
    if (samples > capacity || (!bytes && samples) || (!pcm && samples)) return -1;
    for (size_t i = 0; i < samples; i++) {
        uint16_t v = (uint16_t)(bytes[i * 2] | ((uint16_t)bytes[i * 2 + 1] << 8));
        pcm[i] = (int16_t)v;
    }
    return 0;
}

static size_t lz_buffer_capacity(size_t samples) {
    if (samples > (SIZE_MAX - 1024u) / 3u) return 0;
    return samples * 3u + 1024u;
}

size_t vxs_cache_scratch_required(vxs_codec_mode_t mode, size_t samples) {
    size_t raw;
    size_t lz;
    if (samples > SIZE_MAX / 2u) return 0;
    raw = samples * 2u;
    switch (mode) {
    case VXS_CODEC_ADPCM4:
        return 0;
    case VXS_CODEC_LZ77:
        return VXS_LZ77_SCRATCH_BYTES;
    case VXS_CODEC_RANS:
        if (raw > (SIZE_MAX - VXS_RANS_TMP_EXTRA) / 3u) return 0;
        return raw + raw * 2u + VXS_RANS_TMP_EXTRA;
    case VXS_CODEC_LZ77_RANS:
        lz = lz_buffer_capacity(samples);
        if (!lz || lz > (SIZE_MAX - VXS_LZ77_SCRATCH_BYTES - VXS_RANS_TMP_EXTRA) / 3u) return 0;
        return VXS_LZ77_SCRATCH_BYTES + lz * 3u + VXS_RANS_TMP_EXTRA;
    case VXS_CODEC_AUTO:
        return vxs_cache_scratch_required(VXS_CODEC_LZ77_RANS, samples);
    default:
        return 0;
    }
}

size_t vxs_cache_compress(vxs_codec_mode_t mode, const int16_t *pcm,
                          size_t samples, uint8_t *out, size_t out_capacity,
                          uint8_t *scratch, size_t scratch_capacity) {
    uint8_t *payload;
    size_t payload_capacity;
    size_t payload_length = 0;
    size_t required;
    uint32_t crc;
    int lossy = 0;
    if ((!pcm && samples) || !out || out_capacity < VXS_CACHE_HEADER_BYTES ||
        samples > UINT32_MAX || mode < VXS_CODEC_ADPCM4 || mode > VXS_CODEC_LZ77_RANS) {
        if (mode == VXS_CODEC_AUTO) mode = VXS_CODEC_LZ77_RANS;
        else return 0;
    }
    if (samples == 0) {
        if (cache_header(out, out_capacity, mode, 0, 0, 0, mode == VXS_CODEC_ADPCM4) != 0) return 0;
        return VXS_CACHE_HEADER_BYTES;
    }
    required = vxs_cache_scratch_required(mode, samples);
    if (mode != VXS_CODEC_ADPCM4 &&
        (required == 0 || !scratch || scratch_capacity < required)) return 0;
    payload = out + VXS_CACHE_HEADER_BYTES;
    payload_capacity = out_capacity - VXS_CACHE_HEADER_BYTES;
    if (mode == VXS_CODEC_ADPCM4) {
        vxs_adpcm_t state;
        vxs_adpcm_init(&state, 0, 0);
        payload_length = vxs_adpcm_encode(&state, pcm, samples, payload, payload_capacity);
        if (!payload_length) return 0;
        crc = vxs_crc32_bytes(payload, payload_length);
        lossy = 1;
    } else if (mode == VXS_CODEC_LZ77) {
        payload_length = lz77_compress_samples(pcm, samples, payload, payload_capacity, scratch);
        if (!payload_length) return 0;
        crc = vxs_crc32_bytes(payload, payload_length);
    } else if (mode == VXS_CODEC_RANS) {
        size_t raw = samples * 2u;
        if (samples_to_bytes(pcm, samples, scratch, raw) != 0) return 0;
        payload_length = rans_compress_zero(scratch, raw, payload, payload_capacity,
                                             scratch + raw, scratch_capacity - raw);
        if (!payload_length) return 0;
        crc = vxs_crc32_bytes(payload, payload_length);
    } else {
        size_t lz_capacity = lz_buffer_capacity(samples);
        uint8_t *lz_buffer;
        uint8_t *tmp;
        size_t lz_length;
        size_t tmp_capacity;
        if (!lz_capacity) return 0;
        lz_buffer = scratch + VXS_LZ77_SCRATCH_BYTES;
        tmp = lz_buffer + lz_capacity;
        tmp_capacity = scratch_capacity - VXS_LZ77_SCRATCH_BYTES - lz_capacity;
        lz_length = lz77_compress_samples(pcm, samples, lz_buffer, lz_capacity, scratch);
        if (!lz_length) return 0;
        payload_length = rans_compress_zero(lz_buffer, lz_length, payload, payload_capacity,
                                             tmp, tmp_capacity);
        if (!payload_length) return 0;
        crc = vxs_crc32_bytes(payload, payload_length);
    }
    if (cache_header(out, out_capacity, mode, samples, payload_length, crc, lossy) != 0) return 0;
    return VXS_CACHE_HEADER_BYTES + payload_length;
}

int vxs_cache_decompress(const uint8_t *in, size_t in_length,
                         int16_t *pcm, size_t pcm_capacity,
                         size_t *samples_out, uint8_t *scratch,
                         size_t scratch_capacity) {
    vxs_codec_mode_t mode;
    size_t samples;
    size_t payload_length;
    uint32_t expected_crc;
    const uint8_t *payload;
    if (samples_out) *samples_out = 0;
    if (!in || !samples_out || in_length < VXS_CACHE_HEADER_BYTES ||
        memcmp(in, "VX", 2) != 0 || (in[2] >> 4) != 1) return -1;
    mode = (vxs_codec_mode_t)(in[2] & 0x0fu);
    if (mode < VXS_CODEC_ADPCM4 || mode > VXS_CODEC_LZ77_RANS) return -1;
    samples = vxs_load32_le(in + 4);
    payload_length = vxs_load32_le(in + 8);
    expected_crc = vxs_load32_le(in + 12);
    if (samples > pcm_capacity || payload_length != in_length - VXS_CACHE_HEADER_BYTES ||
        (in[3] & ~1u) != 0 || ((mode == VXS_CODEC_ADPCM4) != ((in[3] & 1u) != 0))) return -1;
    if (samples == 0) {
        if (payload_length != 0 || expected_crc != 0) return -1;
        return 0;
    }
    payload = in + VXS_CACHE_HEADER_BYTES;
    if (vxs_crc32_bytes(payload, payload_length) != expected_crc) return -1;
    if (mode == VXS_CODEC_ADPCM4) {
        vxs_adpcm_t state;
        size_t decoded;
        if (payload_length != (samples + 1u) / 2u) return -1;
        vxs_adpcm_init(&state, 0, 0);
        decoded = vxs_adpcm_decode(&state, payload, payload_length, pcm, samples);
        if (decoded != samples) return -1;
    } else if (mode == VXS_CODEC_LZ77) {
        size_t decoded = lz77_decompress_samples(payload, payload_length, pcm, samples);
        if (decoded != samples) return -1;
    } else if (mode == VXS_CODEC_RANS) {
        size_t raw = samples * 2u;
        size_t decoded;
        if (samples > SIZE_MAX / 2u || !scratch || scratch_capacity < raw) return -1;
        decoded = rans_decompress_zero(payload, payload_length, scratch, raw);
        if (decoded != raw || bytes_to_samples(scratch, samples, pcm, pcm_capacity) != 0) return -1;
    } else {
        size_t lz_capacity = lz_buffer_capacity(samples);
        size_t lz_length;
        size_t decoded;
        if (!lz_capacity || scratch_capacity < VXS_LZ77_SCRATCH_BYTES + lz_capacity ||
            !scratch) return -1;
        lz_length = rans_decompress_zero(payload, payload_length,
                                         scratch + VXS_LZ77_SCRATCH_BYTES, lz_capacity);
        if (!lz_length) return -1;
        decoded = lz77_decompress_samples(scratch + VXS_LZ77_SCRATCH_BYTES,
                                          lz_length, pcm, samples);
        if (decoded != samples) return -1;
    }
    *samples_out = samples;
    return 0;
}
