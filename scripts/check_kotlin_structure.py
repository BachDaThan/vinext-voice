#!/usr/bin/env python3
"""Structural pre-gate for Kotlin sources (no JVM in this sandbox).

Scans every *.kt under android/ with a real state machine (line/block
comments, strings, raw strings, char literals incl. '\\uXXXX', and
${...} templates with nested strings) and fails when brackets do not
balance or a lexical state is left open. It is NOT a compiler — it only
catches the cheap class of errors before CI spends minutes on Gradle.
"""
from __future__ import annotations

import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def _skip_char(src: str, i: int) -> int:
    n = len(src)
    i += 1
    if i < n and src[i] == "\\":
        i += 1
        if i < n and src[i] == "u":
            i += 5
        else:
            i += 1
    else:
        i += 1
    if i < n and src[i] == "'":
        i += 1
    return i


def scan(src: str) -> tuple[dict[str, int], list[str]]:
    counts = {c: 0 for c in "{}()[]"}
    i, n = 0, len(src)
    mode = ["code"]
    depth = [0]
    block_depth = 0
    while i < n:
        c = src[i]
        top = mode[-1]
        if top == "code":
            if c == "/" and i + 1 < n and src[i + 1] == "/":
                mode.append("line"); i += 2; continue
            if c == "/" and i + 1 < n and src[i + 1] == "*":
                mode.append("block"); block_depth = 1; i += 2; continue
            if c == "'":
                i = _skip_char(src, i); continue
            if c == '"':
                if src.startswith('"""', i):
                    mode.append("raw"); i += 3; continue
                mode.append("str"); i += 1; continue
            if c in counts:
                counts[c] += 1
            i += 1
        elif top == "line":
            if c == "\n":
                mode.pop()
            i += 1
        elif top == "block":
            if c == "/" and i + 1 < n and src[i + 1] == "*":
                block_depth += 1; i += 2; continue
            if c == "*" and i + 1 < n and src[i + 1] == "/":
                block_depth -= 1; i += 2
                if block_depth == 0:
                    mode.pop()
                continue
            i += 1
        elif top == "str":
            if c == "\\":
                i += 1
                if i < n and src[i] == "u":
                    i += 5
                else:
                    i += 1
                continue
            if c == "$" and i + 1 < n and src[i + 1] == "{":
                mode.append("tpl"); depth.append(0); i += 2; continue
            if c == '"':
                mode.pop(); i += 1; continue
            i += 1
        elif top == "tpl":
            if c == "/" and i + 1 < n and src[i + 1] == "/":
                mode.append("line"); i += 2; continue
            if c == "'":
                i = _skip_char(src, i); continue
            if c == '"':
                mode.append("str"); i += 1; continue
            if c == "{":
                depth[-1] += 1; counts["{"] += 1; i += 1; continue
            if c == "}":
                if depth[-1] == 0:
                    depth.pop(); mode.pop(); i += 1; continue
                depth[-1] -= 1; counts["}"] += 1; i += 1; continue
            if c in counts and c != "}":
                counts[c] += 1
            i += 1
        elif top == "raw":
            if src.startswith('"""', i):
                mode.pop(); i += 3; continue
            i += 1
    return counts, [m for m in mode if m != "code"]


def main() -> int:
    files = sorted((ROOT / "android").rglob("*.kt"))
    if not files:
        print("no .kt files found", file=sys.stderr)
        return 1
    failed = 0
    for f in files:
        counts, leftover = scan(f.read_text(encoding="utf-8"))
        probs = [
            f"{a}{counts[a]}/{b}{counts[b]}"
            for a, b in (("{", "}"), ("(", ")"), ("[", "]"))
            if counts[a] != counts[b]
        ]
        if leftover:
            probs.append(f"leftover-states={leftover}")
        if probs:
            print(f"BAD {f.relative_to(ROOT)}: {', '.join(probs)}", file=sys.stderr)
            failed += 1
    print(f"kotlin structure: {len(files) - failed}/{len(files)} balanced")
    return 1 if failed else 0


if __name__ == "__main__":
    raise SystemExit(main())
