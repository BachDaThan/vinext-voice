#ifndef GENESIS_SMT_H
#define GENESIS_SMT_H

#include <stdint.h>

/* Compact SAT (DPLL with unit propagation) + Difference Logic (Bellman-Ford) */
#define SAT_MAX_VARS    64
#define SAT_MAX_CLAUSES 256
#define SAT_MAX_LITS    16

typedef struct {
    int lits[SAT_MAX_LITS];
    int len;
} sat_clause_t;

typedef struct {
    int          num_vars;
    int          num_clauses;
    sat_clause_t clauses[SAT_MAX_CLAUSES];
    int8_t       model[SAT_MAX_VARS + 1]; /* -1 unset, 0 false, 1 true */
    uint64_t     decisions;
    uint64_t     propagations;
} sat_solver_t;

void sat_init(sat_solver_t *s, int num_vars);
int  sat_add_clause(sat_solver_t *s, const int *lits, int len);
int  sat_solve(sat_solver_t *s); /* 1 = SAT, 0 = UNSAT */

/* Difference logic: constraints of the form x_u - x_v <= c */
#define DL_MAX_VARS  64
#define DL_MAX_EDGES 256

typedef struct {
    int     u, v;
    int64_t c;
} dl_edge_t;

typedef struct {
    int       num_vars; /* var 0 is virtual zero anchor for x <= c / x >= -c */
    int       num_edges;
    dl_edge_t edges[DL_MAX_EDGES];
    int64_t   model[DL_MAX_VARS];
} dl_solver_t;

void dl_init(dl_solver_t *d, int num_vars);
int  dl_add_diff(dl_solver_t *d, int u, int v, int64_t c); /* x_u - x_v <= c */
int  dl_add_le(dl_solver_t *d, int x, int64_t c);          /* x <= c */
int  dl_add_ge(dl_solver_t *d, int x, int64_t c);          /* x >= c */
int  dl_check_sat(dl_solver_t *d);                         /* 1 = SAT, 0 = UNSAT */
/* Prove that existing constraints entail (x_u - x_v <= c) by refutation */
int  dl_prove_diff(const dl_solver_t *d, int u, int v, int64_t c);
/* Prove 0 <= idx + offset and idx + offset < len (len_var > 0 or fixed known_len >= 0) */
int  dl_prove_bounds(const dl_solver_t *d, int idx_var, int len_var, int64_t offset, int64_t known_len);
/* Prove loop induction variable stays inside [0, len) */
int  dl_prove_loop_bounds(int64_t init, int64_t step, int64_t limit, int strict_lt, int64_t arr_len);

/* ------------------------------------------------------------------ *
 * ViNext v11.0 extensions
 * ------------------------------------------------------------------ */

/* Cone-of-influence pruning: keep only the variables/edges connected to the
 * query (u,v).  Constraints outside the cone cannot affect the answer, so the
 * pruned solver is equivalent for this query and cheaper to solve.
 * Returns the number of edges kept, or -1 on invalid input. */
int dl_prune_to_target(const dl_solver_t *d, int u, int v, dl_solver_t *out);

/* Bit-vector theory over Z/2^64 for the EQUALITY subsystem of a difference
 * solver (pairs x_u - x_v <= c and x_v - x_u <= -c).  This is an independent
 * second theory used to cross-check LIA proofs: a proof that depends on a
 * modularly contradictory constraint system is vacuous and is withheld. */
#define BV_MAX_VARS  DL_MAX_VARS
#define BV_MAX_EDGES DL_MAX_EDGES

typedef struct {
    int     u, v;
    uint64_t c; /* x_u - x_v = c (mod 2^64) */
} bv_edge_t;

typedef struct {
    int       num_vars;
    int       num_edges;
    bv_edge_t edges[BV_MAX_EDGES];
} bv_solver_t;

void bv_init(bv_solver_t *b, int num_vars);
int  bv_add_eq(bv_solver_t *b, int u, int v, uint64_t c); /* 0 ok, -1 error */
/* 1 = modular-consistent, 0 = a cycle sums to a non-zero value (contradiction) */
int  bv_check_sat(bv_solver_t *b);
/* Derive the equality subsystem of a difference solver into `out`. */
int  bv_from_diff(const dl_solver_t *d, bv_solver_t *out);

typedef struct {
    int lia;    /* 1 = LIA entails the query, 0 = does not, -1 = unsupported  */
    int bv;     /* 1 = BV equality system consistent, 0 = contradiction, -1 = n/a */
    int verdict;/* 2 = LIA proved + BV consistent, 1 = LIA proved only,
                   0 = no proof, -1 = unsupported                            */
} dl_dual_t;

dl_dual_t dl_dual_theory_check(const dl_solver_t *d, int u, int v, int64_t c);

/* UNSAT-core extraction (deletion filtering): when the base system entails
 * the query, find a small subset of constraints that still entails it. */
#define DL_MAX_CORE 64

typedef struct {
    int     u, v;   /* original difference edge: x_u - x_v <= c */
    int64_t c;
} dl_core_edge_t;

typedef struct {
    int            count;
    dl_core_edge_t edges[DL_MAX_CORE];
} dl_unsat_core_t;

/* Returns 1 when a core was extracted, 0 when the query is not entailed
 * (no core exists), -1 on invalid input. */
int dl_unsat_core(const dl_solver_t *d, int u, int v, int64_t c, dl_unsat_core_t *out);

#endif
