#!/usr/bin/env python3
"""Generate the 6 Universe Voice Packs (lightweight DSP seeds, no weights).

Each pack is a few-KB JSON of PRESENTATION seeds: a display name,
demographics, a real base voice from voices/registry.json, and a DSP seed
(pitch/speed/brightness/reverb/radio) clamped to voice_fx.SAFE_DSP_LIMITS.
No .wav, no model weights — the audio is produced at runtime by applying
`voice_fx.apply_dsp_seed` on top of the base engine output.

Packs (320 seeds total, >=300 requirement):
  pack_1  Đời Thường & Kể Chuyện        52 (vieneu vi bases)
  pack_2  Thế Giới Anime & Light Novel  52 (vieneu vi bases, anime styles)
  pack_3  Tiên Hiệp & Huyền Huyễn       52 (vieneu vi bases, cave reverb)
  pack_4  Khoa Học Viễn Tưởng & Hệ Thống 32 (vieneu nano bases, radio tinge)
  pack_5  Quái Vật, Linh Thú & Phi Nhân 32 (vieneu vi bases, deep+reverb)
  pack_6  Đa Vũ Trụ Quốc Tế            100 (54 official Kokoro bases in
        identity form + 46 deterministic vector hybrids)

Determinism: golden-ratio parameter spreading, fixed name pools, no RNG —
re-running this script reproduces byte-identical packs (tests enforce it).
Licenses: pack JSONs are MIT (this repo); base voices keep their own
Apache-2.0 (VieNeu/Kokoro) — asserted against the registry below.
"""
from __future__ import annotations

import json
import sys
from pathlib import Path
from typing import Dict, List

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO))

from scripts.voice_fx import SAFE_DSP_LIMITS  # noqa: E402

REGISTRY_PATH = REPO / "voices" / "registry.json"
PACKS_DIR = REPO / "voices" / "packs"
SCHEMA = "vinext-voice.pack/1"
GOLDEN = 0.6180339887498949

PROFILES: Dict[str, Dict[str, object]] = {
    "pack_daily": dict(
        title="Đời Thường & Kể Chuyện",
        pitch=(-0.8, 1.4), speed=(0.96, 1.07),
        bright=(-0.8, 1.8), reverb=(0.0, 0.10), radio_every=0,
    ),
    "pack_anime": dict(
        title="Thế Giới Anime & Light Novel",
        pitch=(0.6, 2.6), speed=(1.00, 1.10),
        bright=(0.5, 2.5), reverb=(0.0, 0.12), radio_every=0,
    ),
    "pack_xianxia": dict(
        title="Tiên Hiệp & Huyền Huyễn",
        pitch=(-3.6, -1.2), speed=(0.88, 0.98),
        bright=(-2.0, 0.0), reverb=(0.26, 0.45), radio_every=0,
    ),
    "pack_system": dict(
        title="Khoa Học Viễn Tưởng & Hệ Thống",
        pitch=(-0.4, 0.6), speed=(0.98, 1.06),
        bright=(-1.5, 3.0), reverb=(0.0, 0.08), radio_every=3,
    ),
    "pack_monster": dict(
        title="Quái Vật, Linh Thú & Phi Nhân Loại",
        pitch=(-4.8, -2.2), speed=(0.85, 0.96),
        bright=(-3.0, 0.5), reverb=(0.20, 0.42), radio_every=4,
    ),
    "pack_intl": dict(
        title="Đa Vũ Trụ Quốc Tế",
        pitch=(-1.6, 1.8), speed=(0.95, 1.08),
        bright=(-1.2, 2.0), reverb=(0.0, 0.15), radio_every=0,
    ),
}

PACK_ORDER = [
    ("pack_1", "pack_daily", 52),
    ("pack_2", "pack_anime", 52),
    ("pack_3", "pack_xianxia", 52),
    ("pack_4", "pack_system", 32),
    ("pack_5", "pack_monster", 32),
    ("pack_6", "pack_intl", 100),
]

DAILY_GIVEN = [
    "An", "Minh", "Hoàng", "Thu", "Bảo", "Linh", "Nam", "Nga",
    "Tuấn", "Hà", "Khánh", "Trang", "Sơn", "Mai", "Duy", "Phương",
    "Khoa", "Thanh", "Vy", "Hùng", "Ngọc", "Long", "Trúc", "Đức",
]
DAILY_SUR = ["Nam", "Bắc", "Trung", "Giang", "Sơn", "Hạ", "Thành", "Phúc"]
DAILY_STYLES = [
    "kể chuyện đời thường", "bản tin sáng", "podcast nhẹ nhàng",
    "đọc sách tâm lý", "thuyết minh du lịch",
]

ANIME_GIVEN = [
    "Hikari", "Yuki", "Sakura", "Akira", "Ren", "Kaito", "Mei", "Rei",
    "Rin", "Haru", "Sora", "Nana", "Yuma", "Aoi", "Hina", "Koharu",
    "Shinji", "Takumi", "Misaki", "Riko", "Daiki", "Emi", "Jun", "Saya",
]
ANIME_ARCHETYPES = [
    "Loli dễ thương", "Tsundere", "Onee-san dịu dàng", "Băng sơn mỹ nhân",
    "Nam chính lạnh lùng", "Tiểu thư kiêu kỳ", "Nữ phụ ấm áp",
    "Thiếu niên nhiệt huyết",
]

XIANXIA_SUR = ["Lăng", "Tiêu", "Tuyết", "Bạch", "Cố", "Mục", "Tần", "Hạ"]
XIANXIA_GIVEN = [
    "Thiên", "Viêm", "Vãn Ninh", "Ương", "Duật", "Huyền", "Châu", "Kiếm",
]
XIANXIA_STYLES = [
    "lão tổ trầm khàn", "ma tôn", "kiếm tiên", "tiểu sư muội",
    "người kể tiên hiệp",
]

SYSTEM_CORES = ["Alpha", "Beta", "Gamma", "Delta", "Epsilon", "Zeta", "Eta", "Theta"]
SYSTEM_NUMS = ["-01", "-07", "-09", "-12"]
SYSTEM_STYLES = ["giọng Hệ Thống", "AI tàu vũ trụ", "trợ lý robot"]

MONSTER_SPECIES = [
    "Rồng Cổ Đại", "Tinh Linh", "Ác Quỷ", "Hồn Ma",
    "Linh Thú", "Thủy Quái", "Sói Lửa", "Băng Phượng",
]
MONSTER_EPITHETS = ["Vô Địch", "Thiết Huyết", "Vong Linh", "Thần Điện"]
MONSTER_STYLES = ["quái vật gầm", "linh thú cổ", "hồn ma thì thầm"]

INTL_HYBRID_SUFFIX = ["Ấm", "Trầm", "Sáng", "Êm", "Sắc"]
AGE_BANDS = ["teens", "20s", "30s", "40s", "senior"]


def _t(i: int) -> float:
    """Deterministic golden-ratio spread in [0, 1)."""
    return (i * GOLDEN) % 1.0


def _lerp(rng: tuple, t: float) -> float:
    lo, hi = rng
    return round(lo + (hi - lo) * t, 3)


def _slug(text: str) -> str:
    out = []
    for ch in text.lower():
        out.append(ch if ch.isalnum() else "_")
    slug = "".join(out)
    while "__" in slug:
        slug = slug.replace("__", "_")
    return slug.strip("_")


def _load_registry() -> dict:
    with open(REGISTRY_PATH, encoding="utf-8") as fh:
        return json.load(fh)


def _base_index(registry: dict, engines: tuple) -> List[dict]:
    return [
        v for v in registry["voices"] if v["engine"] in engines
    ]


def _dsp(profile: Dict[str, object], i: int, count: int) -> dict:
    t = _t(i + 1)
    radio_every = int(profile.get("radio_every", 0))
    return {
        "pitch_st": _lerp(profile["pitch"], t),  # type: ignore[arg-type]
        "speed": _lerp(profile["speed"], t),  # type: ignore[arg-type]
        "brightness_db": _lerp(profile["bright"], t),  # type: ignore[arg-type]
        "reverb_mix": _lerp(profile["reverb"], t),  # type: ignore[arg-type]
        "radio": bool(radio_every and i % radio_every == 0),
    }


def _identity_dsp() -> dict:
    return {
        "pitch_st": 0.0, "speed": 1.0, "brightness_db": 0.0,
        "reverb_mix": 0.0, "radio": False,
    }


def _voice(
    vid: str, name: str, style: str, base: dict, dsp: dict, age: str,
) -> dict:
    # Cross-check against the registry: presentation metadata MUST agree
    # with the real base voice (no invented genders/languages).
    assert base["gender"] in ("male", "female"), base
    return {
        "id": vid,
        "name": name,
        "lang": base["lang"],
        "gender": base["gender"],
        "age": age,
        "style": style,
        "engine": base["engine"],
        "base_voice": base["voice"],
        "dsp": dsp,
    }


def _unique_combos(left: List[str], right: List[str], count: int) -> List[tuple]:
    combos: List[tuple] = []
    seen = set()
    for i in range(len(left) * len(right) * 2):
        a = left[i % len(left)]
        b = right[(i // len(left) + i) % len(right)]
        key = (a, b)
        if key in seen:
            continue
        seen.add(key)
        combos.append((a, b))
        if len(combos) >= count:
            break
    assert len(combos) >= count, "name pool too small"
    return combos[:count]


def build_pack(
    file_id: str, pack_id: str, count: int, registry: dict,
) -> dict:
    profile = PROFILES[pack_id]

    if pack_id == "pack_intl":
        bases = _base_index(registry, ("kokoro",))
        assert len(bases) == 54, len(bases)
        voices = []
        for i in range(count):
            base = bases[i % len(bases)]
            pure = i < len(bases)
            if pure:
                name = base.get("name") or base["voice"]
                dsp = _identity_dsp()
                style = "Kokoro gốc (identity)"
                suffix = ""
            else:
                suffix = f" ({INTL_HYBRID_SUFFIX[(i // len(bases)) % len(INTL_HYBRID_SUFFIX)]})"
                dsp = _dsp(profile, i, count)
                style = "Kokoro lai vector DSP"
                name = (base.get("name") or base["voice"]) + suffix
            vid = f"{pack_id}_{_slug(str(base['voice']))}_{i:03d}"
            voices.append(
                _voice(vid, name, style, base, dsp, AGE_BANDS[i % len(AGE_BANDS)]),
            )
            voices[-1]["hybrid"] = not pure
        return _pack_doc(file_id, pack_id, count, registry, voices, ("kokoro",))

    if pack_id == "pack_daily":
        combos = _unique_combos(DAILY_GIVEN, DAILY_SUR, count)
        bases = _base_index(registry, ("vieneu-turbo", "vieneu-nano"))
        styles = DAILY_STYLES
    elif pack_id == "pack_anime":
        combos = _unique_combos(ANIME_GIVEN, ANIME_ARCHETYPES, count)
        bases = _base_index(registry, ("vieneu-turbo", "vieneu-nano"))
        styles = None
    elif pack_id == "pack_xianxia":
        combos = _unique_combos(XIANXIA_SUR, XIANXIA_GIVEN, count)
        bases = _base_index(registry, ("vieneu-turbo", "vieneu-nano"))
        styles = XIANXIA_STYLES
    elif pack_id == "pack_system":
        combos = _unique_combos(SYSTEM_CORES, SYSTEM_NUMS, count)
        bases = _base_index(registry, ("vieneu-nano",))
        styles = SYSTEM_STYLES
    elif pack_id == "pack_monster":
        combos = _unique_combos(MONSTER_SPECIES, MONSTER_EPITHETS, count)
        bases = _base_index(registry, ("vieneu-turbo", "vieneu-nano"))
        styles = MONSTER_STYLES
    else:  # pragma: no cover - guarded by PACK_ORDER
        raise ValueError(pack_id)

    voices = []
    for i in range(count):
        a, b = combos[i]
        base = bases[i % len(bases)]
        if pack_id == "pack_daily":
            name, style = f"{a} {b}", styles[i % len(styles)]  # type: ignore[index]
        elif pack_id == "pack_anime":
            name, style = a, b
        elif pack_id == "pack_xianxia":
            name, style = f"{a} {b}", styles[i % len(styles)]  # type: ignore[index]
        elif pack_id == "pack_system":
            name, style = f"Hệ Thống {a}{b}", styles[i % len(styles)]  # type: ignore[index]
        else:
            name, style = f"{a} {b}", styles[i % len(styles)]  # type: ignore[index]
        vid = f"{pack_id}_{_slug(name)}_{i:03d}"
        voices.append(
            _voice(
                vid, name, style, base, _dsp(profile, i, count),
                AGE_BANDS[i % len(AGE_BANDS)],
            ),
        )

    engines = tuple(sorted({v["engine"] for v in voices}))
    return _pack_doc(file_id, pack_id, count, registry, voices, engines)


def _pack_doc(
    file_id: str, pack_id: str, count: int, registry: dict,
    voices: List[dict], engines: tuple,
) -> dict:
    assert len(voices) == count, (len(voices), count)
    ids = [v["id"] for v in voices]
    assert len(ids) == len(set(ids)), f"duplicate ids in {pack_id}"
    # licenses: every base engine must be allow-listed (MIT/Apache-2.0)
    for eng in engines:
        lic = registry["engines"][eng]["license"]
        assert lic in ("Apache-2.0", "MIT"), (eng, lic)
    # dsp seeds inside SAFE_DSP_LIMITS
    for v in voices:
        for key, (lo, hi) in SAFE_DSP_LIMITS.items():
            val = float(v["dsp"][key])
            assert lo <= val <= hi, (v["id"], key, val)
    return {
        "schema": SCHEMA,
        "id": pack_id,
        "file": f"{file_id}.json",
        "title": PROFILES[pack_id]["title"],
        "license": "MIT",  # seed metadata authored in this repo
        "source": (
            "MIT DSP seeds (this repo) applied on top of Apache-2.0 base "
            "voices; no weights and no audio bundled"
        ),
        "base_engines": list(engines),
        "count": count,
        "voices": voices,
    }


def main(argv: List[str] | None = None) -> int:
    registry = _load_registry()
    PACKS_DIR.mkdir(parents=True, exist_ok=True)
    total = 0
    index = []
    for file_id, pack_id, count in PACK_ORDER:
        doc = build_pack(file_id, pack_id, count, registry)
        out = PACKS_DIR / f"{file_id}.json"
        with open(out, "w", encoding="utf-8") as fh:
            json.dump(doc, fh, ensure_ascii=False, indent=1, sort_keys=False)
            fh.write("\n")
        size = out.stat().st_size
        total += doc["count"]
        index.append({
            "id": pack_id,
            "file": f"voices/packs/{file_id}.json",
            "title": doc["title"],
            "count": doc["count"],
            "license": "MIT",
        })
        print(f"wrote {out.relative_to(REPO)} ({doc['count']} voices, {size} B)")
    print(f"total: {total} seeds across {len(PACK_ORDER)} packs")
    assert total >= 300, total
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
