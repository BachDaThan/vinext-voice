# Router & Registry design

Contract: `voices/registry.json` is the single source of truth for voice
metadata. `router/router.py` (Python, stdlib-only) and the future Android TTS
engine (Kotlin, same JSON) both consume it.

## 1. Registry schema (`vinext-voice.registry/1`)

```jsonc
{
  "schema": "vinext-voice.registry/1",
  "engines": {
    "vizipvoice": {                   // ViZipVoice INT8, 24 kHz, Apache-2.0
      "repo": "BachDaThan/ViZipVoice-ONNX-INT8",
      "license": "Apache-2.0", "sample_rate": 24000,
      "role": "quality", "steps": 8, "clone_seconds": [3, 8],
      "default_voice": "adam_bua"      // preset_index 0..29 of the package
    },
    "piper-vi": {                     // Piper VITS, 22.05 kHz, MIT
      "repo": "rhasspy/piper-voices",
      "license": "MIT", "sample_rate": 22050,
      "role": "fast_engine", "default_voice": "vais1000",
      "model": "vi/vi_VN/vais1000/medium/vi_VN-vais1000-medium.onnx"
    },
    "kokoro": { "repo": "onnx-community/Kokoro-82M-v1.0-ONNX",
                 "license": "Apache-2.0", "sample_rate": 24000,
                 "default_voice": "af_heart" }
  },
  "defaults": {                       // language -> voice id fallback
    "vi": "vizipvoice:adam_bua",
    "en": "kokoro:af_heart"
  },
  "voices": [                         // sorted by (engine, id); no timestamps
    {
      "id": "vizipvoice:truc_ly",     // "<engine>:<engine-native voice key>"
      "engine": "vizipvoice",
      "name": "Trúc Ly",              // display name
      "voice": "Trúc Ly",             // what scripts/synth_vi.py --voice accepts
      "preset_index": 3,              // position in the package's 30 prompts
      "clone": true,                  // 3–8 s reference clip may replace it
      "fast_engine": "piper-vi",      // the one-pass alternative for this voice
      "aliases": ["vieneu-turbo:Trúc Ly"],   // retired ids, still accepted
      "lang": "vi",                   // BCP-47-ish: vi, en-US, en-GB, ja, ...
      "gender": "female",             // male | female (required)
      "region": "bac",                // vi only: bac | trung | nam | null
      "style": "tu_nhien",            // vi only: tu_nhien | doc_truyen | tin_tuc | null
      "age": null,                    // schema-ready; filled when character
                                      // voices (phase 2) carry age labels
      "license": "Apache-2.0",
      "description": "Nữ · Bắc · Phong cách tự nhiên",
      "featured": 2                   // optional: engine author's ranking
    }
  ]
}
```

Generation: `scripts/gen_registry.py`
- `vizipvoice` entries come from the factual reference
  `voices/ref_vizipvoice_voices.json` (33 speakers → 30 package presets, plus the
  36 retired `vieneu-*` ids as aliases) — offline and deterministic.
- `kokoro` entries come from a **live HF listing** when reachable; otherwise from
  the bundled reference (`voices/ref_kokoro_voices.json`, provenance inside).
- `piper-vi` is an engine, not a voice pool: the 33 Vietnamese voices name it as
  `fast_engine`, so `pick_voice(engine="piper-vi")` resolves through
  `_engine_matches` (engine **or** fast_engine) instead of returning nothing.
- Output is deterministic (no timestamps, stable sort) — guarded by
  `tests/test_registry.py`; the Android asset is a byte copy of this file.

## 2. Selection algorithm — three approaches compared

**A. Hard filter on all attributes**
Filter the pool by lang ∧ gender ∧ region ∧ style ∧ engine; take the first.

- ✗ Over-constrained requests (`lang=vi, age=child` today) return an *empty*
  set — the caller gets nothing and crashes or silently misbehaves.
- ✗ "First match" depends on file order; order changes → voice changes.
- ✅ Simple, fast.

**B. Hard filter on language (+engine), weighted score on soft attributes** ← **chosen**
Language is a capability boundary (a Kokoro voice cannot read Vietnamese), so it
stays a hard filter. Everything else is a preference: score each candidate and
take the max; ties break by engine rank (vizipvoice beats kokoro beats piper-vi at equal
evidence), then deterministically by id.

- ✅ Never fails on soft constraints: you always get the closest voice.
- ✅ Deterministic: same request → same voice (tested with 20 replays).
- ✅ Explainable: `explain=True` / `--explain` returns the full ranked list —
  the UI can show "why this voice".
- ✅ Weights are one table; adding a new attribute (e.g. `character`) is a
  single score term.
- ✗ A wrong-but-plausible voice can win when the pool is thin (mitigated by
  returning evidence via `--explain`, and by phase-2 character pools).

**C. Cascade tiers (model preference → filter → default)**
Try tier 1: preferred engine + exact filter; tier 2: any engine + filter;
tier 3: defaults.

- ✅ Predictable when tiers are well-defined.
- ✗ Tier boundaries are arbitrary ("preferred engine" vs "any" — who decides?)
  and the final answer hides *which* tier fired.
- ✗ Same empty-set failure as A inside each tier unless every tier degrades.

**Decision: B**, with A's language hard-filter and C's explicit-engine
constraint folded in (an explicit `engine=` never falls back to another
engine — tested). Scoring table:

| Term | Weight | Notes |
|---|---|---|
| `id ∈ prefer` (explicit user/UI choice) | +100 | wins outright |
| gender match | +6 | |
| region match | +4 | `fold()` makes `Bac == Bắc` |
| style match | +4 | |
| age match | +3 | dormant until phase-2 voices carry age |
| `featured` rank | +(8 − featured) × 0.1 | author's recommendation order, tie-break flavor |
| language mismatch | **filter out** | not a score |
| engine mismatch (when requested) | **filter out** | not a score |

Tie-break order after the score: **engine rank** (vizipvoice → kokoro → piper-vi; at
equal evidence the quality engine wins, never the id order) → id (lexicographic,
deterministic).

Fallback: empty candidate set → `defaults[lang]` (only when no explicit
engine) → else `LookupError` with the known-language list. The router never
returns a wrong-language voice silently.

### Known limitation (documented, not hidden)

`lang` is the voice's **native** language tag. VieNeu can *technically* speak
English (bilingual training), but its voices are tagged `vi`; requesting
`lang=en, engine=vizipvoice` correctly yields no candidates. Workarounds
today: pick the voice directly in `synth_vi.py`; phase 2 may add a
`langs_extra` field once quality is measured.

## 3. Text chunking (Vietnamese naturalness)

VieNeu documents ~250 chars per `infer()` call. `scripts/vi_text.py` packs
long text into ≤240-char chunks:

1. normalize whitespace (book line-wraps are meaningless to TTS; punctuation —
   which drives prosody — is kept);
2. split into sentences (`. ! ? …` + closing quotes);
3. pack greedily; an oversized sentence falls back to clause splits (`, ; :`),
   then word splits.

Chosen over fixed windows (cuts sentences/cues → the "cấn" artifact) and over
dependency-parse segmentation (needs an NLP model, no benefit for a
character-limit split). Invariant tested: joining chunks with a space
reproduces the normalized input exactly — no text is lost or invented.
Emotion cues (`[cười]`, `[thở dài]`, `[hắng giọng]`) pass through untouched.

## 4. Tests

`python -m unittest discover -s tests -v` — 51 tests:

- `test_router.py` — hard language filter, soft scoring, diacritic folding
  (incl. `đ→d`), determinism, explicit-engine constraint, engine-rank tie-break,
  fallbacks, explain ordering.
- `test_vi_text.py` — limit, reassembly invariant, cue integrity, oversize
  hard-split, reading-pitfall warnings (digits/dates/times/abbrevs/length).
- `test_registry.py` — schema, unique ids, defaults resolve, Japanese +
  Chinese presets present, bundled Kokoro ref covers the official 54 voices,
  **license guard** (only `Apache-2.0 | MIT | CC-BY-4.0` allowed; CC-BY-NC/AGPL
  and banned repos are rejected if they ever appear), stable sort, no
  timestamps.
