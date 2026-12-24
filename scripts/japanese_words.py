"""Japanese word list with pronunciation, reduced for a phone.

Source: the small Sudachi dictionary (Works Applications, Apache-2.0). Its
word costs are kept. Its 5981 x 5981 connection matrix (71 MB) is reduced to
256 x 256 by grouping context ids that behave alike.
"""
from __future__ import annotations

import re
import struct
from collections import defaultdict
from pathlib import Path
from typing import Dict, List, NamedTuple, Tuple

import numpy as np

CLASSES = 256
MAX_COST = 12_500
STEP = 50


class Entry(NamedTuple):
    surface: str
    left: int
    right: int
    cost: int
    reading: str
    pos: Tuple[str, ...]


def read(path: Path) -> Tuple[List[Entry], np.ndarray]:
    """A system dictionary in the format of SudachiPy < 0.7."""
    data = path.read_bytes()
    at = 272

    def take(fmt: str):
        nonlocal at
        values = struct.unpack_from("<" + fmt, data, at)
        at += struct.calcsize("<" + fmt)
        return values

    def text(o: int) -> Tuple[str, int]:
        length = data[o]
        o += 1
        if length >= 128:
            length = (length & 127) << 8 | data[o]
            o += 1
        return data[o:o + 2 * length].decode("utf-16-le", "surrogatepass"), o + 2 * length

    kinds = []
    for _ in range(take("H")[0]):
        parts = []
        for _ in range(6):
            part, at = text(at)
            parts.append(part)
        kinds.append(tuple(parts))
    left, right = take("HH")
    matrix = np.frombuffer(data, "<i2", left * right, at).reshape(right, left).T
    at += 2 * left * right
    for unit in (4, 1):  # the trie and the word ids behind it
        size = take("I")[0]
        at += unit * size
    count = take("I")[0]
    params = np.frombuffer(data, "<i2", 3 * count, at).reshape(count, 3)
    at += 6 * count

    entries = []
    for i, start in enumerate(struct.unpack_from(f"<{count}I", data, at)):
        surface, o = text(start)
        kind = kinds[struct.unpack_from("<H", data, o + 1)[0]]
        _, o = text(o + 3)
        reading, _ = text(o + 4)
        l, r, cost = map(int, params[i])
        if l >= 0:  # the others only exist as parts of longer words
            entries.append(Entry(surface, l, r, cost, reading or surface, kind))
    return entries, matrix


# ------------------------------------------------------------ pronunciation

A_ROW, I_ROW, U_ROW = "アカサタナハマヤラワガザダバパャ", "イキシチニヒミリギジヂビピ", "ウクスツヌフムユルグズヅブプュ"
E_ROW, O_ROW = "エケセテネヘメレゲゼデベペ", "オコソトノホモヨロゴゾドボポョ"
SMALL = {c: small for small, row in zip("ァィゥェォ", (A_ROW, I_ROW, U_ROW, E_ROW, O_ROW)) for c in row}
# A kanji inside the word that starts with イ or エ: no long vowel across it.
NEW_SYLLABLE = re.compile(".[員院因印引隠育域色息入犬池石糸意位委医異移以易依衣板祝出江絵餌折]")
TOPIC = {"では", "には", "とは", "ては", "または", "もしくは", "あるいは", "それでは", "こんにちは", "こんばんは"}
SAY = {"言", "云", "謂", "い"}


def spoken(e: Entry) -> str:
    """The reading as it is spoken: particles and long vowels."""
    s, r, verb = e.surface, e.reading, e.pos[0] == "動詞"
    if e.pos[0] == "助詞" or s in TOPIC:
        r = {"ハ": "ワ", "ヘ": "エ"}.get(r, r)
        if len(r) > 1 and r[-1] == "ハ" and s[-1] == "は":
            r = r[:-1] + "ワ"
    if verb and s[0] in SAY and r in ("イウ", "ユウ"):
        return "ユー"
    r = r.replace("ヲ", "オ").replace("ヅ", "ズ").replace("ヂ", "ジ")
    ending = verb and s.endswith("う") and "意志" not in e.pos[5]
    keep = bool(NEW_SYLLABLE.search(s))
    loanword = re.fullmatch("[ァ-ヺー]+", s)
    out = r[:1]
    for i in range(1, len(r)):
        before, c = r[i - 1], r[i]
        long = (
            (c == "ウ" and before in O_ROW + U_ROW and not (ending and i == len(r) - 1))
            or (c == "オ" and before in O_ROW)
            or (c == "イ" and before in E_ROW + I_ROW and not keep and not loanword)
            or (c == "エ" and before in E_ROW and not keep)
            or SMALL.get(before) == c
        )
        out += "ー" if long else c
    return out


# ------------------------------------------------------------- the matrix


def reduce(entries: List[Entry], matrix: np.ndarray) -> Tuple[Dict[int, int], np.ndarray]:
    """context id -> class (0 = start and end of the text), class costs."""
    ids = sorted({i for e in entries for i in (e.left, e.right)} | {0})
    index = {c: n for n, c in enumerate(ids)}
    full = matrix[np.ix_(ids, ids)].astype(np.float32)
    weight = np.full(len(ids), 1e-3)
    for e in entries:
        weight[index[e.left]] += np.exp(-e.cost / 800)
    weight[index[0]] += 1
    weight = np.sqrt(np.maximum(weight / weight.max(), 1e-6))

    # Weighted k-means on random projections of the rows and the columns.
    rng = np.random.default_rng(0)
    scale = np.sqrt(weight / weight.sum()).astype(np.float32)

    def project(m: np.ndarray) -> np.ndarray:
        return (m * scale) @ rng.standard_normal((len(ids), 384)).astype(np.float32) / 20

    points = np.hstack([project(full), project(full.T)])
    chosen = [int(weight.argmax())]
    distance = ((points - points[chosen[0]]) ** 2).sum(1)
    while len(chosen) < CLASSES:
        chosen.append(int((distance * weight).argmax()))
        distance = np.minimum(distance, ((points - points[chosen[-1]]) ** 2).sum(1))
    centers = points[chosen].copy()
    for _ in range(30):
        nearest = ((points ** 2).sum(1)[:, None] - 2 * points @ centers.T + (centers ** 2).sum(1)).argmin(1)
        for k in range(CLASSES):
            if (nearest == k).any():
                centers[k] = np.average(points[nearest == k], axis=0, weights=weight[nearest == k])

    edge = nearest[index[0]]
    swap = {edge: 0, 0: edge}
    nearest = np.array([swap.get(k, k) for k in nearest])
    mix = np.zeros((CLASSES, len(ids)), np.float32)
    mix[nearest, np.arange(len(ids))] = weight
    mix /= np.maximum(mix.sum(1, keepdims=True), 1e-9)
    costs = (mix @ (full @ mix.T)).round().clip(-32768, 32767).astype("<i2")
    return {c: int(nearest[index[c]]) for c in ids}, costs


# ---------------------------------------------------------------- the table

RARE_FORMS = {
    "終止形-撥音便", "連体形-撥音便", "仮定形-融合", "連用形-融合",
    "終止形-促音便", "連用形-省略", "終止形-融合",
}


# Readings that would win too often.
WRONG = {("一度", "ヒトタビ"), ("犬", "ケン")}


def is_rare(e: Entry) -> bool:
    return (e.surface, e.reading) in WRONG or e.cost > MAX_COST or e.pos[0] == "動詞" and (
        e.pos[4].startswith("文語") or e.pos[5] in RARE_FORMS
        or e.pos[5] == "意志推量形" and not e.surface.endswith("う")
    )


def katakana(s: str) -> str:
    return "".join(chr(ord(c) + 96) if "ぁ" <= c <= "ゖ" else c for c in s)


def table(path: Path, joined: List[str]) -> Tuple[Dict[str, str], np.ndarray]:
    """word -> "left,right,cost[,pronunciation] ...". A leading "*" marks the
    words of `joined`, which are written without spaces inside."""
    entries, matrix = read(path)
    classes, costs = reduce(entries, matrix)
    japanese = re.compile("[ぁ-ゖァ-ヺー々〆一-鿿㐀-䶿]+")
    words: Dict[str, Dict[Tuple[int, int, str], int]] = defaultdict(dict)
    for e in entries:
        if is_rare(e) or not japanese.fullmatch(e.surface):
            continue
        key = (classes[e.left], classes[e.right], spoken(e))
        cost = round(e.cost / STEP)
        words[e.surface][key] = min(cost, words[e.surface].get(key, cost))
    out = {}
    for surface, options in words.items():
        out[surface] = " ".join(
            f"{l},{r},{cost}" + ("" if sound == katakana(surface) else "," + sound)
            for (l, r, sound), cost in sorted(options.items(), key=lambda o: o[1])
        )
    for word in joined:
        if len(word) > 1 and japanese.fullmatch(word):
            out[word] = "*" + out.get(word, "")
    noun = next(e for e in entries if e.pos[:3] == ("名詞", "普通名詞", "一般"))
    out["?"] = str(classes[noun.left])
    return out, costs
