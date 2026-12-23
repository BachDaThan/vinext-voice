"""Vietnamese text preparation for VieNeu chunking.

VieNeu's documented input limit is ~250 characters per ``infer()`` call, so long
text (e-books, articles) must be split before synthesis. The split point decides
naturalness: cutting mid-sentence is exactly the "cấn" (stiff) artifact we want
to avoid, so chunks end at sentence boundaries whenever possible.

Three approaches were considered (see docs/ROUTER.md §text-chunking):

* A. Fixed-size windows — rejected: cuts sentences/cues mid-way.
* B. Sentence packer with clause/word fallback (this module) — chosen:
  deterministic, stdlib-only, no model needed, never exceeds the limit.
* C. Full dependency-parse segmentation — rejected: needs an NLP model and
  adds nothing over B for a character-limit split.

Stdlib only: importable and testable without vieneu/numpy installed.
"""

from __future__ import annotations

import json
import re
import unicodedata
from functools import lru_cache
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Tuple

REPO = Path(__file__).resolve().parent.parent
PRON_DICT_PATH = REPO / "voices" / "pronunciation_dict.json"

# VieNeu documented per-call limit; keep a small safety margin.
DEFAULT_LIMIT = 240

_CLOSERS = '"”\'»)]…'
_CLAUSE_RE = re.compile(r"(?<=[,;:])\s+")
_WS_RE = re.compile(r"\s+")


def normalize(text: str) -> str:
    """Collapse whitespace/newlines into single spaces and strip.

    Vietnamese sources often hard-wrap lines mid-sentence; for TTS those breaks
    carry no meaning, while punctuation (which does drive prosody) is kept.
    """
    return _WS_RE.sub(" ", text).strip()


def _sentences(text: str) -> List[str]:
    """Split into sentences, keeping terminal punctuation attached.

    A sentence ends at . ! ? … (optionally followed by closing quotes/brackets)
    when the next character is whitespace or the text ends.
    """
    out: List[str] = []
    buf: List[str] = []
    i, n = 0, len(text)
    while i < n:
        ch = text[i]
        buf.append(ch)
        if ch in ".!?…":
            j = i + 1
            while j < n and text[j] in _CLOSERS:
                j += 1
            if j >= n or text[j].isspace():
                buf.extend(text[i + 1 : j])
                sentence = "".join(buf).strip()
                if sentence:
                    out.append(sentence)
                buf = []
                while j < n and text[j].isspace():
                    j += 1
                i = j
                continue
        i += 1
    tail = "".join(buf).strip()
    if tail:
        out.append(tail)
    return out


def _split_long(sentence: str, limit: int) -> List[str]:
    """Hard-split one oversized sentence: clauses first, then words."""
    pieces: List[str] = []
    cur = ""
    for part in _CLAUSE_RE.split(sentence):
        cand = f"{cur} {part}".strip() if cur else part
        if len(cand) <= limit:
            cur = cand
            continue
        if cur:
            pieces.append(cur)
            cur = ""
        if len(part) <= limit:
            cur = part
            continue
        word_cur = ""
        for word in part.split():
            word_cand = f"{word_cur} {word}".strip() if word_cur else word
            if len(word_cand) <= limit:
                word_cur = word_cand
            else:
                if word_cur:
                    pieces.append(word_cur)
                # A single token longer than the limit cannot be split without
                # breaking the word; pass it through and let the engine error
                # loudly rather than silently mangling it.
                word_cur = word
        if word_cur:
            pieces.append(word_cur)
    if cur:
        pieces.append(cur)
    return pieces


# Reading pitfalls documented by the VieNeu project (README/model card): these
# patterns are where even a native-level model reads wrong or stumbles. We only
# WARN (non-fatal) — the engine may still handle them via text_overrides.
_ABBREV_RE = re.compile(
    r"\b(?:TP\.?HCM|UBND|CSKH|HĐND|QH|TNHH|MT|TX|TT)(?=\s|$|[,.;:])",
    re.IGNORECASE,
)
_UPPER_PERIOD_RE = re.compile(r"\b[A-ZĐ]{2,}(?:\.[A-ZĐ]{2,})+\b")
_LONG_DIGITS_RE = re.compile(r"\d{6,}")
_DATE_RE = re.compile(r"\b\d{1,2}/\d{1,2}/\d{2,4}\b")
_TIME_RE = re.compile(r"\b\d{1,2}:\d{2}(?::\d{2})?\b")
# ~1 minute of speech ≈ 1500 chars; beyond that the model risks repetition.
_LONG_TEXT_CHARS = 1500


def find_pitfalls(text: str) -> List[str]:
    """Return human-readable warnings for text the engine is likely to misread.

    Purely advisory: scripts print these so the user can rewrite the text
    (spelled-out numbers, expanded abbreviations, ...) before synthesis.
    """
    warnings: List[str] = []
    if _LONG_DIGITS_RE.search(text):
        warnings.append(
            "chuỗi số dài (>=6 chữ số) — nên viết ra chữ, ví dụ số điện thoại/tài khoản"
        )
    if _DATE_RE.search(text):
        warnings.append("ngày dạng dd/mm/yyyy — nên đọc ra chữ, ví dụ '15/12/2026' → 'ngày mười lăm tháng mười hai năm hai nghìn lẻ hai mươi sáu'")
    if _TIME_RE.search(text):
        warnings.append("giờ dạng hh:mm — nên đọc ra chữ, ví dụ '14:30' → 'bốn giờ ba mươi'")
    abbrevs = sorted({m.group(0) for m in _ABBREV_RE.finditer(text)})
    upper_period = sorted({m.group(0) for m in _UPPER_PERIOD_RE.finditer(text)})
    hits = sorted(set(abbrevs) | set(upper_period))
    if hits:
        warnings.append(
            "viết tắt có thể đọc sai: " + ", ".join(hits)
            + " — cân nhắc viết ra chữ hoặc dùng infer(text_overrides=...)"
        )
    if len(text) > _LONG_TEXT_CHARS:
        warnings.append(
            f"đạn dài ({len(text)} ký tự > {_LONG_TEXT_CHARS}) — nên chia đoạn, "
            "nguy cơ lặp từ/rít giữa chừng"
        )
    return warnings


def chunk_text(text: str, limit: int = DEFAULT_LIMIT) -> List[str]:
    """Pack ``text`` into chunks of at most ``limit`` characters.

    Invariant: ``" ".join(chunk_text(t)) == normalize(t)`` for any text whose
    tokens all fit inside ``limit`` (enforced by tests/test_vi_text.py).
    """
    if limit < 16:
        raise ValueError("limit must be >= 16")
    normalized = normalize(text)
    if not normalized:
        return []
    if len(normalized) <= limit:
        return [normalized]

    chunks: List[str] = []
    cur = ""
    for sentence in _sentences(normalized):
        if len(sentence) > limit:
            if cur:
                chunks.append(cur)
                cur = ""
            chunks.extend(_split_long(sentence, limit))
            continue
        cand = f"{cur} {sentence}".strip() if cur else sentence
        if len(cand) <= limit:
            cur = cand
        else:
            if cur:
                chunks.append(cur)
            cur = sentence
    if cur:
        chunks.append(cur)
    return chunks


# ---------------------------------------------------------------------------
# Pronunciation dictionary: game/anime terms -> Vietnamese-readable text,
# applied BEFORE G2P (voices/pronunciation_dict.json, schema vinext-voice.pron/1).


@lru_cache(maxsize=1)
def load_pronunciation_dict() -> Dict[str, str]:
    with open(PRON_DICT_PATH, encoding="utf-8") as fh:
        data = json.load(fh)
    if data.get("schema") != "vinext-voice.pron/1":
        raise ValueError(f"unsupported pronunciation schema: {data.get('schema')!r}")
    return dict(data["entries"])


def expand_pronunciation(
    text: str, entries: Optional[Dict[str, str]] = None,
) -> str:
    """Replace whole-token terms with their Vietnamese readings.

    Case-insensitive, word-boundary guarded (``HP`` never fires inside
    ``GHP``), longest term first so ``onii-chan`` wins over any prefix.
    Input -> output preserves all whitespace/punctuation/cue tags.
    """
    if entries is None:
        entries = load_pronunciation_dict()
    out = text
    for term in sorted(entries, key=len, reverse=True):
        reading = entries[term]
        if not term or reading == term:
            continue
        pattern = re.compile(
            rf"(?<![A-Za-z0-9]){re.escape(term)}(?![A-Za-z0-9])",
            re.IGNORECASE,
        )
        out = pattern.sub(reading, out)
    return out


def find_pronunciation_gaps(text: str) -> List[str]:
    """Warn about ALL-CAPS acronyms the dictionary does NOT know yet.

    Advisory only (same spirit as find_pitfalls); deliberately separate so
    existing pitfall contracts stay stable. Vietnamese abbreviations that
    find_pitfalls already covers are excluded here to avoid double warnings.
    """
    entries = load_pronunciation_dict()
    known = {t.upper() for t in entries}
    known |= {"UBND", "HĐND", "QH", "TNHH", "CSKH", "TX", "TT", "MT"}
    hits = sorted({
        m.group(0)
        for m in re.finditer(r"\b[A-Z][A-Z0-9]{1,}\b", text)
        if m.group(0) not in known and not m.group(0)[-1].isdigit()
    })
    if not hits:
        return []
    return [
        "thuật ngữ chưa có trong pronunciation_dict: "
        + ", ".join(hits)
        + " — thêm vào voices/pronunciation_dict.json để đọc đúng"
    ]


# ---------------------------------------------------------------------------
# Cinetic rhythm: pause length driven by the sentence's terminal punctuation.


def rhythm_delay(sentence: str) -> float:
    """Seconds of silence that should follow ``sentence`` (0.12 .. 0.60).

    ``...``/``…`` gets the longest beat (dramatic pause), then ``?``/``!``,
    then em dash, comma-clause and plain declaratives.
    """
    tail = sentence.rstrip()
    if not tail:
        return 0.12
    if tail.endswith(("...", "…")):
        return 0.60
    if tail.endswith(("?", "？")):
        return 0.38
    if tail.endswith(("!", "！")):
        return 0.32
    if tail.endswith(("—", "–", "-")):
        return 0.28
    if tail.endswith((",", ";", ":")):
        return 0.16
    return 0.20


def rhythm_delays(sentences: Sequence[str]) -> List[float]:
    """Per-sentence delays; the last sentence of a passage keeps a short tail."""
    if not sentences:
        return []
    out = [rhythm_delay(s) for s in sentences]
    out[-1] = min(out[-1], 0.20)
    return out


# ---------------------------------------------------------------------------
# Auto code-switching (twin of Kotlin LanguageSegmenter — keep both in sync;
# vectors generated by scripts/gen_android_assets.py).

JA_KANA_RANGES = (
    (0x3040, 0x30FF),   # hiragana + katakana
    (0x31F0, 0x31FF),   # katakana phonetic extensions
    (0xFF66, 0xFF9F),   # halfwidth katakana
)
CJK_RANGES = (
    (0x3400, 0x4DBF),
    (0x4E00, 0x9FFF),
    (0xF900, 0xFAFF),
)
# Precomposed Vietnamese Latin (1EA0-1EF9 + ă â ê ô ơ ư ơ blocks + đ).
VI_RANGES = (
    (0x0102, 0x0103), (0x0110, 0x0111), (0x0128, 0x0129),
    (0x01A0, 0x01B1), (0x1EA0, 0x1EF9),
)
VN_FUNCTION_WORDS = {
    "và", "là", "của", "được", "trong", "không", "người", "một", "các",
    "những", "với", "cho", "có", "này", "ấy", "sẽ", "đã", "đang", "rất",
    "vẫn", "như", "nhưng", "hay", "hoặc", "khi", "nếu", "mà", "thì",
    "bị", "phải", "rồi", "nữa", "chưa", "về", "tại", "từ", "đến", "ra",
    "vào", "lên", "xuống", "nhất", "bởi", "do", "theo", "giữa", "sau",
    "trước", "mỗi", "tất", "cả", "anh", "chị", "em", "tôi", "bạn", "họ",
    "mình", "ta", "thế", "vậy", "gì", "ai", "đâu", "nào", "kể", "xem",
    "biết", "nói", "làm", "đi", "lại", "còn", "chỉ", "cũng", "vừa",
    "mới", "hơn", "nhé", "ạ", "ơi", "chúng", "ông", "bà", "kia", "đó",
}
EN_SIGNAL_WORDS = {
    "the", "and", "that", "with", "have", "this", "from", "they", "will",
    "would", "there", "their", "what", "about", "which", "when", "your",
    "make", "like", "time", "just", "know", "take", "people", "into",
    "year", "good", "some", "could", "them", "see", "other", "than",
    "then", "now", "look", "only", "come", "its", "over", "think", "also",
    "back", "after", "use", "two", "how", "our", "work", "first", "well",
    "way", "even", "new", "want", "because", "any", "these", "give",
    "day", "most", "never", "where", "while", "under", "between", "every",
    "though", "however", "still", "again", "once", "here", "why", "being",
    "through", "during", "before", "above", "below", "she", "he", "his",
    "her", "my", "me", "we", "us", "is", "are", "was", "were", "been",
    "am", "i", "not", "but", "or", "if", "so", "up", "out", "off", "all",
    "can", "should", "could", "may", "might", "must", "shall", "who",
    "whose", "how", "more", "much", "many", "very", "too", "did", "does",
    "doing", "done", "had", "has", "get", "got", "one", "two", "said",
    "say", "thing", "things", "man", "world", "life",
    "hand", "part", "place", "case", "week", "company", "system", "program",
    "question", "going", "love", "house", "school", "family", "story",
    "hello", "hey", "yes", "sorry", "thanks", "thank", "please", "okay",
    "goodbye", "bye", "welcome", "friend", "name", "really", "almost",
    "already", "everything", "nothing", "someone", "anyone", "everyone",
}


def _in_ranges(cp: int, ranges) -> bool:
    return any(lo <= cp <= hi for lo, hi in ranges)


def _word_lang(word: str, prev_lang: str) -> str:
    """Language of one alphanumeric word (see split_languages docstring)."""
    ascii_letters = 0
    for ch in word:
        cp = ord(ch)
        if _in_ranges(cp, JA_KANA_RANGES):
            return "ja"
        if _in_ranges(cp, CJK_RANGES):
            return "zh"
        if _in_ranges(cp, VI_RANGES) or ch in "đĐ":
            return "vi"
        if ("A" <= ch <= "Z") or ("a" <= ch <= "z"):
            ascii_letters += 1
    if ascii_letters == 0:
        return prev_lang  # digits-only token follows context
    if word.isascii() and word.isalpha():
        low = word.lower()
        if low in VN_FUNCTION_WORDS:
            return "vi"
        if low in EN_SIGNAL_WORDS:
            return "en"
    return prev_lang


def split_languages(text: str) -> List[Tuple[str, str]]:
    """Segment ``text`` into (lang, chunk) spans for auto code-switching.

    langs: 'vi' | 'ja' | 'en' | 'zh'. Algorithm (approach A — chosen over
    B: statistical langid (needs a model, heavyweight for a TTS service) and
    C: regex-only ja/en (cannot tell Vietnamese from English)):

      1. NFC-normalize; walk maximal alphanumeric words. A word is 'ja' if
         it contains kana, 'zh' if it contains CJK (post-pass: 'zh' becomes
         'ja' when the whole text contains kana — anime novels), 'vi' if it
         contains the Vietnamese alphabet, else a pure-ASCII word decides
         via VN function-word / EN signal-word lists, otherwise it inherits
         the previous word's language (vi at text start).
      2. Non-word characters (spaces, punctuation, cue tags) attach to the
         current span so offsets always cover the original text exactly.
      3. Merge adjacent equal-language spans.

    Deterministic, stdlib-only, O(n) — mirrored byte-for-byte by Kotlin's
    LanguageSegmenter (parity vectors from scripts/gen_android_assets.py).
    """
    import unicodedata

    nfc = unicodedata.normalize("NFC", text)
    n = len(nfc)
    has_kana = any(
        _in_ranges(ord(ch), JA_KANA_RANGES) for ch in nfc
    )
    spans: List[List[object]] = []  # [lang, start, end]
    prev_lang = "vi"
    i = 0
    while i < n:
        ch = nfc[i]
        if ch.isalnum():
            j = i
            while j < n and nfc[j].isalnum():
                j += 1
            lang = _word_lang(nfc[i:j], prev_lang)
            if lang == "zh" and has_kana:
                lang = "ja"
            spans.append([lang, i, j])
            prev_lang = lang
            i = j
        else:
            # punctuation / whitespace / cue-tag characters join the current
            # span (or become a leading span before the first word).
            if spans:
                spans[-1][2] = i + 1
            else:
                spans.append(["vi", 0, i + 1])
            i += 1

    merged: List[List[object]] = []
    for s in spans:
        if merged and merged[-1][0] == s[0] and merged[-1][2] == s[1]:
            merged[-1][2] = s[2]
        else:
            merged.append(list(s))
    return [(str(lang), nfc[int(a):int(b)]) for lang, a, b in merged]


# ---------------------------------------------------------------------------
# Emoji / kaomoji / decoration preprocessor (Omega upgrade, disaster 1)
#
# Three duties before ANY other stage sees the text:
#   1. map expressive emoji to VieNeu acting tags the engine understands
#      (docs/ANIME.md emotion cues):  😂🤣😆 -> [cười],
#      😮‍💨😔😞 -> [thở dài],  😭😢 -> [khóc nhẹ];
#   2. strip decoration: chapter separators (*** === ~~~ --- runs, mixed
#      too), kaomoji faces, and remaining Unicode emoji in the ranges
#      U+1F300..U+1FAFF / U+2600..U+27BF (plus their ZWJ/variation
#      residues — invisible leftovers would corrupt G2P);
#   3. report whether anything speakable survives: an emoji-only passage
#      must be SKIPPED safely (no model call, no empty-audio file).
#
# Approach notes: regex/literal replacement (O(n)) chosen over a
# grapheme-segmentation library (extra dep, no license need) and over
# per-codepoint dict lookup alone (misses ZWJ sequences like 😮‍💨).
# ---------------------------------------------------------------------------

EMOJI_EMOTION_MAP: List[Tuple[List[str], str]] = (
    (["😂", "🤣", "😆"], "[cười]"),
    (["😮‍💨", "😔", "😞"], "[thở dài]"),
    (["😭", "😢"], "[khóc nhẹ]"),
)

# Chapter/section decoration runs (>=3 of any mix of * = ~ -).
SEPARATOR_RUN_RE = re.compile(r"[*=~-]{3,}")

# Curated kaomoji / text-emoticon faces — longest first so the table-flip
# (which itself contains parentheses) dies before any shorter face.
KAOMOJI_LITERALS: List[str] = sorted(
    (
        "(╯°□°）╯︵ ┻━┻",
        "┬─┬ノ( º _ ºノ)",
        "༼ つ ◕_◕ ༽つ",
        "(￣▽￣)",
        "¯\\_(ツ)_/¯",
        "^_^", "^-^", "^..^",
        "T_T", "T.T", ">_<",
        "O_O", "o_o", ";_;",
        "u_u", "n_n", "^^",
        "XD", "xD", ":')",
        ":)", ":D", ":P", ";)",
    ),
    key=len,
    reverse=True,
)

EMOJI_RANGES: Tuple[Tuple[int, int], ...] = (
    (0x1F300, 0x1FAFF),  # pictographs, symbols & pictographs extended-A
    (0x2600, 0x27BF),    # misc symbols + dingbats
)

# Invisible emoji scaffolding left behind after range filtering.
ZWJ_RESIDUES: Tuple[str, ...] = (
    "\u200d",  # zero-width joiner (half of an emoji sequence)
    "\ufe0f",  # variation selector-16
    "\u200e",  "\u200f",  # LTR/RTL marks
    "\u2060",  # word joiner
    "\u20e3",  # combining enclosing keycap (the "⃣" of 1️⃣)
)


def _filter_emoji_ranges(text: str) -> str:
    """Drop codepoints inside EMOJI_RANGES (surrogate-pair aware, O(n))."""
    out: List[str] = []
    i, n = 0, len(text)
    while i < n:
        cp = ord(text[i])
        if 0xD800 <= cp <= 0xDBFF and i + 1 < n:
            lo = ord(text[i + 1])
            if 0xDC00 <= lo <= 0xDFFF:
                full = ((cp - 0xD800) << 10) + (lo - 0xDC00) + 0x10000
                if any(a <= full <= b for a, b in EMOJI_RANGES):
                    i += 2
                    continue
                out.append(text[i])
                out.append(text[i + 1])
                i += 2
                continue
        if any(a <= cp <= b for a, b in EMOJI_RANGES):
            i += 1
            continue
        out.append(text[i])
        i += 1
    return "".join(out)


ACTING_TAG_RE = re.compile(r"\[[^\[\]]{1,24}\]")


def is_speakable(text: str) -> bool:
    """True when a letter/digit survives OUTSIDE acting tags.

    An emoji-only line maps to tags like "[cười][khóc nhẹ]" — tags alone
    carry no words, so the model must still be skipped (no empty audio).
    """
    outside_tags = ACTING_TAG_RE.sub(" ", text)
    return any(ch.isalnum() for ch in outside_tags)


def _collapse_adjacent_tags(t: str) -> str:
    """😂🤣 -> one [cười], not two back-to-back (engine cue hygiene)."""
    while True:
        t2 = re.sub(r"(\[[^\[\]]{1,24}\])(?=\1)", "", t)
        if t2 == t:
            return t
        t = t2


def preprocess_emojis(text: str) -> str:
    """Map expressive emoji to acting tags and strip all decoration."""
    t = unicodedata.normalize("NFC", text or "")
    for emojis, tag in EMOJI_EMOTION_MAP:
        for emoji in emojis:
            t = t.replace(emoji, tag)
    t = _collapse_adjacent_tags(t)
    t = SEPARATOR_RUN_RE.sub("", t)
    for face in KAOMOJI_LITERALS:
        t = t.replace(face, "")
    t = _filter_emoji_ranges(t)
    for residue in ZWJ_RESIDUES:
        t = t.replace(residue, "")
    return unicodedata.normalize("NFC", t)


def prepare_text(text: str) -> Tuple[str, bool]:
    """Full pre-pass: (cleaned_text, speakable).

    Callers MUST check `speakable` before loading an engine: an emoji-only
    passage skips safely (no model call, no empty-audio artifact).
    """
    cleaned = preprocess_emojis(text)
    return cleaned, is_speakable(cleaned)
