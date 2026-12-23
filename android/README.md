# vinext-voice — Android System TTS engine

Engine cho vBook/e-reader bất kỳ gọi qua `TextToSpeech` chuẩn Android — cùng
cách apps dùng Google TTS. `android.intent.action.TTS_SERVICE` +
`BIND_TTS_SERVICE`.

## Trạng thái

| Thành phần | Trạng thái |
| --- | --- |
| Đọc tiếng Việt: VieNeu Nano, 24 kHz, CPU, offline sau khi tải gói | ✅ so với SDK Python trên trọng số thật (job CI `nano-model`) |
| Đọc số, ngày, giờ, tiền, đơn vị, viết tắt (`ViNormalizer`) | ✅ so với sea-g2p; chỗ cố ý khác ghi trong `gen_android_assets.py` |
| 11 giọng gốc + 109 giọng Nano trong 5 gói giọng (cao độ, tốc độ, độ sáng, vang, radio) | ✅ |
| Router, chunker, G2P tiếng Việt | ✅ parity với Python |
| VieNeu Turbo (111 giọng trong gói) | ❌ chưa có; chọn giọng Turbo sẽ đọc bằng giọng Nano gần nhất |
| Kokoro (100 giọng quốc tế), ngôn ngữ khác tiếng Việt | ❌ chưa có; app báo ngôn ngữ không hỗ trợ |
| Tốc độ trên điện thoại thật | ❓ chưa đo |

## Một câu đi qua đâu

`VinextVoiceService` → `SpeechEngine` → `SpeechPlan` (chuẩn hóa, cắt đoạn ≤140 ký
tự, khoảng nghỉ) → `SyllableTableG2p` → `NanoSynthesizer` (4 mạng ONNX, 16 hoặc 8
bước) → `VoiceDsp` → PCM. Hai đoạn kế tiếp được tạo sẵn trong lúc đang phát; đoạn
đã đọc nằm trong cache 64 MB. Chưa tải gói thì service trả `ERROR_NOT_INSTALLED_YET`.

## Build

```bash
# Android Studio: mở thư mục android/ (Gradle sync tự chạy).

# CLI (cần JDK 17 + Android SDK; Gradle 8.9+):
gradle -p android assemblePlainDebug     # APK mặc định (lib native duy nhất: ONNX Runtime)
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
  đường dẫn cha) — bước này làm cùng lúc với Kokoro.

## Tests

```bash
gradle -p android testPlainDebugUnitTest
```

* `RouterVectorsTest` — Kotlin == Python router trên 30 vector
  (`vectors/router_vectors.json` sinh từ Python reference).
* `ChunkerVectorsTest` — 25 vector + join invariant.
* `G2pVectorsTest` — 49/49 câu so với sea-g2p, đọc **asset thật** trong APK.
* `VoiceRegistryTest` — schema, 90 giọng, defaults, ja/zh anime voices.
* `ViNormalizerTest`, `SpeechPlanTest` — chuẩn hóa so với sea-g2p, cắt đoạn.
* `SynthVectorsTest` — cắt lặng, hiệu ứng giọng so với Python; file giọng.
* `SpeechEngineTest` — từ yêu cầu đến PCM với mạng giả: tốc độ, cao độ, dừng
  giữa chừng, xóa gói khi đang đọc, mở lại app, gói giọng, máy chậm.
* `NanoModelParityTest` — trọng số thật; chỉ chạy khi có `VINEXT_NANO_DIR`
  (`python scripts/nano_reference.py DIR`), tự chạy trong job CI `nano-model`.
* `ModelStoreTest` — **disaster #2** (xóa gói DURING playback: delete khóa
  đến `release()` cuối, không bao giờ giật file khỏi phiên đang phát) +
  **disaster #4 Kotlin** (LicenseGuard chặn CC-BY-NC trước khi ghi disk) +
  download `file://` thật + SHA-256 + LRU close-on-evict.
* `OrtBackendTest` — **disaster #3** (thiếu NNAPI/NPU → probe trả `false`,
  không ném lỗi; select(): NNAPI > CPU, `forceCpu` thắng tất cả).
* `OmegaStreamingTest` — cache đĩa, chế độ pin, danh sách file tải về.
* `PronunciationVectorsTest` + `LangSegVectorsTest` — Kotlin == Python trên
  vectors sinh từ `gen_android_assets.py` (pronunciation + code-switch).

Sinh lại vectors/asset: `python3 scripts/gen_android_assets.py` (cần sea-g2p) và
`python3 scripts/gen_nano_assets.py` (cần vieneu).

## Chạy trên máy thật

```bash
gradle -p android assemblePlainDebug
adb install -r android/app/build/outputs/apk/plain/debug/app-plain-debug.apk
# Mở app -> "Gói engine" -> VieNeu Nano -> "Tải về" -> "Nghe thử".
# Rồi "Mở cài đặt TTS hệ thống" -> chọn "ViNext Voice" -> quay lại app đọc.
```

CI (`.github/workflows/android.yml`) chạy pytest + `testPlainDebugUnitTest`
+ `assemblePlainDebug` và **upload artifact `app-plain-debug.apk`** (14 ngày)
mỗi push/PR. Job `nano-model` còn upload `nano-samples`: file WAV do bản Kotlin đọc.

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
        │   │   ├── voices/registry.json     (sync từ voices/registry.json)
        │   │   └── voices/nano_voices.bin   (11 giọng gốc, gen_nano_assets.py)
        │   └── java/com/vinext/voice/
        │       ├── VinextVoiceService.kt     (TextToSpeechService)
        │       ├── SpeechEngine.kt           (dùng chung cho service và màn hình)
        │       ├── SpeechPlan.kt / ViNormalizer.kt / ViNumbers.kt
        │       ├── Router.kt / Chunker.kt / VoiceRegistry.kt
        │       ├── g2p/{G2p,SyllableTableG2p,EspeakNgG2p,G2pFactory}.kt
        │       └── synth/                    (Nano, ONNX Runtime, DSP, PCM)
        ├── espeak/cpp/                       (chỉ build khi -PwithEspeakNg)
        │   ├── CMakeLists.txt
        │   ├── espeak_ng_jni.cpp             (speak_lib.h rev 13 signatures)
        │   └── espeak-ng/                    (vendored, gitignored)
        └── test/java/... + test/resources/vectors/*.json
```

## License boundaries

* APK mặc định (`plain`): native duy nhất là ONNX Runtime (MIT); giọng Nano
  trong `nano_voices.bin` lấy từ VieNeu SDK (Apache-2.0, NOTICE); bảng syllable = facts sinh
  từ sea-g2p (Apache-2.0) — xem `scripts/data/vi_rimes.json` provenance.
* Flavor `espeak`: espeak-ng **GPL-3** — chỉ khi user tự build với cờ, không
  nằm trong APK mặc định. Chi tiết `LICENSES.md`.
