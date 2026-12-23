# Phase 3 plan — Android System TTS Engine

Goal: make the whole voice pack usable from **vBook and every other reading
app** on the phone by exposing it as the device's text-to-speech engine.

## Scaffold status (landed 2026-12-23)

The `android/` tree in this repo is the working scaffold — build/usage in
`android/README.md`. What exists today:

- `VinextVoiceService` (`android.intent.action.TTS_SERVICE`) surfacing all
  **90** registry voices as `android.speech.tts.Voice`.
- `Router.kt` / `Chunker.kt` — line-faithful ports of `router/router.py` and
  `scripts/vi_text.py`, gated by **shared vectors** generated from the Python
  reference (30 router + 25 chunk cases, JUnit).
- **G2P, decided explicitly**: default flavor = *zero native code* —
  Vietnamese is a generated syllable table (`assets/g2p/vi_syllables.json.gz`,
  16,284 entries) produced by `scripts/gen_android_assets.py` from real
  sea-g2p output with an orthography round-trip gate (92 words) and a
  byte-parity gate (49/49 sentences). espeak-ng (GPL-3, Kokoro non-EN) is
  compiled only under `-PwithEspeakNg` (flavor `espeak`, JNI against
  `speak_lib.h` API rev 13) — the plain APK cannot fail on a missing `.so`
  because it ships none.
- Synthesis (phonemes → PCM via ONNX) is **phase 3.2**: the service runs the
  full pipeline to phonemes, logs it, then returns `ERROR_SYNTHESIS` — no
  placeholder audio. `synth/Synthesizer.kt` is the wiring point.
- CI (`.github/workflows/android.yml`): Python parity tests + plain-flavor
  JUnit/assemble on every push (the compile gate for the Kotlin side).

## Why a system TTS engine (and not a vBook plugin)

- vBook's plugin surface (`vbookext.me/api/plugin.json`) could not be verified
  from here; building on an unverifiable API is a single point of failure.
- An `android.intent.action.TTS_SERVICE` implementation is picked up by
  **every** app that uses the platform TTS API — vBook included — with zero
  per-app integration: Settings → Accessibility/Text-to-speech → select
  "Vinext Voice".
- The same registry (`voices/registry.json`) already contains everything the
  platform `Voice` objects need (language, gender, quality metadata).

## Target architecture

```
┌──────────────────────────────────────────────────────────┐
│ Reading apps (vBook, FBReader, Play Books, ...)          │
│      │  android.speech.tts.TextToSpeech (AIDL/binder)    │
├──────▼──────────────────────────────────────────────────┤
│ VinextVoiceService  (android.intent.action.TTS_SERVICE) │
│  ├─ VoiceManager   ← loads voices/registry.json          │
│  ├─ TextNormalizer ← port of scripts/vi_text.py (chunk)  │
│  ├─ EngineRouter   ← port of router/router.py (same      │
│  │                   weights, same fold(), unit-tested   │
│  │                   against the same fixtures)          │
│  └─ NativeCore (JNI)                                     │
│       ├─ ORT-Mobile: VieNeu Turbo/Nano int8 ONNX         │
│       ├─ ORT-Mobile: Kokoro int8 ONNX                    │
│       └─ MOSS codec decode → PCM 16-bit                  │
└──────────────────────────────────────────────────────────┘
```

Key classes (Kotlin):

| Class | Role |
|---|---|
| `VinextVoiceService` | extends `TextToSpeechService`; handles `onGetVoices`, `onLoadVoice`, `onIsValidVoiceName`, `onSynthesizeText`, `onGetDefaultVoiceNameFor` |
| `VoiceManager` | parses `voices/registry.json` → `List<android.speech.tts.Voice>` (`Voice(name, Locale, quality, networkRequired=false, ...)`; gender/age via `Voice.getFeatures()` — see mapping below) |
| `EngineRouter` | 1:1 port of `router/router.py` — same scoring table, same `fold()`; verified by sharing test vectors with the Python tests |
| `Chunker` | 1:1 port of `scripts/vi_text.py` (same 240 limit, same sentence rules) |
| `SynthPipeline` | per-engine session: load ONNX → infer chunk → decode → write `AudioTimestamp`/PCM into `SynthesisCallback` |
| `ModelStore` | app-private storage for downloaded weights; LRU cache, **one engine resident at a time** |

### Voice metadata mapping (registry → platform)

| Registry | Platform |
|---|---|
| `lang` (`vi`, `en-US`, `ja`, …) | `Locale.forLanguageTag(lang)` |
| `id` | voice name (stable across updates — never rename) |
| `gender` | feature string `"female"` / `"male"` (TTS features are stringly-typed) |
| `age` (phase 2) | feature string (`"age_child"`, …) or `Voice` age group via features |
| `license` | shown in the app's attribution screen (pull from LICENSES.md) |

## Synthesis flow

1. App calls `TextToSpeech.speak(text, …, voiceName)`.
2. `onSynthesizeText` → `Chunker` (≤240 chars, sentence boundaries).
3. For each chunk: `EngineRouter`-selected session produces PCM @ engine rate
   (48 kHz turbo / 24 kHz nano+kokoro); resample to the callback's requested
   rate via `AudioTrack`/SoX-lite or report 24/48 kHz as supported rates.
4. 0.30 s silence inserted between chunks (same as `scripts/synth_vi.py`).
5. Callback receives partial audio as it is produced → apps get streaming
   (vBook starts playing before the chapter finishes).

## Memory & performance budget (8 GB phone)

| Engine | Footprint (int8 ONNX, est.) | Strategy |
|---|---|---|
| VieNeu Turbo + MOSS codec | several hundred MB class (graphs + codec + KV cache) | resident only while its voices are active |
| VieNeu Nano | ~280 MB class (per HF card) | weak-CPU / battery-saver option |
| Kokoro-82M | < 200 MB class (82 M params + voices) | fast multilingual default |

Rules:
- **Load-on-demand, one engine resident** — `ModelStore` keeps a single active
  engine; switching voice families evicts the previous one (LRU).
- No model in RAM while TTS is idle (`onDone` → schedule unload after ~30 s).
- ONNX Runtime Mobile with NNAPI/CoreML delegates where available; CPU int8
  as the guaranteed path.
- All inference off the binder thread: worker `Executor` +
  `SynthesisCallback.done()` / `stop()` honored for fast app-side cancel.

## Delivery options for weights

1. **On-device download** (recommended): APK stays small; first launch of a
   voice family fetches its weights into app storage (same repos as
   `scripts/download_models.py`, same license screens).
2. Play Feature Delivery / AAB asset packs for the default voice family.
3. Never ship weights inside the git repo (see `.gitignore` + LICENSES.md).

## Roadmap inside phase 3

1. ~~Kotlin `Chunker` + `EngineRouter` ports with **shared test vectors**~~
   ✅ done (scaffold above: `Chunker.kt`, `Router.kt`, vectors + JUnit).
   Also done: G2P table + parity gates, registry → `Voice` mapping, espeak
   flavor wiring.
2. ONNX export validation: run each engine's ONNX in ORT-Mobile on-device and
   diff against the Python output on fixed inputs (SNR gate, like the
   ViNext twin methodology).
3. `VinextVoiceService` skeleton with Nano + Kokoro first (small graphs),
   then Turbo.
4. vBook verification pass: pick engine in system settings, read a chapter,
   confirm chunk streaming + voice switching mid-book.

## Omega upgrade (landed in this round)

New Kotlin modules (all unit-tested in CI):

| Module | Requirement |
|---|---|
| `Pronunciation.kt` + `assets/pronunciation.json` | Term expansion before G2P (HP → "hát pê"…), longest-first, case-insensitive, word-boundary lookarounds — byte-synced with `voices/pronunciation_dict.json`, parity vectors from the generator. |
| `LanguageSegmenter.kt` | Auto code-switching: kana→ja, CJK→zh (ja if kana), VN→vi, ASCII→EN/VN-signal, else inherit — (lang, chunk) sequence == Python `split_languages`. |
| `EngineMode.kt` + `BatteryPolicy` | Auto: Turbo→**Nano at <20 % battery or battery-saver**; manual Force Turbo / Force Nano always honoured (caller-pinned voices win). |
| `UtteranceBuffer.kt` | Coalesce chatty line-by-line reads: 150 ms quiet window, 300 ms forced flush — one back-to-back delivery, zero gaps. |
| `StreamingCoordinator.kt` + `LruArtifactCache.kt` | First chunk ≤60 chars, look-ahead 2 chunks on an executor, disk LRU (access-order, atomic `.part` rename) so re-reads cost 0 render. |
| `ModelStore.kt` + `EngineCatalog.kt` | Multi-file HF packages with real sizes from the HF tree API, SHA-256 verify, safe delete-while-in-use (waits for the last `release()`), in-memory LRU with close-on-evict, LicenseGuard. |
| `OrtBackend.kt` | NNAPI preferred, CPU fallback without crash (disaster #3), INT8 graphs load with no special flags; `onnxruntime-android` (MIT) from Maven. |
| `MainActivity.kt` | 1-tap `Settings.ACTION_TTS_SETTINGS`, 2-step hint, try-it pipeline box (Giọng Anime甜美 / Kể chuyện trầm / Đa ngôn ngữ presets), gear switch with live battery status, ModelStore rows (Tải về → Đang dùng → Gỡ / Xóa dữ liệu). |

`VinextVoiceService.onSynthesizeText` now runs the full pipeline above;
the final ONNX render step remains phase 3.2 (honest `ERROR_SYNTHESIS`,
never placeholder audio).

## Out of scope / non-goals

- vBook `plugin.json` integration (unverifiable API — revisit only if its
  docs become public and the TTS path proves insufficient).
- Root/magical system replacement — this is a normal user-selectable engine.
