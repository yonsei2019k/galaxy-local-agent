#!/usr/bin/env python3
"""Count places that break the design 2.0 icon rule (2026-12-05) and print a report.

Rule: clay icons (`zi_clay_*` / `<Clay>`) only at the leading edge of list rows and in empty states; black line
icons (`zi_*` / `<Icon>`) only inside buttons; no ZipIconTile / ZipTone colored tiles.

What is counted (static scan, stdlib only):
  kotlin.ZipIconTile        calls of ZipIconTile( outside its definition
  kotlin.ZipMenuIcon        calls of the legacy ZipMenuIcon( mapping (falls back to a tile) outside its definition
  kotlin.lineIconRows       ZipRow / ZipSwitchRow / ZipMenuRow / ZipFeatureHeader calls: they lead with a line icon
                            on a tone tile instead of a clay icon (ZipListRow is the replacement)
  web.iconTiles             <Icon> wrapped in a tile-like span (className ending in -icon or tile)
  web.leadingLineIcons      a row that starts with <Icon> before its label and ends with a chevron

Usage: python scripts/design-icon-rule-report.py [--json] [--max N]
--max N  exits 1 when the total is above N (Phase 3 drives the total to 0; until then the report only informs).
"""
import json
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[1]
KOTLIN_DIRS = ["app/src/main/java", "android-runtime/src/main"]
WEB_DIR = "web-ui/src"
DEFINITIONS = {"fun ZipIconTile(", "fun ZipMenuIcon("}
ROW_CALLS = ("ZipRow", "ZipSwitchRow", "ZipMenuRow", "ZipFeatureHeader")


def strip_comments(src):
    src = re.sub(r"/\*.*?\*/", lambda m: "\n" * m.group(0).count("\n"), src, flags=re.S)
    return re.sub(r"//[^\n]*", "", src)


def kotlin_calls(src, name):
    """Yield line numbers of calls `name(` that are not the definition."""
    for m in re.finditer(rf"(?<![\w.]){name}\s*\(", src):
        before = src[max(0, m.start() - 4):m.start()]
        if before.endswith("fun "):
            continue
        yield src.count("\n", 0, m.start()) + 1


def scan_kotlin(root=ROOT):
    found = {"ZipIconTile": [], "ZipMenuIcon": [], "lineIconRows": []}
    for d in KOTLIN_DIRS:
        base = root / d
        if not base.exists():
            continue
        for path in sorted(base.rglob("*.kt")):
            src = strip_comments(path.read_text(encoding="utf-8"))
            rel = path.relative_to(root).as_posix()
            for name in ("ZipIconTile", "ZipMenuIcon"):
                found[name] += [f"{rel}:{line}" for line in kotlin_calls(src, name)]
            for name in ROW_CALLS:
                found["lineIconRows"] += [f"{rel}:{line} {name}" for line in kotlin_calls(src, name)]
    return found


TILE_WRAP = re.compile(r"className=\"[^\"]*(?:-icon|tile)\"[^>]*>\s*<Icon\b")
LEADING_ROW = re.compile(r"^\s*<Icon\b[^>]*/>\s*<span\b.*chevron", re.I)


def scan_web(root=ROOT):
    found = {"iconTiles": [], "leadingLineIcons": []}
    base = root / WEB_DIR
    if not base.exists():
        return found
    for path in sorted(base.rglob("*.tsx")):
        if path.name.endswith(".test.tsx"):
            continue
        rel = path.relative_to(root).as_posix()
        for n, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
            if TILE_WRAP.search(line):
                found["iconTiles"].append(f"{rel}:{n}")
            if LEADING_ROW.search(line):
                found["leadingLineIcons"].append(f"{rel}:{n}")
    return found


def report(root=ROOT):
    kotlin, web = scan_kotlin(root), scan_web(root)
    counts = {f"kotlin.{k}": len(v) for k, v in kotlin.items()} | {f"web.{k}": len(v) for k, v in web.items()}
    return {"counts": counts, "total": sum(counts.values()),
            "places": {f"kotlin.{k}": v for k, v in kotlin.items()} | {f"web.{k}": v for k, v in web.items()}}


def main(argv):
    result = report()
    if "--json" in argv:
        print(json.dumps(result, ensure_ascii=False, indent=2))
    else:
        print("Design 2.0 icon rule report (target 0 after Phase 3)")
        for key, count in result["counts"].items():
            print(f"  {key:<26} {count}")
            for place in result["places"][key]:
                print(f"      {place}")
        print(f"  {'total':<26} {result['total']}")
    if "--max" in argv:
        limit = int(argv[argv.index("--max") + 1])
        if result["total"] > limit:
            print(f"total {result['total']} is above --max {limit}", file=sys.stderr)
            return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
