#include "vericode.h"
#include <ctype.h>
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define VC_MAX_VARS 32
#define VC_MAX_ENSURES 32

/* This is intentionally a small, fail-closed difference-logic front end, not a
 * general ViNext parser.  A construct it cannot model makes the result GUARDED;
 * a malformed contract makes it ERROR.  Neither can be reported as PROVED. */
typedef struct {
    char names[VC_MAX_VARS][32];
    int count;
} vc_symtab_t;

typedef struct {
    char lhs[32], op[4], rhs[32];
} vc_pred_t;

typedef enum {
    VC_LINEAR_VAR,
    VC_LINEAR_CONST,
    VC_LINEAR_DELTA
} vc_linear_kind_t;

typedef struct {
    vc_linear_kind_t kind;
    char var[32];
    int64_t value;
} vc_linear_t;

static int vc_find_var(const vc_symtab_t *st, const char *name) {
    for (int i = 0; i < st->count; i++) {
        if (strcmp(st->names[i], name) == 0) return i + 1;
    }
    return -1;
}

static int vc_var(vc_symtab_t *st, const char *name) {
    int found = vc_find_var(st, name);
    if (found > 0) return found;
    if (st->count >= VC_MAX_VARS || strlen(name) >= 32) return -1;
    snprintf(st->names[st->count], 32, "%s", name);
    return ++st->count;
}

static void trim(char *s) {
    size_t n = strlen(s);
    while (n > 0 && isspace((unsigned char)s[n - 1])) s[--n] = '\0';
    size_t i = 0;
    while (s[i] && isspace((unsigned char)s[i])) i++;
    if (i > 0) memmove(s, s + i, n - i + 1);
}

static void skip_space(const char **p) {
    while (**p && isspace((unsigned char)**p)) (*p)++;
}

static int parse_int(const char *s, int64_t *v) {
    if (!s || !s[0]) return 0;
    char *end = NULL;
    errno = 0;
    long long r = strtoll(s, &end, 10);
    if (errno == ERANGE || end == s || *end != '\0') return 0;
    *v = (int64_t)r;
    return 1;
}

static int is_ident(const char *s) {
    if (!s || !s[0] || strlen(s) >= 32 ||
        !(isalpha((unsigned char)s[0]) || s[0] == '_')) return 0;
    for (size_t i = 1; s[i]; i++) {
        if (!(isalnum((unsigned char)s[i]) || s[i] == '_')) return 0;
    }
    return 1;
}

static int parse_identifier(const char **p, char out[32]) {
    skip_space(p);
    const char *start = *p;
    if (!isalpha((unsigned char)*start) && *start != '_') return 0;
    (*p)++;
    while (isalnum((unsigned char)**p) || **p == '_') (*p)++;
    size_t n = (size_t)(*p - start);
    if (n == 0 || n >= 32) return 0;
    memcpy(out, start, n);
    out[n] = '\0';
    return 1;
}

static int only_space_or_punctuation(const char *p) {
    skip_space(&p);
    while (*p == ';' || *p == ',') {
        p++;
        skip_space(&p);
    }
    return *p == '\0';
}

static int parse_pred(const char *expr, vc_pred_t *out) {
    static const char *ops[] = { "<=", ">=", "==", "!=", "<", ">" };
    for (int k = 0; k < 6; k++) {
        const char *p = strstr(expr, ops[k]);
        if (!p) continue;
        size_t ll = (size_t)(p - expr);
        size_t ol = strlen(ops[k]);
        if (ll == 0 || ll >= sizeof(out->lhs)) continue;
        memcpy(out->lhs, expr, ll);
        out->lhs[ll] = '\0';
        trim(out->lhs);
        snprintf(out->op, sizeof(out->op), "%s", ops[k]);
        int rw = snprintf(out->rhs, sizeof(out->rhs), "%s", p + ol);
        if (rw < 0 || (size_t)rw >= sizeof(out->rhs)) continue;
        trim(out->rhs);
        size_t rl = strlen(out->rhs);
        while (rl > 0 && (out->rhs[rl - 1] == ';' || out->rhs[rl - 1] == ',' ||
                          isspace((unsigned char)out->rhs[rl - 1]))) {
            out->rhs[--rl] = '\0';
        }
        trim(out->rhs);
        int64_t ignored = 0;
        if (is_ident(out->lhs) &&
            (is_ident(out->rhs) || parse_int(out->rhs, &ignored))) return 1;
    }
    return 0;
}

static int parse_linear_rhs(const char *text, vc_linear_t *out) {
    const char *p = text;
    skip_space(&p);
    const char *identifier_start = p;
    char identifier[32];
    if (parse_identifier(&p, identifier)) {
        const char *after_identifier = p;
        skip_space(&p);
        if (*p == '\0' || *p == ';' || *p == ',') {
            if (!only_space_or_punctuation(after_identifier)) return 0;
            out->kind = VC_LINEAR_VAR;
            snprintf(out->var, sizeof(out->var), "%s", identifier);
            return 1;
        }
        if (*p != '+' && *p != '-') return 0;
        char op = *p++;
        skip_space(&p);
        char *end = NULL;
        errno = 0;
        long long value = strtoll(p, &end, 10);
        if (errno == ERANGE || end == p || !only_space_or_punctuation(end)) return 0;
        if (op == '-') {
            if (value == INT64_MIN) return 0;
            value = -value;
        }
        (void)identifier_start;
        out->kind = VC_LINEAR_DELTA;
        snprintf(out->var, sizeof(out->var), "%s", identifier);
        out->value = (int64_t)value;
        return 1;
    }
    p = text;
    skip_space(&p);
    char *end = NULL;
    errno = 0;
    long long value = strtoll(p, &end, 10);
    if (errno == ERANGE || end == p || !only_space_or_punctuation(end)) return 0;
    out->kind = VC_LINEAR_CONST;
    out->value = (int64_t)value;
    out->var[0] = '\0';
    return 1;
}

/* Parse `name = rhs` or, for a return, just `rhs`. */
static int parse_assignment(const char *text, int is_return, char lhs[32], vc_linear_t *rhs) {
    if (is_return) {
        snprintf(lhs, 32, "ret");
        return parse_linear_rhs(text, rhs);
    }
    const char *equal = strchr(text, '=');
    if (!equal || strchr(equal + 1, '=')) return 0;
    size_t n = (size_t)(equal - text);
    if (n == 0 || n >= 32) return 0;
    memcpy(lhs, text, n);
    lhs[n] = '\0';
    trim(lhs);
    if (!is_ident(lhs)) return 0;
    return parse_linear_rhs(equal + 1, rhs);
}

static int add_diff(dl_solver_t *dl, int u, int v, int64_t c) {
    return dl_add_diff(dl, u, v, c) == 0 ? 0 : -1;
}

static int add_equality(dl_solver_t *dl, int u, int v, int64_t c) {
    if (c == INT64_MIN) return -1;
    if (add_diff(dl, u, v, c) != 0 || add_diff(dl, v, u, -c) != 0) return -1;
    return 0;
}

static int apply_linear(dl_solver_t *dl, vc_symtab_t *st, const char *lhs,
                        const vc_linear_t *rhs) {
    int u = vc_var(st, lhs);
    if (u < 0) return -1;
    if (rhs->kind == VC_LINEAR_CONST) {
        if (dl_add_le(dl, u, rhs->value) != 0 || dl_add_ge(dl, u, rhs->value) != 0) return -1;
        return 0;
    }
    int v = vc_var(st, rhs->var);
    if (v < 0) return -1;
    if (rhs->kind == VC_LINEAR_VAR) return add_equality(dl, u, v, 0);
    return add_equality(dl, u, v, rhs->value);
}

/* 0 = encoded, 1 = valid but not representable in difference logic, -1 = error. */
static int add_pred_to_dl(dl_solver_t *dl, vc_symtab_t *st, const vc_pred_t *p) {
    int64_t c = 0;
    if (is_ident(p->lhs) && parse_int(p->rhs, &c)) {
        int u = vc_var(st, p->lhs);
        if (u < 0) return -1;
        if (strcmp(p->op, "<=") == 0) return add_diff(dl, u, 0, c);
        if (strcmp(p->op, "<") == 0) {
            if (c == INT64_MIN) return 1;
            return add_diff(dl, u, 0, c - 1);
        }
        if (strcmp(p->op, ">=") == 0) {
            if (c == INT64_MIN) return 0; /* vacuous for int64_t */
            return add_diff(dl, 0, u, -c);
        }
        if (strcmp(p->op, ">") == 0) {
            if (c == INT64_MAX) return 1;
            return add_diff(dl, 0, u, -(c + 1));
        }
        if (strcmp(p->op, "==") == 0) return add_equality(dl, u, 0, c);
        if (strcmp(p->op, "!=") == 0) return 1;
        return -1;
    }
    if (is_ident(p->lhs) && is_ident(p->rhs)) {
        int u = vc_var(st, p->lhs), v = vc_var(st, p->rhs);
        if (u < 0 || v < 0) return -1;
        if (strcmp(p->op, "<=") == 0) return add_diff(dl, u, v, 0);
        if (strcmp(p->op, "<") == 0) return add_diff(dl, u, v, -1);
        if (strcmp(p->op, ">=") == 0) return add_diff(dl, v, u, 0);
        if (strcmp(p->op, ">") == 0) return add_diff(dl, v, u, -1);
        if (strcmp(p->op, "==") == 0) return add_equality(dl, u, v, 0);
        if (strcmp(p->op, "!=") == 0) return 1;
    }
    return -1;
}

static int prove_diff_query(const dl_solver_t *dl, int u, int v, int64_t bound,
                            dl_solver_t *cex_out) {
    if (dl_prove_diff(dl, u, v, bound)) return 1;
    if (bound == INT64_MAX || bound == INT64_MIN) return -1;
    dl_solver_t copy = *dl;
    if (dl_add_diff(&copy, v, u, -(bound + 1)) != 0) return -1;
    if (!dl_check_sat(&copy)) return -1; /* no counterexample; do not invent one */
    if (cex_out) *cex_out = copy;
    return 0;
}

static int prove_equality_query(const dl_solver_t *dl, int u, int v, int64_t c,
                                dl_solver_t *cex_out) {
    if (c > INT64_MIN && c < INT64_MAX &&
        dl_prove_diff(dl, u, v, c) && dl_prove_diff(dl, v, u, -c)) return 1;
    /* Equality is negated by two integer difference queries. */
    if (c > INT64_MIN) {
        dl_solver_t copy = *dl;
        if (dl_add_diff(&copy, u, v, c - 1) == 0 && dl_check_sat(&copy)) {
            if (cex_out) *cex_out = copy;
            return 0;
        }
    }
    if (c < INT64_MAX) {
        dl_solver_t copy = *dl;
        if (dl_add_diff(&copy, v, u, -c - 1) == 0 && dl_check_sat(&copy)) {
            if (cex_out) *cex_out = copy;
            return 0;
        }
    }
    return -1;
}

static int prove_disequality_query(const dl_solver_t *dl, int u, int v, int64_t c,
                                   dl_solver_t *cex_out) {
    if (c > INT64_MIN && dl_prove_diff(dl, u, v, c - 1)) return 1;
    if (c < INT64_MAX && dl_prove_diff(dl, v, u, -c - 1)) return 1;
    if (c == INT64_MIN) return -1;
    dl_solver_t copy = *dl;
    if (add_equality(&copy, u, v, c) != 0) return -1;
    if (!dl_check_sat(&copy)) return -1;
    if (cex_out) *cex_out = copy;
    return 0;
}

/* 1 = proved, 0 = SAT counterexample, -1 = unproved/unsupported. */
static int prove_pred(const dl_solver_t *dl, const vc_symtab_t *st, const vc_pred_t *p,
                      dl_solver_t *cex_out) {
    int u = -1, v = 0;
    int64_t c = 0;
    if (is_ident(p->lhs) && parse_int(p->rhs, &c)) {
        u = vc_find_var(st, p->lhs);
        if (u < 0) return -1;
        if (strcmp(p->op, "==") == 0) return prove_equality_query(dl, u, 0, c, cex_out);
        if (strcmp(p->op, "!=") == 0) return prove_disequality_query(dl, u, 0, c, cex_out);
        if (strcmp(p->op, "<=") == 0) return prove_diff_query(dl, u, 0, c, cex_out);
        if (strcmp(p->op, "<") == 0) {
            if (c == INT64_MIN) return -1;
            return prove_diff_query(dl, u, 0, c - 1, cex_out);
        }
        if (strcmp(p->op, ">=") == 0) {
            if (c == INT64_MIN) return 1;
            return prove_diff_query(dl, 0, u, -c, cex_out);
        }
        if (strcmp(p->op, ">") == 0) {
            if (c == INT64_MAX) return -1;
            return prove_diff_query(dl, 0, u, -(c + 1), cex_out);
        }
        return -1;
    }
    if (is_ident(p->lhs) && is_ident(p->rhs)) {
        u = vc_find_var(st, p->lhs);
        v = vc_find_var(st, p->rhs);
        if (u < 0 || v < 0) return -1;
        if (strcmp(p->op, "==") == 0) return prove_equality_query(dl, u, v, 0, cex_out);
        if (strcmp(p->op, "!=") == 0) return prove_disequality_query(dl, u, v, 0, cex_out);
        if (strcmp(p->op, "<=") == 0) return prove_diff_query(dl, u, v, 0, cex_out);
        if (strcmp(p->op, "<") == 0) return prove_diff_query(dl, u, v, -1, cex_out);
        if (strcmp(p->op, ">=") == 0) return prove_diff_query(dl, v, u, 0, cex_out);
        if (strcmp(p->op, ">") == 0) return prove_diff_query(dl, v, u, -1, cex_out);
    }
    return -1;
}

static const char *match_tag(const char *line, const char *tag) {
    size_t tl = strlen(tag);
    if (strncmp(line, tag, tl) == 0 && (line[tl] == ':' || isspace((unsigned char)line[tl]))) {
        const char *p = line + tl;
        if (*p == ':') p++;
        while (*p && isspace((unsigned char)*p)) p++;
        return p;
    }
    return NULL;
}

static void append_guard(char *buf, size_t cap, size_t *pos, const char *cond) {
    if (*pos >= cap) return;
    int w = snprintf(buf + *pos, cap - *pos, "    require(%s);\n", cond);
    if (w > 0 && (size_t)w < cap - *pos) *pos += (size_t)w;
}

static void note_error(vericode_report_t *rep, int line, const char *message) {
    rep->parse_errors++;
    if (!rep->error[0]) {
        snprintf(rep->error, sizeof(rep->error), "line %d: %s", line, message);
    }
}

static int declaration_line(const char *line) {
    if (strcmp(line, "{") == 0 || strcmp(line, "}") == 0) return 1;
    if (strncmp(line, "fn ", 3) != 0 && strncmp(line, "ham ", 4) != 0 &&
        strncmp(line, "h\xc3\xa0m ", 5) != 0) return 0;
    size_t n = strlen(line);
    return n > 0 && line[n - 1] == '{';
}

/* ---- v11.0 attribute + signature-contract helpers ---- */

static int line_has_word(const char *line, const char *word) {
    size_t wl = strlen(word);
    if (wl == 0) return 0;
    const char *p = line;
    while ((p = strstr(p, word)) != NULL) {
        int left_ok = (p == line) || !(isalnum((unsigned char)p[-1]) || p[-1] == '_');
        int right_ok = !(isalnum((unsigned char)p[wl]) || p[wl] == '_');
        if (left_ok && right_ok) return 1;
        p += wl;
    }
    return 0;
}

static int is_allocation_call(const char *line) {
    static const char *words[] = {
        "malloc", "calloc", "realloc", "heap_alloc", "sa_alloc",
        "vn_epoch_arena_alloc", "arena_alloc", "alloc(", "cap_alloc"
    };
    for (size_t i = 0; i < sizeof(words) / sizeof(words[0]); i++) {
        if (line_has_word(line, words[i])) return 1;
    }
    return 0;
}

static int name_in_list(const char list[][32], int count, const char *name) {
    for (int i = 0; i < count; i++) {
        if (strcmp(list[i], name) == 0) return 1;
    }
    return 0;
}

/* 1 when the line writes to memory outside the function's own locals. */
static int is_external_store(const char *line, const char locals[][32], int nlocals) {
    static const char *stores[] = { "store8(", "store16(", "store32(", "store64(" };
    for (size_t i = 0; i < sizeof(stores) / sizeof(stores[0]); i++) {
        if (strstr(line, stores[i]) != NULL) return 1;
    }
    const char *eq = strchr(line, '=');
    if (!eq || eq == line) return 0;
    if (strchr(eq + 1, '=') != NULL) return 0; /* ==, <=, >=, != */
    if (strncmp(line, "let ", 4) == 0 || strncmp(line, "mut ", 4) == 0) return 0;
    if (strncmp(line, "return ", 7) == 0 || strncmp(line, "ret ", 4) == 0) return 0;
    char name[32];
    size_t n = (size_t)(eq - line);
    if (n == 0 || n >= sizeof(name)) return 0;
    memcpy(name, line, n);
    name[n] = '\0';
    trim(name);
    if (!is_ident(name)) return 0;
    if (name_in_list(locals, nlocals, name)) return 0;
    return 1;
}

/* Extract the value of a signature tag, stopping at the next " @tag". */
static int signature_tag_value(const char *text, const char *tag,
                               char *out, size_t cap) {
    size_t tl = strlen(tag);
    if (strncmp(text, tag, tl) != 0) return 0;
    const char *p = text + tl;
    if (*p == ':') p++;
    while (*p && isspace((unsigned char)*p)) p++;
    const char *end = p;
    while (*end) {
        if (end[0] == '@' && end > p && (end[-1] == ' ' || end[-1] == '\t')) break;
        end++;
    }
    size_t n = (size_t)(end - p);
    while (n > 0 && (isspace((unsigned char)p[n - 1]) || p[n - 1] == '{' ||
                     p[n - 1] == '}' || p[n - 1] == ';' || p[n - 1] == ',')) n--;
    if (n == 0 || n >= cap) return 0;
    memcpy(out, p, n);
    out[n] = '\0';
    return 1;
}

/* Parse a contract tag that sits on a function signature line.  Returns 1 when
 * a tag was recognised and processed. */
static int handle_signature_tag(const char *text, vc_symtab_t *st, dl_solver_t *dl,
                                vc_pred_t *ensures, char ensure_raw[][128], int *nens,
                                int *signature_contracts, vericode_report_t *rep,
                                int line_number) {
    char val[128];
    if (signature_tag_value(text, "@require", val, sizeof(val)) ||
        signature_tag_value(text, "@yeu_cau", val, sizeof(val))) {
        vc_pred_t pr;
        rep->requires_count++;
        (*signature_contracts)++;
        if (!parse_pred(val, &pr)) {
            note_error(rep, line_number, "malformed signature @require predicate");
        } else if (add_pred_to_dl(dl, st, &pr) < 0) {
            note_error(rep, line_number, "unsupported signature @require encoding");
        }
        return 1;
    }
    if (signature_tag_value(text, "@ensure", val, sizeof(val)) ||
        signature_tag_value(text, "@dam_bao", val, sizeof(val))) {
        vc_pred_t pr;
        (*signature_contracts)++;
        if (!parse_pred(val, &pr)) {
            note_error(rep, line_number, "malformed signature @ensure predicate");
        } else if (*nens < VC_MAX_ENSURES) {
            ensures[*nens] = pr;
            snprintf(ensure_raw[*nens], sizeof(ensure_raw[*nens]), "%s", val);
            (*nens)++;
        }
        return 1;
    }
    return 0;
}

vericode_status_t vericode_verify_source(const char *src, vericode_report_t *rep_out) {
    vericode_report_t rep;
    memset(&rep, 0, sizeof(rep));
    rep.status = VC_ERROR;
    if (!src) {
        snprintf(rep.error, sizeof(rep.error), "null source");
        if (rep_out) *rep_out = rep;
        return rep.status;
    }

    vc_symtab_t st;
    memset(&st, 0, sizeof(st));
    dl_solver_t dl;
    dl_init(&dl, VC_MAX_VARS);
    vc_pred_t ensures[VC_MAX_ENSURES];
    char ensure_raw[VC_MAX_ENSURES][128];
    int nens = 0;
    int unsupported = 0;
    int returns = 0;
    int line_number = 0;
    int fn_brace_depth = 0;
    int fn_pure = 0;
    int fn_zero_alloc = 0;
    char fn_locals[16][32];
    int fn_nlocals = 0;

    size_t spos = 0;
    int hw = snprintf(rep.synth_code, sizeof(rep.synth_code),
                      "// Track B synthesized ViNext guards\n");
    if (hw > 0 && (size_t)hw < sizeof(rep.synth_code)) spos = (size_t)hw;

    const char *p = src;
    while (*p) {
        const char *nl = strchr(p, '\n');
        size_t actual_len = nl ? (size_t)(nl - p) : strlen(p);
        size_t copy_len = actual_len < 255 ? actual_len : 255;
        char line[256];
        memcpy(line, p, copy_len);
        line[copy_len] = '\0';
        p = nl ? nl + 1 : p + actual_len;
        line_number++;
        if (actual_len >= sizeof(line)) {
            note_error(&rep, line_number, "line exceeds vericode parser bound");
            continue;
        }
        trim(line);
        if (!line[0]) continue;

        if (strncmp(line, "//", 2) == 0) {
            char *c = line + 2;
            while (*c && isspace((unsigned char)*c)) c++;
            const char *val = NULL;
            if ((val = match_tag(c, "@intent")) || (val = match_tag(c, "@y_dinh"))) {
                snprintf(rep.intent, sizeof(rep.intent), "%s", val);
            } else if ((val = match_tag(c, "@require")) || (val = match_tag(c, "@yeu_cau"))) {
                vc_pred_t pr;
                rep.requires_count++;
                if (!parse_pred(val, &pr)) {
                    note_error(&rep, line_number, "malformed @require predicate");
                } else {
                    int rc = add_pred_to_dl(&dl, &st, &pr);
                    if (rc < 0) note_error(&rep, line_number, "unsupported @require encoding");
                    else if (rc > 0) unsupported = 1;
                    append_guard(rep.synth_code, sizeof(rep.synth_code), &spos, val);
                }
            } else if ((val = match_tag(c, "@ensure")) || (val = match_tag(c, "@dam_bao"))) {
                vc_pred_t pr;
                if (!parse_pred(val, &pr)) {
                    note_error(&rep, line_number, "malformed @ensure predicate");
                } else if (nens >= VC_MAX_ENSURES) {
                    unsupported = 1;
                } else {
                    ensures[nens] = pr;
                    snprintf(ensure_raw[nens], sizeof(ensure_raw[nens]), "%s", val);
                    nens++;
                }
            } else if ((val = match_tag(c, "@assign"))) {
                char lhs[32];
                vc_linear_t rhs;
                if (!parse_assignment(val, 0, lhs, &rhs)) {
                    note_error(&rep, line_number, "malformed @assign");
                } else if (apply_linear(&dl, &st, lhs, &rhs) != 0) {
                    unsupported = 1;
                }
            }
            continue;
        }

        if (strcmp(line, "}") == 0) {
            if (fn_brace_depth > 0) fn_brace_depth--;
            continue;
        }
        if (strcmp(line, "{") == 0) {
            fn_brace_depth++;
            continue;
        }
        if (declaration_line(line)) {
            /* Function signature: @zero_alloc / @pure attributes and
             * @require/@ensure contracts written directly on the signature. */
            const char *q = line;
            while ((q = strstr(q, "@")) != NULL) {
                handle_signature_tag(q, &st, &dl, ensures, ensure_raw, &nens,
                                     &rep.signature_contracts, &rep, line_number);
                q++;
            }
            if (line_has_word(line, "@zero_alloc") || line_has_word(line, "@khong_cap_phat")) {
                rep.zero_alloc_count++;
                fn_zero_alloc = 1;
            }
            if (line_has_word(line, "@pure") || line_has_word(line, "@thuan_khiet")) {
                rep.pure_count++;
                fn_pure = 1;
            }
            fn_brace_depth = 1;
            fn_nlocals = 0;
            continue;
        }
        if (fn_brace_depth > 0) {
            if (fn_pure && is_external_store(line, fn_locals, fn_nlocals)) {
                rep.pure_violations++;
                note_error(&rep, line_number, "@pure function writes to memory outside its locals");
            }
            if (fn_zero_alloc && is_allocation_call(line)) {
                rep.zero_alloc_violations++;
                note_error(&rep, line_number, "@zero_alloc function calls an allocator");
            }
            for (const char *q = line; *q; q++) {
                if (*q == '{') fn_brace_depth++;
                else if (*q == '}') fn_brace_depth--;
            }
        }
        if (strncmp(line, "let ", 4) == 0 || strncmp(line, "mut ", 4) == 0) {
            const char *body = line + 4;
            char lhs[32];
            vc_linear_t rhs;
            if (!parse_assignment(body, 0, lhs, &rhs) || apply_linear(&dl, &st, lhs, &rhs) != 0) {
                unsupported = 1;
            } else if (fn_brace_depth > 0 && fn_nlocals < 16 &&
                       !name_in_list(fn_locals, fn_nlocals, lhs)) {
                snprintf(fn_locals[fn_nlocals], sizeof(fn_locals[0]), "%s", lhs);
                fn_nlocals++;
            }
            continue;
        }
        if (strncmp(line, "return ", 7) == 0 || strncmp(line, "ret ", 4) == 0) {
            const char *body = line[3] == ' ' ? line + 4 : line + 7;
            char lhs[32];
            vc_linear_t rhs;
            if (!parse_assignment(body, 1, lhs, &rhs) || returns++ > 0 ||
                apply_linear(&dl, &st, lhs, &rhs) != 0) unsupported = 1;
            continue;
        }
        /* Unknown executable syntax is not silently treated as a proof. */
        unsupported = 1;
    }

    if (nens == 0 && rep.intent[0] &&
        (strstr(rep.intent, "non-negative") || strstr(rep.intent, "khong am") ||
         strstr(rep.intent, "không âm"))) {
        vc_pred_t pr;
        if (parse_pred("ret >= 0", &pr) && nens < VC_MAX_ENSURES) {
            ensures[nens] = pr;
            snprintf(ensure_raw[nens], sizeof(ensure_raw[nens]), "ret >= 0");
            nens++;
        }
    }

    rep.vars_count = st.count;
    rep.ensures_count = nens;
    if (rep.parse_errors) {
        rep.status = VC_ERROR;
        if (rep_out) *rep_out = rep;
        return rep.status;
    }

    int refuted = 0, unproved = unsupported ? 1 : 0;
    for (int i = 0; i < nens; i++) {
        dl_solver_t cex;
        memset(&cex, 0, sizeof(cex));
        int ok = unsupported ? -1 : prove_pred(&dl, &st, &ensures[i], &cex);
        if (ok == 1) {
            rep.ensures_proved++;
        } else if (ok == 0) {
            refuted = 1;
            append_guard(rep.synth_code, sizeof(rep.synth_code), &spos, ensure_raw[i]);
            rep.guards_emitted++;
            if (!rep.counterexample[0]) {
                size_t cp = 0;
                int w = snprintf(rep.counterexample, sizeof(rep.counterexample),
                                 "violates '%.96s' with ", ensure_raw[i]);
                if (w > 0) cp = (size_t)w < sizeof(rep.counterexample) ? (size_t)w : sizeof(rep.counterexample) - 1;
                for (int vi = 0; vi < st.count && vi < 6; vi++) {
                    char piece[64];
                    int pw = snprintf(piece, sizeof(piece), "%s%.24s=%lld",
                                      vi ? ", " : "", st.names[vi],
                                      (long long)cex.model[vi + 1]);
                    if (pw > 0 && (size_t)pw < sizeof(piece) && cp + (size_t)pw < sizeof(rep.counterexample)) {
                        memcpy(rep.counterexample + cp, piece, (size_t)pw + 1u);
                        cp += (size_t)pw;
                    }
                }
            }
        } else {
            unproved = 1;
            append_guard(rep.synth_code, sizeof(rep.synth_code), &spos, ensure_raw[i]);
            rep.guards_emitted++;
        }
    }
    if (nens > 0 && !refuted && !unproved && rep.ensures_proved == nens) rep.status = VC_PROVED;
    else if (refuted) rep.status = VC_REFUTED;
    else rep.status = VC_GUARDED;
    if (rep_out) *rep_out = rep;
    return rep.status;
}

/* ------------------------------------------------------------------ *
 * ViNext v11.0: CondTerm rendering + loop-condition inference
 * ------------------------------------------------------------------ */
int vc_cond_term_render(const dl_unsat_core_t *core, const char *const *names,
                        vc_cond_term_t *out) {
    if (!out) return -1;
    out->count = 0;
    out->text[0] = '\0';
    if (!core) return -1;
    size_t pos = 0;
    for (int i = 0; i < core->count && i < VC_MAX_COND_TERMS; i++) {
        const dl_core_edge_t *e = &core->edges[i];
        char piece[96];
        char lu[24] = "v0", lv[24] = "v0";
        if (e->u > 0 && e->u <= VC_MAX_VARS && names && names[e->u - 1]) {
            snprintf(lu, sizeof(lu), "%s", names[e->u - 1]);
        } else if (e->u > 0) {
            snprintf(lu, sizeof(lu), "v%d", e->u);
        }
        if (e->v > 0 && e->v <= VC_MAX_VARS && names && names[e->v - 1]) {
            snprintf(lv, sizeof(lv), "%s", names[e->v - 1]);
        } else if (e->v > 0) {
            snprintf(lv, sizeof(lv), "v%d", e->v);
        }
        int w;
        if (e->v == 0) {
            w = snprintf(piece, sizeof(piece), "%s <= %lld", lu, (long long)e->c);
        } else if (e->u == 0) {
            w = snprintf(piece, sizeof(piece), "%s >= %lld", lv, (long long)-e->c);
        } else {
            w = snprintf(piece, sizeof(piece), "%s - %s <= %lld", lu, lv, (long long)e->c);
        }
        if (w <= 0 || (size_t)w >= sizeof(piece)) break;
        if (i > 0) {
            if (pos + 4u >= sizeof(out->text)) break;
            memcpy(out->text + pos, " && ", 4u);
            pos += 4u;
        }
        if (pos + (size_t)w >= sizeof(out->text)) break;
        memcpy(out->text + pos, piece, (size_t)w);
        pos += (size_t)w;
        out->text[pos] = '\0';
        out->count++;
    }
    return out->count;
}

int vc_infer_while_cond(int64_t init, int64_t step, int64_t limit, int strict_lt,
                        int64_t arr_len, char *out, size_t cap) {
    if (!out || cap == 0) return -1;
    int proved = dl_prove_loop_bounds(init, step, limit, strict_lt, arr_len);
    int w;
    if (step > 0) {
        w = snprintf(out, cap, strict_lt ? "i >= 0 && i < %lld" : "i >= 0 && i <= %lld",
                     (long long)arr_len);
    } else if (step < 0) {
        w = snprintf(out, cap, strict_lt ? "i < %lld && i >= 0" : "i <= %lld && i >= 0",
                     (long long)arr_len);
    } else {
        w = snprintf(out, cap, "step != 0");
    }
    (void)limit;
    if (w <= 0 || (size_t)w >= cap) return -1;
    return proved;
}
