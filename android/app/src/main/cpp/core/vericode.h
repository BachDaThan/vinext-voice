#ifndef VINEXT_VERICODE_H
#define VINEXT_VERICODE_H

#include "smt.h"
#include <stddef.h>
#include <stdint.h>

/*
 * ViNext v4.0 — Dual-Track Self-Spec Vericoding Engine
 *
 * Parses bilingual VI/EN intent & contract comments:
 *   // @intent: <description>  | // @y_dinh: <mô tả>
 *   // @require: <var> >= <c>  | // @require: <var> < <var2> | // @require: <var> != 0
 *   // @ensure:  <var> >= <c>  | // @ensure:  <var> <= <c>   | // @dam_bao: ...
 *   // @assign:  <var> = <var2> + <c> (or extracted from `let/return` lines)
 *
 * Track A: Formal difference-logic invariants encoded in dl_solver_t.
 * Track B: Executable ViNext contract guards (`require(...)`) & invariant skeleton.
 * Cross-check: proves every @ensure from @require + body assignments via Bellman-Ford,
 * returning VERICODE_PROVED, VERICODE_GUARDED, or VERICODE_REFUTED (with counterexample).
 */
typedef enum {
    VC_PROVED  = 0,
    VC_GUARDED = 1, /* unproved obligation; runtime require() guard synthesized */
    VC_REFUTED = 2, /* satisfiable counterexample found violating @ensure */
    VC_ERROR   = 3  /* malformed or unsupported input; no proof is claimed */
} vericode_status_t;

typedef struct {
    vericode_status_t status;
    int               vars_count;
    int               requires_count;
    int               ensures_count;
    int               ensures_proved;
    int               guards_emitted;
    int               parse_errors;
    int               signature_contracts; /* @require/@ensure on a fn signature */
    int               zero_alloc_count;    /* @zero_alloc functions seen */
    int               pure_count;          /* @pure functions seen */
    int               pure_violations;     /* external writes in a @pure body */
    int               zero_alloc_violations; /* allocation calls in a @zero_alloc body */
    char              intent[160];
    char              error[160];
    char              counterexample[256];
    char              synth_code[1024];
} vericode_report_t;

vericode_status_t vericode_verify_source(const char *src, vericode_report_t *rep_out);

/* Render an UNSAT core as a conjunction of difference constraints, suitable
 * for insertion into an @require annotation or a while-loop guard.
 * `names[i]` is the source name of variable i+1 (may be NULL). */
#define VC_MAX_COND_TERMS 8

typedef struct {
    int  count;
    char text[192];
} vc_cond_term_t;

int vc_cond_term_render(const dl_unsat_core_t *core, const char *const *names,
                        vc_cond_term_t *out);

/* Infer a fail-closed loop-bound condition for `while (i < limit)` style
 * loops with constant init/step.  Writes a condition string and returns 1
 * when dl_prove_loop_bounds proves the induction variable stays in
 * [0, arr_len), 0 otherwise (the string is then a conservative guard). */
int vc_infer_while_cond(int64_t init, int64_t step, int64_t limit, int strict_lt,
                        int64_t arr_len, char *out, size_t cap);

#endif
