# Kaggle 2 ô — render 1000 giọng trên T4 x2 rồi tự push GitHub

Copy lần lượt **Ô 1** và **Ô 2** vào một notebook Kaggle, chạy từ trên xuống.

## Chuẩn bị (một lần)

1. **Mã nguồn phải có trên `main`.** Ô 1 clone `main`; nếu `main` chỉ có `LICENSE`
   thì Ô 1 dừng ngay và báo rõ.
2. Notebook → *Settings*: **Accelerator = GPU T4 x2**, **Internet = On**.
3. Tạo fine-grained token trên GitHub (*Settings → Developer settings*): chỉ chọn
   repo `BachDaThan/vinext-voice`, quyền **Contents: Read and write**.
4. Notebook → *Add-ons → Secrets*: thêm secret tên `GITHUB_TOKEN`, bật *Attached*.
   Không dán token vào ô code.

## Điều cần biết trước khi chạy

| Engine | Seed | Giọng gốc | Chạy trên |
|---|---|---|---|
| Kokoro-82M (`pack_6`, `pack_14`) | 156 | 54 | GPU, chia đều `cuda:0` / `cuda:1` |
| VieNeu v3 Turbo | 582 | 25 | GPU, chia đều `cuda:0` / `cuda:1` |
| VieNeu v3 Nano | 262 | 11 | **CPU** — SDK `vieneu` 3.9.0 không có đường GPU cho Nano |

- Mỗi giọng gốc chỉ render **một lần**, sau đó `apply_dsp_seed` tạo ra từng seed
  (90 lần suy luận cho 1000 giọng). DSP chạy bằng numpy/scipy trên CPU, mỗi GPU có
  thêm 2 tiến trình lo phần này để card không phải chờ.
- Mỗi tiến trình bị khoá vào một card bằng `CUDA_VISIBLE_DEVICES`, nên trong
  tiến trình đó card luôn tên là `cuda`; log và báo cáo ghi tên thật `cuda:0/1`.
- 14 gói `voices/packs/*.json` là seed tất định, **đã có sẵn trong repo**. Ô 2 không
  tạo giọng mới; nó render, kiểm tra chất lượng cả 1000 seed và commit **một** file
  `docs/kaggle_render_report.json`. File `.wav` nằm ngoài repo.

## Ô 1 — Setup

```python
# ===== Ô 1: SETUP =====
import json, os, shutil, subprocess, sys
from pathlib import Path

WORK = Path("/kaggle/working")
REPO = WORK / "vinext-voice"

def run(*cmd, **kw):
    print("$", *cmd, flush=True)
    subprocess.run([str(c) for c in cmd], check=True, **kw)

# 1) Dọn sạch /kaggle/working (xoá mọi output cũ của notebook này)
os.chdir(WORK)
for p in WORK.iterdir():
    shutil.rmtree(p) if p.is_dir() and not p.is_symlink() else p.unlink()

# 2) Clone main và kiểm tra có đủ file mà Ô 2 dùng
run("git", "clone", "--branch", "main",
    "https://github.com/BachDaThan/vinext-voice.git", REPO)
index = REPO / "voices/registry.json"
packs = json.loads(index.read_text(encoding="utf-8"))["packs"] if index.is_file() else []
need = ["requirements.txt", "voices/registry.json", *(p["file"] for p in packs),
        *(f"scripts/{n}.py" for n in ("download_models", "gen_packs", "voice_fx", "audio_qc",
                                      "vi_text", "synth_vi", "synth_multi", "synth_anime"))]
missing = [f for f in need if not (REPO / f).is_file()]
if missing:
    raise SystemExit(f"Nhánh main chưa có mã nguồn, thiếu: {missing}")
print(f"{len(packs)} gói, {sum(p['count'] for p in packs)} seed")

# 3) Gói hệ thống + thư viện Python
run("apt-get", "update", "-qq")
run("apt-get", "install", "-y", "-qq", "espeak-ng")
PIP = [sys.executable, "-m", "pip", "install", "-q"]
run(*PIP, "-r", REPO / "requirements.txt", "pytest", "sea-g2p", "numpy", "scipy", "soxr")
# Kokoro tiếng Trung / tiếng Nhật. pyopenjtalk-plus có wheel dựng sẵn, còn
# pyopenjtalk mà misaki[ja] kéo về phải tự biên dịch.
run(*PIP, "misaki[zh]", "pyopenjtalk-plus", "fugashi", "jaconv", "mojimoji", "unidic-lite")
# Gói phụ này của spaCy hỏng với PyTorch mới (torch.jit.script đã bị bỏ) và kéo
# theo cả G2P tiếng Anh. Mô hình en_core_web_sm không cần nó.
run(sys.executable, "-m", "pip", "uninstall", "-y", "-q", "spacy-curated-transformers")
# G2P tiếng Anh; tải trước để 2 tiến trình ở Ô 2 không tranh nhau cài.
run(sys.executable, "-m", "spacy", "download", "en_core_web_sm")

# 4) Bắt buộc đủ 2 GPU. Chạy ở tiến trình con để notebook không giữ VRAM.
run(sys.executable, "-c", """
import torch
n = torch.cuda.device_count()
assert n >= 2, f"Chỉ thấy {n} GPU - chọn Accelerator = GPU T4 x2"
for i in range(2):
    x = torch.randn(2048, 2048, device=f"cuda:{i}")
    (x @ x).sum().item()
    print(f"cuda:{i} OK:", torch.cuda.get_device_name(i))
""")

# 5) Tải weights vào cache HuggingFace (~/.cache, ngoài repo).
#    Bỏ qua 'openvoice': chỉ scripts/voice_convert.py cần tới.
for engine in ("turbo", "nano", "kokoro"):
    run(sys.executable, "scripts/download_models.py", "--engine", engine, cwd=REPO)

print("\nÔ 1 XONG - chạy tiếp Ô 2.")
```

## Ô 2 — Render 1000 giọng trên 2 GPU, test, push

```python
# ===== Ô 2: RENDER 1000 SEED (2 GPU) + TEST + PUSH =====
import datetime, json, os, re, shutil, signal, subprocess, sys, time
from collections import Counter
from pathlib import Path
from kaggle_secrets import UserSecretsClient

WORK = Path("/kaggle/working")
REPO = WORK / "vinext-voice"
WAVS = WORK / "voice_samples"          # ngoài repo -> không thể lọt vào commit
TMP = Path("/tmp/vinext_forge")
REPORT = "docs/kaggle_render_report.json"
PUSH_URL = "https://x-access-token@github.com/BachDaThan/vinext-voice.git"

def git(*args, env=None):
    r = subprocess.run(["git", *args], cwd=REPO, env=env, text=True,
                       stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    if r.returncode:
        raise RuntimeError(f"git {args[0]} lỗi:\n{r.stdout}")
    return r.stdout.strip()

for d in (TMP, WAVS):
    shutil.rmtree(d, ignore_errors=True)
    d.mkdir(parents=True)

# 1) Token: git đọc qua GIT_ASKPASS, không nằm trong URL, log hay .git/config.
#    Thử quyền push ngay, tránh render xong mới biết token sai.
askpass = TMP / "askpass.sh"
askpass.write_text('#!/bin/sh\necho "$GITHUB_TOKEN"\n')
askpass.chmod(0o700)
push_env = {**os.environ, "GIT_ASKPASS": str(askpass), "GIT_TERMINAL_PROMPT": "0",
            "GITHUB_TOKEN": UserSecretsClient().get_secret("GITHUB_TOKEN").strip()}
git("push", "--dry-run", PUSH_URL, "HEAD:main", env=push_env)
print("Token hợp lệ, có quyền push.")

# 2) Worker: mỗi GPU một tiến trình
worker = TMP / "worker.py"
worker.write_text(r'''
import gc, json, multiprocessing, sys, traceback
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

REPO, WAVS, TMP, GPU = Path(sys.argv[1]), Path(sys.argv[2]), Path(sys.argv[3]), int(sys.argv[4])
sys.path.insert(0, str(REPO))
import numpy as np
from scripts.audio_qc import render_with_qc, save_wav
from scripts.voice_fx import SAFE_DSP_LIMITS, apply_dsp_seed

def colour(rec, seed, base, sr, chars):
    """Một seed: DSP + kiểm tra + ghi WAV. Chạy ở tiến trình con, chỉ dùng CPU."""
    try:
        for k, (lo, hi) in SAFE_DSP_LIMITS.items():
            if not lo <= float(seed["dsp"][k]) <= hi:
                raise ValueError(f"{k}={seed['dsp'][k]} ngoài [{lo}, {hi}]")
        y = apply_dsp_seed(base, sr, seed["dsp"])
        if not np.isfinite(y).all() or np.abs(y).max() > 0.999:
            raise RuntimeError("NaN hoặc đỉnh vượt 0.999")
        y, qc = render_with_qc(lambda: y, sr, expected_chars=chars)
        rec.update(sample_rate=sr, duration_s=round(len(y) / sr, 2),
                   peak=round(float(qc.metrics.get("peak", 0)), 3), qc_issues=qc.issues)
        bad = [s for s in qc.issues if s.startswith(("empty", "nan", "clipping"))]
        if bad:
            raise RuntimeError("; ".join(bad))
        save_wav(WAVS / rec["pack"] / f"{seed['id']}.wav", y, sr)
    except Exception as exc:
        traceback.print_exc()
        rec["error"] = f"{type(exc).__name__}: {exc}"[:300]
    return rec

# Tách tiến trình con TRƯỚC khi nạp torch: chúng không được dính tới CUDA.
pool = ProcessPoolExecutor(2, mp_context=multiprocessing.get_context("fork"))
list(pool.map(abs, [1, 2]))

import torch
from scripts.synth_multi import lang_to_code
from scripts.synth_vi import SILENCE_SECONDS
from scripts.vi_text import chunk_text, expand_pronunciation, prepare_text

assert torch.cuda.device_count() == 1, "worker phải bị khoá vào đúng 1 GPU"
KOKORO = "hexgrad/Kokoro-82M"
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

# Gom seed theo giọng gốc; chia xen kẽ nên mỗi GPU nhận khoảng nửa mỗi engine.
bases = {}
for entry in registry["packs"]:
    pack = json.loads((REPO / entry["file"]).read_text(encoding="utf-8"))
    for v in pack["voices"]:
        key = (v["engine"], v["base_voice"], v["lang"])
        bases.setdefault(key, []).append((pack["id"], v))
mine = [k for n, k in enumerate(sorted(bases)) if n % 2 == GPU]

current, engine, pipes = None, None, {}

def load(name):
    """Mỗi lúc chỉ giữ một engine; đổi engine thì giải phóng cái cũ."""
    global current, engine, pipes
    if name == current:
        return
    if hasattr(engine, "close"):
        engine.close()
    current, engine, pipes = None, None, {}
    gc.collect()
    torch.cuda.empty_cache()
    if name == "kokoro":
        from kokoro import KModel
        engine = KModel(repo_id=KOKORO).to("cuda").eval()
    else:
        from vieneu import Vieneu
        if name == "vieneu-turbo":
            engine = Vieneu(mode="v3turbo", device="cuda", backend="pytorch")
        else:
            engine = Vieneu(mode="v3nano", threads=2)   # Nano: chỉ có ONNX/CPU
    current = name

def render_base(name, voice, lang, text, sr):
    load(name)
    if name == "kokoro":
        from kokoro import KPipeline
        code = lang_to_code(lang)
        if code not in pipes:
            pipes[code] = KPipeline(lang_code=code, repo_id=KOKORO, model=engine)
        parts = [np.asarray(r.audio, dtype=np.float64)
                 for r in pipes[code](text, voice=voice, speed=1.0) if r.audio is not None]
    else:
        clean, speakable = prepare_text(text)
        assert speakable, text
        parts = []
        for chunk in chunk_text(expand_pronunciation(clean)):
            if parts:
                parts.append(np.zeros(int(SILENCE_SECONDS * sr)))
            parts.append(np.asarray(engine.infer(text=chunk, voice=voice), dtype=np.float64))
    audio = np.concatenate(parts) if parts else np.zeros(0)
    if not audio.size:
        raise RuntimeError("engine không trả về audio")
    return audio

with pool, open(TMP / f"gpu{GPU}.jsonl", "w", encoding="utf-8") as out:
    def write(rec):
        out.write(json.dumps(rec, ensure_ascii=False) + "\n")
        out.flush()

    waiting = []
    for name, voice, lang in mine:
        sr = int(registry["engines"][name]["sample_rate"])
        device = "cpu" if name == "vieneu-nano" else f"cuda:{GPU}"
        text, seeds = TEXT[lang], bases[(name, voice, lang)]
        recs = [dict(id=seed["id"], pack=pack_id, engine=name, base_voice=voice,
                     lang=lang, device=device, error=None) for pack_id, seed in seeds]
        try:
            base = render_base(name, voice, lang, text, sr)      # mỗi giọng gốc 1 lần
        except Exception as exc:
            traceback.print_exc()
            for rec in recs:
                write({**rec, "error": f"{type(exc).__name__}: {exc}"[:300]})
            continue
        # Chữ Hán/kana: một ký tự đọc lâu hơn hẳn, bỏ phép đo giây/ký tự.
        chars = None if lang in ("ja", "zh") else len(text)
        waiting += [pool.submit(colour, rec, seed, base, sr, chars)
                    for rec, (_, seed) in zip(recs, seeds)]
        print(f"[{device}] {name}:{voice} đọc xong, {len(seeds)} seed", flush=True)
        for f in [f for f in waiting if f.done()]:
            write(f.result())
            waiting.remove(f)
    for f in waiting:
        write(f.result())
''', encoding="utf-8")

t0 = time.time()
procs = []
for gpu in (0, 1):
    log = open(TMP / f"gpu{gpu}.log", "w")
    env = {**os.environ, "CUDA_VISIBLE_DEVICES": str(gpu), "PYTHONUNBUFFERED": "1",
           "OMP_NUM_THREADS": "2"}
    procs.append(subprocess.Popen(
        [sys.executable, str(worker), str(REPO), str(WAVS), str(TMP), str(gpu)],
        stdout=log, stderr=subprocess.STDOUT, env=env, start_new_session=True))

def done(gpu):
    f = TMP / f"gpu{gpu}.jsonl"
    return len(f.read_text(encoding="utf-8").splitlines()) if f.exists() else 0

try:
    while any(p.poll() is None for p in procs):
        time.sleep(15)
        print(f"{time.time() - t0:5.0f}s  cuda:0 = {done(0)} seed | cuda:1 = {done(1)} seed",
              flush=True)
finally:                                    # bấm Stop thì không để tiến trình mồ côi
    for p in procs:
        if p.poll() is None:
            os.killpg(p.pid, signal.SIGKILL)   # cả tiến trình DSP con
for gpu, p in enumerate(procs):
    if p.returncode:
        print((TMP / f"gpu{gpu}.log").read_text()[-6000:])
        raise RuntimeError(f"Worker cuda:{gpu} chết (mã {p.returncode}), xem log ở trên")

# 3) Gộp kết quả, bắt buộc đủ mọi seed và không lỗi cứng
seeds = [json.loads(line) for gpu in (0, 1)
         for line in (TMP / f"gpu{gpu}.jsonl").read_text(encoding="utf-8").splitlines()]
seeds.sort(key=lambda r: (r["pack"], r["id"]))
packs = json.loads((REPO / "voices/registry.json").read_text(encoding="utf-8"))["packs"]
expected = {v["id"] for p in packs for v in
            json.loads((REPO / p["file"]).read_text(encoding="utf-8"))["voices"]}
N = len(expected)
assert N >= 1000 and {r["id"] for r in seeds} == expected and len(seeds) == N, (N, len(seeds))
failed = [r for r in seeds if r["error"]]
warned = [r for r in seeds if not r["error"] and r["qc_issues"]]
print(f"Render: {N - len(failed)}/{N} | hard_failures = {len(failed)} | "
      f"cảnh báo QC = {len(warned)} | {dict(Counter(r['device'] for r in seeds))}")
for r in (failed + warned)[:20]:
    print("  -", r["id"], r["error"] or r["qc_issues"])
if failed:
    raise RuntimeError(f"Có seed lỗi, KHÔNG push. Log đầy đủ: {TMP}/gpu0.log, {TMP}/gpu1.log")

# 4) Pack phải tái lập y hệt, và toàn bộ test Python phải pass
subprocess.run([sys.executable, "scripts/gen_packs.py"], cwd=REPO, check=True)
assert not git("status", "--porcelain", "--", "voices"), "gen_packs.py làm đổi voices/, dừng lại"
t = subprocess.run([sys.executable, "-m", "unittest", "discover", "-s", "tests", "-p", "test_*.py"],
                   cwd=REPO, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
m = re.search(r"Ran (\d+) tests", t.stdout)
ran = int(m.group(1)) if m else 0
print(t.stdout[-300:])
if t.returncode or ran < 131:
    print(t.stdout[-6000:])
    raise RuntimeError(f"Test không đạt (chạy {ran}), KHÔNG push")

# 5) Ghi báo cáo, commit đúng 1 file, push thường (không force)
head = dict(schema="vinext-voice.kaggle-report/1",
            generated_at=datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds"),
            source_commit=git("rev-parse", "HEAD"), total=len(seeds), hard_failures=0,
            qc_warnings=len(warned), tests_ran=ran,
            by_device=dict(Counter(r["device"] for r in seeds)))
rows = ",\n".join("  " + json.dumps(r, ensure_ascii=False) for r in seeds)
(REPO / REPORT).write_text(
    json.dumps(head, ensure_ascii=False, indent=1)[:-2] + ',\n "seeds": [\n' + rows + "\n ]\n}\n",
    encoding="utf-8")
json.loads((REPO / REPORT).read_text(encoding="utf-8"))

git("config", "user.name", "BachDaThan")
git("config", "user.email", "BachDaThan@users.noreply.github.com")
git("reset", "-q")
git("add", "--", REPORT)
staged = git("diff", "--cached", "--name-only").splitlines()
assert staged == [REPORT], f"Có file lạ trong commit: {staged}"
git("commit", "-m", f"Kaggle T4 x2: render {N}/{N} voice seeds, hard_failures=0")
git("fetch", "origin", "main")
git("rebase", "origin/main")
git("push", PUSH_URL, "HEAD:main", env=push_env)
askpass.unlink()
sha = git("rev-parse", "HEAD")

shutil.make_archive(str(WAVS), "zip", WAVS)
print(f"\nĐã push: https://github.com/BachDaThan/vinext-voice/commit/{sha}")
print("Actions : https://github.com/BachDaThan/vinext-voice/actions/workflows/android.yml")
print(f"Nghe thử: tải {WAVS}.zip ở tab Output của Kaggle")
```

## Lấy APK sau khi push

1. Mở tab **Actions** → workflow **android** → lần chạy của commit vừa push.
2. Khi 5 job xanh (`python-parity`, `android-unit-tests` và 3 job `model`: turbo,
   nano, kokoro), kéo xuống mục **Artifacts**, tải **`app-plain-debug`** (giữ 14
   ngày, cần đăng nhập GitHub).
3. Giải nén được `app-plain-debug.apk`. Trên máy build, file này nằm ở
   `android/app/build/outputs/apk/plain/debug/app-plain-debug.apk`.

> Cả 1000 giọng đều đọc được trên điện thoại sau khi bấm **Tải về** trong app:
> 156 giọng cần Kokoro, 844 giọng Việt cần VieNeu Turbo hoặc VieNeu Nano (thiếu
> một trong hai thì bản kia đọc thay). Điện thoại tự tạo giọng, không dùng file từ Kaggle; `voice_samples.zip` của Ô 2 chỉ để nghe
> thử. Kaggle chạy Turbo bản đầy đủ trên GPU, điện thoại chạy bản nén int8, nên
> hai bên không giống nhau từng mẫu âm thanh.

## Lỗi thường gặp

| Thông báo | Cách xử lý |
|---|---|
| `Nhánh main chưa có mã nguồn` | Đưa mã nguồn lên `main` rồi chạy lại Ô 1 |
| `Chỉ thấy 1 GPU` / `0 GPU` | Chọn *Accelerator = GPU T4 x2*, khởi động lại phiên |
| `git push lỗi … 403` | Token thiếu *Contents: Read and write* hoặc chọn sai repo |
| `No user secrets exist for … GITHUB_TOKEN` | Thêm secret và bật *Attached* cho notebook này |
| `git push lỗi … protected branch` | `main` đang bật bảo vệ; cho phép tài khoản của token push |
| `CUDA out of memory` | *Run → Restart session*, chạy lại Ô 2 (weights vẫn trong cache nếu phiên chưa tắt) |
