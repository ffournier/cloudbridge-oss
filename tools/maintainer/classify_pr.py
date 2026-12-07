#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only
"""Deterministic risk class of a pull request, from its changed paths only (docs/governance/contribution-pipeline.md).

    classify_pr.py <files.json> [--codeowners .github/CODEOWNERS] [--changed-files N]

<files.json> is the GitHub "list pull request files" response (a JSON array of objects with "filename", "status"
and, for renames, "previous_filename"). --changed-files is the pull request's own changed_files count; if the list is
shorter (the API returns at most 3000 entries) the result is "high". Prints one JSON object: {"risk": "low" |
"medium" | "high", "reasons": [...], "areas": [...]}. The reasons name OUR rules, never the contributor's file names,
so the output is safe to post.

high    security-sensitive code (every path in the CODEOWNERS "Security-sensitive" section, tests included), CI and
        repository configuration, AI-agent instruction files, governance and licensing, dependency manifests and
        lock files, build and toolchain, database schemas and migrations, deployment.
medium  any other change, including deleted or renamed low-risk files and unknown file states. (The files API does
        not report file modes, so a symlink in a low-risk directory is not detected here; it cannot be approved on
        this class alone, because approval also needs both independent reviews.)
low     added or modified documentation (outside governance; Markdown and images under docs/ only), files inside the
        known test source roots, and store text. Anything under a src/main directory is never low.

Every rule is anchored to the repository root. Unknown or unparsable input is "high" (fail closed).
Standard library only.
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import PurePosixPath

MAX_API_FILES = 3000

# Anchored regular expressions over the full path. First match wins within a list.
HIGH_RISK = [
    (r"^\.github/", "CI and repository configuration"),
    (r"^(tools/ci|tools/maintainer|tools/oss-export)/", "CI and maintainer tooling"),
    (r"(^|/)(CLAUDE|AGENTS|GEMINI|COPILOT)\.md$", "AI-agent instructions"),
    (r"^\.(claude|codex|cursor|gemini|vscode|idea|devcontainer)(/|$)", "tool and agent configuration"),
    (r"(^|/)\.cursorrules$", "AI-agent instructions"),
    (r"^\.(gitleaks|pre-commit-config|gitattributes|gitignore|editorconfig)", "repository configuration"),
    (r"(^|/)Makefile$", "build and test entry points"),
    (r"^deploy/", "deployment"),
    (r"(^|/)Dockerfile[^/]*$", "container build"),
    (r"(^|/)[^/]*compose[^/]*\.ya?ml$", "container deployment"),
    (r"^(LICENSE[^/]*|LICENSES/.*|REUSE\.toml|NOTICE|THIRD_PARTY_NOTICES[^/]*)$", "licensing"),
    (r"^android/app/src/main/assets/licenses/", "licensing"),
    (r"^(GOVERNANCE|SECURITY|CODE_OF_CONDUCT|CONTRIBUTING)\.md$", "governance"),
    (r"^docs/governance/", "governance"),
    (r"^docs/threat-model\.md$", "security documentation"),
    (r"(^|/)[^/]*requirements[^/]*\.(txt|in)$", "dependencies"),
    (r"(^|/)(pyproject\.toml|setup\.py|setup\.cfg|uv\.lock|poetry\.lock|Pipfile(\.lock)?)$", "dependencies"),
    (r"(^|/)(package(-lock)?\.json|yarn\.lock|pnpm-lock\.yaml)$", "dependencies"),
    (r"(^|/)libs\.versions\.toml$", "dependencies"),
    (r"(^|/)verification-metadata\.xml$", "dependency verification"),
    (r"\.gradle(\.kts)?$", "build configuration and dependencies"),
    (r"(^|/)gradle\.properties$", "build configuration"),
    (r"(^|/)gradle/wrapper/", "build toolchain"),
    (r"(^|/)gradlew(\.bat)?$", "build toolchain"),
    (r"(^|/)Package\.(swift|resolved)$", "dependencies"),
    (r"(^|/)schemas/", "database schema"),
    (r"(^|/)migrations?(/|$)", "database migration"),
    (r"(^|/)AndroidManifest\.xml$", "Android permissions and components"),
    (r"(^|/)[^/]*proguard[^/]*$", "release shrinking rules"),
    (r"(^|/)network_security_config[^/]*\.xml$", "network security configuration"),
]

LOW_RISK = [
    (r"^docs/(?!governance/)[^\0]*\.(md|png|jpg|jpeg|svg|webp)$", "documentation"),
    (r"^(README|CHANGELOG|ROADMAP|DEVELOPMENT|CONTRIBUTORS|AUTHORS)\.md$", "documentation"),
    (r"^hub/tests/test_[^/]*\.py$", "tests"),  # fixtures, conftest.py and helpers are not low
    (r"^bridge/Tests/", "tests"),
    (r"^android/([^/]+/){1,2}src/(test|testDebug|testRelease|testBeta|testHiddenAlbum|androidTest)/", "tests"),
    (r"^fastlane/metadata/android/[A-Za-z-]+/[^/]+\.txt$", "store listing text"),
    (r"^fastlane/metadata/android/[A-Za-z-]+/changelogs/[0-9]+\.txt$", "store listing text"),
]

# Never low: production source sets, and the hub tests of security-sensitive modules (editing one could weaken it).
NEVER_LOW = re.compile(r"(^|/)src/main/|^hub/tests/.*(security|tls|netpolicy|visibility|db|private|backupcrypt"
                       r"|module|auth|pair|token|pin)")
LOW_STATUSES = {"added", "modified"}

AREAS = [("hub/", "hub"), ("android/", "android"), ("bridge/", "macos"), ("docs/", "documentation"),
         (".github/", "ci"), ("tools/", "ci"), ("deploy/", "self-hosting")]


def codeowners_security_patterns(text: str) -> list[str]:
    """Patterns listed under the '# Security-sensitive' heading of CODEOWNERS (until the next comment line)."""
    out, inside = [], False
    for raw in text.splitlines():
        line = raw.strip()
        if line.startswith("#"):
            inside = line.lower().startswith("# security-sensitive")
            continue
        if inside and line:
            out.append(line.split()[0])
    return out


def _owner_regex(pattern: str) -> re.Pattern[str]:
    """CODEOWNERS pattern (anchored, as used in this repository) as a regular expression."""
    p = pattern.lstrip("/")
    rx = "".join("[^/]*" if ch == "*" else re.escape(ch) for ch in p)
    return re.compile("^" + rx + ("" if p.endswith("/") else "$"))


def classify(files: object, security_patterns: list[str], changed_files: int | None = None) -> dict:
    if not isinstance(files, list) or not files:
        return {"risk": "high", "reasons": ["no readable file list (fail closed)"], "areas": []}
    if len(files) >= MAX_API_FILES or (changed_files is not None and changed_files != len(files)):
        return {"risk": "high", "reasons": ["file list incomplete or too large (fail closed)"], "areas": []}
    sec = [_owner_regex(p) for p in security_patterns]
    entries: list[tuple[str, str]] = []
    for f in files:
        if not isinstance(f, dict) or not isinstance(f.get("filename"), str):
            return {"risk": "high", "reasons": ["unreadable file entry (fail closed)"], "areas": []}
        status = f.get("status") if isinstance(f.get("status"), str) else "unknown"
        entries.append((f["filename"], status))
        if isinstance(f.get("previous_filename"), str):
            entries.append((f["previous_filename"], status))
    reasons: set[str] = set()
    risk = "low"
    for path, status in entries:
        parts = PurePosixPath(path).parts
        if path.startswith("/") or ".." in parts or "\\" in path or any(ord(ch) < 32 for ch in path):
            reasons.add("unexpected path form (fail closed)")
            risk = "high"
            continue
        if any(r.search(path) for r in sec):
            reasons.add("security-sensitive code (CODEOWNERS)")
            risk = "high"
            continue
        hit = next((why for rx, why in HIGH_RISK if re.search(rx, path)), None)
        if hit:
            reasons.add(hit)
            risk = "high"
            continue
        low = None if NEVER_LOW.search(path) else next((why for rx, why in LOW_RISK if re.search(rx, path)), None)
        if low and status in LOW_STATUSES:
            reasons.add(low)
            continue
        reasons.add("source code" if not low else f"{low} (deleted, renamed or unusual change)")
        if risk == "low":
            risk = "medium"
    paths = [p for p, _ in entries]
    areas = sorted({name for prefix, name in AREAS for p in paths if p.startswith(prefix)})
    return {"risk": risk, "reasons": sorted(reasons), "areas": areas}


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("files")
    ap.add_argument("--codeowners", default=".github/CODEOWNERS")
    ap.add_argument("--changed-files", type=int)
    a = ap.parse_args(argv)
    try:
        with open(a.files, encoding="utf-8") as fh:
            files = json.load(fh)
    except (OSError, ValueError):
        files = None
    try:
        with open(a.codeowners, encoding="utf-8") as fh:
            sec = codeowners_security_patterns(fh.read())
    except OSError:
        sec = []
    result = classify(files, sec, a.changed_files)
    if not sec:
        result = {"risk": "high", "reasons": ["CODEOWNERS security section missing (fail closed)"],
                  "areas": result["areas"]}
    json.dump(result, sys.stdout)
    sys.stdout.write("\n")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
