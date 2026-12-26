#include "vxs_budget.h"

#include <math.h>

void vxs_budget_init(vxs_budget_t *b, uint64_t cycles, uint32_t temp_cap_c) {
    if (!b) return;
    b->budget_cycles = cycles;
    b->remaining = cycles;
    b->temp_cap_c = temp_cap_c;
    b->degraded = 0;
    b->fail_closed = 0;
}

int vxs_budget_reserve(vxs_budget_t *b, uint64_t cycles) {
    if (!b) return -1;
    if (b->fail_closed) return -1;
    if (b->remaining < cycles) {
        b->degraded = 2;
        b->fail_closed = 1;
        return -1;
    }
    b->remaining -= cycles;
    if (b->budget_cycles > 0 && b->remaining < b->budget_cycles / 4u) b->degraded = 1;
    return 0;
}

void vxs_budget_release(vxs_budget_t *b, uint64_t cycles) {
    if (!b) return;
    if (b->remaining > b->budget_cycles - cycles) b->remaining = b->budget_cycles;
    else b->remaining += cycles;
}

int vxs_budget_thermal(vxs_budget_t *b, double temp_c,
                       const vxs_thermal_decision_t *decision) {
    if (!b) return 0;
    if (!isfinite(temp_c)) {
        b->degraded = 2;
        b->fail_closed = 1;
        return 0;
    }
    if (temp_c >= (double)b->temp_cap_c) {
        b->degraded = 2;
        b->fail_closed = 1;
        return 0;
    }
    if (decision && decision->throttled) {
        b->degraded = 1;
    }
    return 1;
}

uint64_t vxs_budget_remaining(const vxs_budget_t *b) { return b ? b->remaining : 0u; }
uint8_t  vxs_budget_degraded(const vxs_budget_t *b) { return b ? b->degraded : 2; }
uint8_t  vxs_budget_fail_closed(const vxs_budget_t *b) { return b ? b->fail_closed : 1; }
