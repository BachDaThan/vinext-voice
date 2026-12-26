/* Host test for the vendored ViNext voice SDK (gcc, no NDK, no Android).
 * Run via scripts/host_test_voice_sdk.sh. Exercises the exact kernels the
 * Android JNI bridge exposes: Vietnamese normalize, narrative router,
 * thermal governor PID, streaming FX block-invariance, STFT tone-color
 * identity at strength 0, and UTF-8 validation. Exit 0 = all pass. */
#include "../targets/voice_sdk/vinext_voice_sdk.h"
#include "../targets/voice_sdk/vxs_gate.h"
#include "../targets/voice_sdk/vxs_budget.h"
#include "../core/vericode_cert.h"
#include "../core/vericode.h"
#include <stdio.h>
#include <string.h>
#include <math.h>

static int failures = 0;
#define CHECK(cond, msg) do { \
    if (!(cond)) { failures++; printf("FAIL: %s\n", msg); } \
    else { printf("ok: %s\n", msg); } \
} while (0)

int main(void) {
    /* 1. Vietnamese normalize: digits + roman chapter, never truncated. */
    {
        char out[4096];
        size_t out_len = 0;
        const char *in = "Chương XII: giá 1.500.000 đồng lúc 15:30";
        int rc = vxs_normalize_vietnamese(in, strlen(in), out, sizeof(out), &out_len);
        CHECK(rc == 0, "normalize rc");
        CHECK((out_len > 0 && memchr(out, '1', out_len) == NULL) ||
              strstr(out, "một") != NULL, "normalize expands digits");
        printf("   -> %.*s\n", (int)out_len, out);
        char tiny[4]; size_t tl = 0;
        CHECK(vxs_normalize_vietnamese(in, strlen(in), tiny, sizeof(tiny), &tl) != 0,
              "normalize fails closed on small buffer (no silent truncation)");
    }

    /* 2. Narrative router: narration / dialogue / thought / system. */
    {
        vxs_router_t router;
        vxs_router_init(&router, 42);
        const char *text = "Trời tối. \"Đi thôi nào!\" Linh nói. (Hắn nghĩ thầm.) [Hệ thống: +10 EXP]";
        vxs_segment_t segs[VXS_MAX_SEGMENTS];
        size_t count = 0;
        int rc = vxs_router_route(&router, text, strlen(text), segs, VXS_MAX_SEGMENTS, &count);
        CHECK(rc == 0 && count >= 3, "router segments passage");
        int kinds = 0;
        for (size_t i = 0; i < count; i++) kinds |= 1 << segs[i].kind;
        CHECK((kinds & (1 << VXS_SEGMENT_DIALOGUE)) != 0, "router sees dialogue");
        if (count) printf("   segments=%zu kinds-mask=%d\n", count, kinds);
        /* Upstream contract (verified on host): segments carry byte ranges
         * that exclude the delimiters (" ( ) [ ]), so they are monotonic
         * and in-bounds but do NOT tile the input. Gaps are punctuation
         * only -- the Kotlin layer speaks segment texts and ignores gaps. */
        size_t prev_end = 0; int ordered = 1;
        for (size_t i = 0; i < count; i++) {
            if (segs[i].offset < prev_end) ordered = 0;
            if (segs[i].offset + segs[i].length > strlen(text)) ordered = 0;
            prev_end = segs[i].offset + segs[i].length;
        }
        CHECK(ordered, "router segments monotonic in-bounds (delimiters excluded)");
        /* Same character name keeps the same id across calls. */
        uint32_t a = 0, b = 0;
        vxs_router_character(&router, "Linh", &a);
        vxs_router_character(&router, "Linh", &b);
        CHECK(a == b, "router character id stable");
    }

    /* 3. Thermal governor: hot battery throttles, invalid input fails safe. */
    {
        vxs_thermal_governor_t gov;
        vxs_thermal_init(&gov, 39.0);
        vxs_thermal_decision_t d;
        CHECK(vxs_thermal_update(&gov, 36.0, 80.0, 1.0, &d) == 0 && d.recommended_threads >= 4,
              "governor cool keeps threads");
        for (int i = 0; i < 5; i++) vxs_thermal_update(&gov, 42.0, 50.0, 1.0, &d);
        /* Upstream PID at 42C: scale ~0.75 -> threads 6, throttled, cooldown. */
        CHECK(d.throttled == 1 && d.recommended_threads < 8 && d.cooldown_ms > 0,
              "governor hot throttles with cooldown");
        vxs_thermal_decision_t bad;
        CHECK(vxs_thermal_update(&gov, NAN, 50.0, 1.0, &bad) != 0 &&
              bad.recommended_threads == 1, "governor NaN fails conservative");
        vxs_thermal_decision_t low;
        vxs_thermal_update(&gov, 36.0, 5.0, 1.0, &low);
        CHECK(low.frequency_scale <= 0.5f + 1e-6f, "governor low battery caps scale");
    }

    /* 4. Streaming FX: block-wise == one-shot; flush drains the tail. */
    {
        enum { N = 24000 };
        static int16_t in[N], whole[N * 2], blocked[N * 2];
        for (int i = 0; i < N; i++) in[i] = (int16_t)(12000.0 * sin(2.0 * 3.14159265 * 220.0 * i / 24000.0));
        vxs_voice_fx_t fx1; vxs_fx_init(&fx1, 24000);
        vxs_fx_set_reverb(&fx1, 0.3f); vxs_fx_set_radio(&fx1, 1u, 1.8f);
        size_t w = vxs_fx_process(&fx1, in, whole, N, N * 2);
        size_t wf = 0;
        for (int g = 0; g < 64; g++) { size_t p = vxs_fx_flush(&fx1, whole + w + wf, N * 2 - w - wf); if (!p) break; wf += p; }
        vxs_voice_fx_t fx2; vxs_fx_init(&fx2, 24000);
        vxs_fx_set_reverb(&fx2, 0.3f); vxs_fx_set_radio(&fx2, 1u, 1.8f);
        size_t b = 0;
        for (int off = 0; off < N; off += 2400) {
            int n = N - off < 2400 ? N - off : 2400;
            b += vxs_fx_process(&fx2, in + off, blocked + b, (size_t)n, N * 2 - b);
        }
        size_t bf = 0;
        for (int g = 0; g < 64; g++) { size_t p = vxs_fx_flush(&fx2, blocked + b + bf, N * 2 - b - bf); if (!p) break; bf += p; }
        CHECK(w + wf == b + bf, "fx streaming total == one-shot total");
        double maxdiff = 0;
        size_t m = w + wf < b + bf ? w + wf : b + bf;
        for (size_t i = 0; i < m; i++) { double d = fabs((double)whole[i] - (double)blocked[i]); if (d > maxdiff) maxdiff = d; }
        printf("   fx max |whole-blocked| = %.1f LSB over %zu samples\n", maxdiff, m);
        CHECK(maxdiff <= 2.0, "fx block-boundary invariant (<=2 LSB)");
        int finite = 1; int peak = 0;
        for (size_t i = 0; i < m; i++) { int a = blocked[i] < 0 ? -(int)blocked[i] : blocked[i]; if (a > peak) peak = a; }
        CHECK(finite && peak <= 32767, "fx output bounded");
    }

    /* 5. Tone-color: strength 0 is an exact copy. */
    {
        enum { N = 8192 };
        static int16_t sig[N], out[N + 1024];
        for (int i = 0; i < N; i++) sig[i] = (int16_t)(9000.0 * sin(2.0 * 3.14159265 * 330.0 * i / 24000.0));
        vxs_stft_t stft; vxs_stft_init(&stft, 24000);
        static vxs_stft_workspace_t ws;
        size_t produced = 0;
        int rc = vxs_tone_color_transfer(&stft, sig, N, sig, N, 0.0f, out, N + 1024, &produced, &ws);
        CHECK(rc == 0, "tone-color rc");
        int same = produced >= (size_t)N;
        for (int i = 0; same && i < N; i++) if (out[i] != sig[i]) same = 0;
        CHECK(same, "tone-color strength 0 exact copy");
    }

    /* 6. UTF-8 validation rejects garbage (JNI layer relies on this). */
    {
        const char *ok = "Tiếng Việt có dấu";
        const char bad[] = {(char)0xFF, (char)0xFE, 'x'};
        /* vxs_utf8_validate is internal; exercise via normalize failure. */
        char out[64]; size_t ol = 0;
        CHECK(vxs_normalize_vietnamese(ok, strlen(ok), out, sizeof(out), &ol) == 0, "utf8 vn ok");
        CHECK(vxs_normalize_vietnamese(bad, sizeof(bad), out, sizeof(out), &ol) != 0, "utf8 garbage rejected");
    }

    /* 7. v11.0 single gate: accepted / rejected accounting is fail-closed. */
    {
        vxs_gate_stats_t stats;
        vxs_gate_stats_init(&stats);
        char buf[8] = {0};
        CHECK(vxs_gate_enter(buf, sizeof(buf), 7u, 7u, &stats) == 0, "gate accepts a live buffer");
        CHECK(vxs_gate_enter(NULL, 8u, 7u, 7u, &stats) != 0, "gate rejects a null pointer");
        CHECK(vxs_gate_enter(buf, 0u, 7u, 7u, &stats) != 0, "gate rejects a zero length");
        CHECK(vxs_gate_enter(buf, 8u, 6u, 7u, &stats) != 0, "gate rejects a stale epoch");
        CHECK(stats.accepted == 1 && stats.rejected == 3, "gate statistics count every outcome");

        uint8_t arena[64] = {0};
        vn_genspan_t span = vn_genspan_pack(8u, 16u, 3u);
        stats.accepted = stats.rejected = 0;
        CHECK(vxs_gate_enter_span(arena, span, 3u, &stats) == arena + 8, "span gate returns the live pointer");
        CHECK(vxs_gate_enter_span(arena, span, 4u, &stats) == NULL, "span gate rejects a recycled generation");
        CHECK(stats.accepted == 1 && stats.rejected == 1, "span gate statistics");
    }

    /* 8. v11.0 @budget tier coupling stays inside the declared envelope. */
    {
        VXS_BUDGET_DECLARE(budget, 100000u, 45u);
        vxs_thermal_decision_t cool;
        memset(&cool, 0, sizeof(cool));
        cool.frequency_scale = 1.0f;
        CHECK(vxs_governor_budget(&budget, &cool, 35.0) == 0, "budget allowed when cool");
        CHECK(vxs_budget_degraded(&budget) == 0, "budget keeps full accuracy when cool");
        CHECK(vxs_budget_reserve(&budget, 1000u) == 0, "budget reserves when cool");
        vxs_thermal_decision_t hot = cool;
        hot.frequency_scale = 0.4f;
        CHECK(vxs_governor_budget(&budget, &hot, 35.0) == -1, "budget fails closed at low frequency scale");
        CHECK(vxs_budget_fail_closed(&budget) == 1, "budget marks fail-closed");
        VXS_BUDGET_DECLARE(over, 100000u, 40u);
        CHECK(vxs_governor_budget(&over, &cool, 41.0) == -1, "budget fails closed above the thermal cap");
    }

    /* 9. v11.0 VeriCode certificate: .vndelta patches are signed and verified. */
    {
        static uint8_t seed[48];
        static slh_pk_t pk;
        static slh_sk_t sk;
        for (int i = 0; i < 48; i++) seed[i] = (uint8_t)(0x11 * (i + 1));
        slh_keygen(seed, &pk, &sk);

        static const char payload_text[] = "{\"dictionary\":{\"AI\":\"ây ai\"}}";
        static uint8_t cert[VC_CERT_HEADER_BYTES + VC_CERT_MAX_PROOF + SLH_SIG_BYTES];
        static const char proof[] = "unsat-core: none";
        size_t cert_len = vc_cert_build((const uint8_t *)payload_text, sizeof(payload_text) - 1,
                                        VC_PROVED, (const uint8_t *)proof, sizeof(proof) - 1,
                                        &sk, cert, sizeof(cert));
        CHECK(cert_len > VC_CERT_HEADER_BYTES, "certificate built");
        CHECK(vc_cert_verify((const uint8_t *)payload_text, sizeof(payload_text) - 1,
                             cert, cert_len, &pk) == 1, "certificate verifies");
        /* A single flipped payload byte must be rejected (fail-closed). */
        char tampered[sizeof(payload_text)];
        memcpy(tampered, payload_text, sizeof(payload_text));
        tampered[3] ^= 0x01;
        CHECK(vc_cert_verify((const uint8_t *)tampered, sizeof(payload_text) - 1,
                             cert, cert_len, &pk) != 1, "tampered payload rejected");
        /* A truncated certificate must not verify either. */
        CHECK(vc_cert_verify((const uint8_t *)payload_text, sizeof(payload_text) - 1,
                             cert, VC_CERT_HEADER_BYTES, &pk) != 1, "truncated certificate rejected");
    }

    printf(failures ? "HOST TEST: %d FAILURES\n" : "HOST TEST: ALL PASS\n", failures);
    return failures ? 1 : 0;
}
