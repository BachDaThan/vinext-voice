#include "vxs_internal.h"

static const char *const PACK_NAMES[VXS_VOICE_PACK_COUNT] = {
    "Tiên hiệp", "Hệ thống & AI", "Loli", "Ngự tỷ", "Công", "Thụ",
    "Tiên nữ", "Ma vương", "Hệ thống", "AI", "Loli trưởng thành",
    "Ngự tỷ lạnh lùng", "Tiên hiệp trẻ", "Nhân vật phụ"
};

static size_t bounded_name_length(const char *name) {
    size_t n = 0;
    if (!name) return 0;
    while (n < VXS_CHARACTER_NAME_MAX - 1u && name[n]) n++;
    return n;
}

static uint8_t nearest_pack(const hdc_vec_t *query);

static int character_find_n(const vxs_router_t *router, const char *name,
                            size_t length) {
    for (size_t i = 0; i < router->character_count; i++) {
        const vxs_character_t *c = &router->characters[i];
        size_t n = 0;
        while (n < VXS_CHARACTER_NAME_MAX && c->name[n]) n++;
        if (n == length && (length == 0 || memcmp(c->name, name, length) == 0)) {
            return (int)i;
        }
    }
    return -1;
}

static int character_add_n(vxs_router_t *router, const char *name, size_t length,
                           uint32_t *id_out) {
    if (!router || !name || length == 0 || length >= VXS_CHARACTER_NAME_MAX) return -1;
    int old = character_find_n(router, name, length);
    if (old >= 0) {
        if (id_out) *id_out = (uint32_t)old;
        return 0;
    }
    if (router->character_count >= VXS_MAX_CHARACTERS) return -1;
    size_t id = router->character_count++;
    vxs_character_t *c = &router->characters[id];
    memset(c, 0, sizeof(*c));
    memcpy(c->name, name, length);
    c->name[length] = '\0';
    vxs_hdc_from_bytes(&c->voice, (const uint8_t *)name, length, 0x564e585248444331ULL);
    c->voice_pack = nearest_pack(&c->voice);
    c->active = 1;
    router->next_character = (uint32_t)id + 1u;
    if (id_out) *id_out = (uint32_t)id;
    return 0;
}

void vxs_router_init(vxs_router_t *router, uint64_t session_id) {
    if (!router) return;
    memset(router, 0, sizeof(*router));
    router->session_id = session_id;
    router->last_character = VXS_NO_CHARACTER;
    router->next_character = 0;
}

int vxs_router_character(vxs_router_t *router, const char *name,
                         uint32_t *id_out) {
    if (!router || !name) return -1;
    size_t n = bounded_name_length(name);
    if (n == 0 || (name[n] && n == VXS_CHARACTER_NAME_MAX - 1u)) return -1;
    int rc = character_add_n(router, name, n, id_out);
    if (rc == 0 && id_out) router->last_character = *id_out;
    return rc;
}

const char *vxs_voice_pack_name(uint8_t pack) {
    return pack < VXS_VOICE_PACK_COUNT ? PACK_NAMES[pack] : "Unknown";
}

static uint8_t nearest_pack(const hdc_vec_t *query) {
    uint8_t best = 0;
    int best_distance = 2048 * 64 + 1;
    for (uint8_t pack = 0; pack < VXS_VOICE_PACK_COUNT; pack++) {
        hdc_vec_t prototype;
        hdc_random(&prototype, 0x564e585350494325ULL + (uint64_t)pack);
        int distance = hdc_hamming(query, &prototype);
        if (distance < best_distance) {
            best_distance = distance;
            best = pack;
        }
    }
    return best;
}

int vxs_router_voice_pack(const vxs_router_t *router, uint32_t character_id,
                          vxs_segment_kind_t kind, const char *text,
                          size_t length) {
    if (!router || (!text && length != 0) || kind > VXS_SEGMENT_SYSTEM) return -1;
    /* System notifications have an explicit safety route.  An enrolled
     * character keeps its pack for the whole session; unassigned narration
     * uses the same 2048-bit HDC nearest-prototype rule. */
    if (kind == VXS_SEGMENT_SYSTEM) return 1;
    if (character_id < router->character_count && router->characters[character_id].active) {
        return router->characters[character_id].voice_pack;
    }
    {
        hdc_vec_t query;
        vxs_hdc_from_bytes(&query, (const uint8_t *)text, length, 0x564e5854455854ULL);
        return nearest_pack(&query);
    }
}

static int emit_segment(vxs_router_t *router, vxs_segment_t *out, size_t capacity,
                        size_t *used, vxs_segment_kind_t kind, const char *text,
                        size_t offset, size_t length, uint32_t character_id) {
    if (*used >= capacity) return -1;
    int pack = vxs_router_voice_pack(router, character_id, kind, text + offset, length);
    if (pack < 0) return -1;
    vxs_segment_t *s = &out[*used];
    s->kind = kind;
    s->offset = offset;
    s->length = length;
    s->character_id = character_id;
    s->voice_pack = (uint8_t)pack;
    (*used)++;
    router->routed_segments++;
    if (character_id != VXS_NO_CHARACTER && character_id < router->character_count) {
        vxs_character_t *character = &router->characters[character_id];
        hdc_vec_t utterance;
        hdc_vec_t pair[2];
        vxs_hdc_from_bytes(&utterance, (const uint8_t *)text + offset, length,
                           0x564e58555254ULL);
        pair[0] = character->voice;
        pair[1] = utterance;
        hdc_bundle(pair, 2, &character->voice);
        character->utterances++;
        router->last_character = character_id;
    }
    return 0;
}

static size_t find_quoted(const char *text, size_t length, size_t start,
                          char quote, size_t limit) {
    size_t p = start;
    while (p < limit) {
        if (text[p] == '\\') { p += (p + 1 < limit) ? 2u : 1u; continue; }
        if (text[p] == quote) return p;
        p++;
    }
    return length;
}

static int line_has_prefix(const char *text, size_t length, size_t p) {
    return p + 1 < length && text[p] == '-' && text[p + 1] == ' ' &&
           (p == 0 || text[p - 1] == '\n');
}

static int route_special(vxs_router_t *router, const char *text, size_t length,
                         size_t p, size_t *after, vxs_segment_t *out,
                         size_t capacity, size_t *used) {
    size_t content_start = p, content_end = p, next = p + 1;
    vxs_segment_kind_t kind = VXS_SEGMENT_NARRATION;
    uint32_t character = VXS_NO_CHARACTER;
    char speaker[VXS_CHARACTER_NAME_MAX];
    size_t speaker_length = 0;

    if (text[p] == '[') {
        size_t close = p + 1;
        while (close < length && text[close] != ']') close++;
        if (close >= length) return 0; /* unclosed marker remains narration */
        kind = VXS_SEGMENT_SYSTEM;
        content_start = p + 1; content_end = close; next = close + 1;
    } else if (text[p] == '(') {
        size_t close = p + 1;
        while (close < length && text[close] != ')') close++;
        if (close >= length) return 0;
        kind = VXS_SEGMENT_THOUGHT;
        content_start = p + 1; content_end = close; next = close + 1;
        if (router->last_character < router->character_count) character = router->last_character;
        else if (character_add_n(router, "Internal", 8, &character) != 0) return -1;
    } else if (text[p] == '"') {
        size_t close = find_quoted(text, length, p + 1, '"', length);
        if (close >= length) return 0;
        kind = VXS_SEGMENT_DIALOGUE;
        content_start = p + 1; content_end = close; next = close + 1;
        if (router->last_character < router->character_count) character = router->last_character;
        else if (character_add_n(router, "Anonymous", 9, &character) != 0) return -1;
    } else if (line_has_prefix(text, length, p)) {
        size_t line_end = p + 2;
        while (line_end < length && text[line_end] != '\n' && text[line_end] != '\r') line_end++;
        size_t q = p + 2;
        kind = VXS_SEGMENT_DIALOGUE;
        /* - Name: "speech" and - Name: speech are both accepted. */
        size_t colon = q;
        while (colon < line_end && text[colon] != ':' && text[colon] != '"') colon++;
        if (colon < line_end && text[colon] == ':' && colon > q) {
            speaker_length = colon - q;
            while (speaker_length > 0 && (text[q + speaker_length - 1] == ' ' ||
                   text[q + speaker_length - 1] == '\t')) speaker_length--;
            if (speaker_length >= VXS_CHARACTER_NAME_MAX) return -1;
            memcpy(speaker, text + q, speaker_length);
            speaker[speaker_length] = '\0';
            if (character_add_n(router, speaker, speaker_length, &character) != 0) return -1;
            q = colon + 1;
            while (q < line_end && (text[q] == ' ' || text[q] == '\t')) q++;
        } else if (router->last_character < router->character_count) {
            character = router->last_character;
        } else if (character_add_n(router, "Anonymous", 9, &character) != 0) return -1;
        if (q < line_end && text[q] == '"') {
            size_t close = find_quoted(text, length, q + 1, '"', line_end);
            if (close < line_end) { content_start = q + 1; content_end = close; next = close + 1; }
            else { content_start = q; content_end = line_end; next = line_end; }
        } else {
            content_start = q; content_end = line_end; next = line_end;
        }
    } else return 0;

    *after = next;
    return emit_segment(router, out, capacity, used, kind, text,
                        content_start, content_end - content_start, character) == 0 ? 1 : -1;
}

int vxs_router_route(vxs_router_t *router, const char *text, size_t length,
                     vxs_segment_t *out, size_t capacity, size_t *count_out) {
    if (count_out) *count_out = 0;
    if (!router || (!text && length != 0) || (!out && capacity != 0) || !count_out) return -1;
    if (length == 0) return 0;
    size_t used = 0, narration_start = 0, p = 0;
    while (p < length) {
        int special = (text[p] == '[' || text[p] == '(' || text[p] == '"' ||
                       line_has_prefix(text, length, p));
        if (!special) { p++; continue; }
        size_t after = p;
        int rc = route_special(router, text, length, p, &after, out, capacity, &used);
        if (rc < 0) { *count_out = used; return -1; }
        if (rc == 0) { p++; continue; }
        if (p > narration_start &&
            emit_segment(router, out, capacity, &used, VXS_SEGMENT_NARRATION,
                         text, narration_start, p - narration_start, VXS_NO_CHARACTER) != 0) {
            *count_out = used; return -1;
        }
        /* route_special emitted the special segment before the preceding
         * narration; restore source order by rotating the last two entries. */
        if (p > narration_start && used >= 2) {
            vxs_segment_t tmp = out[used - 1];
            out[used - 1] = out[used - 2];
            out[used - 2] = tmp;
        }
        p = after;
        narration_start = after;
    }
    if (narration_start < length &&
        emit_segment(router, out, capacity, &used, VXS_SEGMENT_NARRATION,
                     text, narration_start, length - narration_start, VXS_NO_CHARACTER) != 0) {
        *count_out = used; return -1;
    }
    *count_out = used;
    return 0;
}
