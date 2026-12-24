pip install -q --no-deps vieneu==3.9.0
pip install -q sea-g2p==0.13.0 numpy onnxruntime==1.20.0 huggingface_hub tokenizers==0.22.1 soundfile soxr
python .github/probe/probe.py 2> err.txt || { echo "::error title=probe::$(tail -c 3000 err.txt | sed -z 's/%/%25/g; s/\n/%0A/g')"; }

cat > emit.py <<'X'
import sys, json, zlib, base64
k = int(sys.argv[1])
b = base64.b64encode(zlib.compress(open("notes.jsonl","rb").read(), 9)).decode()
parts = [b[i:i+4000] for i in range(0, len(b), 4000)]
for i in range(k*9, min(len(parts), k*9+9)): print(f"::notice title=p{i:03d}::{parts[i]}")
X
