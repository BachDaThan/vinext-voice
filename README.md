# vinext-voice

Gói giọng nói (voice pack) cho ứng dụng đọc sách/văn bản — tiếng Việt tự nhiên
cùng nhiều ngôn ngữ khác, có bộ **router** chọn giọng theo ngôn ngữ / giới tính /
vùng / phong cách, và lộ trình tích hợp vào **vBook** cùng mọi app đọc sách
khác qua **Android System TTS Engine**.

> Trạng thái: script Python và **app Android đều đọc được bằng cả ba engine**
> (ViZipVoice, Piper-Vi, Kokoro), 87 giọng gốc + 1000 giọng biến tấu. Model
> weights tải về máy bạn lúc chạy (repo không chứa trọng số — xem
> [LICENSES.md](LICENSES.md)). Tốc độ trên điện thoại thật chưa được đo.

## ⭐ Giọng anime đọc tiếng Việt

Đúng ý bạn: **nhân vật anime (giọng Nhật) đọc văn bản tiếng Việt** — dùng
`scripts/synth_anime.py` (clone tức thì bằng ViZipVoice, Apache-2.0):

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
| ViZipVoice INT8 (24 kHz) | Apache-2.0 | 33 (30 prompt + alias) | Việt (region Bắc/Trung/Nam, style tự nhiên/kể chuyện/tin tức) + **clone 3–8 s** | Truyền cảm — engine chính, flow matching 4–8 bước |
| Piper-Vi `vivos` (16 kHz) | MIT (engine; điều khoản corpus VIVOS chưa xác minh — xem LICENSES.md §2) | 1 | Việt (mọi giọng ở trên đều đọc được bằng nó) | Siêu tốc — VITS một lượt, ~100 ms/câu |
| Kokoro-82M (24 kHz) | Apache-2.0 | 54 | en-US/GB, es, fr, hi, it, pt-BR, **ja (5)**, **zh (8)** | Nhỏ, đa ngôn ngữ |

Tổng: **87 giọng** (54 Kokoro + 33 Việt), metadata đầy đủ cho UI:
`gender`, `region`, `style`, `age` (schema sẵn — age sẽ có khi thêm giọng
character giai đoạn 2).

### 1000 giọng biến tấu, 14 gói

Mỗi biến tấu là một **seed DSP** (cao độ, tốc độ, độ sáng, vang, radio) áp lên một
giọng gốc, không phải một người đọc mới: 1000 seed dùng chung 90 giọng gốc. Seed
của cùng một giọng gốc được đặt cách xa nhau để dễ phân biệt
([docs/VOICE_FX.md](docs/VOICE_FX.md)). Mỗi gói chỉ 21–38 KB.

| Gói | Seed | Gói | Seed |
|---|---|---|---|
| Đời Thường Miền Bắc | 80 | Ngự Tỷ & Băng Sơn | 72 |
| Đời Thường Trung & Nam | 72 | Thiếu Niên & Nam Thần | 72 |
| Loli & Thiếu Nữ Anime | 72 | Kinh Dị & Trinh Thám | 72 |
| Lão Tổ & Ma Tôn Tiên Hiệp | 80 | Kiếm Hiệp & Cổ Trang | 72 |
| Giọng Hệ Thống & AI | 64 | Ngôn Tình & Đô Thị | 64 |
| Quái Vật & Linh Thú | 64 | Tin Tức, Podcast & Sách Nói | 60 |
| Anh · Nhật · Trung | 100 | Âu · Ấn · Mỹ Latinh | 56 |

Tạo lại: `python scripts/gen_packs.py` (tất định, không dùng số ngẫu nhiên).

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
python scripts/synth_vi.py --file sach.txt --voice "vizipvoice:Ngọc Linh"
# Giọng clone 3–8 giây của chính bạn, hoặc engine siêu tốc:
python scripts/synth_vi.py --text "Chào." --engine vizipvoice --clone my_voice.wav
python scripts/synth_vi.py --text "Chào." --engine piper-vi
python scripts/synth_vi.py --list-voices

# Mọi ngôn ngữ trong registry, một CLI (tự chọn engine theo ngôn ngữ):
python scripts/synth_multi.py --list-voices          # 87 giọng, theo engine
python scripts/synth_multi.py --lang vi --text "Chào bạn."          # -> vizipvoice
python scripts/synth_multi.py --lang vi --engine piper-vi --text "Chào bạn."
python scripts/synth_multi.py --lang vi --clone my_voice.wav --text "Chào bạn."
python scripts/synth_multi.py --lang en --text "Hello from Vinext Voice."  # -> kokoro
python scripts/synth_multi.py --lang ja --voice jf_alpha --text "こんにちは。"
```

`synth_multi.py` mặc định `vizipvoice` cho tiếng Việt và `kokoro` cho 8 ngôn ngữ
còn lại; `piper-vi` chỉ nói tiếng Việt nên từ chối ngôn ngữ khác thay vì đọc sai.

Văn bản dài tự động cắt theo **ranh giới câu** (giới hạn ~250 ký tự/lần gọi của
engine Việt) và **tự cảnh báo bẫy đọc** (chuỗi số dài, ngày/giờ dạng số, viết tắt
TP.HCM/UBND..., đoạn >1500 ký tự) — xem `scripts/vi_text.py`, `docs/ROUTER.md`,
`docs/ANIME.md`.

## Android engine

System TTS engine cho vBook/mọi reader — `android/` trong repo này:

```bash
gradle -p android assemblePlainDebug        # APK mặc định: MIT/Apache, không có espeak-ng
gradle -p android testPlainDebugUnitTest    # parity vs Python reference
# Bản có espeak-ng (GPL-3), chỉ khi có cờ:
gradle -p android -PwithEspeakNg assembleEspeakDebug
```

Đọc ngay trên máy, offline sau khi tải gói trong app: tiếng Việt bằng ViZipVoice
(24 kHz, 33 giọng gốc + 844 biến tấu, clone được 3–8 giây) hoặc Piper-Vi (siêu
tốc, ~100 ms/câu), và Anh, Nhật, Trung, Tây Ban Nha, Pháp, Hindi, Ý, Bồ Đào Nha
bằng Kokoro (54 + 156). Chế độ Tự động / Chất lượng / Nhanh chọn ViZipVoice hay
Piper-Vi theo pin và cấu hình máy. Chi tiết: `android/README.md` +
`docs/ANDROID_TTS.md`.

## Tests

```bash
python -m unittest discover -s tests -v
```

132 test: router (hard-filter ngôn ngữ, chấm điểm soft-attr, deterministic,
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
- `docs/ACCEPTANCE_11.md` — bản 11.0 đã kiểm chứng được gì trong sandbox, gì
  chỉ CI trả lời được (Kotlin/Gradle/NDK/APK), và gì phải đo trên máy thật
  (TTFA, nhiệt, chất lượng clone). Đọc trước khi tin một con số hiệu năng.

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
  qua engine này. **Đã xong phần engine, nằm trong `android/`** (ViZipVoice,
  Piper-Vi, Kokoro). Còn lại: đo trên điện thoại thật và thử với vBook. Chi tiết:
  `docs/ANDROID_TTS.md`.
