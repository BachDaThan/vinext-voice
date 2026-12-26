"""vinext-voice router: pick the best voice for a request from voices/registry.json.

Algorithm (docs/ROUTER.md compares three candidates A/B/C; B is implemented):

  B. Hard-filter on language (and engine, if requested), then score every
     remaining voice on the soft attributes (gender, region, style, age,
     explicit preference), break ties deterministically.

Why not A (hard filter all attributes): an over-constrained request returns an
empty set and the caller has no voice at all. Why not C (cascade tiers): tier
boundaries are arbitrary and hide which attribute actually decided. B degrades
gracefully — the caller always gets the closest voice plus, via ``explain=True``,
the evidence for why.

Stdlib only. Importable as ``router.router`` (namespace package) or runnable:
    python router/router.py --lang vi --gender female --json
"""

from __future__ import annotations

import argparse
import json
import sys
import unicodedata
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional, Sequence, Tuple

REGISTRY_PATH = Path(__file__).resolve().parent.parent / "voices" / "registry.json"

# License gate (Kotlin twin: ModelStore.kt uses the same tables).
ALLOWED_LICENSES = {"Apache-2.0", "MIT", "CC-BY-4.0"}
BANNED_LICENSES = {"CC-BY-NC-4.0", "CC-BY-NC-SA-4.0", "AGPL-3.0",
                   "CPML-NonCommercial", "GPL-3.0"}
BANNED_REPO_PREFIXES = ("pnnbao-ump/VieNeu-TTS-0.3B", "facebook/mms-tts")

# Soft-attribute weights (see docs/ROUTER.md §scoring).
_W_GENDER = 6.0
_W_REGION = 4.0
_W_STYLE = 4.0
_W_AGE = 3.0
_W_PREFER = 100.0
_W_FEATURED = 0.1  # author's recommendation order (featured: 1 = top)

# Quality prior used only as a tie-break after the score: at equal evidence the
# quality engine (turbo) must beat the weak-CPU one (nano), never the id order.
_ENGINE_RANK = {"vizipvoice": 0, "kokoro": 1, "piper-vi": 2}
_ENGINE_RANK_DEFAULT = 9


def assert_licenses_clean(registry: Mapping[str, Any]) -> None:
    """Raise ValueError the moment a non-redistributable voice enters.

    Defense in depth for the ModelStore download path: even if someone
    hand-edits voices/registry.json (disaster #4 in the edge suite), no
    engine/voice with a banned license or banned upstream repo can pass.
    """
    for entry in registry.get("voices", []):
        lic = str(entry.get("license", ""))
        if lic in BANNED_LICENSES or lic not in ALLOWED_LICENSES:
            raise ValueError(
                f"license guard: voice {entry.get('id')!r} has banned/"
                f"unknown license {lic!r}",
            )
        source = str(entry.get("source", ""))
        for prefix in BANNED_REPO_PREFIXES:
            if source.startswith(prefix) or str(entry.get("id", "")).startswith(prefix):
                raise ValueError(
                    f"license guard: voice {entry.get('id')!r} points at "
                    f"banned upstream {prefix!r}",
                )
        engine = registry.get("engines", {}).get(str(entry.get("engine", "")), {})
        eng_lic = str(engine.get("license", ""))
        if eng_lic and (eng_lic in BANNED_LICENSES or eng_lic not in ALLOWED_LICENSES):
            raise ValueError(
                f"license guard: engine {entry.get('engine')!r} has banned/"
                f"unknown license {eng_lic!r}",
            )


def fold(value: str) -> str:
    """Lowercase and strip Vietnamese diacritics so 'Bắc' == 'Bac' == 'bac'.

    ``đ`` (U+0111) has no canonical decomposition and is mapped explicitly, so
    'Đọc' also folds to 'doc'.
    """
    lowered = value.lower().replace("đ", "d")
    folded = []
    for ch in unicodedata.normalize("NFD", lowered):
        if not unicodedata.combining(ch):
            folded.append(ch)
    return "".join(folded).strip()


def load_registry(path: Optional[Path] = None) -> Dict[str, Any]:
    registry_path = Path(path) if path else REGISTRY_PATH
    with open(registry_path, encoding="utf-8") as fh:
        registry = json.load(fh)
    if registry.get("schema") != "vinext-voice.registry/1":
        raise ValueError(f"unsupported registry schema: {registry.get('schema')!r}")
    return registry


def _lang_matches(request_lang: str, entry_lang: str) -> bool:
    """'en' matches 'en-US'/'en-GB'; exact fold match otherwise."""
    req = fold(request_lang)
    ent = fold(entry_lang)
    return ent == req or ent.startswith(req + "-") or req.startswith(ent + "-")


def _engine_matches(entry: Mapping[str, Any], engine: str) -> bool:
    """A voice belongs to its engine *and* to the fast engine it names.

    The 33 Vietnamese voices are rendered by ViZipVoice and can also be spoken
    by Piper-Vi (`fast_engine`), so ``engine="piper-vi"`` must find them instead
    of returning nothing — that is the whole point of the remap.
    """
    return entry.get("engine") == engine or entry.get("fast_engine") == engine


def _score_entry(
    entry: Mapping[str, Any],
    *,
    lang: str,
    gender: Optional[str],
    region: Optional[str],
    style: Optional[str],
    age: Optional[str],
    engine: Optional[str],
    prefer: Sequence[str],
) -> Optional[float]:
    """Return the score, or None when the entry is hard-filtered out."""
    if not _lang_matches(lang, str(entry.get("lang", ""))):
        return None
    if engine is not None and not _engine_matches(entry, engine):
        return None

    score = 0.0
    if gender is not None and entry.get("gender") is not None:
        if fold(gender) == fold(str(entry["gender"])):
            score += _W_GENDER
    if region is not None and entry.get("region") is not None:
        if fold(region) == fold(str(entry["region"])):
            score += _W_REGION
    if style is not None and entry.get("style") is not None:
        if fold(style) == fold(str(entry["style"])):
            score += _W_STYLE
    if age is not None and entry.get("age") is not None:
        if fold(age) == fold(str(entry["age"])):
            score += _W_AGE
    if entry.get("id") in prefer:
        score += _W_PREFER
    featured = entry.get("featured")
    if isinstance(featured, (int, float)):
        score += (8.0 - min(float(featured), 8.0)) * _W_FEATURED
    return score


def pick_voice(
    registry: Mapping[str, Any],
    *,
    lang: str,
    gender: Optional[str] = None,
    region: Optional[str] = None,
    style: Optional[str] = None,
    age: Optional[str] = None,
    engine: Optional[str] = None,
    prefer: Sequence[str] = (),
    explain: bool = False,
) -> Any:
    """Return the best voice entry for the request.

    Raises LookupError when the language has no voices and no usable default —
    never silently returns a wrong-language voice.
    """
    voices: List[Mapping[str, Any]] = list(registry.get("voices", []))
    scored: List[Tuple[float, str, Mapping[str, Any]]] = []
    for entry in voices:
        s = _score_entry(
            entry,
            lang=lang,
            gender=gender,
            region=region,
            style=style,
            age=age,
            engine=engine,
            prefer=prefer,
        )
        if s is not None:
            scored.append((s, str(entry.get("id", "")), entry))

    if not scored:
        # Language defaults may fill an over-constrained *soft* request, but an
        # explicit engine is a hard constraint: never answer engine=kokoro with
        # a ViZipVoice voice (or vice versa).
        if engine is None:
            default_id = (registry.get("defaults") or {}).get(fold(lang))
            if default_id is not None:
                for entry in voices:
                    if entry.get("id") == default_id:
                        if explain:
                            return dict(entry), [(0.0, default_id, dict(entry))]
                        return dict(entry)
        known = sorted({str(v.get("lang")) for v in voices})
        raise LookupError(
            f"no voices for lang={lang!r} (engine={engine!r}); known langs: {known}"
        )

    scored.sort(
        key=lambda t: (
            -t[0],
            _ENGINE_RANK.get(str(t[2].get("engine")), _ENGINE_RANK_DEFAULT),
            t[1],
        )
    )
    best = dict(scored[0][2])
    if explain:
        return best, [(s, i, dict(e)) for s, i, e in scored]
    return best


def list_voices(
    registry: Mapping[str, Any],
    *,
    lang: Optional[str] = None,
    gender: Optional[str] = None,
    region: Optional[str] = None,
    style: Optional[str] = None,
    engine: Optional[str] = None,
) -> List[Dict[str, Any]]:
    """Filter voices for UI listing (AND semantics; None = no constraint)."""
    out: List[Dict[str, Any]] = []
    for entry in registry.get("voices", []):
        if lang is not None and not _lang_matches(lang, str(entry.get("lang", ""))):
            continue
        if engine is not None and not _engine_matches(entry, engine):
            continue
        if gender is not None and fold(str(entry.get("gender", ""))) != fold(gender):
            continue
        if region is not None and fold(str(entry.get("region", "") or "")) != fold(region):
            continue
        if style is not None and fold(str(entry.get("style", "") or "")) != fold(style):
            continue
        out.append(dict(entry))
    return out


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Pick a voice from voices/registry.json")
    parser.add_argument("--lang", required=True, help="language, e.g. vi, en, en-US, ja")
    parser.add_argument("--gender", choices=["male", "female"], default=None)
    parser.add_argument("--region", default=None, help="vi: bac|trung|nam (diacritics optional)")
    parser.add_argument("--style", default=None, help="vi: tu_nhien|doc_truyen|tin_tuc")
    parser.add_argument("--age", default=None)
    parser.add_argument("--engine", default=None, help="vizipvoice|piper-vi|kokoro")
    parser.add_argument("--prefer", action="append", default=[], help="voice id, repeatable")
    parser.add_argument("--registry", default=None, help="path to registry.json")
    parser.add_argument("--list", action="store_true", help="list matching voices instead of picking one")
    parser.add_argument("--explain", action="store_true", help="print all candidates with scores")
    parser.add_argument("--json", action="store_true", help="machine-readable output")
    args = parser.parse_args(argv)

    registry = load_registry(Path(args.registry) if args.registry else None)
    filters = dict(
        lang=args.lang, gender=args.gender, region=args.region,
        style=args.style, engine=args.engine,
    )
    try:
        if args.list:
            result = list_voices(registry, **filters)
        elif args.explain:
            best, scored = pick_voice(registry, prefer=args.prefer, explain=True, **filters)
            result = {"best": best, "candidates": [{"score": s, **e} for s, _, e in scored]}
        else:
            result = pick_voice(registry, prefer=args.prefer, **filters)
    except LookupError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1

    if args.json:
        print(json.dumps(result, ensure_ascii=False, indent=2))
    elif isinstance(result, dict) and "best" in result:
        best = result["best"]
        print(f"best: {best['id']}  [{best.get('engine')}] {best.get('description', '')}")
        for cand in result["candidates"]:
            print(f"  {cand['score']:7.2f}  {cand['id']}  {cand.get('description', '')}")
    elif isinstance(result, dict) and "id" in result:
        print(f"{result['id']}  [{result.get('engine')}] {result.get('description', '')}")
    else:
        for entry in result:
            print(f"{entry['id']}  [{entry.get('engine')}] {entry.get('description', '')}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
