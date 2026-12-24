import os, re, subprocess, sys
from pathlib import Path
src = Path.cwd(); tmp = Path(os.environ["RUNNER_TEMP"]); work = tmp / "kaggle"; work.mkdir()
bare = tmp / "bare.git"
branch = subprocess.check_output(["git","branch","--show-current"],text=True).strip()
subprocess.run(["git","clone","-q","--bare",str(src),str(bare)],check=True)
subprocess.run(["git","-C",str(bare),"branch","-f","main",branch],check=True)
stub = tmp / "stub"; stub.mkdir()
(stub/"kaggle_secrets.py").write_text("class UserSecretsClient:\n    def get_secret(self, n):\n        assert n == 'GITHUB_TOKEN'\n        return 'x\\n'\n")
cells = re.findall(r"```python\n(.*?)```", (src/"docs/kaggle_2_cells.md").read_text(), re.S)
assert len(cells) == 2
def sub(s, a, b, n=1):
    assert s.count(a) == n, (a, s.count(a)); return s.replace(a, b)
one, two = (c.replace("/kaggle/working", str(work)) for c in cells)
one = sub(one, "https://github.com/BachDaThan/vinext-voice.git", str(bare))
one = sub(one, 'run("apt-get"', 'run("sudo", "apt-get"', 2)
one, n = re.subn(r'run\(sys\.executable, "-c", """.*?"""\)', 'print("GPU check skipped")', one, flags=re.S); assert n == 1
two = sub(two, "https://x-access-token@github.com/BachDaThan/vinext-voice.git", str(bare))
two = sub(two, 'assert torch.cuda.device_count() == 1, "worker phải bị khoá vào đúng 1 GPU"', "torch.set_num_threads(2)")
two = sub(two, '.to("cuda")', '.to("cpu")'); two = sub(two, 'device="cuda"', 'device="cpu"')
for i, c in enumerate((one, two), 1):
    f = tmp / f"cell{i}.py"; f.write_text(c)
    subprocess.run([sys.executable, "-u", str(f)], check=True, env={**os.environ, "PYTHONPATH": str(stub)}, cwd=tmp)
print(subprocess.check_output(["git","-C",str(bare),"show","--stat","main"],text=True))
