# vinext-voice — Android System TTS engine (scaffold)

Engine cho vBook/e-reader bất kỳ gọi qua `TextToSpeech` chuẩn Android — cùng
cách apps dùng Google TTS. `android.intent.action.TTS_SERVICE` +
`BIND_TTS_SERVICE`.

## Trạng thái (honest)

| Thành phần | Trạng thái |
| --- | --- |
| Gradle project, manifest, service | ✅ scaffold |
| Router (port `router/router.py`) | ✅ + parity 30 vectors |
| Chunker (port `scripts/vi_text.py`) | ✅ + parity 25 vectors |
| Registry 90 voices → `android.speech.tts.Voice` | ✅ + invariant tests |
| G2P tiếng Việt (bảng syllable sinh từ sea-g2p) | ✅ parity 49/49 câu |
| G2P ngôn ngữ khác (espeak-ng) | ✅ chỉ flavor `-PwithEspeakNg` |
| **PCM synthesis (ONNX VieNeu/Kokoro)** | ❌ **phase 3.2** — service báo `ERROR_SYNTHESIS`, không phát audio giả |

Pipeline chạy thật đến phonemes (logcat tag `VinextVoice`), sau đó dừng ở
lớp synth — không có placeholder audio.

## Build

```bash
# Android Studio: mở thư mục android/ (Gradle sync tự chạy).

# CLI (cần JDK 17 + Android SDK; Gradle 8.9+):
gradle -p android assemblePlainDebug     # APK mặc định: KHÔNG lib native nào
gradle -p android testPlainDebugUnitTest # JUnit parity tests (cần mạng cho deps)
```

APK: `android/app/build/outputs/apk/plain/debug/`.

## G2P strategy (requirement: build không bao giờ fail vì thiếu native lib)

* **Flavor `plain` (mặc định)** — zero native code. Tiếng Việt dùng
  `SyllableTableG2p`: bảng tra `assets/g2p/vi_syllables.json.gz` (16,284
  syllable, ~89 KB gz) sinh bởi `scripts/gen_android_assets.py` từ output
  **thật** của sea-g2p, kèm 2 cổng: round-trip ngữ âm 92 từ + mirror parity
  49/49 câu. Không NDK, không `.so`, không gì có thể thiếu khi build.
* **Flavor `espeak`** — chỉ khi chạy với cờ:

  ```bash
  gradle -p android -PwithEspeakNg assembleEspeakDebug
  ```

  Cờ này (1) đăng ký flavor `espeak`, (2) bật `externalNativeBuild` CMake
  cho `src/espeak/cpp`, (3) build `libvinext_espeak.so` từ nguồn espeak-ng
  vendored. Không có cờ → không có khối `externalNativeBuild` nào → thiếu
  NDK cũng không ảnh hưởng `assemblePlain*`.

  Vendoring espeak-ng (một lần, GPL-3 — chỉ flavor espeak):

  ```bash
  cd android/app/src/espeak/cpp
  git clone --depth 1 https://github.com/espeak-ng/espeak-ng espeak-ng
  ```

  Runtime G2P espeak cần thư mục `espeak-ng-data/` (espeak_Initialize nhận
  đường dẫn cha) — bước này thuộc phase 3.2 cùng lúc với Kokoro ONNX.

* **ONNX synthesis** — phase 3.2: `synth/Synthesizer.kt` là interface có
  chủ đích; `onSynthesizeText` báo `ERROR_SYNTHESIS` cho tới khi backend
  VieNeu/Kokoro ONNX được nối vào. Xem `docs/ANDROID_TTS.md`.

## Tests

```bash
gradle -p android testPlainDebugUnitTest
```

* `RouterVectorsTest` — Kotlin == Python router trên 30 vector
  (`vectors/router_vectors.json` sinh từ Python reference).
* `ChunkerVectorsTest` — 25 vector + join invariant.
* `G2pVectorsTest` — 49/49 câu so với sea-g2p, đọc **asset thật** trong APK.
* `VoiceRegistryTest` — schema, 90 giọng, defaults, ja/zh anime voices.
* `NormalizerPhase31Test` — golden 30 câu sea Normalizer đã pin sẵn; test
 _assert hiện trạng passthrough_ (phase 3.1 port sẽ đảo test này).
* `ModelStoreTest` — **disaster #2** (xóa gói DURING playback: delete khóa
  đến `release()` cuối, không bao giờ giật file khỏi phiên đang phát) +
  **disaster #4 Kotlin** (LicenseGuard chặn CC-BY-NC trước khi ghi disk) +
  download `file://` thật + SHA-256 + LRU close-on-evict.
* `OrtBackendTest` — **disaster #3** (thiếu NNAPI/NPU → probe trả `false`,
  không ném lỗi; select(): NNAPI > CPU, `forceCpu` thắng tất cả).
* `OmegaStreamingTest` — first-chunk ≤60 ký tự + join invariant, LRU disk
  cache (evict theo access-order), `UtteranceBuffer` (150 ms coalescing /
  300 ms forced flush), `BatteryPolicy` (<20% pin hoặc power-save → Nano),
  chế độ manual luôn được tôn trọng, HF tree fixture parsing.
* `PronunciationVectorsTest` + `LangSegVectorsTest` — Kotlin == Python trên
  vectors sinh từ `gen_android_assets.py` (pronunciation + code-switch).

Sinh lại vectors/asset (cần sea-g2p): `python3 scripts/gen_android_assets.py`.

## Chạy trên máy thật

```bash
gradle -p android assemblePlainDebug
adb install -r android/app/build/outputs/apk/plain/debug/app-plain-debug.apk
# app có launcher MainActivity: mở -> "Mở cài đặt TTS hệ thống" -> chọn
# "ViNext Voice" -> quay lại app đọc -> bấm "Nghe thử (pipeline)".
```

CI (`.github/workflows/android.yml`) chạy pytest + `testPlainDebugUnitTest`
+ `assemblePlainDebug` và **upload artifact `app-plain-debug.apk`** (14 ngày)
mỗi push/PR — không cần máy dev để lấy APK.

## Cấu trúc

```
android/
├── settings.gradle.kts / build.gradle.kts / gradle.properties
├── README.md                  (file này)
└── app/
    ├── build.gradle.kts       (flavor gate -PwithEspeakNg)
    └── src/
        ├── main/
        │   ├── AndroidManifest.xml          (TTS_SERVICE intent-filter)
        │   ├── assets/
        │   │   ├── g2p/vi_syllables.json.gz (sinh từ sea-g2p, có parity gate)
        │   │   └── voices/registry.json     (sync từ voices/registry.json)
        │   └── java/com/vinext/voice/
        │       ├── VinextVoiceService.kt     (TextToSpeechService)
        │       ├── Router.kt / Chunker.kt / VoiceRegistry.kt
        │       ├── g2p/{G2p,SyllableTableG2p,EspeakNgG2p,G2pFactory}.kt
        │       └── synth/Synthesizer.kt      (phase 3.2 interface)
        ├── espeak/cpp/                       (chỉ build khi -PwithEspeakNg)
        │   ├── CMakeLists.txt
        │   ├── espeak_ng_jni.cpp             (speak_lib.h rev 13 signatures)
        │   └── espeak-ng/                    (vendored, gitignored)
        └── test/java/... + test/resources/vectors/*.json
```

## License boundaries

* APK mặc định (`plain`): không code native nào; bảng syllable = facts sinh
  từ sea-g2p (Apache-2.0) — xem `scripts/data/vi_rimes.json` provenance.
* Flavor `espeak`: espeak-ng **GPL-3** — chỉ khi user tự build với cờ, không
  nằm trong APK mặc định. Chi tiết `LICENSES.md`.
