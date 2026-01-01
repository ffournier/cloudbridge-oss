#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Repository hygiene scanners for the CloudBridge source tree (Python standard library only).

Checks, each returning a list of findings (a finding never contains the matched text itself):

- ``secrets``: gitleaks when it is installed (``auto``) or required (``require``), plus a bundled regex scanner that
  always runs, and a check for key, keystore and environment files by name.
- ``binary``: every binary file must be pinned by SHA-256; raster images must carry no EXIF, XMP, IPTC, text or
  comment metadata; size cap; no symlinks.
- ``spdx``: every source and configuration file carries ``SPDX-FileCopyrightText`` and ``SPDX-License-Identifier``
  matching the expected licence, and a licence text exists.
- ``denylist``: caller-supplied patterns, applied to file contents and paths.

The same module inserts SPDX headers (``insert_header``), so the export and the checker share one definition of which
files need a header and how it is written.

Usage: ``python3 scanners.py --license <SPDX-id> [--checks secrets,binary,spdx] [--gitleaks auto|require|off] <dir>``
Exit status: 0 = no findings, 1 = findings, 2 = usage error.
"""

from __future__ import annotations

import argparse
import fnmatch
import hashlib
import json
import math
import os
import re
import shutil
import subprocess
import sys
import tempfile
from dataclasses import asdict, dataclass
from pathlib import Path

# Placeholder licence used while the project licence is undecided. A tree carrying it never passes the SPDX check.
PENDING_LICENSE = "LicenseRef-CloudBridge-Pending"
DEFAULT_MAX_FILE_BYTES = 2 * 1024 * 1024


@dataclass(frozen=True, order=True)
class Finding:
    scanner: str
    rule: str
    path: str
    line: int
    detail: str = ""

    def __str__(self) -> str:
        loc = f"{self.path}:{self.line}" if self.line else self.path
        return f"[{self.scanner}] {self.rule} {loc}" + (f" ({self.detail})" if self.detail else "")


# ---------------------------------------------------------------------------------------------------------------------
# File walking


def iter_files(root: Path) -> list[str]:
    """Relative POSIX paths of every file under root (symlinks included, ``.git`` excluded), sorted."""
    out: list[str] = []
    for dirpath, dirnames, filenames in os.walk(root, followlinks=False):
        rel_dir = Path(dirpath).relative_to(root)
        if rel_dir.parts[:1] == (".git",):
            dirnames[:] = []
            continue
        dirnames[:] = sorted(d for d in dirnames if not (rel_dir == Path(".") and d == ".git"))
        # Directory symlinks are reported as files so the binary scanner flags them; os.walk does not descend.
        for d in list(dirnames):
            if (Path(dirpath) / d).is_symlink():
                out.append((rel_dir / d).as_posix())
                dirnames.remove(d)
        for f in filenames:
            out.append((rel_dir / f).as_posix())
    return sorted(out)


def is_binary(data: bytes) -> bool:
    if b"\x00" in data[:8192]:
        return True
    try:
        data.decode("utf-8")
    except UnicodeDecodeError:
        return True
    return False


def _lines(data: bytes) -> list[str]:
    return data.decode("utf-8", errors="replace").splitlines()


def glob_to_regex(pattern: str) -> re.Pattern[str]:
    """Glob with ``**`` (any number of directories), ``*`` and ``?`` (never crossing ``/``)."""
    i, out = 0, []
    while i < len(pattern):
        c = pattern[i]
        if pattern.startswith("**/", i):
            out.append("(?:.*/)?")
            i += 3
        elif pattern.startswith("**", i):
            out.append(".*")
            i += 2
        elif c == "*":
            out.append("[^/]*")
            i += 1
        elif c == "?":
            out.append("[^/]")
            i += 1
        else:
            out.append(re.escape(c))
            i += 1
    return re.compile("^" + "".join(out) + "$")


def glob_match(path: str, pattern: str) -> bool:
    return glob_to_regex(pattern).match(path) is not None


# ---------------------------------------------------------------------------------------------------------------------
# SPDX headers

# Comment style by extension or file name. Files that match none of these, or match SPDX_EXEMPT, need no header.
SPDX_EXT_STYLE = {
    ".py": "#", ".sh": "#", ".yml": "#", ".yaml": "#", ".toml": "#", ".pro": "#", ".properties": "#",
    ".kt": "//", ".kts": "//", ".swift": "//", ".xml": "xml",
}
SPDX_NAME_STYLE = {"Dockerfile": "#", ".gitignore": "#", ".dockerignore": "#"}
SPDX_NAME_GLOB_STYLE = [("requirements*.txt", "#")]
# Third-party or generated files that keep their own notices (listed in the third-party licence inventory).
SPDX_EXEMPT = [
    "android/gradlew", "android/gradlew.bat", "android/gradle/wrapper/**",
    "**/*.json", "**/*.md", "LICENSE", "LICENSE.*", "LICENSES/**",
]
# The REUSE tool parses SPDX tags anywhere in a file; the patterns and templates below are not tags of this file.
# REUSE-IgnoreStart
SPDX_ID_RE = re.compile(r"SPDX-License-Identifier:\s*(.+?)\s*(?:-->)?\s*$")
SPDX_COPYRIGHT_RE = re.compile(r"SPDX-FileCopyrightText:\s*\S")
SPDX_EXPR_RE = re.compile(
    r"^(?:LicenseRef-[A-Za-z0-9.\-]+|[A-Za-z0-9.+\-]+)(?:\s+(?:AND|OR|WITH)\s+(?:LicenseRef-[A-Za-z0-9.\-]+|[A-Za-z0-9.+\-]+))*$")
SPDX_HEAD_LINES = 15
# SHA-256 of the verbatim licence texts as published by their stewards (gnu.org agpl-3.0.txt, apache.org
# LICENSE-2.0.txt). LICENSE and LICENSES/<id>.txt for these identifiers must match byte for byte.
KNOWN_LICENSE_TEXT_SHA256 = {
    "AGPL-3.0-only": "0d96a4ff68ad6d4b6f1f30f713b18d5184912ba8dd389f86aa7710db079abcb0",
    "AGPL-3.0-or-later": "0d96a4ff68ad6d4b6f1f30f713b18d5184912ba8dd389f86aa7710db079abcb0",
    "Apache-2.0": "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30",
    "LicenseRef-Verbatim-Licence-Texts": "5ae8728177e4fc2da68b3791ffe3be759d13540ba6e105f393bdf25b2a49473f",
}
_REUSE_TOML_ID = re.compile(r'^\s*SPDX-License-Identifier\s*=\s*"([^"]+)"', re.MULTILINE)


def license_ids(expression: str) -> set[str]:
    """Licence identifiers of an SPDX expression (operators, parentheses and WITH exceptions removed)."""
    tokens = re.split(r"\s+", expression.replace("(", " ").replace(")", " ").strip())
    out, skip_next = set(), False
    for t in tokens:
        if skip_next:
            skip_next = False
        elif t == "WITH":
            skip_next = True
        elif t and t not in ("AND", "OR"):
            out.add(t)
    return out
_DOCKER_DIRECTIVE = re.compile(r"^#\s*(syntax|escape|check)\s*=", re.IGNORECASE)
_PY_CODING = re.compile(r"^#.*coding[:=]")


def comment_style(rel: str) -> str | None:
    if any(glob_match(rel, p) for p in SPDX_EXEMPT):
        return None
    name = rel.rsplit("/", 1)[-1]
    if name in SPDX_NAME_STYLE:
        return SPDX_NAME_STYLE[name]
    for pattern, style in SPDX_NAME_GLOB_STYLE:
        if fnmatch.fnmatchcase(name, pattern):
            return style
    return SPDX_EXT_STYLE.get(os.path.splitext(name)[1])


def header_lines(style: str, license_id: str, holder: str, year: str) -> list[str]:
    if style == "xml":
        return [f"<!-- SPDX-FileCopyrightText: {year} {holder} -->\n",
                f"<!-- SPDX-License-Identifier: {license_id} -->\n"]
    return [f"{style} SPDX-FileCopyrightText: {year} {holder}\n", f"{style} SPDX-License-Identifier: {license_id}\n"]
# REUSE-IgnoreEnd


def insert_header(rel: str, text: str, license_id: str, holder: str, year: str) -> tuple[str, bool]:
    """Returns (text, inserted). Keeps a shebang, swift-tools-version, XML declaration, Python coding cookie or
    Dockerfile parser directive on top. Files that already carry an SPDX identifier are left unchanged."""
    style = comment_style(rel)
    if style is None:
        return text, False
    if any(SPDX_ID_RE.search(line) for line in text.splitlines()[:SPDX_HEAD_LINES]):
        return text, False
    if "--" in holder and style == "xml":
        raise ValueError("copyright holder must not contain '--' (invalid inside an XML comment)")
    lines = text.splitlines(keepends=True)
    idx = 0
    if lines and lines[0].startswith("#!"):
        idx = 1
    elif style == "//" and lines and lines[0].startswith("// swift-tools-version"):
        idx = 1
    elif style == "xml" and lines and lines[0].lstrip().startswith("<?xml"):
        idx = 1
    if rel.endswith(".py") and len(lines) > idx and _PY_CODING.match(lines[idx]):
        idx += 1
    if rel.rsplit("/", 1)[-1] == "Dockerfile":
        while idx < len(lines) and _DOCKER_DIRECTIVE.match(lines[idx]):
            idx += 1
    if idx > 0 and not lines[idx - 1].endswith("\n"):
        lines[idx - 1] += "\n"
    block = header_lines(style, license_id, holder, year)
    if style != "xml" and idx < len(lines) and lines[idx].strip():
        block.append("\n")
    return "".join(lines[:idx] + block + lines[idx:]), True


def scan_spdx(root: Path, files: list[str], expected: str) -> list[Finding]:
    out: list[Finding] = []
    if not SPDX_EXPR_RE.match(expected):
        out.append(Finding("spdx", "license-id-invalid", "", 0, "expected identifier is not an SPDX expression"))
    if expected == PENDING_LICENSE:
        out.append(Finding("spdx", "license-not-chosen", "LICENSE", 0,
                           "project licence is an open decision; the placeholder identifier is in use"))
    elif not any(f in files for f in ("LICENSE", "LICENSE.md", "LICENSE.txt")) and not any(
            f.startswith("LICENSES/") for f in files):
        out.append(Finding("spdx", "license-file-missing", "LICENSE", 0))
    used: set[str] = set()
    if expected != PENDING_LICENSE and SPDX_EXPR_RE.match(expected):
        used |= license_ids(expected)
        want = KNOWN_LICENSE_TEXT_SHA256.get(expected)
        if want and "LICENSE" in files and hashlib.sha256((root / "LICENSE").read_bytes()).hexdigest() != want:
            out.append(Finding("spdx", "license-text-mismatch", "LICENSE", 0,
                               f"not the verbatim {expected} text"))
    for rel in files:
        if comment_style(rel) is None or (root / rel).is_symlink():
            continue
        data = (root / rel).read_bytes()
        if is_binary(data):
            continue
        head = _lines(data)[:SPDX_HEAD_LINES]
        ids = [m.group(1) for m in (SPDX_ID_RE.search(line) for line in head) if m]
        if not ids:
            out.append(Finding("spdx", "spdx-missing", rel, 0))
            continue
        used |= license_ids(ids[0])
        if ids[0] != expected:
            out.append(Finding("spdx", "spdx-mismatch", rel, 0, f"found {ids[0]!r}, expected {expected!r}"))
        if not any(SPDX_COPYRIGHT_RE.search(line) for line in head):
            out.append(Finding("spdx", "spdx-copyright-missing", rel, 0))
    out += _scan_reuse_licences(root, files, used)
    return out


def _scan_reuse_licences(root: Path, files: list[str], used: set[str]) -> list[Finding]:
    """REUSE consistency, once a tree has a LICENSES/ directory: every identifier used in a header, in REUSE.toml or
    as the project licence has LICENSES/<id>.txt, every LICENSES/ file is used, and known texts are verbatim."""
    texts = {f[len("LICENSES/"):-len(".txt")]: f for f in files if f.startswith("LICENSES/") and f.endswith(".txt")}
    if not texts:
        return []
    out: list[Finding] = []
    if "REUSE.toml" in files:
        for expr in _REUSE_TOML_ID.findall((root / "REUSE.toml").read_text(encoding="utf-8", errors="replace")):
            used |= license_ids(expr)
    used.discard(PENDING_LICENSE)
    for spdx_id in sorted(used - set(texts)):
        out.append(Finding("spdx", "reuse-license-text-missing", f"LICENSES/{spdx_id}.txt", 0))
    for spdx_id in sorted(set(texts) - used):
        out.append(Finding("spdx", "reuse-license-unused", texts[spdx_id], 0))
    for spdx_id, rel in sorted(texts.items()):
        want = KNOWN_LICENSE_TEXT_SHA256.get(spdx_id)
        if want and hashlib.sha256((root / rel).read_bytes()).hexdigest() != want:
            out.append(Finding("spdx", "license-text-mismatch", rel, 0, f"not the verbatim {spdx_id} text"))
    return out


# ---------------------------------------------------------------------------------------------------------------------
# Secrets

# Patterns are assembled from fragments so that this file never matches its own rules.
_PK = "PRIVATE" + " KEY"
SECRET_RULES: list[tuple[str, re.Pattern[str]]] = [
    ("private-key", re.compile("-----BEGIN (?:RSA |EC |DSA |OPENSSH |ENCRYPTED |PGP )?" + _PK + "( BLOCK)?-----")),
    ("aws-access-key-id", re.compile(r"\b(?:AKIA|ASIA|AGPA|AIDA|AROA|ANPA)[0-9A-Z]{16}\b")),
    ("github-token", re.compile(r"\bgh[pousr]_[A-Za-z0-9]{36,}\b")),
    ("github-fine-grained-token", re.compile(r"\bgithub_pat_[A-Za-z0-9_]{60,}\b")),
    ("gitlab-token", re.compile(r"\bglpat-[A-Za-z0-9_\-]{20,}\b")),
    ("slack-token", re.compile(r"\bxox[abposr]-[A-Za-z0-9\-]{10,}\b")),
    ("google-api-key", re.compile(r"\bAIza[0-9A-Za-z_\-]{35}\b")),
    ("stripe-key", re.compile(r"\b(?:sk|rk)_(?:live|test)_[0-9A-Za-z]{16,}\b")),
    ("anthropic-key", re.compile(r"\bsk-ant-[A-Za-z0-9_\-]{20,}")),
    ("openai-key", re.compile(r"\bsk-(?:proj-)?[A-Za-z0-9]{40,}\b")),
    ("huggingface-token", re.compile(r"\bhf_[A-Za-z0-9]{30,}\b")),
    ("jwt", re.compile(r"\beyJ[A-Za-z0-9_\-]{10,}\.eyJ[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{10,}")),
    ("url-credentials", re.compile(r"\b[a-z][a-z0-9+.\-]*://[^\s/:@'\"]{1,64}:[^\s/@'\"]{6,}@[^\s/'\"]+", re.I)),
]
_GENERIC_ASSIGN = re.compile(
    r"(?i)\b(?:password|passwd|pwd|secret|api[_-]?key|apikey|access[_-]?key|auth[_-]?token|token|"
    r"private[_-]?key|client[_-]?secret|store[_-]?password|key[_-]?password)\b[\"']?\s*[:=]\s*[\"']"
    r"([A-Za-z0-9+/=_\-.]{20,})[\"']")
GENERIC_ENTROPY_BITS = 4.0
SENSITIVE_NAMES = ["*.pem", "*.key", "*.p12", "*.pfx", "*.jks", "*.keystore", "*.mobileprovision", ".env", ".env.*",
                   "keystore.properties", "id_rsa*", "id_ed25519*", "id_ecdsa*", "*.sqlite", "*.sqlite3", "*.db",
                   "credentials", "credentials.json", ".netrc", ".npmrc", ".pypirc"]


def shannon_entropy(s: str) -> float:
    if not s:
        return 0.0
    counts: dict[str, int] = {}
    for ch in s:
        counts[ch] = counts.get(ch, 0) + 1
    return -sum(c / len(s) * math.log2(c / len(s)) for c in counts.values())


def has_sequential_run(s: str, n: int = 6) -> bool:
    """True for values containing an ascending run such as ``ABCDEFGH`` or ``123456``: classic synthetic fixtures."""
    run = 1
    for a, b in zip(s, s[1:]):
        run = run + 1 if ord(b) == ord(a) + 1 and a.isalnum() and b.isalnum() else 1
        if run >= n:
            return True
    return False


def scan_secrets_regex(root: Path, files: list[str]) -> list[Finding]:
    out: list[Finding] = []
    for rel in files:
        name = rel.rsplit("/", 1)[-1]
        if any(fnmatch.fnmatchcase(name, p) for p in SENSITIVE_NAMES):
            out.append(Finding("secrets", "sensitive-filename", rel, 0))
        p = root / rel
        if p.is_symlink() or not p.is_file():
            continue
        data = p.read_bytes()
        if is_binary(data):
            continue
        for n, line in enumerate(_lines(data), 1):
            for rule, rx in SECRET_RULES:
                if rx.search(line):
                    out.append(Finding("secrets", rule, rel, n))
            for m in _GENERIC_ASSIGN.finditer(line):
                value = m.group(1)
                if shannon_entropy(value) >= GENERIC_ENTROPY_BITS and not has_sequential_run(value):
                    out.append(Finding("secrets", "generic-high-entropy-assignment", rel, n))
    return out


def gitleaks_path() -> str | None:
    return shutil.which("gitleaks")


# The scanner's own gitleaks configuration: gitleaks' default rules plus ONE narrow allowlist. `ai/models.lock` pins
# model and tokenizer files by SHA-256; keys such as "tokenizer.json" make the generic-api-key rule fire on those
# hashes. It applies to that one rule only (targetRules), and both conditions must hold (AND): the file is exactly
# ai/models.lock and the matched secret is a bare lower-case SHA-256 hex digest. Anything else in that file, or a
# digest anywhere else, is still reported. (A global allowlist without targetRules would skip the whole path in
# gitleaks 8.30 regardless of the condition, so targetRules is required for the AND to hold.)
GITLEAKS_CONFIG = """\
title = "CloudBridge tree scan"

[extend]
useDefault = true

[[allowlists]]
description = "SHA-256 integrity pins in ai/models.lock (generic-api-key false positives on tokenizer file names)"
targetRules = ["generic-api-key"]
condition = "AND"
paths = ['''(^|/)ai/models\\.lock$''']
regexTarget = "secret"
regexes = ['''^[0-9a-f]{64}$''']
"""


def run_gitleaks(root: Path, binary: str) -> tuple[list[Finding], str]:
    """Runs ``gitleaks dir`` on the tree and, if it is a git repository, ``gitleaks git`` on its history.

    The target's own ``.gitleaks.toml``, ``.gitleaksignore`` and inline ``gitleaks:allow`` comments are ignored, so a
    tree cannot silence the scan of itself. Findings are redacted: only rule id, file and line are kept."""
    version = subprocess.run([binary, "version"], capture_output=True, text=True, check=False).stdout.strip()
    env = {k: v for k, v in os.environ.items() if not k.startswith("GITLEAKS_")}
    out: list[Finding] = []
    with tempfile.TemporaryDirectory(prefix="gitleaks-") as tmp:
        cfg = Path(tmp) / "empty-ignore"
        cfg.mkdir()
        rules_cfg = Path(tmp) / "gitleaks.toml"
        rules_cfg.write_text(GITLEAKS_CONFIG)
        modes = [("dir", str(root))]
        if (root / ".git").is_dir():
            modes.append(("git", str(root)))
        for mode, target in modes:
            report = Path(tmp) / f"{mode}.json"
            cmd = [binary, mode, target, "--no-banner", "--redact", "--ignore-gitleaks-allow",
                   "--config", str(rules_cfg),
                   "--gitleaks-ignore-path", str(cfg), "--report-format", "json", "--report-path", str(report),
                   "--exit-code", "0", "--log-level", "error"]
            if mode == "dir":
                # gitleaks would load (target)/.gitleaks.toml on its own, so a tree that ships one is a finding.
                if (root / ".gitleaks.toml").exists():
                    out.append(Finding("secrets", "gitleaks-config-in-tree", ".gitleaks.toml", 0,
                                       "a tree must not ship its own gitleaks configuration"))
            proc = subprocess.run(cmd, capture_output=True, text=True, cwd=tmp, env=env, check=False)
            if proc.returncode != 0:
                out.append(Finding("secrets", "gitleaks-error", "", 0, f"{mode}: exit {proc.returncode}"))
                continue
            items = json.loads(report.read_text() or "[]") if report.exists() else []
            for item in items:
                f = str(item.get("File", ""))
                try:
                    f = Path(f).resolve().relative_to(root.resolve()).as_posix()
                except ValueError:
                    pass
                commit = str(item.get("Commit", ""))[:12]
                out.append(Finding("secrets", f"gitleaks:{item.get('RuleID', '?')}", f, int(item.get("StartLine", 0)),
                                   f"git history, commit {commit}" if mode == "git" else ""))
    return out, version


def scan_secrets(root: Path, files: list[str], gitleaks: str = "auto") -> tuple[list[Finding], dict]:
    findings = scan_secrets_regex(root, files)
    info: dict = {"bundled_regex": True, "gitleaks": None}
    if gitleaks != "off":
        binary = gitleaks_path()
        if binary:
            gl, version = run_gitleaks(root, binary)
            findings += gl
            info["gitleaks"] = version or "unknown version"
        elif gitleaks == "require":
            findings.append(Finding("secrets", "gitleaks-missing", "", 0, "gitleaks is required but not installed"))
        else:
            info["gitleaks"] = "not installed (bundled regex scanner only)"
    return findings, info


# ---------------------------------------------------------------------------------------------------------------------
# Binary and image metadata


def image_kind(data: bytes) -> str | None:
    if data.startswith(b"\xff\xd8\xff"):
        return "jpeg"
    if data.startswith(b"\x89PNG\r\n\x1a\n"):
        return "png"
    if data.startswith((b"GIF87a", b"GIF89a")):
        return "gif"
    if data.startswith((b"II*\x00", b"MM\x00*")):
        return "tiff"
    if data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        return "webp"
    if data[4:8] == b"ftyp" and data[8:12] in (b"heic", b"heix", b"heim", b"heis", b"hevc", b"mif1", b"avif", b"msf1"):
        return "heif"
    return None


def jpeg_metadata(data: bytes) -> list[str]:
    found: list[str] = []
    i = 2
    while i + 4 <= len(data):
        if data[i] != 0xFF:
            break
        marker = data[i + 1]
        if marker == 0xFF:  # fill byte
            i += 1
            continue
        if marker in (0xD8, 0x01) or 0xD0 <= marker <= 0xD7:
            i += 2
            continue
        if marker in (0xDA, 0xD9):  # start of scan / end of image: no more metadata segments
            break
        length = int.from_bytes(data[i + 2:i + 4], "big")
        seg = data[i + 4:i + 2 + length]
        if marker == 0xE1 and seg.startswith(b"Exif\x00"):
            found.append("exif")
        elif marker == 0xE1 and seg.startswith(b"http://ns.adobe.com/xap/1.0/"):
            found.append("xmp")
        elif marker == 0xED:
            found.append("iptc")
        elif marker == 0xFE:
            found.append("comment")
        i += 2 + length
    return found


def png_metadata(data: bytes) -> list[str]:
    found: list[str] = []
    i = 8
    while i + 8 <= len(data):
        length = int.from_bytes(data[i:i + 4], "big")
        ctype = data[i + 4:i + 8]
        if ctype in (b"eXIf", b"tEXt", b"iTXt", b"zTXt", b"tIME"):
            found.append(ctype.decode("ascii"))
        if ctype == b"IEND":
            break
        i += 12 + length
    return found


def scan_binary(root: Path, files: list[str], allowed: dict[str, str] | None = None,
                max_bytes: int = DEFAULT_MAX_FILE_BYTES) -> list[Finding]:
    """``allowed`` maps a path to the SHA-256 it must have. Everything binary that is not pinned is a finding."""
    allowed = allowed or {}
    out: list[Finding] = []
    for rel in files:
        p = root / rel
        if p.is_symlink():
            out.append(Finding("binary", "symlink", rel, 0))
            continue
        data = p.read_bytes()
        if len(data) > max_bytes:
            out.append(Finding("binary", "file-too-large", rel, 0, f"{len(data)} bytes > {max_bytes}"))
        kind = image_kind(data)
        if kind:
            meta = jpeg_metadata(data) if kind == "jpeg" else png_metadata(data) if kind == "png" else []
            if meta:
                out.append(Finding("binary", "image-metadata", rel, 0, ",".join(sorted(set(meta)))))
            if kind not in ("jpeg", "png"):
                out.append(Finding("binary", "image-format-unverifiable", rel, 0,
                                   f"{kind}: metadata cannot be checked; convert to PNG or JPEG"))
        if not is_binary(data):
            continue
        want = allowed.get(rel)
        if want is None:
            out.append(Finding("binary", "image-unreviewed" if kind else "binary-unreviewed", rel, 0,
                               "binary files must be pinned by SHA-256"))
        elif hashlib.sha256(data).hexdigest() != want:
            out.append(Finding("binary", "binary-hash-mismatch", rel, 0))
    return out


# ---------------------------------------------------------------------------------------------------------------------
# Denylist


def _masker(public: list[tuple[str | None, re.Pattern[str]]], rel: str):
    """Returns a function that blanks the approved public identifiers (for this path) out of a string."""
    rxs = [rx for path, rx in public if path is None or path == rel]

    def mask(s: str) -> str:
        for rx in rxs:
            s = rx.sub(" ", s)
        return s
    return mask


def scan_denylist(root: Path, files: list[str], patterns: list[tuple[str, re.Pattern[str]]],
                  extra_texts: dict[str, str] | None = None,
                  pinned_binaries: dict[str, str] | None = None,
                  allowed_rules: dict[str, frozenset[str]] | None = None,
                  public_identifiers: list[tuple[str | None, re.Pattern[str]]] | None = None) -> list[Finding]:
    """Applies every pattern to each path, each text file's lines, and ``extra_texts`` (name -> text, e.g. the export
    commit's metadata). The content of a binary is searched too, unless it is a pinned third-party binary whose
    SHA-256 still matches (its bytes were reviewed once; random byte sequences would only produce noise).
    ``allowed_rules`` (exact path -> rule names) waives only the named rules for that one file; every other rule still
    applies to it. ``public_identifiers`` ((path or None, pattern)) are exact approved strings that are blanked out of
    a file's path or text lines before the patterns run; the rest of that line is still checked. They are not applied
    to ``extra_texts`` or binary content."""
    pinned_binaries = pinned_binaries or {}
    allowed_rules = allowed_rules or {}
    public_identifiers = public_identifiers or []
    out: list[Finding] = []
    for rel in files:
        waived = allowed_rules.get(rel, frozenset())
        patterns_for_file = [(rule, rx) for rule, rx in patterns if rule not in waived]
        out += _scan_denylist_file(root, rel, patterns_for_file, pinned_binaries, _masker(public_identifiers, rel))
    for name, text in sorted((extra_texts or {}).items()):  # never masked: the commit identity stays generic
        for n, line in enumerate(text.splitlines(), 1):
            for rule, rx in patterns:
                if rx.search(line):
                    out.append(Finding("denylist", rule, name, n))
    return out


def _scan_denylist_file(root: Path, rel: str, patterns: list[tuple[str, re.Pattern[str]]],
                        pinned_binaries: dict[str, str], mask=lambda s: s) -> list[Finding]:
    out: list[Finding] = []
    for rule, rx in patterns:
        if rx.search(mask(rel)):
            out.append(Finding("denylist", rule, rel, 0, "in path"))
    p = root / rel
    if p.is_symlink():
        return out
    data = p.read_bytes()
    if rel in pinned_binaries and hashlib.sha256(data).hexdigest() == pinned_binaries[rel]:
        return out
    if is_binary(data):
        text = data.decode("latin-1")  # binary: still search, line numbers are meaningless
        for rule, rx in patterns:
            if rx.search(text):
                out.append(Finding("denylist", rule, rel, 0, "in binary content"))
        return out
    for n, line in enumerate(_lines(data), 1):
        line = mask(line)
        for rule, rx in patterns:
            if rx.search(line):
                out.append(Finding("denylist", rule, rel, n))
    return out


# ---------------------------------------------------------------------------------------------------------------------
# CLI (used by the public CI workflow; the denylist is applied only by the private export)


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("root", type=Path)
    ap.add_argument("--license", required=True, help="expected SPDX-License-Identifier")
    ap.add_argument("--checks", default="secrets,binary,spdx")
    ap.add_argument("--gitleaks", choices=["auto", "require", "off"], default="auto")
    ap.add_argument("--allow-binary", action="append", default=[], metavar="PATH=SHA256",
                    help="pin a binary file (repeatable)")
    ap.add_argument("--json", action="store_true", help="print findings as JSON")
    args = ap.parse_args(argv)
    root = args.root.resolve()
    if not root.is_dir():
        print(f"not a directory: {root}", file=sys.stderr)
        return 2
    allowed = {}
    for item in args.allow_binary:
        path, _, sha = item.partition("=")
        if not re.fullmatch(r"[0-9a-f]{64}", sha):
            print(f"--allow-binary needs PATH=SHA256: {item}", file=sys.stderr)
            return 2
        allowed[path] = sha
    files = iter_files(root)
    checks = {c.strip() for c in args.checks.split(",") if c.strip()}
    unknown = checks - {"secrets", "binary", "spdx"}
    if unknown:
        print(f"unknown checks: {', '.join(sorted(unknown))}", file=sys.stderr)
        return 2
    findings: list[Finding] = []
    if "secrets" in checks:
        f, info = scan_secrets(root, files, args.gitleaks)
        findings += f
        print(f"secrets: bundled regex scanner; gitleaks: {info['gitleaks'] or 'off'}", file=sys.stderr)
    if "binary" in checks:
        findings += scan_binary(root, files, allowed)
    if "spdx" in checks:
        findings += scan_spdx(root, files, args.license)
    findings.sort()
    if args.json:
        print(json.dumps([asdict(f) for f in findings], indent=2))
    else:
        for f in findings:
            print(f)
        print(f"{len(files)} files, {len(findings)} findings", file=sys.stderr)
    return 1 if findings else 0


if __name__ == "__main__":
    sys.exit(main())
