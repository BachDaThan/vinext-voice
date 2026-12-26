#include "vxs_minimalloc.h"

#include <string.h>

void vxs_minimalloc_init(vxs_minimalloc_t *m, uint8_t *storage, uint32_t capacity) {
    if (!m) return;
    memset(m, 0, sizeof(*m));
    m->storage = storage;
    m->capacity = storage ? capacity : 0u;
}

static vxs_lifetime_t *find(vxs_minimalloc_t *m, uint32_t tag) {
    for (uint32_t i = 0; i < VXS_MINIMALLOC_MAX_LIFETIMES; i++) {
        if (m->lifetimes[i].active && m->lifetimes[i].tag == tag) return &m->lifetimes[i];
    }
    return NULL;
}

int vxs_minimalloc_declare(vxs_minimalloc_t *m, uint32_t tag, uint32_t bytes) {
    if (!m || bytes == 0u) return -1;
    vxs_lifetime_t *existing = find(m, tag);
    if (existing) {
        if (existing->begin_seq != VXS_MINIMALLOC_OPEN) return -1; /* already opened */
        existing->bytes = bytes;
        return 0;
    }
    for (uint32_t i = 0; i < VXS_MINIMALLOC_MAX_LIFETIMES; i++) {
        if (!m->lifetimes[i].active) {
            vxs_lifetime_t *l = &m->lifetimes[i];
            memset(l, 0, sizeof(*l));
            l->active = 1;
            l->tag = tag;
            l->bytes = bytes;
            l->begin_seq = VXS_MINIMALLOC_OPEN;
            l->end_seq = VXS_MINIMALLOC_OPEN;
            return 0;
        }
    }
    return -1;
}

int vxs_minimalloc_begin(vxs_minimalloc_t *m, uint32_t tag) {
    if (!m) return -1;
    vxs_lifetime_t *l = find(m, tag);
    if (!l || l->begin_seq != VXS_MINIMALLOC_OPEN) return -1;
    l->begin_seq = m->seq++;
    l->end_seq = VXS_MINIMALLOC_OPEN;
    return 0;
}

int vxs_minimalloc_end(vxs_minimalloc_t *m, uint32_t tag) {
    if (!m) return -1;
    vxs_lifetime_t *l = find(m, tag);
    if (!l || l->begin_seq == VXS_MINIMALLOC_OPEN) return -1;
    l->end_seq = m->seq++;
    return 0;
}

static int overlap(const vxs_lifetime_t *a, const vxs_lifetime_t *b) {
    uint32_t ae = a->end_seq == VXS_MINIMALLOC_OPEN ? UINT32_MAX : a->end_seq;
    uint32_t be = b->end_seq == VXS_MINIMALLOC_OPEN ? UINT32_MAX : b->end_seq;
    return a->begin_seq < be && b->begin_seq < ae;
}

static uint32_t align_up32(uint32_t v, uint32_t a) {
    if (a == 0u) a = 1u;
    return (v + a - 1u) & ~(a - 1u);
}

int vxs_minimalloc_plan(vxs_minimalloc_t *m) {
    if (!m) return -1;
    uint32_t n = 0;
    vxs_lifetime_t *order[VXS_MINIMALLOC_MAX_LIFETIMES];
    for (uint32_t i = 0; i < VXS_MINIMALLOC_MAX_LIFETIMES; i++) {
        if (m->lifetimes[i].active && m->lifetimes[i].begin_seq != VXS_MINIMALLOC_OPEN) {
            order[n++] = &m->lifetimes[i];
        }
    }
    /* insertion sort by begin_seq */
    for (uint32_t i = 1; i < n; i++) {
        vxs_lifetime_t *key = order[i];
        uint32_t j = i;
        while (j > 0 && order[j - 1]->begin_seq > key->begin_seq) {
            order[j] = order[j - 1];
            j--;
        }
        order[j] = key;
    }
    uint32_t total = 0;
    for (uint32_t i = 0; i < n; i++) {
        vxs_lifetime_t *l = order[i];
        uint32_t off = 0;
        for (uint32_t j = 0; j < i; j++) {
            vxs_lifetime_t *p = order[j];
            if (!p->placed) continue;
            if (overlap(l, p) && p->offset + p->bytes > off) off = p->offset + p->bytes;
        }
        off = align_up32(off, 8u);
        if (l->bytes > m->capacity || off > m->capacity - l->bytes) {
            l->placed = 0;
            m->total = m->capacity + 1u; /* force fail-closed */
            return -1;
        }
        l->offset = off;
        l->used = 0;
        l->placed = 1;
        if (off + l->bytes > total) total = off + l->bytes;
    }
    m->total = total;
    if (total > m->capacity) return -1;
    if (total > m->watermark) m->watermark = total;
    return 0;
}

vn_genspan_t vxs_minimalloc_alloc(vxs_minimalloc_t *m, uint32_t tag,
                                  uint32_t bytes, uint32_t align) {
    if (!m || bytes == 0u) return VN_GENSPAN_NULL;
    vxs_lifetime_t *l = find(m, tag);
    if (!l || !l->placed) { m->oom++; return VN_GENSPAN_NULL; }
    uint32_t off = align_up32(l->used, align);
    if (off > l->bytes || bytes > l->bytes - off) {
        m->oom++;
        return VN_GENSPAN_NULL; /* fail-closed: declared budget exceeded */
    }
    l->used = off + bytes;
    m->allocs++;
    return vn_genspan_pack(l->offset + off, bytes, m->gen);
}

void vxs_minimalloc_reset(vxs_minimalloc_t *m) {
    if (!m) return;
    for (uint32_t i = 0; i < VXS_MINIMALLOC_MAX_LIFETIMES; i++) {
        uint32_t tag = m->lifetimes[i].tag;
        uint32_t bytes = m->lifetimes[i].bytes;
        uint8_t active = m->lifetimes[i].active;
        memset(&m->lifetimes[i], 0, sizeof(m->lifetimes[i]));
        m->lifetimes[i].tag = tag;
        m->lifetimes[i].bytes = bytes;
        m->lifetimes[i].active = active;
        m->lifetimes[i].begin_seq = VXS_MINIMALLOC_OPEN;
        m->lifetimes[i].end_seq = VXS_MINIMALLOC_OPEN;
    }
    m->total = 0;
    m->gen++;
    m->resets++;
}

uint32_t vxs_minimalloc_total(const vxs_minimalloc_t *m) { return m ? m->total : 0u; }
uint32_t vxs_minimalloc_watermark(const vxs_minimalloc_t *m) { return m ? m->watermark : 0u; }
uint32_t vxs_minimalloc_oom(const vxs_minimalloc_t *m) { return m ? m->oom : 0u; }
