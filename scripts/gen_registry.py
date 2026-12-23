#!/usr/bin/env python3
"""Generate voices/registry.json from engine metadata sources.

Sources
-------
vieneu : the bundled ``voices_v3_*.json`` assets shipped inside the ``vieneu``
         package (installed), or an unpacked wheel via ``--vieneu-src``.
         Fully offline — the same data the engine itself loads.
kokoro : live listing of ``hexgrad/Kokoro-82M`` ``voices/*.pt`` via
         huggingface_hub when reachable; otherwise the bundled factual
         reference ``voices/ref_kokoro_voices.json`` (41 Kokoro v1.0 voices;
         provenance recorded inside that file).

Output is deterministic — no timestamps, stable (engine, id) ordering — so
tests/test_registry.py can guard it in CI.

Usage
-----
    python scripts/gen_registry.py                  # vieneu bundled + kokoro live
    python scripts/gen_registry.py --offline        # bundled sources only
    python scripts/gen_registry.py --vieneu-src PATH [--out PATH]
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional

REPO = Path(__file__).resolve().parents[1]
DEFAULT_OUT = REPO / "voices" / "registry.json"
KOKORO_REF = REPO / "voices" / "ref_kokoro_voices.json"
KOKORO_REPO = "hexgrad/Kokoro-82M"

VIENEU_LICENSE = "Apache-2.0"
KOKORO_LICENSE = "Apache-2.0"

VIENEU_ENGINES: Dict[str, Dict[str, Any]] = {
    "vieneu-nano": {
        "package": "vieneu",
        "mode": "v3nano",
        "repo": "pnnbao-ump/VieNeu-TTS-v3-Nano",
        "license": VIENEU_LICENSE,
        "sample_rate": 24000,
        "asset": "voices_v3_nano.json",
    },
    "vieneu-turbo": {
        "package": "vieneu",
        "mode": "v3turbo",
        "repo": "pnnbao-ump/VieNeu-TTS-v3-Turbo",
        "codec_repo": "OpenMOSS-Team/MOSS-Audio-Tokenizer-Nano",
        "license": VIENEU_LICENSE,
        "sample_rate": 48000,
        "asset": "voices_v3_turbo.json",
    },
}

KOKORO_ENGINE = {
    "package": "kokoro",
    "repo": KOKORO_REPO,
    "license": KOKORO_LICENSE,
    "sample_rate": 24000,
}

# Kokoro voice-id prefix -> BCP-47-ish tag. First char = language code of the
# KPipeline lang scheme, second char = gender (f/m). Verified against
# kokoro/pipeline.py LANG_CODES (a,b,e,f,h,i,p,j,z).
KOKORO_LANG = {
    "a": "en-US",
    "b": "en-GB",
    "e": "es",
    "f": "fr",
    "h": "hi",
    "i": "it",
    "p": "pt-BR",
    "j": "ja",
    "z": "zh",
}

LANG_LABELS = {
    "en-US": "English (US)",
    "en-GB": "English (GB)",
    "es": "Spanish",
    "fr": "French",
    "hi": "Hindi",
    "it": "Italian",
    "pt-BR": "Portuguese (BR)",
    "ja": "Japanese",
    "zh": "Mandarin",
}

_REGIONS = {"bac", "trung", "nam"}
_GENDERS_VI = {"nam": "male", "nu": "female"}
# Description style phrases -> engine style codes (matches vieneu style field).
_STYLE_TEXT = {
    "phong cach tu nhien": "tu_nhien",
    "giong doc tu nhien": "tu_nhien",
    "phong cach ke chuyen": "doc_truyen",
    "phong cach doc truyen": "doc_truyen",
    "phong cach tin tuc": "tin_tuc",
}


def _fold(value: str) -> str:
    import unicodedata

    # đ (U+0111) has no canonical decomposition — map it explicitly, otherwise
    # 'đọc' folds to 'đoc' and never matches a 'doc' key.
    lowered = value.lower().replace("đ", "d")
    return "".join(
        ch for ch in unicodedata.normalize("NFD", lowered)
        if not unicodedata.combining(ch)
    ).strip()


def _resolve_vieneu_assets(src: Optional[str]) -> Path:
    """Locate the vieneu assets dir from an installed package or unpacked wheel."""
    if src:
        base = Path(src)
        for cand in (base / "vieneu" / "assets", base / "assets"):
            if cand.is_dir():
                return cand
        raise FileNotFoundError(
            f"no vieneu assets under {base} (looked for 'vieneu/assets' and 'assets')"
        )
    import vieneu  # installed package

    assets = Path(vieneu.__file__).resolve().parent / "assets"
    if not assets.is_dir():
        raise FileNotFoundError(f"installed vieneu has no assets dir: {assets}")
    return assets


def _parse_vieneu_description(description: str):
    """'Nữ · Bắc · Phong cách tự nhiên' -> (gender, region, style_text)."""
    parts = [p.strip() for p in description.split("·")]
    gender = _GENDERS_VI.get(_fold(parts[0])) if parts else None
    region = None
    style_text = None
    if len(parts) >= 3:
        region = _fold(parts[1]) if _fold(parts[1]) in _REGIONS else None
        style_text = parts[2]
    elif len(parts) == 2:
        maybe_region = _fold(parts[1])
        if maybe_region in _REGIONS:
            region = maybe_region
        else:
            style_text = parts[1]
    style = _STYLE_TEXT.get(_fold(style_text)) if style_text else None
    return gender, region, style


def build_vieneu_entries(assets: Path) -> Dict[str, Dict[str, Any]]:
    """Return {engine_key: {default_voice, entries: [...]}}."""
    out: Dict[str, Dict[str, Any]] = {}
    for engine_key, meta in VIENEU_ENGINES.items():
        asset_path = assets / meta["asset"]
        with open(asset_path, encoding="utf-8") as fh:
            asset = json.load(fh)
        entries: List[Dict[str, Any]] = []
        for name, preset in asset.get("presets", {}).items():
            description = str(preset.get("description", ""))

            def _str_field(key: str) -> Optional[str]:
                # The nano asset stores a style *vector* under "style" — only a
                # plain string is a usable code; vectors fall back to parsing.
                value = preset.get(key)
                return value if isinstance(value, str) and value else None

            gender = _str_field("gender")
            region = _str_field("region")
            style = _str_field("style")
            parsed_gender, parsed_region, parsed_style = _parse_vieneu_description(description)
            gender = gender or parsed_gender
            region = _fold(region) if region else parsed_region
            style = style or parsed_style
            if gender not in ("male", "female"):
                raise ValueError(f"{engine_key}/{name}: cannot determine gender from {description!r}")
            if region is not None and region not in _REGIONS:
                raise ValueError(f"{engine_key}/{name}: bad region {region!r}")
            entry: Dict[str, Any] = {
                "id": f"{engine_key}:{name}",
                "engine": engine_key,
                "name": name,
                "voice": name,
                "lang": "vi",
                "gender": gender,
                "region": region,
                "style": style,
                "age": None,
                "license": VIENEU_LICENSE,
                "description": description,
            }
            if isinstance(preset.get("featured"), int):
                entry["featured"] = preset["featured"]
            entries.append(entry)
        if not entries:
            raise ValueError(f"{engine_key}: no presets in {asset_path}")
        out[engine_key] = {
            "default_voice": asset.get("default_voice") or entries[0]["name"],
            "entries": entries,
        }
    return out


def _load_kokoro_ref(path: Path) -> Dict[str, Any]:
    with open(path, encoding="utf-8") as fh:
        return json.load(fh)


def _discover_kokoro_ids(offline: bool) -> Optional[List[str]]:
    """Live HF listing of voices/*.pt; None when unreachable (offline fallback)."""
    if offline:
        return None
    try:
        from huggingface_hub import list_repo_files

        files = list_repo_files(KOKORO_REPO)
    except Exception as exc:  # network, hub outage, missing dep — fall back
        print(f"[gen_registry] HF unreachable ({type(exc).__name__}): "
              f"using bundled kokoro reference only", file=sys.stderr)
        return None
    ids = sorted({
        m.group(1)
        for f in files
        if (m := re.fullmatch(r"voices/([A-Za-z0-9_]+)\.pt", f))
    })
    return ids or None


def build_kokoro_entries(ref: Dict[str, Any], offline: bool) -> Dict[str, Any]:
    live_ids = _discover_kokoro_ids(offline)
    ref_voices: Dict[str, Any] = ref.get("voices", {})
    if live_ids is not None:
        ids = live_ids
        source = "hf-listing"
    else:
        ids = sorted(ref_voices)
        source = "reference"
        print(f"[gen_registry] kokoro: {len(ids)} voices from bundled reference "
              f"(run without --offline on a networked machine to validate/extend "
              f"against {KOKORO_REPO})", file=sys.stderr)

    entries: List[Dict[str, Any]] = []
    for voice_id in ids:
        prefix = voice_id.split("_", 1)[0]
        if len(prefix) < 2 or prefix[0] not in KOKORO_LANG:
            # Unknown prefix (future kokoro releases): keep it visible but
            # marked with an honest lang rather than guessing.
            lang = "und"
            gender = "female" if len(prefix) > 1 and prefix[1] == "f" else "male"
        else:
            lang = KOKORO_LANG[prefix[0]]
            gender = "female" if prefix[1] == "f" else "male"
        ref_entry = ref_voices.get(voice_id, {})
        name = ref_entry.get("name") or voice_id.split("_", 1)[-1].replace("_", " ").title()
        if ref_entry.get("lang"):
            lang = ref_entry["lang"]
        if ref_entry.get("gender") in ("female", "male"):
            gender = ref_entry["gender"]
        entries.append({
            "id": f"kokoro:{voice_id}",
            "engine": "kokoro",
            "name": name,
            "voice": voice_id,
            "lang": lang,
            "gender": gender,
            "region": None,
            "style": None,
            "age": None,
            "license": KOKORO_LICENSE,
            "description": f"{name} · {LANG_LABELS.get(lang, lang)}",
            "source": source,
        })
    default_en = ref.get("default", {}).get("en", "af_heart")
    return {"default_en": default_en, "entries": entries}


def build_registry(assets: Path, ref: Dict[str, Any], offline: bool) -> Dict[str, Any]:
    vi = build_vieneu_entries(assets)
    kk = build_kokoro_entries(ref, offline=offline)

    engines: Dict[str, Dict[str, Any]] = {"kokoro": dict(KOKORO_ENGINE)}
    for key, meta in VIENEU_ENGINES.items():
        clean = {k: v for k, v in meta.items() if k != "asset"}
        engines[key] = clean
    engines["kokoro"]["default_voice"] = kk["default_en"]
    for key, data in vi.items():
        engines[key]["default_voice"] = data["default_voice"]

    voices: List[Dict[str, Any]] = []
    for data in vi.values():
        voices.extend(data["entries"])
    voices.extend(kk["entries"])
    voices.sort(key=lambda e: (e["engine"], e["id"]))

    turbo_default = vi["vieneu-turbo"]["default_voice"]
    defaults = {
        "vi": f"vieneu-turbo:{turbo_default}",
        "en": f"kokoro:{kk['default_en']}",
    }
    return {
        "schema": "vinext-voice.registry/1",
        "engines": engines,
        "defaults": defaults,
        "voices": voices,
    }


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--vieneu-src", default=None,
                        help="path to installed 'vieneu' package dir or unpacked wheel root")
    parser.add_argument("--kokoro-ref", default=str(KOKORO_REF),
                        help="path to the bundled kokoro voice reference JSON")
    parser.add_argument("--offline", action="store_true",
                        help="skip HuggingFace listing; use bundled sources only")
    parser.add_argument("--out", default=str(DEFAULT_OUT), help="output registry path")
    args = parser.parse_args(argv)

    assets = _resolve_vieneu_assets(args.vieneu_src)
    ref = _load_kokoro_ref(Path(args.kokoro_ref))
    registry = build_registry(assets, ref, offline=args.offline)

    # Universe voice packs (gen_packs.py): tiny index only — the seed
    # bodies stay in voices/packs/*.json so this registry stays small.
    packs_dir = Path(args.out).resolve().parent.parent / "voices" / "packs"
    packs_index = []
    for pack_file in sorted(packs_dir.glob("pack_*.json")):
        with open(pack_file, encoding="utf-8") as fh:
            doc = json.load(fh)
        if doc.get("schema") != "vinext-voice.pack/1":
            raise SystemExit(f"bad pack schema in {pack_file}")
        packs_index.append({
            "id": doc["id"],
            "file": f"voices/packs/{pack_file.name}",
            "title": doc["title"],
            "count": doc["count"],
            "license": doc["license"],
        })
    if packs_index:
        registry["packs"] = packs_index

    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    with open(out_path, "w", encoding="utf-8") as fh:
        json.dump(registry, fh, ensure_ascii=False, indent=2)
        fh.write("\n")

    counts: Dict[str, int] = {}
    for entry in registry["voices"]:
        counts[entry["engine"]] = counts.get(entry["engine"], 0) + 1
    print(f"wrote {out_path} ({len(registry['voices'])} voices: {counts})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
