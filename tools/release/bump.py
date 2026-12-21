#!/usr/bin/env python3
"""Sets the app version and writes its changelog. Used by the "Publish a version" workflow.

Usage: bump.py <version> <notes>     e.g. bump.py 2.1.3 "Faster scan | Fixes undo"
"""
import pathlib
import re
import sys

GRADLE = "app/build.gradle.kts"
CHANGELOGS = "fastlane/metadata/android/en-US/changelogs"
MAX_NOTES = 500  # Google Play's limit


def bump(root, version, notes):
    m = re.fullmatch(r"([1-9]\d*)\.(\d)\.(\d)", version)
    if not m:
        raise ValueError(f"Version must look like 2.1.3, with one digit after each dot: got {version!r}")
    code = int(m[1]) * 100 + int(m[2]) * 10 + int(m[3])

    lines = [line.strip() for line in notes.split("|") if line.strip()]
    text = "\n".join(lines if len(lines) < 2 else [f"- {line}" for line in lines])
    if not text:
        raise ValueError("The notes are empty")
    if len(text) > MAX_NOTES:
        raise ValueError(f"The notes have {len(text)} characters, the limit is {MAX_NOTES}")

    gradle = pathlib.Path(root, GRADLE)
    source = gradle.read_text(encoding="utf-8")
    current = re.search(r"^\s*versionCode = (\d+)$", source, re.M)
    if not current:
        raise ValueError(f"No versionCode in {GRADLE}")
    if code <= int(current[1]):
        raise ValueError(f"{version} (code {code}) is not newer than the current code {current[1]}")

    source, codes = re.subn(r"^(\s*versionCode = )\d+$", rf"\g<1>{code}", source, flags=re.M)
    source, names = re.subn(r'^(\s*versionName = )".*"$', rf'\g<1>"{version}"', source, flags=re.M)
    if (codes, names) != (1, 1):
        raise ValueError(f"Expected one versionCode and one versionName in {GRADLE}")
    gradle.write_text(source, encoding="utf-8")
    pathlib.Path(root, CHANGELOGS, f"{code}.txt").write_text(text + "\n", encoding="utf-8")
    return code


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    try:
        print(f"versionCode {bump('.', sys.argv[1], sys.argv[2])}")
    except ValueError as e:
        sys.exit(f"error: {e}")
