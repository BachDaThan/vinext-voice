#!/usr/bin/env python3
"""Generate the 14 voice packs: 1000 DSP seeds, no weights and no audio.

A pack is a small JSON of seeds: a display name, a real base voice of
voices/registry.json and a colouring (pitch, speed, brightness, reverb, radio)
inside voice_fx.SAFE_DSP_LIMITS. The audio is made at runtime by applying the
seed to what the base voice says.

There are only 90 base voices, so what makes 1000 seeds worth having is that
two seeds of the same speaker do not sound alike. Every archetype ("lão tổ
trầm khàn", "loli dễ thương", ...) names who may play it and the box its
colouring must stay in; within the box a seed is put as far as possible from
all other seeds of that speaker, in any pack, and from the untouched voice.
`--compare` measures that choice against two cheaper ones (docs/VOICE_FX.md).

No RNG: running this again gives byte-identical files (tests enforce it). It
also refreshes the pack index of registry.json and the app's copy of it.
Pack JSONs are MIT; the base voices are Apache-2.0, checked below.
"""
from __future__ import annotations

import json
import sys
from pathlib import Path
from typing import Dict, List, NamedTuple, Optional, Sequence, Tuple

import numpy as np

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO))

from scripts.voice_fx import SAFE_DSP_LIMITS  # noqa: E402

REGISTRY_PATH = REPO / "voices" / "registry.json"
APP_REGISTRY_PATH = REPO / "android/app/src/main/assets/voices/registry.json"
PACKS_DIR = REPO / "voices" / "packs"
SCHEMA = "vinext-voice.pack/1"

AXES = ("pitch_st", "speed", "brightness_db", "reverb_mix")
#: One unit on each axis is a difference one can just hear in running speech
#: (rounded up from the usual just-noticeable differences). Radio is a
#: different kind of sound altogether.
UNIT = np.array([0.5, 0.04, 1.5, 0.08])
RADIO_UNITS = 3.0
CANDIDATES = 512
IDENTITY = (0.0, 1.0, 0.0, 0.0)

Range = Tuple[float, float]


class Archetype(NamedTuple):
    style: str
    gender: Optional[str]           # None: either
    age: str
    pitch: Range
    speed: Range
    bright: Range
    reverb: Range = (0.0, 0.08)
    radio: bool = False
    base_style: Optional[str] = None  # only speakers recorded in this style


class Pack(NamedTuple):
    id: str
    title: str
    genre: str                      # the filter chip in the app
    count: int
    names: Dict[str, Tuple[Sequence[str], Sequence[str]]]  # per gender: first x second part
    archetypes: Sequence[Archetype]
    langs: Tuple[str, ...] = ("vi",)
    regions: Optional[Tuple[str, ...]] = None


M, F = "male", "female"
A = Archetype

HO = ("Nguyễn", "Trần", "Lê", "Phạm", "Vũ", "Đỗ", "Bùi", "Đặng", "Ngô", "Hồ", "Dương", "Phan")
NAM = ("Minh", "Hoàng", "Bảo", "Tuấn", "Khánh", "Sơn", "Duy", "Khoa", "Hùng", "Long", "Kiên", "Quang", "Huy")
NU = ("Thu", "Linh", "Nga", "Hà", "Trang", "Mai", "Phương", "Vy", "Ngọc", "Hương", "Lan", "Thảo", "Yến")
VIET = {M: (HO, NAM), F: (HO, NU)}
HOSTS = {
    M: (("Cao", "Đinh", "Lâm", "Trịnh", "Đoàn", "Mai", "Tạ"), ("Đăng Khoa", "Quốc Việt", "Thành Trung", "Anh Dũng", "Trọng Nhân", "Gia Bảo")),
    F: (("Cao", "Đinh", "Lâm", "Trịnh", "Đoàn", "Mai", "Tạ"), ("Khánh Linh", "Thùy Dung", "Hoài Anh", "Bích Ngọc", "Diệu Thúy", "Minh Châu")),
}
SOUTH = {
    M: (("Hai", "Ba", "Tư", "Năm", "Sáu", "Bảy", "Út"), ("Lúa", "Đờn", "Ghe", "Rạng", "Phước", "Lộc", "Thạnh", "Hậu")),
    F: (("Hai", "Ba", "Tư", "Năm", "Sáu", "Bảy", "Út"), ("Sen", "Thắm", "Diễm", "Mận", "Bưởi", "Hường", "Xuyến", "Trầm")),
}
JP_FAMILY = ("Aoki", "Kurosawa", "Hoshino", "Mizuki", "Shirakawa", "Fujimoto", "Tachibana")
ANIME_F = {F: (JP_FAMILY, ("Hikari", "Yuki", "Sakura", "Mei", "Rin", "Nana", "Hina", "Koharu", "Misaki", "Riko", "Emi", "Saya", "Momo"))}
QUEEN_F = {F: (("Lãnh", "Bạch", "Mộ Dung", "Thượng Quan", "Tô", "Hạ", "Diệp"),
               ("Nguyệt", "Sương", "Băng Tâm", "Uyển", "Tuyết Kỳ", "Vô Song", "Thanh Ca", "Nhược Lan", "Tử Yên", "Lưu Ly", "Kinh Hồng"))}
HERO_M = {M: (("Cố", "Lục", "Hàn", "Kurogane", "Phó", "Kazama", "Tống"),
              ("Akira", "Ren", "Dạ Thần", "Kaito", "Nhất Bạch", "Sora", "Tư Niên", "Haru", "Cảnh Thâm", "Takumi", "Vũ"))}
XIANXIA = {
    M: (("Lăng", "Tiêu", "Huyết", "Bạch", "Cửu U", "Mục", "Tần", "Hắc Phong", "Thương Khung"),
        ("Thiên Tôn", "Viêm Quân", "Lão Tổ", "Ma Tôn", "Huyền Quân", "Chân Nhân", "Tà Hoàng")),
    F: (("U Minh", "Tuyết Sơn", "Hồng Liên", "Tử Hà", "Dao Trì", "Huyễn"),
        ("Thánh Nữ", "Ma Cơ", "Tiên Tử", "Yêu Hậu", "Sư Tổ", "Cung Chủ", "Thần Nữ")),
}
WUXIA = {
    M: (("Độc Cô", "Tây Môn", "Hạ Hầu", "Yến", "Đoàn", "Tiêu", "Mộ Dung"), ("Kiếm", "Phong", "Vô Ưu", "Thập Tam", "Lãng", "Trường Ca", "Bất Phàm")),
    F: (("Đông Phương", "Nhạc", "Liễu", "Mộc", "Triệu", "Hoàng", "Lâm"), ("Uyển Nhi", "Linh Vân", "Như Yên", "Tố Tâm", "Vân La", "Mẫn", "Tử Vi")),
}
SYSTEM = {g: (("Alpha", "Beta", "Gamma", "Delta", "Omega", "Zeta", "Sigma", "Theta"), n)
          for g, n in ((M, ("Zero", "01", "07", "Prime", "X", "Core")), (F, ("Nova", "09", "Iris", "Eve", "12", "Luna")))}
MONSTER = {g: (("Cổ Long", "Thủy Quái", "Sói Lửa", "Ác Quỷ", "Băng Phượng", "Hồ Yêu", "Thạch Nhân", "Bóng Ma"), n)
           for g, n in ((M, ("Thiết Huyết", "Vô Địch", "Viễn Cổ", "Thâm Uyên", "Cuồng Nộ", "Bất Tử")), (F, ("Vong Linh", "Ngàn Năm", "Mê Hoặc", "Sương Đêm", "Bí Ẩn", "Hoang Dã")))}
HORROR = {
    M: (("Thám tử", "Bác sĩ", "Người gác", "Kẻ lạ", "Thầy", "Cai ngục"), ("Khải", "Vĩnh", "Lâm", "Đăng", "Trác", "Quyền", "Uy")),
    F: (("Bà đồng", "Cô giáo", "Y tá", "Góa phụ", "Người vợ", "Nữ cảnh sát"), ("Hạnh", "Liên", "Quế", "Tịnh", "Mỵ", "Loan", "Diệu")),
}
ROMANCE = {
    M: (("Phó", "Lục", "Cố", "Hoắc", "Thẩm", "Giang"), ("Đình Thâm", "Cảnh Nghi", "Dật Trần", "Tư Hàn", "Bắc Thần", "Mặc")),
    F: (("Tô", "Ôn", "Kiều", "Thẩm", "Giang", "An"), ("Niệm", "Noãn", "Vãn", "Tình", "Nhiên", "Hạ Vũ")),
}

COUNTRY = {"en-US": "Mỹ", "en-GB": "Anh", "ja": "Nhật", "zh": "Trung", "es": "Tây Ban Nha",
           "fr": "Pháp", "it": "Ý", "pt-BR": "Brazil", "hi": "Ấn Độ"}

# Colourings an international voice can take; each is one archetype.
INTL = (
    A("kể chuyện trầm ấm", None, "40s", (-3.0, -0.8), (0.88, 0.98), (-3.5, -0.5), (0.02, 0.14)),
    A("trẻ trung tươi sáng", None, "20s", (0.8, 3.0), (1.00, 1.12), (0.8, 4.0), (0.0, 0.08)),
    A("sử thi vang vọng", None, "50s", (-4.2, -1.5), (0.84, 0.95), (-3.0, 0.5), (0.18, 0.38)),
    A("dẫn chương trình", None, "30s", (-1.4, 1.4), (1.03, 1.16), (0.5, 3.5), (0.0, 0.06)),
    A("đài phát thanh cũ", None, "40s", (-2.5, 1.5), (0.92, 1.08), (-2.0, 2.0), (0.0, 0.12), radio=True),
)

PACKS: Sequence[Pack] = (
    Pack("pack_daily", "Đời Thường Miền Bắc", "daily", 80, VIET, (
        A("kể chuyện đời thường", None, "30s", (-1.4, 1.4), (0.94, 1.05), (-2.0, 2.0)),
        A("tâm sự đêm khuya", None, "30s", (-2.4, -0.4), (0.86, 0.96), (-4.0, -1.0), (0.03, 0.14)),
        A("bạn thân hoạt bát", None, "20s", (0.8, 2.8), (1.03, 1.15), (0.8, 3.8)),
        A("ông bà kể chuyện xưa", None, "senior", (-3.2, -1.0), (0.82, 0.92), (-3.5, 0.0), (0.0, 0.10)),
    ), regions=("bac",)),
    Pack("pack_anime", "Loli & Thiếu Nữ Anime", "anime", 72, ANIME_F, (
        A("loli dễ thương", F, "teens", (3.2, 5.6), (1.00, 1.14), (0.5, 4.0)),
        A("thiếu nữ học đường", F, "teens", (1.4, 3.4), (0.98, 1.10), (0.0, 3.5)),
        A("tsundere", F, "teens", (1.6, 3.8), (1.08, 1.20), (1.5, 5.0)),
        A("mèo máy tinh nghịch", F, "teens", (3.6, 6.0), (1.06, 1.22), (-1.5, 3.0), (0.04, 0.16)),
    )),
    Pack("pack_xianxia", "Lão Tổ & Ma Tôn Tiên Hiệp", "xianxia", 80, XIANXIA, (
        A("lão tổ trầm khàn", M, "senior", (-5.6, -3.4), (0.80, 0.90), (-4.5, -1.0), (0.22, 0.44)),
        A("ma tôn bá đạo", M, "40s", (-4.4, -2.0), (0.90, 1.02), (-1.5, 2.5), (0.18, 0.40)),
        A("ma nữ mê hoặc", F, "30s", (-2.8, -0.4), (0.86, 0.98), (-3.0, 1.5), (0.18, 0.40)),
        A("trưởng lão tông môn", M, "50s", (-3.4, -1.0), (0.84, 0.95), (-3.5, 0.5), (0.10, 0.28)),
        A("tiên tử thoát tục", F, "20s", (0.4, 2.6), (0.86, 0.98), (0.5, 4.0), (0.20, 0.42)),
    )),
    Pack("pack_system", "Giọng Hệ Thống & AI", "system", 64, SYSTEM, (
        A("giọng Hệ Thống", None, "20s", (-1.5, 2.0), (1.00, 1.14), (0.0, 4.0), (0.0, 0.10), radio=True),
        A("AI tàu vũ trụ", None, "30s", (-3.0, 0.5), (0.92, 1.04), (0.5, 5.0), (0.10, 0.28)),
        A("trợ lý robot", None, "20s", (1.5, 4.5), (1.04, 1.20), (0.0, 4.5), (0.0, 0.08), radio=True),
        A("thông báo nhiệm vụ", None, "30s", (-0.8, 1.8), (1.05, 1.18), (1.5, 5.5), (0.04, 0.18)),
    )),
    Pack("pack_monster", "Quái Vật & Linh Thú", "monster", 64, MONSTER, (
        A("quái vật gầm", M, "senior", (-6.0, -4.2), (0.80, 0.92), (-5.0, 0.0), (0.20, 0.44)),
        A("linh thú cổ đại", None, "senior", (-4.6, -2.2), (0.82, 0.94), (-3.0, 2.0), (0.24, 0.45)),
        A("yêu tinh the thé", F, "teens", (4.0, 6.0), (1.04, 1.24), (0.0, 5.0), (0.06, 0.24)),
        A("hồn ma thì thầm", None, "30s", (-2.0, 3.0), (0.80, 0.90), (-6.0, -3.0), (0.32, 0.45)),
    )),
    Pack("pack_intl", "Đa Ngôn Ngữ Anh · Nhật · Trung", "intl", 100, {}, INTL,
         langs=("en-US", "en-GB", "ja", "zh")),
    Pack("pack_south", "Đời Thường Trung & Nam", "daily", 72, SOUTH, (
        A("kể chuyện miệt vườn", None, "40s", (-1.8, 1.0), (0.92, 1.03), (-2.0, 1.8)),
        A("tám chuyện rôm rả", None, "20s", (0.8, 3.0), (1.04, 1.17), (0.5, 4.0)),
        A("ru con à ơi", None, "senior", (-2.8, -0.6), (0.81, 0.91), (-3.8, -0.5), (0.03, 0.15)),
        A("rao hàng chợ nổi", None, "30s", (-0.8, 2.0), (0.98, 1.12), (2.0, 5.5), (0.06, 0.18)),
    ), regions=("trung", "nam")),
    Pack("pack_queen", "Ngự Tỷ & Băng Sơn", "anime", 72, QUEEN_F, (
        A("ngự tỷ trầm ấm", F, "30s", (-3.8, -1.6), (0.88, 0.98), (-3.0, 0.5), (0.0, 0.12)),
        A("băng sơn mỹ nhân", F, "20s", (-2.0, 0.2), (0.86, 0.96), (1.0, 5.0), (0.06, 0.22)),
        A("nữ vương kiêu ngạo", F, "30s", (-2.6, -0.4), (0.96, 1.08), (-0.5, 3.5), (0.08, 0.24)),
        A("chị gái dịu dàng", F, "20s", (-0.8, 1.4), (0.90, 1.00), (-3.5, 0.0), (0.0, 0.10)),
    )),
    Pack("pack_hero", "Thiếu Niên & Nam Thần", "anime", 72, HERO_M, (
        A("thiếu niên nhiệt huyết", M, "teens", (1.8, 4.2), (1.04, 1.18), (0.5, 4.5)),
        A("nam thần ấm áp", M, "20s", (-1.4, 1.0), (0.90, 1.01), (-3.0, 0.5), (0.0, 0.10)),
        A("nam chính lạnh lùng", M, "20s", (-3.2, -1.0), (0.92, 1.03), (-1.0, 3.0), (0.02, 0.14)),
        A("cậu bé tinh nghịch", M, "teens", (3.8, 6.0), (1.02, 1.18), (0.0, 4.0)),
    )),
    Pack("pack_horror", "Kinh Dị & Trinh Thám", "horror", 72, HORROR, (
        A("người kể chuyện ma", None, "50s", (-3.4, -1.2), (0.82, 0.92), (-4.5, -1.0), (0.14, 0.32)),
        A("thám tử lạnh lùng", None, "30s", (-2.2, 0.0), (0.94, 1.06), (-1.5, 2.5), (0.0, 0.10)),
        A("kẻ giấu mặt qua điện thoại", None, "40s", (-5.0, -2.0), (0.84, 0.98), (-3.0, 2.0), (0.0, 0.16), radio=True),
        A("nhân chứng run rẩy", None, "20s", (0.6, 3.0), (1.06, 1.20), (-3.0, 1.0), (0.06, 0.22)),
    )),
    Pack("pack_wuxia", "Kiếm Hiệp & Cổ Trang", "wuxia", 72, WUXIA, (
        A("đại hiệp hào sảng", M, "30s", (-2.4, 0.0), (0.95, 1.07), (-1.0, 3.0), (0.08, 0.22)),
        A("nữ hiệp giang hồ", F, "20s", (-0.6, 1.8), (0.98, 1.10), (0.5, 4.0), (0.08, 0.22)),
        A("kiếm khách cô độc", M, "30s", (-3.8, -1.6), (0.84, 0.95), (-4.0, -0.5), (0.06, 0.22)),
        A("quý phi thâm cung", F, "20s", (-1.4, 1.0), (0.84, 0.94), (-1.5, 3.0), (0.12, 0.28)),
        A("người kể chương hồi", None, "senior", (-2.8, -0.4), (0.90, 1.01), (-2.5, 1.0), (0.10, 0.26)),
    )),
    Pack("pack_romance", "Ngôn Tình & Đô Thị", "romance", 64, ROMANCE, (
        A("tổng tài bá đạo", M, "30s", (-3.6, -1.4), (0.88, 0.99), (-2.5, 1.0), (0.0, 0.10)),
        A("nữ chính trong trẻo", F, "20s", (0.4, 2.4), (0.94, 1.05), (0.0, 3.5), (0.0, 0.08)),
        A("bạn trai ngọt ngào", M, "20s", (-0.6, 1.8), (0.92, 1.03), (-2.0, 1.5), (0.0, 0.08)),
        A("nữ phụ sắc sảo", F, "20s", (-1.2, 1.2), (1.06, 1.18), (2.0, 5.5), (0.0, 0.08)),
    )),
    Pack("pack_news", "Tin Tức, Podcast & Sách Nói", "news", 60, HOSTS, (
        A("bản tin thời sự", None, "30s", (-1.2, 1.2), (1.02, 1.14), (0.0, 3.0), (0.0, 0.05), base_style="tin_tuc"),
        A("podcast thư giãn", None, "20s", (-1.8, 0.6), (0.90, 1.00), (-3.0, 0.5), (0.0, 0.08), base_style="tu_nhien"),
        A("sách nói sâu lắng", None, "40s", (-2.6, -0.4), (0.86, 0.96), (-2.5, 1.0), (0.0, 0.08), base_style="doc_truyen"),
        A("thuyết minh phim tài liệu", None, "40s", (-3.0, -0.8), (0.92, 1.03), (0.0, 3.5), (0.04, 0.16)),
    )),
    Pack("pack_world", "Đa Ngôn Ngữ Âu · Ấn · Mỹ Latinh", "intl", 56, {}, INTL,
         langs=("es", "fr", "it", "pt-BR", "hi")),
)

#: (file, pack id, count): the shape the tests and the Kaggle notebook use.
PACK_ORDER = [(f"pack_{n}", p.id, p.count) for n, p in enumerate(PACKS, 1)]


# ------------------------------------------------------------------ seeds

def _spread(n: int, dims: int = len(AXES)) -> np.ndarray:
    """R_d sequence (Kronecker with the d-dimensional golden ratio) in [0, 1)."""
    g = 2.0
    for _ in range(60):
        g = (1.0 + g) ** (1.0 / (dims + 1))
    alpha = np.array([g ** -(k + 1) for k in range(dims)])
    return (0.5 + np.arange(1, n + 1)[:, None] * alpha) % 1.0


def distance(points: np.ndarray, radio: bool, other: Sequence[float], other_radio: bool) -> np.ndarray:
    """How different `points` sound from `other`, in just-noticeable units."""
    d = (points - np.asarray(other)) / UNIT
    return np.sqrt((d * d).sum(axis=-1) + (RADIO_UNITS ** 2 if radio != other_radio else 0.0))


def _box(a: Archetype) -> np.ndarray:
    return np.array([a.pitch, a.speed, a.bright, a.reverb])


def _place(a: Archetype, taken: List[Tuple[Tuple[float, ...], bool]], grid: np.ndarray, how: str, i: int) -> Tuple[float, ...]:
    lo, hi = _box(a).T
    if how == "line":  # what the first six packs did: one number moves all axes
        return tuple(np.round(lo + (hi - lo) * ((i + 1) * 0.6180339887498949 % 1.0), 3).tolist())
    points = np.round(lo + (hi - lo) * grid, 3)
    if how == "sequence":
        return tuple(points[i % len(points)].tolist())
    nearest = np.min([distance(points, a.radio, p, r) for p, r in taken], axis=0)
    return tuple(points[int(np.argmax(nearest))].tolist())


def _slug(text: str) -> str:
    return "_".join("".join(c if c.isalnum() else " " for c in text.lower()).split())


def build_packs(registry: dict, how: str = "farthest") -> List[dict]:
    """All packs. They are built together: a speaker's seeds in one pack keep
    away from his seeds in the packs before it."""
    speakers = registry["voices"]
    taken = {v["id"]: [(IDENTITY, False)] for v in speakers}
    grid = _spread(CANDIDATES)
    docs = []
    for number, pack in enumerate(PACKS, 1):
        voices, name_at = [], {M: 0, F: 0}
        parts: Dict[tuple, int] = {}
        for i in range(pack.count):
            a = pack.archetypes[i % len(pack.archetypes)]
            cast = [v for v in speakers
                    if v["lang"] in pack.langs
                    and (pack.regions is None or v["region"] in pack.regions)
                    and (a.gender is None or v["gender"] == a.gender)
                    and (a.base_style is None or v["style"] == a.base_style)]
            if a.gender is None:  # men and women in turn
                turn = (M, F)[(i // len(pack.archetypes) + i) % 2]
                cast = [v for v in cast if v["gender"] == turn] or cast
            # Not twice in the same part while others are free, then the least used.
            base = min(cast, key=lambda v: (parts.get((v["id"], a.style), 0), len(taken[v["id"]])))
            parts[base["id"], a.style] = parts.get((base["id"], a.style), 0) + 1
            seed = _place(a, taken[base["id"]], grid, how, i)
            taken[base["id"]].append((seed, a.radio))
            if pack.names:
                first, second = pack.names[base["gender"]]
                n = name_at[base["gender"]]
                name_at[base["gender"]] += 1
                assert n < len(first) * len(second), f"{pack.id}: name pool too small"
                # Every pair once, and neighbours in the list share no part.
                row, column = divmod(n, len(first))
                name = f"{first[column]} {second[(row + column) % len(second)]}"
            else:
                again = parts[base["id"], a.style]
                name = f"{base['name']} ({COUNTRY[base['lang']]}) · {a.style}" + (f" {again}" if again > 1 else "")
            voices.append({
                "id": f"{pack.id}_{_slug(name if pack.names else base['voice'])}_{i:03d}",
                "name": name,
                "lang": base["lang"],
                "gender": base["gender"],
                **({"region": base["region"]} if base["region"] else {}),
                "age": a.age,
                "style": a.style,
                "engine": base["engine"],
                "base_voice": base["voice"],
                "dsp": {**dict(zip(AXES, seed)), "radio": a.radio},
            })
        docs.append(_doc(f"pack_{number}.json", pack, voices, registry))
    return docs


def _doc(file: str, pack: Pack, voices: List[dict], registry: dict) -> dict:
    names = [v["name"] for v in voices]
    assert len(set(names)) == len(names), f"{pack.id}: a name twice"
    engines = sorted({v["engine"] for v in voices})
    for engine in engines:
        assert registry["engines"][engine]["license"] in ("Apache-2.0", "MIT"), engine
    for v in voices:
        for key, (lo, hi) in SAFE_DSP_LIMITS.items():
            assert lo <= v["dsp"][key] <= hi, (v["id"], key)
    return {
        "schema": SCHEMA,
        "id": pack.id,
        "file": file,
        "title": pack.title,
        "genre": pack.genre,
        "license": "MIT",
        "source": "MIT DSP seeds (this repo) applied on top of Apache-2.0 base voices; no weights and no audio bundled",
        "base_engines": engines,
        "count": len(voices),
        "voices": voices,
    }


def pack_index(docs: Sequence[dict]) -> List[dict]:
    """What registry.json says about the packs."""
    return [{
        "id": d["id"], "file": f"voices/packs/{d['file']}", "title": d["title"],
        "genre": d["genre"], "count": d["count"], "license": d["license"],
    } for d in docs]


# ---------------------------------------------------------------- measure

def nearest_twins(docs: Sequence[dict]) -> np.ndarray:
    """For every seed: how far the most similar seed of the same speaker is
    (the untouched voice counts), in just-noticeable units."""
    groups: Dict[tuple, list] = {}
    for d in docs:
        for v in d["voices"]:
            p = tuple(v["dsp"][k] for k in AXES)
            groups.setdefault((v["engine"], v["base_voice"]), [(IDENTITY, False)]).append((p, v["dsp"]["radio"]))
    out = []
    for seeds in groups.values():
        for i, (p, r) in enumerate(seeds[1:], 1):
            out.append(min(float(distance(np.asarray(p), r, q, s)) for j, (q, s) in enumerate(seeds) if j != i))
    return np.array(out)


def main(argv: Optional[List[str]] = None) -> int:
    argv = sys.argv[1:] if argv is None else argv
    registry = json.loads(REGISTRY_PATH.read_text(encoding="utf-8"))
    if "--compare" in argv:
        print("closest twin, in just-noticeable units: min / 5th percentile / median / seeds below 1")
        for how in ("line", "sequence", "farthest"):
            d = nearest_twins(build_packs(registry, how))
            print(f"  {how:9s} {d.min():.2f} / {np.percentile(d, 5):.2f} / {np.median(d):.2f} / {(d < 1).sum()}")
        return 0
    docs = build_packs(registry)
    names = [v["name"] for d in docs for v in d["voices"]]
    assert len(set(names)) == len(names), "two packs share a name"
    PACKS_DIR.mkdir(parents=True, exist_ok=True)
    for old in PACKS_DIR.glob("pack_*.json"):
        if old.name not in {d["file"] for d in docs}:
            old.unlink()
    for d in docs:
        out = PACKS_DIR / d["file"]
        out.write_text(json.dumps(d, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
        print(f"wrote {out.relative_to(REPO)}: {d['title']} ({d['count']} voices, {out.stat().st_size} B)")
    registry["packs"] = pack_index(docs)
    text = json.dumps(registry, ensure_ascii=False, indent=2) + "\n"
    REGISTRY_PATH.write_text(text, encoding="utf-8")
    APP_REGISTRY_PATH.write_text(text, encoding="utf-8")
    print(f"total: {sum(d['count'] for d in docs)} seeds in {len(docs)} packs")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
