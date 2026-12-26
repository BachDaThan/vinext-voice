# Giọng anime đọc tiếng Việt — Anime voice layer

Mục tiêu: **một nhân vật anime (giọng Nhật) đọc được văn bản tiếng Việt**,
cùng các giọng character khác theo demographic (trẻ/già, nam/nữ).

## 1. Ba phương án — so sánh

| # | Phương án | Giấy phép | Trạng thái | Đánh giá |
|---|---|---|---|---|
| **A** | **ViZipVoice zero-shot clone** — ref clip 3–8s của nhân vật → prompt mel một lần, engine đọc tiếng Việt bằng đúng tinh sắc giọng ref | Apache-2.0 | **CHỌN — đã tích hợp** (`scripts/synth_anime.py`) | Không extra dep (chỉ `onnxruntime`), clone 3–8 s không cần train, emotion cues `[cười]` chạy cùng lúc. Giới hạn: tinh sắc giống nhưng *cách nói* (prosody) vẫn là chất đọc tự nhiên của model, không phải performance anime cường điệu. |
| **B** | **RVC post-conversion** — ViZipVoice đọc VN → convert giọng bằng model RVC train trên audio nhân vật (≤10 phút) | **MIT** (RVC-Project) | Giai đoạn 2 — tool external, không bundle | Giọng "anime" mạnh hơn hẳn (giữ được cách nhả chữ đặc trưng). Chi phí: train model riêng cho mỗi nhân vật (RVC WebUI, GPU khuyến nghị). |
| **C** | Seed-VC (zero-shot, không train) | **GPL-3.0** | **Loại** | Chất lượng zero-shot tốt nhưng GPL gắn vào gói MIT = rủi ro pháp lý. |
| C' | so-vits-svc | AGPL-3.0 | **Loại** | |
| C'' | XTTS / viXTTS | CPML (non-commercial) | **Loại** | |
| C''' | VieNeu **v4** (cloning "gần như bản gốc") | **Proprietary** (chỉ qua vieneu.io API) | Không bundle — có thể là lựa chọn API trả phí sau | Không mở mã. |
| C'''' | Vbee, Zalo, FPT TTS (giọng anime VN thương mại) | Thương mại | Không bundle | API có phí; nếu cần có thể ghép sau như một engine khác. |

**Kết luận:** A chạy được ngay với mọi thứ trong repo này; B là bước nâng cấp
cùng chất lượng giấy phép sạch (MIT). C các bản loại hoàn toàn.

## 2. Cách dùng (phương án A)

```bash
# Clone trực tiếp từ clip:
python scripts/synth_anime.py --ref refs/char.wav \
    --text "Đây là tớ đây! [cười] Mời bạn nghe thử nhé."

# Đăng ký 1 lần (save=True), dùng lại bằng tên — không cần ref nữa:
python scripts/synth_anime.py --ref refs/char.wav --name "Co dau nho" \
    --save-voice --text "Xin chào thế giới!"
python scripts/synth_anime.py --name "Co dau nho" --text "Lần sau gặp lại nhé."

# Ref có transcript → enrolment chính xác hơn:
python scripts/synth_anime.py --ref refs/char.wav \
    --ref-text "Boku wa koko ni iru yo." --text "..."
```

## 3. Làm ref clip cho đúng (3–8 giây)

- **Một người nói duy nhất**, không nhạc nền/hiệu ứng (engine tự chuẩn hoá RMS
  prompt và cắt khoảng lặng, nhưng clip sạch vẫn cho kết quả tốt hơn).
- 3–8 giây — ngắn hơn thì không đủ tinh sắc, dài hơn engine tự cắt về 8s.
- Nguồn hợp lệ: clip bạn tự thu, thoại nhân vật trong game/visual novel bạn
  có quyền dùng, anime Việt hóa bạn làm, corpus tổng hợp dạng
  `itoolsjp/Style-Bert-VITS2-Voice-Assets` (xem LICENSES.md §Planned).
- **Không** clone giọng người thật chưa đồng ý; không mạo danh (điều khoản
  Apache-2.0 của ViZipVoice và chính sách sử dụng của repo này đều cấm).

## 4. Text tiếng Việt cho đỡ "cấn"

`scripts/synth_anime.py` (và `synth_vi.py`) tự cảnh báo các bẫy đọc: chuỗi số
dài, ngày `dd/mm/yyyy`, giờ `hh:mm`, viết tắt (TP.HCM, UBND, CSKH...), đoạn
>1500 ký tự. Xử lý: viết hẳn ra chữ trong text nguồn — `ViNormalizer` /
`vi_text.py` lo phần số và ngày, còn tên riêng đặc thù thì bạn tự viết.

## 5. Nâng cấp phương án B (RVC, MIT) — giai đoạn 2

Không bundle vào repo (tool riêng, model riêng). Quy trình tham khảo:

1. Cài RVC WebUI: `github.com/RVC-Project/Retrieval-based-Voice-Conversion-WebUI` (MIT).
2. Chuẩn bị ≥10 phút audio nhân vật (1 nhân vật = 1 model).
3. Train → có `model.pth` riêng cho nhân vật.
4. Pipeline: `synth_anime.py --ref refs/char.wav --out raw.wav` →
   `inference -i raw.wav -m <char_model.pth> -out anime.wav`.
5. Giấy phép model: train từ nguồn bạn có quyền → bạn sở hữu; tải model
   người khác → kiểm tra license từng model trước khi dùng/lưu trữ
   (giống quy tắc `LICENSES.md`).

## 6. Giọng Nhật/Trung cho text gốc

Kokoro có giọng Nhật (`jf_alpha`, `jf_gongitsune`, `jf_nezumi`, `jf_tebukuro`,
`jm_kumo`) và Trung (8 giọng) trong registry — dùng cho **text tiếng Nhật/Trung**
(`scripts/synth_multi.py --lang ja`). Lưu ý: đây là *text Nhật bằng giọng Nhật*;
còn *text Việt bằng giọng anime* thì dùng phương án A/B ở trên (Kokoro không
hỗ trợ tiếng Việt).
