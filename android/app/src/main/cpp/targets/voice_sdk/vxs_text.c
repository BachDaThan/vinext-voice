#include "vxs_internal.h"

#include <limits.h>

typedef struct {
    char *out;
    size_t capacity;
    size_t length;
    int failed;
} vxs_builder_t;

static void bput(vxs_builder_t *b, const char *data, size_t length) {
    if (b->failed) return;
    if (length > b->capacity - (b->length <= b->capacity ? b->length : b->capacity) ||
        b->length > b->capacity || length > b->capacity - b->length) {
        b->failed = 1;
        return;
    }
    if (length) memcpy(b->out + b->length, data, length);
    b->length += length;
}

static void bstr(vxs_builder_t *b, const char *s) {
    bput(b, s, strlen(s));
}

static int ascii_ident(uint8_t c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
           (c >= '0' && c <= '9') || c == '_';
}

static uint8_t ascii_lower(uint8_t c) {
    return (c >= 'A' && c <= 'Z') ? (uint8_t)(c + ('a' - 'A')) : c;
}

static int ascii_equal_ci(const char *a, const char *b, size_t n) {
    for (size_t i = 0; i < n; i++) {
        if (ascii_lower((uint8_t)a[i]) != ascii_lower((uint8_t)b[i])) return 0;
    }
    return 1;
}

static int ends_with_ascii_ci(const char *text, size_t length, const char *suffix) {
    size_t n = strlen(suffix);
    return length >= n && ascii_equal_ci(text + length - n, suffix, n);
}

static int roman_context(const char *text, size_t length) {
    static const char *const ascii[] = { "chuong", "chapter" };
    while (length > 0 && (text[length - 1] == ' ' || text[length - 1] == '\t')) length--;
    for (size_t i = 0; i < sizeof(ascii) / sizeof(ascii[0]); i++) {
        if (ends_with_ascii_ci(text, length, ascii[i])) return 1;
    }
    static const char utf8_title[] = "Ch\xc6\xb0\xc6\xa1ng";
    static const char utf8_lower[] = "ch\xc6\xb0\xc6\xa1ng";
    size_t n = sizeof(utf8_title) - 1u;
    if (length >= n && (memcmp(text + length - n, utf8_title, n) == 0 ||
                        memcmp(text + length - n, utf8_lower, n) == 0)) return 1;
    return 0;
}

static void words_digit(vxs_builder_t *b, uint32_t n) {
    static const char *const d[] = {
        "không", "một", "hai", "ba", "bốn",
        "năm", "sáu", "bảy", "tám", "chín"
    };
    if (n < 10) bstr(b, d[n]);
}

static void words_below_100(vxs_builder_t *b, uint32_t n) {
    if (n < 10) { words_digit(b, n); return; }
    if (n < 20) {
        bstr(b, "mười");
        uint32_t r = n - 10;
        if (r == 1) bstr(b, " một");
        else if (r == 4) bstr(b, " bốn");
        else if (r == 5) bstr(b, " lăm");
        else if (r) { bstr(b, " "); words_digit(b, r); }
        return;
    }
    uint32_t tens = n / 10, r = n % 10;
    words_digit(b, tens);
    bstr(b, " mươi");
    if (r == 1) bstr(b, " mốt");
    else if (r == 4) bstr(b, " tư");
    else if (r == 5) bstr(b, " lăm");
    else if (r) { bstr(b, " "); words_digit(b, r); }
}

static void words_below_1000(vxs_builder_t *b, uint32_t n) {
    if (n < 100) { words_below_100(b, n); return; }
    words_digit(b, n / 100);
    bstr(b, " trăm");
    uint32_t r = n % 100;
    if (!r) return;
    if (r < 10) { bstr(b, " lẻ"); words_digit(b, r); }
    else { bstr(b, " "); words_below_100(b, r); }
}

static void number_words(vxs_builder_t *b, uint32_t n) {
    if (n == 0) { words_digit(b, 0); return; }
    if (n >= 1000000000u) return; /* callers reject values outside this range */
    if (n >= 1000000u) {
        words_below_1000(b, n / 1000000u);
        bstr(b, " triệu");
        uint32_t r = n % 1000000u;
        if (r) {
            if (r < 10) bstr(b, " lẻ");
            else bstr(b, " ");
            number_words(b, r);
        }
        return;
    }
    if (n >= 1000u) {
        words_below_1000(b, n / 1000u);
        bstr(b, " nghìn");
        uint32_t r = n % 1000u;
        if (r) {
            if (r < 10) bstr(b, " lẻ");
            else bstr(b, " ");
            number_words(b, r);
        }
        return;
    }
    words_below_1000(b, n);
}

static int roman_digit(uint8_t c) {
    switch (c) {
    case 'I': return 1; case 'V': return 5; case 'X': return 10;
    case 'L': return 50; case 'C': return 100; case 'D': return 500;
    case 'M': return 1000; default: return 0;
    }
}

static uint32_t roman_value(const char *s, size_t n) {
    uint32_t value = 0;
    for (size_t i = 0; i < n; i++) {
        int cur = roman_digit((uint8_t)s[i]);
        int next = (i + 1 < n) ? roman_digit((uint8_t)s[i + 1]) : 0;
        if (!cur) return 0;
        if (next > cur) {
            if (cur != 1 && cur != 10 && cur != 100) return 0;
            value -= (uint32_t)cur;
        } else value += (uint32_t)cur;
    }
    return value;
}

static int roman_canonical(uint32_t value, const char *s, size_t n) {
    static const uint16_t values[] = { 1000,900,500,400,100,90,50,40,10,9,5,4,1 };
    static const char *const numerals[] = {
        "M","CM","D","CD","C","XC","L","XL","X","IX","V","IV","I"
    };
    char canonical[32];
    size_t used = 0;
    for (size_t i = 0; i < sizeof(values) / sizeof(values[0]); i++) {
        while (value >= values[i]) {
            size_t l = strlen(numerals[i]);
            if (used + l >= sizeof(canonical)) return 0;
            memcpy(canonical + used, numerals[i], l); used += l;
            value -= values[i];
        }
    }
    return used == n && memcmp(canonical, s, n) == 0;
}

static int token_boundary(const char *text, size_t length, size_t start, size_t end) {
    if (start > 0 && ascii_ident((uint8_t)text[start - 1])) return 0;
    if (end < length && ascii_ident((uint8_t)text[end])) return 0;
    return 1;
}

static int unit_at(const char *text, size_t length, size_t p, size_t *used,
                   const char **replacement) {
    static const struct { const char *key; const char *value; } units[] = {
        { "km", "ki-lô-mét" }, { "kg", "ki-lô-gam" },
        { "ms", "mi-li-giây" }, { "hz", "héc" },
        { "kb", "ki-lô-bít" }, { "mb", "mê-ga-bít" },
        { "gb", "gi-ga-bít" }, { "cm", "xen-ti-mét" },
        { "mm", "mi-li-mét" }, { "ml", "mi-li-lít" },
        { "etc", "vân vân" }, { "vs", "với" }
    };
    for (size_t i = 0; i < sizeof(units) / sizeof(units[0]); i++) {
        size_t n = strlen(units[i].key);
        if (p + n > length || !ascii_equal_ci(text + p, units[i].key, n)) continue;
        if (p + n < length && ascii_ident((uint8_t)text[p + n])) continue;
        if (p > 0 && ((text[p - 1] >= 'A' && text[p - 1] <= 'Z') ||
                      (text[p - 1] >= 'a' && text[p - 1] <= 'z') || text[p - 1] == '_')) continue;
        *used = n; *replacement = units[i].value; return 1;
    }
    return 0;
}

static int numeric_previous_block(uint8_t c) {
    return ascii_ident(c) || c == '.' || c == ',';
}

/* Normalize a complete numeric token, including an optional decimal fraction
 * and a directly adjacent unit.  Invalid identifier-like tokens are returned
 * unchanged instead of being partially rewritten. */
static int number_token_at(const char *text, size_t length, size_t p,
                           vxs_builder_t *b, size_t *used) {
    size_t q = p;
    size_t fraction_start = 0;
    size_t fraction_end = 0;
    uint32_t value = 0;
    int overflow = 0;
    int decimal = 0;
    size_t unit_used = 0;
    const char *unit_replacement = NULL;
    if (p >= length || text[p] < '0' || text[p] > '9' ||
        (p > 0 && numeric_previous_block((uint8_t)text[p - 1]))) return 0;
    while (q < length && text[q] >= '0' && text[q] <= '9') {
        uint32_t digit = (uint32_t)(text[q] - '0');
        if (value > (UINT32_MAX - digit) / 10u) overflow = 1;
        else value = value * 10u + digit;
        q++;
    }
    if (q + 1u < length && (text[q] == '.' || text[q] == ',') &&
        text[q + 1u] >= '0' && text[q + 1u] <= '9') {
        decimal = 1;
        fraction_start = ++q;
        while (q < length && text[q] >= '0' && text[q] <= '9') q++;
        fraction_end = q;
    }
    if (q < length && ascii_ident((uint8_t)text[q])) {
        if (decimal || !unit_at(text, length, q, &unit_used, &unit_replacement)) return 0;
        q += unit_used;
    }
    if (overflow || value >= 1000000000u) return 0;
    number_words(b, value);
    if (decimal) {
        bstr(b, " phẩy");
        for (size_t i = fraction_start; i < fraction_end; i++) {
            bstr(b, " ");
            words_digit(b, (uint32_t)(text[i] - '0'));
        }
    }
    if (unit_used) {
        bstr(b, " ");
        bstr(b, unit_replacement);
    }
    *used = q - p;
    return 1;
}

static int lexicon_at(const vxs_lexicon_t *lexicon, const char *text,
                      size_t length, size_t p, size_t *used, const char **replacement,
                      size_t *replacement_length) {
    if (!lexicon) return 0;
    size_t best = 0;
    for (size_t i = 0; i < lexicon->count; i++) {
        const vxs_lexicon_entry_t *e = &lexicon->entries[i];
        if (!e->key_length || e->key_length > length - p) continue;
        if (memcmp(text + p, e->key, e->key_length) != 0) continue;
        if (e->key_length > best) {
            best = e->key_length;
            *used = best;
            *replacement = e->value;
            *replacement_length = e->value_length;
        }
    }
    return best != 0;
}

int vxs_normalize_with_lexicon(const vxs_lexicon_t *lexicon,
                               const char *input, size_t length,
                               char *out, size_t capacity, size_t *length_out) {
    if (length_out) *length_out = 0;
    if ((!input && length) || (!out && capacity) || !length_out) return -1;
    if (!vxs_utf8_validate((const uint8_t *)input, length)) return -1;
    vxs_builder_t b = { out, capacity, 0, 0 };
    size_t p = 0;
    while (p < length && !b.failed) {
        size_t used = 0, replacement_length = 0;
        const char *replacement = NULL;
        if (lexicon_at(lexicon, input, length, p, &used, &replacement, &replacement_length)) {
            bput(&b, replacement, replacement_length); p += used; continue;
        }
        uint8_t c = (uint8_t)input[p];
        if (c >= '0' && c <= '9') {
            if (number_token_at(input, length, p, &b, &used)) {
                p += used;
                continue;
            }
            /* Preserve an identifier-like or overflowing numeric token. */
            size_t q = p + 1u;
            while (q < length && (ascii_ident((uint8_t)input[q]) ||
                   input[q] == '.' || input[q] == ',')) q++;
            bput(&b, input + p, q - p);
            p = q;
            continue;
        }
        if (c >= 'A' && c <= 'Z' &&
            (p == 0 || !ascii_ident((uint8_t)input[p - 1]))) {
            size_t q = p;
            while (q < length && roman_digit((uint8_t)input[q])) q++;
            if (q > p && token_boundary(input, length, p, q)) {
                uint32_t value = roman_value(input + p, q - p);
                if (value && ((q - p) > 1 || roman_context(input, p)) &&
                    roman_canonical(value, input + p, q - p)) {
                    number_words(&b, value); p = q; continue;
                }
            }
        }
        if (unit_at(input, length, p, &used, &replacement)) {
            bstr(&b, replacement); p += used; continue;
        }
        size_t scalar = 1;
        if (!vxs_utf8_scalar((const uint8_t *)input + p, length - p, &scalar)) return -1;
        bput(&b, input + p, scalar); p += scalar;
    }
    if (b.failed) return -1;
    *length_out = b.length;
    return 0;
}

int vxs_normalize_vietnamese(const char *input, size_t length,
                             char *out, size_t capacity, size_t *length_out) {
    return vxs_normalize_with_lexicon(NULL, input, length, out, capacity, length_out);
}

int vxs_normalize_chunks(const char *input, size_t length,
                         char *normalized, size_t capacity,
                         vxs_text_chunk_callback callback, void *ctx) {
    size_t normalized_length = 0;
    if (!callback) return -1;
    if (vxs_normalize_vietnamese(input, length, normalized, capacity,
                                 &normalized_length) != 0) return -1;
    size_t p = 0;
    while (p < normalized_length) {
        size_t start = p, scalars = 0;
        while (p < normalized_length && scalars < VXS_TEXT_CHUNK_CODEPOINTS) {
            size_t n = 0;
            if (!vxs_utf8_scalar((const uint8_t *)normalized + p,
                                 normalized_length - p, &n)) return -1;
            p += n; scalars++;
        }
        if (callback(normalized + start, p - start, ctx) != 0) return -1;
    }
    return 0;
}

void vxs_lexicon_init(vxs_lexicon_t *lexicon) {
    if (lexicon) memset(lexicon, 0, sizeof(*lexicon));
}

static int delta_payload(const vxs_lexicon_t *lexicon, uint8_t *out,
                         size_t capacity, size_t *payload_length) {
    if (!lexicon || lexicon->count > VXS_LEXICON_MAX_ENTRIES || !out) return -1;
    size_t p = 0;
    if (capacity < 8) return -1;
    memcpy(out, "VXV1", 4); p = 4;
    vxs_store32_le(out + p, (uint32_t)lexicon->count); p += 4;
    for (size_t i = 0; i < lexicon->count; i++) {
        const vxs_lexicon_entry_t *e = &lexicon->entries[i];
        if (!e->key_length || e->key_length >= VXS_LEXICON_KEY_MAX ||
            e->value_length >= VXS_LEXICON_VALUE_MAX) return -1;
        if (p > capacity || capacity - p < 4u + e->key_length + e->value_length) return -1;
        out[p++] = (uint8_t)e->key_length;
        out[p++] = (uint8_t)(e->key_length >> 8);
        out[p++] = (uint8_t)e->value_length;
        out[p++] = (uint8_t)(e->value_length >> 8);
        memcpy(out + p, e->key, e->key_length); p += e->key_length;
        memcpy(out + p, e->value, e->value_length); p += e->value_length;
    }
    *payload_length = p;
    return 0;
}

int vxs_lexicon_sign_vndelta(const vxs_lexicon_t *lexicon, const slh_sk_t *secret,
                             uint8_t *out, size_t capacity, size_t *length_out) {
    if (length_out) *length_out = 0;
    if (!secret || !out || !length_out) return -1;
    size_t payload = 0;
    if (delta_payload(lexicon, out, capacity, &payload) != 0 ||
        payload > capacity || capacity - payload < SLH_SIG_BYTES) return -1;
    slh_sig_t signature;
    if (slh_sign(secret, NULL, out, payload, &signature) != 0) return -1;
    memcpy(out + payload, signature.raw, SLH_SIG_BYTES);
    *length_out = payload + SLH_SIG_BYTES;
    return 0;
}

int vxs_lexicon_load_vndelta(vxs_lexicon_t *lexicon, const uint8_t *delta,
                             size_t length, const slh_pk_t *public_key) {
    if (!lexicon || !delta || !public_key || length < 8u + SLH_SIG_BYTES) return -1;
    size_t payload = length - SLH_SIG_BYTES;
    slh_sig_t signature;
    slh_pk_t pk = *public_key;
    memcpy(signature.raw, delta + payload, SLH_SIG_BYTES);
    if (slh_verify(&pk, delta, payload, &signature) != 1) return -1;
    if (memcmp(delta, "VXV1", 4) != 0) return -1;
    uint32_t count = vxs_load32_le(delta + 4);
    if (count > VXS_LEXICON_MAX_ENTRIES) return -1;
    vxs_lexicon_t tmp;
    vxs_lexicon_init(&tmp);
    size_t p = 8;
    for (uint32_t i = 0; i < count; i++) {
        if (p > payload || payload - p < 4) return -1;
        uint16_t kl = (uint16_t)(delta[p] | ((uint16_t)delta[p + 1] << 8));
        uint16_t vl = (uint16_t)(delta[p + 2] | ((uint16_t)delta[p + 3] << 8));
        p += 4;
        if (!kl || kl >= VXS_LEXICON_KEY_MAX || vl >= VXS_LEXICON_VALUE_MAX ||
            p > payload || payload - p < (size_t)kl + vl) return -1;
        vxs_lexicon_entry_t *e = &tmp.entries[tmp.count++];
        e->key_length = kl; e->value_length = vl;
        memcpy(e->key, delta + p, kl); p += kl;
        memcpy(e->value, delta + p, vl); p += vl;
        e->key[kl] = '\0'; e->value[vl] = '\0';
    }
    if (p != payload) return -1;
    *lexicon = tmp;
    return 0;
}
