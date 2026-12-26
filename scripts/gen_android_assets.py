#!/usr/bin/env python3
"""Generate Android assets + parity vectors for the Kotlin TTS engine.

Outputs (deterministic, no timestamps):
  android/app/src/main/assets/voices/registry.json   (sync of repo root registry)
  android/app/src/main/assets/g2p/vi_syllables.json.gz
      syllable -> sea-g2p phonemes (the full tone inventory). Kotlin looks
      tokens up here; sea-g2p (Rust, black box) is the source of truth.
  android/app/src/test/resources/vectors/router_vectors.json
  android/app/src/test/resources/vectors/chunk_vectors.json
  android/app/src/test/resources/vectors/g2p_vectors.json
  android/app/src/test/resources/vectors/normalizer_vectors.json
      golden outputs produced by running the Python implementations — the
      Kotlin ports must match them exactly (JUnit parity gates).

The script also runs a Python *mirror* of the exact algorithm the Kotlin
`SyllableTableG2p` uses (NFC -> tokenise -> table lookup -> greedy fallback)
against sea-g2p on clean Vietnamese sentences, and fails loudly if parity is
not 100% — so the Kotlin transcription starts from a validated design.

Requires: sea-g2p installed (pip install sea-g2p), repo root as CWD.
Usage: python scripts/gen_android_assets.py
"""

from __future__ import annotations

import gzip
import json
import re
import sys
import unicodedata
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
ASSETS = REPO / "android" / "app" / "src" / "main" / "assets"
TESTRES = REPO / "android" / "app" / "src" / "test" / "resources" / "vectors"

# ---------------------------------------------------------------- inventory
ONSETS = [
    "", "b", "c", "ch", "d", "đ", "g", "gh", "gi", "h", "k", "kh", "l", "m",
    "n", "ng", "ngh", "nh", "p", "ph", "qu", "r", "s", "t", "th", "tr", "v", "x",
]
# Curated Vietnamese rimes (toneless). Superset behaviour is harmless: invalid
# candidates simply never occur in real text; parity gates catch real gaps.
RIMES = [
    "a", "ai", "ao", "au", "ay",
    "ăm", "ăn", "ăng", "ăp",
    "â", "âm", "ân", "âng", "ây", "âp",
    "e", "ei", "eo", "em", "en", "eng", "ep",
    "ê", "êm", "ên", "ênh", "êp",
    "i", "ia", "iêm", "iên", "ieng", "iệc", "iếp", "iết", "iêu",
    "o", "oa", "oai", "oan", "oang", "oanh", "oe", "oi", "om", "on", "ong",
    "oc", "ot", "op",
    "ô", "ôc", "ôi", "ôm", "ôn", "ông",
    "ơ", "ơi", "ơm", "ơn",
    "u", "ua", "ue", "ui", "um", "un", "ung", "uôn", "uông", "uôt", "uốc",
    "uây", "uê",
    "ư", "ưa", "ươ", "ươn", "ươi", "ương", "ươn",
]
TONES = [None, "\u0300", "\u0301", "\u0309", "\u0303", "\u0323"]  # ngang huyền sắc hỏi ngã nặng
SPECIAL_VOWELS = set("ăâêôơư")
VOWELS = set("aăâeêioôơuưy")
TONE_SET = set("\u0300\u0301\u0309\u0303\u0323")


def nfc(s: str) -> str:
    return unicodedata.normalize("NFC", s)


def strip_tone(syll: str) -> tuple[str, str | None]:
    """Return (toneless_base, tone_combining_mark_or_None)."""
    tone = None
    chars = []
    for ch in unicodedata.normalize("NFD", syll):
        if ch in TONE_SET:
            tone = ch
        else:
            chars.append(ch)
    return nfc("".join(chars)), tone


def _vowel_positions(base: str) -> list[tuple[int, str]]:
    """[(index_into_NFD_stream_of_letter_start, full_letter_NFC)] for a rime.

    The letter must be re-composed (u+horn -> ư) before classification, else
    special vowels (ă â ê ô ơ ư) are misdetected as plain vowels.
    """
    nfd = unicodedata.normalize("NFD", base)
    out = []
    i = 0
    while i < len(nfd):
        ch = nfd[i]
        if ch in VOWELS:
            j = i + 1
            while j < len(nfd) and unicodedata.combining(nfd[j]):
                j += 1
            out.append((i, nfc(nfd[i:j])))
            i = j
        else:
            i += 1
    return out


def place_tone(base: str, tone: str | None) -> str:
    """Apply a tone mark to a toneless rime using Vietnamese orthography.

    Rules (validated by ROUNDTRIP_WORDS in this script):
      1. first special vowel (ă â ê ô ơ ư) gets the mark;
      2. else if >=2 vowels, first is plain o and second is plain a/e/o
         -> second vowel gets the mark (hoàng, toán, thoải, khoái, thoét);
      3. else -> first vowel (máy, hẻo, nhỉ, của, thủy, túi).
    """
    if tone is None:
        return nfc(base)
    vps = _vowel_positions(base)
    if not vps:
        return nfc(base)
    target = None
    for pos, letter in vps:  # LAST special vowel wins: in "ươ" the mark goes
        if letter in SPECIAL_VOWELS:  # on ơ (verified via NFD of ngược/được/
            target = pos  # người/sướng/ướt); single-special rimes unchanged
        # (tựa/ giửa keep the mark on ư)
    if target is None:
        # glide-initial rime (oa/oe/uy/oai/...): plain o/u first -> the MAIN
        # vowel is the second one when it is a plain a/e/o (hoàng, toán,
        # thoét, khoái); otherwise tone stays on the first (thủy, tùy, túi).
        if len(vps) >= 2 and vps[0][1] == "o" and vps[1][1] in ("a", "e", "o"):
            target = vps[1][0]
        else:
            target = vps[0][0]
    nfd = list(unicodedata.normalize("NFD", base))
    # insert after the target vowel letter + its combining marks
    i = target + 1
    while i < len(nfd) and unicodedata.combining(nfd[i]):
        i += 1
    nfd.insert(i, tone)
    return nfc("".join(nfd))


def compose_syllable(onset: str, rime: str, tone: str | None) -> str:
    return onset + place_tone(rime, tone)


# Real words whose orthography MUST round-trip: strip_tone -> onset split ->
# place_tone must reproduce the original glyph (validates the placement rules
# against actual Vietnamese spelling).
ROUNDTRIP_WORDS = [
    "học", "mới", "tuyết", "hoàng", "ngược", "thuận", "xuống", "được", "biết", "tiếng", "chuyện", "người", "trời", "máy", "tối", "nhỉ", "bãi", "cũ", "gãy", "khó", "nổi", "loét", "thoải", "soạn", "khuôn", "liên", "chiếc", "suốt", "thuật", "vườn", "chợ", "phở", "nghỉ", "giữa", "loại", "mượn", "tuần", "xuân", "thủy", "sạch", "rắn", "mềm", "nước", "tưỡi", "mướp", "huế", "dịu", "nghĩa", "nội", "ngoài", "kỷ", "nặng", "thắp", "xăm", "tấp", "vênh", "sướng", "chút", "giận", "hiếu", "liệt", "ngoạm", "tươm", "chuông", "suối", "khoái", "đuôi", "hẻo", "ngốn", "xới", "chuốt", "tựa", "ngợp", "rợn", "bắt", "đất", "cắm", "nghe", "ghé", "và", "của", "những", "không", "thường", "buổi", "chiều", "sáng", "nữa", "chạy", "nhảy", "gấu", "chuột",
]

# Clean Vietnamese sentences (no digits, no Latin-only words) for G2P parity.
PARITY_SENTENCES = [
    "Chào bạn, hôm nay trời đẹp quá!",
    "Đọc truyện là một thú vui của tôi.",
    "Người Việt Nam rất hiếu khách.",
    "Hà Nội là thủ đô của Việt Nam.",
    "Trời mưa to, đường phố ngập nước.",
    "Con mèo nằm ngủ bên cửa sổ.",
    "Tôi muốn học tiếng Nhật và tiếng Hàn.",
    "Thầy giáo giảng bài rất hay.",
    "Mùa xuân hoa nở khắp nơi.",
    "Đường về nhà xa lắm, đi thôi!",
    "Anh ấy đang đọc báo sáng nay.",
    "Chúng ta cùng nhau đi chơi nhé.",
    "Bầu trời trong xanh, mây trắng bay.",
    "Cô bé bán hoa đứng ở góc phố.",
    "Muốn hiểu người khác, hãy lắng nghe.",
    "Quê tôi ở làng ven sông, êm đềm.",
    "Học tập chăm chỉ sẽ thành công.",
    "Máy bay cất cánh đúng giờ.",
    "Giáng sinh sắp đến rồi, vui quá!",
    "Đừng bỏ cuộc, cố gắng thêm chút nữa.",
    "Bức tranh này vẽ phong cảnh quê hương.",
    "Chú voi con vẫn còn sợ chuột.",
    "Nhà tôi có hai con chó và một con mèo.",
    "Tháng chạp rét cắt da cắt thịt.",
    "Hà Giang hoa tam giác mạch nở rộ.",
    "Phở bò là món ăn nổi tiếng.",
    "Cà phê sữa đá là thức uống yêu thích.",
    "Trung thu trẻ em được ăn bánh nướng.",
    "Tết đến, xuân về, nhà nhà đón mừng.",
    "Người lính đứng gác giữa trời đêm.",
    "Mưa rào mùa hạ mát rượi.",
    "Ông bà kể chuyện cổ cho cháu nghe.",
    "Đèn đường sáng soi con hẻm nhỏ.",
    "Chợ sớm nhộn nhịp tiếng cười nói.",
    "Lá vàng rơi trên vai áo lạnh.",
    "Biển xanh cát trắng nắng vàng.",
    "Núi non trùng điệp, mây phủ kín.",
    "Tiếng chuông chùa vọng giữa thung lũng.",
    "Mẹ nấu canh chua cá lóc rất ngon.",
    "Bố sửa xe đạp cho tôi trước nhà.",
    "Bạn tôi thi đậu đại học năm ngoái.",
    "Thành phố Hồ Chí Minh đông vui nhộn nhịp.",
    "Đêm giao thừa cả nhà quây quần bên nhau.",
    "Mùa thu lá xoài vàng rụng đầy sân.",
    "Trạm xăng bên đường có bán nước.",
    "Con diều giấy bay cao trên trời.",
    "Khu vườn nhỏ có bông hồng đỏ.",
    "Người thầy thuốc cứu chữa bệnh nhân.",
    "Bài thơ này nói về nỗi nhớ nhà.",
]

# Router parity cases are generated from the real registry (see build_router_vectors).
ROUTER_CASES = [
    {"lang": "vi"},
    {"lang": "vi", "gender": "female"},
    {"lang": "vi", "gender": "male"},
    {"lang": "vi", "gender": "female", "region": "bac"},
    {"lang": "vi", "gender": "female", "region": "Bắc"},
    {"lang": "vi", "gender": "female", "region": "Bac", "style": "tu_nhien"},
    {"lang": "vi", "gender": "male", "region": "trung"},
    {"lang": "vi", "gender": "female", "region": "nam", "style": "doc_truyen"},
    {"lang": "vi", "engine": "vizipvoice"},
    {"lang": "vi", "engine": "piper-vi"},
    {"lang": "vi", "engine": "kokoro"},                    # -> LookupError
    {"lang": "en"},
    {"lang": "en-US"},
    {"lang": "en-GB", "gender": "male"},
    {"lang": "en", "engine": "kokoro"},
    {"lang": "ja"},
    {"lang": "ja", "gender": "female"},
    {"lang": "zh"},
    {"lang": "de"},                                        # -> LookupError
    {"lang": "vi", "prefer": ["vizipvoice:Thục Đoan"]},
    {"lang": "vi", "prefer": ["vizipvoice:Trúc Ly"], "gender": "male"},
    {"lang": "vi", "gender": "other"},                     # unknown soft attr
    {"lang": "es"},
    {"lang": "fr", "gender": "female"},
    {"lang": "pt-BR"},
    {"lang": "hi", "gender": "male"},
    {"lang": "vi", "style": "tin_tuc"},
    {"lang": "vi", "age": "child"},                        # age dormant
    {"lang": "vi", "gender": "female", "region": "nam", "style": "tin_tuc", "engine": "vizipvoice"},
    {"lang": "vi", "engine": "piper-vi", "gender": "female"},
]

CHUNK_CASES = [
    {"text": "Xin chào.", "limit": 240},
    {"text": "Trời ơi, cái giọng nó tự nhiên mà nó mượt mà dã man, nghe không khác gì người thật luôn.", "limit": 240},
    {"text": "[cười] Trời ơi, hay quá đi [cười]. [thở dài] Để mình nói tiếp [hắng giọng].", "limit": 60},
    {"text": "Một " * 300, "limit": 100},
    {"text": "Rất nhiều từ, " * 40 + "kết thúc.", "limit": 100},
    {"text": "Câu một. Câu hai! Câu ba? Câu bốn… Câu năm.", "limit": 20},
    {"text": "Đây là câu có dấu ngoặc kép \"mở\" và đóng nhé.", "limit": 240},
    {"text": "Hà Nội là thủ đô của Việt Nam, thành phố nghìn năm văn hiến.", "limit": 45},
    {"text": "A B C D E F G H I J K L M N O P Q R S T U V W X Y Z", "limit": 16},
    {"text": "Số điện thoại của tôi là 0912345678.", "limit": 240},
    {"text": "   Khoảng trắng    thừa     ở đây   ", "limit": 240},
    {"text": "Đoạn văn bản này dùng để kiểm tra việc đóng gói theo ranh giới câu một cách chính xác và ổn định.", "limit": 55},
    {"text": "Thi kiểm tra giữa kỳ: 15 phút tự luận, 30 phút trắc nghiệm.", "limit": 40},
    {"text": "Hỏi: vì sao trời mưa? Đáp: vì mây nặng nước.", "limit": 30},
    {"text": "Một-hai-ba, bắt đầu!", "limit": 240},
    {"text": "Bạn có khỏe không? Tôi khỏe, cảm ơn bạn.", "limit": 25},
    {"text": "Việt Nam quê hương tôi ơi, mãi mãi yêu em.", "limit": 33},
    {"text": "This is an English sentence inside a Vietnamese corpus.", "limit": 240},
    {"text": "Ngày 15 tháng 12 năm 2026.", "limit": 240},
    {"text": "Xin lỗi, tôi không hiểu. Bạn có thể lặp lại không?", "limit": 100},
    {"text": "Bài toán: 2 + 3 = 5.", "limit": 240},
    {"text": "Ừ, đi thôi. Vâng, em biết rồi ạ.", "limit": 18},
    {"text": "Chương một: Khởi đầu. Chương hai: Hành trình. Chương ba: Kết thúc.", "limit": 42},
    {"text": "!!! ??? ... ,,, ;;;", "limit": 240},
    {"text": "Mẹ bảo: \"Ăn trái cây đi con.\"", "limit": 240},
]

NORMALIZER_CASES = [
    "Số 15/12/2026 lúc 14:30.",
    "Tổng cộng 1.500.000đ.",
    "Họp lúc 8 giờ sáng ngày 01/01/2027.",
    "Có 42 học sinh trong lớp.",
    "Năm 2026 là năm đẹp.",
    "Điện thoại 0912 345 678.",
    "Nhiệt độ 37 độ C.",
    "Trời 25 độ,湿度 80%.",
    "Giá 99.000 đồng mỗi kg.",
    "Từ 9h00 đến 17h30.",
    "Sinh nhật 30/04/1975.",
    "Khoảng 2,5 km nữa là tới.",
    "Đi 300m rồi rẽ trái.",
    "Máy bay bay ở độ cao 10000 feet.",
    "Tổng GDP tăng 6,5%.",
    "Họ sống ở TP. HCM.",
    "Cơ quan UBND huyện tổ chức họp.",
    "Nhân viên CSKH hỗ trợ 24/7.",
    "Mã đơn hàng A12345.",
    "Email test@example.com.",
    "Trang web vinext.voice.",
    "Giá từ 1 đến 5 triệu.",
    "Thời lượng 03:45 phút.",
    "Lần thứ 2 trong năm.",
    "Phần 1, phần 2, phần 3.",
    "Tổng 1234567890.",
    "Đường Cách Mạng Tháng Tám.",
    "Kỷ niệm 50 năm ngày lễ.",
    "Xe chạy 60km/h.",
    "Học kỳ 2 năm học 2025-2026.",
    "Ngày 2/9/1945 và mùng 5/4.",
    "Từ 100.000-200.000đ, khoảng 5-10 người.",
    "Giảm 10,5%, còn 1.500,75 điểm.",
    "Cao 1m70, rộng 100m2, nặng 5kg, trời 30°C.",
    "Chương XII, thế kỷ XXI, hạng 4.",
    "CHƯƠNG 105: ĐẠI CHIẾN TÔNG MÔN",
    "3000 linh thạch, 1.000.000 đại quân, 10 vạn năm.",
    "Hắn nói: \"Ngươi là ai?\"",
    "“Xin chào” — hắn cười.",
    "Hắn… im lặng...",
    "Tỉ số 2-1, số 007, F0, COVID-19.",
    "2-3 ngày",
    "50k",
    "$100",
    "Tp. Hà Nội",
    "10h-12h",
    "220V",
    "MP3",
    "Cấp 5, +10 điểm EXP.",
    "CEO nói về AI.",
    "sđt: 0987.654.321",
    "784.882.212.000",
]

# Where a listener would not say what sea-g2p writes, or where it leaves an
# <en> tag for an English G2P that the app does not have.
NORMALIZER_OURS = {
    "Tổng GDP tăng 6,5%.": "tổng gờ đê pê tăng sáu phẩy năm phần trăm.",
    "Họ sống ở TP. HCM.": "họ sống ở thành phố hồ chí minh.",
    "Từ 100.000-200.000đ, khoảng 5-10 người.":
        "từ một trăm nghìn đến hai trăm nghìn đồng, khoảng năm đến mười người.",
    "2-3 ngày": "hai đến ba ngày",
    "50k": "năm mươi nghìn",
    "$100": "một trăm đô la",
    "Tp. Hà Nội": "thành phố hà nội",
    "10h-12h": "mười giờ đến mười hai giờ",
    "220V": "hai trăm hai mươi vôn",
    "MP3": "mờ pê ba",
    "Cấp 5, +10 điểm EXP.": "cấp năm, cộng mười điểm e ích pê.",
    "CEO nói về AI.": "xi i ô nói về ây ai.",
    "sđt: 0987.654.321": "sđt, không chín tám bảy, sáu năm bốn, ba hai một",
    "784.882.212.000":
        "bảy trăm tám mươi bốn tỷ tám trăm tám mươi hai triệu hai trăm mười hai nghìn",
}


# ------------------------------------------------------------------ helpers
def g2p_engine():
    from sea_g2p import G2P

    return G2P(lang="vi")


HARVEST_PATH = REPO / "scripts" / "data" / "vi_rimes.json"


def load_harvest() -> list[tuple[str, str]]:
    """(onset, toneless_rime) pairs harvested from a real VN lexicon.

    scripts/data/vi_rimes.json is regenerated with:
        python3 scripts/gen_android_assets.py --harvest <path/to/Viet74K.txt>
    (factual syllable segmentation only — lexicon itself is not vendored).
    """
    data = json.loads(HARVEST_PATH.read_text(encoding="utf-8"))
    return [(o, r) for o, r in data["pairs"]]


def harvest_rimes(lexicon_path: Path) -> list[tuple[str, str]]:
    """Segment a hyphen/space-delimited VN lexicon into (onset, rime) pairs.

    A syllable is kept only when longest-onset split + vowel-run + optional
    coda parses it AND compose(onset, rime, tone) reproduces the glyph
    (same acceptance as the roundtrip gate).
    """
    onsets_by_len = sorted([o for o in ONSETS if o], key=len, reverse=True)
    vn_vowels = set("aăâeêioôơuưy")
    codas = {"ch", "nh", "ng", "c", "m", "n", "p", "t"}
    pairs: dict[tuple[str, str], None] = {}
    skipped = total = 0
    with open(lexicon_path, encoding="utf-8") as fh:
        for line in fh:
            for word in line.split():
                for syl in re.split(r"[\-\s]+", word):
                    syl = nfc(syl.strip("'\".,;:!?\u201c\u201d\u2018\u2019")).lower()
                    if not syl or not all(unicodedata.category(c).startswith("L") for c in syl):
                        continue
                    total += 1
                    base, tone = strip_tone(syl)
                    onset = ""
                    for o in onsets_by_len:
                        if base.startswith(o):
                            onset = o
                            break
                    rime = base[len(onset):]
                    i = 0
                    while i < len(rime) and (nfc(rime[i]) in vn_vowels
                                             or unicodedata.combining(rime[i])):
                        i += 1
                    if i == 0 or (rime[i:] and rime[i:] not in codas):
                        skipped += 1
                        continue
                    if nfc(compose_syllable(onset, rime, tone)) != nfc(syl):
                        skipped += 1
                        continue
                    pairs[(onset, rime)] = None
    print(f"harvest: {total} syllables, {skipped} skipped, "
          f"{len(pairs)} unique (onset, rime) pairs from {lexicon_path.name}")
    return sorted(pairs)


def build_table(g) -> dict[str, str]:
    pairs = load_harvest()
    candidates: dict[str, None] = {}
    for onset, rime in pairs:
        for tone in TONES:
            candidates.setdefault(nfc(compose_syllable(onset, rime, tone)), None)
    for word in ROUNDTRIP_WORDS:  # belt & braces: validated words always in
        candidates.setdefault(nfc(word), None)
    syllables = list(candidates)
    # prefer_vi=True: isolated syllables that also exist in English ("to",
    # "bay", "non") must take the Vietnamese reading (verified fix for the
    # sentence-context mismatches); phrases are documented unchanged.
    phonemes = g.convert(syllables, prefer_vi=True)  # batch, order-stable
    if isinstance(phonemes, str) or len(phonemes) != len(syllables):
        raise RuntimeError("batch convert shape mismatch")
    table = dict(zip(syllables, phonemes))
    return table


def roundtrip_check() -> list[str]:
    """strip_tone -> onset split -> place_tone must reproduce the glyph."""
    problems = []
    onsets_by_len = sorted(ONSETS, key=len, reverse=True)
    for word in ROUNDTRIP_WORDS:
        base, tone = strip_tone(word)
        onset = ""
        for o in onsets_by_len:
            if o and base.startswith(o):
                onset = o
                break
        rime = base[len(onset):]
        if not rime:
            problems.append(f"roundtrip {word!r}: empty rime (base={base!r})")
            continue
        rebuilt = compose_syllable(onset, rime, tone)
        if nfc(rebuilt) != nfc(word):
            problems.append(
                f"roundtrip {word!r} -> {rebuilt!r} (onset={onset!r} rime={rime!r} tone={tone!r})"
            )
    return problems


# Python mirror of Kotlin SyllableTableG2p.algorithms — keep in lockstep!
_LETTER_RUN = re.compile(r"[^\W\d_]+", re.UNICODE)


def mirror_phonemize(text: str, table: dict[str, str]) -> str:
    out: list[str] = []
    pos = 0
    for m in _LETTER_RUN.finditer(text):
        if m.start() > pos:
            out.append(text[pos:m.start()])  # non-letters verbatim (incl. spaces)
        token = nfc(m.group(0))
        out.append(_lookup_token(token, table))
        pos = m.end()
    if pos < len(text):
        out.append(text[pos:])
    return "".join(out)


def _lookup_token(token: str, table: dict[str, str]) -> str:
    hit = table.get(token) or table.get(token.lower())
    if hit is not None:
        return hit
    # greedy longest-syllable decomposition (handles hyphenless compounds)
    parts: list[str] = []
    i, n = 0, len(token)
    gap = False
    while i < n:
        for j in range(min(n, i + 6), i, -1):  # VN syllable <= 6 letters NFC
            piece = token[i:j]
            ph = table.get(piece) or table.get(piece.lower())
            if ph is not None:
                parts.append(ph)
                i = j
                break
        else:
            parts.append(token[i])
            i += 1
            gap = True
    _ = gap
    return " ".join(parts) if parts else token


# --------------------------------------------------------------- generators
def gen_router_vectors() -> dict:
    sys.path.insert(0, str(REPO))
    from router.router import load_registry, pick_voice

    registry = load_registry()
    cases = []
    for args in ROUTER_CASES:
        try:
            picked = pick_voice(registry, **args)
            cases.append({"args": args, "expect_id": picked["id"]})
        except LookupError:
            cases.append({"args": args, "expect_error": "LookupError"})
    return {"schema": "vinext-voice.vectors/1", "kind": "router", "cases": cases}


def gen_chunk_vectors() -> dict:
    sys.path.insert(0, str(REPO))
    from scripts.vi_text import chunk_text

    cases = []
    for case in CHUNK_CASES:
        chunks = chunk_text(case["text"], limit=case["limit"])
        cases.append({**case, "expect": chunks})
    return {"schema": "vinext-voice.vectors/1", "kind": "chunk", "cases": cases}


def gen_g2p_vectors(g) -> dict:
    cases = []
    for sentence in PARITY_SENTENCES:
        cases.append({"text": sentence, "expect": g.convert(sentence, prefer_vi=True)})
    return {"schema": "vinext-voice.vectors/1", "kind": "g2p", "cases": cases}


def gen_normalizer_vectors() -> dict:
    from sea_g2p.normalizer import Normalizer

    norm = Normalizer(lang="vi")
    cases = []
    for text in NORMALIZER_CASES:
        reference = norm.normalize(text)
        case = {"text": text, "expect": NORMALIZER_OURS.get(text, reference)}
        if case["expect"] != reference:
            case["sea_g2p"] = reference
        cases.append(case)
    return {"schema": "vinext-voice.vectors/1", "kind": "normalizer",
            "note": "ViNormalizer.kt must equal expect; sea_g2p is given where we differ on purpose",
            "cases": cases}


def write_json(path: Path, data) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, "w", encoding="utf-8") as fh:
        json.dump(data, fh, ensure_ascii=False, separators=(",", ":"))
        fh.write("\n")


def main(argv: list[str] | None = None) -> int:
    argv = list(sys.argv[1:] if argv is None else argv)
    if argv[:1] == ["--harvest"]:
        if len(argv) < 2:
            print("usage: gen_android_assets.py --harvest <lexicon.txt>", file=sys.stderr)
            return 2
        pairs = harvest_rimes(Path(argv[1]))
        HARVEST_PATH.parent.mkdir(parents=True, exist_ok=True)
        payload = {
            "schema": "vinext-voice.harvest/1",
            "source": ("underthesea Viet74K.txt — factual (onset, rime) "
                       "segmentation facts only; lexicon not vendored"),
            "pairs": [list(t) for t in pairs],
        }
        HARVEST_PATH.write_text(
            json.dumps(payload, ensure_ascii=False, separators=(",", ":")) + "\n",
            encoding="utf-8")
        print(f"wrote {HARVEST_PATH.relative_to(REPO)}")
        return 0
    if argv[:1] == ["--router-vectors"]:
        # Fast path: only the router parity cases, which depend on
        # voices/registry.json and nothing else. Used after a registry change
        # so the JVM RouterVectorsTest sees the new engine ids immediately.
        write_json(TESTRES / "router_vectors.json", gen_router_vectors())
        print(f"wrote {(TESTRES / 'router_vectors.json').relative_to(REPO)}")
        return 0

    g = g2p_engine()

    # 0) orthography round-trip
    problems = roundtrip_check()
    if problems:
        print("ROUNDTRIP FAILURES:", file=sys.stderr)
        for p in problems:
            print("  " + p, file=sys.stderr)
        return 1
    print(f"roundtrip: {len(ROUNDTRIP_WORDS)} words OK")

    # 1) syllable table
    table = build_table(g)
    print(f"table: {len(table)} syllables")

    # 2) mirror parity on sentences — must be 100% before Kotlin transcription
    failures = []
    for sentence in PARITY_SENTENCES:
        golden = g.convert(sentence, prefer_vi=True)
        mirrored = mirror_phonemize(sentence, table)
        if golden != mirrored:
            failures.append((sentence, golden, mirrored))
    if failures:
        print(f"MIRROR PARITY FAIL: {len(failures)}/{len(PARITY_SENTENCES)}", file=sys.stderr)
        for s, gold, mir in failures[:8]:
            print(f"  text : {s}", file=sys.stderr)
            print(f"  sea  : {gold}", file=sys.stderr)
            print(f"  mirr : {mir}", file=sys.stderr)
        return 1
    print(f"mirror parity: {len(PARITY_SENTENCES)}/{len(PARITY_SENTENCES)} exact")

    # 3) write assets
    ASSETS.mkdir(parents=True, exist_ok=True)
    gz_path = ASSETS / "g2p" / "vi_syllables.json.gz"
    gz_path.parent.mkdir(parents=True, exist_ok=True)
    raw = json.dumps(table, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    with gzip.GzipFile(filename=str(gz_path), mode="wb", mtime=0) as fh:
        fh.write(raw)
    print(f"wrote {gz_path.relative_to(REPO)} ({len(raw)} -> {gz_path.stat().st_size} bytes gz)")

    # sync registry asset (drift-guarded by tests/test_registry.py)
    registry_src = REPO / "voices" / "registry.json"
    registry_dst = ASSETS / "voices" / "registry.json"
    registry_dst.parent.mkdir(parents=True, exist_ok=True)
    registry_dst.write_bytes(registry_src.read_bytes())
    print(f"synced {registry_dst.relative_to(REPO)}")

    # 4) vectors
    write_json(TESTRES / "router_vectors.json", gen_router_vectors())
    write_json(TESTRES / "chunk_vectors.json", gen_chunk_vectors())
    write_json(TESTRES / "g2p_vectors.json", gen_g2p_vectors(g))
    write_json(TESTRES / "normalizer_vectors.json", gen_normalizer_vectors())

    # 5) pronunciation sync + golden expansion vectors (Kotlin Pronunciation)
    from scripts.vi_text import expand_pronunciation, split_languages

    pron_src = REPO / "voices" / "pronunciation_dict.json"
    pron_bytes = pron_src.read_bytes()
    pron_dst = ASSETS / "pronunciation.json"
    pron_dst.write_bytes(pron_bytes)
    import hashlib
    assets_manifest_entry = {
        "bytes": len(pron_bytes),
        "sha256": hashlib.sha256(pron_bytes).hexdigest(),
    }
    print(f"synced {pron_dst.relative_to(REPO)} {assets_manifest_entry}")

    pron_doc = json.loads(pron_bytes.decode("utf-8"))
    if pron_doc.get("schema") != "vinext-voice.pron/1":
        raise SystemExit(f"bad pron schema: {pron_doc.get('schema')!r}")
    pron = pron_doc["entries"]  # term -> expansion (str values)
    pron_cases = []
    for term, out in sorted(pron.items()):
        for sample in (f"HP là {term} thử", f"{term}!", f"x{term}"):
            pron_cases.append({"in": sample, "out": expand_pronunciation(sample),
                               "term": term, "expect_out": out,
                               "pitfalls": [], "gaps": []})
    for case in PARITY_SENTENCES[:8]:
        pron_cases.append({"in": case, "out": expand_pronunciation(case)})
    write_json(TESTRES / "pronunciation_vectors.json", pron_cases)

    # 6) language segmentation vectors (expected spans from PYTHON — the
    #    Kotlin twin must match byte-for-byte)
    langseg_texts = [
        "Xin chào HP và skill của senpai đã dùng",
        "こんにちは hello xin chào 你好 world",
        "Mình thích anime Attack on Titan và đọc manga mỗi tối",
        "100% emoji 🎉 và [cười] tag vẫn chạy",
        "Đường đi Hà Nội đến Huế dài 670km",
        "  khoảng trắng   và ,;: dấu câu ",
        "TOKYO は sunny rồi Hanoi mưa",
        "MRS. Robinson đi vào cửa hàng 24h",
    ]
    import unicodedata
    langseg = []
    for t in langseg_texts:
        spans = split_languages(t)  # List[(lang, chunk)] — python API
        joined = "".join(chunk for _, chunk in spans)
        expect_join = unicodedata.normalize("NFC", t)
        assert joined == expect_join, f"langseg join failed: {joined!r} != {expect_join!r}"
        langseg.append({"in": t, "spans": [
            {"lang": lang, "text": chunk} for lang, chunk in spans]})
    write_json(TESTRES / "langseg_vectors.json", langseg)

    # 7) emoji/kaomoji preprocessor vectors (expected output straight from
    #    the PYTHON reference — Kotlin Chunker.preprocess must match)
    from scripts.vi_text import prepare_text

    emoji_texts = [
        "😂🤣 HP là boss 😭 (╯°□°）╯︵ ┻━┻ ***===~~~ skill",
        "😂🤣😭💢",
        "\n😂🤣😭💢\n(╯°□°）╯︵ ┻━┻\n***===~~~\n",
        "Chương 1: Ngày đẹp trời 🌸 --- a === b",
        "Được [cười] thật sự luôn",
        "😭😭😭 (╯°□°）╯︵ ┻━┻",
        "Xin chào 👋🏽 bạn ơi 1️⃣2️⃣3️⃣ nhé",
        "T_T haha O_O \u2600\u263A done",
        "Đường ***===~~~ Hà Nội ~~~ Huế --- 670km",
        "😍❤️🌹 hoa hồng đẹp (\u00af\\_(\u30c4)_/\u00af)",
    ]
    emoji_cases = []
    for t in emoji_texts:
        out, speakable = prepare_text(t)
        emoji_cases.append({"in": t, "out": out, "speakable": speakable})
    write_json(TESTRES / "emoji_vectors.json", emoji_cases)
    print(f"wrote vectors -> {TESTRES.relative_to(REPO)} "
          f"(+pron {len(pron_cases)}, +langseg {len(langseg)}, "
          f"+emoji {len(emoji_cases)})")

    print("done.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
