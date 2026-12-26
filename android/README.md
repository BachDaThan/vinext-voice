# vinext-voice — Android System TTS engine

Engine cho vBook/e-reader bất kỳ gọi qua `TextToSpeech` chuẩn Android — cùng
cách apps dùng Google TTS. `android.intent.action.TTS_SERVICE` +
`BIND_TTS_SERVICE`.

## Trạng thái

| Thành phần | Trạng thái |
| --- | --- |
| ViZipVoice: tiếng Việt 24 kHz, 33 giọng gốc + 844 biến tấu + clone 3–8 s (khoảng 183 MB gồm vocoder) | ✅ kiến trúc + front-end có test; parity trên trọng số thật chờ job CI `model` |
| Piper-Vi: tiếng Việt 16 kHz (`vivos` x_low), VITS một lượt (kích thước lấy từ Hub listing) | ✅ như trên |
| Kokoro: 8 ngôn ngữ, 24 kHz, 54 giọng gốc + 156 biến tấu (khoảng 205 MB) | ✅ như trên |
| Chế độ Tự động / Chất lượng / Nhanh / Tiết kiệm pin + quick-mode trên màn chính | ✅ xem dưới |
| Material 3 DayNight và TTFA đo từ PCM đầu tiên | ✅ giao diện và phép đo; chưa có chuẩn latency trên máy thật |
| Adaptive CPU threading và idle cache cleanup | ✅ chính sách/test; chưa đo nhiệt, pin trên máy thật |
| Đọc số, ngày, giờ, tiền, đơn vị, viết tắt | ✅ tiếng Việt so với sea-g2p; ngôn ngữ khác nằm trong G2P của ngôn ngữ đó |
| Danh sách 1087 giọng: tìm không dấu, chip lọc, vùng / phong cách / gói | ✅ xem dưới |
| Đọc khi tắt màn hình | ✅ trên máy ảo Android 14 và 15; máy thật chưa thử |
| Router, chunker, G2P tiếng Việt | ✅ parity với Python |
| Tốc độ và RAM trên điện thoại thật | ❓ chưa đo |

## Chế độ

* **Chất lượng**: luôn ViZipVoice (8 bước flow matching; máy chậm còn 4 bước).
  **Nhanh**: luôn Piper-Vi (VITS một lượt).
* **Balanced** trên màn chính tương ứng **Tự động**. **High Speed** tương ứng
  **Nhanh**. **Battery Saver** là lựa chọn mới: ưu tiên Piper-Vi và một luồng CPU
  (vẫn giữ fallback ViZipVoice nếu Piper-Vi chưa tải).
  Ba nút nhanh ghi cùng preference với Setup; các chế độ cũ vẫn còn đó.
* **Tự động**: ViZipVoice; chuyển sang Piper-Vi khi pin dưới 20%, pin nóng từ 39°C
  (nguội dưới 37°C mới quay lại ViZipVoice), bật tiết kiệm pin, máy yếu (32-bit,
  dưới 6 nhân, RAM dưới khoảng 4 GB) hoặc hai đoạn liên tiếp tạo chậm hơn tốc độ
  đọc. ViZipVoice vẫn chậm thì giảm 8 bước xuống 4 bước.
* Threading được tính lại khi nạp/render: máy mạnh dùng tối đa một nửa số nhân
  (tối đa 4), còn pin yếu, tiết kiệm pin, nóng hoặc máy yếu dùng 1. ORT không
  đổi thread pool giữa chừng; session cũ chỉ được thay khi không còn render.
* Engine cần dùng chưa tải thì engine tiếng Việt còn lại đọc thay, ưu tiên giọng
  trùng tên. Kokoro không bị ảnh hưởng bởi chế độ.

## Một câu đi qua đâu

`VinextVoiceService` → `SpeechEngine` → cắt đoạn (`SpeechPlan` cho tiếng Việt,
`IntlPlan` cho Kokoro) → G2P → `OrtZipVoiceSynthesizer` / `OrtPiperSynthesizer`
/ `KokoroSynthesizer` → `VoiceDsp` → PCM. Hai đoạn kế tiếp được tạo sẵn trong lúc
đang phát (giới hạn lookahead, không preload cả chương); ViZipVoice phát ngay từ
những khung đầu của đoạn, còn Piper-Vi/Kokoro emit PCM theo lát 100 ms sau khi
decoder trả về. Đoạn đã đọc nằm trong cache LRU 64 MB; sau 30 giây im lặng, cache được trim
và các model không có pin service hoặc lease preview được đóng, trong khi một
render đang chạy vẫn được bảo vệ. Service giữ Piper-Vi sau lần nạp đầu để đổi giọng
không reload. Màn preview giữ tối đa một engine được chọn thực tế sau fallback, không tải trước model;
callback báo engine cuối cùng nên một voice pack ViZipVoice fallback sang Piper-Vi sẽ
giữ Piper-Vi, không giữ engine ViZipVoice chưa có. Lease được release khi Activity đóng và idle policy
tiếp tục quản lý RAM.
Engine còn lại vẫn load theo nhu cầu. `QUEUE_FLUSH` hủy request theo generation
và dừng hand-off PCM ngay. Chưa tải gói thì service trả `ERROR_NOT_INSTALLED_YET`.

**TTFA** là milliseconds từ lúc `SpeechEngine.speak` nhận yêu cầu đến lần PCM
đầu tiên được `SpeechSink.write` chấp nhận; cache hit cũng được đo, không có giá
trị giả định. Màn chính hiển thị giá trị thực tế gần nhất hoặc “chưa có phép đo”.
Logcat tag `VinextVoiceTTFA` tách thời gian load/reuse model, render, DSP whole-
chunk và first-PCM; audio có brightness/reverb/radio vẫn phải đợi toàn chunk vì
normalization không an toàn để stream sớm. Chưa có phép đo TTFA, nhiệt, pin hoặc
chất lượng nào trên điện thoại thật trong pass này.

## Ý tưởng tối ưu kiểu mobile game (chỉ native Android)

* **Object pooling**: `BufferPool.kt` cung cấp lease có giới hạn cho PCM hand-off,
  phần đệm 2x của preview và direct input buffer của ONNX Runtime. Một buffer
  chỉ được trả về pool sau khi owner đóng lease; tensor input được trả sau khi
  `OnnxTensor.close()`. Bộ nhớ idle bị chặn theo số buffer và byte, nên không
  tạo một heap/native pool không giới hạn. Sink cũ chỉ triển khai
  `write(ByteArray)` nhận một bản copy; chỉ sink hỗ trợ `PcmSlice` mới dùng
  buffer borrow trong lần ghi đồng bộ.
* **Silent warm-up**: `SpeechEngine.warmUp()` chạy một inference rất ngắn trên
  renderer nền cho engine đã ghim và đã tải. PCM emit bị bỏ, không phát âm thanh
  và không ghi cache; model lease được release sau warm-up. Request
  thật hoặc `cancelAll()` hủy warm-up chờ.
* **Preview retention**: chỉ engine của voice preview vừa dùng được giữ tối đa
  một lease, độc lập với pin engine của service. Nó không preload/warm-up và được
  release khi Activity đóng; model store lease và render đang chạy vẫn được bảo
  vệ. Không tăng idle timeout toàn cục.
* **Low-latency AudioTrack**: preview dùng `PERFORMANCE_MODE_LOW_LATENCY` chỉ
  từ API 26, khi device feature cho phép, policy máy mạnh và sample rate khớp
  native output. Builder/mode/play thất bại sẽ fallback về track mặc định;
  buffer khởi tạo đủ lớn, sau đó được thu gọn theo HAL và tăng lại khi có
  underrun. Máy yếu, nóng hoặc power-save giữ đường an toàn. System TTS vẫn
  dùng `SynthesisCallback`, không ép AudioTrack lên callback của Android.
* **Khái niệm Unity không chuyển trực tiếp**: DSP ring-buffer/mixer và
  SoundPool/static sound không phù hợp với luồng TTS dài; Android AudioTrack
  hoặc system callback đã sở hữu mixing. Lifecycle/object reuse và trade-off
  latency–ổn định là phần phù hợp, trong khi model lease, chunking, download,
  voices, settings và engine fallback vẫn giữ nguyên.

Đây là tối ưu structural, chưa phải kết quả benchmark. Cần đo TTFA, underrun,
thermal/pin và chất lượng âm trên từng device trước khi tuyên bố cải thiện.

## Acceleration and quantization

* ViZipVoice tải sẵn `text_encoder.int8.onnx` + `fm_decoder.int8.onnx` (INT8) và
  vocoder float `vocos_24khz.onnx` (dùng bản trong chính repo model nếu repo có,
  nếu không thì asset release của k2-fsa); Piper-Vi là `vi_VN-vivos-x_low.onnx`
  (float); Kokoro dùng `model_uint8.onnx`. Đây là asset có sẵn, không phải một cờ
  runtime tự “bật INT8”.
* Trên Android 8.1+ (API 27) ARM, các graph quantized của ViZipVoice/Kokoro thử
  NNAPI trước rồi fallback CPU nếu đăng ký hoặc tạo session thất bại. Graph float
  (vocoder `vocos_24khz.onnx`, Piper-Vi) giữ CPU mặc định. NNAPI fallback theo operator vẫn có thể chậm hơn
  CPU tối ưu; cần benchmark từng model.
* `addXnnpack` và NNAPI FP16 đều có trong API Java 1.20.0, nhưng XNNPACK chỉ là
  opt-in cho graph float và FP16 mặc định tắt để không đổi chất lượng giọng.
  XNNPACK có thread pool riêng; cấu hình ORT/XNNPACK phải được đo cùng nhau.
  ARM NEON được ORT sử dụng bên trong CPU/XNNPACK, không có cờ Java riêng.
* Chưa thêm asset FP16 cho ViZipVoice/Piper-Vi/Kokoro vì chưa có bản parity được
  kiểm chứng.
  Không suy ra cải thiện latency, nhiệt hoặc chất lượng từ việc bật provider.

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
  preview retention và owner lease, engine thực tế sau fallback của gói Turbo,
  log phase load/render/DSP/first-PCM, xóa gói khi đang đọc, mở lại app, gói giọng, máy chậm.
* `SpeechModelTest` — PCM được emit theo lát không mất mẫu và tôn trọng cancellation.
* `ZipVoiceFrontEndTest`, `PiperConfigTest`, `KokoroSynthesizerTest`, `TimeStretchTest`,
  `IntlPlanTest` — mạng giả: phát từng phần, dừng, đọc lại câu ngắn bị thừa từ.
* `EnglishG2pTest`, `AsianG2pTest`, `RuleG2pTest`, `IntlG2pFuzzTest` — phiên âm;
  bài cuối trộn chữ ngẫu nhiên để chắc là không văn bản nào làm engine dừng.
* `{Kokoro}ModelParityTest` — trọng số thật; chỉ chạy khi có `VINEXT_MODEL_DIR`,
  tự chạy trong job CI `model`. `EnginePinsTest` kiểm tra danh sách file, kích
  thước và SHA-256 của cả ba engine; `OtaContentUpdaterTest` kiểm tra cập nhật
  Data-Only OTA (bad JSON, SHA sai, seed vượt SAFE_DSP_LIMITS, file `.so`/`.dex`,
  rollback).
* `ModelStoreTest` — **disaster #2** (xóa gói DURING playback: delete khóa
  đến `release()` cuối, không bao giờ giật file khỏi phiên đang phát) +
  **disaster #4 Kotlin** (LicenseGuard chặn CC-BY-NC trước khi ghi disk) +
  download `file://` thật + SHA-256 + LRU close-on-evict.
* `BatteryPolicyTest` — pin nóng: ngưỡng 39°C / 37°C, cảm biến hỏng, một đêm quanh 39°C.
* `AdaptiveThreadingTest` — giới hạn CPU theo phần cứng/pin/nhiệt; `SpeechEngineTest`
  cũng kiểm tra TTFA bằng clock giả và reload thread giữa hai render.
* `SpeechFxTest` — tham số `fx`, cache khi đổi hiệu ứng, 1090 giọng thay phiên.
* `BlackSwanTest` — tìm trên 1087 giọng, tải và xóa gói dồn dập trong khi đọc và khi
  bộ đếm 30 giây đang chạy, cập nhật gói cũ, 1000 seed với tín hiệu bất thường.
* `OrtBackendTest` — **disaster #3** (thiếu NNAPI/NPU → probe trả `false`,
  không ném lỗi; select(): NNAPI > CPU, `forceCpu` thắng tất cả) và thứ tự
  candidate NNAPI/XNNPACK/CPU luôn kết thúc bằng CPU fallback.
* `OmegaStreamingTest` — cache đĩa, chế độ pin, danh sách file tải về.
* `PronunciationVectorsTest` + `LangSegVectorsTest` — Kotlin == Python trên
  vectors sinh từ `gen_android_assets.py` (pronunciation + code-switch).

Sinh lại vectors/asset: `python3 scripts/gen_android_assets.py` (cần sea-g2p),
`python3 scripts/gen_android_assets.py --router-vectors` (chỉ router, sau khi đổi
registry), `python3 scripts/gen_registry.py`, `python3 scripts/gen_packs.py`,
`python3 scripts/gen_ota_manifest.py` (manifest của Data-Only OTA).

## Chạy trên máy thật

```bash
gradle -p android assemblePlainDebug
adb install -r android/app/build/outputs/apk/plain/debug/app-plain-debug.apk
# Mở app -> "Tải về & cài đặt" -> tải ViZipVoice (kèm vocoder) hoặc Piper-Vi và các gói giọng.
# Bấm "Cho phép đọc nền", rồi "Mở cài đặt TTS hệ thống" -> chọn "ViNext Voice".
# Tab "Giọng đọc": chạm vào một giọng để nghe thử.
```

CI (`.github/workflows/android.yml`) chạy pytest + `testPlainDebugUnitTest`
+ `assemblePlainDebug` và **upload artifact `app-plain-debug.apk`** (14 ngày)
mỗi push/PR. Job `model` còn upload `kokoro-samples`,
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
        │   │   └── NOTICE.txt               (bản sao của NOTICE)
        │   └── java/com/vinext/voice/
        │       ├── VinextVoiceService.kt     (TextToSpeechService)
        │       ├── SpeechEngine.kt           (dùng chung cho service và màn hình)
        │       ├── SpeechPlan.kt / IntlPlan.kt / ViNormalizer.kt / ViNumbers.kt
        │       ├── VoiceCatalog.kt / VoiceListAdapter.kt (tìm, lọc, danh sách giọng)
        │       ├── ReadingState.kt           (thông báo và wake lock khi đang đọc)
        │       ├── EngineMode.kt / BatteryPolicy.kt / DeviceState.kt (chọn ViZipVoice hay Piper-Vi)
        │       ├── SpeechFx.kt               (hiệu ứng từng câu cho app thuyết minh)
        │       ├── Router.kt / Chunker.kt / VoiceRegistry.kt
        │       ├── g2p/                      (tiếng Việt, IntlG2p cho 8 ngôn ngữ Kokoro)
        │       ├── ota/                      (cập nhật data-only, verify + rollback)
        │       └── synth/                    (ViZipVoice, Piper-Vi, Kokoro, DSP, PCM)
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
