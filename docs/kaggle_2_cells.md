# Kaggle 2 ô — render 1000 giọng trên T4 x2 rồi tự push GitHub

Copy lần lượt **Ô 1** và **Ô 2** vào một notebook Kaggle, chạy từ trên xuống.

Bản này dành cho engine 11.0 (`vizipvoice` + `piper-vi` + `kokoro`) và chạy được
trên **Python 3.13 của Kaggle**: mọi thứ phụ thuộc `kokoro==0.9.4` / `spacy` được
cài trong một `venv` Python **3.12** riêng, không đụng vào Python hệ thống.

## Chuẩn bị (một lần)

1. **Mã nguồn phải có trên `main`.** Ô 1 clone `main`; nếu `main` thiếu
   `voices/registry.json` thì Ô 1 dừng ngay và báo rõ.
2. Notebook → *Settings*: **Accelerator = GPU T4 x2**, **Internet = On**.
3. Tạo fine-grained token trên GitHub (*Settings → Developer settings*): chỉ chọn
   repo `BachDaThan/vinext-voice`, quyền **Contents: Read and write**.
4. Notebook → *Add-ons → Secrets*: thêm secret tên `GITHUB_TOKEN`, bật *Attached*.
   Không dán token vào ô code.
5. Bật **Save version → Run in background** cho lần chạy dài (khoảng 25–40 phút).

## Điều cần biết trước khi chạy

| Engine | Seed trong 14 gói | Giọng gốc | Chạy trên |
|---|---|---|---|
| `vizipvoice` (ViZipVoice INT8, 24 kHz, flow matching 8 bước) | 844 | 33 (30 preset + alias) | GPU `cuda:0` |
| `kokoro` (Kokoro-82M, 24 kHz) | 156 | 54 | GPU `cuda:1` |
| `piper-vi` (VITS một lượt, 16 kHz) | 0 (engine siêu tốc của mọi giọng Việt) | 1 | **CPU** — `onnxruntime` |

- Mỗi giọng gốc chỉ render **một lần**, sau đó `apply_dsp_seed` tạo ra từng seed
  (87 lần suy luận cho 1000 giọng). DSP chạy bằng numpy/scipy trên CPU, và ưu tiên
  `libvinext_voice_sdk.so` khi build được (Ô 2 bước 4).
- `vizipvoice` là **non-autoregressive**: 8 bước Euler cho cả câu, không có vòng
  lặp token — đây chính là lý do nó thay được engine 16–22 s/câu cũ.
- 14 gói `voices/packs/*.json` là seed tất định, **đã có sẵn trong repo**; Ô 2 không
  tạo giọng mới. Nó render, kiểm tra chất lượng cả 1000 seed, chạy test, và commit
  **một** file `docs/kaggle_render_report.json`. File `.wav` nằm ngoài repo.

## Ô 1 — Setup (khoảng 6–9 phút)

```python
# ===== Ô 1: SETUP =====
import json, os, shutil, subprocess, sys
from pathlib import Path

WORK = Path("/kaggle/working")
REPO = WORK / "vinext-voice"
VENV = WORK / ".venv"
PY = VENV / "bin" / "python"

def run(*cmd, **kw):
    print("$", *cmd, flush=True)
    subprocess.run([str(c) for c in cmd], check=True, **kw)

# 1) Dọn /kaggle/working (output cũ của notebook này)
os.chdir(WORK)
for p in WORK.iterdir():
    shutil.rmtree(p) if p.is_dir() and not p.is_symlink() else p.unlink()

# 2) Hai T4 phải thật sự có mặt — sai accelerator thì dừng ngay, đừng render 40 phút
import torch
assert torch.cuda.is_available(), "Chưa bật Accelerator = GPU T4 x2"
n_gpu = torch.cuda.get_device_count()
print("GPU:", [torch.cuda.get_device_name(i) for i in range(n_gpu)])
assert n_gpu == 2, f"Cần đúng 2 GPU, thấy {n_gpu}"

# 3) espeak-ng: Piper và Kokoro đều cần (gọi như chương trình riêng, không link)
run("bash", "-lc",
    "command -v espeak-ng >/dev/null || (apt-get -qq update && apt-get -qq install -y espeak-ng)")
run("espeak-ng", "--version")

# 4) venv Python 3.12 — Python 3.13 của Kaggle không cài được kokoro/spacy
run("bash", "-lc", "pip install -q uv")
run("uv", "venv", VENV, "--python", "3.12", "--seed")
run("uv", "pip", "install", "--python", PY, "-q",
    "onnxruntime", "numpy>=1.26", "scipy>=1.11", "soxr>=0.3", "kokoro==0.9.4",
    "misaki[en]", "torch", "torchaudio", "soundfile")

# 5) spaCy model PHẢI cài vào venv, không phải Python hệ thống
run("uv", "pip", "install", "--python", PY, "-q", "spacy")
env = {**os.environ, "UV_SYSTEM_PYTHON": "0"}
run("bash", "-lc", f"{PY} -m spacy download en_core_web_sm", env=env)
run(PY, "-c", "import spacy, kokoro, onnxruntime; "
              "print('spacy', spacy.__version__, '| kokoro+ort OK')")

# 6) Clone main và kiểm tra đủ file mà Ô 2 dùng
run("git", "clone", "--depth", "1", "--branch", "main",
    "https://github.com/BachDaThan/vinext-voice.git", REPO)
index = REPO / "voices/registry.json"
packs = json.loads(index.read_text(encoding="utf-8"))["packs"] if index.is_file() else []
need = ["requirements.txt", "voices/registry.json", "voices/model_manifest.json",
        "voices/ref_vizipvoice_voices.json", "voices/ref_kokoro_voices.json",
        *(p["file"] for p in packs),
        *(f"scripts/{n}.py" for n in
          ("download_models", "gen_packs", "voice_fx", "audio_qc", "vi_text",
           "vizipvoice_engine", "piper_engine", "tts_engines", "synth_vi"))]
missing = [f for f in need if not (REPO / f).is_file()]
assert not missing, f"main thiếu {missing[:5]} — push code trước rồi chạy lại"
assert len(packs) == 14, f"registry có {len(packs)} gói, cần 14"
print("14 gói,", sum(p["count"] for p in packs), "seed")

# 7) Tải trọng số của cả ba engine (~250 MB).
#    download_models.py là fail-closed: file chưa ghim SHA-256 sẽ bị TỪ CHỐI.
#    --allow-unverified chỉ dùng khi bạn vừa đo tay và chấp nhận rủi ro.
run(PY, REPO / "scripts/download_models.py", "--engine", "all")
print("SẴN SÀNG: chạy Ô 2")
```

> Nếu bước 7 báo *"sha256 not pinned"*: đó không phải lỗi cài đặt, mà là catalogue
> đang chờ `scripts/fetch_model_manifest.py` (cần truy cập HuggingFace) điền hash
> thật. Chạy `python scripts/fetch_model_manifest.py --engine vizipvoice` ở máy có
> mạng, commit `voices/model_manifest.json`, rồi chạy lại Ô 1.

## Ô 2 — Render, kiểm tra, push (khoảng 20–35 phút)

```python
# ===== Ô 2: RENDER + VERIFY + PUSH =====
import json, os, subprocess, sys, time, traceback
from pathlib import Path

import torch

WORK = Path("/kaggle/working")
REPO = WORK / "vinext-voice"
VENV = WORK / ".venv"
PY = VENV / "bin" / "python"
WAVS = WORK / "wav"
TMP = WORK / "tmp"
WAVS.mkdir(exist_ok=True); TMP.mkdir(exist_ok=True)

# 1) Token từ Kaggle Secrets → GIT_ASKPASS (không bao giờ nằm trong URL/log)
token = None
try:
    from kaggle_secrets import UserSecretsClient
    token = UserSecretsClient().get_secret("GITHUB_TOKEN")
except Exception as exc:
    print("Không đọc được secret:", exc)
assert token and token.startswith(("ghp_", "github_pat_")), "Thiếu secret GITHUB_TOKEN"
askpass = TMP / "askpass.sh"
askpass.write_text("#!/bin/sh\ncase \"$1\" in *Username*) echo x-access-token;; *) "
                   f"echo '{token}';; esac\n", encoding="utf-8")
askpass.chmod(0o700)
GIT_ENV = {**os.environ, "GIT_ASKPASS": str(askpass), "GIT_TERMINAL_PROMPT": "0"}

def run(*cmd, env=None, **kw):
    print("$", *cmd, flush=True)
    return subprocess.run([str(c) for c in cmd], check=True, env=env, **kw)

# 2) Git identity + remote có token chỉ qua askpass
run("git", "-C", REPO, "config", "user.name", "Kaggle Render Bot")
run("git", "-C", REPO, "config", "user.email", "bot@users.noreply.github.com")
run("git", "-C", REPO, "remote", "set-url", "origin",
    "https://github.com/BachDaThan/vinext-voice.git")
```

Bước 3 và 4 của Ô 2 tạo một worker (file riêng, ở dưới), build native core nếu
máy có `gcc`, rồi chạy **ba tiến trình song song**: `vizipvoice` trên `cuda:0`,
`kokoro` trên `cuda:1`, `piper-vi` trên CPU.

```python
worker = TMP / "render_worker.py"
worker.write_text(r'''
import json, os, sys, time, traceback
from pathlib import Path
REPO, WAVS, TMP, WHO = Path(sys.argv[1]), Path(sys.argv[2]), Path(sys.argv[3]), sys.argv[4]
sys.path.insert(0, str(REPO))

import numpy as np
import soundfile as sf
from scripts.tts_engines import open_kokoro, open_piper, open_vizipvoice, preset_for
from scripts.vi_text import chunk_text, expand_pronunciation, prepare_text
from scripts.voice_fx import apply_dsp_seed

SILENCE_SECONDS = 0.18
# Kokoro lang_code -> (registry lang, pipeline code)
KOKORO_LANGS = {"en-US": "a", "en-GB": "b", "es": "e", "fr": "f", "it": "i",
                "pt-BR": "p", "hi": "h", "ja": "j", "zh": "z"}
TEXT = {
    "vi": "Chào bạn, hôm nay trời đẹp quá! Mình cùng đọc một câu chuyện nhé.",
    "en-US": "The gate opens slowly, and a new story begins tonight.",
    "en-GB": "The gate opens slowly, and a new story begins tonight.",
    "es": "La puerta se abre despacio y esta noche empieza una nueva historia.",
    "fr": "La porte s'ouvre lentement et une nouvelle histoire commence ce soir.",
    "it": "La porta si apre lentamente e stasera comincia una nuova storia.",
    "pt-BR": "A porta se abre devagar e uma nova história começa esta noite.",
    "hi": "दरवाज़ा धीरे धीरे खुलता है और आज रात एक नई कहानी शुरू होती है।",
    "ja": "扉がゆっくりと開き、今夜、新しい物語が始まります。",
    "zh": "大门缓缓打开，新的故事今晚开始了。",
}

registry = json.loads((REPO / "voices/registry.json").read_text(encoding="utf-8"))
by_voice = {(v["engine"], v["voice"]): v for v in registry["voices"]}

# Nhóm seed theo giọng gốc: mỗi giọng render một lần, mọi seed dùng lại bản gốc.
bases = {}
for entry in registry["packs"]:
    pack = json.loads((REPO / entry["file"]).read_text(encoding="utf-8"))
    for seed in pack["voices"]:
        bases.setdefault((seed["engine"], seed["base_voice"], seed["lang"]), []).append(
            (pack["id"], seed))
mine = [k for k in sorted(bases) if k[0] == WHO]

ENGINES = {}

def engine_for(engine_id, lang=None):
    """Mỗi tiến trình giữ tối đa một engine: nạp lại 33 giọng là quá đắt."""
    key = (engine_id, lang)
    if key not in ENGINES:
        if engine_id == "piper-vi":
            ENGINES[key] = open_piper()
        elif engine_id == "kokoro":
            ENGINES[key] = open_kokoro(KOKORO_LANGS[lang])
        else:
            ENGINES[key] = open_vizipvoice(steps=8)
    return ENGINES[key]

def render(engine_id, voice, lang, text):
    """-> (mẫu float64, sample_rate). Mỗi engine một đường, không trộn."""
    clean, speakable = prepare_text(text)
    if not speakable:
        raise ValueError("nothing speakable")
    if engine_id == "piper-vi":
        pipe = engine_for("piper-vi")
        return np.asarray(pipe.synthesize(clean), dtype=np.float64), pipe.sample_rate
    if engine_id == "kokoro":
        kp = engine_for("kokoro", lang)
        parts = [np.asarray(r.audio, dtype=np.float64) for r in kp(text, voice=voice, speed=1.0)
                 if getattr(r, "audio", None) is not None]
        return (np.concatenate(parts) if parts else np.zeros(0)), 24000
    vox = engine_for("vizipvoice")
    entry = by_voice.get(("vizipvoice", voice))
    if entry is None:
        raise KeyError(f"voice {voice!r} không có trong registry")
    prompt = preset_for(vox, entry)
    parts = []
    for chunk in chunk_text(expand_pronunciation(clean)):
        if parts:
            parts.append(np.zeros(int(SILENCE_SECONDS * vox.sample_rate)))
        parts.append(np.asarray(vox.synthesize(chunk, prompt), dtype=np.float64))
    return (np.concatenate(parts) if parts else np.zeros(0)), vox.sample_rate

out = open(TMP / f"{WHO}.jsonl", "w", encoding="utf-8")
def write(rec):
    out.write(json.dumps(rec, ensure_ascii=False) + "\n"); out.flush()

try:
    for name, voice, lang in mine:
        seeds, text = bases[(name, voice, lang)], TEXT[lang]
        t0 = time.time()
        try:
            base, sr = render(name, voice, lang, text)
            render_s = time.time() - t0
            if not base.size:
                raise RuntimeError("engine trả về audio rỗng")
        except Exception as exc:
            traceback.print_exc()
            for pack_id, seed in seeds:
                write(dict(id=seed["id"], pack=pack_id, engine=name, base_voice=voice,
                           lang=lang, error=f"{type(exc).__name__}: {exc}"[:300]))
            continue
        for pack_id, seed in seeds:
            try:
                wav = apply_dsp_seed(base, sr, seed.get("dsp", {}))
                path = WAVS / f"{seed['id']}.wav"
                sf.write(path, wav, sr)
                write(dict(id=seed["id"], pack=pack_id, engine=name, base_voice=voice,
                           lang=lang, seconds=round(len(wav) / sr, 3),
                           render_s=round(render_s, 3), path=str(path), error=None))
            except Exception as exc:
                traceback.print_exc()
                write(dict(id=seed["id"], pack=pack_id, engine=name, base_voice=voice,
                           lang=lang, error=f"{type(exc).__name__}: {exc}"[:300]))
finally:
    out.close()
''', encoding="utf-8")
```

Bước 5 gom kết quả, chạy QC + `gen_packs.py` + toàn bộ test, rồi push:

```python
# 5) Gom kết quả, QC, gói seed, test
records = []
for who in ("vizipvoice", "kokoro", "piper-vi"):
    f = TMP / f"{who}.jsonl"
    if f.exists():
        records += [json.loads(l) for l in f.read_text(encoding="utf-8").splitlines() if l.strip()]
errors = [r for r in records if r.get("error")]
print(f"{len(records)} seed, {len(errors)} lỗi")
assert not errors, errors[:3]

report = {
    "schema": "vinext-voice.kaggle-render/1",
    "generated": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
    "engines": sorted({r["engine"] for r in records}),
    "seeds": len(records),
    "errors": errors[:20],
    "per_engine": {},
    "gpus": [torch.cuda.get_device_name(i) for i in range(torch.cuda.device_count())],
}
import collections
for engine_id in report["engines"]:
    rows = [r for r in records if r["engine"] == engine_id]
    report["per_engine"][engine_id] = {
        "seeds": len(rows),
        "base_voices": len({r["base_voice"] for r in rows}),
        "median_seconds": round(sorted(r.get("seconds", 0) for r in rows)[len(rows) // 2], 3),
        "median_render_s": round(sorted(r.get("render_s", 0) for r in rows)[len(rows) // 2], 3),
    }

# 5a) QC trên chính các file đã render (không tin báo cáo, đo lại)
qc_code = f"""
import json, sys
from pathlib import Path
sys.path.insert(0, {str(REPO)!r})
from scripts.audio_qc import qc_wav
out = []
for path in sorted(Path({str(WAVS)!r}).glob("*.wav")):
    r = qc_wav(path)
    m = r.metrics
    out.append({{"file": path.name, "ok": r.ok,
                "seconds": round(m.get("duration_s", 0.0), 3),
                "peak": round(m.get("peak", 0.0), 4),
                "clip_run": m.get("clip_run", 0)}})
Path({str(TMP / "qc.json")!r}).write_text(json.dumps(out, ensure_ascii=False), encoding="utf-8")
print(len(out), "wav QC xong")
"""
run(PY, "-c", qc_code)
qc_rows = json.loads((TMP / "qc.json").read_text(encoding="utf-8"))
bad = [r for r in qc_rows if not r["ok"] or r["seconds"] < 0.4 or r["peak"] < 0.01]
assert not bad, f"QC thất bại: {bad[:3]}"
report["qc"] = {"files": len(qc_rows),
                "median_seconds": sorted(r["seconds"] for r in qc_rows)[len(qc_rows) // 2]}

# 5b) Test: phải >= 187 test xanh (license-guard + registry parity nằm trong đó)
tests = run(PY, "-m", "unittest", "discover", "-s", "tests", "-v",
            cwd=REPO, capture_output=True, text=True)
tail = (tests.stderr or "") + (tests.stdout or "")
ran = [l for l in tail.splitlines() if l.startswith("Ran ")]
print(tail[-3000:])
assert tests.returncode == 0, "Test đỏ — không push"
assert ran and int(ran[-1].split()[1]) >= 187, f"chỉ chạy {ran} test"

# 5c) gen_packs.py phải tất định: chạy lại, không được đổi một byte nào
run(PY, REPO / "scripts/gen_packs.py", cwd=REPO)
diff = subprocess.run(["git", "-C", str(REPO), "status", "--porcelain", "voices/packs"],
                      capture_output=True, text=True).stdout.strip()
assert not diff, f"gen_packs.py không tất định: {diff[:300]}"

(REPO / "docs/kaggle_render_report.json").write_text(
    json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

# 6) Rebase lên main mới nhất rồi push đúng một file báo cáo
run("git", "-C", REPO, "fetch", "origin", "main", env=GIT_ENV)
run("git", "-C", REPO, "rebase", "origin/main", env=GIT_ENV)
run("git", "-C", REPO, "add", "docs/kaggle_render_report.json")
run("git", "-C", REPO, "commit", "-m",
    f"docs: Kaggle render report ({report['seeds']} seeds, 3 engines)")
run("git", "-C", REPO, "push", "origin", "HEAD:main", env=GIT_ENV)
print("ĐÃ PUSH docs/kaggle_render_report.json")
```

## Khi có sự cố

| Triệu chứng | Nguyên nhân | Cách xử lý |
|---|---|---|
| `ModuleNotFoundError: spacy` / `kokoro` khi import | Cài vào Python 3.13 của Kaggle | Luôn dùng `PY` của venv; `spacy download` phải chạy với `UV_SYSTEM_PYTHON=0` |
| `sh: 1: espeak-ng: not found` (Piper hoặc Kokoro) | Bước 3 của Ô 1 bị bỏ qua | `apt-get install -y espeak-ng` rồi chạy lại |
| `download_models.py`: `sha256 not pinned` | Catalogue chưa có hash thật | Chạy `scripts/fetch_model_manifest.py` ở máy có mạng, commit manifest |
| `Thiếu trọng số` ở bước 4 | Ô 1 bước 7 chưa xong, hoặc `VINEXT_MODEL_DIR` khác | `echo $VINEXT_MODEL_DIR`; mặc định `~/.cache/vinext-voice/models` |
| Log của `vizipvoice` dừng ở seed đầu | Hết VRAM khi vocoder chạy song song Kokoro | Giảm `OMP_NUM_THREADS=1`, hoặc chạy `kokoro` sau khi `vizipvoice` xong |
| `nothing speakable` | Câu mẫu của ngôn ngữ đó chỉ có emoji | Sửa `TEXT` trong worker, chạy lại |
| Push bị `403` | Token thiếu *Contents: Read and write* hoặc đã hết hạn | Tạo token mới, cập nhật secret, chạy lại Ô 2 |
| `test đỏ` | Repo đang lỗi thật — **đừng push** | Xem log, sửa ở máy, push `main`, chạy lại từ Ô 1 |

## Vì sao không dùng engine cũ nữa

| | VieNeu v3 Turbo (bỏ) | VieNeu v3 Nano (bỏ) | ViZipVoice (11.0) | Piper-Vi (11.0) |
|---|---|---|---|---|
| Cách sinh | tự hồi quy từng token | tự hồi quy từng token | flow matching 8 bước cho cả câu | VITS một lượt |
| Thời gian mỗi câu (Snapdragon 730) | 16–22 s | ~8 s | mục tiêu 1–3 s | ~0,1 s |
| Tần số | 48 kHz | 24 kHz | 24 kHz | 16 kHz |
| Clone giọng | có (ref_audio) | không | **3–8 s**, 30 preset | không (1 giọng) |
| License | Apache-2.0 | Apache-2.0 | Apache-2.0 | MIT (điều khoản corpus VIVOS chưa xác minh) |
