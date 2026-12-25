#ifndef GENESIS_AI_TRAIN_H
#define GENESIS_AI_TRAIN_H

#include <stddef.h>
#include <stdint.h>

/* Pillar 14a: Hinton Forward-Forward (backprop-free, local per-layer goodness) */
#define FF_IN  4
#define FF_H1  16
#define FF_H2  12

typedef struct {
    float w1[FF_H1][FF_IN], b1[FF_H1];
    float w2[FF_H2][FF_H1], b2[FF_H2];
    float theta;
} ff_net_t;

void  ff_init(ff_net_t *net, float theta);
void  ff_train_step(ff_net_t *net, const float x[FF_IN], int is_pos, float lr);
float ff_goodness(const ff_net_t *net, const float x[FF_IN]);
int   ff_predict_xor(const ff_net_t *net, float a, float b);

/* Pillar 14b: MeZO (O(1)-memory zeroth-order SPSA using seed-regenerated Rademacher z) */
typedef double (*mezo_loss_fn)(const double *theta, int dim, void *ctx);
double mezo_optimize(double *theta, int dim, mezo_loss_fn loss, void *ctx,
                     int steps, double lr, double eps, uint64_t seed);

/* Pillar 14c: One-Shot Dataset Distillation (1 synthetic prototype per class) */
void oneshot_distill_centroids(const float *data, const int *labels, int n, int dim,
                               int n_classes, float *protos_out);
int  oneshot_predict(const float *x, const float *protos, int n_classes, int dim);

/* Pillar 14d & 16: Binary HDC Vector Memory (2048-bit) + CRC32 FlashDB-style store */
#define HDC_WORDS 32 /* 32 * 64 = 2048 bits */
typedef struct { uint64_t w[HDC_WORDS]; } hdc_vec_t;

void hdc_random(hdc_vec_t *v, uint64_t seed);
void hdc_bind(const hdc_vec_t *a, const hdc_vec_t *b, hdc_vec_t *out);
void hdc_permute(const hdc_vec_t *a, int shift, hdc_vec_t *out);
void hdc_bundle(const hdc_vec_t *vecs, int count, hdc_vec_t *out);
int  hdc_hamming(const hdc_vec_t *a, const hdc_vec_t *b);
int  hdc_query_nearest(const hdc_vec_t *q, const hdc_vec_t *items, int n, int *best_dist);

#define FLASHDB_MAX 64
typedef struct {
    char      key[32];
    hdc_vec_t vec;
    uint32_t  crc32;
} flashdb_rec_t;

int  flashdb_append(const char *path, const char *key, const hdc_vec_t *v);
int  flashdb_load(const char *path, flashdb_rec_t *recs, int max_recs);
uint32_t crc32_ieee(const void *data, size_t len);

#endif
