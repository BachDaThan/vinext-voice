#include "vxs_gate.h"

void vxs_gate_stats_init(vxs_gate_stats_t *stats) {
    if (!stats) return;
    stats->accepted = 0;
    stats->rejected = 0;
}

int vxs_gate_enter(const void *ptr, size_t len, uint64_t epoch,
                   uint64_t expected_epoch, vxs_gate_stats_t *stats) {
    if (ptr && len > 0 && epoch == expected_epoch) {
        if (stats) stats->accepted++;
        return 0;
    }
    if (stats) stats->rejected++;
    return -1;
}

void *vxs_gate_enter_span(void *storage, vn_genspan_t span, uint8_t current_gen,
                          vxs_gate_stats_t *stats) {
    if (!storage || !vn_genspan_valid(span) ||
        vn_genspan_gen(span) != current_gen) {
        if (stats) stats->rejected++;
        return NULL;
    }
    if (stats) stats->accepted++;
    return (uint8_t *)storage + vn_genspan_base(span);
}
