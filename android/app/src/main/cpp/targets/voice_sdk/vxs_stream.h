#ifndef VINEXT_VXS_STREAM_H
#define VINEXT_VXS_STREAM_H

/*
 * ViNext v11.0 — stream<T, lookahead = N>
 *
 * A 0-allocation finite-state byte stream.  The caller owns the source buffer;
 * the stream keeps a fixed lookahead window and emits exactly one byte per
 * step.  The FSM has no heap, no callback allocation and no hidden state
 * growth, so it can be used inside an interrupt-safe DSP loop.
 */

#include <stddef.h>
#include <stdint.h>

#define VXS_STREAM_MAX_LOOKAHEAD 64u

typedef struct {
    const uint8_t *src;
    size_t         len;
    size_t         pos;
    uint8_t        window[VXS_STREAM_MAX_LOOKAHEAD];
    uint8_t        lookahead;
    uint8_t        count;
    uint8_t        eof;
} vxs_stream_t;

void vxs_stream_init(vxs_stream_t *s, const uint8_t *src, size_t len,
                     uint8_t lookahead);
/* Advance one byte.  1 = byte produced, 0 = end of stream. */
int  vxs_stream_step(vxs_stream_t *s, uint8_t *out);
/* Peek `offset` bytes ahead without consuming (0 when out of range). */
int  vxs_stream_peek(const vxs_stream_t *s, uint8_t *out, uint8_t offset);
size_t vxs_stream_remaining(const vxs_stream_t *s);
int  vxs_stream_at_end(const vxs_stream_t *s);

/* Declare + initialise a byte stream over a typed buffer.
 * Usage: VXS_STREAM_BYTES(s, my_float_array, count, 16); */
#define VXS_STREAM_BYTES(name, buf, count, lookahead) \
    vxs_stream_t name; \
    vxs_stream_init(&name, (const uint8_t *)(buf), (size_t)(count) * sizeof(*(buf)), \
                    (uint8_t)(lookahead))

#endif /* VINEXT_VXS_STREAM_H */
