pip install -q --no-deps vieneu==3.9.0
pip install -q sea-g2p==0.13.0 numpy onnxruntime==1.20.0 huggingface_hub tokenizers soundfile soxr
python .github/probe/probe.py 2> err.txt || { echo "::error title=probe::$(tail -c 3000 err.txt | sed -z 's/%/%25/g; s/\n/%0A/g')"; exit 1; }
