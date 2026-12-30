#!/usr/bin/env python3
"""
collect_zeroplay_animations.py
------------------------------
Scans a ZeroPlay repository for all animation, transition, crossfade, and
scroll-motion code, then writes a compact, line-numbered log file
(`zeroplay_animation_inventory.log`) that you can upload for analysis.

Usage:
    python3 collect_zeroplay_animations.py --root .
    python3 collect_zeroplay_animations.py --root . --context 4 --out my_anim_log.txt
"""

from __future__ import annotations

import argparse
import os
import re
import sys
from collections import Counter, defaultdict
from pathlib import Path
from typing import Dict, List, Set, Tuple

SKIP_DIRS = {
    ".git",
    ".gradle",
    ".idea",
    "build",
    "out",
    "gradle",
    "__pycache__",
    "node_modules",
    ".cxx",
}

# Categorized regex patterns for Compose, Coil, Nav, Scroll-linked, and View animations
PATTERNS: List[Tuple[str, re.Pattern]] = [
    (
        "ComposeAnim",
        re.compile(
            r"\b(?:Animatable|animateFloatAsState|animateDpAsState|animateColorAsState|"
            r"animateIntAsState|animateOffsetAsState|animateValueAsState|animateContentSize|"
            r"updateTransition|AnimatedVisibility|AnimatedContent|Crossfade|"
            r"tween|spring|keyframes|repeatable|infiniteRepeatable|CubicBezierEasing|"
            r"FastOutSlowInEasing|LinearEasing|EaseInOut|EaseOut)\b"
        ),
    ),
    (
        "InfiniteAnim",
        re.compile(r"\b(?:rememberInfiniteTransition|infiniteRepeatable|AutoScrollPosterRow)\b"),
    ),
    (
        "NavTransition",
        re.compile(
            r"\b(?:enterTransition|exitTransition|popEnterTransition|popExitTransition|"
            r"slideInHorizontally|slideOutHorizontally|slideInVertically|slideOutVertically|"
            r"fadeIn|fadeOut|scaleIn|scaleOut)\b"
        ),
    ),
    (
        "SharedElement/Hero",
        re.compile(
            r"\b(?:SharedTransitionLayout|sharedElement|sharedBounds|rememberSharedContentState|"
            r"heroPoster|HeroFlight|flightSource|flightTarget|HeroFlightLayer)\b"
        ),
    ),
    (
        "ScrollMotion",
        re.compile(
            r"\b(?:scrollReveal|ScrollReveal|StaggerIn|zeroplayWobble|ZeroPlayMotion|"
            r"onGloballyPositioned|boundsInWindow|graphicsLayer|HorizontalPager|"
            r"animateScrollToItem|animateScrollToPage|LocalVerticalScrollLock|verticalScrollDominant)\b"
        ),
    ),
    (
        "CoilTransition",
        re.compile(r"\.crossfade\s*\(|\b(?:coilCrossfadeModel|CrossfadeDrawable)\b"),
    ),
    (
        "ViewAnim",
        re.compile(
            r"\b(?:ObjectAnimator|ValueAnimator|AnimatorSet|ViewPropertyAnimator|"
            r"AnimationUtils|LayoutTransition|overridePendingTransition|overrideActivityTransition)\b"
            r"|\.animate\s*\(\s*\)"
        ),
    ),
    (
        "LoadingEffects",
        re.compile(r"\b(?:LoadingEffects|LoadingStyles|ShimmerRow|CatalogSkeletonGrid)\b"),
    ),
]


def is_anim_xml(path: Path) -> bool:
    if path.suffix.lower() != ".xml":
        return False
    parts = {p.lower() for p in path.parts}
    return "anim" in parts or "animator" in parts


def merge_ranges(ranges: List[Tuple[int, int]]) -> List[Tuple[int, int]]:
    if not ranges:
        return []
    ranges.sort()
    merged = [ranges[0]]
    for start, end in ranges[1:]:
        prev_s, prev_e = merged[-1]
        if start <= prev_e + 1:
            merged[-1] = (prev_s, max(prev_e, end))
        else:
            merged.append((start, end))
    return merged


def scan_code_file(path: Path, context: int) -> Tuple[List[str], Dict[int, List[str]], List[Tuple[int, int]]]:
    text = path.read_text(encoding="utf-8", errors="ignore")
    lines = text.splitlines()
    hit_map: Dict[int, List[str]] = defaultdict(list)

    for i, line in enumerate(lines, start=1):
        stripped = line.strip()
        # Skip pure comments and import lines so the log stays focused on real code
        if not stripped or stripped.startswith(("//", "*", "/*", "import ", "package ")):
            continue
        for cat, regex in PATTERNS:
            if regex.search(line):
                hit_map[i].append(cat)

    if not hit_map:
        return lines, {}, []

    total = len(lines)
    raw_ranges = [(max(1, ln - context), min(total, ln + context)) for ln in hit_map]
    merged = merge_ranges(raw_ranges)
    return lines, hit_map, merged


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Collect all animation-related code across the ZeroPlay repo into one log file."
    )
    parser.add_argument(
        "--root",
        default=".",
        help="Path to the ZeroPlay repository root (default: current directory).",
    )
    parser.add_argument(
        "--out",
        default="zeroplay_animation_inventory.log",
        help="Output log filename (default: zeroplay_animation_inventory.log).",
    )
    parser.add_argument(
        "--context",
        type=int,
        default=3,
        help="Context lines before/after each matched line (default: 3).",
    )
    args = parser.parse_args()

    repo_root = Path(args.root).resolve()
    out_path = Path(args.out)
    if not out_path.is_absolute():
        out_path = repo_root / out_path

    scanned_files = 0
    matched_files = []  # (rel_path, total_lines, hit_count, cats_set, lines, hit_map, merged_ranges)
    xml_files = []
    category_totals: Counter = Counter()

    for dirpath, dirnames, filenames in os.walk(repo_root):
        dirnames[:] = sorted(d for d in dirnames if d not in SKIP_DIRS)
        for fn in sorted(filenames):
            p = Path(dirpath) / fn
            if p.resolve() == out_path.resolve():
                continue
            ext = p.suffix.lower()
            if ext in (".kt", ".java"):
                scanned_files += 1
                lines, hit_map, merged = scan_code_file(p, args.context)
                if hit_map:
                    cats: Set[str] = set()
                    for c_list in hit_map.values():
                        for c in c_list:
                            cats.add(c)
                            category_totals[c] += 1
                    rel = p.relative_to(repo_root).as_posix()
                    matched_files.append((rel, len(lines), len(hit_map), cats, lines, hit_map, merged))
            elif is_anim_xml(p):
                scanned_files += 1
                rel = p.relative_to(repo_root).as_posix()
                xml_files.append((rel, p.read_text(encoding="utf-8", errors="ignore")))

    # Sort hotspots by hit count descending for the summary table
    hotspots = sorted(matched_files, key=lambda x: (-x[2], x[0]))

    with out_path.open("w", encoding="utf-8", newline="\n") as out:
        out.write("========================================================================\n")
        out.write("ZEROPLAY REPOSITORY ANIMATION INVENTORY LOG\n")
        out.write("========================================================================\n")
        out.write(f"Repo root:          {repo_root}\n")
        out.write(f"Files scanned:      {scanned_files}\n")
        out.write(f"Code files w/ hits: {len(matched_files)}\n")
        out.write(f"Anim XML files:     {len(xml_files)}\n")
        out.write(f"Context lines:      +/- {args.context}\n\n")

        out.write("--- CATEGORY TOTALS ---\n")
        for cat, cnt in category_totals.most_common():
            out.write(f"  {cat:<20} {cnt}\n")
        out.write("\n")

        out.write("--- HOTSPOT FILES (MOST ANIMATION HITS FIRST) ---\n")
        for rel, total_lines, hit_cnt, cats, _, _, _ in hotspots:
            cat_str = ", ".join(sorted(cats))
            out.write(f"  [{hit_cnt:>3} hits | {total_lines:>4} lines] {rel}  ({cat_str})\n")
        if xml_files:
            out.write("\n--- XML ANIMATION RESOURCES ---\n")
            for rel, _ in xml_files:
                out.write(f"  [XML] {rel}\n")
        out.write("\n")

        out.write("========================================================================\n")
        out.write("DETAILED CODE EXTRACTS\n")
        out.write("========================================================================\n")
        for rel, total_lines, hit_cnt, cats, lines, hit_map, merged in matched_files:
            out.write(f"\n>>> FILE: {rel} ({total_lines} lines, {hit_cnt} hit lines | {', '.join(sorted(cats))})\n")
            for start, end in merged:
                out.write(f"--- lines {start}-{end} ---\n")
                for ln in range(start, end + 1):
                    marker = "*" if ln in hit_map else " "
                    tag = f"  // [{','.join(hit_map[ln])}]" if ln in hit_map else ""
                    out.write(f"{marker}{ln:>5}: {lines[ln - 1]}{tag}\n")

        if xml_files:
            out.write("\n========================================================================\n")
            out.write("XML ANIMATION FILES\n")
            out.write("========================================================================\n")
            for rel, content in xml_files:
                out.write(f"\n>>> XML: {rel}\n")
                out.write(content.rstrip() + "\n")

    size_kb = out_path.stat().st_size / 1024.0
    print(f"Scanned {scanned_files} file(s).")
    print(f"Found animation code in {len(matched_files)} Kotlin/Java file(s) and {len(xml_files)} XML file(s).")
    print(f"Wrote log: {out_path} ({size_kb:.1f} KB)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
