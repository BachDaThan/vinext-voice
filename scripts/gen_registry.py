#!/usr/bin/env python3
"""Generate voices/registry.json for the Non-Autoregressive engine pair.

Engines
-------
vizipvoice : 33 Vietnamese speakers carried over from the retired
             ``vieneu-turbo``/``vieneu-nano`` engines (36 legacy entries, three
             of them byte-identical duplicates). Every entry keeps its legacy
             ids in ``aliases`` so a stored preference still resolves, and it
             names one of the 30 reference voices shipped inside
             ``BachDaThan/ViZipVoice-ONNX-INT8/voices/`` via ``preset_index``.
             Any of them can be replaced by a 3–8 s clone clip on the device.
piper-vi   : one MIT Vietnamese VITS voice (``vi_VN-vais1000-medium``) used as
             the sub-second fast path for *every* Vietnamese entry
             (``fast_engine`` on each vizipvoice voice); the engine block is
             declared, but it contributes no speakers of its own.
kokoro     : unchanged — the 54 official v1.0 voices from the bundled factual
             reference ``voices/ref_kokoro_voices.json`` (Apache-2.0).

Output is deterministic — no timestamps, stable ordering — so
tests/test_registry.py can guard it in CI.

Usage
-----
    python scripts/gen_registry.py            # bundled sources only (offline)
    python scripts/gen_registry.py --online    # also validate the Kokoro listing
    python scripts/gen_registry.py --out /tmp/registry.json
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
VI_ROSTER = REPO / "voices" / "ref_vizipvoice_voices.json"
KOKORO_REPO = "hexgrad/Kokoro-82M"

VIZIPVOICE_LICENSE = "Apache-2.0"
PIPER_LICENSE = "MIT"
KOKORO_LICENSE = "Apache-2.0"

VIZIPVOICE_ENGINE: Dict[str, Any] = {
    "package": "vizipvoice",
    "repo": "BachDaThan/ViZipVoice-ONNX-INT8",
    "upstream": ["contextboxai/ViZipvoice", "k2-fsa/ZipVoice"],
    "license": VIZIPVOICE_LICENSE,
    "sample_rate": 24000,
    "model_type": "zipvoice-nar",
    "voice_count": 30,
    "clone_seconds": [3, 8],
    "vocoder": "vocos_24khz.onnx",
}

PIPER_ENGINE: Dict[str, Any] = {
    "package": "piper-vi",
    "repo": "rhasspy/piper-voices",
    "license": PIPER_LICENSE,
    "sample_rate": 22050,
    "model_type": "vits",
    "default_voice": "vais1000",
    "model_path": "vi/vi_VN/vais1000/medium/vi_VN-vais1000-medium.onnx",
    "role": "fast_engine",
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


def _load_json(path: Path) -> Dict[str, Any]:
    with open(path, encoding="utf-8") as fh:
        return json.load(fh)


def build_vizipvoice_entries(roster: Dict[str, Any]) -> List[Dict[str, Any]]:
    """One registry entry per Vietnamese speaker of the ViZipVoice roster."""
    if roster.get("schema") != "vinext-voice.vizipvoice/1":
        raise ValueError(f"bad roster schema: {roster.get('schema')!r}")
    entries: List[Dict[str, Any]] = []
    for item in roster["voices"]:
        name = item["name"]
        voice = item["voice"]
        region = item.get("region")
        if region is not None and region not in _REGIONS:
            raise ValueError(f"{name}: bad region {region!r}")
        if item.get("gender") not in ("male", "female"):
            raise ValueError(f"{name}: bad gender {item.get('gender')!r}")
        preset = int(item.get("preset_index", 0))
        if not 0 <= preset < VIZIPVOICE_ENGINE["voice_count"]:
            raise ValueError(f"{name}: preset_index {preset} outside 0..29")
        entry: Dict[str, Any] = {
            "id": f"vizipvoice:{voice}",
            "engine": "vizipvoice",
            "name": name,
            "voice": voice,
            "lang": "vi",
            "gender": item["gender"],
            "region": region,
            "style": item.get("style"),
            "age": item.get("age"),
            "license": VIZIPVOICE_LICENSE,
            "description": item.get("description") or name,
            "preset_index": preset,
            "clone": True,
            "fast_engine": "piper-vi",
            "aliases": list(item.get("aliases", ())),
        }
        if isinstance(item.get("featured"), int):
            entry["featured"] = item["featured"]
        entries.append(entry)
    entries.sort(key=lambda e: e["id"])
    return entries


def _discover_kokoro_ids(online: bool) -> Optional[List[str]]:
    """Live HF listing of voices/*.pt; None when offline/unreachable."""
    if not online:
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


def build_kokoro_entries(ref: Dict[str, Any], online: bool) -> Dict[str, Any]:
    live_ids = _discover_kokoro_ids(online)
    ref_voices: Dict[str, Any] = ref.get("voices", {})
    if live_ids is not None:
        ids = live_ids
        source = "hf-listing"
    else:
        ids = sorted(ref_voices)
        source = "reference"
        print(f"[gen_registry] kokoro: {len(ids)} voices from bundled reference "
              f"(run with --online on a networked machine to validate against "
              f"{KOKORO_REPO})", file=sys.stderr)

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


def build_registry(roster: Dict[str, Any], kokoro_ref: Dict[str, Any],
                   online: bool = False) -> Dict[str, Any]:
    vi = build_vizipvoice_entries(roster)
    kk = build_kokoro_entries(kokoro_ref, online=online)

    engines: Dict[str, Dict[str, Any]] = {
        "kokoro": dict(KOKORO_ENGINE),
        "piper-vi": dict(PIPER_ENGINE),
        "vizipvoice": dict(VIZIPVOICE_ENGINE),
    }
    engines["kokoro"]["default_voice"] = kk["default_en"]
    # The flagship "Adam bựa" is featured #1 in the legacy roster; fall back to
    # the first voice if the roster ever drops it.
    featured = sorted((e for e in vi if "featured" in e), key=lambda e: e["featured"])
    engines["vizipvoice"]["default_voice"] = (
        featured[0]["voice"] if featured else vi[0]["voice"]
    )

    voices: List[Dict[str, Any]] = list(vi) + kk["entries"]
    voices.sort(key=lambda e: (e["engine"], e["id"]))
    return {
        "schema": "vinext-voice.registry/1",
        "engines": engines,
        "defaults": {
            "vi": f"vizipvoice:{engines['vizipvoice']['default_voice']}",
            "en": f"kokoro:{kk['default_en']}",
        },
        "voices": voices,
    }


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--roster", default=str(VI_ROSTER),
                        help="Vietnamese speaker roster JSON")
    parser.add_argument("--kokoro-ref", default=str(KOKORO_REF),
                        help="bundled kokoro voice reference JSON")
    parser.add_argument("--online", action="store_true",
                        help="validate the voice list against HuggingFace")
    parser.add_argument("--out", default=str(DEFAULT_OUT), help="output registry path")
    args = parser.parse_args(argv)

    registry = build_registry(_load_json(Path(args.roster)),
                              _load_json(Path(args.kokoro_ref)),
                              online=args.online)

    # Universe voice packs (gen_packs.py): tiny index only — the seed bodies
    # stay in voices/packs/*.json so this registry stays small.
    sys.path.insert(0, str(REPO))
    from scripts.gen_packs import PACK_ORDER, pack_index

    packs_dir = Path(args.out).resolve().parent.parent / "voices" / "packs"
    docs = []
    for name, _, _ in PACK_ORDER:  # pack_10 comes after pack_9, not after pack_1
        pack_file = packs_dir / f"{name}.json"
        if not pack_file.is_file():
            continue  # writing the registry somewhere else
        doc = _load_json(pack_file)
        if doc.get("schema") != "vinext-voice.pack/1":
            raise SystemExit(f"bad pack schema in {pack_file}")
        docs.append(doc)
    packs_index = pack_index(docs)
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
    aliases = sum(len(e.get("aliases", ())) for e in registry["voices"])
    print(f"wrote {out_path} ({len(registry['voices'])} voices: {counts}, "
          f"{aliases} legacy aliases)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
