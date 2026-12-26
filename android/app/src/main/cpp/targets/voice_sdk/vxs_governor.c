#include "vxs_internal.h"
#include "vxs_budget.h"

/* v11.0: couple the @budget(cycles, temp_cap) contract to the PID governor.
 * The governor's frequency scale maps onto a degraded budget tier:
 *   scale >= 0.90  -> tier 0 (full accuracy)
 *   0.50 <= scale < 0.90 -> tier 1 (reduced)
 *   scale < 0.50   -> tier 2 (critical, fail-closed)
 * A temperature at or above the budget's cap forces the critical tier. */
int vxs_governor_budget(vxs_budget_t *budget,
                        const vxs_thermal_decision_t *decision,
                        double temp_c) {
    if (!budget || !decision) return -1;
    double scale = (double)decision->frequency_scale;
    uint8_t tier = 0;
    if (scale < 0.50) tier = 2;
    else if (scale < 0.90) tier = 1;
    if (temp_c >= (double)budget->temp_cap_c) tier = 2;
    budget->degraded = tier;
    budget->fail_closed = tier == 2 ? 1u : 0u;
    /* The scaled frequency budget is consumed proportionally to the tier.
     *
     * LOCAL PATCH (vinext-voice, checked by scripts/host_test_voice_sdk.sh):
     * upstream v11.0 casts the *fraction* to uint64_t before multiplying, so
     * `0.25 * scale + 0.125` becomes 0 for every scale (0.375 -> 0) and the
     * budget is always empty — every vxs_budget_reserve() then fails closed.
     * Multiplying in double first keeps the documented behaviour (a cool
     * governor leaves 37.5% of the envelope) and matches the comment above. */
    budget->remaining = (uint64_t)((double)budget->budget_cycles *
                                   (0.25 * scale + 0.125));
    if (budget->remaining > budget->budget_cycles)
        budget->remaining = budget->budget_cycles;
    return tier == 2 ? -1 : 0;
}

static vxs_thermal_decision_t conservative_decision(void) {
    vxs_thermal_decision_t d;
    d.recommended_threads = 1;
    d.cooldown_ms = 1000;
    d.throttled = 1;
    d.frequency_scale = 0.125f;
    return d;
}

void vxs_thermal_init(vxs_thermal_governor_t *governor, double target_temp_c) {
    if (!governor) return;
    memset(governor, 0, sizeof(*governor));
    governor->kp = 0.045;
    governor->ki = 0.008;
    governor->kd = 0.0005;
    governor->target_temp_c = vxs_is_finite_double(target_temp_c) && target_temp_c >= 25.0
                                  ? target_temp_c : 39.0;
    governor->dt_sec = 0.001;
}

int vxs_thermal_update(vxs_thermal_governor_t *governor,
                       double battery_temp_c, double battery_pct, double dt_sec,
                       vxs_thermal_decision_t *decision) {
    if (!decision) return -1;
    *decision = conservative_decision();
    if (!governor || !vxs_is_finite_double(battery_temp_c) ||
        !vxs_is_finite_double(battery_pct) || !vxs_is_finite_double(dt_sec) ||
        battery_pct < 0.0 || battery_pct > 100.0 || dt_sec <= 0.0 || dt_sec > 10.0) {
        return -1;
    }
    if (!governor->initialized) {
        governor->previous_temp_c = battery_temp_c;
        governor->integral = 0.0;
        governor->initialized = 1;
    }
    double derivative = (battery_temp_c - governor->previous_temp_c) / dt_sec;
    /* A sensor jump must not produce a huge derivative kick or integer wrap. */
    if (derivative > 50.0) derivative = 50.0;
    if (derivative < -50.0) derivative = -50.0;
    governor->previous_temp_c = battery_temp_c;
    governor->dt_sec = dt_sec;

    double error = battery_temp_c - governor->target_temp_c;
    governor->integral += error * dt_sec;
    if (governor->integral > 20.0) governor->integral = 20.0;
    if (governor->integral < -20.0) governor->integral = -20.0;
    double control = governor->kp * error + governor->ki * governor->integral +
                     governor->kd * derivative;
    double scale = 1.0 - (control > 0.0 ? control : 0.0);
    if (battery_pct < 20.0 && scale > 0.72) scale = 0.72;
    if (battery_pct < 10.0 && scale > 0.50) scale = 0.50;
    if (battery_temp_c >= 43.0 && scale > 0.35) scale = 0.35;
    if (battery_temp_c >= 46.0) scale = 0.125;
    if (scale < 0.125) scale = 0.125;
    if (scale > 1.0) scale = 1.0;

    decision->frequency_scale = (float)scale;
    decision->recommended_threads = 1u + (uint32_t)(scale * 7.0);
    if (decision->recommended_threads > 8u) decision->recommended_threads = 8u;
    decision->cooldown_ms = (uint32_t)((1.0 - scale) * 1000.0);
    if (decision->cooldown_ms > 1000u) decision->cooldown_ms = 1000u;
    decision->throttled = scale < 0.90 ? 1u : 0u;
    governor->steps++;
    return 0;
}
