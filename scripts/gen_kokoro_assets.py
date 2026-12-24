#!/usr/bin/env python3
"""Generate the pronunciation data the Android app needs for Kokoro.

    pip install --no-deps misaki==0.9.4
    pip install jieba==0.42.1 pypinyin==0.56.0 numpy
    pip install --no-deps sudachidict_small==20250129
    python scripts/gen_kokoro_assets.py [en|zh|ja ...]

Everything written to assets/g2p is gzipped "key<TAB>value" text, sorted by the
bytes of the key (SortedLines.kt). Sources, all listed in LICENSES.md:

 - en_us / en_gb: misaki's gold and silver dictionaries (Apache-2.0);
   *_letters: contexts learned from them by letter_to_sound.py.
 - zh: words and counts of jieba (MIT), readings of pypinyin (MIT), IPA of
   misaki (Apache-2.0).
 - ja: SudachiDict small (Apache-2.0), word joins of misaki (Apache-2.0);
   ja_costs.bin is the connection matrix. See japanese_words.py.
"""
from __future__ import annotations

import gzip
import importlib.util
import json
import re
import sys
from pathlib import Path
from typing import Dict

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO))

from scripts import japanese_words, letter_to_sound  # noqa: E402

G2P = REPO / "android/app/src/main/assets/g2p"


def package(name: str) -> Path:
    return Path(importlib.util.find_spec(name).origin).parent


def write_lines(name: str, table: Dict[str, str]) -> None:
    lines = sorted((k + "\t" + v + "\n").encode("utf-8") for k, v in table.items())
    path = G2P / name
    path.write_bytes(gzip.compress(b"".join(lines), 9, mtime=0))
    print(f"wrote {path.relative_to(REPO)}: {len(table)} entries, {path.stat().st_size} bytes")


# ----------------------------------------------------------------- English


def english(accent: str) -> None:
    data = package("misaki") / "data"
    gold = json.loads((data / f"{accent}_gold.json").read_text("utf-8"))
    silver = json.loads((data / f"{accent}_silver.json").read_text("utf-8"))

    table: Dict[str, str] = {}
    for source in (gold, silver):
        for word, sound in source.items():
            # Capitalized and lowercase forms stand in for each other.
            if word in table or word.lower() in table or word.capitalize() in table:
                if source is silver or word in table:
                    continue
            if isinstance(sound, dict):
                default = sound["DEFAULT"]
                forms = [f"{t}={p}" for t, p in sound.items() if t != "DEFAULT" and p and p != default]
                sound = "|".join([default or ""] + forms)
            table[word] = sound
    write_lines(f"en_{accent}.dict", table)

    words = {
        w.lower(): p for w, p in table.items()
        if re.fullmatch("[A-Za-z][a-z]+", w) and "|" not in p
    }
    write_lines(f"en_{accent}_letters.dict", letter_to_sound.train(words, min_count=2))


# ----------------------------------------------------------------- Chinese


def chinese() -> None:
    """word -> "frequency pinyin...", character -> "frequency pinyin",
    syllable without tone -> IPA with "0" where the tone goes."""
    from misaki.zh import ZHG2P
    from pypinyin import Style, lazy_pinyin

    def pinyin(text: str) -> list:
        return lazy_pinyin(text, style=Style.TONE3, neutral_tone_with_five=True)

    table: Dict[str, str] = {}
    syllables = set()
    han = re.compile("[\u4e00-\u9fff]+")
    for c in map(chr, range(0x4E00, 0xA000)):
        reading = pinyin(c)[0]
        if re.fullmatch("[a-zêü]+[1-5]", reading):
            table[c] = f"0 {reading}"
            syllables.add(reading[:-1])
    plain = {c: v.split()[1] for c, v in table.items()}
    for line in (package("jieba") / "dict.txt").read_text("utf-8").splitlines():
        word, count, _ = line.split(" ")
        if not han.fullmatch(word) or len(word) > 8 or any(c not in plain for c in word):
            continue
        if len(word) == 1:
            table[word] = f"{count} {plain[word]}"
            continue
        readings = pinyin(word)
        syllables.update(r[:-1] for r in readings)
        special = readings != [plain[c] for c in word]
        # Rare words that read like their characters only cost space.
        if special or int(count) >= 5:
            table[word] = f"{count} {' '.join(readings)}" if special else count
    for s in syllables:
        try:
            ipa = ZHG2P.py2ipa(s + "1")
        except (ValueError, AssertionError):
            continue
        table[s] = ipa.replace("→", "0").replace(chr(815), "")
    write_lines("zh.dict", table)


# ---------------------------------------------------------------- Japanese


def japanese() -> None:
    joined = (package("misaki") / "data/ja_words.txt").read_text("utf-8").split()
    table, costs = japanese_words.table(package("sudachidict_small") / "resources/system.dic", joined)
    write_lines("ja.dict", table)
    (G2P / "ja_costs.bin").write_bytes(costs.tobytes())


LANGUAGES = {
    "en": lambda: [english(a) for a in ("us", "gb")],
    "zh": chinese,
    "ja": japanese,
}


if __name__ == "__main__":
    for language in sys.argv[1:] or LANGUAGES:
        LANGUAGES[language]()
