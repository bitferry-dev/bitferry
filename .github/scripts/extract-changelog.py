#!/usr/bin/env python3
"""Extract release notes for a given X.Y.Z version from CHANGES.md."""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path


def extract_notes(changelog_text: str, version: str) -> str:
    """Return the Markdown body for `# [v]<version>`, failing if absent or empty."""
    target_re = re.compile(rf"^#\s+v?{re.escape(version)}(?:\s.*)?$")
    h1_re = re.compile(r"^#(?:\s.*)?$")
    fence_re = re.compile(r"^\s*(`{3,}|~{3,})")

    lines = changelog_text.splitlines()
    in_fence = False
    fence_char = ""
    fence_len = 0

    matches: list[int] = []
    h1_indices: list[int] = []

    for idx, raw_line in enumerate(lines):
        line = raw_line.rstrip("\r")
        fence_match = fence_re.match(line)
        if fence_match:
            marker = fence_match.group(1)
            if not in_fence:
                in_fence = True
                fence_char = marker[0]
                fence_len = len(marker)
            elif marker[0] == fence_char and len(marker) >= fence_len:
                in_fence = False
                fence_char = ""
                fence_len = 0
            continue

        if in_fence:
            continue

        if h1_re.match(line):
            h1_indices.append(idx)
            if target_re.match(line):
                matches.append(idx)

    if not matches:
        raise ValueError(
            f"No '# {version}' (or '# v{version}') heading found in CHANGES.md"
        )
    if len(matches) > 1:
        raise ValueError(
            f"Multiple '# {version}' headings found in CHANGES.md"
        )

    start = matches[0] + 1
    end = len(lines)
    for h1_idx in h1_indices:
        if h1_idx > matches[0]:
            end = h1_idx
            break

    body = "\n".join(line.rstrip("\r") for line in lines[start:end]).strip()
    if not body:
        raise ValueError(
            f"Release notes section '# {version}' in CHANGES.md is empty"
        )
    return body + "\n"


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("version", help="Numeric version X.Y.Z")
    parser.add_argument(
        "--changelog", default="CHANGES.md", help="Path to CHANGES.md"
    )
    parser.add_argument(
        "--output", default="release-notes.md", help="Output file path"
    )
    args = parser.parse_args(argv)

    changelog_path = Path(args.changelog)
    if not changelog_path.is_file():
        print(f"::error::Changelog file not found: {changelog_path}", file=sys.stderr)
        return 1

    try:
        notes = extract_notes(changelog_path.read_text(encoding="utf-8"), args.version)
    except ValueError as exc:
        print(f"::error::{exc}", file=sys.stderr)
        return 1

    output_path = Path(args.output)
    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_text(notes, encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
