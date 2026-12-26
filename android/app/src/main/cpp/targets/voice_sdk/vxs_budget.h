#ifndef VINEXT_VXS_BUDGET_H
#define VINEXT_VXS_BUDGET_H

/*
 * ViNext v11.0 — @budget(cycles, temp_cap) contract
 *
 * A budget is a compile-time-declared energy/thermal envelope attached to a
 * DSP stage.  The stage reserves cycles before doing work; when the reserve
 * would overshoot, or when the thermal governor reports a temperature at or
 * above the cap, the contract degrades the stage (fewer taps / lower
 * precision) and finally fails closed.  No allocation, no syscall.
 */

#include "vinext_voice_sdk.h"
#include <stdint.h>

typedef struct {
    uint64_t budget_cycles;
    uint64_t remaining;
    uint32_t temp_cap_c;
    uint8_t  degraded;    /* 0 = full accuracy, 1 = reduced, 2 = critical */
    uint8_t  fail_closed;
} vxs_budget_t;

void vxs_budget_init(vxs_budget_t *b, uint64_t cycles, uint32_t temp_cap_c);

/* Reserve `cycles`.  0 = granted, -1 = refused (fail-closed, degraded). */
int vxs_budget_reserve(vxs_budget_t *b, uint64_t cycles);
/* Return reserved cycles (e.g. on an early exit). */
void vxs_budget_release(vxs_budget_t *b, uint64_t cycles);

/* Couple the budget to the PID thermal governor.  1 = may run, 0 = must stop. */
int vxs_budget_thermal(vxs_budget_t *b, double temp_c,
                       const vxs_thermal_decision_t *decision);

/* Couple a @budget to a governor decision: maps the PID frequency scale onto
 * the budget tier (0 full / 1 reduced / 2 critical fail-closed) and rescales
 * the remaining cycles.  0 = may run, -1 = must stop (fail-closed). */
int vxs_governor_budget(vxs_budget_t *b, const vxs_thermal_decision_t *decision,
                        double temp_c);

uint64_t vxs_budget_remaining(const vxs_budget_t *b);
uint8_t  vxs_budget_degraded(const vxs_budget_t *b);
uint8_t  vxs_budget_fail_closed(const vxs_budget_t *b);

/* Declare a budget with a compile-time cycle count and thermal cap. */
#define VXS_BUDGET_DECLARE(name, cycles, temp_cap_c) \
    vxs_budget_t name = { (uint64_t)(cycles), (uint64_t)(cycles), \
                          (uint32_t)(temp_cap_c), 0, 0 }

#endif /* VINEXT_VXS_BUDGET_H */
