> **Engine note (11.0).** This document was written when the Vietnamese engines
> were VieNeu v3 Turbo / v3 Nano. Both are retired: the flow-matching ViZipVoice
> (24 kHz, `OrtZipVoiceSynthesizer.kt`) and the one-pass Piper-Vi (22.05 kHz,
> `OrtPiperSynthesizer.kt`) replaced them, and the names below have been updated.
> Latency and temperature figures in §"field logs" were measured on the old
> engines; treat them as history, not as claims about the new ones.

# Phase 3 plan — Android System TTS Engine

Goal: make the whole voice pack usable from **vBook and every other reading
app** on the phone by exposing it as the device's text-to-speech engine.

## Status

The `android/` tree in this repo is a working engine — build/usage in
`android/README.md`. What exists today:

- `VinextVoiceService` (`android.intent.action.TTS_SERVICE`) surfacing the
  voices it can really speak: the presets of every downloaded engine plus the
  voices of every downloaded pack. When the wanted VieNeu engine is missing, or
  the mode asks for the other one, the voice of the same name or else a similar
  one of the other engine speaks.
- `Router.kt` / `Chunker.kt` — line-faithful ports of `router/router.py` and
  `scripts/vi_text.py`, gated by **shared vectors** generated from the Python
  reference (30 router + 25 chunk cases, JUnit).
- **G2P, decided explicitly**: default flavor = *zero native code* —
  Vietnamese is a generated syllable table (`assets/g2p/vi_syllables.json.gz`,
  16,284 entries) produced by `scripts/gen_android_assets.py` from real
  sea-g2p output with an orthography round-trip gate (92 words) and a
  byte-parity gate (49/49 sentences). Kokoro's languages have G2Ps of their own
  in pure Kotlin (`g2p/IntlG2p.kt`, table in `android/README.md`). espeak-ng
  (GPL-3) is not used by them; it is compiled only under `-PwithEspeakNg` (flavor `espeak`, JNI against
  `speak_lib.h` API rev 13) — the plain APK cannot fail on a missing `.so`
  because it ships none.
- Synthesis on ONNX Runtime: `synth/OrtPiperSynthesizer.kt`, `OrtZipVoiceSynthesizer.kt`
  (with the streaming MOSS codec) and `KokoroSynthesizer.kt`. The CI job `model`
  compares each with Python on the real weights.
- CI (`.github/workflows/android.yml`): Python parity tests + plain-flavor
  JUnit/assemble on every push (the compile gate for the Kotlin side).

## Current optimization pass

The current branch adds adaptive CPU threading, a measured first-PCM TTFA
readout, idle PCM-cache trimming, Material 3 DayNight UI, and Balanced / High
Speed / Battery Saver quick controls without removing the old modes. Quantized
ViZipVoice/Kokoro graphs can try NNAPI with CPU fallback; floating-point graphs keep
CPU by default. XNNPACK is an explicit opt-in, not a blind default, and NNAPI
FP16 is off by default. No new latency, thermal, battery, or voice-quality claim
is made without an on-device measurement.

The native-Android optimization pass also applies the transferable parts of
mobile-game practice without Unity: bounded ownership-aware PCM and ORT input
buffer pools, a short silent post-load warm-up on the renderer, and a verified
low-latency `AudioTrack` path with conservative device/rate checks and a safe
fallback. Unity's DSP mixer/static SoundPool model is not forced onto streaming
TTS. These are structural optimizations, not measured device-performance
claims; chunking, foreground-service behavior, voices, downloads, settings,
and engine fallback remain intact.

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
│       ├─ ORT-Mobile: ViZipVoice/Piper-Vi int8 ONNX         │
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
| `ModelStore` | app-private storage for downloaded weights; LRU cache. The system service pins Piper-Vi after its first load; other engines remain on demand |

### Voice metadata mapping (registry → platform)

| Registry | Platform |
|---|---|
| `lang` (`vi`, `en-US`, `ja`, …) | `Locale.forLanguageTag(lang)`; Vietnamese is exposed as `vi-VN` |
| `id` | stable alias accepted by synthesis; the Android-visible name also contains engine, gender and age when known |
| `gender` | feature string `"female"` / `"male"` (TTS features are stringly-typed), plus `Nam`/`Nữ` in the visible name |
| `age` (phase 2) | feature string (`"age_child"`, …) or `Voice` age group via features |
| `license` | shown in the app's attribution screen (pull from LICENSES.md) |

## Synthesis flow

1. App calls `TextToSpeech.speak(text, …, voiceName)`.
2. `onSynthesizeText` → `Chunker` (≤240 chars, sentence boundaries).
3. For each chunk: `EngineRouter`-selected session produces PCM @ engine rate
   (24 kHz ViZipVoice + Kokoro / 22.05 kHz Piper-Vi); resample to the callback's requested
   rate via `AudioTrack`/SoX-lite or report 24/48 kHz as supported rates.
4. 0.30 s silence inserted between chunks (same as `scripts/synth_vi.py`).
5. Callback receives partial audio as it is produced → apps get streaming
   (vBook starts playing before the chapter finishes). ViZipVoice emits while the
   autoregressive model runs; Piper-Vi/Kokoro emit decoded PCM in 100 ms pieces.
   Piper-Vi still needs its flow latent complete before decoding, so a streaming
   decoder would be required for true latent-level TTFA reduction.
6. The renderer keeps only two chunks ahead. `QUEUE_FLUSH`/`onStop()` cancels
   the active generation and stops further callback writes without waiting for
   native inference. Standard System TTS does not expose the reader's next
   utterance; cross-utterance prefetch needs a ViNext Dub-specific param/API.

## Memory & performance budget (8 GB phone)

| Engine | Footprint (int8 ONNX, est.) | Strategy |
|---|---|---|
| ViZipVoice + Vocos vocoder | ~183 MB (INT8 text encoder 5.3 MB, INT8 flow decoder 124 MB, Vocos 54 MB, 30 prompts) | resident only while its voices are active |
| Piper-Vi | ~63 MB (VITS medium, FP32) | weak-CPU / battery-saver option; one pass, ~100 ms per sentence |
| Kokoro-82M | < 200 MB class (82 M params + voices) | `model_uint8.onnx` is the shipped quantized asset |

Rules:
- **Pinned lightweight fallback** — the system service keeps Piper-Vi resident
  after its first load, so changing speaker or returning from another engine
  does not reload Piper-Vi. Other engines load on demand; unpin on service destroy.
- **Bounded preview retention** — the visible control panel retains at most one
  engine used by its preview, without loading or warming it early. Selection is
  reported after adaptive/manual fallback, so a ViZipVoice pack that falls back to
  Piper-Vi retains Piper-Vi rather than the missing ViZipVoice engine. The lease is released
  when the activity is destroyed; an old activity cannot release a newer lease.
  Service pins and active ModelStore leases still take precedence, and normal
  idle cleanup resumes after release. This is a RAM/latency trade-off, not a
  promise that every first render will be fast.
- Models without a service pin or preview lease are unloaded after about 30 s of
  silence (`onDone` → idle timer), and the 64 MB PCM LRU is trimmed at the same
  idle point. A pinned Piper-Vi or retained preview engine is the deliberate RAM
  trade-off for lower voice-switch latency; an active render is never closed for
  cleanup.
- `VinextVoiceTTFA` logcat diagnostics separate model load/reuse, render, whole-
  chunk DSP and first-PCM hand-off timings. Coloured audio still waits for the
  whole chunk because reverb/radio normalization is not safely streamable.
- ONNX Runtime Mobile uses CPU as the guaranteed path. Quantized ViZipVoice/Kokoro
  graphs may try NNAPI on API 27+ ARM with fallback; XNNPACK is opt-in and FP16
  is not enabled without parity/performance measurements.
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
2. ~~Piper-Vi synthesis, diffed against the Python output on fixed inputs~~ ✅ in CI
   on x86; speed and quality on a real phone are still to be measured.
3. ~~ViZipVoice, then Kokoro~~ ✅ in CI on x86, same open question.
4. vBook verification pass: pick engine in system settings, read a chapter,
   confirm chunk streaming + voice switching mid-book.

## Omega upgrade (landed in this round)

New Kotlin modules (all unit-tested in CI):

| Module | Requirement |
|---|---|
| `Pronunciation.kt` + `assets/pronunciation.json` | Term expansion before G2P (HP → "hát pê"…), longest-first, case-insensitive, word-boundary lookarounds — byte-synced with `voices/pronunciation_dict.json`, parity vectors from the generator. |
| `LanguageSegmenter.kt` | Auto code-switching: kana→ja, CJK→zh (ja if kana), VN→vi, ASCII→EN/VN-signal, else inherit — (lang, chunk) sequence == Python `split_languages`. |
| `EngineMode.kt` + `BatteryPolicy` | Quality tier, or the light tier at <20 % battery, battery-saver or a battery of 39 °C and more (until it is below 37 °C, `HeatGuard`); manual choice always honoured. Quality is ViZipVoice, light is Piper-Vi. Auto also takes Piper-Vi on a weak phone (32-bit, under 6 cores or about 4 GB of memory), and after two chunks that were slower than playback. |
| `SpeechEngine.kt` + `LruArtifactCache.kt` | One instance per process. Renders 2 chunks ahead of playback with bounded lookahead; disk LRU of PCM so re-reads cost 0 render. Idle cleanup trims the LRU and closes unpinned models without closing an active render. TTFA is measured to the first successful PCM hand-off. Request-scoped cancellation stops queued hand-offs on flush; pinned Piper-Vi avoids reloads. The framework closes a request as soon as `onSynthesizeText` returns, so audio cannot be delivered later from a timer. |
| `ModelStore.kt` + `EngineCatalog.kt` | Multi-file HF packages with real sizes from the HF tree API, SHA-256 verify, safe delete-while-in-use (waits for the last `release()`), in-memory LRU with close-on-evict, LicenseGuard. |
| `OrtBackend.kt` + `synth/OrtSupport.kt` | Quantized graphs try NNAPI on supported ARM/API levels with CPU fallback (disaster #3); session options stay alive until session close. XNNPACK is explicit opt-in, FP16 defaults off. `onnxruntime-android` (MIT) from Maven. |
| `MainActivity.kt` | Two pages plus always-visible quick modes: the voices (search, chips, tap to hear, measured TTFA) and the setup (TTS settings, background permission, old gear switch plus Battery Saver, downloads of the three engines and the 14 voice packs). Material 3 DayNight supplies light/dark color roles. |
| `VoiceCatalog.kt` + `VoiceListAdapter.kt` | Search without accents and filters over 1090 voices; `RecyclerView` keeps only the visible rows. |
| `SpeechFx.kt` | `reverb` / `radio` / `bright` for one utterance, asked for by the calling app. |
| `ReadingState.kt` | Foreground service, notification and wake lock while reading. |

## Reading with the screen off

`ReadingState` puts the service in the foreground (`mediaPlayback`) from the
first sentence until 30 s of silence. Models without a service pin or preview
lease and the PCM LRU then leave memory/disk; the service-pinned Piper-Vi and the
visible preview's single retained engine remain resident until their leases are
released, unless an adaptive thread-policy change safely replaces a model between
renders.

**On Android 12+ this needs the battery exemption** (button "Cho phép đọc nền").
A TTS engine is bound by the system on behalf of the reader, so a reader on the
screen does not entitle the engine to a foreground service. Tried on emulators
(Android 14 and 15, x86_64, real Piper-Vi weights, a small reader app that queues
sentences; screen off, unplugged, battery saver, forced deep Doze):

| | Android 14 | Android 15 |
|---|---|---|
| With the exemption, 30 sentences in Doze | all read, foreground, wake lock valid | same |
| Without it, playing soon after the reader has started | foreground, all read in Doze | foreground refused |
| Without it, playing later | foreground refused | foreground refused |
| Foreground refused, forced Doze | still read, wake lock **disabled** | same |
| App memory while reading / 36 s after the end | about 610 / 63 MB | about 610 / 67 MB |

These are the pre-pin baseline measurements. With the new system-TTS pin,
Piper-Vi's resident footprint remains after the idle timer instead of returning to
the baseline.

What this does not show: an emulator's processor never sleeps, so a disabled
wake lock costs nothing there. On a phone it can stop the voice between two
sentences. Battery managers that phone makers add are not covered either.

## For apps that dub: a voice and an effect per line

Everything goes through Android's `TextToSpeech`; there is nothing to link.

```kotlin
val tts = TextToSpeech(context, { status -> /* wait for SUCCESS */ }, "com.vinext.voice")

fun say(text: String, voiceId: String, fx: String?, file: File, id: String) {
    val params = Bundle()
    params.putString("voiceName", voiceId)       // a name from tts.voices; old ids are aliases too
    if (fx != null) params.putString("fx", fx)   // "reverb", "radio", "bright" or "reverb,bright"
    tts.synthesizeToFile(text, params, file, id) // or tts.speak(text, QUEUE_ADD, params, id)
}
```

* `fx` holds for this one utterance and adds to the voice's own colour, inside the
  usual limits: `reverb` is a mix of at least 0.30 (an inner thought), `radio` the
  telephone band, `bright` +3 dB. Unknown names are ignored.
* The `HashMap` version of `speak()` only passes on keys that begin with the
  engine's package: use `com.vinext.voice:fx` there.
* `voiceName` is the key Android itself uses for `setVoice()`. It is not public
  API; `tts.setVoice(voice)` before the line does the same.
* All voices are in a hash map in memory, read when the service starts. The audio is cached
  without its effect, so another effect on a sentence of the last minutes needs no
  model. Plain PCM starts in pieces; a sentence with reverb/radio colouring
  still waits for its first chunk to complete because those filters need context.
* The service pins Piper-Vi after its first load. Characters of the same engine
  follow each other without loading anything; returning to Piper-Vi from ViZipVoice or
  Kokoro also reuses it. Other engines still load on demand, so this trades a
  bounded amount of RAM for lower voice-switch latency.
* `speechRate` and `pitch` use Android's percent scale (100 = normal, 145 =
  1.45x). They are applied to tempo and playback rate without reloading the
  speaker model.
* Call `tts.voices` once and keep the list: Android copies all 1090 voices each
  time (89 ms on the Android 15 emulator, 578 ms on Android 14), and `tts.voice`
  does that too.

Tried with a separate app on emulators with Android 14 and 15: one sentence with
ViZipVoice took 3.6 to 4.1 s, the same with another effect 0.03 to 0.2 s. A line of
another ViZipVoice character took 1.3 to 1.9 s, and roughly 1 s more after a change of
engine. The heat rule was tried there too, by setting the battery's temperature: 38.5 °C
ViZipVoice, 39.0, 38.0 and 37.1 °C Piper-Vi, 36.5 °C ViZipVoice again.

## The voice list in numbers

* Search: 0.04 ms per query on a desktop JVM, worst query of the test 0.3 to
  1.7 ms. On the emulators one key press, new list included, took the UI thread
  6 to 10 ms (median) and 32 ms at worst.
* Scrolling all 1090 rows creates 7 row views. 60 frames per second could not
  be checked: the emulator draws in software. Its frames took 40 to 48 ms
  (median) here and 57 to 93 ms in the app list of Android's own settings.
* `getVoices()` hands all 1090 voices to a reader in one Binder reply, limited to
  about 1 MB per process. Two readers asking at once got all of them.

## Out of scope / non-goals

- vBook `plugin.json` integration (unverifiable API — revisit only if its
  docs become public and the TTS path proves insufficient).
- Root/magical system replacement — this is a normal user-selectable engine.
