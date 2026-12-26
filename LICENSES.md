# Licenses — vinext-voice

Last verified: **2026-12-23** (sources cited per row). This repo distributes
**MIT-licensed original code, factual metadata and the permissively licensed data
of section 3b** — model weights are fetched at runtime by
`scripts/download_models.py`, the engines or the Android app, under the licenses
below. Re-check before any binary redistribution.

## 1. Original work (this repository)

| Component | License |
|---|---|
| router/, scripts/, tests/, docs/, registry metadata, `voices/packs/*.json` (Universe Voice Pack DSP seeds — parameters only, no weights/audio) | **MIT** — see [LICENSE](LICENSE) |

## 2. Model weights & engines fetched at runtime (verified)

| Component | Source | License | Notes / obligations |
|---|---|---|---|
| ViZipVoice INT8 (weights, `tokens.txt`, `config.json`, 30 preset clips in `voices/`) | `BachDaThan/ViZipVoice-ONNX-INT8` (HF, downloaded by the app and by `scripts/download_models.py`) ← fine-tuned from `contextboxai/ViZipvoice` ← `k2-fsa/ZipVoice` | **Apache-2.0** | Verified Apache-2.0 on the upstream model card and on the ONNX conversion. The 30 reference prompts are part of the package (Apache-2.0); cloning a **real person** from any clip still needs that person's consent. Keep license + NOTICE when redistributing. |
| Vocos 24 kHz vocoder (`vocos_24khz.onnx`, **required**: the flow matcher emits 100-bin log-mel) | `k2-fsa/sherpa-onnx` release `vocoder-models`; upstream `charactr/vocos-mel-24khz` | **MIT** | Downloaded from GitHub Releases, pinned by size (54,157,409 B) and SHA-256 (`bcb3b970…d3cc0`) in `voices/model_manifest.json` and `EnginePins.kt`. Without it the engine cannot make a single sample. |
| Piper-Vi `vi_VN-vivos-x_low` (one-pass VITS, 16 kHz) | `rhasspy/piper-voices` → `vi/vi_VN/vivos/x_low/` | **MIT** on the piper engine and on the files the Hub publishes for this voice; the **VIVOS (VLSP) corpus** behind it carries its own terms | **Dataset terms not verified from this sandbox** (`huggingface.co` is unreachable here, so the voice card was not read). Before a public release: read the card, then put the corpus credit in NOTICE and Settings → Giấy phép. Nothing stronger is claimed. The engine license (MIT) is what the repository guard (`tests/test_voice_packs.py`) checks. |
| Kokoro-82M (weights + all voices) | `hexgrad/Kokoro-82M` (HF) + PyPI `kokoro` 0.9.4 | **Apache-2.0** | Declared Apache on PyPI + GitHub README ("Apache-licensed weights"). The Android app downloads the ONNX conversion `onnx-community/Kokoro-82M-v1.0-ONNX`, tagged Apache-2.0. |
| misaki (G2P used by Kokoro) | PyPI `misaki` 0.9.4 | **Apache-2.0** | Verified via PyPI classifiers. |
| sea-g2p (Vietnamese G2P reference used to build the syllable table) | PyPI `sea-g2p` 0.13.0 | **Apache-2.0** | Verified via PyPI classifiers. |
| onnxruntime | PyPI (`com.microsoft.onnxruntime:onnxruntime-android` for the Android app) | **MIT** | Verified via PyPI; Maven Central artifact carries the same MIT license. |
| AndroidX RecyclerView 1.3.2 (and the AndroidX libraries it needs, among them the Kotlin standard library) | Google Maven `androidx.recyclerview:recyclerview` | **Apache-2.0** | The voice list of the Android app. |
| OpenVoice V2 (tone-color conversion, `scripts/voice_convert.py`) | `myshell-ai/OpenVoice` (GitHub) | **MIT** | Code+weights MIT per upstream repo. The converter checkpoint is fetched at runtime by `download_models.py` (`FETCH["openvoice"]`), never vendored. |
| scipy (audio DSP in `voice_fx.py` / `audio_qc.py`) | PyPI | **BSD-3-Clause** | Upstream SciPy license; pip-installed, not redistributed. |

## 3. Voice-metadata reference bundled in this repo

| File | Source | License of the *data* |
|---|---|---|
| `voices/ref_kokoro_voices.json` | **54 voice ids** from the official `hexgrad/kokoro` repo (`kokoro.js/voices/*.bin`, read via GitHub API 2026-12-23); display names for 41 of them from `kovidgoyal/calibre` → `resources/kokoro-voices.json` (GPL-3.0 codebase) | Factual data points (id, name, language, gender); both sources attributed here. The live HuggingFace listing supersedes this file when reachable. |
| `scripts/data/vi_rimes.json` | (onset, rime) syllable segmentation harvested from `underthesea` → `corpus/data/Viet74K.txt` (underthesea is GPL-3.0; only factual syllable splits are extracted, the lexicon itself is **not** vendored) | Factual linguistic segmentation; regenerate with `python3 scripts/gen_android_assets.py --harvest <lexicon.txt>`. |

## 3b. Data generated from other projects, shipped in this repo and in the APK

All in `android/app/src/main/assets/`. Attribution texts are in [NOTICE](NOTICE),
which the APK contains as `assets/NOTICE.txt`.

| File | Made from | License |
|---|---|---|
| `voices/registry.json`, `voices/ota_manifest.json` | generated from the engine packages (`scripts/gen_registry.py`, `scripts/gen_ota_manifest.py`) | **MIT** (metadata only — no weights, no audio) |
| `g2p/vi_syllables.json.gz` | output of `sea-g2p` (`scripts/gen_android_assets.py`) | **Apache-2.0** |
| `g2p/en_us.dict`, `g2p/en_gb.dict`, `g2p/en_*_letters.dict` | dictionaries of `misaki` 0.9.4 (`scripts/gen_kokoro_assets.py`); the letter tables are learned from them | **Apache-2.0** |
| `g2p/zh.dict` | word list of `jieba` 0.42.1, readings of `pypinyin` 0.56.0, IPA table of `misaki` | **MIT**, **MIT**, **Apache-2.0** |
| `g2p/ja.dict`, `g2p/ja_costs.bin` | `sudachidict_small` 20250129, word joins of `misaki` | **Apache-2.0**; the SudachiDict `LEGAL` file adds that the small dictionary contains a part of UniDic (**BSD-3-Clause**, notice in NOTICE) |

Spanish, French, Hindi, Italian and Portuguese are read by spelling rules written
for this project (`g2p/*G2p.kt`, MIT). During development their output was
compared with that of espeak-ng, the G2P Kokoro was trained with; no espeak-ng
code, rules, dictionary or output is in this repo or in the `plain` APK.

## 4. Runtime dependencies installed by pip/apt (not redistributed by this repo)

| Dependency | License (verified where marked) |
|---|---|
| numpy, transformers, PyYAML, loguru | BSD / Apache-2.0 (upstream) |
| torch, torchaudio | BSD-style (PyTorch) |
| soundfile / libsndfile | BSD-3-Clause / LGPL-2.1 (libsndfile) |
| soxr (python-soxr wraps libsoxr) | Wrapper: see `dofuuz/python-soxr` (NOASSERTION on GitHub); libsoxr: LGPL-2.1 — pip-installed, not bundled here |
| librosa | ISC |
| onnxruntime (Python side and `onnxruntime-android`) | MIT |
| espeak-ng (Piper phonemes; system binary called as a separate process) | GPL-3.0 — same rule as the Kokoro row above: installed by the user, never bundled, never linked |
| tokenizers, kaldi-native-fbank, huggingface_hub | Apache-2.0 / MIT / Apache-2.0 upstream |
| **espeak-ng** (system binary, needed by Kokoro fallback) | **GPL-3.0** — installed by the *user* via apt/brew; this repo does not redistribute it. A mere runtime dependency installed by the user does not extend our MIT license. If you ever bundle a binary release containing espeak-ng, that product must comply with GPL-3.0. The optional Android flavor `espeak` (`gradle -PwithEspeakNg`, see `android/README.md`) **does** compile espeak-ng into that APK at the user's own build time — such an APK is a GPL-3.0 product; the default `plain` APK contains no espeak code. |

## 5. Planned additions (NOT bundled yet — license review required first)

| Candidate | License verdict | Status |
|---|---|---|
| `itoolsjp/Style-Bert-VITS2-Voice-Assets` — 6 anime-style character voices built from **synthetic** (Qwen3-TTS) corpus | Card permits personal + commercial use (video, indie games, embedding into systems); bans: selling the model, impersonating real persons, defamation | **Approved for phase 2** — as reference clips for the ViZipVoice cloning path (`synth_anime.py --ref`); the Style-Bert-VITS2 *engine* is AGPL-3.0: keep it as a separate, un-linked component (own process + own license file), never compiled into the MIT core. |
| **RVC** (`RVC-Project/Retrieval-based-Voice-Conversion-WebUI`) — anime voice-conversion post-step (docs/ANIME.md §5) | **MIT** | **Approved for phase 2** — external tool, not bundled; each trained model's license checked at use time. |
| Piper-Vi `vi_VN-vivos-x_low` (fast engine) | engine **MIT**, corpus terms **unverified** (see §2) | **Shipped** as `piper-vi`; the dataset line still needs a read of the voice card before a public release. |
| Voice cloning (ViZipVoice 3–8 s `ref_audio` prompt, `OrtZipVoiceSynthesizer` / `ZipVoiceVoices`) of **your own / consented** voice or clips you have rights to | Apache-2.0 covers the mechanism | OK. Never clone a real person without consent; the app validates the clip before it is stored. |
| Qwen3-TTS **VoiceDesign prompt workflow** (documented in `scripts/voice_fx.py` module docs as an emotion-preset design reference) | **Apache-2.0** — license claim supplied by the project owner; **re-verify on the official model card before any use beyond documentation** | Reference only: no Qwen3 code, weights, or prompts are bundled; the presets in `voice_fx.py` are original DSP recipes. |

## 6. Excluded — do NOT bundle (checked, rejected)

| Model / path | Why excluded |
|---|---|
| VieNeu **0.3B GGUF** (`pnnbao-ump/VieNeu-TTS-0.3B-q4-gguf`) | **CC-BY-NC-4.0** — non-commercial. Also 16–22 s per sentence on a Snapdragon 730; retired in 11.0. |
| VieNeu **v4** (near-perfect cloning) | **Proprietary** — closed source, only via vieneu.io API; never bundled. |
| Meta MMS TTS | CC-BY-NC-4.0 |
| **Seed-VC** (zero-shot voice conversion) | **GPL-3.0** — incompatible with packaging this MIT repo. |
| **so-vits-svc** (singing/voice conversion) | AGPL-3.0 |
| **XTTS / viXTTS** (Coqui-based VN cloning) | CPML license — non-commercial |
| `spow12/visual_novel_tts` (real VN-game character voices) | Research/personal only + game-asset copyright |
| Cloning real seiyuu / anime characters / public figures **without rights** | Impersonation + copyright risk regardless of engine license (consented/own clips are fine — see §5) |
| Piper voices with unconfirmed dataset licenses | Check each voice's dataset license before adding. The shipped `vivos` voice is the **only** one used, and even its corpus terms are still unverified (see §2). |
| Bert-VITS2 (engine) | AGPL-3.0 + unmaintained |
| Kokoro `0.3B`-class or other CC-BY-NC forks | Non-commercial |

## 7. Attribution file

[NOTICE](NOTICE) aggregates the Apache-2.0 attribution notices required when
redistributing derived works. Keep it whenever you ship a binary package built
on this repo.
