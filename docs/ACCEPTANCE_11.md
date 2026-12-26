# 11.0 acceptance — what is verified, and where

Bản này tách rõ **việc đã kiểm chứng trong sandbox** khỏi **việc chỉ CI hoặc máy
thật mới trả lời được**. Không có dòng nào ở §1 được suy ra từ trí nhớ: mỗi dòng
là một lệnh đã chạy và kết quả đã đọc.

## 0. Phạm vi đã làm

| # | Hạng mục | Trạng thái |
|---|---|---|
| 1 | Đổi engine sang `vizipvoice` + `piper-vi` (+ vocoder Vocos 24 kHz bắt buộc), catalogue có SHA-256, cập nhật license/notice | ✅ code + test; hash thật còn thiếu (§4.1) |
| 2 | Remap 36 giọng Việt, giữ nguyên id/metadata/14 gói/1.000 seed | ✅ sinh lại + test parity |
| 3 | Synthesizer Python + Android, clone 3–8 s, nhãn `ViZipVoice (Truyền cảm & Clone)` / `Piper-Vi (Siêu tốc)` | ✅ code + vector test |
| 4 | Đồng bộ ViNext Voice SDK v11.0 (`vxs_gate_enter`, `-march=armv8-a+simd`, trang 16 KB, `-PwithNativeCore`, wrapper ctypes có fallback NumPy) | ✅ host test PASS; APK/NDK chờ CI |
| 5 | OTA data-only, fail-closed | ✅ code + test; swap/rollback thật chờ máy |
| 6 | Tài liệu Kaggle 2 ô (T4 x2) | ✅ tài liệu + test ràng buộc tài liệu với code |
| 7 | Acceptance ≥132 test, host test PASS, CI sạch | ✅ 225 test Python + suite JUnit; CI xanh ở run `51899443974` (5 job, `release-apk` chỉ chạy trên `main`); bản sửa crash foreground service (§0.3) chờ run kế tiếp; hash SHA-256 thật của weight vẫn thiếu (§4.1) |

Các commit của đợt 11.0 nằm trên nhánh `arena/686d2751-vinext-voice` (PR #13).
Ba commit đầu dựng tính năng — `0a62302` (engine + catalogue + OTA data-only),
`7342d24` (tách file, pin thư mục, test tài liệu Kaggle), `c2f2a69` (CLI đa ngôn
ngữ, CI matrix) — phần còn lại là các vòng sửa CI, mỗi commit ghi rõ triệu chứng
và nguyên nhân trong message (bắt đầu từ `e44e38f`, kết thúc ở `356be34`).

### 0.1 Vì sao `piper-vi` cần một "loa mặc định" tổng hợp

`piper-vi` chỉ khai báo trong khối `engines` (`repo`, `model_path`,
`default_voice: vivos`) và **không** có dòng nào trong `voices` — đó là engine
siêu tốc một giọng. Hệ quả đã gặp trên CI: `voiceFor(..., Tier.PIPER)` không
tìm được giọng thay thế (`presetFor(engine = "piper-vi")` trả `null`), còn khi
`Router.pickVoice` trả về giọng của engine khác thì `speak()` nhận một
`SpeechVoice` thuộc engine chưa cài và **quay vô hạn** ở vòng `store.acquire()`.

Cách sửa (đều nằm trong code, không thêm asset):

* `VoiceRegistry.soloVoice(engineId)` dựng `piper-vi:vivos` từ khối `engines`
  khi catalogue không có giọng nào của engine đó (engine có catalogue thì trả
  `null`).
* `SpeechEngine.standIn()` chỉ nhận giọng thay thế **đúng engine**, sau đó mới
  tới `soloVoice()`; `voiceFor()` từ chối trả về giọng lệch engine.
* Vòng `store.acquire()` bị chặn: 3 lần thì trả `Outcome.MODEL_MISSING` thay vì
  quay mãi (trước đây CI chỉ thấy "test timed out").
* Pin/seed cũ kiểu `piper-vi:Adam` vẫn phân giải được về `piper-vi:vivos`.

### 0.2 OTA đọc registry 11.0

Registry 11.0 khai `engines` dưới dạng **object** theo id (trước đây là array),
và tên file gói giữ URL cũ (`voices/packs/pack_1.json`) trong khi `id` đã thành
`pack_daily`. Hai chỗ này từng làm `OtaContentUpdater` **từ chối mọi bản cập
nhật**: `validateRegistry` đòi array, còn `validatePack` đòi id bằng tên file.
Nay `engines` nhận cả hai dạng (cùng một bộ luật id/license), và id của gói được
tra từ registry (`packs[].file -> id`) thay vì đoán từ tên file.

Cùng đợt: dấu `last_check` thiếu nay được hiểu là "chưa kiểm tra lần nào" (trước
đây đọc thành 0, nên `now - 0 < 6 h` làm lần kiểm tra đầu tiên bị bỏ qua trên
máy có đồng hồ nhỏ/sai).

### 0.3 Crash `MissingForegroundServiceTypeException` trên Android 14+

SM-M515F (Android 14) chết giữa lúc tải model: `ModelDownloadWorker` gọi
`setForegroundAsync()`, WorkManager dựng `SystemForegroundService`, nhưng service
đó **không khai `foregroundServiceType`** — từ API 34 Android ném
`MissingForegroundServiceTypeException` ngay trong service, nên `try/catch` phía
worker không đỡ được. App đặt `targetSdk = 35` nên luật API 34 áp dụng trên mọi
máy Android 14+, không riêng máy nào.

Sửa: manifest khai lại node của thư viện với `tools:node="merge"` và
`android:foregroundServiceType="dataSync"` (kèm `xmlns:tools`), giữ nguyên
`FOREGROUND_SERVICE_DATA_SYNC`. Phía Kotlin: `setForegroundAsync` chỉ còn **một**
điểm gọi trong `tryForeground()`, guard `>= Build.VERSION_CODES.Q`, bắt
`Throwable` (WorkManager bọc lỗi trong `ExecutionException`) và **nhớ** lần bị từ
chối để các mốc tiến độ sau chỉ cập nhật notification thay vì gọi lại — lần đầu
bị từ chối không làm hỏng việc tải.

`tests/test_android_manifest.py` khoá lại cả hai phía (đã thử phá: bỏ type, bỏ
quyền, đổi type trong worker → test đỏ), vì suite Kotlin không bao giờ nhìn thấy
manifest.

### 0.4 Tải model sai đường dẫn: `vivos` thay `vais1000`, `voices/` thay `prompts/`

Triệu chứng trên máy: hai dòng `Piper-Vi` và `ViZipVoice` kẹt ở `Đang tải… ? / ?`
rồi `Tải lỗi`. Nguyên nhân là **đường dẫn trong pin không tồn tại ở repo thật**,
nên request trả 404 trước khi có byte nào (vì thế `? / ?`), và một số file bị đặt
sai chỗ:

* `rhasspy/piper-voices` **không có** `vi/vi_VN/vais1000/medium/`. Giọng Việt nó
  thật sự có là `vi/vi_VN/vivos/x_low/vi_VN-vivos-x_low.onnx` (+ `.onnx.json`),
  một VITS **16 kHz** chứ không phải 22,05 kHz.
* `BachDaThan/ViZipVoice-ONNX-INT8` để **30 clip tham chiếu trong `voices/`**,
  không phải `prompts/`; gói này cũng **không có `model.json`**. Hai file
  `text_encoder_int8.int8.onnx` / `fm_decoder_int8.int8.onnx` là bản quantize hai
  lần của chính hai graph thật → nằm trong `excluded`, không tải.

Sửa, đồng bộ ở cả bốn nơi (`scripts/tts_engines.py`, `scripts/gen_registry.py`,
`voices/registry.json` + bản asset, `EnginePins.kt` / `OrtPiperSynthesizer.kt`):

* Piper-Vi: `sampleRate = 16_000`, `vivos` x_low. Size/hash **không bịa**: để
  `null`, `EngineCatalog.engineSpec` lấy từ Hub listing lúc tải, và file không có
  trong listing là `IOException` chứ không phải một lượt tải không kiểm tra.
* ViZipVoice: `text_encoder.int8.onnx` 5.317.497 B / `fm_decoder.int8.onnx`
  123.759.585 B kèm SHA-256 do chủ dự án cấp; `tokens.txt` (1.600 B) và
  `config.json` (1.463 B) **không pin hash** — digest cấp cho hai file này chỉ có
  **63 ký tự hex**, không phải SHA-256, nên không được ghi vào (test
  `test_sizes_and_hashes_are_plausible` sẽ đỏ).
* Vocoder 24 kHz: `EngineCatalog.repoVocoder()` dùng file `*vocos*.onnx` /
  `*vocoder*.onnx` **trong chính repo model** nếu listing có (size + hash lấy từ
  listing đó), chỉ khi repo không có mới rơi về asset release `vocos_24khz.onnx`
  đã pin (MIT, `bcb3b970…d3cc0`).
* Lỗi mạng/404: `downloadFileResumable` đã có `connectTimeout = 15 s`,
  `readTimeout = 30 s`; thông báo lỗi giờ nêu **tên file + mã HTTP + URL** (trước
  chỉ có mã), và UI/notification không còn hiện `? / ?` khi chưa biết tổng dung
  lượng (`state_downloading_unknown_fmt`).

Kiểm chứng: `tests/test_models_manifest.py` khoá đường dẫn `vivos`, `voices_dir`,
hai SHA-256 thật, việc không còn `prompts/` trong pin, và so `registry.engines`
với `EnginePins.kt`; suite Kotlin khoá `16_000` và tên file; `OmegaStreamingTest`
có thêm test "vocoder lấy từ repo khi repo có". Sandbox **không** tải được
`huggingface.co`, nên việc tải thật vẫn thuộc §3. CI của PR #15 xác nhận phần
compiler: `EnginePinsTest`, `PiperConfigTest`, `OmegaStreamingTest` và toàn bộ
suite JUnit xanh (`android-unit-tests`, run `51923497315`); hai vòng đỏ trước đó
là thật và đã sửa — `SAMPLE_RATE` không định danh được từ hàm top-level, và
`unknownSizesAreNullNotGuesses` còn giữ kỳ vọng cũ (63 MB / size null).

## 1. Đã kiểm chứng trong sandbox

| Việc | Lệnh | Kết quả |
|---|---|---|
| Toàn bộ suite Python | `python3 -m unittest discover -s tests` | **Ran 225 tests … OK (skipped=2)** |
| Cùng suite qua pytest (đúng lệnh của CI) | `python3 -m pytest tests/ -q` | **223 passed, 2 skipped** |
| Khoảng trắng / cân bằng Kotlin | `python3 scripts/check_kotlin_structure.py` | **118/118 balanced** |
| Native core C11 trên host (`-Werror`) | `bash scripts/host_test_voice_sdk.sh` | **HOST TEST: ALL PASS** (governor, router, FX block-invariance, VeriCode certificate: built / verifies / tampered rejected / truncated rejected) |
| Generator tất định | `gen_registry.py && gen_packs.py && gen_ota_manifest.py && gen_android_assets.py --router-vectors` rồi `git status --porcelain voices/ …` | **không đổi một byte nào** |
| Registry | `voices/registry.json` | 87 giọng (33 `vizipvoice` + 54 `kokoro`), 14 gói, **1.000 seed**, `defaults.vi = vizipvoice:adam_bua`, `defaults.en = kokoro:af_heart` |
| OTA manifest | `voices/ota_manifest.json` | schema `vinext-voice.ota/1`, **15 file**, chỉ `REGISTRY`/`PACK`/`DICTIONARY` |
| Mọi `import com.vinext.voice.X` trỏ tới khai báo có thật | quét 208 khai báo trong `android/app/src` | không còn import treo sau khi xoá engine cũ |
| CI của PR #13 (toàn bộ job) | `gh run view 51899443974` | **success** — `python-parity`, `model`, `native-sdk-host`, `apk-native-core`, `android-unit-tests` (ba vòng sửa: `PrefetchEngineTest`, `SpeechEngineTest`, OTA/registry) |
| CI của PR #15 (sửa tải model, §0.4) | `gh pr checks 15` trên run `51923497315` | **toàn bộ xanh**: `android-unit-tests` (Kotlin compile + JUnit, 4m28s), `apk-native-core`, `model`, `native-sdk-host`, `python-parity`; `release-apk` skip vì không phải `main` |
| Manifest + foreground service | `python3 -m unittest tests.test_android_manifest` | **7/7 pass** — `FOREGROUND_SERVICE_DATA_SYNC` có mặt, `SystemForegroundService` khai `foregroundServiceType="dataSync"` với `tools:node="merge"`, mỗi type có quyền đi kèm, worker truyền type sau guard API và không để lỗi foreground thoát ra |
| Workflow chỉ gọi file có thật | `python3 -m unittest tests.test_ci_workflow` | 8/8 pass (script, lớp JUnit, asset APK, generator, `-PwithNativeCore`, danh sách nguồn C của CMake khớp host test) |
| Tài liệu Kaggle khớp code | `python3 -m unittest tests.test_kaggle_doc` | 11/11 pass, gồm parse **mọi ô Python** của tài liệu |
| Kích thước file | `wc -l` các file mới | `OtaContentUpdater` 234, `OtaManifest` 236, `OtaVerifier` 69, `OtaRuntime` 59, `OrtZipVoiceSynthesizer` 259, `ZipVoiceVoices` 216, `ZipVoiceFrontEnd` 231, `OrtPiperSynthesizer` 180, `CharTokenizer` 41, `synth_multi.py` 221, `vizipvoice_engine.py` 268, `vizipvoice_features.py` 145, `voice_preset.py` 84 |

Phần Python **không** cần mạng, **không** cần JVM: mọi test đều chạy bằng
`unittest` thuần, không import `onnxruntime`/`torch` ở mức module.

## 2. Chỉ CI mới trả lời được

Sandbox này **không có** `java`, `kotlinc`, `gradle`, `cmake`, `ndk-build`, và
**không** truy cập được `huggingface.co` / `raw.githubusercontent.com` /
release asset của GitHub (HTTP 000). Vì vậy:

| Việc | Job | Điều kiện xanh |
|---|---|---|
| Kotlin **biên dịch** được (11.0 là ~1.000 dòng Kotlin mới, chưa từng compile) | `android-unit-tests` | `gradle -p android testPlainDebugUnitTest` |
| JUnit thật (SHA-256 mismatch → rollback, OTA reject, router vector, engine pin ↔ manifest) | `android-unit-tests` | toàn bộ test class xanh |
| Lint API 27 (mọi call mới phải có trên Android 8.1) | `android-unit-tests` | `lintPlainDebug` sạch |
| APK chứa đúng asset, **không** chứa `.so` lạ | `android-unit-tests` | bước “Check what is in the APK” |
| `assemblePlainRelease` (R8 + resource shrink) | `android-unit-tests` | APK release có mặt |
| NDK build `libvinext_voice_sdk.so` (`-march=armv8-a+simd`, trang 16 KB, `-PwithNativeCore`) | `apk-native-core` | `.so` nằm trong APK debug **và** release |
| JNI marker sống sót qua R8 | `apk-native-core` | chuỗi `NativeVoiceCore`, `nativeVersion`, `vinext_voice_sdk` trong dex |
| Kokoro parity trên weight thật | `model` | `KokoroModelParityTest` |
| Python suite + generator tất định lại từ đầu | `python-parity` | `pytest tests/ -q` + `git diff --exit-code` |

**Chưa có** job parity cho `vizipvoice`/`piper-vi`; lý do ghi ở §4.2–4.3 và
ngay trong comment của workflow. Đây là khoảng trống đã biết, không phải xanh
giả: matrix chỉ còn Kokoro nên CI không thể “pass” bằng một test không tồn tại.

## 3. Chỉ máy thật mới trả lời được

Không có số đo nào dưới đây được suy ra từ lý thuyết; tất cả còn trống:

1. **TTFA / thời gian mỗi câu** của ViZipVoice trên Snapdragon 730 (mục tiêu
   1–3 s/câu, engine cũ 16–22 s) — cần logcat tag `VinextVoiceTTFA`.
2. **Nhiệt và pin** sau 30 phút đọc liên tục (`ThermalGovernor`, `BatteryPolicy.Tier`).
3. **Chất lượng clone 3–8 s**: nghe 30 preset + clip người dùng, so với bản Python.
4. **Trang 16 KB**: chỉ xác nhận trên Android 15/16 arm64 (kiểm tra
   `readelf -lW libvinext_voice_sdk.so` trong APK release ở CI, cộng cài thật).
5. **OTA thật**: swap nguyên tử + rollback khi mạng đứt giữa chừng trên thiết bị.
6. **APK cài đè** giữ đúng chữ ký (job `release-apk`).
7. **Hai lượt tải model thật** (Piper-Vi `vivos` và ViZipVoice `voices/`): phải
   xong không 404 và không còn `? / ?`; đây là thứ sandbox không kiểm được vì
   `huggingface.co` bị chặn. Nếu repo model có vocoder riêng thì lượt tải chỉ đi
   một host — kiểm bằng logcat (xem URL trong thông báo lỗi nếu có).

## 4. Quyết định đã biết, cần nhắc lại khi đọc kết quả

### 4.1 SHA-256 của weight vẫn `null`

`voices/model_manifest.json` có `verified_at: null` và **0 file** có hash; chỉ
vocoder `vocos_24khz.onnx` có hash thật lấy từ metadata release
(`bcb3b970…ed3cc0`, 54.157.409 B, MIT). Hệ quả, theo đúng thiết kế fail-closed:

* `scripts/download_models.py` **từ chối** tải file chưa ghim (trừ `--allow-unverified`).
* `EngineCatalog`/`ModelStore` của Android chỉ **kiểm cái gì đã ghim** (hash
  `null` → kiểm size), nên app vẫn tải được nhưng không xác thực nội dung.

Điền hash bằng `python scripts/fetch_model_manifest.py --engine vizipvoice` trên
máy có mạng, commit manifest. Không có hash nào bị bịa trong repo này.

### 4.2 Paritiy `vizipvoice` cần noise truyền vào

Flow matcher khởi đầu từ nhiễu Gauss: Kotlin dùng `Random(seed)` của mình, Python
dùng `np.random.default_rng(seed)`. Hai RNG khác nhau ⇒ **không thể** so mẫu âm
thanh dù cùng weight. Cần một API nhận `noise: FloatArray?` (hoặc một seed stream
dùng chung) rồi mới dựng `VizipVoiceModelParityTest`. Hiện `model` matrix chỉ có
Kokoro vì lý do này.

### 4.3 `piper-vi` chưa có job parity

Cùng lý do hash (§4.1): weight chưa ghim nên chưa muốn dựng một job đỏ vô nghĩa.
Khi có hash, thêm `piper`/`piper_reference.py` (chạy `noise_scale = 0` để tất
định) — phần Kotlin (`OrtPiperSynthesizer`) đã sẵn sàng.

### 4.4 Giấy phép của từng engine (khớp `voices/model_manifest.json`)

| Engine | License | Nguồn |
|---|---|---|
| `vizipvoice` | Apache-2.0 | `BachDaThan/ViZipVoice-ONNX-INT8` (ViZipVoice, char tokenizer, 24 kHz) |
| vocoder | MIT | `vocos_24khz.onnx` — Vocos của charactr, **bắt buộc**, không thay được bằng vocoder khác |
| `piper-vi` | MIT (engine; điều khoản corpus VIVOS **chưa xác minh**) | `rhasspy/piper-voices` `vi_VN-vivos-x_low`, 16 kHz |
| `kokoro` | Apache-2.0 | `onnx-community/Kokoro-82M-v1.0-ONNX` |

Không có engine NC/AGPL nào trong repo; chi tiết đầy đủ ở `LICENSES.md` và
`NOTICE`, và `tests/test_registry.py` là cổng chặn license.

### 4.5 espeak-ng (GPL-3) không bao giờ được CI build

Flavor `espeak` vẫn tồn tại trong `build.gradle.kts` nhưng **chỉ** khi ai đó chạy
`-PwithEspeakNg`; workflow không có cờ đó và `tests/test_ci_workflow.py` giữ
nguyên tắc này.

## 5. Chạy lại phần sandbox

```bash
git clone --branch arena/686d2751-vinext-voice \
    https://github.com/BachDaThan/vinext-voice.git && cd vinext-voice

pip install --break-system-packages -r requirements.txt pytest

python3 -m unittest discover -s tests          # 225 test
python3 -m pytest tests/ -q                    # 223 passed, 2 skipped
python3 scripts/check_kotlin_structure.py      # 118/118
bash scripts/host_test_voice_sdk.sh            # HOST TEST: ALL PASS

# generator phải tất định (CI chặn bằng git diff --exit-code)
python3 scripts/gen_registry.py && python3 scripts/gen_packs.py \
  && python3 scripts/gen_ota_manifest.py && python3 scripts/gen_android_assets.py --router-vectors
git status --porcelain voices/ android/app/src/main/assets android/app/src/test/resources
```

Không có bước nào ở trên cần GPU, mạng, hay JVM.
