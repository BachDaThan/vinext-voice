# VOICE_FX — pro-processing, emotion presets, QC, tone-color

Everything in this doc ships as real code: `scripts/voice_fx.py`,
`scripts/audio_qc.py`, `scripts/voice_convert.py` (numpy + scipy + soxr
only — no extra model, no extra license at runtime).

## Approaches compared (why DSP won)

| # | Approach | Verdict |
|---|---|---|
| **A** | **DSP-only transforms on the engine output** (pitch/speed/shelf/reverb/radio) | **Chosen.** Zero extra weights, MIT/BSD/LGPL pip deps only, runs on-device later (same math ports to Kotlin). |
| B | **Qwen3-TTS VoiceDesign prompt re-synthesis** (Apache-2.0 — license supplied by the project owner; **re-verify on the official model card before any use beyond documentation**) | Documented workflow only: generate *new* emotion samples from a text prompt, e.g. `"a young woman speaking softly with a warm, slightly sad tone, medium pace"`. No Qwen3 code/weights bundled. Mapping to this repo's presets below. |
| C | Per-emotion fine-tuned models | Rejected: needs training data + weights + another license surface. |

### Qwen3-TTS VoiceDesign prompt → preset mapping (documented workflow)

| Prompt idea (VoiceDesign style) | This repo's preset |
|---|---|
| "cheerful, upbeat, bright, energetic" | `cute` (pitch +2.2 st, speed 1.06, +2 dB shelf) |
| "sad, gentle, low energy, slow" | `sad` (pitch −2.0 st, speed 0.94, −2.5 dB) |
| "warm narrator, storytelling, intimate" | `warm` (pitch −1.0 st, −1 dB shelf) |
| "neutral, default, clear" | `normal` |

## Placing 1000 seeds on 90 voices (`gen_packs.py`)

A pack voice is a base voice plus a DSP seed, so what matters is that two seeds
of the same speaker do not sound alike. Each archetype has its own box inside
`SAFE_DSP_LIMITS`; three ways to place seeds in the boxes were compared by the
distance to the closest other seed of that speaker, the untouched voice
included (`python scripts/gen_packs.py --compare`):

| Placement | min | 5th percentile | median | seeds closer than 1 |
|---|---|---|---|---|
| line: one number moves all axes (the first six packs) | 0.48 | 0.85 | 2.10 | 68 |
| low-discrepancy sequence | 0.55 | 0.97 | 2.19 | 55 |
| **farthest point of 512 candidates (used)** | **2.36** | **2.86** | **3.69** | **0** |

One unit is 0.5 semitones, 4 % speed, 1.5 dB brightness or 0.08 reverb; radio
counts as 3. These units are an assumption about what one can just hear, not
the result of a listening test. All ways are deterministic and take under 2 s.

`tests/test_voice_packs.py` and the Kotlin `BlackSwanTest` run all 1000 seeds
on silence, empty audio, clicks, full-scale squares, NaN and infinity: the output stays
finite and at or below 0.999.

## DSP pipeline (`voice_fx.py`)

- `change_speed` — WSOLA time-stretch (45 ms frame, 12 ms search, hop = frame/2,
  bounded candidate search, `pos_a` clamped to `n-frame` — regression-tested).
- `change_pitch` — soxr resample by `ratio` + `change_speed(1/ratio)` (duration preserved).
- `brightness` — RBJ high-shelf biquad (âm sắc sáng/tối), S = 1.
- `reverb` — Schroeder: 4 combs (29.7/37.1/41.1/43.7 ms, `g = 10^(−3d/T60)`) → 2 allpass (5.0/1.7 ms, g = 0.7).
- `radio` — Butterworth band-pass 300–3400 Hz (order 4) + `tanh(1.8)` soft clip + peak 0.89.
- `insert_pauses` / `render_passages` — preallocated silence by `rhythm_delay`
  (from `vi_text.py`: `?!…—,;:`), cinematic pacing between sentences.
- Preset order: pitch → speed → brightness → reverb (documented, tested).

## QC (`audio_qc.py`)

`render_with_qc` = render once → check (NaN/inf, ≥3-sample clipping runs at
|y| ≥ 0.999, silence > 1.5 s in the core, duration-per-char ∈ [0.015, 0.30] s)
→ **retry only on clipping** (−1 dBFS). `qc_wav` reports metrics; `save_wav`
writes 16-bit PCM. Level policy: engines may peak at ±1.0 — clipping is a QC
finding, not auto-normalized away (identity-sensitive DSP must not be
normalized; see `cepstral_color_transfer` strength=0 test).

## Tone-color (`voice_convert.py`)

OpenVoice V2 (MIT, `myshell-ai/OpenVoice`) style pipeline, ONNX-exportable
math: STFT 1024/768 → Gaussian-smoothed log-magnitude envelope
(σ = 16 frames) → reference time-mean envelope mapped to the source
frequency axis → `mag_out = exp(log|X| + strength·delta)` with source phase
kept → ISTFT. `strength = 0` is bit-faithful (max diff ~3e-16 — tested).
Checkpoint fetched at runtime: `python3 scripts/download_models.py openvoice`
(`FETCH["openvoice"] = ["myshell-ai/OpenVoice"]`); without it the converter
raises with the exact pip/clone/prefetch commands — never a silent fake.

## Tests

- `tests/test_voice_fx.py` — WSOLA identity/duration, pitch preservation,
  shelf gain, reverb decay, radio band energy, presets order & ranges,
  pause insertion, `render_with_qc` attempts accounting.
- `tests/test_edge_suite.py` — 4000-char storm, clipping self-heal,
  license-injection guard (with router).
