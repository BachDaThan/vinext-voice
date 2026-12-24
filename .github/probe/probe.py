import json, os, platform, time, urllib.request, zlib, base64
import numpy as np
from pathlib import Path
from huggingface_hub import hf_hub_download
ARM = platform.machine() == "aarch64"
lines = []
def note(title, text):
    enc = text
    with open("notes.jsonl", "a") as fh: fh.write(json.dumps([title, text]) + "\n")
    return
    text = text.replace("%", "%25").replace("\r", "").replace("\n", "%0A")
    print(f"::notice title={title}::{text}", flush=True)
def log(*a): lines.append(" ".join(map(str, a)))
def api(p): return json.load(urllib.request.urlopen("https://huggingface.co/api/models/" + p))
T, C, K, KZ = ("pnnbao-ump/VieNeu-TTS-v3-Turbo", "OpenMOSS-Team/MOSS-Audio-Tokenizer-Nano-ONNX",
           "onnx-community/Kokoro-82M-v1.0-ONNX", "hexgrad/Kokoro-82M")
if not ARM:
    for r in (T, C, K, KZ):
        i = api(r); log("##", r, i["sha"], (i.get("cardData") or {}).get("license"), i.get("gated"))
        for f in api(r + "/tree/main?recursive=1"):
            if f["type"] == "file": log(f["size"], f["path"], "lfs" if "lfs" in f else "")
    note("trees", "\n".join(lines)); lines.clear()
import onnxruntime as ort
so = ort.SessionOptions(); so.intra_op_num_threads = 4; so.inter_op_num_threads = 1
def io(s): return " | ".join(f"{x.name}:{x.type}{x.shape}" for x in s.get_inputs()) + "  =>  " + " | ".join(f"{x.name}:{x.type}{x.shape}" for x in s.get_outputs())
from vieneu._v3_turbo_engine.onnx_runtime_lite import _GRAPH_FILES, _CODEC_FILES, OnnxV3LiteEngine
cd = Path([hf_hub_download(C, f) for f in _CODEC_FILES if "encode" not in f][0]).parent
from vieneu_utils.phonemize_text import phonemize_text_with_emotions as ph
import vieneu
V = json.loads((Path(vieneu.__file__).parent / "assets/voices_v3_turbo.json").read_text())["presets"]
for sub in ("onnx_int8", "onnx_update"):
    vd = Path([hf_hub_download(T, f, subfolder=sub) for f in _GRAPH_FILES][0]).parent
    e = OnnxV3LiteEngine(onnx_dir=str(vd), codec_dir=str(cd), threads=4)
    if sub == "onnx_int8" and not ARM:
        note("config", (vd / "config.json").read_text())
        b = base64.b64encode(zlib.compress((vd / "tokenizer.json").read_bytes(), 9)).decode()
        for i in range(0, len(b), 60000): note(f"tok{i//60000}", b[i:i+60000])
        for n, s in (("pre", e.sess_pre), ("dec", e.sess_dec), ("ac", e.sess_ac), ("codec_full", e.sess_codec_dec), ("codec_step", e.sess_codec_step)): log(n, io(s))
        z = np.load(vd / "vieneu_v3_heads.npz"); log({k: (z[k].dtype.str, z[k].shape) for k in z.files})
        note("io", "\n".join(lines)); lines.clear()
        m = json.dumps(json.loads((cd / "codec_browser_onnx_meta.json").read_text()))
        note("meta", base64.b64encode(zlib.compress(m.encode(), 9)).decode())
    v = V["Hải Đăng"]
    for text in ("Xin chào các bạn, hôm nay trời đẹp quá.", "Hắn nhìn về phía chân trời xa xăm, nơi những đám mây đen đang cuồn cuộn kéo đến, trong lòng dâng lên một cảm giác bất an khó tả."):
        for temp in (0.8, 0.0):
            np.random.seed(1); t = time.time()
            w = e.infer(phonemes=ph(text), speaker_emb=v["speaker_emb"], ref_codes=v["codes"], temperature=temp)
            log(platform.machine(), sub, "temp", temp, f"audio {len(w)/48000:.2f}s took {time.time()-t:.2f}s rms {np.sqrt((w**2).mean()):.4f}")
    del e
voice = np.fromfile(hf_hub_download(K, "voices/af_heart.bin"), "<f4").reshape(-1, 1, 256)
log("voice", voice.shape)
ids = [0] + [50, 157, 43, 135, 16, 53, 135, 46, 16, 43, 102, 16, 56, 156, 57, 135, 6, 16, 102, 62, 61, 16, 70, 56, 16, 138, 56, 156, 72, 56, 61, 85, 123, 83, 44, 83, 54, 16, 53, 65, 156, 86, 61, 62, 131, 83, 56, 4] * 2 + [0]
ref = None
for f in ("model", "model_fp16", "model_quantized", "model_q8f16", "model_uint8f16", "model_uint8"):
    try:
        s = ort.InferenceSession(hf_hub_download(K, f"onnx/{f}.onnx"), so)
        if f == "model": log("kokoro", io(s))
        feed = {"input_ids": np.array([ids], np.int64), "style": voice[len(ids) - 2], "speed": np.array([1.0], np.float32)}
        s.run(None, feed); t = time.time(); w = s.run(None, feed)[0].ravel(); dt = time.time() - t
        n = min(len(w), len(ref)) if ref is not None else 0
        if ref is None: ref = w
        def spec(x): 
            fr = np.lib.stride_tricks.sliding_window_view(x[:len(x)//1], 1024)[::256] * np.hanning(1024)
            return np.log(np.abs(np.fft.rfft(fr)) + 1e-3)
        a, b = spec(ref), spec(w); m = min(len(a), len(b))
        log(platform.machine(), f, f"audio {len(w)/24000:.2f}s took {dt:.2f}s logspec-diff {np.abs(a[:m]-b[:m]).mean():.3f}")
    except Exception as ex: log(f, "FAILED", str(ex)[:300])
note("speed", "\n".join(lines))
