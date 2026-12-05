#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only
"""Contributor-facing status comment for a pull request (docs/governance/contribution-pipeline.md).

    pr_summary.py <risk.json> <author-login> <author-association>

Prints Markdown. Uses only our own rule names from risk.json and the author's login (GitHub logins are limited to
letters, digits and hyphens; anything else is dropped). Standard library only.
"""
from __future__ import annotations

import json
import re
import sys

BASE = "https://github.com/ft-dev-org/cloudbridge-oss/blob/main"

NEXT = {
    "low": "Documentation, tests or store text only. It gets two independent automated reviews (technical, and "
           "security/regression) to speed things up, and a maintainer approves it, usually quickly.",
    "medium": "Source code outside the security-sensitive areas. Automated reviews leave comments here, and a "
              "maintainer reviews and approves it. We aim for a first response within 48 hours.",
    "high": "It touches security-sensitive code, dependencies, the build, CI, licensing or governance. These always "
            "get a careful human review by a maintainer, plus the automated reviews. It may take a little longer, "
            "and that is about the area, not about your work.",
}


def render(risk: dict, login: str, assoc: str) -> str:
    level = risk.get("risk") if risk.get("risk") in NEXT else "high"
    reasons = [r for r in risk.get("reasons", []) if isinstance(r, str) and re.fullmatch(r"[A-Za-z0-9 ,()/'-]{1,80}", r)]
    login = login if re.fullmatch(r"[A-Za-z0-9-]{1,39}(\[bot\])?", login or "") else ""
    first = assoc in ("FIRST_TIME_CONTRIBUTOR", "FIRST_TIMER", "NONE")
    hello = f"Thanks for the pull request{', @' + login if login else ''}!"
    if first:
        hello += " Welcome to CloudBridge, and thank you for your first contribution."
    lines = [
        hello,
        "",
        f"**Review track: `risk: {level}`**" + (f" ({', '.join(reasons)})" if reasons else ""),
        "",
        NEXT[level],
        "",
        "**Checklist** (the checks below this pull request show the details):",
        f"- Every commit has a `Signed-off-by` line ([DCO]({BASE}/CONTRIBUTING.md)). If the *DCO sign-off* check "
        "fails, its summary shows the two commands that fix it.",
        "- The required checks pass: tests, lint, CodeQL and secret scanning. If one fails and you are not sure "
        "why, ask here; a maintainer will help.",
        "- Use synthetic data only in tests and screenshots: no real photos, names or addresses.",
        "",
        "This comment is updated automatically. Nobody can approve their own pull request, and no check is ever "
        f"skipped ([how reviews work]({BASE}/docs/governance/contribution-pipeline.md)).",
    ]
    return "\n".join(lines) + "\n"


def main(argv: list[str]) -> int:
    try:
        with open(argv[0], encoding="utf-8") as fh:
            risk = json.load(fh)
    except (OSError, ValueError, IndexError):
        risk = {"risk": "high"}
    sys.stdout.write(render(risk if isinstance(risk, dict) else {"risk": "high"},
                            argv[1] if len(argv) > 1 else "", argv[2] if len(argv) > 2 else ""))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
