#include "vxs_stream.h"

#include <string.h>

void vxs_stream_init(vxs_stream_t *s, const uint8_t *src, size_t len,
                     uint8_t lookahead) {
    if (!s) return;
    memset(s, 0, sizeof(*s));
    s->src = src;
    s->len = src ? len : 0u;
    s->lookahead = lookahead ? lookahead : 1u;
    if (s->lookahead > VXS_STREAM_MAX_LOOKAHEAD) s->lookahead = VXS_STREAM_MAX_LOOKAHEAD;
    s->count = 0;
    s->eof = (s->len == 0);
}

int vxs_stream_step(vxs_stream_t *s, uint8_t *out) {
    if (!s || !out || s->eof) return 0;
    if (s->pos >= s->len) {
        s->eof = 1;
        return 0;
    }
    *out = s->src[s->pos++];
    /* refill the lookahead window from the source */
    s->count = 0;
    for (uint8_t i = 0; i < s->lookahead && s->pos + (size_t)i < s->len; i++) {
        s->window[s->count++] = s->src[s->pos + (size_t)i];
    }
    if (s->pos >= s->len) s->eof = 1;
    return 1;
}

int vxs_stream_peek(const vxs_stream_t *s, uint8_t *out, uint8_t offset) {
    if (!s || !out || offset >= s->count) return 0;
    *out = s->window[offset];
    return 1;
}

size_t vxs_stream_remaining(const vxs_stream_t *s) {
    return (s && !s->eof) ? s->len - s->pos : 0u;
}

int vxs_stream_at_end(const vxs_stream_t *s) { return s ? s->eof : 1; }
