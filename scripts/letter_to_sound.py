"""Learn how to pronounce unknown words from a pronunciation dictionary.

Every letter is aligned with the 0-2 sounds it stands for; the sound is then
predicted from the letters around it. The result is a table of contexts, each a
string that starts with the letter itself and alternates outwards (right, left,
right, left, ...; "#" is the edge of the word). LetterToSound.kt uses the
longest context it finds. A context is only stored when it changes the answer.
"""
from __future__ import annotations

import math
import re
from collections import Counter, defaultdict
from typing import Dict, List, Tuple

REACH = 9  # characters of context, the letter included
TOKEN = re.compile(r"[ˈˌ]?[^ˈˌː]ː?")


def align(words: Dict[str, str], rounds: int = 6) -> List[Tuple[str, List[str]]]:
    pairs = [(w, TOKEN.findall(p)) for w, p in words.items()]
    cost: Dict[Tuple[str, str], float] = {}

    def viterbi(word: str, sounds: List[str]):
        n, m = len(word), len(sounds)
        bare = [s.lstrip("ˈˌ") for s in sounds]
        best = [[math.inf] * (m + 1) for _ in range(n + 1)]
        back = [[0] * (m + 1) for _ in range(n + 1)]
        best[0][0] = 0.0
        for i in range(n):
            for j in range(m + 1):
                here = best[i][j]
                if here == math.inf:
                    continue
                for k in range(0, min(2, m - j) + 1):
                    c = here + cost.get(
                        (word[i], "".join(bare[j:j + k])), 12.0 if cost else (3.0, 1.0, 5.0)[k],
                    )
                    if c < best[i + 1][j + k]:
                        best[i + 1][j + k] = c
                        back[i + 1][j + k] = k
        if best[n][m] == math.inf:
            return None
        out, j = [], m
        for i in range(n, 0, -1):
            k = back[i][j]
            out.append("".join(sounds[j - k:j]))
            j -= k
        return out[::-1]

    aligned = []
    for _ in range(rounds):
        counts: Counter = Counter()
        aligned = []
        for word, sounds in pairs:
            a = viterbi(word, sounds)
            if a is None:
                continue
            aligned.append((word, a))
            for letter, s in zip(word, a):
                counts[letter, re.sub("[ˈˌ]", "", s)] += 1
        totals: Counter = Counter()
        for (letter, _), c in counts.items():
            totals[letter] += c
        cost = {k: -math.log(c / totals[k[0]]) for k, c in counts.items()}
    return aligned


def context(word: str, i: int) -> str:
    out = [word[i]]
    for d in range(1, REACH):
        out.append(word[i + d] if i + d < len(word) else "#")
        out.append(word[i - d] if i - d >= 0 else "#")
    return "".join(out[:REACH])


def train(words: Dict[str, str], min_count: int = 3) -> Dict[str, str]:
    seen: Dict[str, Counter] = defaultdict(Counter)
    for word, sounds in align(words):
        for i, s in enumerate(sounds):
            c = context(word, i)
            for n in range(1, REACH + 1):
                seen[c[:n]][s] += 1
    table: Dict[str, str] = {}
    for key in sorted(seen, key=len):
        counts = seen[key]
        if len(key) > 1 and sum(counts.values()) < min_count:
            continue
        # Ties go to the alphabetically first sound, so the output is stable.
        answer = min(counts, key=lambda s: (-counts[s], s))
        if len(key) == 1 or predict_one(table, key[:-1]) != answer:
            table[key] = answer
    return table


def predict_one(table: Dict[str, str], ctx: str) -> str:
    for n in range(len(ctx), 0, -1):
        if ctx[:n] in table:
            return table[ctx[:n]]
    return ""


def predict(table: Dict[str, str], word: str) -> str:
    """Mirror of LetterToSound.kt."""
    out = "".join(predict_one(table, context(word, i)) for i in range(len(word)))
    first = out.find("ˈ")
    if first >= 0:  # one main stress per word
        out = out[: first + 1] + out[first + 1:].replace("ˈ", "ˌ")
    return out
