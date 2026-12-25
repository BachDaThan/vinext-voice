# vinext-voice — Android System TTS engine

Engine cho vBook/e-reader bất kỳ gọi qua `TextToSpeech` chuẩn Android — cùng
cách apps dùng Google TTS. `android.intent.action.TTS_SERVICE` +
`BIND_TTS_SERVICE`.

## Trạng thái

| Thành phần | Trạng thái |
| --- | --- |
| VieNeu Turbo: tiếng Việt 48 kHz, 25 giọng gốc + 582 biến tấu (tải khoảng 210 MB) | ✅ so với SDK Python trên trọng số thật (job CI `model`) |
| VieNeu Nano: tiếng Việt 24 kHz, 11 giọng gốc + 262 biến tấu | ✅ như trên |
| Kokoro: 8 ngôn ngữ, 24 kHz, 54 giọng gốc + 156 biến tấu (khoảng 205 MB) | ✅ như trên |
| Chế độ Tự động / Chất lượng / Nhanh | ✅ xem dưới |
| Đọc số, ngày, giờ, tiền, đơn vị, viết tắt | ✅ tiếng Việt so với sea-g2p; ngôn ngữ khác nằm trong G2P của ngôn ngữ đó |
| Danh sách 1090 giọng: tìm không dấu, chip lọc, vùng / phong cách / gói | ✅ xem dưới |
| Đọc khi tắt màn hình | ✅ trên máy ảo Android 14 và 15; máy thật chưa thử |
| Router, chunker, G2P tiếng Việt | ✅ parity với Python |
| Tốc độ và RAM trên điện thoại thật | ❓ chưa đo |

## Chế độ

* **Chất lượng**: luôn Turbo. **Nhanh**: luôn Nano, 8 bước.
* **Tự động**: Turbo; chuyển sang Nano khi pin dưới 20%, pin nóng từ 39°C
  (nguội dưới 37°C mới quay lại Turbo), bật tiết kiệm pin, máy yếu (32-bit, dưới
  6 nhân, RAM dưới khoảng 4 GB) hoặc hai đoạn liên tiếp tạo chậm hơn tốc độ đọc. Nano vẫn chậm thì giảm còn 8 bước.
* Engine cần dùng chưa tải thì engine tiếng Việt còn lại đọc thay, ưu tiên giọng
  trùng tên. Kokoro không bị ảnh hưởng bởi chế độ.

## Một câu đi qua đâu

`VinextVoiceService` → `SpeechEngine` → cắt đoạn (`SpeechPlan` cho tiếng Việt,
`IntlPlan` cho Kokoro) → G2P → `TurboSynthesizer` / `NanoSynthesizer` /
`KokoroSynthesizer` → `VoiceDsp` → PCM. Hai đoạn kế tiếp được tạo sẵn trong lúc
đang phát (giới hạn lookahead, không preload cả chương); Turbo phát ngay từ những
khung đầu của đoạn, còn Nano/Kokoro emit PCM theo lát 100 ms sau khi decoder trả
về. Đoạn đã đọc nằm trong cache 64 MB. Service giữ Nano sau lần nạp đầu để đổi
giọng không reload; Turbo/Kokoro vẫn load theo nhu cầu. `QUEUE_FLUSH` hủy request
theo generation và dừng hand-off PCM ngay. Chưa tải gói thì service trả
`ERROR_NOT_INSTALLED_YET`.

## Build

```bash
# Android Studio: mở thư mục android/ (Gradle sync tự chạy).

# CLI (cần JDK 17 + Android SDK; Gradle 8.9+):
gradle -p android assemblePlainDebug     # APK mặc định (lib native duy nhất: ONNX Runtime)
gradle -p android testPlainDebugUnitTest # JUnit parity tests (cần mạng cho deps)
```

APK: `android/app/build/outputs/apk/plain/debug/`.

## G2P strategy (requirement: build không bao giờ fail vì thiếu native lib)

* **Flavor `plain` (mặc định)** — G2P không có native code. Tiếng Việt dùng
  `SyllableTableG2p`: bảng tra `assets/g2p/vi_syllables.json.gz` (16,284
  syllable, ~89 KB gz) sinh bởi `scripts/gen_android_assets.py` từ output
  **thật** của sea-g2p, kèm 2 cổng: round-trip ngữ âm 92 từ + mirror parity
  49/49 câu. Không NDK, không `.so`, không gì có thể thiếu khi build.
* **Kokoro trong flavor `plain`** — Kotlin thuần, không espeak-ng:

  | Ngôn ngữ | Cách đọc | So với bản gốc mà Kokoro dùng |
  | --- | --- | --- |
  | Anh Mỹ, Anh Anh | từ điển misaki + bảng chữ → âm cho từ lạ | trên 99% ký hiệu |
  | Trung | từ điển jieba + pypinyin | trên 99% |
  | Nhật | SudachiDict rút gọn, tách từ bằng Viterbi | trên 99% |
  | Tây Ban Nha, Hindi, Bồ Đào Nha, Pháp, Ý | luật chính tả (`RuleG2p`) | khoảng 91–99% trên từ thông dụng |

  Năm ngôn ngữ cuối kém chính xác hơn ở tên riêng, từ mượn và viết tắt. Sinh lại
  từ điển: `python3 scripts/gen_kokoro_assets.py`.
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

  Kokoro không dùng flavor này. Runtime G2P espeak còn cần thư mục
  `espeak-ng-data/` (espeak_Initialize nhận đường dẫn cha), app chưa cung cấp.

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
  giữa chừng, `cancelAll()` khi renderer bị chặn, pin Nano khi đổi giọng/engine,
  xóa gói khi đang đọc, mở lại app, gói giọng, máy chậm.
* `SpeechModelTest` — PCM được emit theo lát không mất mẫu và tôn trọng cancellation.
* `TurboSynthesizerTest`, `KokoroSynthesizerTest`, `TimeStretchTest`,
  `IntlPlanTest` — mạng giả: phát từng phần, dừng, đọc lại câu ngắn bị thừa từ.
* `EnglishG2pTest`, `AsianG2pTest`, `RuleG2pTest`, `IntlG2pFuzzTest` — phiên âm;
  bài cuối trộn chữ ngẫu nhiên để chắc là không văn bản nào làm engine dừng.
* `{Nano,Turbo,Kokoro}ModelParityTest` — trọng số thật; chỉ chạy khi có
  `VINEXT_MODEL_DIR` (`python scripts/turbo_reference.py DIR`…), tự chạy trong job
  CI `model`. Cũng kiểm tra danh sách file, kích thước và SHA-256 khi tải.
* `ModelStoreTest` — **disaster #2** (xóa gói DURING playback: delete khóa
  đến `release()` cuối, không bao giờ giật file khỏi phiên đang phát) +
  **disaster #4 Kotlin** (LicenseGuard chặn CC-BY-NC trước khi ghi disk) +
  download `file://` thật + SHA-256 + LRU close-on-evict.
* `BatteryPolicyTest` — pin nóng: ngưỡng 39°C / 37°C, cảm biến hỏng, một đêm quanh 39°C.
* `SpeechFxTest` — tham số `fx`, cache khi đổi hiệu ứng, 1090 giọng thay phiên.
* `BlackSwanTest` — tìm trên 1090 giọng, tải và xóa gói dồn dập trong khi đọc và khi
  bộ đếm 30 giây đang chạy, cập nhật gói cũ, 1000 seed với tín hiệu bất thường.
* `OrtBackendTest` — **disaster #3** (thiếu NNAPI/NPU → probe trả `false`,
  không ném lỗi; select(): NNAPI > CPU, `forceCpu` thắng tất cả).
* `OmegaStreamingTest` — cache đĩa, chế độ pin, danh sách file tải về.
* `PronunciationVectorsTest` + `LangSegVectorsTest` — Kotlin == Python trên
  vectors sinh từ `gen_android_assets.py` (pronunciation + code-switch).

Sinh lại vectors/asset: `python3 scripts/gen_android_assets.py` (cần sea-g2p) và
`python3 scripts/gen_nano_assets.py`, `gen_turbo_assets.py` (cần vieneu).

## Chạy trên máy thật

```bash
gradle -p android assemblePlainDebug
adb install -r android/app/build/outputs/apk/plain/debug/app-plain-debug.apk
# Mở app -> "Tải về & cài đặt" -> tải VieNeu Turbo hoặc Nano và các gói giọng.
# Bấm "Cho phép đọc nền", rồi "Mở cài đặt TTS hệ thống" -> chọn "ViNext Voice".
# Tab "Giọng đọc": chạm vào một giọng để nghe thử.
```

CI (`.github/workflows/android.yml`) chạy pytest + `testPlainDebugUnitTest`
+ `assemblePlainDebug` và **upload artifact `app-plain-debug.apk`** (14 ngày)
mỗi push/PR. Job `model` còn upload `turbo-samples`, `nano-samples`,
`kokoro-samples`: file WAV do bản Kotlin đọc.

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
        │   │   ├── g2p/{en,ja,zh}*          (từ điển cho Kokoro, gen_kokoro_assets.py)
        │   │   ├── voices/registry.json     (sync từ voices/registry.json)
        │   │   ├── voices/{turbo,nano}_voices.bin (giọng gốc của VieNeu)
        │   │   └── NOTICE.txt               (bản sao của NOTICE)
        │   └── java/com/vinext/voice/
        │       ├── VinextVoiceService.kt     (TextToSpeechService)
        │       ├── SpeechEngine.kt           (dùng chung cho service và màn hình)
        │       ├── SpeechPlan.kt / IntlPlan.kt / ViNormalizer.kt / ViNumbers.kt
        │       ├── VoiceCatalog.kt / VoiceListAdapter.kt (tìm, lọc, danh sách giọng)
        │       ├── ReadingState.kt           (thông báo và wake lock khi đang đọc)
        │       ├── EngineMode.kt / BatteryPolicy.kt / DeviceState.kt (chọn Turbo hay Nano)
        │       ├── SpeechFx.kt               (hiệu ứng từng câu cho app thuyết minh)
        │       ├── Router.kt / Chunker.kt / VoiceRegistry.kt
        │       ├── g2p/                      (tiếng Việt, IntlG2p cho 8 ngôn ngữ Kokoro)
        │       └── synth/                    (Turbo, Nano, Kokoro, DSP, PCM)
        ├── espeak/cpp/                       (chỉ build khi -PwithEspeakNg)
        │   ├── CMakeLists.txt
        │   ├── espeak_ng_jni.cpp             (speak_lib.h rev 13 signatures)
        │   └── espeak-ng/                    (vendored, gitignored)
        └── test/java/... + test/resources/vectors/*.json
```

## License boundaries

* APK mặc định (`plain`): native duy nhất là ONNX Runtime (MIT). Giọng và từ điển
  kèm theo là MIT / Apache-2.0; riêng từ điển Nhật có phần của UniDic (BSD-3-Clause).
  Danh sách từng file: `LICENSES.md` §3b; ghi công nằm trong APK (`NOTICE.txt`).
* Flavor `espeak`: espeak-ng **GPL-3** — chỉ khi user tự build với cờ, không
  nằm trong APK mặc định. Chi tiết `LICENSES.md`.
