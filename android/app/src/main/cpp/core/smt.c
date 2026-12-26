#include "smt.h"
#include <string.h>

void sat_init(sat_solver_t *s, int num_vars) {
    if (!s) return;
    memset(s, 0, sizeof(*s));
    if (num_vars < 0) num_vars = 0;
    s->num_vars = num_vars > SAT_MAX_VARS ? SAT_MAX_VARS : num_vars;
    for (int i = 0; i <= SAT_MAX_VARS; i++) s->model[i] = -1;
}

int sat_add_clause(sat_solver_t *s, const int *lits, int len) {
    if (!s || s->num_clauses >= SAT_MAX_CLAUSES || len < 0 || len > SAT_MAX_LITS ||
        (len > 0 && !lits)) return -1;
    for (int i = 0; i < len; i++) {
        int64_t v = lits[i] > 0 ? (int64_t)lits[i] : -(int64_t)lits[i];
        if (lits[i] == 0 || v > s->num_vars) return -1;
    }
    sat_clause_t *cl = &s->clauses[s->num_clauses++];
    cl->len = len;
    for (int i = 0; i < len; i++) cl->lits[i] = lits[i];
    return 0;
}

static int lit_val(const int8_t *a, int lit) {
    int64_t wide_v = lit > 0 ? (int64_t)lit : -(int64_t)lit;
    if (wide_v <= 0 || wide_v > SAT_MAX_VARS) return 0; /* validated clauses cannot reach here */
    int v = (int)wide_v;
    if (a[v] < 0) return -1;
    return lit > 0 ? a[v] : (1 - a[v]);
}

static int dpll(sat_solver_t *s, int8_t assign[SAT_MAX_VARS + 1]) {
    /* Unit propagation */
    int changed = 1;
    while (changed) {
        changed = 0;
        for (int i = 0; i < s->num_clauses; i++) {
            const sat_clause_t *cl = &s->clauses[i];
            int sat = 0, unset = 0, last_unset = 0;
            for (int j = 0; j < cl->len; j++) {
                int lv = lit_val(assign, cl->lits[j]);
                if (lv == 1) { sat = 1; break; }
                if (lv < 0) { unset++; last_unset = cl->lits[j]; }
            }
            if (!sat) {
                if (unset == 0) return 0; /* conflict */
                if (unset == 1) {
                    int v = last_unset > 0 ? last_unset : -last_unset;
                    assign[v] = last_unset > 0 ? 1 : 0;
                    s->propagations++;
                    changed = 1;
                }
            }
        }
    }
    /* Pick first unassigned variable */
    int pick = 0;
    for (int v = 1; v <= s->num_vars; v++) {
        if (assign[v] < 0) { pick = v; break; }
    }
    if (pick == 0) {
        memcpy(s->model, assign, sizeof(s->model));
        return 1;
    }
    s->decisions++;
    int8_t branch[SAT_MAX_VARS + 1];
    memcpy(branch, assign, sizeof(branch));
    branch[pick] = 1;
    if (dpll(s, branch)) return 1;
    memcpy(branch, assign, sizeof(branch));
    branch[pick] = 0;
    return dpll(s, branch);
}

int sat_solve(sat_solver_t *s) {
    int8_t assign[SAT_MAX_VARS + 1];
    if (!s) return 0;
    for (int i = 0; i <= SAT_MAX_VARS; i++) {
        assign[i] = -1;
        s->model[i] = -1;
    }
    return dpll(s, assign);
}

/* Difference logic via Bellman-Ford */
void dl_init(dl_solver_t *d, int num_vars) {
    if (!d) return;
    memset(d, 0, sizeof(*d));
    if (num_vars < 0) num_vars = 0;
    d->num_vars = num_vars >= DL_MAX_VARS ? DL_MAX_VARS - 1 : num_vars;
}

int dl_add_diff(dl_solver_t *d, int u, int v, int64_t c) {
    if (!d || d->num_edges >= DL_MAX_EDGES || u < 0 || v < 0 || u > d->num_vars || v > d->num_vars) return -1;
    /* x_u - x_v <= c  <=>  edge v -> u of weight c */
    d->edges[d->num_edges++] = (dl_edge_t){ v, u, c };
    return 0;
}

int dl_add_le(dl_solver_t *d, int x, int64_t c) { return dl_add_diff(d, x, 0, c); }
int dl_add_ge(dl_solver_t *d, int x, int64_t c) {
    if (!d) return -1;
    if (c == INT64_MIN) return 0; /* vacuous lower bound for int64_t */
    return dl_add_diff(d, 0, x, -c);
}

static int64_t sat_add_i64(int64_t a, int64_t b, int *ovf) {
    if (b > 0 && a > INT64_MAX - b) { if (ovf) *ovf = 1; return INT64_MAX; }
    if (b < 0 && a < INT64_MIN - b) { if (ovf) *ovf = 1; return INT64_MIN; }
    return a + b;
}

int dl_check_sat(dl_solver_t *d) {
    if (!d || d->num_vars < 0 || d->num_vars >= DL_MAX_VARS ||
        d->num_edges < 0 || d->num_edges > DL_MAX_EDGES) return 0;
    int n = d->num_vars + 1;
    for (int i = 0; i < n; i++) d->model[i] = 0;
    for (int it = 0; it < n - 1; it++) {
        int changed = 0;
        for (int e = 0; e < d->num_edges; e++) {
            int from = d->edges[e].u, to = d->edges[e].v;
            int ovf = 0;
            int64_t cand = sat_add_i64(d->model[from], d->edges[e].c, &ovf);
            if (!ovf && cand < d->model[to]) { d->model[to] = cand; changed = 1; }
        }
        if (!changed) break;
    }
    for (int e = 0; e < d->num_edges; e++) {
        int ovf = 0;
        int64_t cand = sat_add_i64(d->model[d->edges[e].u], d->edges[e].c, &ovf);
        if (ovf && d->edges[e].c < 0) return 0; /* underflowing negative weight cycle */
        if (!ovf && cand < d->model[d->edges[e].v]) return 0; /* negative cycle */
    }
    /* Normalize so x_0 == 0 without signed overflow */
    int64_t z = d->model[0];
    for (int i = 0; i < n; i++) {
        if (z < 0 && d->model[i] > INT64_MAX + z) d->model[i] = INT64_MAX;
        else if (z > 0 && d->model[i] < INT64_MIN + z) d->model[i] = INT64_MIN;
        else d->model[i] -= z;
    }
    return 1;
}

int dl_prove_diff(const dl_solver_t *d, int u, int v, int64_t c) {
    /* Negation of (x_u - x_v <= c) over integers is (x_v - x_u <= -c - 1) */
    if (!d || u < 0 || v < 0 || u > d->num_vars || v > d->num_vars ||
        c == INT64_MAX || c == INT64_MIN) return 0; /* conservative: avoid int64 overflow */
    dl_solver_t copy = *d;
    if (dl_add_diff(&copy, v, u, -(c + 1)) != 0) return 0;
    return dl_check_sat(&copy) == 0 ? 1 : 0;
}

int dl_prove_bounds(const dl_solver_t *d, int idx_var, int len_var, int64_t offset, int64_t known_len) {
    if (!d || idx_var <= 0 || idx_var > d->num_vars) return 0;
    if (offset == INT64_MIN) return 0;
    /* Lower bound: idx + offset >= 0  <=>  0 - idx <= offset */
    if (!dl_prove_diff(d, 0, idx_var, offset)) return 0;
    /* Upper bound: idx + offset <= len - 1  <=>  idx - len <= -offset - 1 */
    if (len_var > 0 && len_var <= d->num_vars) {
        if (offset == INT64_MAX) return 0;
        return dl_prove_diff(d, idx_var, len_var, -(offset + 1));
    }
    if (known_len > 0) {
        if (offset > known_len - 1) return 0;
        return dl_prove_diff(d, idx_var, 0, (known_len - 1) - offset);
    }
    return 0;
}

int dl_prove_loop_bounds(int64_t init, int64_t step, int64_t limit, int strict_lt, int64_t arr_len) {
    if (arr_len <= 0) return 0;
    if (step > 0) {
        int64_t hi = strict_lt ? (limit == INT64_MIN ? INT64_MIN : limit - 1) : limit;
        if (init > hi) return 1; /* empty loop: vacuously safe */
        return (init >= 0 && hi < arr_len) ? 1 : 0;
    }
    if (step < 0) {
        int64_t lo = strict_lt ? (limit == INT64_MAX ? INT64_MAX : limit + 1) : limit;
        if (init < lo) return 1; /* empty loop */
        return (lo >= 0 && init < arr_len) ? 1 : 0;
    }
    return 0;
}

/* ------------------------------------------------------------------ *
 * ViNext v11.0: cone-of-influence pruning
 * ------------------------------------------------------------------ */
int dl_prune_to_target(const dl_solver_t *d, int u, int v, dl_solver_t *out) {
    if (!d || !out || u < 0 || v < 0 || u > d->num_vars || v > d->num_vars) return -1;
    uint8_t reach[DL_MAX_VARS];
    int stack[DL_MAX_VARS];
    int sp = 0;
    memset(reach, 0, sizeof(reach));
    reach[u] = 1;
    if (sp < DL_MAX_VARS) stack[sp++] = u;
    if (v != u && v <= d->num_vars) {
        reach[v] = 1;
        if (sp < DL_MAX_VARS) stack[sp++] = v;
    }
    while (sp > 0) {
        int x = stack[--sp];
        for (int e = 0; e < d->num_edges; e++) {
            int a = d->edges[e].u, b = d->edges[e].v;
            if (a == x && b <= d->num_vars && !reach[b]) {
                reach[b] = 1;
                if (sp < DL_MAX_VARS) stack[sp++] = b;
            } else if (b == x && a <= d->num_vars && !reach[a]) {
                reach[a] = 1;
                if (sp < DL_MAX_VARS) stack[sp++] = a;
            }
        }
    }
    dl_init(out, d->num_vars);
    int kept = 0;
    for (int e = 0; e < d->num_edges; e++) {
        int a = d->edges[e].u, b = d->edges[e].v;
        if (a <= d->num_vars && b <= d->num_vars && reach[a] && reach[b]) {
            out->edges[out->num_edges++] = d->edges[e];
            kept++;
        }
    }
    return kept;
}

/* ------------------------------------------------------------------ *
 * ViNext v11.0: bit-vector modular equality theory (Z/2^64)
 * ------------------------------------------------------------------ */
void bv_init(bv_solver_t *b, int num_vars) {
    if (!b) return;
    memset(b, 0, sizeof(*b));
    if (num_vars < 0) num_vars = 0;
    b->num_vars = num_vars >= BV_MAX_VARS ? BV_MAX_VARS - 1 : num_vars;
}

int bv_add_eq(bv_solver_t *b, int u, int v, uint64_t c) {
    if (!b || b->num_edges >= BV_MAX_EDGES || u < 0 || v < 0 ||
        u > b->num_vars || v > b->num_vars) return -1;
    b->edges[b->num_edges].u = u;
    b->edges[b->num_edges].v = v;
    b->edges[b->num_edges].c = c;
    b->num_edges++;
    return 0;
}

int bv_check_sat(bv_solver_t *b) {
    if (!b || b->num_vars < 0 || b->num_vars >= BV_MAX_VARS) return 0;
    int n = b->num_vars + 1;
    uint64_t pot[BV_MAX_VARS];
    uint8_t known[BV_MAX_VARS];
    int queue[BV_MAX_VARS];
    memset(known, 0, sizeof(known));
    for (int s = 0; s < n; s++) {
        if (known[s]) continue;
        known[s] = 1;
        pot[s] = 0;
        int qh = 0, qt = 0;
        queue[qt++] = s;
        while (qh < qt) {
            int x = queue[qh++];
            for (int e = 0; e < b->num_edges; e++) {
                int y;
                uint64_t cand;
                if (b->edges[e].u == x) {
                    y = b->edges[e].v;
                    cand = pot[x] - b->edges[e].c; /* x_u - x_v = c */
                } else if (b->edges[e].v == x) {
                    y = b->edges[e].u;
                    cand = pot[x] + b->edges[e].c;
                } else {
                    continue;
                }
                if (known[y]) {
                    if (pot[y] != cand) return 0; /* non-zero modular cycle */
                } else {
                    known[y] = 1;
                    pot[y] = cand;
                    if (qt < BV_MAX_VARS) queue[qt++] = y;
                }
            }
        }
    }
    return 1;
}

int bv_from_diff(const dl_solver_t *d, bv_solver_t *out) {
    if (!d || !out) return -1;
    bv_init(out, d->num_vars);
    int added = 0;
    for (int e = 0; e < d->num_edges; e++) {
        int64_t c = d->edges[e].c;
        if (c == INT64_MIN) continue;
        int lhs = d->edges[e].v; /* x_lhs - x_rhs <= c */
        int rhs = d->edges[e].u;
        int found = -1;
        for (int f = e + 1; f < d->num_edges; f++) {
            if (d->edges[f].u == lhs && d->edges[f].v == rhs &&
                d->edges[f].c == -c) { found = f; break; }
        }
        if (found >= 0 && bv_add_eq(out, lhs, rhs, (uint64_t)c) == 0) added++;
    }
    return added;
}

dl_dual_t dl_dual_theory_check(const dl_solver_t *d, int u, int v, int64_t c) {
    dl_dual_t r;
    r.lia = -1; r.bv = -1; r.verdict = -1;
    if (!d) return r;
    r.lia = dl_prove_diff(d, u, v, c);
    bv_solver_t b;
    if (bv_from_diff(d, &b) >= 0) r.bv = bv_check_sat(&b);
    if (r.lia == 1) r.verdict = (r.bv == 1) ? 2 : 1;
    else if (r.lia == 0) r.verdict = 0;
    return r;
}

/* ------------------------------------------------------------------ *
 * ViNext v11.0: UNSAT-core extraction (deletion filtering)
 * ------------------------------------------------------------------ */
int dl_unsat_core(const dl_solver_t *d, int u, int v, int64_t c, dl_unsat_core_t *out) {
    if (!d || !out || u < 0 || v < 0 || u > d->num_vars || v > d->num_vars ||
        c == INT64_MAX || c == INT64_MIN) return -1;
    /* The core is only meaningful when the base system already entails the
     * query; otherwise there is no unsatisfiability to explain. */
    if (dl_prove_diff(d, u, v, c) != 1) return 0;
    int m = d->num_edges;
    dl_core_edge_t work[DL_MAX_EDGES];
    uint8_t active[DL_MAX_EDGES];
    for (int i = 0; i < m; i++) {
        work[i].u = d->edges[i].v; /* normalize to x_u - x_v <= c */
        work[i].v = d->edges[i].u;
        work[i].c = d->edges[i].c;
        active[i] = 1;
    }
    /* Deletion filtering: drop an edge when the query is still entailed. */
    for (int i = 0; i < m; i++) {
        if (!active[i]) continue;
        active[i] = 0;
        dl_solver_t tmp;
        dl_init(&tmp, d->num_vars);
        for (int j = 0; j < m; j++) {
            if (active[j]) dl_add_diff(&tmp, work[j].u, work[j].v, work[j].c);
        }
        if (dl_prove_diff(&tmp, u, v, c) == 1) {
            continue; /* unnecessary: keep it removed */
        }
        active[i] = 1; /* necessary: restore */
    }
    out->count = 0;
    for (int i = 0; i < m && out->count < DL_MAX_CORE; i++) {
        if (active[i]) out->edges[out->count++] = work[i];
    }
    return 1;
}
