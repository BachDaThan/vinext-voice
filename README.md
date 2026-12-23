# vinext-voice

Gói giọng nói (voice pack) cho ứng dụng đọc sách/văn bản — tiếng Việt tự nhiên
cùng nhiều ngôn ngữ khác, có bộ **router** chọn giọng theo ngôn ngữ / giới tính /
vùng / phong cách, và lộ trình tích hợp vào **vBook** cùng mọi app đọc sách
khác qua **Android System TTS Engine**.

> Trạng thái: **Phase 1 — scaffold**. Scripts dùng API thật của engine, registry
> thật (90 giọng), tests thật (51 test). Model weights tải về máy bạn lúc chạy
> (repo không chứa trọng số — xem [LICENSES.md](LICENSES.md)).

## ⭐ Giọng anime đọc tiếng Việt

Đúng ý bạn: **nhân vật anime (giọng Nhật) đọc văn bản tiếng Việt** — dùng
`scripts/synth_anime.py` (VieNeu instant cloning, Apache-2.0):

```bash
# Clone trực tiếp từ clip nhân vật 3–8 giây:
python scripts/synth_anime.py --ref refs/char.wav \
    --text "Đây là tớ đây! [cười] Mời bạn nghe thử nhé."

# Đăng ký 1 lần, dùng lại bằng tên:
python scripts/synth_anime.py --ref refs/char.wav --name "Co dau nho" \
    --save-voice --text "Xin chào thế giới!"
python scripts/synth_anime.py --name "Co dau nho" --text "Lần sau gặp lại nhé."
```

Cùng với đó: **giọng Nhật/Trung của Kokoro** (`jf_alpha`, `jf_gongitsune`,
`jf_nezumi`, `jf_tebukuro`, `jm_kumo` + 8 giọng Trung) có sẵn trong registry
cho text tiếng Nhật/Trung. Phương án nâng cấp giọng anime mạnh hơn (RVC,
giấy phép MIT) và danh sách loại trừ (Seed-VC GPL, so-vits-svc AGPL, XTTS
non-commercial): xem [docs/ANIME.md](docs/ANIME.md).

## Giọng trong gói (registry)

| Engine | Giấy phép | Số giọng | Ngôn ngữ | Chất lượng |
|---|---|---|---|---|
| VieNeu v3 Turbo (48 kHz) | Apache-2.0 | 25 | Việt (region Bắc/Trung/Nam, style tự nhiên/kể chuyện/tin tức) + **clone giọng anime** | Mức người thật — engine chính |
| VieNeu v3 Nano (24 kHz) | Apache-2.0 | 11 | Việt (clone được) | Nhanh, cho CPU yếu |
| Kokoro-82M (24 kHz) | Apache-2.0 | 54 | en-US/GB, es, fr, hi, it, pt-BR, **ja (5)**, **zh (8)** | Nhỏ, đa ngôn ngữ |

Tổng: **90 giọng** (45 nam / 45 nữ), metadata đầy đủ cho UI:
`gender`, `region`, `style`, `age` (schema sẵn — age sẽ có khi thêm giọng
character giai đoạn 2).

## Cài đặt

```bash
python3 -m venv .venv && source .venv/bin/activate
pip install -r requirements.txt
# espeak-ng cần cho Kokoro (fallback ngoài-vùng-miêu-ta + một số ngôn ngữ):
sudo apt-get install -y espeak-ng        # Debian/Ubuntu; brew install espeak-ng (macOS)
```

Yêu cầu: Python 3.10+, ~2–4 GB đĩa cho weights (xem `download_models.py`).

## Tải model (một lần, sau đó offline)

```bash
python scripts/download_models.py --engine all --smoke
```

`--smoke` tổng hợp 1 câu ngắn cho mỗi engine để xác nhận cả chuỗi
(weights + voices + codec) chạy được.

## Tổng hợp

```bash
# Việt Nam — router tự chọn giọng theo yêu cầu:
python router/router.py --lang vi --gender female --region bac --explain

# Việt Nam — chỉ định giọng / engine:
python scripts/synth_vi.py --text "Xin chào Việt Nam!" --out outputs/hello.wav
python scripts/synth_vi.py --file sach.txt --voice "vieneu-turbo:Ngọc Linh"
python scripts/synth_vi.py --list-voices

# Đa ngôn ngữ (Kokoro):
python scripts/synth_multi.py --list-voices
python scripts/synth_multi.py --lang en --text "Hello from Vinext Voice."
python scripts/synth_multi.py --lang ja --voice jf_alpha --text "こんにちは。"
```

Văn bản dài tự động cắt theo **ranh giới câu** (giới hạn ~250 ký tự/lần gọi của
VieNeu) và **tự cảnh báo bẫy đọc** (chuỗi số dài, ngày/giờ dạng số, viết tắt
TP.HCM/UBND..., đoạn >1500 ký tự) — xem `scripts/vi_text.py`, `docs/ROUTER.md`,
`docs/ANIME.md`.

## Android engine (scaffold)

System TTS engine cho vBook/mọi reader — `android/` trong repo này:

```bash
gradle -p android assemblePlainDebug        # APK mặc định: 0 lib native
gradle -p android testPlainDebugUnitTest    # parity vs Python reference
# G2P espeak-ng (Kokoro non-EN) chỉ khi có cờ:
gradle -p android -PwithEspeakNg assembleEspeakDebug
```

Đọc tiếng Việt ngay trên máy bằng VieNeu Nano (ONNX, offline sau khi tải gói
trong app): 11 giọng gốc + 109 giọng biến tấu. Turbo và Kokoro chưa có trên điện
thoại. Chi tiết: `android/README.md` +
`docs/ANDROID_TTS.md`.

## Tests

```bash
python -m unittest discover -s tests -v
```

51 test: router (hard-filter ngôn ngữ, chấm điểm soft-attr, deterministic,
fallback), text-chunking (giữ nguyên văn bản, câu cảm/chữ không bị cắt),
**cảnh báo bẫy đọc** (số dài/ngày/giờ/viết tắt/đoạn quá dài), giọng **ja/zh
có mặt** trong registry + ref 54 giọng chính thức, và **license-guard** cho
registry (chỉ Apache-2.0/MIT/CC-BY-4.0 vào được, cấm CC-BY-NC/AGPL/repo bị
liệt trong LICENSES.md).

## Registry & router

- `voices/registry.json` — nguồn sự thật cho mọi voice metadata. Sinh bằng
  `python scripts/gen_registry.py` (offline được; chạy online để đối chiếu
  danh sách giọng Kokoro trên HuggingFace).
- `router/router.py` — chọn giọng: hard-filter ngôn ngữ + chấm điểm
  giới tính/vùng/phong cách/sở thích. Giải thích bằng `--explain`.
- `docs/ROUTER.md` — schema, thuật toán (3 phương án so sánh), fallback.
- `docs/ANDROID_TTS.md` — kế hoạch Android System TTS Engine để vBook và mọi
  app đọc sách dùng chung gói giọng này.

## Giấy phép

- **Code trong repo này**: MIT (xem [LICENSE](LICENSE)).
- **Trọng số model tải về lúc chạy**: Apache-2.0 — chi tiết, nguồn, và danh
  sách **loại trừ** (bản CC-BY-NC, clone giọng thật, ...) trong
  [LICENSES.md](LICENSES.md).
- File [NOTICE](NOTICE) ghi attribution cho các thành phần Apache-2.0.

## Lộ trình

- **Phase 2** — app player: picker giọng theo demo/năm tuổi/tính cách;
  **RVC (MIT)** cho giọng anime đậm chất hơn (train nhân vật, xem
  docs/ANIME.md §5), pre-render audio, waveform UI.
- **Phase 3** — Android System TTS Engine (`android.intent.action.TTS_SERVICE`):
  registry.json thành danh sách voice của hệ thống → vBook và mọi reader đọc
  qua engine này. **Đã đọc được, nằm trong `android/`** (service + router +
  normalizer + G2P + VieNeu Nano ONNX). Còn lại: VieNeu Turbo, Kokoro.
  Kế hoạch chi tiết: `docs/ANDROID_TTS.md`.
